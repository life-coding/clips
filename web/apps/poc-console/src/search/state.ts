/**
 * 검색 상태와 URL 직렬화 (J2 "상태 보존", docs/ui/search.md §3.1).
 *
 * 작업 탭은 단계 2다. PoC는 **URL 하나에 검색 상태 하나**를 담는다: 기간·범위·조건(DSL + 칩)·컬럼·
 * 히스토그램 분할·엔진. 새로고침과 링크 공유가 같은 구조를 쓰고, 단계 2의 탭·저장 검색이 이 구조를
 * 그대로 이어받는다.
 *
 * URL은 **외부 입력**이다(남이 보낸 링크). 읽을 때 타입·길이·개수를 모두 검사하고, 맞지 않는 항목은
 * 버리고 기본값을 쓴다 — 깨진 링크가 화면을 죽이지 않게 한다 (docs/coding-rules.md §3.1).
 */
import type { EngineSelection, TimeRange } from '@web/api-client';
import { ENGINE_SELECTIONS } from '@web/api-client';
import {
  EMPTY_SCOPE,
  isValidFieldName,
  type ChipValue,
  type ConditionChip,
  type SearchScope,
} from './query.ts';

/**
 * 히스토그램 분할.
 * - `preset`: 범위 프리셋의 `histogram_split`을 따른다(§3.6 기본값).
 * - `none`: 분할하지 않는다.
 * - `field`: 사용자가 고른 필드.
 */
export type SplitChoice =
  | { readonly kind: 'preset' }
  | { readonly kind: 'none' }
  | { readonly kind: 'field'; readonly field: string };

/**
 * 문서 표 정렬(J8). `null`이면 서버 기본(`event_time` 내림차순, data-query.yaml SearchRequestDsl.sort)이다.
 * 정렬은 API의 `sort`로 보낸다 — 받은 페이지 안에서만 다시 늘어놓으면 다음 페이지와 순서가 이어지지 않는다.
 */
export interface SortChoice {
  readonly field: string;
  readonly order: 'asc' | 'desc';
}

export interface SearchState {
  /**
   * 질의에 보낼 절대 기간. `relative`가 있으면 그 상대 기간을 마지막으로 푼 값이다(세션을 열 때·새로 고칠 때 다시 푼다).
   * API는 늘 절대 시각을 받는다(common.yaml TimeRange).
   */
  readonly timeRange: TimeRange;
  /**
   * 상대 기간(초). "최근 1시간" = 3600. `null`이면 사용자가 고른 절대 기간이다(직접 입력·히스토그램 끌기·공유 링크).
   * URL·저장된 탭에는 이것만 싣고 절대 시각은 싣지 않는다 — 다시 열면 그때의 "지금"으로 푼다(J8 결정 2026-12-06).
   */
  readonly relative: number | null;
  readonly scope: SearchScope;
  readonly chips: readonly ConditionChip[];
  readonly dsl: string;
  /** 결과 표 컬럼. `null`이면 범위 프리셋의 `default_columns`를 따른다. */
  readonly columns: readonly string[] | null;
  readonly split: SplitChoice;
  readonly engine: EngineSelection;
  readonly sort: SortChoice | null;
  /** J1의 예제 IR(Q1~Q12)을 실었으면 그 id. 있으면 DSL·칩·범위 대신 그 IR을 보낸다. */
  readonly exampleId: string | null;
}

/** URL 형식 버전. 모양이 바뀌면 올리고, 옛 링크는 읽을 수 있는 만큼만 읽는다. */
const URL_STATE_VERSION = 1;
/** URL 해시 안의 쿼리 키. */
export const URL_STATE_PARAM = 's';

/** data-query.yaml `SearchRequestDsl.dsl.maxLength`. */
const MAX_DSL_LENGTH = 8192;
/** 칩·컬럼 수 상한. 화면 하나가 다룰 만한 수이고, 링크로 큰 상태를 밀어 넣지 못하게 막는다. */
const MAX_CHIPS = 64;
/** data-query.yaml `SearchPreset.default_columns.maxItems`와 같다. */
const MAX_COLUMNS = 64;
/** 축 하나에 고를 수 있는 값 수. 모듈 사전이 159개라 그보다 넉넉히 둔다. */
const MAX_SCOPE_VALUES = 256;
/** 칩 문자열 값 상한. IR 문자열 리터럴 상한과 맞춘다(spec/ir/common.schema.json). */
const MAX_CHIP_STRING = 1024;
/** 카테고리 이름 규칙 (data-query.yaml getSearchPreset `category`). */
const CATEGORY_NAME = /^[a-z][a-z0-9_]{0,63}$/;
const EXAMPLE_ID = /^[a-z0-9-]{1,64}$/;

/** 상대 기간 상한(초). 400일. 링크로 터무니없는 값을 밀어 넣지 못하게 막는다. */
export const MAX_RELATIVE_SECONDS = 400 * 86_400;

export function defaultState(timeRange: TimeRange, relative: number | null = null): SearchState {
  return {
    timeRange,
    relative,
    scope: EMPTY_SCOPE,
    chips: [],
    dsl: '',
    columns: null,
    split: { kind: 'preset' },
    engine: 'clickhouse',
    sort: null,
    exampleId: null,
  };
}

/** 칩 id를 만든다. 화면 안에서만 쓰는 값이라 URL에 싣지 않는다. */
export function newChipId(): string {
  return globalThis.crypto.randomUUID();
}

interface UrlStateV1 {
  v: number;
  /** 절대 기간(`from`·`to`) 또는 상대 기간(`rel`, 초). 둘 중 하나만 싣는다. */
  t: { from: string; to: string; field?: string } | { rel: number; field?: string };
  sc?: { d?: number[]; c?: string[]; m?: number[] };
  ch?: { f: string; v: ChipValue; x?: 1; off?: 1 }[];
  q?: string;
  cols?: string[];
  /** 없으면 preset, `null`이면 none, 문자열이면 필드. */
  sp?: string | null;
  e?: EngineSelection;
  ex?: string;
  /** 정렬. 없으면 서버 기본. */
  so?: { f: string; o: 'asc' | 'desc' };
}

/** 상태를 URL 쿼리 값 하나로 적는다. 기본값과 같은 항목은 적지 않아 링크를 짧게 둔다. */
export function serializeState(state: SearchState): string {
  const payload: UrlStateV1 = {
    v: URL_STATE_VERSION,
    t:
      state.relative !== null
        ? { rel: state.relative, ...(state.timeRange.field === 'recv_time' ? { field: 'recv_time' } : {}) }
        : {
            from: state.timeRange.from,
            to: state.timeRange.to,
            ...(state.timeRange.field === 'recv_time' ? { field: 'recv_time' } : {}),
          },
  };
  const { deviceTypes, categories, modules } = state.scope;
  if (deviceTypes.length + categories.length + modules.length > 0) {
    payload.sc = {
      ...(deviceTypes.length > 0 ? { d: [...deviceTypes] } : {}),
      ...(categories.length > 0 ? { c: [...categories] } : {}),
      ...(modules.length > 0 ? { m: [...modules] } : {}),
    };
  }
  if (state.chips.length > 0) {
    payload.ch = state.chips.map((chip) => ({
      f: chip.field,
      v: chip.value,
      ...(chip.exclude ? { x: 1 as const } : {}),
      ...(chip.enabled ? {} : { off: 1 as const }),
    }));
  }
  if (state.dsl.length > 0) payload.q = state.dsl;
  if (state.columns !== null) payload.cols = [...state.columns];
  if (state.split.kind === 'none') payload.sp = null;
  if (state.split.kind === 'field') payload.sp = state.split.field;
  if (state.engine !== 'clickhouse') payload.e = state.engine;
  if (state.exampleId !== null) payload.ex = state.exampleId;
  if (state.sort !== null) payload.so = { f: state.sort.field, o: state.sort.order };
  return new URLSearchParams({ [URL_STATE_PARAM]: JSON.stringify(payload) }).toString();
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

/** 상대 기간을 `now` 기준 절대 기간으로 푼다. 반열린 구간 [now - seconds, now). */
export function resolveRelative(seconds: number, field: TimeRange['field'], now: number = Date.now()): TimeRange {
  return {
    from: new Date(now - seconds * 1000).toISOString(),
    to: new Date(now).toISOString(),
    field: field === 'recv_time' ? 'recv_time' : 'event_time',
  };
}

/** 상대 기간이면 `now` 기준으로 다시 푼 상태, 절대 기간이면 그대로. */
export function refreshRelative(state: SearchState, now: number = Date.now()): SearchState {
  if (state.relative === null) return state;
  return { ...state, timeRange: resolveRelative(state.relative, state.timeRange.field, now) };
}

/**
 * 공유용으로 기간을 굳힌 상태(J8 "공유"). 상대 기간이면 마지막으로 푼 절대 기간으로 바꾼다 —
 * 장애 공유 링크는 받는 사람이 언제 열어도 같은 기간을 봐야 한다.
 */
export function freezeState(state: SearchState): SearchState {
  return { ...state, relative: null };
}

function readRelative(raw: Record<string, unknown>): number | null {
  const rel = raw['rel'];
  if (typeof rel !== 'number' || !Number.isSafeInteger(rel) || rel <= 0 || rel > MAX_RELATIVE_SECONDS) return null;
  return rel;
}

function readTimeRange(raw: unknown): TimeRange | null {
  if (!isRecord(raw)) return null;
  const { from, to, field } = raw;
  if (typeof from !== 'string' || typeof to !== 'string') return null;
  const fromMs = Date.parse(from);
  const toMs = Date.parse(to);
  // 반열린 구간 [from, to). from < to가 아니면 서버가 거절하므로 링크에서 미리 버린다.
  if (Number.isNaN(fromMs) || Number.isNaN(toMs) || fromMs >= toMs) return null;
  return {
    from: new Date(fromMs).toISOString(),
    to: new Date(toMs).toISOString(),
    field: field === 'recv_time' ? 'recv_time' : 'event_time',
  };
}

function readIntList(raw: unknown): number[] {
  if (!Array.isArray(raw)) return [];
  const out = raw.filter(
    (value): value is number => Number.isSafeInteger(value) && (value as number) > 0,
  );
  return [...new Set(out)].slice(0, MAX_SCOPE_VALUES);
}

function readScope(raw: unknown): SearchScope {
  if (!isRecord(raw)) return EMPTY_SCOPE;
  const categories = Array.isArray(raw['c'])
    ? raw['c'].filter((value): value is string => typeof value === 'string' && CATEGORY_NAME.test(value))
    : [];
  return {
    deviceTypes: readIntList(raw['d']),
    categories: [...new Set(categories)].slice(0, MAX_SCOPE_VALUES),
    modules: readIntList(raw['m']),
  };
}

function readChipValue(raw: unknown): ChipValue | undefined {
  if (raw === null) return null;
  if (typeof raw === 'string') return raw.length <= MAX_CHIP_STRING ? raw : undefined;
  if (typeof raw === 'number') return Number.isFinite(raw) ? raw : undefined;
  if (typeof raw === 'boolean') return raw;
  return undefined;
}

function readChips(raw: unknown): ConditionChip[] {
  if (!Array.isArray(raw)) return [];
  const chips: ConditionChip[] = [];
  for (const entry of raw.slice(0, MAX_CHIPS)) {
    if (!isRecord(entry)) continue;
    const field = entry['f'];
    const value = readChipValue(entry['v']);
    if (typeof field !== 'string' || !isValidFieldName(field) || value === undefined) continue;
    chips.push({
      id: newChipId(),
      field,
      value,
      exclude: entry['x'] === 1,
      enabled: entry['off'] !== 1,
    });
  }
  return chips;
}

function readFieldList(raw: unknown): string[] | null {
  if (!Array.isArray(raw)) return null;
  const names = raw.filter(
    (value): value is string => typeof value === 'string' && isValidFieldName(value),
  );
  return [...new Set(names)].slice(0, MAX_COLUMNS);
}

function readSplit(payload: Record<string, unknown>): SplitChoice {
  if (!('sp' in payload)) return { kind: 'preset' };
  const raw = payload['sp'];
  if (raw === null) return { kind: 'none' };
  if (typeof raw === 'string' && isValidFieldName(raw)) return { kind: 'field', field: raw };
  return { kind: 'preset' };
}

function readSort(raw: unknown): SortChoice | null {
  if (!isRecord(raw)) return null;
  const field = raw['f'];
  const order = raw['o'];
  if (typeof field !== 'string' || !isValidFieldName(field)) return null;
  if (order !== 'asc' && order !== 'desc') return null;
  return { field, order };
}

/**
 * URL 쿼리 문자열(해시의 `?` 뒤)에서 상태를 읽는다.
 *
 * @returns 읽은 상태. 상태 키가 없거나 JSON이 깨졌거나 기간이 없으면 `null`(호출자가 기본 상태를 쓴다).
 *          일부 항목만 깨졌으면 그 항목만 기본값으로 채운다.
 */
export function parseState(queryString: string): SearchState | null {
  const raw = new URLSearchParams(queryString).get(URL_STATE_PARAM);
  // URL 길이는 브라우저가 묶지만, 큰 JSON 파싱을 피하려 따로 상한을 둔다.
  if (raw === null || raw.length > 64 * 1024) return null;
  let payload: unknown;
  try {
    payload = JSON.parse(raw);
  } catch {
    return null;
  }
  if (!isRecord(payload) || payload['v'] !== URL_STATE_VERSION) return null;
  const rawTime = payload['t'];
  const relative = isRecord(rawTime) ? readRelative(rawTime) : null;
  const timeRange =
    relative !== null && isRecord(rawTime)
      ? resolveRelative(relative, rawTime['field'] === 'recv_time' ? 'recv_time' : 'event_time')
      : readTimeRange(rawTime);
  if (timeRange === null) return null;

  const dsl = typeof payload['q'] === 'string' ? payload['q'].slice(0, MAX_DSL_LENGTH) : '';
  const engine = ENGINE_SELECTIONS.find((candidate) => candidate === payload['e']) ?? 'clickhouse';
  const example = payload['ex'];
  return {
    timeRange,
    relative,
    scope: readScope(payload['sc']),
    chips: readChips(payload['ch']),
    dsl,
    columns: readFieldList(payload['cols']),
    split: readSplit(payload),
    engine,
    sort: readSort(payload['so']),
    exampleId: typeof example === 'string' && EXAMPLE_ID.test(example) ? example : null,
  };
}

/** 해시(`#/search?s=...`)에서 `?` 뒤를 꺼낸다. */
export function hashQuery(hash: string): string {
  const at = hash.indexOf('?');
  return at < 0 ? '' : hash.slice(at + 1);
}
