/**
 * 콘텐츠 화면(J14)의 순수 규칙 — 주소 상태, 기간, 질의 조립, 시계열 간격, 이전 기간, 받은 행 거르기, 초당 값.
 *
 * 근거: spec/content/README.md §4.2(질의 조립 순서), §4.3(간격 사다리·이전 기간), §4.4(화면 주소), §4.8(그리는 법), §4.9(row_filter),
 * spec/openapi/content.yaml "화면이 질의를 완성하는 규칙". 화면 코드(React)는 여기의 함수만 부른다 — 규칙을 테스트로 고정하기 위해서다.
 *
 * 장비 중립(ADR-0009): 장비 유형·필드 이름을 코드에 적지 않는다. 모든 지식은 server가 준 펼친 정의(content.yaml `Board`)에서 온다.
 */
import type {
  ContentBoard,
  ContentBoardParam,
  ContentSearchSource,
  ContentStatsSource,
  SearchRequest,
  StatsRequest,
  StatsResult,
  VizRowFilter,
} from '@web/api-client';

/** IR 필터 노드(spec/ir/filter.schema.json). server가 펼친 그대로 받아 건드리지 않고 `and`로만 묶는다. */
export type IrNode = Readonly<Record<string, unknown>>;

// --- 기간 -------------------------------------------------------------------------------------------------

/** spec/content/common.schema.json `RelativeRange`. */
const RELATIVE = /^([1-9][0-9]{0,2})([mhd])$/;
const UNIT_MS: Readonly<Record<string, number>> = { m: 60_000, h: 3_600_000, d: 86_400_000 };

/** `15m`·`24h`·`30d` → 밀리초. 모양이 아니면 `null`. */
export function relativeMs(text: string): number | null {
  const match = RELATIVE.exec(text);
  if (match === null) return null;
  return Number(match[1]) * (UNIT_MS[match[2] ?? ''] ?? 0);
}

/** 화면 기본 목록(`time.ranges`가 빈 배열일 때, content.yaml "빈 배열이면 화면 기본 목록"). */
export const DEFAULT_RANGES: readonly string[] = ['15m', '1h', '6h', '24h', '7d', '30d'];

/** 화면의 기간: 상대(`24h`, 열 때마다 지금에서 푼다) 또는 절대(드릴다운의 눌린 버킷, 공유 링크). */
export type BoardRange =
  | { readonly kind: 'relative'; readonly text: string }
  | { readonly kind: 'absolute'; readonly fromMs: number; readonly toMs: number };

/** 화면 주소의 상태(SC-R10, README §4.4): 기간, 장비 한 대, 화면 인자. */
export interface BoardUrlState {
  readonly range: BoardRange;
  /** 장비 고르개로 고른 `device_id`. `null` = 전체. */
  readonly device: number | null;
  /** 화면 인자 `p.<이름>` → 주소에 적힌 글자 그대로. 타입 해석은 질의를 만들 때 한다. */
  readonly params: Readonly<Record<string, string>>;
}

/** 인자 값 글자 상한. IR 문자열 리터럴 상한(spec/ir/common.schema.json)과 같다. */
const MAX_PARAM_LENGTH = 1024;
const PARAM_NAME = /^[a-z][a-z0-9_]{0,31}$/;

export function defaultUrlState(board: Pick<ContentBoard, 'time'>): BoardUrlState {
  return { range: { kind: 'relative', text: board.time.default_range }, device: null, params: {} };
}

/**
 * 주소의 `?` 뒤를 읽는다. 주소는 **외부 입력**이라(남이 보낸 링크) 모양·길이를 다 본다. 맞지 않는 항목은 버리고 기본값을 쓴다 —
 * 깨진 링크가 화면을 죽이지 않게(coding-rules §3.1).
 *
 * - `range=<상대 기간>`: 화면이 고를 수 있는 기간 상한(`max_range`)을 넘으면 기본 기간.
 * - `from`·`to`(RFC 3339): 둘 다 맞고 `from < to`이고 길이가 상한 안일 때만.
 * - `device=<양의 정수>`: 화면에 장비 고르개가 있을 때만.
 * - `p.<이름>=<값>`: 화면이 선언한 인자 이름만.
 */
export function readBoardUrl(search: URLSearchParams, board: Pick<ContentBoard, 'time' | 'device_selector' | 'params'>): BoardUrlState {
  const fallback = defaultUrlState(board);
  const maxMs = board.time.max_range === null ? null : relativeMs(board.time.max_range);
  let range: BoardRange = fallback.range;
  const rangeText = search.get('range');
  const from = search.get('from');
  const to = search.get('to');
  if (rangeText !== null) {
    const ms = relativeMs(rangeText);
    if (ms !== null && (maxMs === null || ms <= maxMs)) range = { kind: 'relative', text: rangeText };
  } else if (from !== null && to !== null) {
    const fromMs = Date.parse(from);
    const toMs = Date.parse(to);
    if (Number.isFinite(fromMs) && Number.isFinite(toMs) && fromMs < toMs && (maxMs === null || toMs - fromMs <= maxMs)) {
      range = { kind: 'absolute', fromMs, toMs };
    }
  }
  let device: number | null = null;
  const deviceText = search.get('device');
  if (board.device_selector && deviceText !== null && /^[1-9][0-9]{0,15}$/.test(deviceText)) {
    const value = Number(deviceText);
    if (Number.isSafeInteger(value)) device = value;
  }
  const params: Record<string, string> = {};
  for (const param of board.params) {
    const value = search.get(`p.${param.name}`);
    if (value !== null && value.length > 0 && value.length <= MAX_PARAM_LENGTH && PARAM_NAME.test(param.name)) {
      params[param.name] = value;
    }
  }
  return { range, device, params };
}

/** 상태 → 주소의 `?` 뒤(앞의 `?` 없이). 기본값과 같은 항목도 적는다 — 공유 링크가 받는 쪽의 기본값에 기대지 않게. */
export function writeBoardUrl(state: BoardUrlState): string {
  const search = new URLSearchParams();
  if (state.range.kind === 'relative') {
    search.set('range', state.range.text);
  } else {
    search.set('from', new Date(state.range.fromMs).toISOString());
    search.set('to', new Date(state.range.toMs).toISOString());
  }
  if (state.device !== null) search.set('device', String(state.device));
  for (const name of Object.keys(state.params).sort()) {
    const value = state.params[name];
    if (value !== undefined) search.set(`p.${name}`, value);
  }
  return search.toString();
}

/** 화면 경로 + 상태. `#`을 붙인 링크 주소. */
export function boardHref(boardId: string, state: BoardUrlState): string {
  return `#/board/${boardId}?${writeBoardUrl(state)}`;
}

/** 반열린 구간 `[fromMs, toMs)`. */
export interface ResolvedRange {
  readonly fromMs: number;
  readonly toMs: number;
}

/** 상대 기간을 `nowMs`에서 푼다(IR은 절대 시각만 받는다, README §4.2). */
export function resolveRange(range: BoardRange, nowMs: number): ResolvedRange {
  if (range.kind === 'absolute') return { fromMs: range.fromMs, toMs: range.toMs };
  const span = relativeMs(range.text) ?? 3_600_000;
  return { fromMs: nowMs - span, toMs: nowMs };
}

/** README §4.3: 같은 길이의 바로 앞 기간 `[from − (to − from), from)`. */
export function previousRange(range: ResolvedRange): ResolvedRange {
  return { fromMs: range.fromMs - (range.toMs - range.fromMs), toMs: range.fromMs };
}

// --- 시계열 간격 -------------------------------------------------------------------------------------------

/** README §4.3 사다리. 1m·1h·1d는 롤업 단위, 15m·6h는 엔진이 거절할 수 있다. */
export const INTERVAL_LADDER = ['1m', '5m', '15m', '1h', '6h', '1d'] as const;
export type LadderInterval = (typeof INTERVAL_LADDER)[number];
/** 버킷 수 상한(§4.3: 360 이하가 되는 가장 작은 값). */
export const MAX_BUCKETS = 360;
/**
 * 막대 시계열(stacked_bar)의 버킷 수 상한. 360개 막대는 1440 폭에서 막대 하나가 3px 남짓이라 읽히지 않는다
 * (docs/ui/security-boards-design.md J14-10: 막대는 96 이하 — 24시간이면 15분 막대). 선·영역은 360 그대로.
 */
export const MAX_BAR_BUCKETS = 96;

export function intervalMs(interval: string): number {
  const match = /^([1-9][0-9]{0,4})([smhd])$/.exec(interval);
  if (match === null) return 60_000;
  const unit = match[2] === 's' ? 1000 : (UNIT_MS[match[2] ?? ''] ?? 60_000);
  return Number(match[1]) * unit;
}

/**
 * `auto_interval` 간격: 사다리에서 `spanMs`의 버킷 수가 360 이하가 되는 가장 작은 값. `skip`은 엔진이 거절해 건너뛸 간격.
 * 사다리 끝(1d)도 넘으면 1d.
 */
export function pickInterval(spanMs: number, skip: ReadonlySet<string> = new Set(), maxBuckets: number = MAX_BUCKETS): LadderInterval {
  for (const interval of INTERVAL_LADDER) {
    if (skip.has(interval)) continue;
    if (Math.ceil(spanMs / intervalMs(interval)) <= maxBuckets) return interval;
  }
  return '1d';
}

/** 엔진이 이 간격을 거절했을 때(`unsupported-capability`) 다음 칸. 더 없으면 `null`. */
export function nextInterval(interval: string): LadderInterval | null {
  const at = INTERVAL_LADDER.indexOf(interval as LadderInterval);
  if (at < 0) return null;
  return INTERVAL_LADDER[at + 1] ?? null;
}

// --- 질의 조립 (README §4.2) ---------------------------------------------------------------------------------

/** IR 리터럴(spec/ir/common.schema.json `Literal`). */
export interface IrLiteral {
  readonly type: ContentBoardParam['type'];
  readonly value: string | number | boolean;
}

/**
 * 주소의 인자 글자를 인자 `type`의 IR 리터럴로 바꾼다. 해석할 수 없으면 `null` — 그 인자는 질의에 넣지 않고 화면이 "인자 값이 맞지
 * 않는다"를 알린다(엉뚱한 값으로 전부를 거르지 않게).
 */
export function toLiteral(type: ContentBoardParam['type'], raw: string): IrLiteral | null {
  const text = raw.trim();
  if (text.length === 0) return null;
  switch (type) {
    case 'int64': {
      if (!/^-?[0-9]{1,19}$/.test(text)) return null;
      const value = Number(text);
      return Number.isSafeInteger(value) ? { type, value } : null;
    }
    case 'double': {
      const value = Number(text);
      return Number.isFinite(value) ? { type, value } : null;
    }
    case 'bool':
      return text === 'true' || text === 'false' ? { type, value: text === 'true' } : null;
    case 'ip':
      // IPv4 점 네 개 또는 IPv6(콜론). 정확한 검사는 server가 한다 — 여기서는 명백히 아닌 글자만 막는다.
      return /^(\d{1,3}(\.\d{1,3}){3}|[0-9A-Fa-f:.]{2,45})$/.test(text) ? { type, value: text } : null;
    case 'country':
      return /^[A-Za-z]{2}$/.test(text) ? { type, value: text.toUpperCase() } : null;
    case 'timestamp':
      return Number.isFinite(Date.parse(text)) ? { type, value: text } : null;
    case 'string':
      return { type, value: text };
    default: {
      const exhaustive: never = type;
      return exhaustive;
    }
  }
}

/** README §4.2: 있는 것만 순서대로 `and`. 하나면 그 노드, 없으면 `undefined`(`filter`를 뺀다). */
export function andNodes(nodes: readonly (IrNode | null | undefined)[]): IrNode | undefined {
  const present = nodes.filter((node): node is IrNode => node !== null && node !== undefined);
  if (present.length === 0) return undefined;
  if (present.length === 1) return present[0];
  return { op: 'and', nodes: present };
}

/** 장비 한 대(§4.2 #5). */
export function deviceNode(device: number | null): IrNode | null {
  return device === null ? null : { op: 'eq', field: 'device_id', value: { type: 'int64', value: device } };
}

/**
 * 화면 인자 하나(§4.2 #6): 적용 필드가 하나면 `eq`, 여럿이면 `or` of `eq`, 없으면 `null`(붙이지 않는다, README §4.10).
 * `fields`를 주지 않으면 인자의 `fields` 전체(S8 이전 server — `param_fields`가 없는 응답).
 */
export function paramNode(param: ContentBoardParam, literal: IrLiteral, fields: readonly string[] = param.fields): IrNode | null {
  const eqs = fields.map((field) => ({ op: 'eq', field, value: { type: literal.type, value: literal.value } }));
  if (eqs.length === 0) return null;
  return eqs.length === 1 ? (eqs[0] as IrNode) : { op: 'or', nodes: eqs };
}

/** 자리의 `param_fields`(content.yaml `LayoutItem`, S8). 없으면 `undefined` — 인자 `fields` 전체를 쓴다. */
export type ParamFields = Readonly<Record<string, readonly string[]>> | undefined;

/** 값이 있는데 이 자리에는 붙지 않는 인자(“‹라벨›로 거르지 않음” 표시, README §4.10). */
export function ignoredParams(board: Pick<ContentBoard, 'params'>, conditions: DynamicConditions, paramFields: ParamFields): readonly ContentBoardParam[] {
  if (paramFields === undefined) return [];
  return board.params.filter((param) => conditions.params.has(param.name) && (paramFields[param.name] ?? param.fields).length === 0);
}

export interface DynamicConditions {
  readonly device: number | null;
  /** 인자 이름 → 해석된 리터럴. 해석하지 못한 인자는 넣지 않는다. */
  readonly params: ReadonlyMap<string, IrLiteral>;
  /**
   * S11-IA가 §4.2 끝에 더한 자리별 조건(J16): 7번 보기의 장비 유형(`global`이 아닌 자리), 8번 이 자리에 붙는 켜진 필터 알약 — 이 순서.
   * 없으면 없음(S11-IA 이전 화면).
   */
  readonly extra?: readonly IrNode[];
}

/** 주소 상태 → 동적 조건(§4.2 #5·#6). 해석하지 못한 인자 이름도 돌려준다(화면이 알리려고). */
export function dynamicConditions(board: Pick<ContentBoard, 'params'>, state: BoardUrlState): { readonly conditions: DynamicConditions; readonly invalid: readonly string[] } {
  const params = new Map<string, IrLiteral>();
  const invalid: string[] = [];
  for (const param of board.params) {
    const raw = state.params[param.name];
    if (raw === undefined) continue;
    const literal = toLiteral(param.type, raw);
    if (literal === null) invalid.push(param.name);
    else params.set(param.name, literal);
  }
  return { conditions: { device: state.device, params }, invalid };
}

/** 빠진 필수 인자(§4.4: 대상 화면의 `required` 인자). 하나라도 있으면 화면은 질의하지 않고 인자를 묻는다. */
export function missingRequiredParams(board: Pick<ContentBoard, 'params'>, conditions: DynamicConditions): readonly ContentBoardParam[] {
  return board.params.filter((param) => param.required && !conditions.params.has(param.name));
}

/** 최종 조건 = `and(request.filter, 장비, 인자…, 보기 유형, 알약…)` (content.yaml "화면이 질의를 완성하는 규칙" 2). 인자 필드는 자리의 `param_fields`. */
export function composeFilter(
  staticFilter: unknown,
  board: Pick<ContentBoard, 'params'>,
  conditions: DynamicConditions,
  paramFields?: ParamFields,
): IrNode | undefined {
  const base = isNode(staticFilter) ? staticFilter : null;
  const params = board.params.flatMap((param) => {
    const literal = conditions.params.get(param.name);
    if (literal === undefined) return [];
    const node = paramNode(param, literal, paramFields?.[param.name] ?? param.fields);
    return node === null ? [] : [node];
  });
  return andNodes([base, deviceNode(conditions.device), ...params, ...(conditions.extra ?? [])]);
}

function isNode(value: unknown): value is IrNode {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function timeRange(range: ResolvedRange): { from: string; to: string; field: 'event_time' } {
  return { from: new Date(range.fromMs).toISOString(), to: new Date(range.toMs).toISOString(), field: 'event_time' };
}

/** 시계열이면 `interval`을 바꾸고 버킷 시간대(`zone`, 보고서 보드 — report.ts `bucketZoneFor`)를 넣은 집계, 아니면 그대로. */
function withInterval(aggregation: unknown, interval: string | null, zone: string | null): unknown {
  if (!isNode(aggregation) || aggregation['kind'] !== 'time_series') return aggregation;
  return { ...aggregation, ...(interval === null ? {} : { interval }), ...(zone === null ? {} : { time_zone: zone }) };
}

/** 원천의 시계열 간격(`auto_interval`이 거짓이면 적힌 값). 시계열이 아니면 `null`. */
export function sourceInterval(source: ContentStatsSource): string | null {
  const aggregation = source.request['aggregation'];
  if (!isNode(aggregation) || aggregation['kind'] !== 'time_series') return null;
  return typeof aggregation['interval'] === 'string' ? aggregation['interval'] : null;
}

/** 집계 원천 → `POST /api/v1/stats/query` 본문. `interval`은 시계열일 때만 쓴다. */
export function buildStatsRequest(
  source: ContentStatsSource,
  board: Pick<ContentBoard, 'params'>,
  conditions: DynamicConditions,
  range: ResolvedRange,
  interval: string | null,
  paramFields?: ParamFields,
  zone: string | null = null,
): StatsRequest {
  const filter = composeFilter(source.request['filter'], board, conditions, paramFields);
  const { filter: _ignored, aggregation, ...rest } = source.request;
  void _ignored;
  return {
    ir: {
      ...rest,
      time_range: timeRange(range),
      ...(filter === undefined ? {} : { filter }),
      aggregation: withInterval(aggregation, interval, zone),
    },
  };
}

/** 검색 원천 → `POST /api/v1/logs/search` 본문(첫 페이지만). */
export function buildSearchRequest(
  source: ContentSearchSource,
  board: Pick<ContentBoard, 'params'>,
  conditions: DynamicConditions,
  range: ResolvedRange,
  paramFields?: ParamFields,
): SearchRequest {
  const filter = composeFilter(source.request['filter'], board, conditions, paramFields);
  const { filter: _ignored, ...rest } = source.request;
  void _ignored;
  return { ir: { ...rest, time_range: timeRange(range), ...(filter === undefined ? {} : { filter }) } };
}

// --- 결과 다루기 --------------------------------------------------------------------------------------------

/** 결과 한 행: 칸 이름 → 값. 통계(columns+rows), 검색(fields), 장비 상태(속성)를 같은 모양으로 맞춘다. */
export type ResultRow = Readonly<Record<string, unknown>>;

/** 통계 결과 표 → 행 객체들. 칸 수가 맞지 않는 행은 있는 칸까지만 담는다. */
export function statsRows(result: StatsResult): ResultRow[] {
  const names = result.columns.map((column) => column.name);
  return result.rows.map((row) => {
    const record: Record<string, unknown> = {};
    names.forEach((name, at) => {
      record[name] = Array.isArray(row) ? row[at] : undefined;
    });
    return record;
  });
}

function sameScalar(left: unknown, right: string | number): boolean {
  if (typeof right === 'number') return typeof left === 'number' && left === right;
  return typeof left === 'string' && left === right;
}

/**
 * README §4.9 `row_filter`: 칸 값이 `equals`와 같거나 `in` 중 하나와 같은 행만 남긴다. 순서는 원천 그대로.
 * 수는 수로(1 = 1.0), 문자열은 글자 그대로(대소문자 구분). 값이 `null`이거나 칸이 없는 행은 남기지 않는다. 질의는 바꾸지 않는다.
 */
export function applyRowFilter(rows: readonly ResultRow[], filter: VizRowFilter | undefined, screenRange?: ResolvedRange): readonly ResultRow[] {
  if (filter === undefined) return rows;
  const wanted: readonly (string | number)[] = filter.in ?? (filter.equals === undefined ? [] : [filter.equals]);
  const numberChecks = [filter.gt, filter.gte, filter.lt, filter.lte].some((bound) => bound !== undefined);
  const within = filter.within_range === true;
  if (wanted.length === 0 && !numberChecks && !within) return rows;
  return rows.filter((row) => {
    const value = row[filter.column];
    if (value === null || value === undefined) return false;
    if (wanted.length > 0 && !wanted.some((candidate) => sameScalar(value, candidate))) return false;
    // S11 수 비교: 칸 값이 수가 아니면 거짓.
    if (numberChecks) {
      if (typeof value !== 'number') return false;
      if (filter.gt !== undefined && !(value > filter.gt)) return false;
      if (filter.gte !== undefined && !(value >= filter.gte)) return false;
      if (filter.lt !== undefined && !(value < filter.lt)) return false;
      if (filter.lte !== undefined && !(value <= filter.lte)) return false;
    }
    // S12 within_range(README §4.29): 칸 값(시각)이 **화면 기간** [from, to) 안. 시각이 아니면 거짓.
    if (within) {
      const at = typeof value === 'string' ? Date.parse(value) : typeof value === 'number' ? value : NaN;
      if (!Number.isFinite(at) || screenRange === undefined || at < screenRange.fromMs || at >= screenRange.toMs) return false;
    }
    return true;
  });
}

/** 수로 읽을 수 있는 값이면 수, 아니면 `null`(0이 아니다). */
export function numeric(value: unknown): number | null {
  return typeof value === 'number' && Number.isFinite(value) ? value : null;
}

/** README §4.8 `rate`: 값 × 배수 ÷ 구간 초. 구간이 0 이하면 `null`. */
export function toRate(value: number | null, multiplier: number, spanMs: number): number | null {
  if (value === null || spanMs <= 0) return null;
  return (value * multiplier) / (spanMs / 1000);
}

/** 버킷 시작 시각 목록: `[from, to)`를 간격으로 자른 것(UTC 경계 내림, aggregation.schema.json TimeSeries). */
export function bucketStarts(range: ResolvedRange, stepMs: number): number[] {
  const first = Math.floor(range.fromMs / stepMs) * stepMs;
  const starts: number[] = [];
  for (let at = first; at < range.toMs && starts.length <= MAX_BUCKETS * 4; at += stepMs) starts.push(at);
  return starts;
}

// --- 계산한 칸 (derive, README §4.12, S10) ------------------------------------------------------------------

/** 펼친 `derive`(server가 `where`의 상수 참조를 `{column, in}`으로 풀어 준다). */
export interface DeriveSpec {
  readonly per?: readonly string[];
  readonly columns: readonly {
    readonly name: string;
    readonly op: 'ratio';
    readonly numerator: DeriveTermSpec;
    readonly denominator: DeriveTermSpec;
    readonly scale?: number;
  }[];
}

export interface DeriveTermSpec {
  readonly column: string;
  readonly where?: { readonly column: string; readonly equals?: string | number; readonly in?: readonly (string | number)[] } | { readonly const_ref: string };
}

function termSum(rows: readonly ResultRow[], term: DeriveTermSpec): { readonly sum: number; readonly matched: number } {
  const where = term.where;
  // 상수 참조가 풀리지 않은 채 오면(펼치기 전 정의) 어떤 행이 맞는지 알 수 없다 — 맞는 행 없음으로 본다(값이 null이 된다).
  const matching =
    where === undefined ? rows : 'const_ref' in where ? [] : applyRowFilter(rows, { column: where.column, ...(where.in === undefined ? {} : { in: [...where.in] }), ...(where.equals === undefined ? {} : { equals: where.equals }) } as VizRowFilter);
  let sum = 0;
  for (const row of matching) {
    const value = numeric(row[term.column]);
    if (value !== null) sum += value;
  }
  return { sum, matched: matching.length };
}

/**
 * 받은 행을 `per` 칸으로 묶어 계산한 칸을 만든다(README §4.12). 질의는 바꾸지 않는다.
 * `ratio` = Σ분자 ÷ Σ분모 × scale. 분모 합이 0이거나 분모에 맞는 행이 없으면 `null`(0·무한대로 그리지 않는다). 분자에 맞는 행이 없으면 0.
 * 결과 행 = `per` 칸 + 계산한 칸. 묶음 순서는 처음 나온 순서.
 */
export function applyDerive(rows: readonly ResultRow[], derive: DeriveSpec, timeSeries: boolean): ResultRow[] {
  const per = derive.per ?? (timeSeries ? ['bucket_start'] : []);
  const groups = new Map<string, ResultRow[]>();
  for (const row of rows) {
    const key = JSON.stringify(per.map((column) => row[column] ?? null));
    const group = groups.get(key);
    if (group === undefined) groups.set(key, [row]);
    else group.push(row);
  }
  if (groups.size === 0 && per.length === 0) groups.set('[]', []);
  return [...groups.values()].map((group) => {
    const out: Record<string, unknown> = {};
    for (const column of per) out[column] = group[0]?.[column] ?? null;
    for (const column of derive.columns) {
      const numerator = termSum(group, column.numerator);
      const denominator = termSum(group, column.denominator);
      out[column.name] = denominator.matched === 0 || denominator.sum === 0 ? null : (numerator.sum / denominator.sum) * (column.scale ?? 1);
    }
    return out;
  });
}
