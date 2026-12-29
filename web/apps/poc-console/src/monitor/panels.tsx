/**
 * 실시간 지표 화면(System › 수신 상태, Monitor › 시스템 상태)이 함께 쓰는 패널 (J10에서 옛 모니터링 화면에서 옮겼다).
 * 패널 머리줄 문법은 J4·J8을 따른다. 색은 상태와 이상 신호에만 쓴다.
 */
import {
  COLLECT_STATUS_LABELS,
  formatBytes,
  formatMillis,
  formatNumber,
  formatTimestamp,
  isCollecting,
  processId,
  type PipelineSnapshot,
  type ProcessStatus,
} from '@web/api-client';
import { Card, DataTable, EmptyState, StatusBadge, useTableColumns, type StatusTone, type TableColumn, type TableRow } from '@web/design-system';
import type { ReactNode } from 'react';
import type { Signal } from './signals.ts';

const SIGNAL_TONE_LABELS: Record<Signal['tone'], string> = {
  critical: '장애',
  serious: '심각',
  warning: '주의',
};

/** 이상 신호 목록(나쁜 순). `allClear`는 신호가 없을 때의 한 줄, `children`은 목록 아래 덧붙임. */
export function SignalsCard({
  title,
  signals,
  allClear,
  span = 4,
  spanMd,
  children,
}: {
  readonly title: string;
  readonly signals: readonly Signal[];
  readonly allClear: string;
  readonly span?: 4 | 5 | 6 | 12;
  /** 1600px 아래 칸 수. 옆 패널이 그 폭에서 12칸이 되면 이것도 12로 준다 — 반쪽 외톨이가 남지 않게(J8 규칙 4). */
  readonly spanMd?: 4 | 5 | 6 | 7 | 8 | 12;
  readonly children?: ReactNode;
}) {
  return (
    <Card
      span={span}
      spanMd={spanMd ?? (span === 12 ? 12 : 5)}
      title={title}
      meta="심각한 순"
      actions={
        <StatusBadge
          tone={signals.length === 0 ? 'good' : (signals[0]?.tone ?? 'good')}
          label={signals.length === 0 ? '이상 없음' : `${signals.length}건`}
        />
      }
    >
      {signals.length === 0 ? (
        <p className="mon-allclear">{allClear}</p>
      ) : (
        <ol className="mon-signals">
          {signals.map((signal) => (
            <li key={signal.key} className={`mon-signal mon-signal--${signal.tone}`}>
              <StatusBadge tone={signal.tone} label={SIGNAL_TONE_LABELS[signal.tone]} />
              <span className="mon-signal__title">{signal.title}</span>
              <span className="mon-signal__detail">{signal.detail}</span>
            </li>
          ))}
        </ol>
      )}
      {children}
    </Card>
  );
}

export function processTone(process: ProcessStatus): StatusTone {
  if (isCollecting(process.status)) return 'good';
  return process.status === 'not_configured' ? 'neutral' : 'critical';
}

export function ProcessBadge({ process }: { readonly process: ProcessStatus }) {
  return (
    <StatusBadge
      tone={processTone(process)}
      label={`${processId(process) ?? process.process}: ${COLLECT_STATUS_LABELS[process.status]}`}
      title={process.scrape_error ?? undefined}
    />
  );
}

/**
 * 지표 표는 행이 몇 개뿐이다(스트림·소비자·프로세스) — 열 거르기·묶기는 뜻이 없어 끈다. 숫자 칸은 읽기 좋은 글(1,234 · 12 MB)로 그리고
 * 정렬은 원래 수(`sortBy`)로 한다.
 */
const METRIC_TABLE = { filterable: false } as const;

const STREAM_COLUMNS: readonly TableColumn[] = [
  { key: 'stream', label: '스트림' },
  { key: 'head_next_offset', label: 'head', numeric: true, sortBy: 'head_next_offset_n' },
  // 최초 오프셋은 head와 함께 봐야 뜻이 있다 — 기본으로 숨긴다(여섯 안팎).
  { key: 'earliest_offset', label: '최초', numeric: true, sortBy: 'earliest_offset_n', defaultHidden: true },
  { key: 'segments', label: '세그먼트', numeric: true, sortBy: 'segments_n' },
  { key: 'segments_deleted_total', label: '삭제', numeric: true, sortBy: 'segments_deleted_total_n' },
  { key: 'segments_force_deleted_total', label: '강제 삭제', numeric: true, sortBy: 'segments_force_deleted_total_n' },
  { key: 'bytes_used', label: '사용', numeric: true, sortBy: 'bytes_used_n' },
];

/** Journal 스트림 표. 강제 삭제가 0이 아니면 소비자가 읽기 전에 세그먼트가 지워진 것이다(유실, spec/journal/streams.md §3.2). */
export function JournalStreamsTable({ snapshot }: { readonly snapshot: PipelineSnapshot | null }) {
  const cols = useTableColumns('journal-streams', STREAM_COLUMNS, METRIC_TABLE);
  const streams = snapshot?.journal?.streams ?? [];
  return (
    <DataTable
      label="Journal 스트림"
      columns={cols.columns}
      sort={cols.sort}
      onSortChange={cols.onSortChange}
      onReorder={cols.onReorder}
      control={cols.control}
      rows={streams.map((stream) => ({
        key: stream.stream,
        values: {
          stream: stream.stream,
          head_next_offset: formatNumber(stream.head_next_offset),
          head_next_offset_n: stream.head_next_offset,
          earliest_offset: formatNumber(stream.earliest_offset),
          earliest_offset_n: stream.earliest_offset,
          segments: formatNumber(stream.segments),
          segments_n: stream.segments,
          segments_deleted_total: formatNumber(stream.segments_deleted_total),
          segments_deleted_total_n: stream.segments_deleted_total,
          segments_force_deleted_total: formatNumber(stream.segments_force_deleted_total),
          segments_force_deleted_total_n: stream.segments_force_deleted_total,
          bytes_used: formatBytes(stream.bytes_used),
          bytes_used_n: stream.bytes_used,
        },
      }))}
      empty={<EmptyState title="Journal 지표 없음" />}
    />
  );
}

const LAG_COLUMNS: readonly TableColumn[] = [
  { key: 'consumer', label: '소비자' },
  { key: 'stream', label: '스트림' },
  { key: 'lag_records', label: '지연(건)', numeric: true, sortBy: 'lag_records_n' },
  { key: 'lag_seconds', label: '지연(초)', numeric: true, sortBy: 'lag_seconds_n' },
  { key: 'committed', label: '커밋', numeric: true, sortBy: 'committed_n' },
  { key: 'head', label: 'head', numeric: true, sortBy: 'head_n' },
];

/** Journal 소비자 지연 표(저장·보관 소비자가 Journal head에서 얼마나 뒤처졌나). */
export function ConsumerLagTable({ snapshot }: { readonly snapshot: PipelineSnapshot | null }) {
  const cols = useTableColumns('consumer-lag', LAG_COLUMNS, METRIC_TABLE);
  const rows: readonly TableRow[] = (snapshot?.consumers ?? []).map((consumer) => ({
    key: `${consumer.consumer}/${consumer.stream}/${consumer.instance ?? ''}`,
    values: {
      consumer: consumer.consumer,
      stream: consumer.stream,
      lag_records: formatNumber(consumer.lag_records),
      lag_records_n: consumer.lag_records,
      lag_seconds: consumer.lag_seconds == null ? null : `${formatNumber(consumer.lag_seconds)}초`,
      lag_seconds_n: consumer.lag_seconds ?? null,
      committed: formatNumber(consumer.committed_next_offset),
      committed_n: consumer.committed_next_offset,
      head: formatNumber(consumer.head_next_offset),
      head_n: consumer.head_next_offset,
    },
  }));
  return (
    <DataTable
      label="Journal 소비자 지연"
      columns={cols.columns}
      sort={cols.sort}
      onSortChange={cols.onSortChange}
      onReorder={cols.onReorder}
      control={cols.control}
      rows={rows}
      empty={<EmptyState title="소비자 지표 없음" />}
    />
  );
}

const PROCESS_COLUMNS: readonly TableColumn[] = [
  { key: 'process', label: '프로세스' },
  { key: 'runtime', label: '런타임' },
  // 버전·GC·스레드는 원인을 좁힐 때 본다 — 기본으로 숨긴다(여섯 안팎).
  { key: 'version', label: '버전', defaultHidden: true },
  { key: 'started', label: '시작' },
  { key: 'cpu', label: 'CPU', numeric: true, sortBy: 'cpu_n' },
  { key: 'rss', label: 'RSS', numeric: true, sortBy: 'rss_n' },
  { key: 'heap', label: 'Java heap', numeric: true, sortBy: 'heap_n' },
  { key: 'gc', label: 'GC p99', numeric: true, sortBy: 'gc_n', defaultHidden: true },
  { key: 'threads', label: '스레드', numeric: true, sortBy: 'threads_n', defaultHidden: true },
];

/** 프로세스 생존·자원 표. 수집 상태와 자원을 한 행에 합친다(어느 프로세스가 죽었고 얼마나 쓰나). */
export function ProcessTable({ snapshot }: { readonly snapshot: PipelineSnapshot | null }) {
  const cols = useTableColumns('processes', PROCESS_COLUMNS, METRIC_TABLE);
  const processes = snapshot?.processes ?? [];
  const resources = snapshot?.resources ?? [];
  // 수집이 깨진 프로세스를 앞에 둔다(이상한 것이 위로).
  const ordered = [...processes].sort((a, b) => Number(isCollecting(a.status)) - Number(isCollecting(b.status)));
  const byKey = new Map(ordered.map((process) => [`${process.process}/${process.instance ?? ''}`, process]));
  const rows: readonly TableRow[] = ordered.map((process) => {
    const resource = resources.find((entry) => entry.process === process.process && (entry.instance ?? '') === (process.instance ?? ''));
    return {
      key: `${process.process}/${process.instance ?? ''}`,
      values: {
        process: processId(process) ?? process.process,
        runtime: process.runtime ?? resource?.runtime ?? null,
        started: process.started_at == null ? null : formatTimestamp(process.started_at),
        version: process.version ?? null,
        cpu: resource?.cpu_percent == null ? null : `${formatNumber(resource.cpu_percent)}%`,
        cpu_n: resource?.cpu_percent ?? null,
        rss: resource?.rss_bytes == null ? null : formatBytes(resource.rss_bytes),
        rss_n: resource?.rss_bytes ?? null,
        heap_n: resource?.jvm_heap_used_bytes ?? null,
        gc_n: resource?.jvm_gc_pause_p99_ms ?? null,
        threads_n: resource?.threads ?? null,
        // JVM 전용 값은 runtime이 jvm이 아니면 "해당 없음"이다. 수집 실패와 다르다.
        heap:
          resource?.jvm_heap_used_bytes == null
            ? null
            : `${formatBytes(resource.jvm_heap_used_bytes)} / ${formatBytes(resource.jvm_heap_max_bytes)}`,
        gc: resource?.jvm_gc_pause_p99_ms == null ? null : formatMillis(resource.jvm_gc_pause_p99_ms),
        threads: resource?.threads == null ? null : formatNumber(resource.threads),
      },
    };
  });
  return (
    <DataTable
      label="프로세스"
      columns={cols.columns}
      sort={cols.sort}
      onSortChange={cols.onSortChange}
      onReorder={cols.onReorder}
      control={cols.control}
      rows={rows}
      rowActions={(row) => {
        const process = byKey.get(row.key);
        return process === undefined ? null : <ProcessBadge process={process} />;
      }}
      empty={<EmptyState icon="server" title="프로세스 목록 없음" detail="지표 스트림이 끊겼거나 server가 목록을 주지 않았다." />}
    />
  );
}
