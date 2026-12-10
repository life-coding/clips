/**
 * 위젯 하나의 데이터(J14). 위젯 원천(`source.kind`)에 맞는 실행 API를 **직접** 부른다(SC-D6, spec/content/README.md §6):
 * `stats` → `POST /api/v1/stats/query`, `search` → `POST /api/v1/logs/search`, `device_status` → `GET /api/v1/devices/status`.
 *
 * - 질의는 화면의 줄(QueryQueue, 동시 8개·같은 질의 한 번)을 지난다(SC-N4).
 * - `auto_interval`: 기간 길이로 간격을 고르고(§4.3), 엔진이 그 간격을 거절하면(`unsupported-capability`) 사다리의 다음 칸으로 다시 보낸다.
 * - `compare: previous_period`: 같은 질의를 바로 앞 기간으로 한 번 더(§4.3). 비교 질의가 실패해도 지금 값은 보인다("비교 불가").
 * - 새로고침: 자리의 `refresh_s`초마다. 0이면 사용자가 누를 때만. **탭이 숨겨지면 멈추고**(SC-N3) 다시 보이면 곧바로 새로 읽는다.
 * - 막힌 위젯(화면 꺼짐·사용 불가·필수 인자 없음)은 질의하지 않는다(content.yaml "사용 가능 여부", SC-D4).
 *
 * 정리: 화면을 떠나거나 조건이 바뀌면 진행 중 요청을 끊고 타이머를 지운다.
 */
import { useEffect, useRef, useState, useSyncExternalStore } from 'react';
import {
  ApiError,
  PROBLEM_TYPES,
  listDeviceReceiveStatus,
  queryStats,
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
  previousRange,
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
}

export interface WidgetLoad {
  readonly data: WidgetData | null;
  readonly error: unknown;
  readonly loading: boolean;
}

interface Inputs {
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
  /** 자리의 `param_fields`(S8). 없으면 인자 `fields` 전체. */
  readonly paramFields: ParamFields;
  /** 자동 간격이 고를 버킷 수 상한(막대는 96, 그 밖 360). */
  readonly maxBuckets: number;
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

async function fetchStats(inputs: Inputs, range: ResolvedRange, signal: AbortSignal): Promise<WidgetData> {
  const { widget, board, conditions, queue, paramFields, maxBuckets } = inputs;
  if (widget.source.kind !== 'stats') throw new Error('집계 원천이 아니다');
  const source = widget.source;
  const written = sourceInterval(source);
  const auto = source.auto_interval && written !== null;
  const skip = new Set<string>();
  let interval = auto ? pickInterval(range.toMs - range.fromMs, new Set(), maxBuckets) : written;

  for (let attempt = 0; ; attempt += 1) {
    const body = buildStatsRequest(source, board, conditions, range, interval, paramFields);
    try {
      const response = await queue.run(JSON.stringify(body), (taskSignal) => queryStats(body, { signal: taskSignal }), signal);
      let previous: ResultRow[] | null = null;
      if (source.compare === 'previous_period') {
        const before = buildStatsRequest(source, board, conditions, previousRange(range), interval, paramFields);
        try {
          const old = await queue.run(JSON.stringify(before), (taskSignal) => queryStats(before, { signal: taskSignal }), signal);
          previous = statsRows(old.result);
        } catch (cause) {
          if (isAbortError(cause)) throw cause;
          // 비교 질의 실패는 지금 값을 막지 않는다. 화면은 "비교 불가"를 적는다(SC-R2).
          previous = null;
        }
      }
      return { rows: statsRows(response.result), previous, interval, range, meta: response.meta, fetchedAt: Date.now(), truncated: response.meta.truncated };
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

async function load(inputs: Inputs, signal: AbortSignal): Promise<WidgetData> {
  const { widget, board, conditions, queue, state, paramFields } = inputs;
  const range = resolveRange(state.range, Date.now());
  switch (widget.source.kind) {
    case 'stats':
      return fetchStats(inputs, range, signal);
    case 'search': {
      const body = buildSearchRequest(widget.source, board, conditions, range, paramFields);
      const response = await queue.run(JSON.stringify(body), (taskSignal) => searchLogs(body, { signal: taskSignal }), signal);
      return { rows: response.rows.map((row) => row.fields), previous: null, interval: null, range, meta: response.meta, fetchedAt: Date.now(), truncated: response.meta.truncated };
    }
    case 'device_status': {
      // §4.2: 장비 상태 원천에는 기간·장비 고르개·인자를 적용하지 않는다(그 API에 인자가 없다).
      const query = widget.source.query;
      const key = `device_status:${JSON.stringify(query)}`;
      const response = await queue.run(
        key,
        (taskSignal) => listDeviceReceiveStatus({ limit: query.limit, ...(query.state === undefined ? {} : { state: query.state }) }, { signal: taskSignal }),
        signal,
      );
      return { rows: response.devices, previous: null, interval: null, range, meta: null, fetchedAt: Date.now(), truncated: response.page.has_more };
    }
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
}

export function useWidgetData(inputs: Inputs): WidgetLoad {
  const stateKey = JSON.stringify(inputs.state);
  // 자리 조건(보기 유형·알약, J16)이 바뀌면 다시 읽는다.
  const extraKey = JSON.stringify(inputs.conditions.extra ?? []);
  const memoryKey = `${inputs.board.id}|${inputs.widget.id}|${stateKey}|${extraKey}`;
  const [load_, setLoad] = useState<WidgetLoad>(() => {
    const cached = inputs.blocked ? null : recall(memoryKey);
    return { data: cached, error: null, loading: !inputs.blocked };
  });
  const visible = usePageVisible();
  const latest = useRef(inputs);
  latest.current = inputs;

  useEffect(() => {
    if (inputs.blocked) {
      setLoad({ data: null, error: null, loading: false });
      return undefined;
    }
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
        setLoad({ data, error: null, loading: false });
      } catch (cause) {
        if (controller.signal.aborted || isAbortError(cause)) return;
        // 실패해도 앞서 받은 값은 지운다 — 끊긴 지표의 마지막 값을 계속 그리지 않는다(web/README.md §4).
        setLoad({ data: null, error: cause, loading: false });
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
  }, [inputs.widget.id, inputs.board.id, stateKey, extraKey, memoryKey, inputs.blocked, inputs.reloadToken, visible]);

  return load_;
}

/** 시계열 버킷 길이(ms). 간격을 모르면 1분. */
export function bucketSpan(data: WidgetData): number {
  return intervalMs(data.interval ?? '1m');
}
