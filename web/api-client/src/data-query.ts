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
export type FieldListResponse = components['schemas']['FieldListResponse'];
export type FieldDescriptor = components['schemas']['FieldDescriptor'];
export type TimeRange = components['schemas']['TimeRange'];
export type SortKey = components['schemas']['SortKey'];
export type AggregationSpec = components['schemas']['AggregationSpec'];
export type PageInfo = components['schemas']['PageInfo'];
export type FieldType = components['schemas']['FieldType'];

export function searchLogs(body: SearchRequest, options?: RequestOptions): Promise<SearchResponse> {
  return sendJson('POST', '/api/v1/logs/search', body, options);
}

export function queryStats(body: StatsRequest, options?: RequestOptions): Promise<StatsResponse> {
  return sendJson('POST', '/api/v1/stats/query', body, options);
}

/** PoC 전용. 단계 2에서 제거된다 (data-query.yaml `tags: poc`). */
export function compareEngines(
  body: CompareRequest,
  options?: RequestOptions,
): Promise<CompareResponse> {
  return sendJson('POST', '/api/v1/query/compare', body, options);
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
