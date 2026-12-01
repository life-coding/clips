/**
 * 서버 주소 설정 — **여기 한 곳만 바꾼다.**
 *
 * 목 서버 ↔ 실제 서버 전환에 코드 수정이 없어야 한다 (J1 "개발 방식: 목 서버 우선").
 * 값은 빌드 시점의 환경변수에서 온다. 자세한 조합은 web/README.md에 있다.
 *
 * | 환경변수 | 뜻 | 기본값 |
 * |---|---|---|
 * | `VITE_API_BASE_URL` | API 기준 주소. 빈 문자열이면 같은 오리진(개발 서버 프록시) | `''` |
 * | `VITE_API_CREDENTIALS` | `include`면 세션 쿠키를 교차 오리진에도 보낸다 | `same-origin` |
 */

/** 빌드 주입 환경변수. Vite가 아닌 환경(목 서버, 테스트)에서는 비어 있다. */
interface ApiEnv {
  readonly VITE_API_BASE_URL?: string;
  readonly VITE_API_CREDENTIALS?: string;
}

export interface ApiConfig {
  /** `/api/v1/...` 앞에 붙는 기준 주소. 끝에 `/`를 두지 않는다. */
  readonly baseUrl: string;
  readonly credentials: RequestCredentials; // gitleaks:allow — fetch 옵션 이름이다. 비밀값이 아니다
}

function readEnv(): ApiEnv {
  // import.meta.env는 Vite 전용이다. Node(목 서버·테스트)에서도 깨지지 않게 감싼다.
  const meta = import.meta as ImportMeta & { env?: ApiEnv };
  return meta.env ?? {};
}

function normalizeBaseUrl(raw: string): string {
  return raw.replace(/\/+$/, '');
}

export function resolveApiConfig(env: ApiEnv = readEnv()): ApiConfig {
  // VITE_API_CREDENTIALS는 환경변수 이름이고 값은 쿠키 전송 모드다. 비밀값이 아니다.
  const credentials = env.VITE_API_CREDENTIALS === 'include' ? 'include' : 'same-origin'; // gitleaks:allow
  return {
    baseUrl: normalizeBaseUrl(env.VITE_API_BASE_URL ?? ''),
    credentials,
  };
}

/** 이 번들이 쓰는 설정. 런타임에 바뀌지 않는다. */
export const apiConfig: ApiConfig = resolveApiConfig();

export function apiUrl(path: string, config: ApiConfig = apiConfig): string {
  if (!path.startsWith('/')) throw new Error(`API 경로는 "/"로 시작해야 한다: ${path}`);
  return `${config.baseUrl}${path}`;
}
