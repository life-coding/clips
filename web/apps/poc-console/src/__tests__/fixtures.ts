/**
 * 테스트용 응답. **목 서버와 같은 명세를 따른다.**
 *
 * 목 서버의 응답은 `@web/mock-server`의 적합성 테스트가 `spec/openapi/`로 검증한다.
 * 여기서는 화면 동작만 보므로 최소한의 모양만 만든다.
 */
import type {
  ListenerListResponse,
  LoadgenState,
  PipelineSnapshot,
  SearchResponse,
  StatsResponse,
} from '@web/api-client';

export const SNAPSHOT: PipelineSnapshot = {
  collected_at: '2026-12-01T00:00:00Z',
  window_seconds: 1,
  processes: [
    { process: 'ingest', status: 'ok', runtime: 'go' },
    { process: 'journal', status: 'ok', runtime: 'go' },
    { process: 'store-clickhouse', status: 'ok', runtime: 'other' },
    // 안 띄운 엔진. 수집 실패가 아니라 "구성에 없음"이다.
    {
      process: 'store-lucene',
      status: 'not_configured',
      runtime: 'jvm',
      scrape_error: 'store-lucene를 쓰지 않는 구성이다',
    },
  ],
  stages: [
    { stage: 'recv', process: 'ingest', eps: 20000, bytes_per_sec: 8_400_000 },
    { stage: 'parse', process: 'ingest', eps: 20000 },
    { stage: 'journal_append', process: 'journal', eps: 20000 },
    {
      stage: 'store_insert',
      process: 'store-clickhouse',
      eps: 20000,
      queue_depth: 0,
      queue_capacity: 1_000_000,
      backpressure: false,
      batch_size_avg: 8192,
    },
  ],
  consumers: [
    { stream: 'received', consumer: 'store', lag_records: 0, lag_seconds: 0, status: 'ok' },
  ],
  resources: [
    {
      process: 'ingest',
      runtime: 'go',
      rss_bytes: 200_000_000,
      // Go 프로세스에 JVM heap은 "해당 없음"이다. 수집 실패가 아니다.
      jvm_heap_used_bytes: null,
      go_heap_bytes: 100_000_000,
    },
  ],
  ingest: {
    listeners: [
      {
        id: 'l-udp-514-1',
        protocol: 'udp',
        port: 514,
        eps: 14000,
        received_events_total: 140_000,
        received_bytes_total: 58_800_000,
        udp_dropped_total: 11,
        // UDP에 연결 수는 해당 없음이다.
        connections: null,
      },
      {
        id: 'l-tcp-601-2',
        protocol: 'tcp',
        port: 601,
        eps: 6000,
        received_events_total: 60_000,
        received_bytes_total: 25_200_000,
        udp_dropped_total: null,
        connections: 24,
      },
    ],
    by_device_type: [{ device_type: 1, label: 'NGFW', events_total: 90_000, eps: 9000 }],
    by_module: [{ module_id: 101, label: 'traffic', events_total: 80_000, eps: 8000 }],
    top_n_limit: 5,
    unregistered_devices: 2,
    quarantined_events_total: 17,
    parse_failed_total: 4,
    parse_partial_total: 31,
  },
  io: {
    journal_write_bytes_per_sec: 8_400_000,
    journal_write_iops: 20,
    tmpfs_used_bytes: 1_000_000_000,
    tmpfs_total_bytes: 8_589_934_592,
    tmpfs_used_ratio: 0.116,
    spill_active: false,
    store_merges_running: 1,
    // 모르는 값은 null이다.
    bytes_per_event: 420,
    retention_delete_active: false,
  },
  latency: {
    recv_to_searchable_p50_ms: 820,
    recv_to_searchable_p95_ms: 2400,
    event_loss_ratio: 0,
  },
  journal: {
    streams: [
      {
        stream: 'received',
        head_next_offset: 200_000,
        earliest_offset: 0,
        segments: 3,
        segments_deleted_total: 0,
        segments_force_deleted_total: 0,
        bytes_used: 84_000_000,
      },
    ],
  },
};

/** 역압이 걸린 스냅샷. 단계도가 막힌 단계를 표시하는지 본다. */
export const BLOCKED_SNAPSHOT: PipelineSnapshot = {
  ...SNAPSHOT,
  collected_at: '2026-12-01T00:00:05Z',
  stages: (SNAPSHOT.stages ?? []).map((stage) =>
    stage.stage === 'store_insert'
      ? { ...stage, eps: 60000, queue_depth: 400_000, backpressure: true }
      : { ...stage, eps: 110_000 },
  ),
  consumers: [
    {
      stream: 'received',
      consumer: 'store',
      lag_records: 400_000,
      lag_seconds: 6.7,
      status: 'ok',
    },
  ],
};

export const SEARCH_RESPONSE: SearchResponse = {
  meta: {
    engine: 'clickhouse',
    engine_default_used: false,
    took_ms: 12,
    scanned_rows: 125_000,
    returned_rows: 2,
    truncated: false,
    limit_applied: 100,
  },
  rows: [
    {
      fields: {
        event_time: '2026-11-30T23:59:00Z',
        action: 'deny',
        src_ip: '203.0.113.45',
        dst_port: 445,
        // 적대적 값. 화면이 HTML로 해석하면 안 된다.
        signature: '<img src=x onerror=alert(1)>',
        url: 'javascript:alert(document.cookie)',
      },
      raw: null,
    },
    {
      fields: {
        event_time: '2026-11-30T23:58:00Z',
        action: 'allow',
        src_ip: '198.51.100.7',
        dst_port: 443,
        // null은 "값이 없다"다.
        signature: null,
      },
      raw: null,
    },
  ],
  page: { has_more: true, next_cursor: 'Y3Vyc29yLTE' },
};

/** Lucene 응답. `scanned_rows`를 모른다. */
export const LUCENE_SEARCH_RESPONSE: SearchResponse = {
  ...SEARCH_RESPONSE,
  meta: {
    ...SEARCH_RESPONSE.meta,
    engine: 'lucene',
    took_ms: 5,
    scanned_rows: null,
  },
};

export const STATS_RESPONSE: StatsResponse = {
  meta: {
    engine: 'clickhouse',
    engine_default_used: false,
    took_ms: 31,
    scanned_rows: 900_000,
    returned_rows: 3,
    truncated: false,
    from_rollup: true,
    rollup_interval: '1h',
  },
  result: {
    columns: [
      { name: 'src_ip', role: 'dimension' },
      { name: 'events', role: 'metric' },
    ],
    rows: [
      ['203.0.113.45', 1200],
      ['198.51.100.7', 900],
      ['192.0.2.9', 140],
    ],
  },
};

export const LISTENERS: ListenerListResponse = {
  collected_at: '2026-12-01T00:00:00Z',
  status: 'ok',
  listeners: [
    {
      id: 'l-udp-514-1',
      name: 'syslog-udp',
      protocol: 'udp',
      port: 514,
      bind: '0.0.0.0',
      status: 'listening',
      error: null,
      since: '2026-12-01T00:00:00Z',
      counters: {
        id: 'l-udp-514-1',
        protocol: 'udp',
        port: 514,
        received_events_total: 140_000,
        eps: 14000,
        udp_dropped_total: 11,
        connections: null,
      },
    },
  ],
};

export const LOADGEN_STOPPED: LoadgenState = { state: 'stopped' };

export const LOADGEN_RUNNING: LoadgenState = {
  state: 'running',
  target_eps: 20_000,
  actual_eps: 19_200,
  modules: [{ module_id: 101, weight: 3 }],
  target: { protocol: 'udp', host: '127.0.0.1', port: 514 },
  generated_events_total: 192_000,
  generated_bytes_total: 80_640_000,
  send_errors_total: 0,
  started_at: '2026-12-01T00:00:00Z',
  elapsed_seconds: 10,
  duration_seconds: 60,
  error: null,
};
