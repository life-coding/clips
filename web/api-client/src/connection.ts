/**
 * API 연결 상태 한 곳.
 *
 * 머리말이 "지금 서버에 붙어 있는가"를 보여주려고 둔다(J4). 따로 상태 확인 요청을 보내지 않고,
 * **화면이 이미 보내는 요청의 결과**로 판단한다 — 확인 요청을 주기적으로 보내면 부하·테스트의 요청 수가
 * 화면과 무관하게 늘어난다.
 *
 * 판단 규칙:
 * - 응답이 왔으면(4xx·5xx 포함) `reachable` — 서버가 답했다. 단 502·503·504는 프록시(개발 서버)가
 *   뒤의 서버에 닿지 못했다는 뜻이라 `unreachable`로 본다.
 * - `fetch`가 던졌으면(네트워크 오류) `unreachable`. 사용자가 끊은 요청(`AbortError`)은 상태를 바꾸지 않는다.
 *
 * 스레드 안전성: 브라우저 단일 스레드에서만 쓴다. 구독자는 상태가 바뀔 때만 불린다.
 */

export type ConnectionState = 'unknown' | 'reachable' | 'unreachable';

export interface ConnectionStatus {
  readonly state: ConnectionState;
  /** 마지막으로 상태를 정한 시각(epoch ms). `unknown`이면 `null`. */
  readonly at: number | null;
}

/** 프록시가 뒤 서버에 닿지 못했을 때 내는 상태 코드. */
const GATEWAY_FAILURES: ReadonlySet<number> = new Set([502, 503, 504]);

let current: ConnectionStatus = { state: 'unknown', at: null };
const listeners = new Set<() => void>();

function set(state: ConnectionState): void {
  const changed = current.state !== state;
  current = { state, at: Date.now() };
  if (changed) for (const listener of listeners) listener();
}

/** 지금 상태. `useSyncExternalStore`의 getSnapshot으로 쓴다 — 바뀌지 않으면 같은 객체를 돌려준다. */
export function getConnectionStatus(): ConnectionStatus {
  return current;
}

/** 상태가 바뀔 때 부른다. 돌려준 함수로 구독을 푼다(호출자가 반드시 푼다). */
export function subscribeConnection(listener: () => void): () => void {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

/** HTTP 응답을 받았을 때. */
export function reportResponse(status: number): void {
  set(GATEWAY_FAILURES.has(status) ? 'unreachable' : 'reachable');
}

/** 요청이 응답 없이 실패했을 때. 사용자가 끊은 요청은 무시한다(연결 문제가 아니다). */
export function reportFailure(cause: unknown): void {
  if (cause instanceof DOMException && cause.name === 'AbortError') return;
  set('unreachable');
}

/** 실시간 스트림이 열렸거나(`true`) 끊겼을 때(`false`). */
export function reportStream(open: boolean): void {
  set(open ? 'reachable' : 'unreachable');
}

/** 테스트 전용: 상태를 처음으로 돌린다. */
export function resetConnectionStatus(): void {
  current = { state: 'unknown', at: null };
  for (const listener of listeners) listener();
}
