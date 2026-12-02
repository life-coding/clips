/**
 * 화면 1. 모니터링 (`/monitor`) — J1 산출물 §화면 1.
 *
 * 1초 주기 SSE로 `PipelineSnapshot`을 받아 보여준다. 두 규칙이 이 화면의 뼈대다:
 *
 * 1. **단계도가 핵심이다.** 어느 단계에서 막히는지가 한눈에 보여야 한다.
 * 2. **지표가 끊기면 "데이터 없음"을 명확히 보여준다.** 마지막 값을 계속 그리지 않는다
 *    (ops-metrics.yaml §지표 수집 상태).
 *
 * "최근 5분" 추이는 **클라이언트가 누적**한 것이고 새로고침하면 사라진다 (미결정 O2).
 * 화면에 그 사실을 적어 둔다.
 */
import {
  COLLECT_STATUS_LABELS,
  HISTORY_WINDOW_SECONDS,
  NO_DATA,
  STAGE_LABELS,
  STREAM_STATE_LABELS,
  brokenProcesses,
  focusInstance,
  formatBytes,
  formatBytesPerSec,
  formatFlag,
  formatMillis,
  formatNumber,
  formatRatio,
  formatTimestamp,
  hasAnyValue,
  isCollecting,
  isKnown,
  multiInstanceNames,
  processId,
  toSeriesData,
  type History,
  type PipelineSnapshot,
} from '@web/api-client';
import {
  Card,
  DataTable,
  EmptyState,
  LineChart,
  PipelineFlow,
  ProblemView,
  StatTile,
  StatusBadge,
  type StatusTone,
  type TableRow,
} from '@web/design-system';
import { useState } from 'react';
import { HISTORY_SERIES, usePipelineStream } from '../hooks/usePipelineStream.ts';

/** tmpfs 사용률 경고선. spec/journal/segment-format.md §2.1의 spill 임계치와 같다. */
const TMPFS_WARN_RATIO = 0.7;

export function MonitorPage() {
  const [picked, setPicked] = useState<string | null>(null);
  const [instances, setInstances] = useState<readonly string[]>([]);
  // 고른 값이 사라졌으면(그 프로세스를 내렸으면) 첫 번째로 돌아간다.
  const instance = picked !== null && instances.includes(picked) ? picked : (instances[0] ?? null);
  const { snapshot: full, state, history, since, error } = usePipelineStream(instance);
  const live = full !== null;

  // 같은 역할을 둘 이상 띄운 구성(ingest-go와 ingest-java, S4)이면 하나를 골라 그 행만 그린다.
  // 단계도는 단계마다 한 칸이라 두 ingest를 겹쳐 그릴 수 없고, 합산은 명세가 금한다(S4 규칙 4).
  // 끊긴 동안(full === null)은 목록을 유지한다. 비우면 다시 붙을 때 추이가 지워진다.
  const names = full === null ? instances : multiInstanceNames(full);
  if (JSON.stringify(names) !== JSON.stringify(instances)) setInstances(names);
  const snapshot = full === null ? null : focusInstance(full, instance);

  return (
    <>
      <StreamStatus state={state} since={since} snapshot={full} />
      {instances.length > 0 && (
        <Card
          title="인스턴스"
          hint="같은 역할의 프로세스가 둘 이상 떠 있다. 아래 단계도·표·추이는 고른 instance의 값이다(합산하지 않는다). 바꾸면 추이를 새로 쌓는다."
        >
          <label className="ds-row" style={{ gap: 'var(--space-2)' }}>
            instance
            <select value={instance ?? ''} onChange={(event) => setPicked(event.target.value)}>
              {instances.map((name) => (
                <option key={name} value={name}>
                  {name}
                </option>
              ))}
            </select>
          </label>
        </Card>
      )}
      {isKnown(error) && <ProblemView error={error} />}

      <Card
        title="실시간 처리 흐름"
        hint="수신 → 파싱 → Journal → 저장. 역압이 걸린 단계와 소비자 적체를 함께 표시한다. 지표 원천이 끊긴 단계는 점선이다."
      >
        <PipelineFlow snapshot={snapshot} />
      </Card>

      <RateSection snapshot={snapshot} history={history} />
      <IngestSection snapshot={snapshot} />
      <MemorySection snapshot={snapshot} history={history} />
      <IoSection snapshot={snapshot} history={history} />
      <LatencySection snapshot={snapshot} />
      {!live && (
        <EmptyState
          title="지표가 들어오지 않는다"
          detail={`${STREAM_STATE_LABELS[state]} — 마지막으로 받은 값을 계속 그리지 않기 위해 모든 수치를 비웠다.`}
        />
      )}
    </>
  );
}

function StreamStatus({
  state,
  since,
  snapshot,
}: {
  readonly state: ReturnType<typeof usePipelineStream>['state'];
  readonly since: number | null;
  readonly snapshot: PipelineSnapshot | null;
}) {
  const tone: StatusTone = state === 'live' ? 'good' : state === 'connecting' ? 'warning' : 'critical';
  const broken = brokenProcesses(snapshot);

  return (
    <Card
      title="수집 상태"
      hint="프로세스별 수집 상태를 먼저 본다. ok가 아닌 프로세스가 원천인 지표는 값이 없다(0이 아니다)."
      actions={<StatusBadge tone={tone} label={STREAM_STATE_LABELS[state]} />}
    >
      <div className="ds-row" style={{ gap: 'var(--space-2)' }}>
        {(snapshot?.processes ?? []).map((process) => (
          <StatusBadge
            key={`${process.process}/${process.instance ?? ''}`}
            tone={
              isCollecting(process.status)
                ? 'good'
                : process.status === 'not_configured'
                  ? 'neutral'
                  : 'critical'
            }
            label={`${processId(process) ?? process.process}: ${COLLECT_STATUS_LABELS[process.status]}`}
            title={process.scrape_error ?? undefined}
          />
        ))}
        {snapshot === null && <StatusBadge tone="critical" label="프로세스 목록 없음" />}
      </div>
      {broken.length > 0 && (
        <p className="ds-card__hint" style={{ marginTop: 'var(--space-2)', marginBottom: 0 }}>
          {broken
            .map((p) => `${processId(p) ?? p.process}(${COLLECT_STATUS_LABELS[p.status]})`)
            .join(', ')}
          의 지표는 비어 있다.
        </p>
      )}
      <p className="ds-card__hint" style={{ marginTop: 'var(--space-2)', marginBottom: 0 }}>
        스냅샷 시각 {formatTimestamp(snapshot?.collected_at)} · 창{' '}
        {snapshot?.window_seconds ?? NO_DATA}초 · 이력 시작{' '}
        {since === null ? NO_DATA : formatTimestamp(new Date(since).toISOString())}
      </p>
    </Card>
  );
}

/** 추이 차트 하나. 이력에 값이 없으면 차트 대신 빈 상태를 그린다. */
function Trend({
  history,
  series,
  labels,
  formatValue,
}: {
  readonly history: History;
  readonly series: readonly string[];
  readonly labels: readonly string[];
  readonly formatValue: (value: number) => string;
}) {
  if (!hasAnyValue(history, series)) {
    return (
      <EmptyState
        title="추이 없음"
        detail={`아직 쌓인 값이 없다. 최근 ${HISTORY_WINDOW_SECONDS / 60}분 추이는 이 화면이 열려 있는 동안만 모인다.`}
      />
    );
  }
  const [x = [], ...rows] = toSeriesData(history, series);
  return (
    <LineChart
      x={x as readonly number[]}
      series={rows.map((values, at) => ({ label: labels[at] ?? series[at] ?? '', values }))}
      formatValue={formatValue}
    />
  );
}

function RateSection({
  snapshot,
  history,
}: {
  readonly snapshot: PipelineSnapshot | null;
  readonly history: History;
}) {
  const stage = (name: 'recv' | 'parse' | 'journal_append' | 'store_insert') =>
    snapshot?.stages?.find((entry) => entry.stage === name);

  return (
    <Card
      title="수신·쓰기 속도"
      hint={`현재값과 최근 ${HISTORY_WINDOW_SECONDS / 60}분 추이. 추이는 이 화면이 모은 것이고 새로고침하면 사라진다 (서버 이력 조회 없음 — 미결정 O2).`}
    >
      <div
        className="ds-grid"
        style={{ gridTemplateColumns: 'repeat(auto-fit, minmax(170px, 1fr))' }}
      >
        <StatTile label="수신 EPS" value={formatNumber(stage('recv')?.eps)} />
        <StatTile label="파싱 EPS" value={formatNumber(stage('parse')?.eps)} />
        <StatTile label="Journal append EPS" value={formatNumber(stage('journal_append')?.eps)} />
        <StatTile
          label="Journal append MB/s"
          value={formatBytesPerSec(snapshot?.io?.journal_write_bytes_per_sec)}
        />
        <StatTile label="저장 insert EPS" value={formatNumber(stage('store_insert')?.eps)} />
        <StatTile
          label="저장 배치 크기"
          value={formatNumber(stage('store_insert')?.batch_size_avg)}
        />
      </div>
      <div style={{ marginTop: 'var(--space-4)' }}>
        <Trend
          history={history}
          series={[
            HISTORY_SERIES.recvEps,
            HISTORY_SERIES.parseEps,
            HISTORY_SERIES.journalEps,
            HISTORY_SERIES.storeEps,
          ]}
          labels={[
            STAGE_LABELS.recv,
            STAGE_LABELS.parse,
            STAGE_LABELS.journal_append,
            STAGE_LABELS.store_insert,
          ]}
          formatValue={(value) => formatNumber(value)}
        />
      </div>
    </Card>
  );
}

function IngestSection({ snapshot }: { readonly snapshot: PipelineSnapshot | null }) {
  const ingest = snapshot?.ingest;
  const listenerRows: readonly TableRow[] = (ingest?.listeners ?? []).map((listener) => ({
    key: `${processId(listener) ?? ''}/${listener.id}`,
    values: {
      id: listener.id,
      process: processId(listener),
      protocol: listener.protocol ?? null,
      port: listener.port ?? null,
      eps: formatNumber(listener.eps),
      bytes_per_sec: formatBytesPerSec(listener.bytes_per_sec),
      received_events_total: formatNumber(listener.received_events_total),
      received_bytes_total: formatBytes(listener.received_bytes_total),
      // UDP가 아닌 리스너는 "해당 없음"이라 null이다. 0으로 보여주면 거짓이다.
      udp_dropped_total:
        listener.udp_dropped_total == null ? null : formatNumber(listener.udp_dropped_total),
      connections: listener.connections == null ? null : formatNumber(listener.connections),
    },
  }));

  const topN = ingest?.top_n_limit ?? null;

  return (
    <Card
      title="로그 수신 정보"
      hint={
        topN === null
          ? '리스너별 수신량과 장비·모듈 분포.'
          : `리스너별 수신량과 장비·모듈 분포 (상위 ${topN}개만 — 분포가 잘렸을 수 있다).`
      }
    >
      <div
        className="ds-grid"
        style={{ gridTemplateColumns: 'repeat(auto-fit, minmax(170px, 1fr))' }}
      >
        <StatTile
          label="미등록 장비"
          value={formatNumber(ingest?.unregistered_devices)}
          hint="출발지 IP 기준 서로 다른 개수"
        />
        <StatTile
          label="격리 건수(누적)"
          value={formatNumber(ingest?.quarantined_events_total)}
          hint="미등록 장비라서 격리 큐로 보낸 건수"
        />
        <StatTile label="파싱 실패(누적)" value={formatNumber(ingest?.parse_failed_total)} />
        <StatTile label="일부만 매핑(누적)" value={formatNumber(ingest?.parse_partial_total)} />
      </div>

      <h3 style={{ fontSize: 12, marginTop: 'var(--space-4)', marginBottom: 'var(--space-2)' }}>
        리스너별
      </h3>
      <DataTable
        columns={[
          { key: 'id', label: '리스너' },
          { key: 'process', label: '프로세스' },
          { key: 'protocol', label: '프로토콜' },
          { key: 'port', label: '포트', numeric: true },
          { key: 'eps', label: 'EPS', numeric: true },
          { key: 'bytes_per_sec', label: '바이트/s', numeric: true },
          { key: 'received_events_total', label: '수신 건수', numeric: true },
          { key: 'received_bytes_total', label: '수신 바이트', numeric: true },
          { key: 'udp_dropped_total', label: 'UDP drop', numeric: true },
          { key: 'connections', label: '연결 수', numeric: true },
        ]}
        rows={listenerRows}
        empty={<EmptyState title="리스너 지표 없음" detail="ingest 프로세스의 수집 상태를 확인한다." />}
      />

      <div
        className="ds-grid"
        style={{
          gridTemplateColumns: 'repeat(auto-fit, minmax(280px, 1fr))',
          marginTop: 'var(--space-4)',
        }}
      >
        <div>
          <h3 style={{ fontSize: 12, marginBottom: 'var(--space-2)' }}>장비 종류별 Top-N</h3>
          <DataTable
            columns={[
              { key: 'label', label: '장비 종류' },
              { key: 'device_type', label: '코드', numeric: true },
              { key: 'eps', label: 'EPS', numeric: true },
              { key: 'events_total', label: '누적', numeric: true },
            ]}
            rows={(ingest?.by_device_type ?? []).map((entry) => ({
              key: String(entry.device_type),
              values: {
                // 코드값 사전이 없으면 라벨이 null이다. 코드만 보여준다.
                label: entry.label,
                device_type: entry.device_type,
                eps: formatNumber(entry.eps),
                events_total: formatNumber(entry.events_total),
              },
            }))}
            empty={<EmptyState title="분포 없음" />}
          />
        </div>
        <div>
          <h3 style={{ fontSize: 12, marginBottom: 'var(--space-2)' }}>모듈별 Top-N</h3>
          <DataTable
            columns={[
              { key: 'label', label: '모듈' },
              { key: 'module_id', label: '코드', numeric: true },
              { key: 'eps', label: 'EPS', numeric: true },
              { key: 'events_total', label: '누적', numeric: true },
            ]}
            rows={(ingest?.by_module ?? []).map((entry) => ({
              key: String(entry.module_id),
              values: {
                label: entry.label,
                module_id: entry.module_id,
                eps: formatNumber(entry.eps),
                events_total: formatNumber(entry.events_total),
              },
            }))}
            empty={<EmptyState title="분포 없음" />}
          />
        </div>
      </div>
    </Card>
  );
}

function MemorySection({
  snapshot,
  history,
}: {
  readonly snapshot: PipelineSnapshot | null;
  readonly history: History;
}) {
  const rows: readonly TableRow[] = (snapshot?.resources ?? []).map((resource) => ({
    key: `${resource.process}/${resource.instance ?? ''}`,
    values: {
      process: processId(resource) ?? resource.process,
      runtime: resource.runtime ?? null,
      cpu_percent: resource.cpu_percent == null ? null : `${formatNumber(resource.cpu_percent)}%`,
      rss_bytes: resource.rss_bytes == null ? null : formatBytes(resource.rss_bytes),
      // JVM 전용 값은 runtime이 jvm이 아니면 "해당 없음"이다. 수집 실패와 다르다.
      jvm_heap:
        resource.jvm_heap_used_bytes == null
          ? null
          : `${formatBytes(resource.jvm_heap_used_bytes)} / ${formatBytes(resource.jvm_heap_max_bytes)}`,
      jvm_gc_pause_p99_ms:
        resource.jvm_gc_pause_p99_ms == null ? null : formatMillis(resource.jvm_gc_pause_p99_ms),
      off_heap_bytes: resource.off_heap_bytes == null ? null : formatBytes(resource.off_heap_bytes),
      go_heap_bytes: resource.go_heap_bytes == null ? null : formatBytes(resource.go_heap_bytes),
      threads: resource.threads == null ? null : formatNumber(resource.threads),
    },
  }));

  return (
    <Card
      title="메모리"
      hint="프로세스별 RSS와 런타임별 지표. JVM 값은 runtime이 jvm일 때만 의미가 있고, 그 밖에는 '해당 없음'이라 비어 있다."
    >
      <DataTable
        columns={[
          { key: 'process', label: '프로세스' },
          { key: 'runtime', label: '런타임' },
          { key: 'cpu_percent', label: 'CPU', numeric: true },
          { key: 'rss_bytes', label: 'RSS', numeric: true },
          { key: 'jvm_heap', label: 'Java heap(사용/최대)', numeric: true },
          { key: 'jvm_gc_pause_p99_ms', label: 'GC 멈춤 p99', numeric: true },
          { key: 'off_heap_bytes', label: 'off-heap', numeric: true },
          { key: 'go_heap_bytes', label: 'Go heap', numeric: true },
          { key: 'threads', label: '스레드', numeric: true },
        ]}
        rows={rows}
        empty={<EmptyState title="자원 지표 없음" />}
      />
      <div style={{ marginTop: 'var(--space-4)' }}>
        <Trend
          history={history}
          series={[
            HISTORY_SERIES.ingestRss,
            HISTORY_SERIES.journalRss,
            HISTORY_SERIES.storeRss,
            HISTORY_SERIES.heapUsed,
          ]}
          labels={['ingest RSS', 'journal RSS', 'store RSS', 'server heap']}
          formatValue={(value) => formatBytes(value, 0)}
        />
      </div>
    </Card>
  );
}

function IoSection({
  snapshot,
  history,
}: {
  readonly snapshot: PipelineSnapshot | null;
  readonly history: History;
}) {
  const io = snapshot?.io;
  const spill = io?.spill_active ?? null;
  const ratio = io?.tmpfs_used_ratio ?? null;

  return (
    <Card
      title="IO"
      hint="Journal 쓰기량, tmpfs 사용률과 spill 발생 여부, 디스크 사용량, 저장소 병합 상태."
      actions={
        spill === null ? (
          <StatusBadge tone="neutral" label="spill 상태 모름" />
        ) : spill ? (
          <StatusBadge tone="critical" label="spill 발생 중" title="tmpfs 상한을 넘어 디스크로 옮기고 있다" />
        ) : (
          <StatusBadge tone="good" label="spill 없음" />
        )
      }
    >
      <div
        className="ds-grid"
        style={{ gridTemplateColumns: 'repeat(auto-fit, minmax(170px, 1fr))' }}
      >
        <StatTile label="Journal 쓰기" value={formatBytesPerSec(io?.journal_write_bytes_per_sec)} />
        <StatTile label="Journal IOPS" value={formatNumber(io?.journal_write_iops)} />
        <StatTile label="fsync p99" value={formatMillis(io?.journal_fsync_p99_ms)} />
        <StatTile
          label="tmpfs 사용률"
          value={formatRatio(ratio)}
          hint={
            ratio !== null && ratio >= TMPFS_WARN_RATIO
              ? `임계치 ${Math.round(TMPFS_WARN_RATIO * 100)}% 초과`
              : `${formatBytes(io?.tmpfs_used_bytes)} / ${formatBytes(io?.tmpfs_total_bytes)}`
          }
        />
        <StatTile
          label="spill 누적"
          value={formatNumber(io?.spill_events_total)}
          hint={`${formatBytes(io?.spill_bytes_total)} 옮김`}
        />
        <StatTile
          label="Journal 디스크"
          value={formatBytes(io?.disk_used_bytes)}
          hint={`전체 ${formatBytes(io?.disk_total_bytes)}`}
        />
        <StatTile label="저장소 쓰기" value={formatBytesPerSec(io?.store_write_bytes_per_sec)} />
        <StatTile label="저장소 디스크" value={formatBytes(io?.store_disk_used_bytes)} />
        <StatTile
          label="병합 진행"
          value={formatNumber(io?.store_merges_running)}
          hint={`${formatBytes(io?.store_merge_bytes)} 처리 중`}
        />
        <StatTile label="이벤트당 바이트" value={formatBytes(io?.bytes_per_event)} />
        <StatTile label="일 사용량 예상" value={formatBytes(io?.daily_bytes_estimate)} />
        <StatTile
          label="보관 삭제 중"
          value={formatFlag(io?.retention_delete_active)}
          hint={`누적 ${formatBytes(io?.retention_deleted_bytes_total)} 삭제`}
        />
      </div>
      <div style={{ marginTop: 'var(--space-4)' }}>
        <Trend
          history={history}
          series={[HISTORY_SERIES.journalBytesPerSec, HISTORY_SERIES.storeBytesPerSec]}
          labels={['Journal 쓰기', '저장소 쓰기']}
          formatValue={(value) => formatBytes(value, 0)}
        />
      </div>
    </Card>
  );
}

function LatencySection({ snapshot }: { readonly snapshot: PipelineSnapshot | null }) {
  const latency = snapshot?.latency;
  const journal = snapshot?.journal?.streams ?? [];

  return (
    <Card
      title="지연과 Journal 스트림"
      hint="수신부터 검색 가능까지의 지연, 단계별 처리 지연 p99, 스트림별 세그먼트 상태."
    >
      <div
        className="ds-grid"
        style={{ gridTemplateColumns: 'repeat(auto-fit, minmax(170px, 1fr))' }}
      >
        <StatTile
          label="수신→검색가능 p50"
          value={formatMillis(latency?.recv_to_searchable_p50_ms)}
        />
        <StatTile
          label="수신→검색가능 p95"
          value={formatMillis(latency?.recv_to_searchable_p95_ms)}
        />
        <StatTile label="파싱 p99" value={formatMillis(latency?.parse_p99_ms)} />
        <StatTile label="Journal append p99" value={formatMillis(latency?.journal_append_p99_ms)} />
        <StatTile label="저장 insert p99" value={formatMillis(latency?.store_insert_p99_ms)} />
        <StatTile
          label="유실률"
          value={formatRatio(latency?.event_loss_ratio)}
          hint="원천을 알 수 없으면 비어 있다"
        />
      </div>
      <div style={{ marginTop: 'var(--space-4)' }}>
        <DataTable
          columns={[
            { key: 'stream', label: '스트림' },
            { key: 'head_next_offset', label: 'head offset', numeric: true },
            { key: 'earliest_offset', label: '최초 offset', numeric: true },
            { key: 'segments', label: '세그먼트', numeric: true },
            { key: 'segments_deleted_total', label: '삭제(누적)', numeric: true },
            { key: 'segments_force_deleted_total', label: '강제 삭제(누적)', numeric: true },
            { key: 'bytes_used', label: '사용 바이트', numeric: true },
          ]}
          rows={journal.map((stream) => ({
            key: stream.stream,
            values: {
              stream: stream.stream,
              head_next_offset: formatNumber(stream.head_next_offset),
              earliest_offset: formatNumber(stream.earliest_offset),
              segments: formatNumber(stream.segments),
              segments_deleted_total: formatNumber(stream.segments_deleted_total),
              // 0이 아니면 유실이 있었다는 뜻이다 (spec/journal/streams.md §3.2).
              segments_force_deleted_total: formatNumber(stream.segments_force_deleted_total),
              bytes_used: formatBytes(stream.bytes_used),
            },
          }))}
          empty={<EmptyState title="Journal 지표 없음" />}
        />
      </div>
    </Card>
  );
}
