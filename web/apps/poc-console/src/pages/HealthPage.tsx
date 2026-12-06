/**
 * System › Health (`/system/health`, J10. 옛 `/monitor`) — 옛 모니터링 화면(J1 §화면 1, 배치 J4 — docs/ui/monitoring-analysis.md §2.3)에서
 * 수신 지표를 System › Ingestion › Status로 떼어 내고 남은 **파이프라인·저장소 상태**다.
 *
 * 1초 주기 SSE로 `PipelineSnapshot`을 받아 **1920×1080 한 화면에** 보여준다(관제형 밀도). 위에서 아래로:
 *
 * 1. **핵심 KPI 한 줄** — 저장 속도(평소 대비), 저장 적체, 검색 가능 지연, 수집 프로세스, 저장소 디스크, 이상 신호 수.
 * 2. **파이프라인** — 단계도(어디서 막히는지)와 이상 신호(심각한 순, 이상한 것이 위로).
 * 3. **추이** — 처리량·적체·쓰기량·메모리. 이 화면이 모은 최근 5분이다(서버 이력 없음, 미결정 O2).
 * 4. **자원·저장소** — 프로세스 자원, Journal 스트림, 지연·IO.
 *
 * 지표가 끊기면 "데이터 없음"을 명확히 보여준다. 마지막 값을 계속 그리지 않는다
 * (ops-metrics.yaml §지표 수집 상태). 색은 상태와 이상 신호에만 쓴다.
 */
import {
  COLLECT_STATUS_LABELS,
  HISTORY_WINDOW_SECONDS,
  NO_DATA,
  STAGE_LABELS,
  brokenProcesses,
  formatBytes,
  formatFlag,
  formatMillis,
  formatNumber,
  formatRatio,
  formatTimestamp,
  isCollecting,
  processId,
  type History,
  type PipelineSnapshot,
  type ProcessStatus,
} from '@web/api-client';
import {
  Card,
  DataTable,
  Page,
  EmptyState,
  HelpTip,
  Icon,
  LAG_WARN_RECORDS,
  MetricList,
  PipelineFlow,
  StatTile,
  StatusBadge,
  type StatusTone,
  type TableRow,
} from '@web/design-system';
import { PATHS } from '@web/shell';
import { EMPTY_SCOPE } from '../search/query.ts';
import { drilldownHash, recentRange } from '../context/console-context.ts';
import { HISTORY_SERIES } from '../hooks/usePipelineStream.ts';
import { LiveStatus, LiveTools, useFocusedPipeline } from '../monitor/LiveStream.tsx';
import { Trend } from '../monitor/Trend.tsx';
import { TMPFS_WARN_RATIO, collectSignals, deviationFromBaseline, type Signal } from '../monitor/signals.ts';
import '../monitor/monitor.css';

/** KPI에서 내려가는 검색의 기간. 이 화면은 "지금"을 보므로 최근 15분이다. */
const DRILLDOWN_SECONDS = 900;

const TREND_NOTE = `최근 ${HISTORY_WINDOW_SECONDS / 60}분`;

export function HealthPage() {
  const live = useFocusedPipeline();
  const { snapshot, full, state, history } = live;
  const signals = collectSignals(snapshot, state);
  const updated = snapshot === null ? '갱신 없음' : `${formatTimestamp(snapshot.collected_at)} 갱신`;

  return (
    <Page>
      <LiveTools live={live}>
        <a className="ds-button ds-button--empty" href={`#${PATHS.ingestionStatus}`}>
          <Icon name="gauge" size="sm" />
          수신 상태
        </a>
      </LiveTools>
      <LiveStatus live={live} />

      <KpiStrip snapshot={snapshot} history={history} signals={signals} />

      <div className="ds-g12">
        <h2 className="ds-group-title">파이프라인</h2>
        <Card span={8} spanMd={7} title="처리 흐름" unit="events/s" meta={updated}>
          <PipelineFlow snapshot={snapshot} />
        </Card>
        <SignalsPanel signals={signals} snapshot={full} />

        <h2 className="ds-group-title">
          추이 · {TREND_NOTE}
          <HelpTip label="추이 도움말">
            서버 이력이 없어(O2) 이 화면이 열려 있는 동안 모은 값이다. 새로고침하면 사라진다.
          </HelpTip>
        </h2>
        <Card span={3} title="단계별 처리량" unit="events/s">
          <Trend
            history={history}
            series={[HISTORY_SERIES.recvEps, HISTORY_SERIES.parseEps, HISTORY_SERIES.journalEps, HISTORY_SERIES.storeEps]}
            labels={[STAGE_LABELS.recv, STAGE_LABELS.parse, STAGE_LABELS.journal_append, STAGE_LABELS.store_insert]}
            formatValue={(value) => formatNumber(value)}
          />
        </Card>
        <Card span={3} title="소비자 적체" unit="records">
          <Trend
            history={history}
            series={[HISTORY_SERIES.storeLag, HISTORY_SERIES.archiveLag]}
            labels={['store', 'archive']}
            formatValue={(value) => formatNumber(value)}
          />
        </Card>
        <Card span={3} title="쓰기량" unit="B/s">
          <Trend
            history={history}
            series={[HISTORY_SERIES.journalBytesPerSec, HISTORY_SERIES.storeBytesPerSec]}
            labels={['Journal 쓰기', '저장소 쓰기']}
            formatValue={(value) => formatBytes(value, 0)}
          />
        </Card>
        <Card span={3} title="메모리" unit="bytes">
          <Trend
            history={history}
            series={[HISTORY_SERIES.ingestRss, HISTORY_SERIES.journalRss, HISTORY_SERIES.storeRss, HISTORY_SERIES.heapUsed]}
            labels={['ingest RSS', 'journal RSS', 'store RSS', 'server heap']}
            formatValue={(value) => formatBytes(value, 0)}
          />
        </Card>

        <h2 className="ds-group-title">자원 · 저장소</h2>
        <ResourcePanel snapshot={snapshot} />
        <JournalPanel snapshot={snapshot} />
        <LatencyIoPanel snapshot={snapshot} />
      </div>
    </Page>
  );
}

/** 맨 위 핵심 KPI 한 줄. 벽 모니터에서 멀리서도 읽히는 것만 둔다. 수신 쪽 KPI는 Ingestion › Status에 있다. */
function KpiStrip({
  snapshot,
  history,
  signals,
}: {
  readonly snapshot: PipelineSnapshot | null;
  readonly history: History;
  readonly signals: readonly Signal[];
}) {
  const store = snapshot?.stages?.find((entry) => entry.stage === 'store_insert')?.eps ?? null;
  const lag = snapshot?.consumers?.find((entry) => entry.consumer === 'store')?.lag_records ?? null;
  const p95 = snapshot?.latency?.recv_to_searchable_p95_ms ?? null;
  const processes = snapshot?.processes ?? [];
  const collecting = processes.filter((process) => isCollecting(process.status)).length;
  const broken = brokenProcesses(snapshot);
  const worst = signals[0]?.tone;
  const recentLogs = drilldownHash({ timeRange: recentRange(DRILLDOWN_SECONDS), scope: EMPTY_SCOPE });

  return (
    <section className="mon-kpis" aria-label="핵심 지표">
      <StatTile
        kpi
        label="저장 EPS"
        value={snapshot === null ? null : formatNumber(store)}
        delta={deviationFromBaseline(history, HISTORY_SERIES.storeEps, store)?.text}
        href={recentLogs}
        hrefLabel="최근 15분 로그 보기"
      />
      <StatTile
        kpi
        label="저장 적체"
        value={snapshot === null || lag === null ? null : `${formatNumber(lag)}건`}
        tone={lag !== null && lag > LAG_WARN_RECORDS ? 'serious' : 'neutral'}
        toneLabel={lag !== null && lag > LAG_WARN_RECORDS ? '적체' : undefined}
        delta={deviationFromBaseline(history, HISTORY_SERIES.storeLag, lag)?.text}
      />
      <StatTile kpi label="수신→검색 가능 p95" value={snapshot === null ? null : formatMillis(p95)} />
      <StatTile
        kpi
        label="지표 수집 프로세스"
        value={snapshot === null ? null : `${formatNumber(collecting)} / ${formatNumber(processes.length)}`}
        tone={broken.length > 0 ? 'critical' : 'neutral'}
        toneLabel={broken.length > 0 ? `${broken.length}개 끊김` : undefined}
      />
      <StatTile
        kpi
        label="저장소 디스크"
        value={snapshot === null ? null : formatBytes(snapshot.io?.store_disk_used_bytes)}
        hint={`Journal ${formatBytes(snapshot?.io?.disk_used_bytes)} / ${formatBytes(snapshot?.io?.disk_total_bytes)}`}
      />
      <StatTile
        kpi
        label="이상 신호"
        value={`${signals.length}건`}
        tone={worst ?? 'neutral'}
        toneLabel={worst === undefined ? undefined : worst === 'critical' ? '장애' : worst === 'serious' ? '심각' : '주의'}
        hint={signals[0]?.title ?? '모든 지표가 정상 범위다'}
      />
    </section>
  );
}

const SIGNAL_TONE_LABELS: Record<Signal['tone'], string> = {
  critical: '장애',
  serious: '심각',
  warning: '주의',
};

/** 이상 신호(나쁜 순)와 프로세스 수집 상태. */
function SignalsPanel({
  signals,
  snapshot,
}: {
  readonly signals: readonly Signal[];
  readonly snapshot: PipelineSnapshot | null;
}) {
  const processes = snapshot?.processes ?? [];
  // 수집이 깨진 프로세스를 앞에 둔다(이상한 것이 위로).
  const ordered = [...processes].sort(
    (a, b) => Number(isCollecting(a.status)) - Number(isCollecting(b.status)),
  );
  const broken = brokenProcesses(snapshot);

  return (
    <Card
      span={4}
      spanMd={5}
      title="이상 신호"
      meta="심각한 순"
      actions={
        <StatusBadge
          tone={signals.length === 0 ? 'good' : (signals[0]?.tone ?? 'good')}
          label={signals.length === 0 ? '이상 없음' : `${signals.length}건`}
        />
      }
    >
      {signals.length === 0 ? (
        <p className="mon-allclear">모든 단계와 프로세스가 정상 범위다.</p>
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
      <h3 className="ds-section-title">프로세스 수집 상태</h3>
      <div className="mon-processes">
        {ordered.map((process) => (
          <ProcessBadge key={`${process.process}/${process.instance ?? ''}`} process={process} />
        ))}
        {snapshot === null && <StatusBadge tone="critical" label="프로세스 목록 없음" />}
      </div>
      {broken.length > 0 && (
        <p className="ds-card__hint mon-processes__note">
          {broken.map((p) => `${processId(p) ?? p.process}(${COLLECT_STATUS_LABELS[p.status]})`).join(', ')}의 지표는
          비어 있다.
        </p>
      )}
    </Card>
  );
}

function ProcessBadge({ process }: { readonly process: ProcessStatus }) {
  const tone: StatusTone = isCollecting(process.status)
    ? 'good'
    : process.status === 'not_configured'
      ? 'neutral'
      : 'critical';
  return (
    <StatusBadge
      tone={tone}
      label={`${processId(process) ?? process.process}: ${COLLECT_STATUS_LABELS[process.status]}`}
      title={process.scrape_error ?? undefined}
    />
  );
}

function ResourcePanel({ snapshot }: { readonly snapshot: PipelineSnapshot | null }) {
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
    <Card span={5} spanMd={7} title="프로세스 자원" hint="JVM 값(heap·GC)은 runtime이 jvm인 프로세스에만 있다.">
      <DataTable
        columns={[
          { key: 'process', label: '프로세스' },
          { key: 'runtime', label: '런타임' },
          { key: 'cpu_percent', label: 'CPU', numeric: true },
          { key: 'rss_bytes', label: 'RSS', numeric: true },
          { key: 'jvm_heap', label: 'Java heap', numeric: true },
          { key: 'jvm_gc_pause_p99_ms', label: 'GC p99', numeric: true },
          { key: 'off_heap_bytes', label: 'off-heap', numeric: true },
          { key: 'go_heap_bytes', label: 'Go heap', numeric: true },
          { key: 'threads', label: '스레드', numeric: true },
        ]}
        rows={rows}
        empty={<EmptyState title="자원 지표 없음" />}
      />
    </Card>
  );
}

function JournalPanel({ snapshot }: { readonly snapshot: PipelineSnapshot | null }) {
  const streams = snapshot?.journal?.streams ?? [];
  return (
    <Card span={4} spanMd={5} title="Journal 스트림" hint="강제 삭제가 0이 아니면 소비자가 읽기 전에 세그먼트가 지워진 것이다(유실).">
      <DataTable
        columns={[
          { key: 'stream', label: '스트림' },
          { key: 'head_next_offset', label: 'head', numeric: true },
          { key: 'earliest_offset', label: '최초', numeric: true },
          { key: 'segments', label: '세그먼트', numeric: true },
          { key: 'segments_deleted_total', label: '삭제', numeric: true },
          { key: 'segments_force_deleted_total', label: '강제 삭제', numeric: true },
          { key: 'bytes_used', label: '사용', numeric: true },
        ]}
        rows={streams.map((stream) => ({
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
    </Card>
  );
}

function LatencyIoPanel({ snapshot }: { readonly snapshot: PipelineSnapshot | null }) {
  const latency = snapshot?.latency;
  const io = snapshot?.io;
  const ratio = io?.tmpfs_used_ratio ?? null;
  const spill = io?.spill_active ?? null;
  const known = (text: string): string | null => (text === NO_DATA ? null : text);

  return (
    <Card
      span={3}
      spanMd={12}
      title="지연 · IO"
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
      <div className="mon-metrics-2col">
      <MetricList
        items={[
          { label: '수신→검색가능 p50', value: known(formatMillis(latency?.recv_to_searchable_p50_ms)) },
          { label: '파싱 p99', value: known(formatMillis(latency?.parse_p99_ms)) },
          { label: 'Journal append p99', value: known(formatMillis(latency?.journal_append_p99_ms)) },
          { label: '저장 insert p99', value: known(formatMillis(latency?.store_insert_p99_ms)) },
          { label: '유실률', value: known(formatRatio(latency?.event_loss_ratio)), hint: '원천을 알 수 없으면 비어 있다' },
          { label: 'fsync p99', value: known(formatMillis(io?.journal_fsync_p99_ms)) },
          { label: 'Journal IOPS', value: known(formatNumber(io?.journal_write_iops)) },
          {
            label: '저장 배치 크기',
            value: known(formatNumber(snapshot?.stages?.find((entry) => entry.stage === 'store_insert')?.batch_size_avg)),
          },
          { label: '이벤트당 바이트', value: known(formatBytes(io?.bytes_per_event)) },
          { label: 'spill 누적', value: known(formatNumber(io?.spill_events_total)), hint: `${formatBytes(io?.spill_bytes_total)} 옮김` },
          {
            label: 'tmpfs 사용률',
            value: known(formatRatio(ratio)),
            hint: `${formatBytes(io?.tmpfs_used_bytes)} / ${formatBytes(io?.tmpfs_total_bytes)}`,
            ...(ratio !== null && ratio >= TMPFS_WARN_RATIO
              ? { tone: 'warning' as const, toneLabel: `임계 ${Math.round(TMPFS_WARN_RATIO * 100)}%` }
              : {}),
          },
          { label: 'Journal 디스크', value: known(formatBytes(io?.disk_used_bytes)), hint: `전체 ${formatBytes(io?.disk_total_bytes)}` },
          { label: '저장소 디스크', value: known(formatBytes(io?.store_disk_used_bytes)) },
          { label: '병합 진행', value: known(formatNumber(io?.store_merges_running)), hint: `${formatBytes(io?.store_merge_bytes)} 처리 중` },
          { label: '일 사용량 예상', value: known(formatBytes(io?.daily_bytes_estimate)) },
          { label: '보관 삭제 중', value: known(formatFlag(io?.retention_delete_active)) },
        ]}
      />
      </div>
    </Card>
  );
}
