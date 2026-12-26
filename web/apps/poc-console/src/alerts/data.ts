/**
 * 알람 화면의 데이터: 목록 폴링, 내 세션, 장비 대장, 칸마다의 질의.
 *
 * - **실시간 갱신은 폴링이다**(lead 결정 2026-12-22 — 콘솔 WebSocket 계약이 아직 없다, alerting.yaml "통지"). 5초마다 다시 읽고,
 *   주기 조회에는 `X-Background: 1`을 붙여 세션 유휴 시계를 늘리지 않는다(access.yaml). 탭이 숨으면 멈춘다(SC-N3와 같은 이유).
 * - 다시 읽는 동안 값을 지우지 않는다(core-flow §3 "다시 읽는 중"). 실패하면 마지막 목록을 남기고 "실시간 끊김 · n초 전 기준"을 보인다.
 * - 칸마다 따로 읽고 따로 실패한다(`useAsync`) — 한 칸이 실패해도 패널 전체를 비우지 않는다(core-flow §3 "패널 한 칸 실패").
 * 부작용: `AbortController`(칸마다), 타이머 하나(목록). 언마운트 때 정리한다.
 */
import { useCallback, useEffect, useRef, useState } from 'react';
import {
  ApiError,
  BACKGROUND_HEADERS,
  getSession,
  listAlerts,
  listDeviceReceiveStatus,
  listDeviceTypes,
  queryStats,
  searchLogs,
  type Alert,
  type DeviceReceiveStatus,
  type LogRow,
  type SessionInfo,
  type StatsRequest,
  type StatsResult,
} from '@web/api-client';
import { freshIds, startOfDay, type IrNode } from './model.ts';

/** 목록 다시 읽기 간격(ms). 실시간 룰의 지연 목표가 5초다(AL-D16). */
export const POLL_MS = 5_000;
/** 새 알람 강조 시간(ms, 시안 2.4초 애니메이션). */
export const FRESH_MS = 2_400;
/** 해결된 알람은 오늘 0시부터 읽는다(탭 "해결됨", 타일 "오늘 해결"). */
const RESOLVED_LIMIT = 200;
const OPEN_LIMIT = 500;

export type FeedStatus = 'loading' | 'live' | 'stale' | 'error' | 'unauthorized' | 'forbidden';

export interface AlertFeed {
  readonly alerts: readonly Alert[];
  readonly status: FeedStatus;
  /** 마지막으로 목록을 받은 시각(ms). */
  readonly loadedAt: number | null;
  readonly error: unknown;
  /** 지금 강조할 새 알람. */
  readonly fresh: ReadonlySet<string>;
  /** 처리 뒤 바로 다시 읽는다. */
  readonly refresh: () => void;
  /** 처리 응답으로 받은 알람을 목록에 바로 반영한다(다음 폴링을 기다리지 않게). */
  readonly patch: (alert: Alert) => void;
  /**
   * 알람 엔진(server 장애 판정)의 마지막 판정 — 목록 응답의 `engine`(alerting.yaml AlertEngineStatus). 옛 server면 `null`이다.
   * 멈췄으면(`stale`) 화면이 경고한다 — 알람이 없다고 평온한 것이 아닐 수 있다.
   */
  readonly engine: AlertEngine | null;
}

/** 목록 응답의 알람 엔진 상태(필요한 칸만). */
export interface AlertEngine {
  readonly evaluatedAt: string | null;
  readonly stale: boolean;
}

function engineOf(response: { readonly engine?: { readonly evaluated_at: string | null; readonly stale: boolean } }): AlertEngine | null {
  const engine = response.engine;
  return engine === undefined ? null : { evaluatedAt: engine.evaluated_at, stale: engine.stale };
}

function statusOfError(cause: unknown): FeedStatus | null {
  if (cause instanceof ApiError && cause.status === 401) return 'unauthorized';
  if (cause instanceof ApiError && cause.status === 403) return 'forbidden';
  return null;
}

/** 열린 알람 전부 + 오늘 해결된 알람. 두 질의를 합친다(같은 ID면 앞의 것). */
async function loadFeed(signal: AbortSignal): Promise<{ readonly alerts: readonly Alert[]; readonly engine: AlertEngine | null }> {
  const options = { signal, headers: BACKGROUND_HEADERS };
  const [open, resolved] = await Promise.all([
    listAlerts({ handlingStates: ['new', 'acknowledged', 'assigned'], limit: OPEN_LIMIT }, options),
    listAlerts({ handlingStates: ['resolved'], from: new Date(startOfDay(Date.now()) - 86_400_000).toISOString(), sort: 'last_at', limit: RESOLVED_LIMIT }, options),
  ]);
  const seen = new Set<string>();
  const out: Alert[] = [];
  for (const alert of [...open.alerts, ...resolved.alerts]) {
    if (seen.has(alert.id)) continue;
    seen.add(alert.id);
    out.push(alert);
  }
  return { alerts: out, engine: engineOf(open) };
}

export function useAlertFeed(enabled = true): AlertFeed {
  const [alerts, setAlerts] = useState<readonly Alert[]>([]);
  const [status, setStatus] = useState<FeedStatus>('loading');
  const [loadedAt, setLoadedAt] = useState<number | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [fresh, setFresh] = useState<ReadonlySet<string>>(new Set());
  const [engine, setEngine] = useState<AlertEngine | null>(null);
  const [tick, setTick] = useState(0);
  const known = useRef<ReadonlySet<string> | null>(null);

  useEffect(() => {
    if (!enabled) return undefined;
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout> | undefined;
    const run = async (): Promise<void> => {
      if (globalThis.document?.hidden === true) {
        timer = setTimeout(() => void run(), POLL_MS);
        return;
      }
      try {
        const loaded = await loadFeed(controller.signal);
        if (controller.signal.aborted) return;
        const next = loaded.alerts;
        setEngine(loaded.engine);
        const added = freshIds(known.current, next);
        known.current = new Set(next.map((alert) => alert.id));
        setAlerts(next);
        setLoadedAt(Date.now());
        setStatus('live');
        setError(null);
        if (added.size > 0) setFresh(added);
      } catch (cause) {
        if (controller.signal.aborted) return;
        setError(cause);
        const fatal = statusOfError(cause);
        // 받은 적이 있으면 목록을 남기고 "끊김"으로 — 끊긴 사실을 숨기면 "알람이 없다"로 잘못 읽는다(P4).
        setStatus(fatal ?? (known.current === null ? 'error' : 'stale'));
        if (fatal !== null) return;
      }
      timer = setTimeout(() => void run(), POLL_MS);
    };
    void run();
    return () => {
      controller.abort();
      if (timer !== undefined) clearTimeout(timer);
    };
  }, [enabled, tick]);

  useEffect(() => {
    if (fresh.size === 0) return undefined;
    const timer = setTimeout(() => setFresh(new Set()), FRESH_MS);
    return () => clearTimeout(timer);
  }, [fresh]);

  const refresh = useCallback(() => setTick((n) => n + 1), []);
  const patch = useCallback((alert: Alert) => {
    setAlerts((current) => current.map((candidate) => (candidate.id === alert.id ? alert : candidate)));
  }, []);
  return { alerts, status, loadedAt, error, fresh, refresh, patch, engine };
}

// ---------------------------------------------------------------- 세션

export type SessionState =
  | { readonly status: 'loading' }
  | { readonly status: 'ok'; readonly session: SessionInfo }
  | { readonly status: 'unauthorized' }
  | { readonly status: 'error'; readonly error: unknown };

/** 내 세션. 화면을 열 때 한 번 읽는다(권한 집합이 바뀌면 server가 세션을 끊는다 — AC-R6). */
export function useSessionState(): SessionState {
  const [state, setState] = useState<SessionState>({ status: 'loading' });
  useEffect(() => {
    const controller = new AbortController();
    getSession({ signal: controller.signal }).then(
      (session) => setState({ status: 'ok', session }),
      (cause: unknown) => {
        if (controller.signal.aborted) return;
        setState(cause instanceof ApiError && cause.status === 401 ? { status: 'unauthorized' } : { status: 'error', error: cause });
      },
    );
    return () => controller.abort();
  }, []);
  return state;
}

// ---------------------------------------------------------------- 장비 대장

export interface DeviceInfo {
  readonly id: number;
  readonly name: string;
  readonly typeCode: number;
  readonly typeName: string;
  readonly state: DeviceReceiveStatus['state'];
  readonly lastReceivedAt: string | null;
}

export interface DeviceDirectory {
  readonly devices: ReadonlyMap<number, DeviceInfo>;
  readonly typeNames: ReadonlyMap<number, string>;
  readonly ready: boolean;
}

const DEVICE_REFRESH_MS = 30_000;

/** 장비 이름·유형·수신 상태(장비별 활동의 "알 수 없음" 판정). 30초마다 다시 읽는다. 실패하면 이름 없이(장비 id로) 그린다. */
export function useDeviceDirectory(): DeviceDirectory {
  const [directory, setDirectory] = useState<DeviceDirectory>({ devices: new Map(), typeNames: new Map(), ready: false });
  useEffect(() => {
    const controller = new AbortController();
    const load = async (): Promise<void> => {
      try {
        const options = { signal: controller.signal, headers: BACKGROUND_HEADERS };
        const [status, types] = await Promise.all([listDeviceReceiveStatus({ limit: 1000 }, options), listDeviceTypes({}, options)]);
        const typeNames = new Map(types.device_types.map((type) => [type.code, type.display_name] as const));
        const devices = new Map(
          status.devices.map((row) => [
            row.device_id,
            {
              id: row.device_id,
              name: row.name,
              typeCode: row.device_type_code,
              typeName: typeNames.get(row.device_type_code) ?? String(row.device_type_code),
              state: row.state,
              lastReceivedAt: row.last_received_at,
            },
          ] as const),
        );
        if (!controller.signal.aborted) setDirectory({ devices, typeNames, ready: true });
      } catch {
        // 장비 대장이 없어도 알람 화면은 돈다 — 장비는 id로 보인다.
        if (!controller.signal.aborted) setDirectory((current) => ({ ...current, ready: true }));
      }
    };
    void load();
    const timer = setInterval(() => void load(), DEVICE_REFRESH_MS);
    return () => {
      controller.abort();
      clearInterval(timer);
    };
  }, []);
  return directory;
}

// ---------------------------------------------------------------- 칸 하나

export interface AsyncState<T> {
  readonly data: T | null;
  readonly error: unknown;
  readonly loading: boolean;
  readonly retry: () => void;
}

/**
 * 칸 하나의 비동기 값. `key`가 바뀌면 다시 읽는다(앞 요청은 끊는다). 다시 읽는 동안 앞 값을 지우지 않는다.
 * `load`는 `key`가 같으면 같은 일을 해야 한다(의존성은 `key`로만 본다).
 */
export function useAsync<T>(key: string | null, load: (signal: AbortSignal) => Promise<T>): AsyncState<T> {
  const [state, setState] = useState<{ data: T | null; error: unknown; loading: boolean }>({ data: null, error: null, loading: key !== null });
  const [attempt, setAttempt] = useState(0);
  const loader = useRef(load);
  loader.current = load;
  useEffect(() => {
    if (key === null) return undefined;
    const controller = new AbortController();
    setState((current) => ({ ...current, loading: true, error: null }));
    loader.current(controller.signal).then(
      (data) => {
        if (!controller.signal.aborted) setState({ data, error: null, loading: false });
      },
      (cause: unknown) => {
        if (!controller.signal.aborted) setState((current) => ({ data: current.data, error: cause, loading: false }));
      },
    );
    return () => controller.abort();
  }, [key, attempt]);
  const retry = useCallback(() => setAttempt((n) => n + 1), []);
  return { ...state, retry };
}

// ---------------------------------------------------------------- 질의

export interface Range {
  readonly fromMs: number;
  readonly toMs: number;
  /** 근거 구간은 수신 시각이다(AlertEvidence). 그 밖은 이벤트 시각. */
  readonly field?: 'event_time' | 'recv_time';
}

function timeRange(range: Range): { from: string; to: string; field?: 'event_time' | 'recv_time' } {
  return {
    from: new Date(range.fromMs).toISOString(),
    to: new Date(range.toMs).toISOString(),
    ...(range.field === undefined ? {} : { field: range.field }),
  };
}

/** 집계 결과 표 → 칸 이름 → 값 객체. */
export function statRows(result: StatsResult): readonly Readonly<Record<string, unknown>>[] {
  return result.rows.map((row) => Object.fromEntries(result.columns.map((column, index) => [column.name, row[index] ?? null])));
}

export async function stats(
  filter: IrNode | unknown | null,
  range: Range,
  aggregation: Record<string, unknown>,
  signal: AbortSignal,
): Promise<readonly Readonly<Record<string, unknown>>[]> {
  const body = {
    ir: { version: 'v0', time_range: timeRange(range), ...(filter === null ? {} : { filter }), aggregation },
  } as StatsRequest;
  return statRows((await queryStats(body, { signal })).result);
}

export async function search(
  filter: IrNode | unknown | null,
  range: Range,
  options: { readonly limit: number; readonly order?: 'asc' | 'desc' },
  signal: AbortSignal,
): Promise<readonly LogRow[]> {
  const field = range.field ?? 'event_time';
  const body = {
    ir: {
      version: 'v0',
      time_range: timeRange(range),
      ...(filter === null ? {} : { filter }),
      sort: [{ field, order: options.order ?? 'desc' }],
      limit: options.limit,
    },
  };
  return (await searchLogs(body as never, { signal })).rows;
}
