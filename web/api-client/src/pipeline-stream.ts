/**
 * 파이프라인 스냅샷 SSE 구독 (`GET /api/v1/ops/pipeline/stream`).
 *
 * ops-metrics.yaml이 못 박은 규칙을 그대로 구현한다:
 *
 * - `event: snapshot` 하나. `data:`는 `PipelineSnapshot` JSON 한 줄.
 * - keep-alive 주석(`:`)이 15초마다 온다. 주석은 이벤트가 아니다.
 * - 재연결은 클라이언트가 한다. 서버는 밀린 스냅샷을 몰아서 보내지 않는다. 브라우저가 연결을 아주 닫으면(HTTP 오류 응답)
 *   백오프로 직접 다시 연다(sse-reopen.ts).
 * - **스트림이 끊기면 화면은 "데이터 없음"을 표시한다. 마지막 값을 계속 그리지 않는다.**
 *   그래서 이 모듈은 마지막 스냅샷을 유지하지 않고, 상태를 `live`에서 내린다.
 */
import { apiConfig, apiUrl, type ApiConfig } from './config.js';
import { PIPELINE_STREAM_PATH, type PipelineSnapshot } from './ops-metrics.js';
import { reportStream } from './connection.js';
import { EVENT_SOURCE_CLOSED, reopenDelay } from './sse-reopen.js';

export type StreamState =
  /** 아직 첫 스냅샷을 못 받았다. */
  | 'connecting'
  /** 1초 주기로 받고 있다. */
  | 'live'
  /** 연결은 살아 있지만 `stallAfterMs` 동안 스냅샷이 없었다. */
  | 'stalled'
  /** 연결이 끊겼다. 재연결을 시도한다(브라우저가, 아주 닫혔으면 이 모듈이). */
  | 'disconnected';

export interface PipelineStreamHandlers {
  readonly onSnapshot: (snapshot: PipelineSnapshot) => void;
  readonly onState: (state: StreamState) => void;
  /** `data:`를 해석할 수 없을 때. 화면은 끊김으로 다룬다. */
  readonly onError?: (error: Error) => void;
}

export interface PipelineStreamOptions {
  readonly config?: ApiConfig;
  /** 이 시간 동안 스냅샷이 없으면 `stalled`로 내린다. 기본 3초(주기 1초의 3배). */
  readonly stallAfterMs?: number;
  /** 테스트·대체 구현용. 기본은 브라우저 `EventSource`. */
  readonly eventSourceFactory?: (url: string, init: EventSourceInit) => EventSourceLike;
}

/** `EventSource`에서 이 모듈이 쓰는 부분만. */
export interface EventSourceLike {
  addEventListener(type: string, listener: (event: MessageEvent) => void): void;
  onerror: ((event: unknown) => void) | null;
  /** `2`(CLOSED)면 브라우저가 재연결을 포기한 것이다. 없으면(대체 구현) 브라우저가 재연결한다고 본다. */
  readonly readyState?: number;
  close(): void;
}

export interface PipelineStreamSubscription {
  /** 구독을 끊는다. 두 번 불러도 안전하다. */
  readonly close: () => void;
}

export function subscribePipeline(
  handlers: PipelineStreamHandlers,
  options: PipelineStreamOptions = {},
): PipelineStreamSubscription {
  const config = options.config ?? apiConfig;
  const stallAfterMs = options.stallAfterMs ?? 3000;
  const factory =
    options.eventSourceFactory ??
    ((url, init) => new EventSource(url, init) as unknown as EventSourceLike);

  let closed = false;
  let state: StreamState = 'connecting';
  let stallTimer: ReturnType<typeof setTimeout> | undefined;
  let reopenTimer: ReturnType<typeof setTimeout> | undefined;
  let attempt = 0;

  const setState = (next: StreamState): void => {
    if (closed || state === next) return;
    state = next;
    handlers.onState(next);
  };

  const armStallTimer = (): void => {
    if (stallTimer !== undefined) clearTimeout(stallTimer);
    stallTimer = setTimeout(() => setState('stalled'), stallAfterMs);
  };

  const url = apiUrl(PIPELINE_STREAM_PATH, config);
  const init = { withCredentials: config.credentials === 'include' };

  const onSnapshot = (event: MessageEvent): void => {
    if (closed) return;
    let snapshot: PipelineSnapshot;
    try {
      snapshot = JSON.parse(String(event.data)) as PipelineSnapshot;
    } catch (cause) {
      handlers.onError?.(new Error('스냅샷 JSON을 해석할 수 없다', { cause }));
      setState('stalled');
      return;
    }
    attempt = 0;
    setState('live');
    reportStream(true);
    armStallTimer();
    handlers.onSnapshot(snapshot);
  };

  let source: EventSourceLike;
  const onError = (): void => {
    if (closed) return;
    // 끊긴 동안 'stalled'("연결은 살아 있는데 값이 안 온다")로 덮지 않게 멈춤 타이머를 지운다.
    if (stallTimer !== undefined) clearTimeout(stallTimer);
    stallTimer = undefined;
    // EventSource는 스스로 재연결한다. 그동안 화면은 "데이터 없음"이어야 한다.
    setState('disconnected');
    reportStream(false);
    if (source.readyState === EVENT_SOURCE_CLOSED && reopenTimer === undefined) {
      source.onerror = null;
      source.close();
      reopenTimer = setTimeout(() => {
        reopenTimer = undefined;
        if (!closed) connect();
      }, reopenDelay(attempt));
      attempt += 1;
    }
  };
  const connect = (): void => {
    source = factory(url, init);
    source.addEventListener('snapshot', onSnapshot);
    source.onerror = onError;
  };

  connect();
  handlers.onState('connecting');
  armStallTimer();

  return {
    close: () => {
      if (closed) return;
      closed = true;
      if (stallTimer !== undefined) clearTimeout(stallTimer);
      if (reopenTimer !== undefined) clearTimeout(reopenTimer);
      source.onerror = null;
      source.close();
    },
  };
}

/** 스냅샷 값을 믿을 수 있는 상태인가. `live`가 아니면 화면은 "데이터 없음"이다. */
export function hasLiveData(state: StreamState): boolean {
  return state === 'live';
}

/**
 * 실시간 연결 상태를 **운영자 말로** 옮긴 것. 화면은 반드시 이것을 쓴다 — 원시 값(`live`·`stalled`)을
 * 그대로 찍지 않는다(2026-12-17: "지표 스트림: live"는 개발자 말이라는 지적).
 *
 * 세 화면이 같은 상태를 각각 다른 말로 쓰고 있었다(원시 enum / "수신 중 (1초 주기)" / "끊김").
 * **말·색·설명을 여기 한 곳에서만 정한다.**
 */
export const STREAM_STATE_LABELS: Record<StreamState, string> = {
  connecting: '실시간 연결 중',
  live: '실시간 연결됨',
  stalled: '실시간 값 멈춤',
  disconnected: '실시간 연결 끊김',
};

/** 배지에 마우스를 올리면 보이는 설명. **왜 숫자가 비는지**를 알려 준다. */
export const STREAM_STATE_DETAILS: Record<StreamState, string> = {
  connecting: '첫 값을 기다리는 중이다.',
  live: '1초마다 수신 지표를 받고 있다.',
  stalled: '연결은 살아 있는데 값이 오지 않는다. 마지막 값을 계속 그리지 않고 비운다.',
  disconnected: '연결이 끊겼다. 다시 연결을 시도한다. 그동안 수치는 비어 있다.',
};

/** 배지 색. `design-system`의 `StatusTone`과 같은 값이다(의존을 거꾸로 만들지 않으려고 글자로 둔다). */
export const STREAM_STATE_TONES: Record<StreamState, 'good' | 'warning' | 'critical'> = {
  connecting: 'warning',
  live: 'good',
  stalled: 'critical',
  disconnected: 'critical',
};
