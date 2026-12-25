/**
 * 바깥 도구 바로가기 설정 (J10 결정 2b): System › Tools › Log generator.
 *
 * 콘솔에서 부하를 거는 패널은 없앴다. 대신 단독 loggen(B3 `loggen serve`)의 화면을 새 탭으로 연다.
 * 제품 빌드에서 설정이 없으면 메뉴에 나오지 않는다 — 운영 콘솔에서 부하 도구로 가는 길을 기본으로 열지 않는다.
 *
 * | 환경변수 | 뜻 | 기본값 |
 * |---|---|---|
 * | `VITE_LOGGEN_URL` | loggen 화면 주소(`http(s)`만) | 개발 빌드: `http://127.0.0.1:8090/`, 제품 빌드: 없음(메뉴 숨김) |
 * | `VITE_ENGINE_TOOLS` | `1`이면 검색·통계의 엔진 고르기·비교 단추를 보인다(J46, SS-D24 — PoC 측정용) | 없음(숨김 — 개발 서버도 숨긴다. 측정할 때만 켠다) |
 */

/** `loggen serve`의 기본 바인딩(tools/loggen/serve.go `defaultListen`). 개발 빌드에서만 쓴다. */
export const DEV_LOGGEN_URL = 'http://127.0.0.1:8090/';

export interface ToolsEnv {
  readonly DEV?: boolean;
  readonly VITE_LOGGEN_URL?: string;
  readonly VITE_ENGINE_TOOLS?: string;
}

/**
 * Log generator 주소. 메뉴에 두지 않으면 `null`.
 *
 * - 설정값이 있으면 그것을 쓴다(제품 빌드라도). `http:`·`https:`가 아니면 버린다 — `javascript:` 같은 주소를 링크로 만들지 않는다.
 * - 설정값이 없으면 개발 빌드에서만 기본 주소를 쓴다.
 */
export function resolveLoggenUrl(env: ToolsEnv): string | null {
  const configured = env.VITE_LOGGEN_URL?.trim() ?? '';
  if (configured.length > 0) return safeHttpUrl(configured);
  return env.DEV === true ? DEV_LOGGEN_URL : null;
}

function safeHttpUrl(raw: string): string | null {
  try {
    const url = new URL(raw);
    return url.protocol === 'http:' || url.protocol === 'https:' ? url.href : null;
  } catch {
    // 주소로 읽히지 않는 설정값이다. 메뉴를 숨기는 것이 맞는 처리라 오류로 올리지 않는다.
    return null;
  }
}

/** 이 번들의 설정. import.meta.env는 Vite가 빌드 때 채운다(테스트에서는 vitest가 채운다). */
export function bundleToolsEnv(): ToolsEnv {
  // Vite는 `import.meta.env`라는 글자 그대로를 빌드 값으로 바꾼다. `import.meta`를 변수에 담아 읽으면 바꾸지 못해 빈 값이 된다.
  return (import.meta as ImportMeta & { env?: ToolsEnv }).env ?? {};
}

/**
 * 검색·통계 화면의 엔진 고르기·엔진 비교를 보일까(J46, SS-D24). 엔진 비교는 PoC 측정·개발용이라 제품 화면에서는 숨긴다 —
 * 운영자가 고를 일이 없고, 고르면 같은 질문에 엔진마다 다른 답을 보는 혼란만 생긴다. 숨기면 늘 기본 엔진이다.
 * 개발 서버(`DEV`)라도 켜지 않는다 — 개발 중 보는 화면이 제품 화면과 같아야 빈칸·중복을 같은 눈으로 본다. 측정할 때만 플래그로 켠다.
 */
export function engineToolsEnabled(env: ToolsEnv = { VITE_ENGINE_TOOLS: bundleEngineFlag() }): boolean {
  return env.VITE_ENGINE_TOOLS?.trim() === '1';
}

/** 빌드 플래그. `import.meta.env.<이름>` 글자 그대로여야 Vite가 빌드 값으로 바꾼다(위 `bundleToolsEnv`의 주석과 같은 이유). */
function bundleEngineFlag(): string | undefined {
  const value: unknown = import.meta.env.VITE_ENGINE_TOOLS;
  return typeof value === 'string' ? value : undefined;
}
