/**
 * J42 목 경로 — 값 자동완성(`suggestLogValues`), 저장된 검색(`/logs/saved-searches`), 내보내기 크기 어림(`estimateLogExport`).
 * 계약: spec/openapi/data-query.yaml. 진짜 구현은 server(data-query `ValueSuggestions`·`JdbcSavedSearchStore`, app-visibility-search).
 *
 * 권한(목): 공유 검색은 지금 세션이 `change`를 가져야 한다(읽기 관리자는 개인 검색만 — J42). 주인만 고치고 지운다.
 */
import { randomUUID } from 'node:crypto';
import { parseMockDsl } from './dsl.ts';
import { evaluateFilter } from './ir-filter.ts';
import type { MockEvent } from './log-store.ts';
import { HttpProblem, badRequest, notFound } from './problems.ts';

/** 계약 상한(ValueSuggestRequest·ValueSuggestResponse). */
const MAX_LIMIT = 20;
const DEFAULT_LIMIT = 10;
const MAX_PREFIX = 256;
const WINDOW_MS = 24 * 3_600_000;
/** 내보내기 상한 1 GiB(SS-D16). */
const EXPORT_LIMIT_BYTES = 1024 * 1024 * 1024;
/** 목 어림의 한 줄 평균 바이트(서버는 표본으로 잰다 — 목은 고정 값). */
const MOCK_LINE_BYTES = 420;
const MAX_PER_OWNER = 100;
const MAX_SHARED = 500;
const ID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
const FIELD_NAME = /^[A-Za-z_][A-Za-z0-9_.-]{0,127}$/;

type Json = Record<string, unknown>;

export interface MockActor {
  readonly id: string;
  readonly displayName: string;
  readonly canShare: boolean;
}

interface Saved {
  id: string;
  name: string;
  visibility: 'private' | 'shared';
  dsl: string;
  time: { relative_seconds: number } | { from: string; to: string };
  columns: string[] | null;
  view_state: string | null;
  owner: { user_id: string; display_name: string };
  created_at: string;
  updated_at: string;
}

const isObject = (v: unknown): v is Json => typeof v === 'object' && v !== null && !Array.isArray(v);

function timeRange(value: unknown): { from: number; to: number } {
  if (!isObject(value) || typeof value['from'] !== 'string' || typeof value['to'] !== 'string') {
    throw new HttpProblem(400, 'urn:problem:data.query.time-range-required', '시간 범위가 없다', 'time_range가 없다');
  }
  const from = Date.parse(value['from']);
  const to = Date.parse(value['to']);
  if (!Number.isFinite(from) || !Number.isFinite(to) || from >= to) {
    throw new HttpProblem(400, 'urn:problem:data.query.invalid-time-range', '시간 범위가 올바르지 않다', 'to는 from보다 커야 한다');
  }
  return { from, to };
}

/** `POST /api/v1/logs/suggest` — 끝에서 24시간, 건수 상위, 문자열은 prefix(대소문자 무시). */
export function suggestValues(body: unknown, events: readonly MockEvent[]): Json {
  if (!isObject(body)) throw badRequest('본문이 객체가 아니다.');
  const allowed = new Set(['field', 'prefix', 'dsl', 'time_range', 'limit', 'engine']);
  for (const key of Object.keys(body)) if (!allowed.has(key)) throw badRequest(`모르는 칸: ${key}`);
  const field = body['field'];
  if (typeof field !== 'string' || !FIELD_NAME.test(field)) throw badRequest('field가 필드 이름이 아니다.');
  const prefix = typeof body['prefix'] === 'string' ? body['prefix'] : '';
  if (prefix.length > MAX_PREFIX) throw badRequest(`prefix는 ${MAX_PREFIX}자 이하다.`);
  const limit = body['limit'] === undefined ? DEFAULT_LIMIT : body['limit'];
  if (typeof limit !== 'number' || !Number.isInteger(limit) || limit < 1 || limit > MAX_LIMIT) {
    throw badRequest(`limit은 1~${MAX_LIMIT}의 정수다.`);
  }
  const range = timeRange(body['time_range']);
  const from = Math.max(range.from, range.to - WINDOW_MS);
  const filter = typeof body['dsl'] === 'string' ? parseMockDsl(body['dsl']) : null;
  const folded = prefix.toLowerCase();
  const counts = new Map<string, { value: unknown; count: number }>();
  for (const event of events) {
    const at = Date.parse(String(event['event_time']));
    if (!(at >= from && at < range.to)) continue;
    if (filter !== null && !evaluateFilter(filter as never, event)) continue;
    const value = event[field];
    if (value === null || value === undefined || Array.isArray(value)) continue;
    if (folded !== '' && !String(value).toLowerCase().startsWith(folded)) continue;
    const key = String(value);
    const slot = counts.get(key);
    if (slot === undefined) counts.set(key, { value, count: 1 });
    else slot.count += 1;
  }
  const values = [...counts.values()].sort((a, b) => b.count - a.count).slice(0, limit);
  return {
    field,
    values: values.map((v) => ({ value: v.value, count: v.count })),
    complete: true,
    reason: null,
    covered: { from: new Date(from).toISOString(), to: new Date(range.to).toISOString() },
    from_rollup: false,
  };
}

/** `POST /api/v1/logs/export/estimate` — 기간 안 건수 × 고정 줄 바이트. */
export function estimateExport(body: unknown, events: readonly MockEvent[]): Json {
  if (!isObject(body)) throw badRequest('본문이 객체가 아니다.');
  const range = timeRange(body['time_range']);
  const filter = typeof body['dsl'] === 'string' ? parseMockDsl(body['dsl']) : null;
  let count = 0;
  for (const event of events) {
    const at = Date.parse(String(event['event_time']));
    if (at >= range.from && at < range.to && (filter === null || evaluateFilter(filter as never, event))) count++;
  }
  const estimated = count * MOCK_LINE_BYTES;
  return { estimated_bytes: estimated, limit_bytes: EXPORT_LIMIT_BYTES, exceeds_limit: estimated > EXPORT_LIMIT_BYTES, range_clamped: false };
}

/** 저장된 검색 목 저장소(프로세스 메모리). */
export class SavedSearchStore {
  private readonly rows = new Map<string, Saved>();

  list(actor: MockActor): Json {
    const items = [...this.rows.values()]
      .filter((row) => row.owner.user_id === actor.id || row.visibility === 'shared')
      .sort((a, b) => b.updated_at.localeCompare(a.updated_at))
      .map((row) => this.view(row, actor));
    return { items };
  }

  create(body: unknown, actor: MockActor, nowMs: number): Json {
    const input = read(body);
    if (input.visibility === 'shared' && !actor.canShare) throw forbidden('공유 검색은 변경 권한(일반 관리자 이상)이 있어야 만든다. 개인 검색으로 저장한다');
    const owned = [...this.rows.values()].filter((row) => row.owner.user_id === actor.id).length;
    if (owned >= MAX_PER_OWNER) throw limit(`저장된 검색은 사람마다 ${MAX_PER_OWNER}개까지다`);
    if (input.visibility === 'shared' && this.sharedCount() >= MAX_SHARED) throw limit(`공유 검색은 ${MAX_SHARED}개까지다`);
    const at = new Date(nowMs).toISOString();
    const row: Saved = { ...input, id: randomUUID(), owner: { user_id: actor.id, display_name: actor.displayName }, created_at: at, updated_at: at };
    this.rows.set(row.id, row);
    return this.view(row, actor);
  }

  update(id: string, body: unknown, actor: MockActor, nowMs: number): Json {
    const row = this.owned(id, actor);
    const input = read(body);
    if (input.visibility === 'shared' && !actor.canShare) throw forbidden('공유 검색은 변경 권한(일반 관리자 이상)이 있어야 만든다');
    if (input.visibility === 'shared' && row.visibility !== 'shared' && this.sharedCount() >= MAX_SHARED) throw limit(`공유 검색은 ${MAX_SHARED}개까지다`);
    const next: Saved = { ...row, ...input, updated_at: new Date(nowMs).toISOString() };
    this.rows.set(id, next);
    return this.view(next, actor);
  }

  remove(id: string, actor: MockActor): void {
    this.owned(id, actor);
    this.rows.delete(id);
  }

  private sharedCount(): number {
    return [...this.rows.values()].filter((row) => row.visibility === 'shared').length;
  }

  /** 주인만. 남의 공유는 403, 남의 개인·없음은 404. */
  private owned(id: string, actor: MockActor): Saved {
    const row = ID.test(id) ? this.rows.get(id) : undefined;
    if (row === undefined || (row.owner.user_id !== actor.id && row.visibility !== 'shared')) throw notFound('저장된 검색이 없다');
    if (row.owner.user_id !== actor.id) throw forbidden('남이 공유한 검색은 만든 사람만 고치거나 지운다');
    return row;
  }

  private view(row: Saved, actor: MockActor): Json {
    return { ...row, mine: row.owner.user_id === actor.id };
  }
}

const forbidden = (detail: string): HttpProblem => new HttpProblem(403, 'urn:problem:common.forbidden', '권한이 없다', detail);
const limit = (detail: string): HttpProblem =>
  new HttpProblem(422, 'urn:problem:data.query.saved-search-limit', '저장된 검색 상한을 넘었다', detail);

function read(body: unknown): Omit<Saved, 'id' | 'owner' | 'created_at' | 'updated_at'> {
  if (!isObject(body)) throw badRequest('본문이 객체가 아니다.');
  const allowed = new Set(['name', 'visibility', 'dsl', 'time', 'columns', 'view_state']);
  for (const key of Object.keys(body)) if (!allowed.has(key)) throw badRequest(`모르는 칸: ${key}`);
  const name = typeof body['name'] === 'string' ? body['name'].trim() : '';
  // eslint-disable-next-line no-control-regex -- 제어문자를 막는 검사다
  if (name.length < 1 || name.length > 128 || /[\u0000-\u001f\u007f]/.test(name)) throw badRequest('이름은 제어문자 없이 1~128자다.');
  const visibility = body['visibility'];
  if (visibility !== 'private' && visibility !== 'shared') throw badRequest('visibility는 private 또는 shared다.');
  const dsl = body['dsl'];
  if (typeof dsl !== 'string' || dsl.length > 8192) throw badRequest('dsl은 8192자 이하 문자열이다.');
  parseMockDsl(dsl);
  const time = body['time'];
  let parsedTime: Saved['time'];
  if (isObject(time) && typeof time['relative_seconds'] === 'number') {
    const seconds = time['relative_seconds'];
    if (!Number.isInteger(seconds) || seconds < 60 || seconds > 34_560_000) throw badRequest('relative_seconds는 60~34560000이다.');
    parsedTime = { relative_seconds: seconds };
  } else if (isObject(time) && typeof time['from'] === 'string' && typeof time['to'] === 'string') {
    const range = timeRange(time);
    parsedTime = { from: new Date(range.from).toISOString(), to: new Date(range.to).toISOString() };
  } else {
    throw badRequest('time은 relative_seconds 또는 from·to다.');
  }
  const columns = body['columns'];
  if (columns !== undefined && columns !== null) {
    if (!Array.isArray(columns) || columns.length > 64 || !columns.every((c) => typeof c === 'string' && FIELD_NAME.test(c))) {
      throw badRequest('columns는 필드 이름 64개 이하다.');
    }
  }
  const viewState = body['view_state'];
  if (viewState !== undefined && viewState !== null && (typeof viewState !== 'string' || viewState.length > 16_384)) {
    throw badRequest('view_state는 16384자 이하 문자열이다.');
  }
  return {
    name,
    visibility,
    dsl,
    time: parsedTime,
    columns: Array.isArray(columns) ? (columns as string[]) : null,
    view_state: typeof viewState === 'string' ? viewState : null,
  };
}
