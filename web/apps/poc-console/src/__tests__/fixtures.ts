/**
 * 테스트용 응답. **목 서버와 같은 명세를 따른다.**
 *
 * 목 서버의 응답은 `@web/mock-server`의 적합성 테스트가 `spec/openapi/`로 검증한다.
 * 여기서는 화면 동작만 보므로 최소한의 모양만 만든다.
 */
import type {
  ConfigRevisionStatus,
  Device,
  DeviceStatusListResponse,
  DeviceType,
  UnregisteredListResponse,
  ListenerListResponse,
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
        id: 'udp-514',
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
      id: 'udp-514',
      name: 'syslog-udp',
      protocol: 'udp',
      port: 514,
      bind: '0.0.0.0',
      status: 'listening',
      error: null,
      since: '2026-12-01T00:00:00Z',
      counters: {
        id: 'udp-514',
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

// --- 장비 대장 (device-registry.yaml, S5) ---

export const DEVICE_TYPES: readonly DeviceType[] = [
  { code: 1, name: 'NGFW', display_name: '방화벽', origin: 'builtin', retired: false, default_log_type_id: 'xtg-syslog-csv-v1', revision: null },
  { code: 5, name: 'IPS', display_name: '침입방지', origin: 'builtin', retired: false, default_log_type_id: 'aips-leef2-v1', revision: null },
  { code: 7, name: 'SYSTEM', display_name: '시스템', origin: 'builtin', retired: false, default_log_type_id: null, revision: null },
];

/** 장비 하나. 빠진 칸은 기본값(식별 IP만, 유형 기본 로그 유형, 어플라이언스 시간대). */
export function device(patch: Partial<Device> & Pick<Device, 'id' | 'name'>): Device {
  return {
    tenant_id: 0,
    site_id: 0,
    device_type_code: 1,
    device_type_name: 'NGFW',
    ident_mode: 'ip',
    match: {},
    log_type_id: null,
    effective_log_type_id: 'xtg-syslog-csv-v1',
    timezone: null,
    enabled: true,
    tokens: [],
    deleted_at: null,
    created_at: '2026-12-06T00:00:00Z',
    updated_at: '2026-12-06T00:00:00Z',
    revision: 4,
    ...patch,
  };
}

export const DEVICES: readonly Device[] = [
  device({ id: 1, name: 'hq-fw-01', match: { source_ips: ['10.10.0.1', '10.10.0.2'] }, timezone: 'Asia/Seoul' }),
  device({
    id: 4,
    name: 'branch-fw-07',
    ident_mode: 'hostname_first',
    match: { hostnames: ['branch-fw-07'], allowed_sources: ['192.168.0.0/16'] },
  }),
  device({ id: 9, name: 'old-ips', device_type_code: 5, deleted_at: '2026-12-06T10:00:00Z' }),
];

export const UNREGISTERED: UnregisteredListResponse = {
  sources: [
    {
      source_ip: '10.10.0.31',
      hostname: '<img src=x onerror=alert(1)>',
      header_device_id: null,
      listener_id: 'udp-514',
      event_count: 18_204,
      first_seen: '2026-12-06T06:00:00Z',
      last_seen: '2026-12-06T09:41:55Z',
      guessed_device_type_code: null,
    },
  ],
  page: { next_cursor: null, has_more: false },
  counters: { total: 1, limit_per_ingest: 65_536, evicted_total: 0, ingests_reporting: 1, ingests_expected: 1 },
};

export const DEVICE_STATUS: DeviceStatusListResponse = {
  collected_at: '2026-12-06T09:42:00Z',
  stale_after_seconds: 300,
  history_available: true,
  devices: [
    { device_id: 1, name: 'hq-fw-01', device_type_code: 1, state: 'receiving', eps: 1840.5, last_received_at: '2026-12-06T09:41:59Z', last_received_date: '2026-12-06' },
    { device_id: 4, name: 'branch-fw-07', device_type_code: 1, state: 'never', eps: null, last_received_at: null, last_received_date: null },
    { device_id: 6, name: 'dc-ddos-01', device_type_code: 4, state: 'stale', eps: 0, last_received_at: null, last_received_date: '2026-12-05' },
  ],
  page: { next_cursor: null, has_more: false },
};

export const REVISION: ConfigRevisionStatus = {
  server_revision: 12,
  content_schema_version: 3,
  updated_at: '2026-12-06T09:40:00Z',
  ingests: [
    {
      process: 'ingest',
      state: 'failed',
      applied_revision: 11,
      source: 'server',
      last_attempted_revision: 12,
      last_error: 'log_types[0]: 매핑 컴파일 실패',
      last_report_at: '2026-12-06T09:41:00Z',
      last_poll_at: '2026-12-06T09:41:30Z',
    },
  ],
};
