/**
 * 파이프라인 스냅샷 SSE 구독 (`GET /api/v1/ops/pipeline/stream`).
 *
 * ops-metrics.yaml이 못 박은 규칙을 그대로 구현한다:
 *
 * - `event: snapshot` 하나. `data:`는 `PipelineSnapshot` JSON 한 줄.
 * - keep-alive 주석(`:`)이 15초마다 온다. 주석은 이벤트가 아니다.
 * - 재연결은 클라이언트가 한다. 서버는 밀린 스냅샷을 몰아서 보내지 않는다.
 * - **스트림이 끊기면 화면은 "데이터 없음"을 표시한다. 마지막 값을 계속 그리지 않는다.**
 *   그래서 이 모듈은 마지막 스냅샷을 유지하지 않고, 상태를 `live`에서 내린다.
 */
import { apiConfig, apiUrl, type ApiConfig } from './config.js';
import { PIPELINE_STREAM_PATH, type PipelineSnapshot } from './ops-metrics.js';
import { reportStream } from './connection.js';

export type StreamState =
  /** 아직 첫 스냅샷을 못 받았다. */
  | 'connecting'
  /** 1초 주기로 받고 있다. */
  | 'live'
  /** 연결은 살아 있지만 `stallAfterMs` 동안 스냅샷이 없었다. */
  | 'stalled'
  /** 연결이 끊겼다. 재연결을 시도한다. */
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

  const setState = (next: StreamState): void => {
    if (closed || state === next) return;
    state = next;
    handlers.onState(next);
  };

  const armStallTimer = (): void => {
    if (stallTimer !== undefined) clearTimeout(stallTimer);
    stallTimer = setTimeout(() => setState('stalled'), stallAfterMs);
  };

  const source = factory(apiUrl(PIPELINE_STREAM_PATH, config), {
    withCredentials: config.credentials === 'include',
  });

  source.addEventListener('snapshot', (event: MessageEvent) => {
    if (closed) return;
    let snapshot: PipelineSnapshot;
    try {
      snapshot = JSON.parse(String(event.data)) as PipelineSnapshot;
    } catch (cause) {
      handlers.onError?.(new Error('스냅샷 JSON을 해석할 수 없다', { cause }));
      setState('stalled');
      return;
    }
    setState('live');
    reportStream(true);
    armStallTimer();
    handlers.onSnapshot(snapshot);
  });

  source.onerror = () => {
    if (closed) return;
    // EventSource는 스스로 재연결한다. 그동안 화면은 "데이터 없음"이어야 한다.
    setState('disconnected');
    reportStream(false);
  };

  handlers.onState('connecting');
  armStallTimer();

  return {
    close: () => {
      if (closed) return;
      closed = true;
      if (stallTimer !== undefined) clearTimeout(stallTimer);
      source.onerror = null;
      source.close();
    },
  };
}

/** 스냅샷 값을 믿을 수 있는 상태인가. `live`가 아니면 화면은 "데이터 없음"이다. */
export function hasLiveData(state: StreamState): boolean {
  return state === 'live';
}

export const STREAM_STATE_LABELS: Record<StreamState, string> = {
  connecting: '연결 중',
  live: '수신 중 (1초 주기)',
  stalled: '데이터 없음 — 스냅샷이 끊겼다',
  disconnected: '데이터 없음 — 스트림 연결이 끊겼다',
};
