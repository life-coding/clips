/**
 * J40 보고서 위젯 해석 골든(RP-D2, spec/content/report-goldens.json — server `ReportGoldenTest`와 **같은 파일**).
 *
 * 입력 = 보고서 탭 보드(골든 `boards`)에 놓인 위젯을 콘텐츠 API가 주는 모양으로 펼친 것(목 server의 `ContentCatalog` — server 콘텐츠 API와
 * 같은 규칙으로 콘텐츠 팩을 펼친다) + 기간 + 질의 결과(부른 차례). 화면이 쓰는 **같은 경로**(`loadWidgetData` → 통계 API)를 지나고,
 * 부른 질의(기간·간격·차례, 나머지 IR 칸은 그대로)와 칸 모양(타일 값·표 행·순위 변화·시계열 버킷)이 기대와 같은지 본다.
 * 시간대는 골든의 `time_zone`(시스템 시간대, RP-D3)이다. fetch 대역 — 네트워크에 기대지 않는다(AGENTS.md §6).
 */
import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { afterAll, afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { readViz, type ContentBoard, type ContentWidget } from '@web/api-client';
import { ContentCatalog } from '../../../../mock-server/src/content.ts';
import { rankChangeText, rankChanges } from '../content/compute/week.ts';
import { MAX_BAR_BUCKETS, MAX_BUCKETS, applyDerive, intervalMs, numeric, type DeriveSpec, type ResultRow } from '../content/model.ts';
import { QueryQueue } from '../content/queue.ts';
import { learnSystemTimeZone, resetSystemTimeZone } from '../content/report.ts';
import { makeLabeler, shapeTimeSeries } from '../content/shape.ts';
import { forgetWidgetData, loadWidgetData, type WidgetData } from '../content/useWidgetData.ts';

const here = dirname(fileURLToPath(import.meta.url));
/** 골든은 밀리초 없는 RFC 3339(server `Instant.toString`)로 적는다. */
const isoOf = (ms: number): string => new Date(ms).toISOString().replace('.000Z', 'Z');

const GOLDEN_PATH = resolve(here, '../../../../../spec/content/report-goldens.json');

interface GoldenResult {
  /** FX12 기간 알람 요약 응답(alerting.yaml AlertPeriodSummary) — 원천 alert_summary 사례. */
  readonly summary?: Record<string, unknown>;
  readonly columns?: readonly string[];
  readonly rows?: readonly (readonly unknown[])[];
  readonly error?: string;
}

interface GoldenCase {
  readonly name: string;
  readonly widget: string;
  readonly range: { readonly from: string; readonly to: string };
  readonly results: readonly GoldenResult[];
  readonly expect: {
    readonly requests: readonly { readonly time_range: { readonly from: string; readonly to: string }; readonly interval: string | null; readonly time_zone?: string }[];
    readonly view: Record<string, unknown>;
  };
}

interface Goldens {
  readonly time_zone: string;
  readonly boards: readonly string[];
  readonly cases: readonly GoldenCase[];
}

const goldens = JSON.parse(readFileSync(GOLDEN_PATH, 'utf8')) as Goldens;

// 모든 장비 유형이 등록된 테넌트(보고서 항목이 전부 켜진다) — server `ReportFixture`와 같은 전제.
const catalog = new ContentCatalog();
const context = { registeredTypeCodes: new Set(Array.from({ length: 64 }, (_, at) => at)), unavailable: new Set<string>() };
const boards: ContentBoard[] = goldens.boards.map((id) => catalog.get(id, context) as unknown as ContentBoard);

function placed(widgetId: string): { readonly board: ContentBoard; readonly widget: ContentWidget; readonly paramFields: Readonly<Record<string, readonly string[]>> | undefined } {
  for (const board of boards) {
    const widget = board.widgets[widgetId];
    const item = board.layout.items.find((candidate) => candidate.widget === widgetId);
    if (widget !== undefined && item !== undefined) return { board, widget, paramFields: item.param_fields };
  }
  throw new Error(`골든 위젯 ${widgetId}이 보고서 탭 보드(${goldens.boards.join(', ')})에 없다`);
}

/** 결과 하나 → 통계 API 응답(성공) 또는 problem(실패). */
function respond(result: GoldenResult): Response {
  const headers = { 'Content-Type': 'application/json', 'X-Request-Id': 'golden' };
  if (result.error !== undefined) {
    return new Response(JSON.stringify({ type: result.error, title: '골든 실패 결과', status: 422 }), { status: 422, headers: { ...headers, 'Content-Type': 'application/problem+json' } });
  }
  const columns = (result.columns ?? []).map((name) => ({ name, role: name === 'count' || name === 'attacks' || name === 'events' || name === 'peak_rate' ? 'metric' : 'dimension' }));
  const meta = { engine: 'clickhouse', engine_default_used: true, took_ms: 1, scanned_rows: 1, returned_rows: result.rows?.length ?? 0, truncated: false, request_id: 'golden' };
  return new Response(JSON.stringify({ meta, result: { columns, rows: result.rows ?? [] } }), { status: 200, headers });
}

async function run(golden: GoldenCase): Promise<{ readonly sent: Record<string, unknown>[]; readonly data: WidgetData; readonly widget: ContentWidget }> {
  const { board, widget, paramFields } = placed(golden.widget);
  const sent: Record<string, unknown>[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
      const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
      if (widget.source.kind === 'alert_summary') {
        // FX12: 기간 알람 요약은 통계 질의가 아니다 — 부른 기간(from·to)을 차례로 적는다.
        if (url.pathname !== '/api/v1/alerts/summary') throw new Error(`골든 위젯이 다른 API를 불렀다: ${url.pathname}`);
        const result = golden.results[sent.length];
        sent.push({ time_range: { from: url.searchParams.get('from'), to: url.searchParams.get('to') } });
        if (result === undefined) throw new Error(`골든보다 요약을 더 불렀다(${sent.length})`);
        if (result.error !== undefined) return respond(result);
        return new Response(JSON.stringify(result.summary), { status: 200, headers: { 'Content-Type': 'application/json', 'X-Request-Id': 'golden' } });
      }
      if (url.pathname !== '/api/v1/stats/query') throw new Error(`골든 위젯이 다른 API를 불렀다: ${url.pathname}`);
      const body = JSON.parse(String(init?.body)) as { ir: Record<string, unknown> };
      // 화면에만 있는 보조 질의(표 행 추이 `row_trend` 입력 — 보고서 파일은 그리지 않는다)는 골든 차례에 넣지 않고 빈 결과로 답한다.
      if (isAuxQuery(widget, body.ir)) return respond({ columns: ['bucket_start', 'count'], rows: [] });
      const result = golden.results[sent.length];
      sent.push(body.ir);
      if (result === undefined) throw new Error(`골든보다 질의를 더 불렀다(${sent.length})`);
      return respond(result);
    }),
  );
  const viz = readViz(widget.viz);
  const data = await loadWidgetData(
    {
      widget,
      board,
      state: { range: { kind: 'absolute', fromMs: Date.parse(golden.range.from), toMs: Date.parse(golden.range.to) }, device: null, params: {} },
      conditions: { device: null, params: new Map() },
      blocked: false,
      refreshSeconds: 0,
      queue: new QueryQueue(),
      reloadToken: 0,
      paramFields,
      maxBuckets: viz?.kind === 'stacked_bar' ? MAX_BAR_BUCKETS : MAX_BUCKETS,
    },
    new AbortController().signal,
  );
  return { sent, data, widget };
}

/** 화면 칸 모양 → 골든 모양(server `ReportGoldenTest.view`와 같은 표현). */
function view(widget: ContentWidget, data: WidgetData): Record<string, unknown> {
  const viz = readViz(widget.viz);
  if (viz === null) throw new Error(`모르는 그리는 법: ${widget.id}`);
  switch (viz.kind) {
    case 'stat': {
      // WidgetView `statModel`의 읽기(보고서 타일은 시계열·기준선이 없다): 계산 칸(derive — R2 차단율)이 있으면 받은 행에 먼저
      // 적용하고(`rowsFor`·`previousRows`와 같은 applyDerive), 첫 행의 값 칸, 행이 없으면 값 없음.
      const derive = viz.derive as DeriveSpec | undefined;
      const read = (rows: readonly ResultRow[] | null): number | null =>
        rows === null ? null : numeric((derive === undefined ? rows : applyDerive(rows, derive, false))[0]?.[viz.value.column]);
      return { kind: 'stat', value: read(data.rows), previous: read(data.previous) };
    }
    case 'top_table':
    case 'list': {
      const columns = viz.columns.map((column) => column.column);
      const rankKey = columns[0];
      const changes = viz.kind === 'top_table' && viz.rank_change === true && rankKey !== undefined ? rankChanges(data.rows, data.previous, rankKey).map(rankChangeText) : null;
      return { kind: 'table', columns, rows: data.rows.map((row) => columns.map((column) => row[column] ?? null)), rank_changes: changes };
    }
    case 'line':
    case 'stacked_bar':
    case 'bar': {
      if (viz.kind === 'bar') throw new Error('보고서 골든에 bar 사례가 생기면 여기에 더한다');
      const interval = data.interval ?? '1m';
      const shaped = shapeTimeSeries(viz, data.rows, data.range, intervalMs(interval), 0, makeLabeler(new Map()), data.zone ?? null);
      const last = shaped.bucketsMs.length - 1;
      const lines = shaped.series
        .filter((series) => shaped.origins.get(series.key)?.seriesValue !== null)
        .map((series) => {
          const nonzero: Record<string, number> = {};
          let total = 0;
          series.values.forEach((value, at) => {
            if (value === null) {
              expect(at, 'null은 마지막 열린 버킷뿐').toBe(last);
              return;
            }
            total += value;
            if (value !== 0) nonzero[isoOf(shaped.bucketsMs[at] ?? 0)] = value;
          });
          return { value: shaped.origins.get(series.key)?.seriesValue, total, nonzero };
        })
        .sort((a, b) => b.total - a.total);
      const openTail = shaped.series.some((series) => series.values[last] === null);
      return {
        kind: 'series',
        interval,
        bucket_count: shaped.bucketsMs.length,
        first_bucket: isoOf(shaped.bucketsMs[0] ?? 0),
        last_bucket: isoOf(shaped.bucketsMs[last] ?? 0),
        open_tail: openTail,
        lines,
      };
    }
    default:
      throw new Error(`보고서 골든이 모르는 그리는 법: ${viz.kind}`);
  }
}

/** 위젯의 보조 입력(`source.inputs`) 질의인가 — 집계 칸(간격 밖)이 입력의 것과 같고 본 질의와 다르다. */
function isAuxQuery(widget: ContentWidget, ir: Record<string, unknown>): boolean {
  if (widget.source.kind !== 'stats') return false;
  const aggregationOf = (node: unknown): string => {
    const { interval: _interval, time_zone: _zone, ...others } = (node ?? {}) as Record<string, unknown>;
    void _interval;
    void _zone;
    return JSON.stringify(others);
  };
  const sent = aggregationOf(ir['aggregation']);
  if (sent === aggregationOf((widget.source.request as Record<string, unknown>)['aggregation'])) return false;
  return (widget.source.inputs ?? []).some((input) => input.kind === 'stats' && sent === aggregationOf((input.request as Record<string, unknown>)['aggregation']));
}

/** IR에서 기간·간격을 뺀 나머지(골든: "나머지 IR 칸은 request 그대로"). */
function rest(ir: Record<string, unknown>): Record<string, unknown> {
  const { time_range: _time, aggregation, ...others } = ir;
  void _time;
  const { interval: _interval, time_zone: _zone, ...aggregationRest } = (aggregation ?? {}) as Record<string, unknown>;
  void _interval;
  void _zone;
  return { ...others, aggregation: aggregationRest };
}

beforeAll(() => {
  learnSystemTimeZone(goldens.time_zone);
});

afterAll(() => {
  resetSystemTimeZone();
});

afterEach(() => {
  vi.unstubAllGlobals();
  forgetWidgetData();
});

describe('보고서 위젯 해석 골든 (server와 같은 파일)', () => {
  it('보고서 탭 보드의 모든 위젯에 골든 사례가 있다', () => {
    const covered = new Set(goldens.cases.map((golden) => golden.widget));
    // 골든은 통계 질의 해석을 고정한다 — IR이 아닌 원천(H39 장비 끊긴 시간)은 질의를 해석하지 않아 사례가 없다(server ReportGoldenTest와 같다).
    const widgets = boards.flatMap((board) =>
      board.layout.items.map((item) => item.widget).filter((id) => board.widgets[id]?.source.kind === 'stats'),
    );
    expect(widgets.filter((widget) => !covered.has(widget))).toEqual([]);
  });

  for (const golden of goldens.cases) {
    it(golden.name, async () => {
      const { sent, data, widget } = await run(golden);
      const request = widget.source.kind === 'stats' ? (widget.source.request as Record<string, unknown>) : {};
      expect(sent.length, '부른 질의 수').toBe(golden.expect.requests.length);
      golden.expect.requests.forEach((expected, at) => {
        const ir = sent[at] ?? {};
        const time = ir['time_range'] as { from: string; to: string };
        expect({ from: Date.parse(time.from), to: Date.parse(time.to) }, `질의 ${at + 1}의 기간`).toEqual({ from: Date.parse(expected.time_range.from), to: Date.parse(expected.time_range.to) });
        if (widget.source.kind === 'alert_summary') return;
        const aggregation = ir['aggregation'] as Record<string, unknown>;
        const interval = typeof aggregation['interval'] === 'string' && aggregation['kind'] === 'time_series' ? aggregation['interval'] : null;
        expect(interval, `질의 ${at + 1}의 간격`).toBe(expected.interval);
        // FX12: 보고서 보드의 시계열은 시스템 시간대를 버킷 원점으로 넣는다(spec/content README §4.3 "버킷 시간대").
        expect(aggregation['time_zone'] ?? null, `질의 ${at + 1}의 버킷 시간대`).toBe(expected.time_zone ?? null);
        expect(rest(ir), `질의 ${at + 1}의 나머지 IR`).toEqual(rest(request));
      });
      expect(view(widget, data)).toEqual(golden.expect.view);
    });
  }
});
