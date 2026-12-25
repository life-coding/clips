/**
 * 운영 지표와 제어 API (spec/openapi/ops-metrics.yaml).
 *
 * `/internal/metrics`는 **web이 부르지 않는다.** 항상 server를 거친다 (ADR-0008).
 */
import { getJson, sendJson, type RequestOptions } from './http.js';
import type { components } from './generated/ops-metrics.js';

export type PipelineSnapshot = components['schemas']['PipelineSnapshot'];
export type StorageDailyUsage = components['schemas']['StorageDailyUsage'];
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
export type ListenerStatus = components['schemas']['ListenerStatus'];
export type ListenerInstanceState = components['schemas']['ListenerInstanceState'];
export type TestLogsRequest = components['schemas']['TestLogsRequest'];
export type TestLogsAccepted = components['schemas']['TestLogsAccepted'];
export type DeviceCounter = components['schemas']['DeviceCounter'];
export type QuarantineUsage = components['schemas']['QuarantineUsage'];
export type DatabaseStatus = components['schemas']['DatabaseStatus'];
export type ConfigRevisionSummary = components['schemas']['ConfigRevisionSummary'];
export type ConfigApplyState = components['schemas']['ConfigApplyState'];
export type ConfigSyncState = components['schemas']['ConfigSyncState'];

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

/** 일별 저장 사용량(H39, ST-K6) — 최근 `days`일(기본 30, 오늘 포함), 끝난 날의 평균·최대. ClickHouse가 아니면 503. */
export function getStorageDailyUsage(days?: number, options?: RequestOptions): Promise<StorageDailyUsage> {
  return getJson(`/api/v1/ops/storage/daily${days === undefined ? '' : `?days=${String(days)}`}`, options);
}

export function listListeners(options?: RequestOptions): Promise<ListenerListResponse> {
  return getJson('/api/v1/ops/listeners', options);
}

/**
 * 리스너를 추가한다(S5: **저장한다**). `201`은 "저장했다"는 뜻이고 "열었다"가 아니다 — 응답의 `status`는 보통 `pending`이고,
 * ingest가 그 리비전을 적용하면 목록에서 `listening`(또는 `error`와 이유)으로 바뀐다. 여는 ingest는 `spec.target_instance`로 고른다.
 *
 * @throws ApiError 같은 protocol·port면 `409 data.ops.listener-port-in-use`, 리스너 수 상한·tls 프로필 없음이면 `422`.
 */
export function createListener(body: ListenerSpec, options?: RequestOptions): Promise<Listener> {
  return sendJson('POST', '/api/v1/ops/listeners', body, options);
}

/** 본문 전체로 바꿔 쓴다(S5). 중지는 `enabled: false`, 다시 켜기는 `enabled: true`다. 저장되지 않은 id는 `404`. */
export function updateListener(listenerId: string, body: ListenerSpec, options?: RequestOptions): Promise<Listener> {
  return sendJson('PUT', `/api/v1/ops/listeners/${encodeURIComponent(listenerId)}`, body, options);
}

/** 저장된 설정에서 뺀다. 멱등이다 — 없는 리스너를 지우면 204다. 이미 받은 레코드는 남는다. */
export function deleteListener(listenerId: string, options?: RequestOptions): Promise<void> {
  return sendJson('DELETE', `/api/v1/ops/listeners/${encodeURIComponent(listenerId)}`, undefined, options);
}

/** 테스트 로그 상한(ops-metrics.yaml `TestLogsRequest`, 사용자 결정 2026-12-06). server가 다시 강제한다. */
export const TEST_LOGS_MAX_COUNT = 1000;
export const TEST_LOGS_MAX_EPS = 100;

/**
 * 리스너 하나로 테스트 로그를 보낸다(IC-R16). 보낼 곳은 server가 저장된 리스너에서 정한다 — 호스트·포트를 받지 않는다.
 * `202`는 "보내기 시작했다"이고 결과는 리스너 카운터로 본다.
 *
 * @throws ApiError 상한을 넘으면 `400`, 진행 중이면 `409 data.ops.test-logs-busy`, 꺼졌거나 tls·http 리스너·모르는 장비 유형이면
 *   `422 data.ops.test-logs-rejected`.
 */
export function sendListenerTestLogs(
  listenerId: string,
  body: TestLogsRequest,
  options?: RequestOptions,
): Promise<TestLogsAccepted> {
  return sendJson('POST', `/api/v1/ops/listeners/${encodeURIComponent(listenerId)}/test-logs`, body, options);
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

// --- 프로세스 구분 (S4 "프로세스 구분과 지표 포트") ------------------------------

/** `process`·`instance`를 가진 행. 스냅샷의 행 대부분이 이 모양이다. */
export interface ProcessRef {
  readonly process?: string | null;
  readonly instance?: string | null;
}

/**
 * 화면에 보일 프로세스 이름. S4 규칙 1: 프로세스는 `(process, instance)`로 식별한다.
 * `instance`가 없으면 `process`만, 있으면 `ingest/go`처럼 붙인다. 둘 다 없으면 `null`.
 */
export function processId(row: ProcessRef): string | null {
  if (row.process == null) return null;
  return row.instance == null || row.instance === '' ? row.process : `${row.process}/${row.instance}`;
}

/** 두 행이 같은 프로세스에서 왔는가. 이름만 같고 `instance`가 다르면 다른 프로세스다(S4 규칙 4). */
export function sameProcess(a: ProcessRef, b: ProcessRef): boolean {
  return a.process === b.process && (a.instance ?? null) === (b.instance ?? null);
}

/**
 * 역할 하나(`process`)의 `instance` 이름들 (정렬). **둘 이상일 때만** 돌려준다 — 하나면 `instance`를
 * 생략하는 것이 명세다(S4 규칙 1). 리스너 추가 화면이 `target_instance` 선택지로 쓴다. 스냅샷이 없으면 비운다.
 */
export function instancesOf(
  snapshot: Pick<PipelineSnapshot, 'processes'> | null,
  process: string,
): readonly string[] {
  const names = new Set<string>();
  for (const entry of snapshot?.processes ?? []) {
    if (entry.process === process && entry.instance != null) names.add(entry.instance);
  }
  return names.size > 1 ? [...names].sort() : [];
}

/**
 * 한 역할을 둘 이상 띄운 경우의 `instance` 이름들 (정렬, 중복 없음).
 *
 * 비어 있으면 모든 역할이 하나씩이라 고를 것이 없다. 단계도는 단계마다 한 칸이라 ingest-go와
 * ingest-java를 한 칸에 겹쳐 그릴 수 없다 — 그래서 화면이 이 중 하나를 고르게 한다.
 */
export function multiInstanceNames(snapshot: Pick<PipelineSnapshot, 'processes'> | null): readonly string[] {
  if (snapshot === null) return [];
  const byProcess = new Map<string, Set<string>>();
  for (const entry of snapshot.processes) {
    if (entry.instance == null) continue;
    const names = byProcess.get(entry.process) ?? new Set<string>();
    names.add(entry.instance);
    byProcess.set(entry.process, names);
  }
  const result = new Set<string>();
  for (const names of byProcess.values()) {
    if (names.size > 1) for (const name of names) result.add(name);
  }
  return [...result].sort();
}

/**
 * 한 `instance`만 남긴 스냅샷. 여러 개 뜬 역할의 행 가운데 다른 `instance`의 것을 뺀다.
 *
 * 하나만 뜬 역할(server, store-lucene 등)의 행은 그대로 둔다. 행을 프로세스 사이에서 합산하지 않는다
 * (S4 규칙 4) — 서로 다른 Journal 디렉터리의 수치를 더하면 뜻이 없다. `instance`가 `null`이면 그대로 돌려준다.
 */
export function focusInstance(snapshot: PipelineSnapshot, instance: string | null): PipelineSnapshot {
  if (instance === null) return snapshot;
  const multi = new Set<string>();
  const seen = new Map<string, Set<string>>();
  for (const entry of snapshot.processes) {
    const names = seen.get(entry.process) ?? new Set<string>();
    names.add(entry.instance ?? '');
    seen.set(entry.process, names);
    if (names.size > 1) multi.add(entry.process);
  }
  const keep = (row: ProcessRef): boolean =>
    row.process == null || !multi.has(row.process) || (row.instance ?? '') === instance;
  return {
    ...snapshot,
    processes: snapshot.processes.filter(keep),
    ...(snapshot.stages === undefined ? {} : { stages: snapshot.stages.filter(keep) }),
    ...(snapshot.consumers === undefined ? {} : { consumers: snapshot.consumers.filter(keep) }),
    ...(snapshot.resources === undefined ? {} : { resources: snapshot.resources.filter(keep) }),
    ...(snapshot.journal == null
      ? {}
      : { journal: { ...snapshot.journal, streams: snapshot.journal.streams?.filter(keep) } }),
    ...(snapshot.ingest == null
      ? {}
      : { ingest: { ...snapshot.ingest, listeners: snapshot.ingest.listeners?.filter(keep) } }),
  } as PipelineSnapshot;
}
