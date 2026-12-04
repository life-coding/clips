/**
 * 화면 1. 모니터링 (`/monitor`) — J1 산출물 §화면 1, 배치는 J4(docs/ui/monitoring-analysis.md §2.3,
 * docs/plan/tasks/J4.md §디자인 원칙).
 *
 * 1초 주기 SSE로 `PipelineSnapshot`을 받아 **1920×1080 한 화면에** 보여준다(관제형 밀도). 위에서 아래로:
 *
 * 1. **핵심 KPI 한 줄** — 수신·저장 속도(평소 대비), 저장 적체, 검색 가능 지연, 파싱 실패, 이상 신호 수.
 * 2. **파이프라인** — 단계도(어디서 막히는지)와 이상 신호(심각한 순, 이상한 것이 위로).
 * 3. **추이** — 처리량·적체·쓰기량·메모리. 이 화면이 모은 최근 5분이다(서버 이력 없음, 미결정 O2).
 * 4. **수신** — 리스너 표와 장비 종류·모듈 분포(근거 로그로 내려가는 링크).
 * 5. **자원·저장소** — 프로세스 자원, Journal 스트림, 지연·IO.
 *
 * 지표가 끊기면 "데이터 없음"을 명확히 보여준다. 마지막 값을 계속 그리지 않는다
 * (ops-metrics.yaml §지표 수집 상태). 색은 상태와 이상 신호에만 쓴다.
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
  type ProcessStatus,
} from '@web/api-client';
import {
  Card,
  DataTable,
  Page,
  EmptyState,
  HelpTip,
  LAG_WARN_RECORDS,
  LineChart,
  MetricList,
  PipelineFlow,
  ProblemView,
  StatTile,
  StatusBadge,
  type StatusTone,
  type TableRow,
} from '@web/design-system';
import { useState, type ReactNode } from 'react';
import { PageTools } from '@web/shell';
import { EMPTY_SCOPE } from '../search/query.ts';
import { drilldownHash, recentRange } from '../context/console-context.ts';
import { HISTORY_SERIES, usePipelineStream } from '../hooks/usePipelineStream.ts';
import { TMPFS_WARN_RATIO, collectSignals, deviationFromBaseline, type Signal } from '../monitor/signals.ts';
import '../monitor/monitor.css';

/** KPI·분포에서 내려가는 검색의 기간. 모니터링은 "지금"을 보므로 최근 15분이다. */
const DRILLDOWN_SECONDS = 900;

/**
 * 추이 차트 높이. 네 개를 한 줄에 두고도 1080 화면에 들어가는 값이다.
 * J6에서 전역 바가 생겨 88에서 72로, J8에서 페이지 머리말·패널 머리줄이 커져 56으로 줄였다(1920×1080 한 화면 유지, J4 원칙).
 */
const TREND_HEIGHT = 56;

const TREND_NOTE = `최근 ${HISTORY_WINDOW_SECONDS / 60}분`;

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
  const signals = collectSignals(snapshot, state);
  const updated = snapshot === null ? '갱신 없음' : `${formatTimestamp(snapshot.collected_at)} 갱신`;

  return (
    <Page>
      {/* 레이아웃 규칙: 질의·기간·필터가 없는 화면은 도구 줄을 두지 않고, 화면의 실시간 상태를 머리말 오른쪽에 둔다. */}
      <PageTools>
        <StatusBadge
          tone={state === 'live' ? 'good' : state === 'connecting' ? 'warning' : 'critical'}
          label={STREAM_STATE_LABELS[state]}
        />
        <span className="mon-toolbar__meta">
          창 {snapshot?.window_seconds ?? NO_DATA}초 · 이력 시작{' '}
          {since === null ? NO_DATA : formatTimestamp(new Date(since).toISOString())}
        </span>
        {instances.length > 0 && (
          <label
            className="mon-toolbar__instance"
            title="같은 역할의 프로세스가 둘 이상 떠 있다. 아래 값은 고른 instance의 것이다(합산하지 않는다). 바꾸면 추이를 새로 쌓는다."
          >
            instance
            <select className="ds-select" value={instance ?? ''} onChange={(event) => setPicked(event.target.value)}>
              {instances.map((name) => (
                <option key={name} value={name}>
                  {name}
                </option>
              ))}
            </select>
          </label>
        )}
      </PageTools>
      <MonitorStatus
        status={
        isKnown(error) || !live ? (
          <>
            {isKnown(error) && <ProblemView error={error} />}
            {!live && (
              <EmptyState
                icon="activity"
                title="지표가 들어오지 않는다"
                detail={`${STREAM_STATE_LABELS[state]} — 수치를 비웠다.`}
              />
            )}
          </>
        ) : undefined
      }
      />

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

        <IngestPanels snapshot={snapshot} />

        <h2 className="ds-group-title">자원 · 저장소</h2>
        <ResourcePanel snapshot={snapshot} />
        <JournalPanel snapshot={snapshot} />
        <LatencyIoPanel snapshot={snapshot} />
      </div>
    </Page>
  );
}

/** 맨 위 핵심 KPI 한 줄. 벽 모니터에서 멀리서도 읽히는 것만 둔다. */
function KpiStrip({
  snapshot,
  history,
  signals,
}: {
  readonly snapshot: PipelineSnapshot | null;
  readonly history: History;
  readonly signals: readonly Signal[];
}) {
  const stage = (name: 'recv' | 'store_insert') => snapshot?.stages?.find((entry) => entry.stage === name);
  const recv = stage('recv')?.eps ?? null;
  const store = stage('store_insert')?.eps ?? null;
  const lag = snapshot?.consumers?.find((entry) => entry.consumer === 'store')?.lag_records ?? null;
  const p95 = snapshot?.latency?.recv_to_searchable_p95_ms ?? null;
  const ingest = snapshot?.ingest;
  const worst = signals[0]?.tone;
  const recentLogs = drilldownHash({ timeRange: recentRange(DRILLDOWN_SECONDS), scope: EMPTY_SCOPE });

  return (
    <section className="mon-kpis" aria-label="핵심 지표">
      <StatTile
        kpi
        label="수신 EPS"
        value={snapshot === null ? null : formatNumber(recv)}
        delta={deviationFromBaseline(history, HISTORY_SERIES.recvEps, recv)?.text}
        href={recentLogs}
        hrefLabel="최근 15분 로그 보기"
      />
      <StatTile
        kpi
        label="저장 EPS"
        value={snapshot === null ? null : formatNumber(store)}
        delta={deviationFromBaseline(history, HISTORY_SERIES.storeEps, store)?.text}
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
        label="파싱 실패(누적)"
        value={snapshot === null ? null : formatNumber(ingest?.parse_failed_total)}
        hint={`격리 ${formatNumber(ingest?.quarantined_events_total)} · 일부 매핑 ${formatNumber(ingest?.parse_partial_total)}`}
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
      <div className="mon-trend-empty">
        <EmptyState
          title="추이 없음"
          detail="아직 쌓인 값이 없다."

        />
      </div>
    );
  }
  const [x = [], ...rows] = toSeriesData(history, series);
  return (
    <LineChart
      x={x as readonly number[]}
      series={rows.map((values, at) => ({ label: labels[at] ?? series[at] ?? '', values }))}
      formatValue={formatValue}
      height={TREND_HEIGHT}
      compact
    />
  );
}

function IngestPanels({ snapshot }: { readonly snapshot: PipelineSnapshot | null }) {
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
  const topNote = topN === null ? '분포' : `상위 ${topN}개 — 잘렸을 수 있다`;
  const recent = (scope: Partial<typeof EMPTY_SCOPE>) =>
    drilldownHash({ timeRange: recentRange(DRILLDOWN_SECONDS), scope: { ...EMPTY_SCOPE, ...scope } });

  return (
    <>
      <h2 className="ds-group-title">수신</h2>
      <Card
        span={6}
        title="리스너"
        meta={`미등록 장비 ${formatNumber(ingest?.unregistered_devices)} · 격리 ${formatNumber(ingest?.quarantined_events_total)}`}
      >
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
      </Card>
      <Card span={3} title="장비 종류별" meta={topNote}>
        <DataTable
          columns={[
            { key: 'label', label: '장비 종류' },
            { key: 'eps', label: 'EPS', numeric: true },
            { key: 'events_total', label: '누적', numeric: true },
          ]}
          rows={(ingest?.by_device_type ?? []).map((entry) => ({
            key: String(entry.device_type),
            values: {
              // 코드값 사전이 없으면 라벨이 null이다. 코드만 보여준다.
              label: entry.label ?? String(entry.device_type),
              eps: formatNumber(entry.eps),
              events_total: formatNumber(entry.events_total),
            },
          }))}
          rowLink={(row) => ({ href: recent({ deviceTypes: [Number(row.key)] }), label: '로그' })}
          empty={<EmptyState title="분포 없음" />}
        />
      </Card>
      <Card span={3} title="모듈별" meta={topNote}>
        <DataTable
          columns={[
            { key: 'label', label: '모듈' },
            { key: 'eps', label: 'EPS', numeric: true },
            { key: 'events_total', label: '누적', numeric: true },
          ]}
          rows={(ingest?.by_module ?? []).map((entry) => ({
            key: String(entry.module_id),
            values: {
              label: entry.label ?? String(entry.module_id),
              eps: formatNumber(entry.eps),
              events_total: formatNumber(entry.events_total),
            },
          }))}
          rowLink={(row) => ({ href: recent({ modules: [Number(row.key)] }), label: '로그' })}
          empty={<EmptyState title="분포 없음" />}
        />
      </Card>
    </>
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

/** 오류·끊김 알림 자리. 본문 그리드 위에 따로 둔다(그리드 정렬을 흐트러뜨리지 않게). */
function MonitorStatus({ status }: { readonly status: ReactNode }) {
  if (status === undefined || status === null) return null;
  return <div className="ds-page__status">{status}</div>;
}
