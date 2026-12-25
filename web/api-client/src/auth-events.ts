/**
 * 세션 만료 알림 한 곳 (access-forwarding.md AF-D7).
 *
 * 로그인한 채 쓰던 화면이 `401`을 받으면 세션이 끝난 것이다(유휴 30분·최대 12시간·다른 곳에서 끊김). 그때 화면을 로그인 화면으로
 * **넘기지 않고** 그 자리에 로그인 창을 띄운다 — 보던 거르기·옆 패널을 잃지 않게. 요청마다 401을 따로 다루지 않도록 HTTP 계층이
 * 여기로 알리고, 앱의 로그인 문(AuthGate)이 구독한다.
 *
 * 로그인 요청 자체(`POST /api/v1/session`)의 401은 "ID 또는 비밀번호가 틀렸다"라서 만료로 알리지 않는다.
 *
 * 스레드 안전성: 브라우저 단일 스레드에서만 쓴다.
 */

const listeners = new Set<() => void>();

/** 로그인 요청인가. 그 401은 자격 증명이 틀린 것이지 세션 만료가 아니다. */
function isLoginRequest(url: string, method: string): boolean {
  return method.toUpperCase() === 'POST' && /\/api\/v1\/session(?:\?|$)/.test(url);
}

/** HTTP 계층이 `401`을 받았을 때 부른다. */
export function reportUnauthorized(url: string, method: string): void {
  if (isLoginRequest(url, method)) return;
  for (const listener of listeners) listener();
}

/** `401`이 올 때마다 부른다. 돌려준 함수로 구독을 푼다(호출자가 반드시 푼다). */
export function subscribeUnauthorized(listener: () => void): () => void {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}
