/**
 * 운영 지표와 제어 API (spec/openapi/ops-metrics.yaml).
 *
 * `/internal/metrics`는 **web이 부르지 않는다.** 항상 server를 거친다 (ADR-0008).
 */
import { getJson, sendJson, type RequestOptions } from './http.js';
import type { components } from './generated/ops-metrics.js';

export type PipelineSnapshot = components['schemas']['PipelineSnapshot'];
export type ProcessStatus = components['schemas']['ProcessStatus'];
export type ProcessName = components['schemas']['ProcessName'];
export type CollectStatus = components['schemas']['CollectStatus'];
export type StageMetrics = components['schemas']['StageMetrics'];
export type IngestMetrics = components['schemas']['IngestMetrics'];
export type ListenerCounters = components['schemas']['ListenerCounters'];
export type DeviceTypeCounter = components['schemas']['DeviceTypeCounter'];
export type ModuleCounter = components['schemas']['ModuleCounter'];
export type JournalMetrics = components['schemas']['JournalMetrics'];
export type JournalStream = components['schemas']['JournalStream'];
export type ConsumerLag = components['schemas']['ConsumerLag'];
export type ProcessResources = components['schemas']['ProcessResources'];
export type IoMetrics = components['schemas']['IoMetrics'];
export type LatencyMetrics = components['schemas']['LatencyMetrics'];
export type QueryMetrics = components['schemas']['QueryMetrics'];
export type HostMetrics = components['schemas']['HostMetrics'];
export type Listener = components['schemas']['Listener'];
export type ListenerSpec = components['schemas']['ListenerSpec'];
export type ListenerProtocol = components['schemas']['ListenerProtocol'];
export type ListenerListResponse = components['schemas']['ListenerListResponse'];
export type LoadgenState = components['schemas']['LoadgenState'];
export type LoadgenCommand = components['schemas']['LoadgenCommand'];
export type LoadgenModule = components['schemas']['LoadgenModule'];
export type LoadgenTarget = components['schemas']['LoadgenTarget'];

/** 단계도가 그리는 순서. ops-metrics.yaml `PipelineSnapshot.stages` 설명이 정한 순서다. */
export const STAGE_ORDER = ['recv', 'parse', 'journal_append', 'store_insert'] as const;

export type StageName = (typeof STAGE_ORDER)[number];

export const STAGE_LABELS: Record<StageName, string> = {
  recv: '수신',
  parse: '파싱',
  journal_append: 'Journal',
  store_insert: '저장',
};

export const PIPELINE_PATH = '/api/v1/ops/pipeline';
export const PIPELINE_STREAM_PATH = '/api/v1/ops/pipeline/stream';

export function getPipelineSnapshot(options?: RequestOptions): Promise<PipelineSnapshot> {
  return getJson(PIPELINE_PATH, options);
}

export function listListeners(options?: RequestOptions): Promise<ListenerListResponse> {
  return getJson('/api/v1/ops/listeners', options);
}

/** PoC 전용. */
export function createListener(body: ListenerSpec, options?: RequestOptions): Promise<Listener> {
  return sendJson('POST', '/api/v1/ops/listeners', body, options);
}

/** PoC 전용. 멱등이다 — 없는 리스너를 지우면 204다. */
export function deleteListener(listenerId: string, options?: RequestOptions): Promise<void> {
  return sendJson(
    'DELETE',
    `/api/v1/ops/listeners/${encodeURIComponent(listenerId)}`,
    undefined,
    options,
  );
}

/** PoC 전용. */
export function getLoadgenState(options?: RequestOptions): Promise<LoadgenState> {
  return getJson('/api/v1/ops/loadgen', options);
}

/** PoC 전용. */
export function setLoadgenState(
  body: LoadgenCommand,
  options?: RequestOptions,
): Promise<LoadgenState> {
  return sendJson('PUT', '/api/v1/ops/loadgen', body, options);
}
