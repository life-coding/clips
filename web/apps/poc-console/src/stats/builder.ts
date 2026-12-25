/**
 * 통계 빌더(J43, docs/spec/search-stats.md §4.3 SS-R8·SS-R21)의 순수 규칙: 고른 칸 → IR 집계, 차트 추천, 결과 → 그릴 모양, 지난 기간 대비.
 *
 * 네 칸(무엇을 · 무엇별로 0~2 · 어떻게 나눠 · 기간)이 IR의 어느 자리로 가는지 고정한다 — 문법을 몰라도 틀린 IR을 만들 수 없게.
 *
 * | 무엇별로 | 시간으로 나눔 | IR | 그림 |
 * |---|---|---|---|
 * | 0 | 아니오 | `time_series`(합칠 수 있는 지표) 또는 `distinct_count` | 숫자 타일(+작은 추이) |
 * | 1 | 아니오 | `top_n` | 막대 |
 * | 2 | 아니오 | `group_by` | 교차표(히트맵) |
 * | 0~2 | 예 | `time_series` (+`group_by`) | 선 |
 *
 * 숫자 타일이 `count`를 `time_series`로 묻는 이유: 버킷을 더하면 같은 값이고 작은 추이까지 한 질의로 받는다(질의 수 상한, SS-N1).
 * `avg`는 버킷 평균을 다시 평균 낼 수 없어서(spec/ir/README.md §3 avg 규칙) 무엇별로·시간 나눔이 없으면 고를 수 없다.
 *
 * 지난 기간 대비는 같은 IR을 앞 기간으로 한 번 더 묻는다(계약에 비교 옵션이 없다 — 대시보드 위젯도 같은 방식, README §4.3).
 * 앞 기간 규칙은 대시보드·보고서와 같다: 기간이 달력 단위(하루·주·달)와 꼭 맞으면 앞 달력 단위, 아니면 같은 길이 바로 앞(`comparisonRange`).
 */
import type { AggregationSpec, FieldDescriptor, StatsResponse, TimeRange } from '@web/api-client';
import { comparisonRange } from '../content/report.ts';
import { intervalMs, pickInterval } from '../content/model.ts';

export type MetricOp = 'count' | 'distinct_count' | 'sum' | 'min' | 'max' | 'avg';

export const METRIC_OPS: readonly { readonly value: MetricOp; readonly label: string }[] = [
  { value: 'count', label: '건수' },
  { value: 'distinct_count', label: '고유 수' },
  { value: 'sum', label: '합계' },
  { value: 'min', label: '최소' },
  { value: 'max', label: '최대' },
  { value: 'avg', label: '평균' },
];

/** 엔진이 반드시 지원하는 간격만 고르게 한다(common.schema.json Interval). `auto`는 기간에서 고른다. */
export const SPLIT_INTERVALS = ['auto', '1m', '5m', '1h', '1d'] as const;
export type SplitInterval = (typeof SPLIT_INTERVALS)[number];

/** 무엇별로의 상한(SS-D10: 롤업 차원·히트맵이 2개까지). */
export const MAX_DIMENSIONS = 2;
/** 교차표가 받을 행 상한. 두 축 × 상위 몇 개면 충분하고, 더 받으면 표가 읽히지 않는다. */
export const CROSS_LIMIT = 200;
/** 교차표 한 축에 그릴 값 수. 나머지는 표에서 본다. */
export const MATRIX_AXIS_MAX = 12;
/** 결과 값 칸 이름. 지표 하나라 이름을 고정해 두면 결과 읽기가 단순하다. */
export const VALUE_ALIAS = 'value';

/** 15m·6h는 엔진이 거절할 수 있어 자동 간격에서 뺀다(content/model.ts INTERVAL_LADDER 설명). */
const AUTO_SKIP: ReadonlySet<string> = new Set(['15m', '6h']);

export interface BuilderForm {
  readonly op: MetricOp;
  /** `count` 밖의 지표가 볼 필드. */
  readonly metricField: string;
  /** 무엇별로(0~2). 빈 글자는 고르지 않은 칸이다. */
  readonly dimensions: readonly string[];
  /** `null`이면 시간으로 나누지 않는다. */
  readonly split: SplitInterval | null;
  /** 상위 몇 개(막대·계열·교차표 행). */
  readonly limit: number;
  /** 지난 기간 대비를 함께 묻는다. */
  readonly compare: boolean;
}

export const DEFAULT_BUILDER: BuilderForm = {
  op: 'count',
  metricField: '',
  dimensions: ['src_ip'],
  split: null,
  limit: 10,
  compare: true,
};

/** 자주 쓰는 통계(문법 없이 한 번에). 필드는 공통 필드만 쓴다(ADR-0009 — 장비 고유 필드는 이 표에 두지 않는다). */
export const BUILDER_PRESETS: readonly { readonly id: string; readonly label: string; readonly form: Partial<BuilderForm> }[] = [
  { id: 'top-src', label: '출발지 IP 상위 10', form: { op: 'count', dimensions: ['src_ip'], split: null, limit: 10 } },
  { id: 'top-sig', label: '공격명 상위 10', form: { op: 'count', dimensions: ['signature'], split: null, limit: 10 } },
  { id: 'device-trend', label: '장비별 시간 추이', form: { op: 'count', dimensions: ['device_id'], split: 'auto', limit: 8 } },
  { id: 'device-action', label: '장비 × 조치 교차표', form: { op: 'count', dimensions: ['device_id', 'action'], split: null, limit: 10 } },
  { id: 'total', label: '전체 건수', form: { op: 'count', dimensions: [], split: null } },
];

export const FIELD_PLACEHOLDER = '';

export function dimensionsOf(form: BuilderForm): readonly string[] {
  return form.dimensions.map((name) => name.trim()).filter((name) => name.length > 0).slice(0, MAX_DIMENSIONS);
}

export type ChartKind = 'tile' | 'bar' | 'matrix' | 'line';

/** 차트 추천(§4.3): 시간 축 → 선, 범주 1 → 막대, 범주 2 → 히트맵, 지표 하나·차원 0 → 숫자 타일. */
export function recommendChart(form: BuilderForm): ChartKind {
  if (form.split !== null) return 'line';
  const count = dimensionsOf(form).length;
  return count === 0 ? 'tile' : count === 1 ? 'bar' : 'matrix';
}

export const CHART_LABEL: Readonly<Record<ChartKind, string>> = { tile: '숫자 타일', bar: '막대', matrix: '교차표(히트맵)', line: '선(시간 추이)' };

/** 버킷을 다시 합칠 수 있는 지표(숫자 타일을 `time_series`로 물을 수 있는가). */
function reducible(op: MetricOp): op is 'count' | 'sum' | 'min' | 'max' {
  return op === 'count' || op === 'sum' || op === 'min' || op === 'max';
}

/** 고를 수 없는 지표면 이유, 고를 수 있으면 `null`. 화면은 이것으로 선택지를 끈다. */
export function opUnavailable(op: MetricOp, form: Pick<BuilderForm, 'dimensions' | 'split'>): string | null {
  if (op === 'avg' && form.split === null && dimensionsOf({ ...DEFAULT_BUILDER, ...form }).length === 0) {
    return '평균은 무엇별로 또는 시간 나눔이 있어야 한다(버킷 평균을 다시 평균 낼 수 없다).';
  }
  return null;
}

/** 수 필드만 합계·최소·최대·평균을 받는다(spec/ir/README.md 3.20). */
const NUMERIC: ReadonlySet<string> = new Set(['int32', 'int64', 'double']);

export function metricFieldCandidates(fields: readonly FieldDescriptor[], op: MetricOp): readonly FieldDescriptor[] {
  if (op === 'count') return [];
  return fields.filter((field) => field.aggregatable !== false && !field.type.endsWith('[]') && (op === 'distinct_count' || NUMERIC.has(field.type)));
}

/** 무엇별로 후보: 집계 가능 + 목록 타입이 아님(IR 4.15) + 시각이 아님(시각은 "시간으로 나눔"이 맡는다). */
export function dimensionCandidates(fields: readonly FieldDescriptor[]): readonly FieldDescriptor[] {
  return fields.filter((field) => field.aggregatable !== false && !field.type.endsWith('[]') && field.type !== 'timestamp');
}

export function rangeMs(range: TimeRange): { readonly fromMs: number; readonly toMs: number } {
  return { fromMs: Date.parse(range.from), toMs: Date.parse(range.to) };
}

/** 간격 자동: 버킷 360개 이하가 되는 가장 작은 롤업 단위. */
export function resolveInterval(split: SplitInterval, range: TimeRange): string {
  if (split !== 'auto') return split;
  const { fromMs, toMs } = rangeMs(range);
  return pickInterval(Math.max(1, toMs - fromMs), AUTO_SKIP);
}

/** 숫자 타일의 작은 추이 간격: 버킷 60개 안팎. */
function tileInterval(range: TimeRange): string {
  const { fromMs, toMs } = rangeMs(range);
  return pickInterval(Math.max(1, toMs - fromMs), AUTO_SKIP, 60);
}

function metricOf(form: BuilderForm): Record<string, unknown> {
  return form.op === 'count' ? { op: 'count', alias: VALUE_ALIAS } : { op: form.op, field: form.metricField, alias: VALUE_ALIAS };
}

/**
 * 고른 칸 → IR 집계. 모양은 `spec/ir/aggregation.schema.json`이 받는 필드만 만든다.
 *
 * @throws Error 칸이 비어 보낼 수 없을 때(이유를 화면에 그대로 보인다).
 */
export function toAggregation(form: BuilderForm, range: TimeRange, options: { readonly comparison?: boolean } = {}): AggregationSpec {
  if (form.op !== 'count' && form.metricField.trim().length === 0) {
    throw new Error(`${opLabel(form.op)}에는 대상 필드가 필요하다.`);
  }
  const unavailable = opUnavailable(form.op, form);
  if (unavailable !== null) throw new Error(unavailable);
  const dims = dimensionsOf(form);
  if (new Set(dims).size !== dims.length) throw new Error('무엇별로에 같은 필드를 두 번 골랐다.');
  const limit = options.comparison === true ? comparisonLimit(form) : clampLimit(form.limit);
  const metric = metricOf(form);
  if (form.split !== null) {
    return {
      kind: 'time_series',
      interval: resolveInterval(form.split, range),
      metrics: [metric],
      ...(dims.length > 0 ? { group_by: dims, limit } : {}),
    } as AggregationSpec;
  }
  if (dims.length === 0) {
    if (form.op === 'distinct_count') return { kind: 'distinct_count', field: form.metricField, approximate: true } as AggregationSpec;
    if (reducible(form.op)) return { kind: 'time_series', interval: tileInterval(range), metrics: [metric] } as AggregationSpec;
    throw new Error(opUnavailable('avg', { dimensions: [], split: null }) ?? '고를 수 없는 지표다.');
  }
  if (dims.length === 1) {
    return { kind: 'top_n', field: dims[0], metric, order: 'desc', limit } as AggregationSpec;
  }
  return { kind: 'group_by', fields: dims, metrics: [metric], sort: [{ key: VALUE_ALIAS, order: 'desc' }], limit: options.comparison === true ? CROSS_LIMIT * COMPARE_WIDEN : CROSS_LIMIT } as AggregationSpec;
}

/**
 * 지난 기간은 상위 N의 {@link COMPARE_WIDEN}배를 묻는다 — 지금 상위 N에 든 항목이 지난 기간에는 N 밖이었을 수 있어서다.
 * 같은 N만 물으면 그런 항목은 모두 "비교 불가"가 된다. 그래도 밖이면 "이전 상위 밖"으로 적는다(신규라고 하지 않는다).
 */
export const COMPARE_WIDEN = 5;

export function comparisonLimit(form: Pick<BuilderForm, 'limit' | 'split' | 'dimensions'>): number {
  if (form.split === null && dimensionsOf({ ...DEFAULT_BUILDER, ...form }).length === 2) return CROSS_LIMIT * COMPARE_WIDEN;
  // top_n 상한은 10000, time_series 계열 상한은 1000(aggregation.schema.json).
  return Math.min(1000, clampLimit(form.limit) * COMPARE_WIDEN);
}

export function clampLimit(limit: number): number {
  return Number.isFinite(limit) ? Math.min(100, Math.max(1, Math.round(limit))) : DEFAULT_BUILDER.limit;
}

export function opLabel(op: MetricOp): string {
  return METRIC_OPS.find((entry) => entry.value === op)?.label ?? op;
}

/** 지난 기간(대시보드·보고서와 같은 규칙). 시간 칸(`field`)은 그대로 둔다. */
export function previousTimeRange(range: TimeRange): TimeRange {
  const prev = comparisonRange(rangeMs(range));
  return { ...range, from: new Date(prev.fromMs).toISOString(), to: new Date(prev.toMs).toISOString() };
}

// ------------------------------------------------------------------ 결과 → 그릴 모양

export interface ResultRow {
  /** 차원 값들을 이은 열쇠(지난 기간과 맞추는 데 쓴다). */
  readonly key: string;
  /** 차원 칸 이름 → 값(검색으로 내려갈 때 조건으로 싣는다). */
  readonly dims: readonly { readonly field: string; readonly value: unknown }[];
  readonly value: number | null;
}

export interface SeriesShape {
  readonly key: string;
  readonly dims: readonly { readonly field: string; readonly value: unknown }[];
  readonly values: readonly (number | null)[];
}

export interface Shaped {
  readonly chart: ChartKind;
  readonly dimensionNames: readonly string[];
  /** 표 행(시계열이면 계열마다 기간 합계 — 합칠 수 없는 지표면 계열의 최댓값·최솟값). */
  readonly rows: readonly ResultRow[];
  /** 시계열: 버킷 시작 시각(ms)과 계열. */
  readonly bucketsMs: readonly number[];
  readonly bucketSpanMs: number;
  readonly series: readonly SeriesShape[];
  /** 숫자 타일 값(차원 0). */
  readonly total: number | null;
}

const KEY_SEP = '\u001f';

function numberOf(value: unknown): number | null {
  if (typeof value === 'number' && Number.isFinite(value)) return value;
  // int64는 글자로 올 수 있다(정밀도). 수로 읽을 수 있으면 읽는다.
  if (typeof value === 'string' && value.trim() !== '' && Number.isFinite(Number(value))) return Number(value);
  return null;
}

/** 버킷 값들을 지표에 맞게 하나로 합친다. 값이 하나도 없으면 `null`. */
export function reduceValues(op: MetricOp, values: readonly (number | null)[]): number | null {
  const known = values.filter((value): value is number => value !== null);
  if (known.length === 0) return op === 'count' || op === 'sum' ? 0 : null;
  switch (op) {
    case 'min':
      return Math.min(...known);
    case 'max':
    case 'avg': // 계열 대표값으로 최고 평균을 쓴다(평균의 평균을 내지 않는다).
    case 'distinct_count':
      return Math.max(...known);
    default:
      return known.reduce((sum, value) => sum + value, 0);
  }
}

/**
 * 응답 → 그릴 모양. 빈 시계열 버킷은 응답에 없으므로 기간·간격으로 버킷을 만들어 0으로 채운다(지표가 `count`·`sum`일 때만 0 —
 * 최소·최대·평균의 빈 버킷은 "값 없음"이라 `null`로 둔다, common.yaml §6).
 */
export function shapeResult(response: StatsResponse, form: BuilderForm, range: TimeRange): Shaped {
  const { columns, rows } = response.result;
  const bucketAt = columns.findIndex((column) => column.role === 'bucket');
  const dimCols = columns.map((column, at) => ({ column, at })).filter((entry) => entry.column.role === 'dimension');
  const metricAt = columns.findIndex((column) => column.role === 'metric');
  const dimensionNames = dimCols.map((entry) => entry.column.name);
  const chart = recommendChart(form);
  const dimsOf = (row: readonly unknown[]) => dimCols.map((entry) => ({ field: entry.column.name, value: row[entry.at] ?? null }));
  const keyOf = (row: readonly unknown[]) => dimCols.map((entry) => String(row[entry.at] ?? '')).join(KEY_SEP);

  if (bucketAt < 0) {
    const out = rows.map((row) => ({ key: keyOf(row), dims: dimsOf(row), value: numberOf(row[metricAt]) }));
    const total = dimCols.length === 0 ? (out[0]?.value ?? (form.op === 'count' ? 0 : null)) : null;
    return { chart, dimensionNames, rows: out, bucketsMs: [], bucketSpanMs: 0, series: [], total };
  }

  const interval = form.split === null ? tileInterval(range) : resolveInterval(form.split, range);
  const stepMs = intervalMs(interval);
  const { fromMs, toMs } = rangeMs(range);
  const bucketsMs: number[] = [];
  for (let at = Math.floor(fromMs / stepMs) * stepMs; at < toMs && bucketsMs.length < 2000; at += stepMs) bucketsMs.push(at);
  const indexOf = new Map(bucketsMs.map((at, index) => [at, index] as const));
  const zero = form.op === 'count' || form.op === 'sum' ? 0 : null;

  const bySeries = new Map<string, { dims: ResultRow['dims']; values: (number | null)[] }>();
  for (const row of rows) {
    const at = Date.parse(String(row[bucketAt] ?? ''));
    const index = indexOf.get(at);
    if (index === undefined) continue;
    const key = keyOf(row);
    const entry = bySeries.get(key) ?? { dims: dimsOf(row), values: bucketsMs.map(() => zero) };
    entry.values[index] = numberOf(row[metricAt]);
    bySeries.set(key, entry);
  }
  if (bySeries.size === 0 && dimCols.length === 0) bySeries.set('', { dims: [], values: bucketsMs.map(() => zero) });
  const series = [...bySeries.entries()].map(([key, entry]) => ({ key, dims: entry.dims, values: entry.values }));
  const tableRows = series
    .map((entry) => ({ key: entry.key, dims: entry.dims, value: reduceValues(form.op, entry.values) }))
    .sort((a, b) => (b.value ?? -Infinity) - (a.value ?? -Infinity));
  const total = dimCols.length === 0 ? (tableRows[0]?.value ?? null) : null;
  return { chart, dimensionNames, rows: tableRows, bucketsMs, bucketSpanMs: stepMs, series, total };
}

// ------------------------------------------------------------------ 지난 기간 대비

export interface RowChange {
  readonly previous: number | null;
  /** 지난 기간에 없던 항목. */
  readonly fresh: boolean;
  /** 지난 기간 결과가 상한에 꽉 찼고 그 안에 없었다 — 값이 작았을 뿐 0인지는 모른다. */
  readonly outside: boolean;
  readonly delta: number | null;
  /** 비교 값이 0이거나 없으면 `null`(0으로 나누지 않는다). */
  readonly percent: number | null;
}

/**
 * 지금 행과 지난 기간 행을 차원 값으로 맞춘다. 지난 기간 응답이 상위 N만 담았으면 거기 없는 행은 "신규"가 아니라 "모름"일 수 있다 —
 * 그래서 지난 기간 결과가 상한에 꽉 찼을 때는(`previousFull`) 없는 행을 신규라 하지 않고 비교 불가로 둔다.
 */
export function compareRows(current: readonly ResultRow[], previous: readonly ResultRow[], previousFull: boolean): ReadonlyMap<string, RowChange> {
  const before = new Map(previous.map((row) => [row.key, row.value] as const));
  const out = new Map<string, RowChange>();
  for (const row of current) {
    const has = before.has(row.key);
    const prev = has ? (before.get(row.key) ?? null) : previousFull ? null : 0;
    const fresh = !has && !previousFull;
    const delta = row.value !== null && prev !== null ? row.value - prev : null;
    const percent = delta !== null && prev !== null && prev !== 0 ? (delta / prev) * 100 : null;
    out.set(row.key, { previous: has ? prev : fresh ? 0 : null, fresh, outside: !has && previousFull, delta, percent });
  }
  return out;
}

/** 표의 "증감" 칸 글자: `▲ +120 (+12.0%)`, `신규`, `이전 상위 밖`, `비교 불가`. */
export function changeText(change: RowChange | undefined, format: (value: number) => string): string {
  if (change === undefined) return '—';
  if (change.fresh) return '신규';
  if (change.outside) return '이전 상위 밖';
  if (change.delta === null) return '비교 불가';
  if (change.delta === 0) return '– 0';
  const sign = change.delta > 0 ? '▲ +' : '▼ −';
  const pct = change.percent === null ? '' : ` (${change.percent >= 0 ? '+' : '−'}${Math.abs(change.percent).toFixed(1)}%)`;
  return `${sign}${format(Math.abs(change.delta))}${pct}`;
}

/** 가장 많이 늘어난 항목(타일 "가장 늘어남"). 늘어난 것이 없으면 `null`. */
export function biggestRise(rows: readonly ResultRow[], changes: ReadonlyMap<string, RowChange>): { readonly row: ResultRow; readonly change: RowChange } | null {
  let best: { row: ResultRow; change: RowChange } | null = null;
  for (const row of rows) {
    const change = changes.get(row.key);
    if (change === undefined || change.delta === null || change.delta <= 0) continue;
    if (best === null || (change.delta ?? 0) > (best.change.delta ?? 0)) best = { row, change };
  }
  return best;
}

/** 표에 보인 행의 합(합칠 수 있는 지표만). */
export function sumRows(op: MetricOp, rows: readonly ResultRow[]): number | null {
  if (op !== 'count' && op !== 'sum') return null;
  return rows.reduce((sum, row) => sum + (row.value ?? 0), 0);
}
