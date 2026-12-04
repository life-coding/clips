/**
 * 검색 조건 → 서버 요청 (docs/ui/search.md §3.5).
 *
 * **칩과 DSL을 AND로 묶어 질의 하나로 보낸다.** 칩·범위를 DSL 조각으로 적고, 사용자가 쓴 DSL을
 * 괄호로 감싸 앞에 둔 뒤 `AND`로 잇는다. 서버의 DSL 파서(H1)가 그 문자열 하나를 IR 하나로 바꾼다.
 *
 * 왜 화면에서 IR을 직접 만들지 않는가: 사용자 DSL을 IR로 바꾸려면 화면에 두 번째 DSL 파서가 필요하고,
 * 그러면 파싱 오류의 열 위치·이유가 서버(H1)와 어긋난다(§3.5 "서버가 준 열 위치를 그대로").
 * 반대로 칩을 DSL로 적는 것은 따옴표 이스케이프 규칙 하나면 된다
 * (services/server/data-query/README.md §1.2: 따옴표 안에서 `\`는 다음 한 글자를 그대로 넣는다).
 * 화면은 서버에 보낸 DSL 전문을 보여주므로, 오류 열 번호는 그 전문 위에 찍는다.
 */
import type {
  AggregationSpec,
  SearchRequest,
  StatsRequest,
  TimeRange,
} from '@web/api-client';

/** 칩이 담는 값. `null`은 "값 없음"(필드가 레코드에 없다)이다 (spec/ir/README.md §3.3). */
export type ChipValue = string | number | boolean | null;

/** 클릭으로 만든 조건 하나 (§3.5). */
export interface ConditionChip {
  readonly id: string;
  readonly field: string;
  readonly value: ChipValue;
  /** `true`면 "이 값이 아닌 것"(NOT). */
  readonly exclude: boolean;
  /** `false`면 잠시 끈 칩이다. 질의에 넣지 않지만 지우지도 않는다. */
  readonly enabled: boolean;
}

/**
 * 범위 선택(§3.2). 축마다 여러 값을 고를 수 있다.
 *
 * 축 안은 OR(`IN`), 축 사이는 AND다. 범위도 조건 칩과 같은 상태라서(§3.2 "범위 선택과 칩은 같은 상태")
 * 질의에는 칩과 똑같이 AND 조각으로 들어간다.
 */
export interface SearchScope {
  readonly deviceTypes: readonly number[];
  readonly categories: readonly string[];
  readonly modules: readonly number[];
}

export const EMPTY_SCOPE: SearchScope = { deviceTypes: [], categories: [], modules: [] };

/** spec/ir/common.schema.json `FieldName`의 문자 규칙. 이 밖의 이름은 DSL에 적지 않는다. */
const FIELD_NAME = /^[A-Za-z_][A-Za-z0-9_.-]{0,127}$/;

export function isValidFieldName(name: string): boolean {
  return FIELD_NAME.test(name);
}

/**
 * 값을 DSL 따옴표 문자열로 적는다.
 *
 * 모든 타입을 따옴표로 감싼다. 파서는 따옴표 안 글자를 **좌변 필드의 타입으로** 해석하므로
 * (`dst_port = "445"` → int64) 타입마다 다른 표기를 고를 필요가 없고, 따옴표 안에서는 와일드카드·
 * 키워드가 글자로만 읽혀 로그 값이 조건 구조를 바꿀 수 없다.
 * `\`·`"`·줄바꿈은 앞에 `\`를 붙인다(따옴표 안의 맨 줄바꿈은 파서가 거절한다).
 */
export function quoteDslValue(value: string | number | boolean): string {
  const text = String(value);
  let out = '"';
  for (const ch of text) {
    if (ch === '\\' || ch === '"' || ch === '\n') out += '\\';
    out += ch;
  }
  return `${out}"`;
}

/** 칩 하나의 DSL 조각. 필드 이름이 규칙에 맞지 않으면 `null`(보내지 않는다). */
export function chipToDsl(chip: ConditionChip): string | null {
  if (!isValidFieldName(chip.field)) return null;
  if (chip.value === null) {
    // 값 없음을 포함 = 필드가 없는 레코드, 제외 = 필드가 있는 레코드 (README §1.3 `_exists_`).
    return chip.exclude ? `_exists_ : ${chip.field}` : `NOT _exists_ : ${chip.field}`;
  }
  const predicate = `${chip.field} = ${quoteDslValue(chip.value)}`;
  // NOT + eq는 "없거나 다르다"다(spec/ir/README.md §3.2). 제외 칩은 값이 없는 레코드도 남겨야 한다.
  return chip.exclude ? `NOT ${predicate}` : predicate;
}

function axisToDsl(field: string, values: readonly (string | number)[]): string | null {
  if (values.length === 0) return null;
  if (values.length === 1) return `${field} = ${quoteDslValue(values[0] as string | number)}`;
  return `${field} IN (${values.map(quoteDslValue).join(', ')})`;
}

/** 범위의 DSL 조각들. 고르지 않은 축은 조각을 만들지 않는다. */
export function scopeToDsl(scope: SearchScope): readonly string[] {
  return [
    axisToDsl('device_type', scope.deviceTypes),
    axisToDsl('category', scope.categories),
    axisToDsl('module_id', scope.modules),
  ].filter((part): part is string => part !== null);
}

/**
 * 범위·칩·사용자 DSL을 DSL 하나로 묶는다.
 *
 * 사용자 DSL이 있으면 **괄호로 감싸 맨 앞에** 둔다. `a OR b`를 그대로 이으면 `a OR b AND chip`이
 * 되어 AND가 먼저 묶이기 때문이다(README §1.1). 빈 결과는 "조건 없음"이다.
 */
export function combineDsl(
  userDsl: string,
  scope: SearchScope,
  chips: readonly ConditionChip[],
): string {
  const parts: string[] = [];
  if (userDsl.trim().length > 0) parts.push(`(${userDsl})`);
  parts.push(...scopeToDsl(scope));
  for (const chip of chips) {
    if (!chip.enabled) continue;
    const part = chipToDsl(chip);
    if (part !== null) parts.push(part);
  }
  return parts.join(' AND ');
}

/**
 * 질의의 원천. 화면의 조건(DSL)이거나, J1부터 있던 예제 IR이다.
 * 명세가 `oneOf`이므로 둘을 섞어 보내지 않는다(data-query.yaml SearchRequest).
 */
export type QuerySource =
  | { readonly kind: 'dsl'; readonly dsl: string }
  | { readonly kind: 'ir'; readonly ir: Readonly<Record<string, unknown>> };

export interface SearchPageRequest {
  readonly source: QuerySource;
  readonly timeRange: TimeRange;
  readonly limit: number;
  readonly cursor: string | null;
  /** 정렬(DSL 검색에만). 없으면 서버 기본(최신순). 예제 IR은 IR 안의 정렬을 그대로 쓴다. */
  readonly sort?: { readonly field: string; readonly order: 'asc' | 'desc' } | null;
}

/**
 * 문서 목록 요청.
 *
 * 투영(`fields`)을 보내지 않는다. 행을 누르면 상세 패널이 그 행의 **모든** 필드를 보여줘야 하는데(§3.7),
 * 행 식별자가 명세에 없어 한 건을 다시 받아올 수 없기 때문이다.
 */
export function buildSearchRequest(request: SearchPageRequest): SearchRequest {
  const { source, timeRange, limit, cursor, sort } = request;
  if (source.kind === 'ir') {
    const base: Record<string, unknown> = { ...source.ir, time_range: timeRange };
    delete base['page'];
    return { ir: cursor === null ? base : { ...base, page: { cursor } } };
  }
  return {
    dsl: source.dsl,
    time_range: timeRange,
    limit,
    ...(cursor === null ? {} : { cursor }),
    ...(sort == null ? {} : { sort: [{ field: sort.field, order: sort.order }] }),
  };
}

/**
 * 같은 조건의 집계 요청(히스토그램, 건수, 필드 값 Top-N, 범위 트리 건수).
 *
 * 예제 IR이면 그 `filter`를 그대로 옮겨 집계 IR을 만든다 — 검색 IR과 집계 IR은 같은
 * `filter.schema.json`을 쓴다(spec/ir/aggregation.schema.json).
 */
export function buildStatsRequest(
  source: QuerySource,
  timeRange: TimeRange,
  aggregation: AggregationSpec,
): StatsRequest {
  if (source.kind === 'ir') {
    const filter = source.ir['filter'];
    return {
      ir: {
        version: 'v0',
        time_range: timeRange,
        ...(filter === undefined ? {} : { filter }),
        aggregation,
      },
    };
  }
  return {
    ...(source.dsl.length > 0 ? { dsl: source.dsl } : {}),
    time_range: timeRange,
    aggregation,
  };
}

/** 조건이 같은지 비교할 지문. 팝오버 캐시와 "결과가 지금 조건의 것인가"에 쓴다. */
export function sourceKey(source: QuerySource, timeRange: TimeRange): string {
  return JSON.stringify([source, timeRange.from, timeRange.to, timeRange.field ?? 'event_time']);
}
