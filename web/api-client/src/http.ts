/**
 * HTTP 호출 한 곳. 모든 API 호출이 여기를 지난다.
 *
 * - 주소는 `config.ts`가 정한다 (목 ↔ 실제 전환 지점).
 * - `X-Request-Id`를 보내고 받은 값을 오류에 담는다 (common.yaml §4).
 * - 오류는 `ApiError`로 올린다. 본문은 `application/problem+json`이다.
 */
import { apiConfig, apiUrl, type ApiConfig } from './config.js';
import { ApiError, asProblem } from './problem.js';
import { reportFailure, reportResponse } from './connection.js';
import { reportUnauthorized } from './auth-events.js';

export interface RequestOptions {
  readonly signal?: AbortSignal;
  readonly requestId?: string;
  readonly config?: ApiConfig;
  /**
   * 더 보낼 헤더. 지금 쓰는 곳은 내보내기의 `Idempotency-Key` 하나다(ADR-0007 §결정 4).
   *
   * `Accept`·`Content-Type`·`X-Request-Id`는 덮어쓰지 않는다 — 그 셋은 이 계층이 정한다.
   */
  readonly headers?: Readonly<Record<string, string>>;
  /**
   * 본문의 미디어 타입. 기본 `application/json`. 계정 고치기(access.yaml `updateUser`)가 `application/merge-patch+json`(RFC 7396)을 쓴다.
   */
  readonly contentType?: 'application/json' | 'application/merge-patch+json';
}

/** 요청 추적 ID. 서버가 그대로 쓴다 (common.yaml §4). */
export function newRequestId(): string {
  return globalThis.crypto.randomUUID();
}

function headers(
  requestId: string,
  body: boolean,
  extra?: Readonly<Record<string, string>>,
  contentType: string = 'application/json',
): Headers {
  const h = new Headers({ Accept: 'application/json, application/problem+json' });
  // 부르는 쪽 헤더를 먼저 넣고 이 계층의 것을 나중에 덮어쓴다 — Accept·Content-Type·X-Request-Id를
  // 바깥에서 바꾸면 응답 해석이 깨진다.
  if (extra !== undefined) {
    for (const [name, value] of Object.entries(extra)) h.set(name, value);
  }
  h.set('Accept', 'application/json, application/problem+json');
  h.set('X-Request-Id', requestId);
  if (body) h.set('Content-Type', contentType);
  return h;
}

async function parse<T>(response: Response, requestId: string): Promise<T> {
  const responseId = response.headers.get('X-Request-Id') ?? requestId;
  if (response.status === 204) return undefined as T;

  const text = await response.text();
  let payload: unknown = null;
  let malformed = false;
  if (text.length > 0) {
    try {
      payload = JSON.parse(text);
    } catch {
      payload = null;
      malformed = true;
    }
  }

  if (!response.ok) {
    throw new ApiError(response.status, asProblem(payload), responseId);
  }
  if (malformed) {
    // 스트리밍 검색은 200을 보낸 뒤 실패하면 본문을 끝맺지 않는다(data-query.yaml searchLogs).
    // 닫히지 않은 JSON을 빈 결과나 잘린 결과로 보이면 안 되므로 실패로 올린다.
    throw new Error(`응답 본문이 완결된 JSON이 아니다 (HTTP ${response.status}). 서버가 도중에 실패했을 수 있다.`);
  }
  return payload as T;
}

/** `fetch`를 부르고 결과로 연결 상태를 갱신한다(connection.ts). 실패는 그대로 다시 던진다. */
async function trackedFetch(url: string, init: RequestInit): Promise<Response> {
  let response: Response;
  try {
    response = await fetch(url, init);
  } catch (cause) {
    reportFailure(cause);
    throw cause;
  }
  reportResponse(response.status);
  if (response.status === 401) reportUnauthorized(url, init.method ?? 'GET');
  return response;
}

export async function getJson<T>(path: string, options: RequestOptions = {}): Promise<T> {
  const requestId = options.requestId ?? newRequestId();
  const config = options.config ?? apiConfig;
  const response = await trackedFetch(apiUrl(path, config), {
    method: 'GET',
    headers: headers(requestId, false, options.headers),
    credentials: config.credentials,
    signal: options.signal,
  });
  return parse<T>(response, requestId);
}

export async function sendJson<T>(
  method: 'POST' | 'PUT' | 'PATCH' | 'DELETE',
  path: string,
  body: unknown,
  options: RequestOptions = {},
): Promise<T> {
  const requestId = options.requestId ?? newRequestId();
  const config = options.config ?? apiConfig;
  const response = await trackedFetch(apiUrl(path, config), {
    method,
    headers: headers(requestId, body !== undefined, options.headers, options.contentType),
    credentials: config.credentials,
    body: body === undefined ? undefined : JSON.stringify(body),
    signal: options.signal,
  });
  return parse<T>(response, requestId);
}

/**
 * 이진 본문 하나를 보낸다(`application/octet-stream`). 지금 쓰는 곳은 설정 백업 파일 올리기 하나다(system.yaml `uploadBackup`, 64 MiB 상한).
 * 응답은 JSON이다.
 */
export async function sendBytes<T>(path: string, body: Blob, options: RequestOptions = {}): Promise<T> {
  const requestId = options.requestId ?? newRequestId();
  const config = options.config ?? apiConfig;
  const h = headers(requestId, true, options.headers, 'application/octet-stream');
  const response = await trackedFetch(apiUrl(path, config), {
    method: 'POST',
    headers: h,
    credentials: config.credentials,
    body,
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
