/**
 * 검색·통계 API (spec/openapi/data-query.yaml).
 *
 * 타입은 전부 생성물에서 온다. 여기서는 **경로와 호출 모양만** 둔다.
 */
import { getJson, query, sendJson, type RequestOptions } from './http.js';
import type { components } from './generated/data-query.js';

export type SearchRequest = components['schemas']['SearchRequest'];
export type SearchRequestIr = components['schemas']['SearchRequestIr'];
export type SearchRequestDsl = components['schemas']['SearchRequestDsl'];
export type SearchResponse = components['schemas']['SearchResponse'];
export type SearchMeta = components['schemas']['SearchMeta'];
export type LogRow = components['schemas']['LogRow'];
export type StatsRequest = components['schemas']['StatsRequest'];
export type StatsRequestIr = components['schemas']['StatsRequestIr'];
export type StatsRequestDsl = components['schemas']['StatsRequestDsl'];
export type StatsResponse = components['schemas']['StatsResponse'];
export type StatsMeta = components['schemas']['StatsMeta'];
export type StatsResult = components['schemas']['StatsResult'];
export type StatsColumn = components['schemas']['StatsColumn'];
export type CompareRequest = components['schemas']['CompareRequest'];
export type CompareResponse = components['schemas']['CompareResponse'];
export type CompareEngineResult = components['schemas']['CompareEngineResult'];
export type QueryParseRequest = components['schemas']['QueryParseRequest'];
export type QueryParseResponse = components['schemas']['QueryParseResponse'];
export type FieldListResponse = components['schemas']['FieldListResponse'];
export type FieldDescriptor = components['schemas']['FieldDescriptor'];
export type TimeRange = components['schemas']['TimeRange'];
export type SortKey = components['schemas']['SortKey'];
export type AggregationSpec = components['schemas']['AggregationSpec'];
export type PageInfo = components['schemas']['PageInfo'];
export type FieldType = components['schemas']['FieldType'];
export type SearchPreset = components['schemas']['SearchPreset'];
export type PresetLevel = components['schemas']['PresetLevel'];
export type Dictionary = components['schemas']['Dictionary'];
export type DictionaryEntry = components['schemas']['DictionaryEntry'];
export type DictionaryListResponse = components['schemas']['DictionaryListResponse'];
export type DictionarySummary = components['schemas']['DictionarySummary'];
export type DeviceTypePresenceResponse = components['schemas']['DeviceTypePresenceResponse'];
export type DeviceTypePresence = components['schemas']['DeviceTypePresence'];
export type BareValue = components['schemas']['BareValue'];
export type ValueSuggestRequest = components['schemas']['ValueSuggestRequest'];
export type ValueSuggestResponse = components['schemas']['ValueSuggestResponse'];
export type ValueSuggestion = components['schemas']['ValueSuggestion'];
export type SavedSearch = components['schemas']['SavedSearch'];
export type SavedSearchInput = components['schemas']['SavedSearchInput'];
export type SavedSearchList = components['schemas']['SavedSearchList'];
export type SavedSearchTime = components['schemas']['SavedSearchTime'];
export type LogExportEstimate = components['schemas']['LogExportEstimate'];

export function searchLogs(body: SearchRequest, options?: RequestOptions): Promise<SearchResponse> {
  return sendJson('POST', '/api/v1/logs/search', body, options);
}

export function queryStats(body: StatsRequest, options?: RequestOptions): Promise<StatsResponse> {
  return sendJson('POST', '/api/v1/stats/query', body, options);
}

/**
 * 필터 DSL → IR 필터 노드(FC1, `parseQueryDsl`). 실행하지 않는다 — 알람 룰처럼 IR을 저장하는 화면이 쓴다.
 * 빈 DSL이면 `filter: null`. 해석 실패는 `ApiError`(`data.query.dsl-parse-error` 등, `errors[].column`에 위치).
 */
export function parseQueryDsl(dsl: string, options?: RequestOptions): Promise<QueryParseResponse> {
  return sendJson('POST', '/api/v1/query/parse', { dsl } satisfies QueryParseRequest, options);
}

/**
 * 검색창 값 자동완성(J42, `suggestLogValues`). 상한(2초·500만 행·끝 24시간·20개)에 닿아도 오류가 아니라 `complete: false`다.
 */
export function suggestLogValues(body: ValueSuggestRequest, options?: RequestOptions): Promise<ValueSuggestResponse> {
  return sendJson('POST', '/api/v1/logs/suggest', body, options);
}

const SAVED_SEARCHES = '/api/v1/logs/saved-searches';

/** 저장된 검색 목록 — 내 것 + 남이 공유한 것(J42). */
export function listSavedSearches(options?: RequestOptions): Promise<SavedSearchList> {
  return getJson(SAVED_SEARCHES, options);
}

/** 검색 저장. 공유(`shared`)는 변경 권한이 있어야 한다 — 읽기 관리자는 `403`. */
export function createSavedSearch(body: SavedSearchInput, options?: RequestOptions): Promise<SavedSearch> {
  return sendJson('POST', SAVED_SEARCHES, body, options);
}

/** 저장된 검색 고치기(주인만, 전체 바꾸기). */
export function updateSavedSearch(id: string, body: SavedSearchInput, options?: RequestOptions): Promise<SavedSearch> {
  return sendJson('PUT', `${SAVED_SEARCHES}/${encodeURIComponent(id)}`, body, options);
}

/** 저장된 검색 지우기(주인만). */
export function deleteSavedSearch(id: string, options?: RequestOptions): Promise<void> {
  return sendJson('DELETE', `${SAVED_SEARCHES}/${encodeURIComponent(id)}`, undefined, options);
}

/** 내보내기 크기 어림(J42, SR-G4). 만들기의 사전 검사와 같은 계산이고 작업을 만들지 않는다. 모르면 `estimated_bytes: null`. */
export function estimateLogExport(
  body: components['schemas']['LogExportRequest'],
  options?: RequestOptions,
): Promise<LogExportEstimate> {
  return sendJson('POST', '/api/v1/logs/export/estimate', body, options);
}

/** PoC 전용. 단계 2에서 제거된다 (data-query.yaml `tags: poc`). */
export function compareEngines(
  body: CompareRequest,
  options?: RequestOptions,
): Promise<CompareResponse> {
  return sendJson('POST', '/api/v1/query/compare', body, options);
}

/**
 * 기간 안에 저장된 로그가 있는 장비 유형(data-query.yaml `listLogDeviceTypes`, A8·H8).
 *
 * server는 범위를 UTC 날짜 경계로 넓혀 일 단위 요약에서 읽는다 — `event_count`는 `covered` 구간의 건수라 요청 범위보다 넓을 수 있다.
 * 요약은 수집에 따라 바뀌어 ETag가 없다. 범위를 바꿀 때마다 다시 부른다.
 *
 * @param range `[from, to)`, 둘 다 필수(RFC 3339 UTC). 366일을 넘으면 server가 `400`.
 * @throws ApiError 서버 오류(범위 누락·뒤집힘·초과는 400).
 */
export function listLogDeviceTypes(
  range: { readonly from: string; readonly to: string },
  options?: RequestOptions,
): Promise<DeviceTypePresenceResponse> {
  return getJson(`/api/v1/logs/device-types${query({ from: range.from, to: range.to })}`, options);
}

export interface ListLogFieldsParams {
  readonly category?: string;
  readonly device_type?: number;
  readonly module_id?: number;
  readonly tier?: 'common' | 'category' | 'device';
  readonly q?: string;
  readonly cursor?: string;
  readonly limit?: number;
}

export function listLogFields(
  params: ListLogFieldsParams = {},
  options?: RequestOptions,
): Promise<FieldListResponse> {
  return getJson(`/api/v1/logs/fields${query({ ...params })}`, options);
}

/** 필드 목록 한 번에 받을 수 있는 최대 페이지 크기 (common.yaml `Limit.maximum`). */
export const FIELD_PAGE_LIMIT = 1000;

/**
 * 필드 목록 상한. 페이지를 이어 읽다가 이 수를 넘으면 멈춘다.
 * 서버가 잘못된 커서를 계속 주더라도 화면이 끝없이 요청하지 않게 한다 (docs/coding-rules.md §3.1 무한 루프).
 */
export const MAX_FIELD_PAGES = 20;

/**
 * 필드 목록을 커서로 끝까지 읽는다.
 *
 * 필드 패널은 범위 안의 필드 **전부**를 그룹으로 나눠 보여줘야 해서 한 페이지로는 부족할 수 있다.
 * 커서는 불투명하다 — 받은 `next_cursor`를 그대로 돌려보낸다 (common.yaml §2).
 *
 * @throws ApiError 서버 오류. `MAX_FIELD_PAGES`를 넘으면 그때까지 받은 것만 돌려주지 않고 던진다
 *         (일부만 보여주면 필드가 없는 것처럼 보인다).
 */
export async function listAllLogFields(
  params: Omit<ListLogFieldsParams, 'cursor' | 'limit'> = {},
  options?: RequestOptions,
): Promise<FieldListResponse> {
  const fields: FieldDescriptor[] = [];
  let cursor: string | undefined;
  let schemaVersion: number | null | undefined;
  for (let page = 0; page < MAX_FIELD_PAGES; page += 1) {
    const response = await listLogFields(
      { ...params, limit: FIELD_PAGE_LIMIT, ...(cursor === undefined ? {} : { cursor }) },
      options,
    );
    schemaVersion = response.schema_version;
    fields.push(...response.fields);
    if (!response.page.has_more || response.page.next_cursor == null) {
      return {
        schema_version: schemaVersion ?? null,
        fields,
        page: { has_more: false, next_cursor: null },
      };
    }
    cursor = response.page.next_cursor;
  }
  throw new Error(`필드 목록이 ${MAX_FIELD_PAGES}페이지를 넘었다. 서버 커서를 확인해야 한다.`);
}

/**
 * 프리셋을 고를 범위. 한 축에서 여러 값을 골랐으면 그 축을 **생략**해서 보낸다
 * (data-query.yaml getSearchPreset "화면이 한 축에서 여러 값을 골랐으면").
 */
export interface SearchPresetParams {
  readonly category?: string;
  readonly device_type?: number;
  readonly module_id?: number;
}

export function getSearchPreset(
  params: SearchPresetParams = {},
  options?: RequestOptions,
): Promise<SearchPreset> {
  return getJson(`/api/v1/logs/presets${query({ ...params })}`, options);
}

export function listDictionaries(options?: RequestOptions): Promise<DictionaryListResponse> {
  return getJson('/api/v1/dictionaries', options);
}

/** 사전 이름은 경로 조각이다. 이름 규칙(`^[a-z][a-z0-9_]*$`)을 지키지 않으면 보내지 않는다. */
const DICTIONARY_NAME = /^[a-z][a-z0-9_]{0,63}$/;

export function getDictionary(name: string, options?: RequestOptions): Promise<Dictionary> {
  if (!DICTIONARY_NAME.test(name)) {
    return Promise.reject(new Error(`사전 이름이 명세 규칙에 맞지 않는다: ${name.slice(0, 64)}`));
  }
  return getJson(`/api/v1/dictionaries/${name}`, options);
}
