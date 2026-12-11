/**
 * 파이프라인 지표 시뮬레이터 (ops-metrics.yaml `PipelineSnapshot`).
 *
 * 목적은 숫자를 그럴듯하게 만드는 것이 아니라, 콘솔이 **명세의 규칙을 지키는지 확인할 수 있는
 * 상황**을 만드는 것이다:
 *
 * - `store-lucene`은 기본 구성에서 `not_configured`다. 그 프로세스가 원천인 지표는 전부 `null`이다
 *   (ops-metrics.yaml §지표 수집 상태 규칙 1). 화면이 이것을 0으로 그리면 틀린 것이다.
 * - 부하가 저장 용량을 넘으면 `store_insert` 단계에 `backpressure`가 걸리고 소비자 `lag`이 쌓인다.
 *   **어느 단계에서 막히는지**가 단계도에 드러나야 한다 (J1 화면 1).
 * - tmpfs 사용률이 임계치를 넘으면 `spill_active`가 켜진다.
 */
import type { OpsMetricsComponents } from '@web/api-client';
import { dictionary } from './catalog.ts';

type PipelineSnapshot = OpsMetricsComponents['schemas']['PipelineSnapshot'];
type ProcessStatus = OpsMetricsComponents['schemas']['ProcessStatus'];
type StageMetrics = OpsMetricsComponents['schemas']['StageMetrics'];
type ConsumerLag = OpsMetricsComponents['schemas']['ConsumerLag'];
type ProcessResources = OpsMetricsComponents['schemas']['ProcessResources'];
type ListenerCounters = OpsMetricsComponents['schemas']['ListenerCounters'];
type CollectStatus = OpsMetricsComponents['schemas']['CollectStatus'];

/** 스냅샷 주기(초). ops-metrics.yaml의 수집 구조가 1초 pull이다. */
export const SNAPSHOT_WINDOW_SECONDS = 1;

/** 목이 가정하는 저장 단계 처리 용량(EPS). 이 값을 넘으면 적체가 생긴다. */
const STORE_CAPACITY_EPS = 60_000;
/** 파싱 단계 용량(EPS). 저장보다 넉넉하다. */
const PARSE_CAPACITY_EPS = 150_000;
/** 이벤트 하나의 평균 디스크 바이트. io.bytes_per_event로 그대로 내려간다. */
const BYTES_PER_EVENT = 420;
/** Journal이 쓰는 tmpfs 크기. */
const TMPFS_TOTAL_BYTES = 8 * 1024 ** 3;
/** spill 임계치. spec/journal/segment-format.md §2.1의 tmpfs 상한이다. */
const SPILL_THRESHOLD_RATIO = 0.7;
/** spill 위치 디스크 크기. */
const DISK_TOTAL_BYTES = 2 * 1024 ** 4;
/** 저장 단계 배치 크기. */
const STORE_BATCH_SIZE = 8192;
/** 호스트 코어 수. 코어당 eps 계산에 쓴다 (docs/architecture.md §13.2). */
const HOST_CPU_CORES = 16;
const HOST_MEM_TOTAL_BYTES = 64 * 1024 ** 3;

/** 시뮬레이션에 들어가는 입력. loadgen 상태와 리스너 수치에서 온다. */
export interface PipelineInput {
  /** 지금 실제로 들어오는 EPS. 생성기가 멈춰 있으면 0이다. */
  readonly incomingEps: number;
  /** 리스너별 수치. 수신 묶음의 원천이다. */
  readonly listeners: readonly ListenerCounters[];
  /** 수집 상태를 강제로 바꿀 때 (시나리오). 키는 `process` 또는 `process/instance`. */
  readonly processStatusOverrides: Readonly<Record<string, CollectStatus>>;
  /**
   * ingest를 여러 개 띄운 구성(S4, 언어 스파이크의 `go`·`java`). 비어 있으면 ingest 하나이고 `instance`를 생략한다.
   * 둘 이상이면 ingest의 행(프로세스 상태, 단계, 자원)을 instance마다 따로 낸다 — server는 합산하지 않는다(S4 규칙 4).
   */
  readonly ingestInstances: readonly string[];
}

/**
 * 모니터링 분포 표. 검색 쪽과 같은 스키마 사전(schema/gen/json/dictionaries.json)에서 고른다.
 * 실제 server의 `by_device_type[].label`도 같은 사전에서 오므로 이름이 어긋나지 않는다.
 * 사전에서 앞의 몇 개만 쓴다 — 분포의 비율을 보이기 위한 것이지 모든 코드를 흉내 내려는 것이 아니다.
 */
const DEVICE_TYPE_SHARES = [0.52, 0.31, 0.17] as const;
const MODULE_SHARES = [0.44, 0.22, 0.14, 0.12, 0.08] as const;

interface CodeLabel {
  readonly code: number;
  readonly label: string | null;
}

function dictionaryHead(name: string, count: number): readonly CodeLabel[] {
  const entries = dictionary(name)?.entries ?? [];
  return entries.slice(0, count).map((entry) => ({
    code: Number(entry.code),
    label: entry.display_name ?? entry.label ?? null,
  }));
}

const DEVICE_TYPE_TABLE = dictionaryHead('device_type', DEVICE_TYPE_SHARES.length);
// 범주가 정해진(검색 범위에 나오는) 모듈만 쓴다. 범주 없는 모듈은 수신 분포에 보일 이유가 적다.
const MODULE_TABLE = (dictionary('module_id')?.entries ?? [])
  .filter((entry) => entry.category != null)
  .slice(0, MODULE_SHARES.length)
  .map((entry) => ({ code: Number(entry.code), label: entry.display_name ?? entry.label ?? null }));

/** ingest의 행을 instance마다 복제한다. 하나뿐이면 그대로 둔다(규칙 1: `instance` 생략). */
function perIngestInstance<T extends { readonly process?: string | null }>(
  rows: readonly T[],
  instances: readonly string[],
): T[] {
  if (instances.length < 2) return [...rows];
  return rows.flatMap((row) =>
    row.process === 'ingest' ? instances.map((instance) => ({ ...row, instance })) : [row],
  );
}

interface SimState {
  /** 누적 수신 건수. */
  receivedEvents: number;
  parsedEvents: number;
  journalEvents: number;
  storedEvents: number;
  /** 저장 단계 앞에 쌓인 건수. */
  storeQueueDepth: number;
  /** 소비자별 적체 (레코드 수). */
  storeLagRecords: number;
  archiveLagRecords: number;
  /** Journal이 tmpfs에 쓴 바이트. */
  journalBytesUsed: number;
  spillEvents: number;
  spillBytes: number;
  diskUsedBytes: number;
  parseFailed: number;
  parsePartial: number;
  quarantined: number;
  segmentsDeleted: number;
  startedAtMs: number;
}

/** 저장 단계 큐 상한. 이 값을 넘으면 역압이 걸린다. */
const STORE_QUEUE_CAPACITY = 2_000_000;

/** 적체를 "막혔다"로 볼 임계치(레코드). 화면이 단계를 눈에 띄게 표시하는 기준이다. */
export const LAG_WARN_RECORDS = 100_000;

export class PipelineSimulator {
  private readonly state: SimState;

  constructor(nowMs: number) {
    this.state = {
      receivedEvents: 0,
      parsedEvents: 0,
      journalEvents: 0,
      storedEvents: 0,
      storeQueueDepth: 0,
      storeLagRecords: 0,
      archiveLagRecords: 0,
      journalBytesUsed: 0,
      spillEvents: 0,
      spillBytes: 0,
      diskUsedBytes: 0,
      parseFailed: 0,
      parsePartial: 0,
      quarantined: 0,
      segmentsDeleted: 0,
      startedAtMs: nowMs,
    };
  }

  /**
   * 1초 분량을 흘린다. `snapshot()` 전에 불러야 한다.
   *
   * 누적값은 되돌리지 않는다. 적체는 `(들어온 양 - 처리한 양)`을 적분한 값이다.
   */
  tick(input: PipelineInput): void {
    const s = this.state;
    const seconds = SNAPSHOT_WINDOW_SECONDS;
    const incoming = Math.max(0, input.incomingEps);

    const received = incoming * seconds;
    s.receivedEvents += received;

    const parsed = Math.min(received, PARSE_CAPACITY_EPS * seconds);
    s.parsedEvents += parsed;
    // 파싱 실패는 일정 비율로 생긴다. 비율 자체는 목의 가정이다.
    s.parseFailed += parsed * 0.0004;
    s.parsePartial += parsed * 0.002;
    s.quarantined += parsed * 0.0012;

    s.journalEvents += parsed;
    s.journalBytesUsed += parsed * BYTES_PER_EVENT;

    // 저장은 용량만큼만 뺀다. 남은 것이 큐와 적체로 쌓인다.
    s.storeQueueDepth += parsed;
    const drained = Math.min(s.storeQueueDepth, STORE_CAPACITY_EPS * seconds);
    s.storeQueueDepth -= drained;
    s.storedEvents += drained;
    s.storeLagRecords = Math.round(s.storeQueueDepth);
    // 아카이브는 저장보다 느리게 따라온다.
    s.archiveLagRecords = Math.round(s.storeLagRecords * 1.4 + s.journalEvents * 0.0005);

    // tmpfs가 임계치를 넘으면 디스크로 옮긴다 (spill).
    if (s.journalBytesUsed > TMPFS_TOTAL_BYTES * SPILL_THRESHOLD_RATIO) {
      const moved = s.journalBytesUsed - TMPFS_TOTAL_BYTES * SPILL_THRESHOLD_RATIO;
      s.journalBytesUsed -= moved;
      s.diskUsedBytes += moved;
      s.spillBytes += moved;
      s.spillEvents += 1;
    }
  }

  /** 지금 상태의 스냅샷. ops-metrics.yaml `PipelineSnapshot`을 그대로 만든다. */
  snapshot(nowMs: number, input: PipelineInput): PipelineSnapshot {
    const s = this.state;
    const collectedAt = new Date(nowMs).toISOString();
    const incoming = Math.max(0, input.incomingEps);
    const parseEps = Math.min(incoming, PARSE_CAPACITY_EPS);
    const storeEps = Math.min(parseEps, STORE_CAPACITY_EPS);
    const spillActive = s.journalBytesUsed >= TMPFS_TOTAL_BYTES * SPILL_THRESHOLD_RATIO * 0.999;
    const backpressure = s.storeQueueDepth > 0;

    const processes = this.processStatuses(nowMs, input.processStatusOverrides, input.ingestInstances);
    const luceneOff = statusOf(processes, 'store-lucene') !== 'ok';

    const stages: StageMetrics[] = [
      {
        stage: 'recv',
        process: 'ingest',
        eps: incoming,
        bytes_per_sec: incoming * BYTES_PER_EVENT,
        events_total: Math.round(s.receivedEvents),
        bytes_total: Math.round(s.receivedEvents * BYTES_PER_EVENT),
        errors_total: 0,
        dropped_total: 0,
        queue_depth: null,
        queue_capacity: null,
        backpressure: false,
        batch_size_avg: null,
        p99_ms: 0.4,
      },
      {
        stage: 'parse',
        process: 'ingest',
        eps: parseEps,
        bytes_per_sec: parseEps * BYTES_PER_EVENT,
        events_total: Math.round(s.parsedEvents),
        bytes_total: Math.round(s.parsedEvents * BYTES_PER_EVENT),
        errors_total: Math.round(s.parseFailed),
        dropped_total: 0,
        queue_depth: Math.round(Math.max(0, incoming - parseEps)),
        queue_capacity: STORE_QUEUE_CAPACITY,
        backpressure: incoming > PARSE_CAPACITY_EPS,
        batch_size_avg: 512,
        p99_ms: 1.8,
      },
      {
        stage: 'journal_append',
        process: 'journal',
        eps: parseEps,
        bytes_per_sec: parseEps * BYTES_PER_EVENT,
        events_total: Math.round(s.journalEvents),
        bytes_total: Math.round(s.journalEvents * BYTES_PER_EVENT),
        errors_total: 0,
        dropped_total: 0,
        queue_depth: null,
        queue_capacity: null,
        backpressure: false,
        batch_size_avg: 1024,
        p99_ms: 2.6,
      },
      {
        stage: 'store_insert',
        // 저장 단계는 엔진별로 다른 프로세스가 올린다. 어느 엔진인지는 process로 구분한다
        // (ops-metrics.yaml README §3.3). 지표 이름에 엔진을 넣지 않는다.
        process: 'store-clickhouse',
        eps: storeEps,
        bytes_per_sec: storeEps * BYTES_PER_EVENT,
        events_total: Math.round(s.storedEvents),
        bytes_total: Math.round(s.storedEvents * BYTES_PER_EVENT),
        errors_total: 0,
        dropped_total: 0,
        queue_depth: Math.round(s.storeQueueDepth),
        queue_capacity: STORE_QUEUE_CAPACITY,
        backpressure,
        batch_size_avg: STORE_BATCH_SIZE,
        p99_ms: backpressure ? 240 : 18,
      },
    ];

    const consumers: ConsumerLag[] = [
      {
        stream: 'received',
        consumer: 'store',
        required: true,
        committed_next_offset: Math.round(s.storedEvents),
        head_next_offset: Math.round(s.journalEvents),
        lag_records: s.storeLagRecords,
        lag_seconds: storeEps > 0 ? Number((s.storeLagRecords / storeEps).toFixed(2)) : 0,
        status: 'ok',
      },
      {
        stream: 'received',
        consumer: 'archive',
        required: true,
        committed_next_offset: Math.round(s.journalEvents - s.archiveLagRecords),
        head_next_offset: Math.round(s.journalEvents),
        lag_records: s.archiveLagRecords,
        lag_seconds: storeEps > 0 ? Number((s.archiveLagRecords / storeEps).toFixed(2)) : 0,
        status: 'ok',
      },
    ];

    const resources: ProcessResources[] = [
      {
        process: 'ingest',
        runtime: 'go',
        cpu_percent: Math.min(780, 12 + incoming / 220),
        rss_bytes: 180 * 1024 ** 2 + Math.round(incoming * 900),
        virtual_bytes: Math.round(1.4 * 1024 ** 3),
        off_heap_bytes: null,
        jvm_heap_used_bytes: null,
        jvm_heap_max_bytes: null,
        jvm_gc_pause_p99_ms: null,
        jvm_gc_pause_total_ms: null,
        go_heap_bytes: 96 * 1024 ** 2 + Math.round(incoming * 400),
        go_gc_pause_p99_ms: 0.28,
        threads: 24,
        open_fds: 96,
      },
      {
        process: 'journal',
        runtime: 'go',
        cpu_percent: Math.min(400, 6 + incoming / 480),
        rss_bytes: 210 * 1024 ** 2,
        virtual_bytes: Math.round(2.1 * 1024 ** 3),
        off_heap_bytes: null,
        jvm_heap_used_bytes: null,
        jvm_heap_max_bytes: null,
        jvm_gc_pause_p99_ms: null,
        jvm_gc_pause_total_ms: null,
        go_heap_bytes: 120 * 1024 ** 2,
        go_gc_pause_p99_ms: 0.19,
        threads: 18,
        open_fds: 64,
      },
      {
        process: 'store-clickhouse',
        runtime: 'other',
        cpu_percent: Math.min(1200, 30 + storeEps / 90),
        rss_bytes: 3 * 1024 ** 3 + Math.round(storeEps * 2400),
        virtual_bytes: 12 * 1024 ** 3,
        off_heap_bytes: null,
        jvm_heap_used_bytes: null,
        jvm_heap_max_bytes: null,
        jvm_gc_pause_p99_ms: null,
        jvm_gc_pause_total_ms: null,
        go_heap_bytes: null,
        go_gc_pause_p99_ms: null,
        threads: 112,
        open_fds: 420,
      },
      {
        process: 'server',
        runtime: 'jvm',
        cpu_percent: 8,
        rss_bytes: Math.round(1.6 * 1024 ** 3),
        virtual_bytes: 9 * 1024 ** 3,
        off_heap_bytes: 320 * 1024 ** 2,
        jvm_heap_used_bytes: 640 * 1024 ** 2,
        jvm_heap_max_bytes: 2 * 1024 ** 3,
        jvm_gc_pause_p99_ms: 11.4,
        jvm_gc_pause_total_ms: 2840,
        go_heap_bytes: null,
        go_gc_pause_p99_ms: null,
        threads: 86,
        open_fds: 310,
      },
    ];

    // store-lucene을 안 띄웠으면 그 프로세스의 자원 지표는 존재하지 않는다.
    // 값을 0으로 채우지 않고 항목 자체를 null 값으로 둔다 (규칙 1).
    if (luceneOff) {
      resources.push({
        process: 'store-lucene',
        runtime: 'jvm',
        cpu_percent: null,
        rss_bytes: null,
        virtual_bytes: null,
        off_heap_bytes: null,
        jvm_heap_used_bytes: null,
        jvm_heap_max_bytes: null,
        jvm_gc_pause_p99_ms: null,
        jvm_gc_pause_total_ms: null,
        go_heap_bytes: null,
        go_gc_pause_p99_ms: null,
        threads: null,
        open_fds: null,
      });
    }

    return {
      collected_at: collectedAt,
      window_seconds: SNAPSHOT_WINDOW_SECONDS,
      processes,
      host: {
        cpu_cores: HOST_CPU_CORES,
        cpu_percent: Math.min(100, 6 + incoming / 1800),
        load_avg_1m: Number((0.6 + incoming / 14000).toFixed(2)),
        mem_total_bytes: HOST_MEM_TOTAL_BYTES,
        mem_available_bytes: Math.round(HOST_MEM_TOTAL_BYTES * 0.42),
      },
      ingest: {
        listeners: [...input.listeners],
        by_device_type: DEVICE_TYPE_TABLE.map((entry, at) => ({
          device_type: entry.code,
          label: entry.label,
          events_total: Math.round(s.receivedEvents * DEVICE_TYPE_SHARES[at]!),
          eps: Number((incoming * DEVICE_TYPE_SHARES[at]!).toFixed(1)),
        })),
        by_module: MODULE_TABLE.map((entry, at) => ({
          module_id: entry.code,
          label: entry.label,
          events_total: Math.round(s.receivedEvents * MODULE_SHARES[at]!),
          eps: Number((incoming * MODULE_SHARES[at]!).toFixed(1)),
        })),
        // 분포가 잘렸는지 알려준다. 표의 행 수와 같으면 잘리지 않았다는 뜻이다.
        top_n_limit: Math.max(DEVICE_TYPE_TABLE.length, MODULE_TABLE.length),
        unregistered_devices: 2,
        quarantined_events_total: Math.round(s.quarantined),
        parse_failed_total: Math.round(s.parseFailed),
        parse_partial_total: Math.round(s.parsePartial),
      },
      stages: perIngestInstance(stages, input.ingestInstances),
      journal: {
        streams: [
          {
            stream: 'received',
            head_next_offset: Math.round(s.journalEvents),
            earliest_offset: 0,
            segments: Math.max(1, Math.ceil((s.journalBytesUsed + s.diskUsedBytes) / (256 * 1024 ** 2))),
            segments_deleted_total: s.segmentsDeleted,
            segments_force_deleted_total: 0,
            bytes_used: Math.round(s.journalBytesUsed + s.diskUsedBytes),
          },
        ],
      },
      consumers,
      resources: perIngestInstance(resources, input.ingestInstances),
      io: {
        journal_write_bytes_per_sec: parseEps * BYTES_PER_EVENT,
        journal_write_iops: Math.round(parseEps / 1024),
        journal_fsync_p99_ms: 3.4,
        bytes_per_event: BYTES_PER_EVENT,
        daily_bytes_estimate: Math.round(storeEps * BYTES_PER_EVENT * 86400),
        tmpfs_used_bytes: Math.round(s.journalBytesUsed),
        tmpfs_total_bytes: TMPFS_TOTAL_BYTES,
        tmpfs_used_ratio: Number(Math.min(1, s.journalBytesUsed / TMPFS_TOTAL_BYTES).toFixed(4)),
        spill_active: spillActive,
        spill_events_total: s.spillEvents,
        spill_bytes_total: Math.round(s.spillBytes),
        disk_used_bytes: Math.round(s.diskUsedBytes),
        disk_total_bytes: DISK_TOTAL_BYTES,
        store_write_bytes_per_sec: storeEps * BYTES_PER_EVENT,
        store_disk_used_bytes: Math.round(s.storedEvents * BYTES_PER_EVENT * 0.38),
        store_merges_running: backpressure ? 3 : 1,
        store_merge_bytes: backpressure ? 2 * 1024 ** 3 : 180 * 1024 ** 2,
        retention_delete_active: false,
        retention_deleted_bytes_total: 0,
        // S18: 근실시간 저장소의 새로 고침(1초 주기). 적체 때는 조금 늦는다.
        store_last_refresh_age_seconds: backpressure ? 3.2 : 0.4,
        store_refresh_failures_total: 0,
      },
      latency: {
        recv_to_searchable_p50_ms: backpressure ? 4200 : 820,
        recv_to_searchable_p95_ms: backpressure ? 19800 : 2400,
        parse_p99_ms: 1.8,
        journal_append_p99_ms: 2.6,
        store_insert_p99_ms: backpressure ? 240 : 18,
        // 유실률의 분모를 알 수 없으면 null이다. 목은 생성기 건수를 알 때만 값을 준다.
        event_loss_ratio: incoming > 0 ? 0 : null,
      },
      query: {
        in_flight: 0,
        qps: 0,
        took_p50_ms: null,
        took_p95_ms: null,
        rejected_total: 0,
        // 첫 바이트 뒤에 끊은 응답(S4). 목은 스트리밍 중 실패를 만들지 않으므로 0이다 — 모르는 값(null)과 다르다.
        stream_aborted_total: 0,
        by_engine: [
          {
            engine: 'clickhouse',
            available: true,
            qps: 0,
            took_p50_ms: null,
            took_p95_ms: null,
            stream_aborted_total: 0,
          },
          // 안 띄운 엔진은 available: false다. qps 0과 구분된다.
          {
            engine: 'lucene',
            available: !luceneOff,
            qps: luceneOff ? null : 0,
            took_p50_ms: null,
            took_p95_ms: null,
            stream_aborted_total: luceneOff ? null : 0,
          },
        ],
      },
    };
  }

  private processStatuses(
    nowMs: number,
    overrides: Readonly<Record<string, CollectStatus>>,
    ingestInstances: readonly string[],
  ): ProcessStatus[] {
    const startedAt = new Date(this.state.startedAtMs).toISOString();
    const collectedAt = new Date(nowMs).toISOString();

    const base: { process: string; runtime: 'go' | 'jvm' | 'other'; status: CollectStatus }[] = [
      { process: 'ingest', runtime: 'go', status: 'ok' },
      { process: 'journal', runtime: 'go', status: 'ok' },
      { process: 'store-clickhouse', runtime: 'other', status: 'ok' },
      // 기본 구성은 Lucene을 띄우지 않는다. 수집 실패가 아니라 "구성에 없음"이다.
      { process: 'store-lucene', runtime: 'jvm', status: 'not_configured' },
      { process: 'server', runtime: 'jvm', status: 'ok' },
    ];

    return perIngestInstance(base, ingestInstances).map((entry) => {
      const instance = 'instance' in entry ? (entry.instance as string) : undefined;
      const status =
        (instance === undefined ? undefined : overrides[`${entry.process}/${instance}`]) ??
        overrides[entry.process] ??
        entry.status;
      const collecting = status === 'ok';
      return {
        process: entry.process,
        ...(instance === undefined ? {} : { instance }),
        status,
        runtime: entry.runtime,
        collected_at: collecting ? collectedAt : null,
        age_ms: collecting ? 0 : null,
        started_at: collecting ? startedAt : null,
        last_recovery_ms: collecting ? 1840 : null,
        version: collecting ? '0.0.0-mock' : null,
        scrape_error: collecting ? null : scrapeErrorFor(status, entry.process),
      };
    });
  }
}

function statusOf(processes: readonly ProcessStatus[], name: string): CollectStatus | undefined {
  return processes.find((entry) => entry.process === name)?.status;
}

function scrapeErrorFor(status: CollectStatus, process: string): string {
  switch (status) {
    case 'ok':
      // 호출 측에서 ok를 걸러내므로 여기 오지 않는다. 그래도 분기를 비우지 않는다.
      return '';
    case 'stale':
      return `${process}의 지표가 오래되었다`;
    case 'unreachable':
      return `${process}의 /internal/metrics에 연결하지 못했다`;
    case 'error':
      return `${process}의 응답을 해석할 수 없었다`;
    case 'not_configured':
      return `${process}를 쓰지 않는 구성이다`;
    default: {
      const exhaustive: never = status;
      return String(exhaustive);
    }
  }
}
