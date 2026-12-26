/**
 * 위젯 하나의 데이터(J14). 위젯 원천(`source.kind`)에 맞는 실행 API를 **직접** 부른다(SC-D6, spec/content/README.md §6):
 * `stats` → `POST /api/v1/stats/query`, `search` → `POST /api/v1/logs/search`, `device_status` → `GET /api/v1/devices/status`,
 * `alerts`(CC1) → `GET /api/v1/alerts`(요청마다 하나, 받은 행을 합친다 — README §4.35).
 *
 * - 질의는 화면의 줄(QueryQueue, 동시 8개·같은 질의 한 번)을 지난다(SC-N4).
 * - `auto_interval`: 기간 길이로 간격을 고르고(§4.3), 엔진이 그 간격을 거절하면(`unsupported-capability`) 사다리의 다음 칸으로 다시 보낸다.
 * - `compare: previous_period`: 같은 질의를 앞 기간으로 한 번 더(§4.3). 비교 질의가 실패해도 지금 값은 보인다("비교 불가").
 *   앞 기간은 보고서 화면이면 달력 단위(RP-D4), 그 밖은 같은 길이 바로 앞이다(report.ts `compareRangeFor`, J40).
 * - 새로고침: 자리의 `refresh_s`초마다. 0이면 사용자가 누를 때만. **탭이 숨겨지면 멈추고**(SC-N3) 다시 보이면 곧바로 새로 읽는다.
 * - 막힌 위젯(화면 꺼짐·사용 불가·필수 인자 없음)은 질의하지 않는다(content.yaml "사용 가능 여부", SC-D4).
 *
 * 정리: 화면을 떠나거나 조건이 바뀌면 진행 중 요청을 끊고 타이머를 지운다.
 */
import { useEffect, useRef, useState, useSyncExternalStore } from 'react';
import {
  ApiError,
  PROBLEM_TYPES,
  listAlerts,
  summarizeAlerts,
  listDeviceOutages,
  listDeviceReceiveStatus,
  queryStats,
  type Alert,
  type ContentAlertsSource,
  type ContentAlertSummarySource,
  searchLogs,
  type ContentBoard,
  type ContentWidget,
  type SearchMeta,
  type StatsMeta,
} from '@web/api-client';
import {
  buildSearchRequest,
  buildStatsRequest,
  intervalMs,
  nextInterval,
  pickInterval,
  resolveRange,
  sourceInterval,
  statsRows,
  type BoardUrlState,
  type DynamicConditions,
  type ParamFields,
  type ResolvedRange,
  type ResultRow,
} from './model.ts';
import { isAbortError, type QueryQueue } from './queue.ts';
import { bucketZoneFor, compareRangeFor } from './report.ts';
import { loadBaseline, runWithInterval, type BaselineData, type QueryResult } from './execute.ts';
import type { AnchorWindow } from './compute/phase.ts';
import { readViz } from '@web/api-client';
import type { IrNode } from './model.ts';

export interface WidgetData {
  readonly rows: readonly ResultRow[];
  /** 이전 기간 결과(`compare: previous_period`). 비교 질의가 실패했거나 비교하지 않으면 `null`. */
  readonly previous: readonly ResultRow[] | null;
  /** 실제로 쓴 시계열 간격. 시계열이 아니면 `null`. */
  readonly interval: string | null;
  /** 질의한 기간(상대 기간을 푼 값). 시계열 빈 버킷 채우기·초당 값·드릴다운이 쓴다. */
  readonly range: ResolvedRange;
  readonly meta: StatsMeta | SearchMeta | null;
  readonly fetchedAt: number;
  /** 받은 행이 전부가 아니다(장비 상태 `page.has_more`, 실행 계층 `meta.truncated`). 숫자는 "N+"로, 표는 발에 적는다. */
  readonly truncated: boolean;
  /** S11 보조 질의 결과(id → 결과). 없으면 빈 표. */
  readonly aux?: ReadonlyMap<string, QueryResult>;
  /** S11 기준 행 구간(`time.anchor`). 기준 행이 없으면 `null`, 기준 시각이 없는 위젯이면 `undefined`. */
  readonly anchor?: AnchorWindow | null;
  /** S11 기준선·지난주·데이터 시작. 기준선 없는 위젯이면 `null`. */
  readonly baseline?: BaselineData | null;
  /** S11 "상위 N개만 계산"(then 상한·앞 결과 잘림). */
  readonly limitedTo?: number | null;
  /** S12 화면 기간(되돌아보기로 `range`가 길어졌을 때 `within_range`가 쓴다). 없으면 `range`. */
  readonly screenRange?: ResolvedRange;
  /** 시계열 버킷의 원점 시간대(FX12 — 보고서 보드는 시스템 시간대, 질의에 넣은 값). 없거나 `null`이면 UTC 내림. */
  readonly zone?: string | null;
}

/** 자리 조건 중 S11 보조 질의에 쓰는 것(BoardGrid가 만든다, README §4.21). */
export interface SlotQueryParts {
  /** §4.2 7번(보기 유형). `global` 자리·통합 보기면 `null`. */
  readonly typeNode: IrNode | null;
  /** 같은 7번의 유형 코드 — 장비 상태 원천은 IR 대신 API 인자 `device_type_code`로 받는다(H37). 없으면 모든 유형. */
  readonly typeCodes?: readonly number[] | null;
  /** 보조 질의마다 붙는 알약 조건(`input_fields[id].filter_fields`로 고른 것). */
  readonly inputPills: Readonly<Record<string, readonly IrNode[]>>;
  /** 보조 질의마다 인자 필드(`input_fields[id].param_fields`). 없으면 인자를 붙이지 않는다. */
  readonly inputParamFields: Readonly<Record<string, ParamFields>>;
}

export interface WidgetLoad {
  readonly data: WidgetData | null;
  readonly error: unknown;
  readonly loading: boolean;
  /**
   * `data`가 지금 조건(기간·장비·알약…)이 아니라 바로 앞 조건의 결과다 — 새 결과가 오는 중이다. 화면은 흐리게 그려
   * 앞 기간·앞 장비의 숫자를 지금 값으로 읽지 않게 한다. 같은 조건의 주기 갱신 중에는 거짓이다.
   */
  readonly stale: boolean;
}

export interface WidgetDataInputs {
  readonly widget: ContentWidget;
  readonly board: ContentBoard;
  readonly state: BoardUrlState;
  readonly conditions: DynamicConditions;
  /** 질의하지 않는다(화면 꺼짐·사용 불가·필수 인자 없음). */
  readonly blocked: boolean;
  readonly refreshSeconds: number;
  readonly queue: QueryQueue;
  /** 바뀌면 곧바로 다시 읽는다(사용자의 "새로 고침"). */
  readonly reloadToken: number;
  /** 카드 하나만 다시 읽기(J26 "다시 시도"). 화면 전체 새로고침(`reloadToken`)과 따로. */
  readonly retryToken?: number;
  /** 자리의 `param_fields`(S8). 없으면 인자 `fields` 전체. */
  readonly paramFields: ParamFields;
  /** 자동 간격이 고를 버킷 수 상한(막대는 96, 그 밖 360). */
  readonly maxBuckets: number;
  /** S11 보조 질의·기준선용 자리 조건. 없으면 보기 유형 없음·보조 질의에 알약 없음. */
  readonly slot?: SlotQueryParts;
}

/** S11 여러 질의 경로를 써야 하는 위젯(보조 질의·then·bind·기준 시각·기준선). */
export function needsMulti(widget: ContentWidget): boolean {
  const source = widget.source;
  if (source.kind !== 'stats') return false;
  const viz = readViz(widget.viz);
  return (
    (source.inputs?.length ?? 0) > 0 ||
    (source.then?.length ?? 0) > 0 ||
    (source.bind?.length ?? 0) > 0 ||
    (source.time ?? null) !== null ||
    (viz !== null && 'baseline' in viz && viz.baseline !== undefined)
  );
}

async function fetchMulti(inputs: WidgetDataInputs, range: ResolvedRange, signal: AbortSignal): Promise<WidgetData> {
  const { widget, board, conditions, queue, paramFields, maxBuckets, state } = inputs;
  const source = widget.source;
  if (source.kind !== 'stats') throw new Error('집계 원천이 아니다');
  const viz = readViz(widget.viz);
  const rowTrendInput = viz !== null && viz.kind === 'top_table' ? (viz.row_trend?.input ?? null) : null;
  const multi = {
    widget,
    board,
    conditions,
    paramFields,
    queue,
    range,
    maxBuckets,
    typeNode: inputs.slot?.typeNode ?? null,
    inputPills: inputs.slot?.inputPills ?? {},
    inputParamFields: inputs.slot?.inputParamFields ?? {},
    nowMs: sharedNow(),
    cacheKey: `${board.id}|${widget.id}|${JSON.stringify(state)}|${JSON.stringify(conditions.extra ?? [])}`,
  };
  const result = await runWithInterval(multi, signal, rowTrendInput);
  const baseline = viz === null ? null : await loadBaseline(multi, viz, result.main.interval, signal);
  let previous: ResultRow[] | null = null;
  if (source.compare === 'previous_period' && result.main.rows !== null && (source.then?.length ?? 0) === 0 && (source.bind?.length ?? 0) === 0) {
    const before = buildStatsRequest(source, board, conditions, compareRangeFor(board, range), result.main.interval, paramFields, bucketZoneFor(board));
    try {
      const old = await queue.run(JSON.stringify(before), (taskSignal) => queryStats(before, { signal: taskSignal }), signal);
      previous = statsRows(old.result);
    } catch (cause) {
      if (isAbortError(cause)) throw cause;
      previous = null;
    }
  }
  return {
    rows: result.main.rows ?? [],
    previous,
    interval: result.main.interval,
    range: result.main.range,
    meta: null,
    fetchedAt: Date.now(),
    truncated: result.main.truncated,
    aux: result.inputs,
    anchor: result.anchor,
    baseline,
    limitedTo: result.limitedTo,
    screenRange: range,
    zone: bucketZoneFor(board),
  };
}

/** 탭이 보이는가(`document.visibilityState`). */
export function usePageVisible(): boolean {
  return useSyncExternalStore(
    (notify) => {
      document.addEventListener('visibilitychange', notify);
      return () => document.removeEventListener('visibilitychange', notify);
    },
    () => document.visibilityState !== 'hidden',
    () => true,
  );
}

function isUnsupported(error: unknown): boolean {
  return error instanceof ApiError && error.problem?.type === PROBLEM_TYPES.unsupportedCapability;
}

/** 엔진이 거절한 간격을 건너뛰며 다시 보내는 횟수 상한. 사다리 길이(6)를 넘지 않는다(무한 루프 방지). */
const MAX_INTERVAL_RETRIES = 5;

async function fetchStats(inputs: WidgetDataInputs, range: ResolvedRange, signal: AbortSignal): Promise<WidgetData> {
  const { widget, board, conditions, queue, paramFields, maxBuckets } = inputs;
  if (widget.source.kind !== 'stats') throw new Error('집계 원천이 아니다');
  const source = widget.source;
  const written = sourceInterval(source);
  const auto = source.auto_interval && written !== null;
  const skip = new Set<string>();
  let interval = auto ? pickInterval(range.toMs - range.fromMs, new Set(), maxBuckets) : written;
  const zone = bucketZoneFor(board);

  for (let attempt = 0; ; attempt += 1) {
    const body = buildStatsRequest(source, board, conditions, range, interval, paramFields, zone);
    try {
      const response = await queue.run(JSON.stringify(body), (taskSignal) => queryStats(body, { signal: taskSignal }), signal);
      let previous: ResultRow[] | null = null;
      if (source.compare === 'previous_period') {
        const before = buildStatsRequest(source, board, conditions, compareRangeFor(board, range), interval, paramFields, zone);
        try {
          const old = await queue.run(JSON.stringify(before), (taskSignal) => queryStats(before, { signal: taskSignal }), signal);
          previous = statsRows(old.result);
        } catch (cause) {
          if (isAbortError(cause)) throw cause;
          // 비교 질의 실패는 지금 값을 막지 않는다. 화면은 "비교 불가"를 적는다(SC-R2).
          previous = null;
        }
      }
      return { rows: statsRows(response.result), previous, interval, range, meta: response.meta, fetchedAt: Date.now(), truncated: response.meta.truncated, zone };
    } catch (cause) {
      const next = interval === null ? null : nextInterval(interval);
      if (auto && isUnsupported(cause) && next !== null && attempt < MAX_INTERVAL_RETRIES && interval !== null) {
        // README §4.3: 15m·6h를 엔진이 거절하면 다음 칸으로 올린다.
        skip.add(interval);
        interval = pickInterval(range.toMs - range.fromMs, skip, maxBuckets);
        if (skip.has(interval)) interval = next;
        continue;
      }
      throw cause;
    }
  }
}

/** 알람 심각도 순서(alerting.yaml `Severity` — OCSF severity_id 1~6). 합친 행을 API 정렬대로 다시 늘어놓을 때 쓴다. */
const ALERT_SEVERITY_RANK: Readonly<Record<string, number>> = { informational: 1, low: 2, medium: 3, high: 4, critical: 5, fatal: 6 };

/** API `sort` 순서(listAlerts): `severity` = 심각도 ↓ → `last_at` ↓, 그 밖은 그 시각 ↓. RFC 3339 UTC라 글자 비교가 시각 비교다. */
export function compareAlerts(sort: ContentAlertsSource['sort']): (a: Alert, b: Alert) => number {
  const byTime = (key: 'last_at' | 'first_at') => (a: Alert, b: Alert) => (a[key] < b[key] ? 1 : a[key] > b[key] ? -1 : 0);
  if (sort !== 'severity') return byTime(sort);
  const last = byTime('last_at');
  return (a, b) => (ALERT_SEVERITY_RANK[b.severity] ?? 0) - (ALERT_SEVERITY_RANK[a.severity] ?? 0) || last(a, b);
}

/**
 * 알람 원천(README §4.35): 요청(룰)마다 `GET /api/v1/alerts`를 부르고 받은 행을 합쳐 `sort` 순서로 다시 늘어놓은 뒤 `limit`까지.
 * 화면의 장비 고르개·인자·알약은 붙이지 않는다(그 API에 그런 인자가 없다). `range: board`면 화면 기간을 `from`·`to`로.
 * 장비 유형 보기·탭 보드면 그 유형 코드를 `device_type_code`로 넣는다(장비 상태 원천과 같은 자리 값, FC1) — server가 룰 `applies_to`로
 * 골라 사용자 룰(`user.*`)의 알람도 그 유형 탭에 나온다.
 * 응답 하나라도 `has_more`면 합친 결과도 잘린 것이다("N+").
 */
async function fetchAlerts(source: ContentAlertsSource, inputs: WidgetDataInputs, range: ResolvedRange, signal: AbortSignal): Promise<WidgetData> {
  const window = source.range === 'board' ? { from: new Date(range.fromMs).toISOString(), to: new Date(range.toMs).toISOString() } : {};
  const codes = inputs.slot?.typeCodes ?? [];
  const pages = await Promise.all(
    source.queries.map((query) => {
      const filter = {
        handlingStates: query.handling_state,
        ...(query.condition_state === undefined ? {} : { conditionState: query.condition_state }),
        ...(query.severity === undefined ? {} : { severities: query.severity }),
        ...(query.kind === undefined ? {} : { kinds: query.kind }),
        ...(query.rule_id === undefined ? {} : { ruleId: query.rule_id }),
        ...(codes.length === 0 ? {} : { deviceTypeCodes: codes }),
        ...window,
        sort: source.sort,
        limit: source.limit,
      };
      return inputs.queue.run(`alerts:${JSON.stringify(filter)}`, (taskSignal) => listAlerts(filter, { signal: taskSignal }), signal);
    }),
  );
  const rows = pages.flatMap((page) => page.alerts).sort(compareAlerts(source.sort)).slice(0, source.limit);
  return {
    rows: rows as unknown as ResultRow[],
    previous: null,
    interval: null,
    range,
    meta: null,
    fetchedAt: Date.now(),
    truncated: pages.some((page) => page.page.has_more),
  };
}

/**
 * 상대 기간을 풀 "지금". 한 보드의 위젯·탭 머리 숫자는 거의 같은 순간에 읽기를 시작한다 — 각자 `Date.now()`로 풀면 from·to가
 * ms 단위로 달라 같은 질의가 다른 요청이 되고 질의 줄(QueryQueue)의 "같은 질의 한 번"이 맞지 않는다. 그래서 처음 부른 시각을
 * {@link SHARED_NOW_MS} 동안 함께 쓴다(값은 많아야 그만큼 늦다). 시계가 뒤로 가면(테스트의 가짜 시계) 새로 잡는다.
 */
export const SHARED_NOW_MS = 1_000;
let sharedEpoch = Number.NEGATIVE_INFINITY;
export function sharedNow(): number {
  const now = Date.now();
  if (now < sharedEpoch || now - sharedEpoch >= SHARED_NOW_MS) sharedEpoch = now;
  return sharedEpoch;
}

/**
 * 기간 알람 요약(FX12, README §4.36): 화면 기간을 `from`·`to`로, 보기·탭 보드의 유형을 `device_type_code`로. 결과는 한 행이다.
 * `compare: previous_period`면 비교 기간(보고서는 달력 단위 RP-D4)으로 한 번 더 — 실패해도 지금 값은 보인다("비교 불가").
 * 같은 기간을 쓰는 네 타일은 같은 열쇠라 요청 하나를 같이 쓴다(§4.7).
 */
async function fetchAlertSummary(source: ContentAlertSummarySource, inputs: WidgetDataInputs, range: ResolvedRange, signal: AbortSignal): Promise<WidgetData> {
  const codes = inputs.slot?.typeCodes ?? [];
  const ask = (asked: ResolvedRange) => {
    const filter = {
      from: new Date(asked.fromMs).toISOString(),
      to: new Date(asked.toMs).toISOString(),
      ...(source.query.kind === undefined ? {} : { kinds: source.query.kind }),
      ...(codes.length === 0 ? {} : { deviceTypeCodes: codes }),
    };
    return inputs.queue.run(`alert_summary:${JSON.stringify(filter)}`, (taskSignal) => summarizeAlerts(filter, { signal: taskSignal }), signal);
  };
  const current = await ask(range);
  let previous: ResultRow[] | null = null;
  if (source.compare === 'previous_period') {
    try {
      previous = [await ask(compareRangeFor(inputs.board, range))];
    } catch (cause) {
      if (isAbortError(cause)) throw cause;
      previous = null;
    }
  }
  return { rows: [current], previous, interval: null, range, meta: null, fetchedAt: Date.now(), truncated: false };
}

/** 위젯 하나를 한 번 읽는다(훅 밖 — 보고서 골든 시험 `j40-report-goldens`가 화면과 같은 경로로 부른다). */
export function loadWidgetData(inputs: WidgetDataInputs, signal: AbortSignal): Promise<WidgetData> {
  return load(inputs, signal);
}

async function load(inputs: WidgetDataInputs, signal: AbortSignal): Promise<WidgetData> {
  const { widget, board, conditions, queue, state, paramFields } = inputs;
  const range = resolveRange(state.range, sharedNow());
  switch (widget.source.kind) {
    case 'stats':
      return needsMulti(widget) ? fetchMulti(inputs, range, signal) : fetchStats(inputs, range, signal);
    case 'search': {
      const body = buildSearchRequest(widget.source, board, conditions, range, paramFields);
      const response = await queue.run(JSON.stringify(body), (taskSignal) => searchLogs(body, { signal: taskSignal }), signal);
      return { rows: response.rows.map((row) => row.fields), previous: null, interval: null, range, meta: response.meta, fetchedAt: Date.now(), truncated: response.meta.truncated };
    }
    case 'device_status': {
      // §4.2: 장비 상태 원천에는 기간·장비 고르개·인자·알약을 적용하지 않는다(그 API에 인자가 없다).
      // 7번(보기의 유형)만 API 인자로 넘긴다(H37) — 방화벽 보기에 IPS 장비의 끊김이 보이지 않게.
      const query = widget.source.query;
      const codes = inputs.slot?.typeCodes ?? [];
      const key = `device_status:${JSON.stringify(query)}:${codes.join(',')}`;
      const response = await queue.run(
        key,
        (taskSignal) =>
          listDeviceReceiveStatus(
            { limit: query.limit, ...(query.state === undefined ? {} : { state: query.state }), ...(codes.length === 0 ? {} : { deviceTypeCodes: codes }) },
            { signal: taskSignal },
          ),
        signal,
      );
      return { rows: response.devices, previous: null, interval: null, range, meta: null, fetchedAt: Date.now(), truncated: response.page.has_more };
    }
    case 'alerts':
      return fetchAlerts(widget.source, inputs, range, signal);
    case 'alert_summary':
      return fetchAlertSummary(widget.source, inputs, range, signal);
    case 'device_outages': {
      // H39: 화면 기간을 from·to로, 보기의 유형(§4.2 7번)을 device_type_code로. 다른 조건은 그 API에 없다.
      const codes = inputs.slot?.typeCodes ?? [];
      const filter = { from: new Date(range.fromMs).toISOString(), to: new Date(range.toMs).toISOString(), limit: widget.source.query.limit, ...(codes.length === 0 ? {} : { deviceTypeCodes: codes }) };
      const response = await queue.run(`device_outages:${JSON.stringify(filter)}`, (taskSignal) => listDeviceOutages(filter, { signal: taskSignal }), signal);
      return { rows: response.devices, previous: null, interval: null, range, meta: null, fetchedAt: Date.now(), truncated: response.has_more };
    }
    case 'alert_summary':
      // TODO(FX12): 기간 알람 요약 원천(alerting.yaml summarizeAlerts)은 구현 PR이 그린다. 이 판의 콘텐츠에는 이 원천이 없다.
      throw new Error('기간 알람 요약 원천은 아직 그리지 않는다');
    default: {
      const exhaustive: never = widget.source;
      throw new Error(`모르는 원천: ${String(exhaustive)}`);
    }
  }
}

/**
 * 떠난 보기의 결과 기억(J16, README §4.16 "떠난 보기의 결과는 5분 기억 — 다시 오면 바로 그리고 뒤에서 다시 읽음").
 * 열쇠 = 화면·위젯·주소 상태·자리 조건. 크기 상한을 둬 오래 켜 둔 관제 화면에서 자라지 않게 한다.
 */
const REMEMBER_MS = 5 * 60_000;
const REMEMBER_MAX = 256;
const remembered = new Map<string, { readonly data: WidgetData; readonly at: number }>();

function recall(key: string): WidgetData | null {
  const entry = remembered.get(key);
  if (entry === undefined) return null;
  if (Date.now() - entry.at > REMEMBER_MS) {
    remembered.delete(key);
    return null;
  }
  return entry.data;
}

function remember(key: string, data: WidgetData): void {
  remembered.delete(key);
  remembered.set(key, { data, at: Date.now() });
  // Map은 넣은 순서를 지킨다 — 가장 오래된 것부터 버린다.
  while (remembered.size > REMEMBER_MAX) {
    const oldest = remembered.keys().next().value;
    if (oldest === undefined) break;
    remembered.delete(oldest);
  }
}

/** 테스트용: 기억을 비운다. */
export function forgetWidgetData(): void {
  remembered.clear();
  sharedEpoch = Number.NEGATIVE_INFINITY;
}

export function useWidgetData(inputs: WidgetDataInputs): WidgetLoad {
  const stateKey = JSON.stringify(inputs.state);
  // 자리 조건(보기 유형·알약, J16)이 바뀌면 다시 읽는다.
  const extraKey = JSON.stringify(inputs.conditions.extra ?? []);
  const memoryKey = `${inputs.board.id}|${inputs.widget.id}|${stateKey}|${extraKey}`;
  // `key` = 이 data를 읽은 조건(memoryKey). 지금 조건과 다르면 stale이다.
  const [load_, setLoad] = useState<Omit<WidgetLoad, 'stale'> & { readonly key: string }>(() => {
    const cached = inputs.blocked ? null : recall(memoryKey);
    return { data: cached, error: null, loading: !inputs.blocked, key: memoryKey };
  });
  const visible = usePageVisible();
  const latest = useRef(inputs);
  latest.current = inputs;

  useEffect(() => {
    if (inputs.blocked) {
      setLoad({ data: null, error: null, loading: false, key: memoryKey });
      return undefined;
    }
    // 조건이 바뀌었는데 그 조건의 기억이 있으면 바로 그린다(앞 조건의 값 대신).
    const cached = recall(memoryKey);
    if (cached !== null) setLoad((current) => (current.key === memoryKey ? current : { data: cached, error: null, loading: true, key: memoryKey }));
    // 탭이 숨겨져 있으면 아무것도 보내지 않는다(SC-N3). 다시 보이면 이 effect가 다시 돌아 곧바로 읽는다.
    if (!visible) return undefined;
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout> | null = null;

    const tick = async (): Promise<void> => {
      setLoad((current) => ({ ...current, loading: true }));
      try {
        const data = await load(latest.current, controller.signal);
        if (controller.signal.aborted) return;
        remember(memoryKey, data);
        setLoad({ data, error: null, loading: false, key: memoryKey });
      } catch (cause) {
        if (controller.signal.aborted || isAbortError(cause)) return;
        // 실패해도 앞서 받은 값은 지운다 — 끊긴 지표의 마지막 값을 계속 그리지 않는다(web/README.md §4).
        setLoad({ data: null, error: cause, loading: false, key: memoryKey });
      }
      const seconds = latest.current.refreshSeconds;
      if (seconds > 0 && !controller.signal.aborted) timer = setTimeout(() => void tick(), seconds * 1000);
    };
    void tick();

    return () => {
      controller.abort();
      if (timer !== null) clearTimeout(timer);
    };
    // 조건(주소 상태)·위젯·새로 고침 요청·보임이 바뀔 때만 다시 시작한다. 나머지 입력은 latest로 읽는다.
  }, [inputs.widget.id, inputs.board.id, stateKey, extraKey, memoryKey, inputs.blocked, inputs.reloadToken, inputs.retryToken, visible]);

  const { key, ...rest } = load_;
  return { ...rest, stale: rest.data !== null && key !== memoryKey };
}

/** 시계열 버킷 길이(ms). 간격을 모르면 1분. */
export function bucketSpan(data: WidgetData): number {
  return intervalMs(data.interval ?? '1m');
}
