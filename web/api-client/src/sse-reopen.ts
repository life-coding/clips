/**
 * SSE 다시 열기(파이프라인·미등록 원본 스트림이 함께 쓴다).
 *
 * 브라우저 `EventSource`는 네트워크가 끊기면 스스로 재연결하지만, 재연결 응답이 HTTP 오류(502·401 등)거나 형식이 틀리면
 * 연결을 **영구히 닫는다**(`readyState === CLOSED`, HTML 표준 "fail the connection"). server 재시작 중 프록시가 502를 한 번
 * 주면 새로 고침 전까지 "끊김"에 고정된다. 그래서 닫힌 것을 보면 백오프로 직접 새로 연다.
 */

/** `EventSource.CLOSED`. 브라우저 밖(테스트)에서도 같은 값을 쓰려고 숫자로 둔다. */
export const EVENT_SOURCE_CLOSED = 2;
/** 첫 다시 열기까지 기다리는 시간. 두 배씩 늘려 {@link REOPEN_MAX_MS}에서 멈춘다. */
export const REOPEN_BASE_MS = 1_000;
export const REOPEN_MAX_MS = 30_000;

/** n번째(0부터) 다시 열기 전 대기. server가 내려간 동안 요청을 몰아 보내지 않게 늘린다. */
export function reopenDelay(attempt: number): number {
  return Math.min(REOPEN_MAX_MS, REOPEN_BASE_MS * 2 ** Math.min(attempt, 10));
}
