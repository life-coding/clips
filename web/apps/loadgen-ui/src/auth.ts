/**
 * 접근 토큰 다루기 (B3 lead 결정 2).
 *
 * 도구는 시작할 때 `https://host:8090/#token=…`을 찍는다. 조각(`#`)은 서버로 가지 않아 접근 기록에
 * 남지 않는다. 화면은 그것을 sessionStorage로 옮기고 **주소창에서 지운다** — 화면을 공유하거나
 * 주소를 복사해도 토큰이 따라가지 않게. 토큰은 쿠키로 쓰지 않는다(CSRF가 성립하지 않게, 요청마다 헤더).
 */
const KEY = 'loadgen.token';

/** 주소의 #token=을 읽어 저장하고 주소에서 지운다. 저장된 토큰을 돌려준다(없으면 null). */
export function takeTokenFromLocation(loc: Location = window.location, hist: History = window.history): string | null {
  const hash = loc.hash.startsWith('#') ? loc.hash.slice(1) : loc.hash;
  const params = new URLSearchParams(hash);
  const fromHash = params.get('token');
  if (fromHash !== null && fromHash.trim() !== '') {
    saveToken(fromHash.trim());
    params.delete('token');
    const rest = params.toString();
    hist.replaceState(null, '', loc.pathname + loc.search + (rest === '' ? '#/run' : `#${rest}`));
  }
  return loadToken();
}

export function loadToken(): string | null {
  try {
    return globalThis.sessionStorage?.getItem(KEY) ?? null;
  } catch {
    return null; // 저장소를 쓸 수 없는 브라우저 설정. 다시 입력받는다
  }
}

export function saveToken(token: string): void {
  try {
    globalThis.sessionStorage?.setItem(KEY, token);
  } catch {
    // 저장할 수 없으면 이번 화면에서만 쓴다(api.ts가 메모리에도 들고 있다).
  }
}

export function clearToken(): void {
  try {
    globalThis.sessionStorage?.removeItem(KEY);
  } catch {
    // 위와 같다
  }
}
