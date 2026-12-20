/**
 * 실제 server — 화면 불러오기 시간(I4 엔진 비교).
 *
 * J26 스모크(`real-server.smoke.test.ts`)와 같은 화면 실행 코드(`runWithInterval`·`loadBaseline`)로, 화면 하나(보기 하나)의 집계 위젯을
 * **화면처럼 한꺼번에** 보내고(QueryQueue, 동시 8) 마지막 위젯이 끝날 때까지의 벽시계 시간을 잰다. 엔진(ClickHouse·Lucene)마다 같은
 * 화면 묶음을 돌려 "대시보드·보안 관제·보고서 화면이 다 뜨는 시간"을 비교한다. 캐시를 비우는 일(첫 회차 cold)은 부르는 쪽이 한다.
 *
 * `REAL_SERVER_TIMING_URL`이 없으면 통째로 건너뛴다(단위 시험은 네트워크에 기대지 않는다, AGENTS.md §6).
 *
 *   REAL_SERVER_TIMING_URL=http://127.0.0.1:18080 TIMING_OUT=t.jsonl TIMING_ROUNDS=3 TIMING_LABEL=cold \
 *     pnpm --filter poc-console exec vitest run real-server.timing
 *   (TIMING_BOARDS=쉼표 목록이면 그 화면만)
 *
 * 결과: TIMING_OUT 파일에 JSON 한 줄씩 — {label, board, view, round, ms, widgets, ok, failed, empty, queries, query_ms_max}.
 */
import { appendFileSync } from 'node:fs';
import { afterAll, beforeAll, describe, expect, it, vi } from 'vitest';
import { getContentBoard, listContentBoards, queryStats, readViz, type ContentBoard, type ContentBoardView } from '@web/api-client';
import { forgetBaselineCache, loadBaseline, runWithInterval, type MultiInputs } from '../content/execute.ts';
import { resolveRange, type DynamicConditions, type IrLiteral } from '../content/model.ts';
import { QueryQueue } from '../content/queue.ts';
import { layoutOf, viewTypeNode } from '../content/views.ts';

const BASE = process.env['REAL_SERVER_TIMING_URL']?.replace(/\/+$/, '') ?? '';
const OUT = process.env['TIMING_OUT'] ?? '';
const ROUNDS = Math.min(20, Math.max(1, Number(process.env['TIMING_ROUNDS'] ?? '3') || 3));
const LABEL = process.env['TIMING_LABEL'] ?? '';
const ONLY = new Set((process.env['TIMING_BOARDS'] ?? '').split(',').filter((id) => id !== ''));

/** 이번 화면 회차에서 보낸 요청(시간·결과 행 수는 응답에서). */
let sentMs: number[] = [];

/** 인자의 견본 값 — J25·J26 스모크와 같은 규칙(그 기간 레코드에서 가장 많은 값). */
async function sample(param: ContentBoard['params'][number], range: { fromMs: number; toMs: number }): Promise<IrLiteral | null> {
  for (const field of param.fields) {
    try {
      const response = await queryStats({
        ir: {
          version: 'v0',
          time_range: { from: new Date(range.fromMs).toISOString(), to: new Date(range.toMs).toISOString(), field: 'event_time' },
          aggregation: { kind: 'top_n', field, limit: 5 },
        },
      } as never);
      const value = response.result.rows.map((row) => row[0]).find((candidate) => candidate !== null && candidate !== '' && candidate !== '0.0.0.0');
      if (typeof value === 'string' || typeof value === 'number') return { type: param.type, value: param.type === 'int64' ? Number(value) : value };
    } catch {
      // 원천 칸은 레코드 top_n이 거절한다 — 다음 필드.
    }
  }
  return null;
}

describe.skipIf(BASE === '')('실제 server — 화면 불러오기 시간 (I4)', () => {
  beforeAll(() => {
    const real = globalThis.fetch;
    vi.stubGlobal('fetch', async (input: string | URL | Request, init?: RequestInit) => {
      const url = typeof input === 'string' && input.startsWith('/') ? `${BASE}${input}` : input;
      const started = performance.now();
      const { signal: _signal, ...rest } = init ?? {};
      void _signal;
      const response = await real(url, rest);
      sentMs.push(performance.now() - started);
      return response;
    });
  });

  afterAll(() => {
    vi.unstubAllGlobals();
  });

  it('화면·보기마다 위젯을 한꺼번에 보내 다 뜨는 시간을 잰다', async () => {
    const list = await listContentBoards();
    let measured = 0;
    for (const summary of list.items) {
      if (ONLY.size > 0 && !ONLY.has(summary.id)) continue;
      const board = await getContentBoard(summary.id);
      const now = Date.now();
      const range = resolveRange({ kind: 'relative', text: board.time.default_range }, now);
      const params = new Map<string, IrLiteral>();
      for (const param of board.params) {
        if (!param.required) continue;
        const literal = await sample(param, range);
        if (literal !== null) params.set(param.name, literal);
      }
      if (board.params.some((param) => param.required && !params.has(param.name))) continue;
      const views: (ContentBoardView | null)[] = board.views === undefined || board.views.length === 0 ? [null] : board.views.filter((view) => view.enabled);
      for (const view of views) {
        for (let round = 1; round <= ROUNDS; round++) {
          // 화면을 새로 여는 것처럼: 기준선 캐시를 비우고 줄(queue)도 새로.
          forgetBaselineCache();
          const queue = new QueryQueue();
          const signal = new AbortController().signal;
          sentMs = [];
          const counts = { widgets: 0, ok: 0, failed: 0, empty: 0 };
          const started = performance.now();
          const jobs = layoutOf(board, view).map(async (item) => {
            const widget = board.widgets[item.widget];
            if (widget === undefined || widget.source.kind !== 'stats' || widget.availability.state === 'unavailable') return;
            counts.widgets++;
            const typeNode = viewTypeNode(view, item);
            const conditions: DynamicConditions = { device: null, params, extra: typeNode === null ? [] : [typeNode] };
            const viz = readViz(widget.viz);
            const multi: MultiInputs = {
              widget,
              board,
              conditions,
              paramFields: item.param_fields,
              queue,
              range,
              maxBuckets: viz?.kind === 'stacked_bar' ? 96 : 360,
              typeNode,
              inputPills: {},
              inputParamFields: Object.fromEntries(Object.entries(item.input_fields ?? {}).map(([id, fields]) => [id, fields.param_fields])),
              nowMs: now,
              cacheKey: `${board.id}|${view?.id ?? ''}|${widget.id}|timing|${round}`,
            };
            try {
              const rowTrend = viz !== null && viz.kind === 'top_table' ? (viz.row_trend?.input ?? null) : null;
              const result = await runWithInterval(multi, signal, rowTrend);
              if (viz !== null) await loadBaseline(multi, viz, result.main.interval, signal);
              const failed = [...result.inputs].some(([, value]) => value.error != null);
              if (failed) counts.failed++;
              else counts.ok++;
              if (result.main.rows !== null && result.main.rows.length === 0) counts.empty++;
            } catch {
              counts.failed++;
            }
          });
          await Promise.all(jobs);
          const ms = Math.round(performance.now() - started);
          if (counts.widgets === 0) break;
          measured++;
          const line = {
            label: LABEL,
            board: board.id,
            view: view?.id ?? '-',
            round,
            ms,
            ...counts,
            queries: sentMs.length,
            query_ms_max: Math.round(Math.max(0, ...sentMs)),
          };
          if (OUT !== '') appendFileSync(OUT, `${JSON.stringify(line)}\n`, 'utf8');
        }
      }
    }
    expect(measured, '잰 화면이 있어야 한다').toBeGreaterThan(0);
  }, 3_600_000);
});
