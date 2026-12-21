/**
 * 검색·통계 실행 (data-query.yaml `POST /api/v1/logs/search`, `/stats/query`, `/query/compare`).
 *
 * 목이 지키는 명세의 제약 (J1 "목 데이터는 명세의 제약을 지키는 값이어야 한다"):
 * - `time_range`는 필수고 반열린 구간 `[from, to)`다. 없으면 `time-range-required`.
 * - 페이징은 커서 기반이다. 커서를 만든 질의와 조건이 다르면 `invalid-cursor`.
 * - `meta.scanned_rows`는 **엔진이 모를 수 있다.** lucene은 `null`을 돌려준다.
 *   `null`은 0이 아니다 (common.yaml §6).
 */
import type { DataQueryComponents } from '@web/api-client';
import { runAggregation } from './aggregate.ts';
import { attackOverlaps, attackRows } from './attacks.ts';
import { entityRows } from './entities.ts';
import { parseMockDsl } from './dsl.ts';
import { checkFilterPatterns, evaluateFilter } from './ir-filter.ts';
import { KNOWN_FIELDS, type MockEvent } from './log-store.ts';
import { RAW_TEXT } from './incident.ts';
import {
  badRequest,
  engineUnavailable,
  invalidCursor,
  invalidTimeRange,
  timeRangeRequired,
  unknownField,
  unsupportedCapability,
} from './problems.ts';

type SearchResponse = DataQueryComponents['schemas']['SearchResponse'];
type StatsResponse = DataQueryComponents['schemas']['StatsResponse'];
type SearchMeta = DataQueryComponents['schemas']['SearchMeta'];
type StatsMeta = DataQueryComponents['schemas']['StatsMeta'];
type TimeRange = DataQueryComponents['schemas']['TimeRange'];
type LogRow = DataQueryComponents['schemas']['LogRow'];

/**
 * 목이 등록했다고 보는 엔진.
 *
 * 콘솔의 하드코딩 자리(미결정 O1)와는 **다른 쪽**이다. 여기는 "서버가 무엇을 등록했나"이고,
 * 콘솔은 "화면이 무엇을 안다고 가정하나"다. 목록이 어긋나면 `engine-unavailable`이 나오는데,
 * 그것이 바로 O1이 미결정인 동안 실제로 생길 수 있는 상황이다.
 */
export const REGISTERED_ENGINES = ['clickhouse', 'lucene'] as const;
export type RegisteredEngine = (typeof REGISTERED_ENGINES)[number];

/** 요청에 `engine`이 없을 때 서버가 고르는 엔진. */
export const DEFAULT_ENGINE: RegisteredEngine = 'clickhouse';

/** 응답 행 수 상한. data-query.yaml의 `limit.maximum`과 별개인 실행 계층 상한이다. */
const EXECUTION_ROW_LIMIT = 1000;

/** 커서 버전. 모양이 바뀌면 올려서 옛 커서를 거절한다. */
const CURSOR_VERSION = 1;

interface Cursor {
  readonly v: number;
  /** 질의 지문. time_range·filter·sort가 같아야 이어 읽을 수 있다. */
  readonly h: string;
  /** 다음에 읽을 행의 위치. */
  readonly o: number;
}

function fingerprint(parts: unknown): string {
  const text = JSON.stringify(parts) ?? '';
  // 커서 위조 방지가 목적이 아니라 "질의가 바뀌었는지" 판별이 목적이다.
  // 암호학적 세기는 필요하지 않다 (docs/coding-rules.md §3.6).
  let hash = 2166136261;
  for (let i = 0; i < text.length; i += 1) {
    hash ^= text.charCodeAt(i);
    hash = Math.imul(hash, 16777619);
  }
  return (hash >>> 0).toString(36);
}

function encodeCursor(cursor: Cursor): string {
  return Buffer.from(JSON.stringify(cursor), 'utf8').toString('base64url');
}

function decodeCursor(raw: string, expected: string): number {
  let parsed: unknown;
  try {
    parsed = JSON.parse(Buffer.from(raw, 'base64url').toString('utf8'));
  } catch {
    throw invalidCursor();
  }
  if (typeof parsed !== 'object' || parsed === null) throw invalidCursor();
  const cursor = parsed as Partial<Cursor>;
  if (cursor.v !== CURSOR_VERSION || cursor.h !== expected || typeof cursor.o !== 'number') {
    throw invalidCursor();
  }
  if (!Number.isInteger(cursor.o) || cursor.o < 0) throw invalidCursor();
  return cursor.o;
}

function readTimeRange(raw: unknown): TimeRange {
  if (typeof raw !== 'object' || raw === null) throw timeRangeRequired();
  const record = raw as Record<string, unknown>;
  const from = record['from'];
  const to = record['to'];
  if (typeof from !== 'string' || typeof to !== 'string') throw timeRangeRequired();
  const fromMs = Date.parse(from);
  const toMs = Date.parse(to);
  if (Number.isNaN(fromMs) || Number.isNaN(toMs)) {
    throw badRequest('시각은 RFC 3339 UTC여야 한다 (common.yaml §3).');
  }
  if (fromMs >= toMs) throw invalidTimeRange(`from(${from})이 to(${to})보다 늦거나 같다.`);
  const field = record['field'];
  if (field !== undefined && field !== 'event_time' && field !== 'recv_time') {
    throw badRequest('time_range.field는 event_time 또는 recv_time이다.');
  }
  return { from, to, field: field === 'recv_time' ? 'recv_time' : 'event_time' };
}

function readEngine(raw: unknown): { engine: RegisteredEngine; defaultUsed: boolean } {
  if (raw === undefined) return { engine: DEFAULT_ENGINE, defaultUsed: true };
  if (typeof raw !== 'string') throw badRequest('engine은 문자열이어야 한다.');
  const found = REGISTERED_ENGINES.find((name) => name === raw);
  if (found === undefined) throw engineUnavailable(raw);
  return { engine: found, defaultUsed: false };
}

interface SortKey {
  readonly field: string;
  readonly descending: boolean;
}

function readSort(raw: unknown): readonly SortKey[] {
  // 생략하면 event_time 내림차순 (최신순) — data-query.yaml SearchRequestDsl.sort.
  if (raw === undefined) return [{ field: 'event_time', descending: true }];
  if (!Array.isArray(raw) || raw.length === 0) {
    throw badRequest('sort는 하나 이상의 정렬 키여야 한다.');
  }
  return raw.map((entry) => {
    const record = (typeof entry === 'object' && entry !== null ? entry : {}) as Record<
      string,
      unknown
    >;
    const field = record['field'];
    if (typeof field !== 'string') throw badRequest('sort[].field는 문자열이어야 한다.');
    if (!KNOWN_FIELDS.has(field)) {
      throw unknownField(field, { reason: '목이 아는 필드가 아니다', field });
    }
    return { field, descending: record['order'] !== 'asc' };
  });
}

function inRange(event: MockEvent, range: TimeRange): boolean {
  const ms = Date.parse(String(event[range.field ?? 'event_time']));
  // 반열린 구간 [from, to) (common.yaml §3).
  return ms >= Date.parse(range.from) && ms < Date.parse(range.to);
}

function applySort(rows: MockEvent[], sort: readonly SortKey[]): MockEvent[] {
  return rows.sort((left, right) => {
    for (const { field, descending } of sort) {
      const a = left[field] ?? null;
      const b = right[field] ?? null;
      const diff =
        typeof a === 'number' && typeof b === 'number' ? a - b : String(a).localeCompare(String(b));
      if (diff !== 0) return descending ? -diff : diff;
    }
    return 0;
  });
}

/** `fields` 투영. `time_range.field`는 투영에서 빠뜨려도 엔진이 넣는다 (data-query.yaml LogRow). */
function project(event: MockEvent, fields: readonly string[] | undefined, timeField: string): LogRow {
  // 원본은 사건 레코드(incident.ts)에만 있다. 나머지는 저장소가 원본을 보관하지 않는 경우(`null`)다.
  const raw = RAW_TEXT.get(event) ?? null;
  if (fields === undefined) return { fields: { ...event }, raw };
  const picked: Record<string, unknown> = {};
  for (const field of fields) {
    if (field in event) picked[field] = event[field];
  }
  picked[timeField] = event[timeField];
  return { fields: picked, raw };
}

/**
 * 엔진별 실행 시간과 스캔 행 수를 흉내 낸다.
 *
 * 숫자 자체는 의미가 없다 — **콘솔에서 잰 숫자는 판정 근거가 아니다**(J1 메모).
 * 의미가 있는 것은 두 엔진의 값이 다르고, lucene이 `scanned_rows`를 모른다는 점이다.
 */
function engineCost(
  engine: RegisteredEngine,
  candidates: number,
  returned: number,
  aggregation: boolean,
): { tookMs: number; scannedRows: number | null } {
  if (engine === 'clickhouse') {
    const tookMs = Math.max(1, Math.round(candidates / (aggregation ? 90_000 : 40_000) + 2));
    return { tookMs, scannedRows: candidates };
  }
  // lucene은 색인을 타므로 작은 결과에 빠르고, 훑은 행 수를 알려주지 못한다.
  const tookMs = Math.max(
    1,
    Math.round((aggregation ? candidates / 12_000 : returned / 900) + (aggregation ? 6 : 1)),
  );
  return { tookMs, scannedRows: null };
}

export interface SearchOutcome {
  readonly response: SearchResponse;
  /** 비교 모드가 결과 일치를 볼 때 쓰는 행 지문. */
  readonly rowFingerprints: readonly string[];
}

/**
 * 검색을 실행한다.
 *
 * @param body `SearchRequest` (IR 직접 전달 또는 DSL). 두 형식을 섞으면 거절한다.
 * @param events 목 저장소의 전체 이벤트 (event_time 내림차순)
 * @param engineOverride 비교 모드가 엔진을 강제할 때. 본문의 `engine`은 무시된다.
 * @throws HttpProblem 명세 위반·모르는 필드·손상된 커서
 */
export function runSearch(
  body: unknown,
  events: readonly MockEvent[],
  requestId: string,
  engineOverride?: RegisteredEngine,
): SearchOutcome {
  if (typeof body !== 'object' || body === null) throw badRequest('본문이 객체가 아니다.');
  const record = body as Record<string, unknown>;
  const hasIr = record['ir'] !== undefined;
  const hasDsl = record['dsl'] !== undefined;
  if (hasIr && hasDsl) {
    throw badRequest('ir와 dsl을 함께 보낼 수 없다 (data-query.yaml SearchRequest: oneOf).');
  }

  const source = hasIr ? (record['ir'] as Record<string, unknown>) : record;
  const timeRange = readTimeRange(source['time_range']);
  const filter = hasIr ? (source['filter'] ?? null) : parseMockDsl(String(record['dsl'] ?? ''));
  if (filter !== null) checkFilterPatterns(filter, hasIr ? '/ir/filter' : '/dsl');
  const sort = readSort(source['sort']);
  const requestedLimit = source['limit'];
  const limit =
    typeof requestedLimit === 'number' && requestedLimit > 0 ? requestedLimit : 100;
  const limitApplied = Math.min(limit, EXECUTION_ROW_LIMIT);
  const fields = Array.isArray(source['fields'])
    ? source['fields'].filter((f): f is string => typeof f === 'string')
    : undefined;

  const { engine, defaultUsed } =
    engineOverride === undefined
      ? readEngine(record['engine'])
      : { engine: engineOverride, defaultUsed: false };

  // IR은 커서를 page.cursor에, DSL 요청은 바깥 cursor에 담는다.
  const irPage = source['page'];
  const rawCursor =
    hasIr && typeof irPage === 'object' && irPage !== null
      ? (irPage as Record<string, unknown>)['cursor']
      : record['cursor'];

  const attacks = hasIr && source['source'] === 'attacks';
  // S12 원천 entities(IR §3.4): 날 단위로 이미 골라진 개체 행 — 기간 조건을 다시 걸지 않는다.
  const entities = hasIr && source['source'] === 'entities';
  const rows = attacks ? attackRows(events) : entities ? entityRows(events, timeRange) : events;
  const matched = applySort(
    rows.filter((event) => (attacks ? attackOverlaps(event, timeRange) : entities ? true : inRange(event, timeRange)) && (filter === null || evaluateFilter(filter, event))),
    // attacks의 기본 정렬은 attack_started_at 내림차순, entities는 entity_first_seen 내림차순(sources.json default_sort).
    attacks && source['sort'] === undefined
      ? [{ field: 'attack_started_at', descending: true }]
      : entities && source['sort'] === undefined
        ? [{ field: 'entity_first_seen', descending: true }]
        : sort,
  );

  const queryFingerprint = fingerprint({ timeRange, filter, sort, limit });
  const offset = typeof rawCursor === 'string' ? decodeCursor(rawCursor, queryFingerprint) : 0;
  const page = matched.slice(offset, offset + limitApplied);
  const hasMore = offset + page.length < matched.length;

  const { tookMs, scannedRows } = engineCost(engine, matched.length, page.length, false);
  const meta: SearchMeta = {
    engine,
    engine_default_used: defaultUsed,
    took_ms: tookMs,
    scanned_rows: scannedRows,
    returned_rows: page.length,
    truncated: limit > limitApplied,
    limit_applied: limitApplied,
    request_id: requestId,
    ...(limit > limitApplied
      ? { warnings: [`요청 limit ${limit}이 실행 상한 ${EXECUTION_ROW_LIMIT}으로 줄었다.`] }
      : {}),
  };

  const timeField = timeRange.field ?? 'event_time';
  return {
    response: {
      meta,
      rows: page.map((event) => project(event, fields, timeField)),
      page: { has_more: hasMore, next_cursor: hasMore
        ? encodeCursor({ v: CURSOR_VERSION, h: queryFingerprint, o: offset + page.length })
        : null },
    },
    rowFingerprints: page.map((event) => fingerprint(event)),
  };
}

export interface StatsOutcome {
  readonly response: StatsResponse;
  readonly rowFingerprints: readonly string[];
}

/**
 * 통계를 실행한다.
 *
 * `meta.from_rollup`은 엔진이 롤업을 썼는지다. 롤업 개념이 없는 엔진은 `null`을 돌려준다
 * (data-query.yaml StatsMeta.from_rollup).
 */
export function runStats(
  body: unknown,
  events: readonly MockEvent[],
  requestId: string,
  engineOverride?: RegisteredEngine,
): StatsOutcome {
  if (typeof body !== 'object' || body === null) throw badRequest('본문이 객체가 아니다.');
  const record = body as Record<string, unknown>;
  const hasIr = record['ir'] !== undefined;
  if (hasIr && record['aggregation'] !== undefined) {
    throw badRequest('ir와 aggregation을 함께 보낼 수 없다 (StatsRequest: oneOf).');
  }

  const source = hasIr ? (record['ir'] as Record<string, unknown>) : record;
  const timeRange = readTimeRange(source['time_range']);
  const filter = hasIr ? (source['filter'] ?? null) : parseMockDsl(String(record['dsl'] ?? ''));
  if (filter !== null) checkFilterPatterns(filter, hasIr ? '/ir/filter' : '/dsl');
  const aggregation = source['aggregation'];
  if (aggregation === undefined) throw badRequest('aggregation이 없다.');

  const { engine, defaultUsed } =
    engineOverride === undefined
      ? readEngine(record['engine'])
      : { engine: engineOverride, defaultUsed: false };

  const attacks = hasIr && source['source'] === 'attacks';
  // S13 §3.3 시계열: 원천 attacks의 time_series는 공격을 **시작 시각이 든 버킷 하나**에만 넣는다 — 버킷 합 = 기간에 시작한 공격 수.
  const attackSeries = attacks && typeof aggregation === 'object' && aggregation !== null && (aggregation as Record<string, unknown>)['kind'] === 'time_series';
  const entities = hasIr && source['source'] === 'entities';
  if (entities && typeof aggregation === 'object' && aggregation !== null && (aggregation as Record<string, unknown>)['kind'] === 'time_series') {
    throw unsupportedCapability('entities 원천은 time_series 집계를 하지 않는다 (spec/ir/README.md §3.4).');
  }
  const rows = attackSeries
    ? attackRows(events).map((row) => ({ ...row, event_time: row['attack_started_at'] ?? null }))
    : attacks
      ? attackRows(events)
      : entities
        ? entityRows(events, timeRange)
        : events;
  const matched = rows.filter(
    (event) =>
      (attackSeries ? inRange(event, timeRange) : attacks ? attackOverlaps(event, timeRange) : entities ? true : inRange(event, timeRange)) &&
      (filter === null || evaluateFilter(filter, event)),
  );
  const result = runAggregation(aggregation, matched);
  const { tookMs, scannedRows } = engineCost(engine, matched.length, result.rows.length, true);

  const interval =
    typeof aggregation === 'object' && aggregation !== null
      ? (aggregation as Record<string, unknown>)['interval']
      : undefined;
  const rollup = rollupFor(engine, typeof interval === 'string' ? interval : undefined);

  const meta: StatsMeta = {
    engine,
    engine_default_used: defaultUsed,
    took_ms: tookMs,
    scanned_rows: scannedRows,
    returned_rows: result.rows.length,
    truncated: false,
    request_id: requestId,
    from_rollup: rollup.fromRollup,
    rollup_interval: rollup.interval,
  };

  return {
    response: { meta, result },
    rowFingerprints: result.rows.map((row) => fingerprint(row)),
  };
}

/**
 * 롤업을 썼는지 판단한다.
 *
 * ClickHouse는 1분·1시간·1일 롤업을 가진다 (docs/architecture.md §5.1).
 * Lucene은 롤업 개념이 없으므로 `null`이다 — "모른다"이고 false가 아니다.
 */
function rollupFor(
  engine: RegisteredEngine,
  interval: string | undefined,
): { fromRollup: boolean | null; interval: string | null } {
  if (engine !== 'clickhouse') return { fromRollup: null, interval: null };
  const ROLLUP_INTERVALS = ['1m', '1h', '1d'] as const;
  const matched = ROLLUP_INTERVALS.find((candidate) => candidate === interval);
  if (matched === undefined) return { fromRollup: false, interval: null };
  return { fromRollup: true, interval: matched };
}

/** 비교 모드의 결과 일치 판정 (data-query.yaml CompareRequest.compare_mode). */
export function compareFingerprints(
  mode: 'rows' | 'row_count' | 'none',
  left: readonly string[],
  right: readonly string[],
): { match: boolean; reason: string | null } {
  switch (mode) {
    case 'none':
      return { match: true, reason: null };
    case 'row_count': {
      const match = left.length === right.length;
      return {
        match,
        reason: match ? null : `행 수가 다르다: ${left.length} vs ${right.length}`,
      };
    }
    case 'rows': {
      if (left.length !== right.length) {
        return { match: false, reason: `행 수가 다르다: ${left.length} vs ${right.length}` };
      }
      // 정렬 순서는 보지 않는다 (compare_mode: rows).
      const sortedLeft = [...left].sort();
      const sortedRight = [...right].sort();
      const differing = sortedLeft.findIndex((value, at) => value !== sortedRight[at]);
      return differing < 0
        ? { match: true, reason: null }
        : { match: false, reason: `행 집합이 다르다 (${differing + 1}번째 행부터)` };
    }
    default: {
      const exhaustive: never = mode;
      throw badRequest(`모르는 compare_mode다: ${String(exhaustive)}`);
    }
  }
}
