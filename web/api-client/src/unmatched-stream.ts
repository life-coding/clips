/**
 * 미등록 로그 원본 SSE 구독 (`GET /api/v1/ingest/unmatched/stream`, log-onboarding.yaml 초안).
 *
 * 파이프라인 스트림(pipeline-stream.ts)과 같은 규칙이다: `event: unmatched` 하나, keep-alive 주석, 재연결은
 * 클라이언트가 한다(브라우저가 아주 닫으면 백오프로 다시 연다 — sse-reopen.ts). 다른 점은 **놓친 원본이 다시 오지 않는다**는 것이다 — server가 원본을 저장하지 않는다.
 * 그래서 이 모듈은 받은 묶음을 그대로 넘기기만 하고, 모으는 것(버퍼)은 화면이 한다.
 */
import { apiConfig, apiUrl, type ApiConfig } from './config.js';
import { unmatchedStreamPath, type UnmatchedBatch } from './log-onboarding.js';
import type { EventSourceLike, StreamState } from './pipeline-stream.js';
import { EVENT_SOURCE_CLOSED, reopenDelay } from './sse-reopen.js';

export interface UnmatchedStreamHandlers {
  readonly onBatch: (batch: UnmatchedBatch) => void;
  readonly onState: (state: Exclude<StreamState, 'stalled'>) => void;
  readonly onError?: (error: Error) => void;
}

export interface UnmatchedStreamOptions {
  readonly config?: ApiConfig;
  /** 이 후보의 원본만 받는다. */
  readonly candidateId?: string;
  readonly eventSourceFactory?: (url: string, init: EventSourceInit) => EventSourceLike;
}

/**
 * 구독을 연다. 돌려받은 `close`를 **화면을 떠날 때 반드시** 부른다(연결이 쌓이지 않게).
 *
 * 원본이 없는 초가 흔하다(묶음은 원본이 있을 때만 온다). 그래서 파이프라인 스트림과 달리 `stalled`를 두지 않는다 —
 * 조용한 것과 끊긴 것은 `onerror`로만 구분한다.
 */
export function subscribeUnmatched(
  handlers: UnmatchedStreamHandlers,
  options: UnmatchedStreamOptions = {},
): { readonly close: () => void } {
  const config = options.config ?? apiConfig;
  const factory =
    options.eventSourceFactory ?? ((url, init) => new EventSource(url, init) as unknown as EventSourceLike);
  let closed = false;
  let reopenTimer: ReturnType<typeof setTimeout> | undefined;
  let attempt = 0;
  const url = apiUrl(unmatchedStreamPath(options.candidateId), config);
  const init = { withCredentials: config.credentials === 'include' };

  const onOpen = (): void => {
    if (closed) return;
    attempt = 0;
    handlers.onState('live');
  };
  const onUnmatched = (event: MessageEvent): void => {
    if (closed) return;
    let batch: UnmatchedBatch;
    try {
      batch = JSON.parse(String(event.data)) as UnmatchedBatch;
    } catch (cause) {
      handlers.onError?.(new Error('미등록 원본 묶음 JSON을 해석할 수 없다', { cause }));
      return;
    }
    if (!Array.isArray(batch.events)) {
      handlers.onError?.(new Error('미등록 원본 묶음에 events가 없다'));
      return;
    }
    handlers.onState('live');
    handlers.onBatch(batch);
  };
  let source: EventSourceLike;
  const onError = (): void => {
    if (closed) return;
    handlers.onState('disconnected');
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
    source.addEventListener('open', onOpen);
    source.addEventListener('unmatched', onUnmatched);
    source.onerror = onError;
  };
  connect();
  handlers.onState('connecting');

  return {
    close: () => {
      if (closed) return;
      closed = true;
      if (reopenTimer !== undefined) clearTimeout(reopenTimer);
      source.onerror = null;
      source.close();
    },
  };
}
