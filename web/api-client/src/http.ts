/**
 * HTTP 호출 한 곳. 모든 API 호출이 여기를 지난다.
 *
 * - 주소는 `config.ts`가 정한다 (목 ↔ 실제 전환 지점).
 * - `X-Request-Id`를 보내고 받은 값을 오류에 담는다 (common.yaml §4).
 * - 오류는 `ApiError`로 올린다. 본문은 `application/problem+json`이다.
 */
import { apiConfig, apiUrl, type ApiConfig } from './config.js';
import { ApiError, asProblem } from './problem.js';

export interface RequestOptions {
  readonly signal?: AbortSignal;
  readonly requestId?: string;
  readonly config?: ApiConfig;
}

/** 요청 추적 ID. 서버가 그대로 쓴다 (common.yaml §4). */
export function newRequestId(): string {
  return globalThis.crypto.randomUUID();
}

function headers(requestId: string, body: boolean): Headers {
  const h = new Headers({ Accept: 'application/json, application/problem+json' });
  h.set('X-Request-Id', requestId);
  if (body) h.set('Content-Type', 'application/json');
  return h;
}

async function parse<T>(response: Response, requestId: string): Promise<T> {
  const responseId = response.headers.get('X-Request-Id') ?? requestId;
  if (response.status === 204) return undefined as T;

  const text = await response.text();
  let payload: unknown = null;
  if (text.length > 0) {
    try {
      payload = JSON.parse(text);
    } catch {
      payload = null;
    }
  }

  if (!response.ok) {
    throw new ApiError(response.status, asProblem(payload), responseId);
  }
  return payload as T;
}

export async function getJson<T>(path: string, options: RequestOptions = {}): Promise<T> {
  const requestId = options.requestId ?? newRequestId();
  const config = options.config ?? apiConfig;
  const response = await fetch(apiUrl(path, config), {
    method: 'GET',
    headers: headers(requestId, false),
    credentials: config.credentials,  // gitleaks:allow — fetch 옵션 이름이다. 비밀값이 아니다
    signal: options.signal,
  });
  return parse<T>(response, requestId);
}

export async function sendJson<T>(
  method: 'POST' | 'PUT' | 'DELETE',
  path: string,
  body: unknown,
  options: RequestOptions = {},
): Promise<T> {
  const requestId = options.requestId ?? newRequestId();
  const config = options.config ?? apiConfig;
  const response = await fetch(apiUrl(path, config), {
    method,
    headers: headers(requestId, body !== undefined),
    credentials: config.credentials,  // gitleaks:allow — fetch 옵션 이름이다. 비밀값이 아니다
    body: body === undefined ? undefined : JSON.stringify(body),
    signal: options.signal,
  });
  return parse<T>(response, requestId);
}

/** 쿼리 문자열을 만든다. `undefined`·`null`은 보내지 않는다. */
export function query(params: Record<string, string | number | undefined | null>): string {
  const search = new URLSearchParams();
  for (const [key, value] of Object.entries(params)) {
    if (value === undefined || value === null || value === '') continue;
    search.set(key, String(value));
  }
  const qs = search.toString();
  return qs.length > 0 ? `?${qs}` : '';
}
