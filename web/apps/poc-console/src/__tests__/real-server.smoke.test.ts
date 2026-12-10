/**
 * 실제 server — 화면과 **똑같은** 위젯 질의(J26).
 *
 * mock-server의 실제 server 대조(J21·J25)는 원천 질의만 보낸다. 이 시험은 화면이 쓰는 실행 코드(`execute.ts` `runWithInterval`·`loadBaseline`)를
 * 그대로 불러 보조 질의까지 보낸다: `then`(앞 결과의 실제 값, 상한 1,000)·`bind`(인자)·기준 시각(`anchor`)·되돌아보기·기준선.
 * 그래서 "보조 질의에서만 생기는" 실패(예: 큰 `in` 목록 — J25 찾은 것 1)를 잡는다. 위젯마다 질의별 결과를 표로 남긴다.
 *
 * `REAL_SERVER_URL`이 없으면 통째로 건너뛴다(단위 시험은 네트워크에 기대지 않는다, AGENTS.md §6).
 *
 *   REAL_SERVER_URL=http://127.0.0.1:8080 pnpm --filter @web/poc-console exec vitest run real-server.smoke
 *   (SMOKE_OUT=<파일>이면 결과 표를 그 파일에도 쓴다)
 *
 * 부하를 걸지 않는다: 화면과 같은 줄(QueryQueue, 동시 8)로 위젯을 하나씩 돈다.
 */
import { writeFileSync } from 'node:fs';
import { afterAll, beforeAll, describe, expect, it, vi } from 'vitest';
import { getContentBoard, listContentBoards, queryStats, readViz, type ContentBoard, type ContentBoardView } from '@web/api-client';
import { forgetBaselineCache, loadBaseline, runWithInterval, type MultiInputs } from '../content/execute.ts';
import { resolveRange, type DynamicConditions, type IrLiteral } from '../content/model.ts';
import { QueryQueue } from '../content/queue.ts';
import { layoutOf, viewTypeNode } from '../content/views.ts';

const BASE = process.env['REAL_SERVER_URL']?.replace(/\/+$/, '') ?? '';
const OUT = process.env['SMOKE_OUT'] ?? '';

interface Sent {
  readonly path: string;
  readonly status: number;
  readonly ms: number;
  /** 요청 IR의 가장 큰 `in` 목록 길이(then 값 수를 본다). */
  readonly maxIn: number;
}

interface Line {
  readonly board: string;
  readonly view: string;
  readonly widget: string;
  readonly verdict: 'ok' | 'fail' | 'skip';
  readonly detail: string;
}

const sent: Sent[] = [];
const lines: Line[] = [];

function maxInLength(node: unknown): number {
  if (Array.isArray(node)) return Math.max(0, ...node.map(maxInLength));
  if (typeof node !== 'object' || node === null) return 0;
  const record = node as Record<string, unknown>;
  const own = record['op'] === 'in' && Array.isArray(record['values']) ? record['values'].length : 0;
  return Math.max(own, ...Object.values(record).map(maxInLength));
}

function reason(error: unknown): string {
  if (typeof error === 'object' && error !== null && 'status' in error) {
    const api = error as { status: number; problem?: { title?: string; type?: string } | null; requestId?: string | null };
    return `HTTP ${api.status} ${api.problem?.type ?? ''} ${api.problem?.title ?? ''}${api.requestId ? ` (요청 ${api.requestId})` : ''}`.trim();
  }
  return error instanceof Error ? error.message.slice(0, 120) : String(error).slice(0, 120);
}

/** 인자의 견본 값(J25와 같은 규칙): 인자 필드를 차례로 보며 그 기간 레코드에서 가장 많은 값. */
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
      // 원천 칸(entity_ip 등)은 레코드 top_n이 거절한다 — 다음 필드.
    }
  }
  return null;
}

describe.skipIf(BASE === '')('실제 server — 화면과 같은 위젯 질의(보조 질의·then·bind·기준 시각·기준선) (J26)', () => {
  beforeAll(() => {
    const real = globalThis.fetch;
    // api-client는 같은 오리진 경로('/api/…')로 부른다 — 실제 server 주소를 붙이고, 보낸 질의를 적는다.
    vi.stubGlobal('fetch', async (input: string | URL | Request, init?: RequestInit) => {
      const url = typeof input === 'string' && input.startsWith('/') ? `${BASE}${input}` : input;
      const started = performance.now();
      // jsdom의 AbortSignal은 Node fetch가 받지 않는다 — 이 시험은 끊지 않으므로 빼고 보낸다.
      const { signal: _signal, ...rest } = init ?? {};
      void _signal;
      const response = await real(url, rest);
      const path = typeof input === 'string' ? input.split('?')[0] ?? input : String(input);
      let body: unknown = null;
      try {
        body = typeof init?.body === 'string' ? JSON.parse(init.body) : null;
      } catch {
        body = null;
      }
      sent.push({ path, status: response.status, ms: Math.round(performance.now() - started), maxIn: maxInLength(body) });
      return response;
    });
  });

  afterAll(() => {
    vi.unstubAllGlobals();
    const table = [
      '| 화면 | 보기 | 위젯 | 결과 | 질의(경로 상태 ms in) |',
      '|---|---|---|---|---|',
      ...lines.map((line) => `| ${line.board} | ${line.view} | ${line.widget} | ${line.verdict} | ${line.detail} |`),
    ].join('\n');
    // 결과 표는 시험 출력으로 읽는다(사람이 보는 보고) — 경고 채널을 쓴다.
    console.warn(table);
    if (OUT !== '') writeFileSync(OUT, `${table}\n`, 'utf8');
  });

  it('모든 화면·보기의 집계 위젯을 화면 실행 코드로 보낸다 — 원천·보조 질의 모두 성공', async () => {
    forgetBaselineCache();
    const queue = new QueryQueue();
    const signal = new AbortController().signal;
    const list = await listContentBoards();
    for (const summary of list.items) {
      const board = await getContentBoard(summary.id);
      const now = Date.now();
      const range = resolveRange({ kind: 'relative', text: board.time.default_range }, now);
      const params = new Map<string, IrLiteral>();
      for (const param of board.params) {
        if (!param.required) continue;
        const literal = await sample(param, range);
        if (literal !== null) params.set(param.name, literal);
      }
      const missing = board.params.filter((param) => param.required && !params.has(param.name));
      const views: (ContentBoardView | null)[] = board.views === undefined || board.views.length === 0 ? [null] : board.views.filter((view) => view.enabled);
      for (const view of views) {
        for (const item of layoutOf(board, view)) {
          const widget = board.widgets[item.widget];
          if (widget === undefined || widget.source.kind !== 'stats') continue;
          const base = { board: board.id, view: view?.id ?? '-', widget: widget.id };
          if (widget.availability.state === 'unavailable') {
            lines.push({ ...base, verdict: 'skip', detail: `사용 불가: ${widget.availability.reasons.map((r) => r.code).join(',')}` });
            continue;
          }
          if (missing.length > 0) {
            lines.push({ ...base, verdict: 'skip', detail: `인자 견본 없음: ${missing.map((p) => p.name).join(',')}` });
            continue;
          }
          const typeNode = viewTypeNode(view, item);
          const conditions: DynamicConditions = { device: null, params, extra: typeNode === null ? [] : [typeNode] };
          const inputParamFields = Object.fromEntries(Object.entries(item.input_fields ?? {}).map(([id, fields]) => [id, fields.param_fields]));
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
            inputParamFields,
            nowMs: now,
            cacheKey: `${board.id}|${view?.id ?? ''}|${widget.id}|smoke`,
          };
          const mark = sent.length;
          const describeSent = (): string =>
            sent
              .slice(mark)
              .map((entry) => `${entry.path.replace('/api/v1/', '')} ${entry.status} ${entry.ms}${entry.maxIn > 0 ? ` in${entry.maxIn}` : ''}`)
              .join('; ');
          try {
            const rowTrend = viz !== null && viz.kind === 'top_table' ? (viz.row_trend?.input ?? null) : null;
            const result = await runWithInterval(multi, signal, rowTrend);
            const baseline = viz === null ? null : await loadBaseline(multi, viz, result.main.interval, signal);
            const failed = [...result.inputs].filter(([, value]) => value.error != null).map(([id, value]) => `${id}: ${reason(value.error)}`);
            const skipped = [...result.inputs].filter(([, value]) => value.skipped !== null).map(([id, value]) => `${id}=${value.skipped}`);
            const notes = [
              ...(skipped.length > 0 ? [`안 보냄 ${skipped.join(',')}`] : []),
              ...(baseline?.failed === true ? ['기준선 실패'] : []),
              ...(result.limitedTo !== null ? [`상위 ${result.limitedTo}개만`] : []),
            ];
            lines.push({
              ...base,
              verdict: failed.length > 0 || baseline?.failed === true ? 'fail' : 'ok',
              detail: `${failed.length > 0 ? `실패 ${failed.join(' / ')} — ` : ''}${notes.length > 0 ? `${notes.join(', ')} — ` : ''}${describeSent()}`,
            });
          } catch (cause) {
            lines.push({ ...base, verdict: 'fail', detail: `원천 실패 ${reason(cause)} — ${describeSent()}` });
          }
        }
      }
    }
    const failures = lines.filter((line) => line.verdict === 'fail');
    expect.soft(lines.filter((line) => line.verdict === 'ok').length, '보낸 위젯이 있어야 한다').toBeGreaterThan(0);
    expect(failures.map((line) => `${line.board}/${line.view}/${line.widget}: ${line.detail}`)).toEqual([]);
  }, 900_000);
});
