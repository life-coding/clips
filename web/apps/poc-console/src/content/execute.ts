/**
 * 위젯 하나의 여러 질의(J15, spec/content/README.md §4.21·§4.22·§4.25·§4.26·§4.28) — 보조 질의·`then`·`bind`·`time.anchor`·
 * 기준선·지난주·데이터 시작. 모든 질의는 화면의 질의 줄(동시 8개, 같은 질의 한 번 — SC-N4)을 지난다.
 *
 * - 순서: `then`·`anchor`가 가리키는 질의를 먼저, 서로 기대지 않는 질의는 함께(깊이 2까지 — V21).
 * - `then`: 앞 결과의 칸 값만(사용자 입력·주소를 조건으로 꿰지 않는다, SC2-N4). 값이 0개면 그 질의를 **보내지 않고** 빈 결과.
 *   값이 `limit`을 넘었거나 앞 결과가 잘렸으면 "상위 N개만 계산"(SC2-R9).
 * - `bind`: 화면 인자 값을 정한 필드에 `eq`. 값이 없으면 그 질의를 보내지 않는다.
 * - 화면 조건: §4.2 5번(장비)·7번(보기 유형)은 모든 질의에, 6·8번(인자·알약)은 원천은 자리의 칸, 보조 질의는 `input_fields[id]`(없으면 붙이지 않는다).
 * - 위젯 안 시계열 질의는 같은 간격(원천 기준 사다리), 행 추이 질의만 버킷 48개 이하로 따로.
 * - 캐시(§4.28): 기준선·데이터 시작 1시간, 지난주 최소 300초. 화면 메모리(탭·사용자마다).
 */
import { ApiError, PROBLEM_TYPES, queryStats, searchLogs, type ContentStatsSource, type ContentWidget, type ContentWidgetInput, type StatsRequest, type Viz } from '@web/api-client';
import { baselineRange, dataStartOf, dataStartRange, lastWeekRange, withDefaults } from './compute/baseline.ts';
import { anchorRange, anchorWindow, type AnchorSpec, type AnchorWindow } from './compute/phase.ts';
import { keyOf } from './compute/rows.ts';
import { ROW_TREND_MAX_BUCKETS } from './compute/week.ts';
import {
  andNodes,
  composeFilter,
  nextInterval,
  pickInterval,
  statsRows,
  toLiteral,
  type DynamicConditions,
  type IrNode,
  type ParamFields,
  type ResolvedRange,
  type ResultRow,
} from './model.ts';
import { isAbortError, type QueryQueue } from './queue.ts';
import { bucketZoneFor } from './report.ts';
import type { ContentBoard } from '@web/api-client';

/** then 기본 상한(§4.21). */
export const THEN_LIMIT = 1000;
/** 기준선·데이터 시작 캐시(1시간), 지난주 최소 간격(300초). */
const BASELINE_TTL_MS = 3_600_000;
const LAST_WEEK_MIN_MS = 300_000;

/** 질의 하나의 결과. */
export interface QueryResult {
  readonly rows: readonly ResultRow[] | null;
  /** 실패(보조 질의). 원천 실패는 위젯 오류로 던진다. */
  readonly error: unknown;
  /** 보내지 않은 이유: `then` 빈 값(빈 결과로 본다), 인자 없음, 기준 행 없음. */
  readonly skipped: 'empty_then' | 'no_param' | 'no_anchor' | null;
  /** 결과가 잘렸다(실행 계층 상한 또는 `then` 상한) — 발에 "상위 N개만 계산". */
  readonly truncated: boolean;
  /** 이 질의의 시계열 간격(시계열일 때). */
  readonly interval: string | null;
  /** 이 질의의 기간. */
  readonly range: ResolvedRange;
}

export interface BaselineData {
  /** 기준선 질의(1시간 시계열) 행. 실패면 `null`. */
  readonly hourly: readonly ResultRow[] | null;
  /** 지난주 행(원천과 같은 모양). 끄거나 실패면 `null`. */
  readonly lastWeek: readonly ResultRow[] | null;
  /** 보기의 데이터 시작(ms). 실패면 `undefined`, 데이터 없음이면 `null`. */
  readonly dataStartMs: number | null | undefined;
  /** 기준선·데이터 시작 질의가 실패했다(띠 없이 "평소 범위를 읽지 못했습니다"). */
  readonly failed: boolean;
}

export interface MultiResult {
  readonly main: QueryResult;
  readonly inputs: ReadonlyMap<string, QueryResult>;
  readonly anchor: AnchorWindow | null | undefined;
  readonly baseline: BaselineData | null;
  /** "상위 N개만 계산"(then 상한·앞 결과 잘림). */
  readonly limitedTo: number | null;
}

/** 원천도 질의 하나로 본 모양. */
interface QuerySpec {
  readonly id: string;
  readonly kind: 'stats' | 'search';
  readonly request: Readonly<Record<string, unknown>>;
  readonly autoInterval: boolean;
  readonly then: readonly ThenSpec[];
  readonly bind: readonly { readonly param: string; readonly field: string }[];
  readonly anchor: AnchorSpec | null;
  /** S12 되돌아보기(ms, README §4.29): 질의 기간 = [to − max(lookback, 화면 기간), to). 없으면 `null`. */
  readonly lookbackMs: number | null;
}

interface ThenSpec {
  readonly input: string;
  readonly column: string;
  readonly field: string;
  readonly type: 'string' | 'int64' | 'double' | 'bool' | 'ip' | 'country' | 'timestamp';
  readonly limit?: number;
}

/** `time.lookback`(1d~90d) → ms. 모양이 아니면 `null`. */
export function lookbackOf(time: unknown): number | null {
  if (typeof time !== 'object' || time === null) return null;
  const lookback = (time as Record<string, unknown>)['lookback'];
  const match = typeof lookback === 'string' ? /^([1-9][0-9]?)d$/.exec(lookback) : null;
  return match === null ? null : Number(match[1]) * 86_400_000;
}

function anchorOf(time: unknown): AnchorSpec | null {
  if (typeof time !== 'object' || time === null) return null;
  const anchor = (time as Record<string, unknown>)['anchor'];
  return typeof anchor === 'object' && anchor !== null ? (anchor as AnchorSpec) : null;
}

/** 원천 + 보조 질의 → 질의 목록(원천이 `main`). */
export function querySpecs(source: ContentStatsSource): QuerySpec[] {
  const main: QuerySpec = {
    id: 'main',
    kind: 'stats',
    request: source.request,
    autoInterval: source.auto_interval,
    then: (source.then ?? []) as unknown as ThenSpec[],
    bind: source.bind ?? [],
    anchor: anchorOf(source.time),
    lookbackMs: lookbackOf(source.time),
  };
  const inputs = (source.inputs ?? []).map(
    (input: ContentWidgetInput): QuerySpec => ({
      id: input.id,
      kind: input.kind,
      request: input.request,
      autoInterval: input.auto_interval,
      then: input.then as unknown as ThenSpec[],
      bind: input.bind,
      anchor: anchorOf(input.time),
      lookbackMs: lookbackOf(input.time),
    }),
  );
  return [main, ...inputs];
}

/** 질의가 기다리는 다른 질의(`then`·`anchor`). */
export function dependsOn(spec: QuerySpec): string[] {
  return [...new Set([...spec.then.map((entry) => entry.input), ...(spec.anchor === null ? [] : [spec.anchor.input])])].filter((id) => id !== spec.id);
}

/** 보내는 순서(단계별 묶음). 순환이면 남은 것을 마지막 묶음으로(server·생성기가 막는다 — 화면은 멈추지 않게). */
export function querySteps(specs: readonly QuerySpec[]): QuerySpec[][] {
  const done = new Set<string>();
  const left = [...specs];
  const steps: QuerySpec[][] = [];
  while (left.length > 0) {
    const ready = left.filter((spec) => dependsOn(spec).every((id) => done.has(id) || !specs.some((other) => other.id === id)));
    const step = ready.length > 0 ? ready : [...left];
    steps.push(step);
    for (const spec of step) {
      done.add(spec.id);
      left.splice(left.indexOf(spec), 1);
    }
  }
  return steps;
}

/**
 * `then` 값: 앞 결과의 칸 값을 결과 순서대로, 중복·`null`을 빼고 앞에서 limit개. 잘렸는가(값이 limit보다 많음 또는 앞 결과 잘림)도 준다.
 */
export function thenValues(rows: readonly ResultRow[], then: ThenSpec, previousTruncated: boolean): { readonly node: IrNode | null; readonly truncated: boolean } {
  const limit = Math.min(then.limit ?? THEN_LIMIT, THEN_LIMIT);
  const seen = new Set<string>();
  const literals: { type: string; value: unknown }[] = [];
  let more = false;
  for (const row of rows) {
    const value = row[then.column];
    const key = keyOf(value);
    if (key === null || seen.has(key)) continue;
    const literal = toLiteral(then.type, typeof value === 'string' ? value : String(value));
    if (literal === null) continue;
    seen.add(key);
    if (literals.length >= limit) {
      more = true;
      break;
    }
    literals.push(literal);
  }
  if (literals.length === 0) return { node: null, truncated: previousTruncated || more };
  return { node: { op: 'in', field: then.field, values: literals }, truncated: previousTruncated || more };
}

/** 그 질의의 시계열 집계(있으면). */
function timeSeriesOf(request: Readonly<Record<string, unknown>>): Record<string, unknown> | null {
  const aggregation = request['aggregation'];
  return typeof aggregation === 'object' && aggregation !== null && (aggregation as Record<string, unknown>)['kind'] === 'time_series'
    ? (aggregation as Record<string, unknown>)
    : null;
}

function timeRange(range: ResolvedRange): { from: string; to: string; field: 'event_time' } {
  return { from: new Date(range.fromMs).toISOString(), to: new Date(range.toMs).toISOString(), field: 'event_time' };
}

function isUnsupported(error: unknown): boolean {
  return error instanceof ApiError && error.problem?.type === PROBLEM_TYPES.unsupportedCapability;
}

/** FX12: 보고서 보드의 시계열에는 시스템 시간대를 버킷 원점으로 넣는다(report.ts `bucketZoneFor`, spec/content README §4.3). */
function withBucketZone(series: Record<string, unknown>, board: Pick<ContentBoard, 'menu'>): Record<string, unknown> {
  const zone = bucketZoneFor(board);
  return zone === null ? series : { ...series, time_zone: zone };
}

export interface MultiInputs {
  readonly widget: ContentWidget;
  readonly board: Pick<ContentBoard, 'params' | 'device_types' | 'menu'>;
  readonly conditions: DynamicConditions;
  readonly paramFields: ParamFields;
  readonly queue: QueryQueue;
  readonly range: ResolvedRange;
  readonly maxBuckets: number;
  /** 보기 유형 조건(§4.2 7번, `global` 자리면 `null`). */
  readonly typeNode: IrNode | null;
  /** 보조 질의마다 이 자리의 알약 조건(`input_fields[id].filter_fields`로 고른 것). 없으면 붙이지 않는다. */
  readonly inputPills: Readonly<Record<string, readonly IrNode[]>>;
  /** 보조 질의마다 인자 필드(`input_fields[id].param_fields`). 없으면 인자를 붙이지 않는다. */
  readonly inputParamFields: Readonly<Record<string, ParamFields>>;
  readonly nowMs: number;
  readonly cacheKey: string;
}

/** 보조 질의의 동적 조건: 장비 + 보기 유형 + 그 질의의 알약(§4.21). */
function inputConditions(inputs: MultiInputs, id: string): { conditions: DynamicConditions; paramFields: ParamFields } {
  if (id === 'main') return { conditions: inputs.conditions, paramFields: inputs.paramFields };
  const pills = inputs.inputPills[id] ?? [];
  const params = inputs.inputParamFields[id];
  // input_fields가 없으면(S11 전 server) 인자를 붙이지 않는다 — 인자마다 빈 필드 목록.
  const none: Record<string, readonly string[]> = Object.fromEntries(inputs.board.params.map((param) => [param.name, []]));
  return {
    conditions: { device: inputs.conditions.device, params: inputs.conditions.params, extra: [...(inputs.typeNode === null ? [] : [inputs.typeNode]), ...pills] },
    paramFields: params ?? none,
  };
}

/**
 * 원천·보조 질의를 순서대로 보낸다. 원천 실패는 던지고, 보조 질의 실패는 그 결과에 담는다.
 * `interval`은 원천 기준(자동 간격이면 기간 사다리로 고른 값) — 모든 시계열 질의에 같게 쓰고, 행 추이 질의(`rowTrendInput`)만 48개 이하로.
 */
export async function runQueries(inputs: MultiInputs, signal: AbortSignal, interval: string | null, rowTrendInput: string | null): Promise<MultiResult> {
  const source = inputs.widget.source;
  if (source.kind !== 'stats') throw new Error('집계 원천이 아니다');
  const specs = querySpecs(source);
  const results = new Map<string, QueryResult>();
  let limitedTo: number | null = null;
  let anchor: AnchorWindow | null | undefined;

  const runOne = async (spec: QuerySpec): Promise<void> => {
    let range = inputs.range;
    // 기준 행(§4.25): 그 질의(검색) 첫 행의 시각 칸으로 기간을 정한다. 행이 없으면 보내지 않는다.
    if (spec.anchor !== null) {
      const base = results.get(spec.anchor.input);
      const window = anchorWindow(spec.anchor, base?.rows?.[0], inputs.nowMs);
      if (spec.id === 'main' || anchor === undefined) anchor = window;
      if (window === null) {
        results.set(spec.id, { rows: [], error: null, skipped: 'no_anchor', truncated: false, interval: null, range });
        return;
      }
      range = anchorRange(window, spec.anchor.part, inputs.nowMs);
    }
    // S12 되돌아보기: 시계열이 아닌 질의만(시계열은 x축이 화면 기간과 어긋난다 — V29).
    if (spec.lookbackMs !== null && timeSeriesOf(spec.request) === null) {
      range = { fromMs: range.toMs - Math.max(spec.lookbackMs, range.toMs - range.fromMs), toMs: range.toMs };
    }
    const extra: IrNode[] = [];
    let truncated = false;
    for (const then of spec.then) {
      const previous = results.get(then.input);
      const { node, truncated: cut } = thenValues(previous?.rows ?? [], then, previous?.truncated ?? false);
      if (cut) {
        truncated = true;
        limitedTo = Math.min(then.limit ?? THEN_LIMIT, THEN_LIMIT);
      }
      if (node === null) {
        results.set(spec.id, { rows: [], error: null, skipped: 'empty_then', truncated, interval: null, range });
        return;
      }
      extra.push(node);
    }
    for (const bind of spec.bind) {
      const literal = inputs.conditions.params.get(bind.param);
      if (literal === undefined) {
        results.set(spec.id, { rows: null, error: null, skipped: 'no_param', truncated: false, interval: null, range });
        return;
      }
      extra.push({ op: 'eq', field: bind.field, value: { type: literal.type, value: literal.value } });
    }
    const { conditions, paramFields } = inputConditions(inputs, spec.id);
    const filter = andNodes([composeFilter(spec.request['filter'], inputs.board, conditions, paramFields), ...extra]);
    const series = timeSeriesOf(spec.request);
    let useInterval: string | null = null;
    if (series !== null) {
      const written = typeof series['interval'] === 'string' ? series['interval'] : null;
      if (spec.id === rowTrendInput) useInterval = pickInterval(range.toMs - range.fromMs, new Set(), ROW_TREND_MAX_BUCKETS);
      else if (spec.anchor !== null && spec.autoInterval) useInterval = pickInterval(range.toMs - range.fromMs, new Set(), inputs.maxBuckets);
      else useInterval = spec.autoInterval || interval !== null ? (interval ?? written) : written;
    }
    const { filter: _drop, aggregation, ...rest } = spec.request;
    void _drop;
    const body =
      spec.kind === 'stats'
        ? { ir: { ...rest, time_range: timeRange(range), ...(filter === undefined ? {} : { filter }), aggregation: series === null ? aggregation : withBucketZone({ ...series, interval: useInterval }, inputs.board) } }
        : { ir: { ...rest, ...(aggregation === undefined ? {} : { aggregation }), time_range: timeRange(range), ...(filter === undefined ? {} : { filter }) } };
    try {
      if (spec.kind === 'stats') {
        const response = await inputs.queue.run(JSON.stringify(body), (taskSignal) => queryStats(body as StatsRequest, { signal: taskSignal }), signal);
        results.set(spec.id, { rows: statsRows(response.result), error: null, skipped: null, truncated: truncated || response.meta.truncated, interval: useInterval, range });
      } else {
        const response = await inputs.queue.run(JSON.stringify(body), (taskSignal) => searchLogs(body as never, { signal: taskSignal }), signal);
        results.set(spec.id, { rows: response.rows.map((row) => row.fields), error: null, skipped: null, truncated: truncated || response.meta.truncated, interval: null, range });
      }
    } catch (cause) {
      if (isAbortError(cause) || spec.id === 'main') throw cause;
      results.set(spec.id, { rows: null, error: cause, skipped: null, truncated: false, interval: useInterval, range });
    }
  };

  for (const step of querySteps(specs)) await Promise.all(step.map(runOne));
  const main = results.get('main');
  if (main === undefined) throw new Error('원천 결과가 없다');
  const others = new Map([...results].filter(([id]) => id !== 'main'));
  return { main, inputs: others, anchor, baseline: null, limitedTo };
}

/** 원천 간격: 자동이면 기간 사다리, 엔진이 거절하면 다음 칸(§4.3). */
export async function runWithInterval(inputs: MultiInputs, signal: AbortSignal, rowTrendInput: string | null): Promise<MultiResult> {
  const source = inputs.widget.source;
  if (source.kind !== 'stats') throw new Error('집계 원천이 아니다');
  const series = timeSeriesOf(source.request);
  const written = series !== null && typeof series['interval'] === 'string' ? series['interval'] : null;
  const anyAuto = source.auto_interval || (source.inputs ?? []).some((input) => input.auto_interval && input.id !== rowTrendInput);
  const span = inputs.range.toMs - inputs.range.fromMs;
  const skip = new Set<string>();
  let interval = anyAuto ? pickInterval(span, skip, inputs.maxBuckets) : written;
  for (let attempt = 0; attempt < 5; attempt += 1) {
    try {
      return await runQueries(inputs, signal, interval, rowTrendInput);
    } catch (cause) {
      const next = interval === null ? null : nextInterval(interval);
      if (!anyAuto || !isUnsupported(cause) || next === null || interval === null) throw cause;
      skip.add(interval);
      interval = next;
    }
  }
  return runQueries(inputs, signal, interval, rowTrendInput);
}

// --- 기준선 ------------------------------------------------------------------------------------------------------

interface Cached<T> {
  readonly at: number;
  readonly value: Promise<T>;
}
const baselineCache = new Map<string, Cached<readonly ResultRow[]>>();
const dataStartCache = new Map<string, Cached<number | null>>();
const lastWeekCache = new Map<string, { readonly at: number; readonly rows: readonly ResultRow[] }>();
const CACHE_MAX = 256;

function remember<T>(cache: Map<string, T>, key: string, value: T): void {
  cache.delete(key);
  cache.set(key, value);
  while (cache.size > CACHE_MAX) {
    const oldest = cache.keys().next().value;
    if (oldest === undefined) break;
    cache.delete(oldest);
  }
}

/** 테스트용. */
export function forgetBaselineCache(): void {
  baselineCache.clear();
  dataStartCache.clear();
  lastWeekCache.clear();
}

/** 기준선 질의의 집계: 원천이 시계열이면 간격만 1h, 아니면 원천 지표를 그대로 둔 1시간 시계열(§4.22). */
export function hourlyAggregation(aggregation: unknown): Record<string, unknown> {
  const node = (typeof aggregation === 'object' && aggregation !== null ? aggregation : {}) as Record<string, unknown>;
  if (node['kind'] === 'time_series') return { ...node, interval: '1h' };
  const metrics = Array.isArray(node['metrics']) ? node['metrics'] : [{ op: 'count' }];
  return { kind: 'time_series', interval: '1h', metrics };
}

/** 데이터 시작 질의(보기마다 하나 — 조건 = §4.2 1·7번만). 1시간 기억. */
export function loadDataStart(board: Pick<ContentBoard, 'device_types'>, typeNode: IrNode | null, queue: QueryQueue, nowMs: number, signal: AbortSignal): Promise<number | null> {
  const boardNode: IrNode | null =
    board.device_types.length === 0 ? null : { op: 'in', field: 'device_type', values: board.device_types.map((type) => ({ type: 'int64', value: type.code })) };
  const filter = andNodes([boardNode, typeNode]);
  const key = JSON.stringify(filter ?? null);
  const cached = dataStartCache.get(key);
  if (cached !== undefined && nowMs - cached.at < BASELINE_TTL_MS) return cached.value;
  const range = dataStartRange(nowMs);
  const body: StatsRequest = {
    ir: { version: 'v0', time_range: timeRange(range), ...(filter === undefined ? {} : { filter }), aggregation: { kind: 'time_series', interval: '1d', metrics: [{ op: 'count' }] } },
  } as StatsRequest;
  const value = queue.run(`data-start:${key}`, (taskSignal) => queryStats(body, { signal: taskSignal }), signal).then((response) => dataStartOf(statsRows(response.result)));
  value.catch(() => dataStartCache.delete(key));
  remember(dataStartCache, key, { at: nowMs, value });
  return value;
}

/** 기준선 + 지난주 + 데이터 시작(§4.22). 원천 결과와 따로 실패한다(값은 그리고 띠만 뺀다). */
export async function loadBaseline(inputs: MultiInputs, viz: Viz, interval: string | null, signal: AbortSignal): Promise<BaselineData | null> {
  const source = inputs.widget.source;
  const baseline = 'baseline' in viz && viz.baseline !== undefined ? withDefaults(viz.baseline) : null;
  if (baseline === null || source.kind !== 'stats' || source.request['source'] !== undefined) return null;
  const filter = composeFilter(source.request['filter'], inputs.board, inputs.conditions, inputs.paramFields);
  const { filter: _drop, aggregation, ...rest } = source.request;
  void _drop;
  const hourRange = baselineRange(inputs.range.fromMs, inputs.range.toMs, baseline.weeks);
  const hourlyBody = { ir: { ...rest, time_range: timeRange(hourRange), ...(filter === undefined ? {} : { filter }), aggregation: hourlyAggregation(aggregation) } } as StatsRequest;
  const hourlyKey = JSON.stringify(hourlyBody);
  const cachedHourly = baselineCache.get(hourlyKey);
  let hourly: Promise<readonly ResultRow[]>;
  if (cachedHourly !== undefined && inputs.nowMs - cachedHourly.at < BASELINE_TTL_MS) hourly = cachedHourly.value;
  else {
    hourly = inputs.queue.run(hourlyKey, (taskSignal) => queryStats(hourlyBody, { signal: taskSignal }), signal).then((response) => statsRows(response.result));
    hourly.catch(() => baselineCache.delete(hourlyKey));
    remember(baselineCache, hourlyKey, { at: inputs.nowMs, value: hourly });
  }
  let lastWeek: Promise<readonly ResultRow[] | null> = Promise.resolve(null);
  if (baseline.last_week) {
    const remembered = lastWeekCache.get(inputs.cacheKey);
    if (remembered !== undefined && inputs.nowMs - remembered.at < LAST_WEEK_MIN_MS) lastWeek = Promise.resolve(remembered.rows);
    else {
      const range = lastWeekRange(inputs.range.fromMs, inputs.range.toMs);
      const series = timeSeriesOf(source.request);
      const body = {
        ir: { ...rest, time_range: timeRange(range), ...(filter === undefined ? {} : { filter }), aggregation: series === null ? aggregation : { ...series, interval } },
      } as StatsRequest;
      lastWeek = inputs.queue
        .run(JSON.stringify(body), (taskSignal) => queryStats(body, { signal: taskSignal }), signal)
        .then((response) => {
          const rows = statsRows(response.result);
          remember(lastWeekCache, inputs.cacheKey, { at: inputs.nowMs, rows });
          return rows;
        })
        // 지난주 실패는 선·배지 없이 그린다(발 문구 없음 — 덜 중요, §4.28).
        .catch((cause: unknown) => {
          if (isAbortError(cause)) throw cause;
          return null;
        });
    }
  }
  const dataStart = loadDataStart(inputs.board, inputs.typeNode, inputs.queue, inputs.nowMs, signal);
  const [hourlyResult, lastWeekRows, startResult] = await Promise.all([
    hourly.then((rows) => ({ rows, error: null as unknown }), (error: unknown) => ({ rows: null, error })),
    lastWeek,
    dataStart.then((value) => ({ value, error: null as unknown }), (error: unknown) => ({ value: undefined, error })),
  ]);
  if (isAbortError(hourlyResult.error) || isAbortError(startResult.error)) throw hourlyResult.error ?? startResult.error;
  return {
    hourly: hourlyResult.rows,
    lastWeek: lastWeekRows,
    dataStartMs: startResult.value,
    failed: hourlyResult.error !== null || startResult.error !== null,
  };
}
