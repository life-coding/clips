/**
 * loggen serve API 호출 (spec/openapi/loadgen.yaml). 타입은 생성물에서 가져온다.
 *
 * 모든 요청에 Authorization: Bearer를 싣는다. 401이면 토큰을 지우고 입력 화면으로 돌린다.
 */
import type { components } from './generated/loadgen.ts';
import { clearToken, loadToken } from './auth.ts';

type S = components['schemas'];
export type ToolInfo = S['ToolInfo'];
export type Catalog = S['Catalog'];
export type Target = S['Target'];
export type SavedTarget = S['SavedTarget'];
export type TargetCheck = S['TargetCheck'];
export type TemplateSummary = S['TemplateSummary'];
export type Template = S['Template'];
export type TemplateField = S['TemplateField'];
export type Generator = S['Generator'];
export type GeneratorKind = S['GeneratorKind'];
export type PreviewResult = S['PreviewResult'];
export type Scenario = S['Scenario'];
export type ScenarioSummary = S['ScenarioSummary'];
export type ScenarioValidation = S['ScenarioValidation'];
export type RunStatus = S['RunStatus'];
export type RunSample = S['RunSample'];
export type RunSummary = S['RunSummary'];
export type RunRecord = S['RunRecord'];
export type TargetStatus = S['TargetStatus'];
export type StoredCountResult = S['StoredCountResult'];
export type VerifySpec = NonNullable<S['VerifySpec']>;

/** RFC 9457 Problem 응답. 화면이 이유와 칸별 오류를 보여 준다. */
export class ApiError extends Error {
  readonly status: number;
  readonly type: string;
  readonly items: readonly { reason: string; field?: string }[];
  constructor(status: number, type: string, detail: string, items: readonly { reason: string; field?: string }[]) {
    super(detail);
    this.status = status;
    this.type = type;
    this.items = items;
  }
}

let onUnauthorized: () => void = () => {};
/** 401을 받으면 부를 함수(App이 토큰 입력 화면으로 돌린다). */
export function setUnauthorizedHandler(fn: () => void): void {
  onUnauthorized = fn;
}

const BASE = '/api/v1/loadgen';

function isRecord(v: unknown): v is Record<string, unknown> {
  return typeof v === 'object' && v !== null && !Array.isArray(v);
}

async function toError(res: Response): Promise<ApiError> {
  let body: unknown = null;
  try {
    body = await res.json();
  } catch {
    body = null;
  }
  if (isRecord(body)) {
    const items = Array.isArray(body['errors'])
      ? body['errors'].filter(isRecord).map((e) => ({
          reason: typeof e['reason'] === 'string' ? e['reason'] : '',
          field: typeof e['field'] === 'string' ? e['field'] : undefined,
        }))
      : [];
    return new ApiError(
      res.status,
      typeof body['type'] === 'string' ? body['type'] : '',
      typeof body['detail'] === 'string' ? body['detail'] : res.statusText,
      items,
    );
  }
  return new ApiError(res.status, '', res.statusText || `HTTP ${res.status}`, []);
}

export async function request<T>(method: string, path: string, body?: unknown, token = loadToken()): Promise<T> {  // gitleaks:allow — 매개변수 기본값
  const headers: Record<string, string> = { Accept: 'application/json' };
  if (token !== null) headers['Authorization'] = `Bearer ${token}`;
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  const res = await fetch(BASE + path, {
    method,
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
    credentials: 'omit', // 쿠키를 싣지 않는다(토큰은 헤더로만)
    cache: 'no-store',
  });
  if (res.status === 401) {
    clearToken();
    onUnauthorized();
    throw await toError(res);
  }
  if (!res.ok) throw await toError(res);
  if (res.status === 204) return undefined as T;
  return (await res.json()) as T;
}

/** 내보내기: 인증 머리를 실어 받아 파일로 저장한다(링크로 열면 토큰을 실을 수 없다). */
export async function download(path: string, filename: string): Promise<void> {
  const token = loadToken();  // gitleaks:allow — 저장된 토큰을 읽는 호출이다
  const res = await fetch(BASE + path, {
    headers: token === null ? {} : { Authorization: `Bearer ${token}` },
    credentials: 'omit',
  });
  if (!res.ok) throw await toError(res);
  const blob = await res.blob();
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = filename;
  a.click();
  URL.revokeObjectURL(url);
}

const enc = encodeURIComponent;

export const api = {
  info: (token?: string) => request<ToolInfo>('GET', '/info', undefined, token ?? loadToken()),
  catalog: () => request<Catalog>('GET', '/catalog'),
  targets: () => request<{ items: SavedTarget[] }>('GET', '/targets'),
  createTarget: (t: Target) => request<SavedTarget>('POST', '/targets', t),
  replaceTarget: (id: string, t: Target) => request<SavedTarget>('PUT', `/targets/${enc(id)}`, t),
  deleteTarget: (id: string) => request<void>('DELETE', `/targets/${enc(id)}`),
  checkTarget: (id: string) => request<TargetCheck>('POST', `/targets/${enc(id)}/check`),
  templates: () => request<{ items: TemplateSummary[] }>('GET', '/templates'),
  template: (id: string) => request<Template>('GET', `/templates/${enc(id)}`),
  createTemplate: (t: Template) => request<Template>('POST', '/templates', t),
  replaceTemplate: (id: string, t: Template) => request<Template>('PUT', `/templates/${enc(id)}`, t),
  deleteTemplate: (id: string) => request<void>('DELETE', `/templates/${enc(id)}`),
  preview: (template: Template, seed: number | null, count = 10) =>
    request<PreviewResult>('POST', '/templates/preview', { template, seed, count }),
  importTemplates: (bundle: unknown, onConflict: 'fail' | 'replace' | 'rename') =>
    request<{ imported: string[]; skipped: number }>('POST', `/templates/import?on_conflict=${onConflict}`, bundle),
  scenarios: () => request<{ items: ScenarioSummary[] }>('GET', '/scenarios'),
  scenario: (id: string) => request<Scenario>('GET', `/scenarios/${enc(id)}`),
  createScenario: (s: Scenario) => request<Scenario>('POST', '/scenarios', s),
  replaceScenario: (id: string, s: Scenario) => request<Scenario>('PUT', `/scenarios/${enc(id)}`, s),
  deleteScenario: (id: string) => request<void>('DELETE', `/scenarios/${enc(id)}`),
  validate: (s: Scenario) => request<ScenarioValidation>('POST', '/scenarios/validate', s),
  start: (body: { scenario: Scenario } | { scenario_id: string }) => request<RunStatus>('POST', '/runs', body),
  current: (since: number) => request<RunStatus>('GET', `/runs/current?since_seq=${since}`),
  stop: () => request<RunStatus>('POST', '/runs/current/stop'),
  setRate: (eps: number) => request<RunStatus>('PUT', '/runs/current/rate', { eps }),
  runs: () => request<{ items: RunSummary[] }>('GET', '/runs?limit=200'),
  run: (id: string) => request<RunRecord>('GET', `/runs/${enc(id)}`),
  deleteRun: (id: string) => request<void>('DELETE', `/runs/${enc(id)}`),
  verify: (id: string, spec: VerifySpec) => request<StoredCountResult>('POST', `/runs/${enc(id)}/verify`, spec),
};
