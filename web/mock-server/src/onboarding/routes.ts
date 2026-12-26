/**
 * 로그 유형 등록 API의 목 라우팅 (spec/openapi/log-onboarding.yaml, 초안).
 *
 * 권한: 바꾸는 요청(GET 말고 전부 — 제안·미리보기 포함)은 change 권한이 있어야 한다. 검사는 server.ts `changeTarget`이
 * 이 경로에 오기 전에 한다(실제 server의 x-permission `ingest:config:write`와 같게).
 */
import { badRequest } from '../problems.ts';
import { OCSF_CATALOG } from './ocsf-catalog.ts';
import type { OnboardingStore } from './store.ts';

export interface RouteResult {
  readonly status: number;
  /** `undefined`면 본문 없이(204) 보낸다. */
  readonly body?: unknown;
  readonly location?: string;
}

const BASE = '/api/v1/ingest';
const ID = '([^/]+)';

function decode(segment: string | undefined): string {
  const value = decodeURIComponent(segment ?? '');
  if (value.length === 0 || value.length > 64) throw badRequest('경로의 ID가 비었거나 64자를 넘는다.');
  return value;
}

/**
 * 이 API의 경로가 아니면 `null`. 본문은 필요할 때만 읽는다(`readBody`).
 * SSE(`/unmatched/stream`)는 응답 객체가 필요해 server.ts가 따로 연다.
 */
export async function routeOnboarding(
  store: OnboardingStore,
  method: string,
  url: URL,
  readBody: () => Promise<unknown>,
): Promise<RouteResult | null> {
  const path = url.pathname;
  if (!path.startsWith(`${BASE}/`) || path === `${BASE}/raw`) return null;
  const params = url.searchParams;
  let match: RegExpExecArray | null;

  if (path === `${BASE}/candidates` && method === 'GET') return { status: 200, body: store.listCandidates(params) };
  if ((match = new RegExp(`^${BASE}/candidates/${ID}$`).exec(path)) && method === 'GET') {
    return { status: 200, body: store.getCandidate(decode(match[1])) };
  }
  if ((match = new RegExp(`^${BASE}/candidates/${ID}/status$`).exec(path)) && method === 'PUT') {
    return { status: 200, body: store.setCandidateStatus(decode(match[1]), await readBody()) };
  }
  if ((match = new RegExp(`^${BASE}/candidates/${ID}/quarantine$`).exec(path)) && method === 'GET') {
    return { status: 200, body: store.quarantine(decode(match[1]), params) };
  }
  if ((match = new RegExp(`^${BASE}/candidates/${ID}/reprocess$`).exec(path)) && method === 'POST') {
    return { status: 202, body: store.reprocess(decode(match[1])) };
  }
  if (path === `${BASE}/suggestion` && method === 'POST') return { status: 200, body: store.suggest(await readBody()) };
  if (path === `${BASE}/sample-suggestion` && method === 'POST') return { status: 200, body: store.suggestPasted(await readBody()) };
  if (path === `${BASE}/ocsf/classes` && method === 'GET') return { status: 200, body: OCSF_CATALOG };
  if (path === `${BASE}/mapping-preview` && method === 'POST') return { status: 200, body: store.preview(await readBody()) };
  if (path === `${BASE}/log-types` && method === 'GET') return { status: 200, body: store.listLogTypes(params) };
  if (path === `${BASE}/log-types` && method === 'POST') {
    const created = store.createLogType(await readBody());
    return { status: 201, body: created, location: `${BASE}/log-types/${encodeURIComponent(created.log_type.id)}` };
  }
  if ((match = new RegExp(`^${BASE}/log-types/${ID}$`).exec(path)) && method === 'GET') {
    return { status: 200, body: store.getLogType(decode(match[1])) };
  }
  if ((match = new RegExp(`^${BASE}/log-types/${ID}/draft$`).exec(path))) {
    const id = decode(match[1]);
    if (method === 'PUT') return { status: 200, body: store.saveDraft(id, await readBody()) };
    if (method === 'DELETE') {
      store.discardDraft(id);
      return { status: 204 };
    }
  }
  if ((match = new RegExp(`^${BASE}/log-types/${ID}/versions$`).exec(path)) && method === 'GET') {
    return { status: 200, body: store.listVersions(decode(match[1])) };
  }
  if ((match = new RegExp(`^${BASE}/log-types/${ID}/versions/${ID}$`).exec(path)) && method === 'GET') {
    return { status: 200, body: store.getVersion(decode(match[1]), decode(match[2])) };
  }
  if ((match = new RegExp(`^${BASE}/log-types/${ID}/activations$`).exec(path))) {
    const id = decode(match[1]);
    if (method === 'GET') return { status: 200, body: store.listActivations(id) };
    if (method === 'POST') return { status: 202, body: store.activate(id, await readBody()) };
  }
  return null;
}
