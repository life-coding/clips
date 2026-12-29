/**
 * System › 수신 상태 (`/system/ingestion/status`, J10) — **수신 → 파싱 → Journal → 저장 전 구간을 한 화면에.**
 *
 * 사용자 결정(2026-12-06): 파이프라인을 두 화면으로 끊지 않는다. docs/ui/monitoring-analysis.md §2.1(한 화면에서 구성 관계와 상세),
 * §2.2(장애가 나면 그 자리에서 분석)를 따른다. 위에서 아래로:
 *
 * 1. **KPI 한 줄** — 수신·저장 EPS(평소 대비), 처음부터 끝까지 지연(수신→검색 p95), 유실(UDP drop·단계 버림), 미등록 장비, 로그 종류.
 * 2. **흐름** — 단계도(단계마다 처리량·지연·오류·버림·큐·적체) | 파이프라인 이상 신호. 단계를 누르면 아래 상세가 그 단계로 바뀐다.
 * 3. **상세** — 수신: 리스너별·장비 유형별 / 파싱: 파싱 실패·부분 파싱·격리·모듈별 / Journal: 쓰기·스트림·소비자 지연 / 저장: 오류·배치·소비자 지연.
 *    아무것도 고르지 않았으면 가장 나쁜 단계(역압 > 적체 > 큐)를, 모두 정상이면 수신을 보인다. 고른 단계는 `?stage=`로 링크에 남는다.
 * 4. **설정 · DB**(J11, S5) — 설정 리비전(server 리비전 vs ingest마다 적용한 리비전·실패 이유, IC-R15)과 DB 연결 상태(IC-R11).
 * 5. **추이** — 단계별 처리량·소비자 적체(이 화면이 모은 최근 5분).
 *
 * 값은 `PipelineSnapshot`(SSE 1초)에서 온다. 설정 리비전의 자세한 값(마지막 폴링·실패 이유)만 `GET /api/v1/ingest/config/revision`을
 * 5초마다 읽는다. 지표가 끊기면 수치를 비운다(마지막 값을 그리지 않는다).
 */
import { useCallback, useEffect, useState } from 'react';
import {
  formatDateTimeShort,
  getConfigRevision,
  type ConfigRevisionStatus,
  type ConfigSyncState,
  type DatabaseStatus,
  HISTORY_WINDOW_SECONDS,
  NO_DATA,
  STAGE_LABELS,
  formatBytes,
  formatBytesPerSec,
  formatFlag,
  formatMillis,
  formatNumber,
  formatRatio,
  processId,
  type History,
  type PipelineSnapshot,
  type StageName,
} from '@web/api-client';
import {
  Card,
  DataTable,
  EmptyState,
  HelpTip,
  Icon,
  MetricList,
  Page,
  PipelineFlow,
  ProblemView,
  StatTile,
  StatusBadge,
  useTableColumns,
  type StatusTone,
  type TableColumn,
  type TableRow,
} from '@web/design-system';
import { useRequest } from '../hooks/useRequest.ts';
import { PATHS } from '@web/shell';
import { EMPTY_SCOPE } from '../search/query.ts';
import { drilldownHash, recentRange } from '../context/console-context.ts';
import { HISTORY_SERIES } from '../hooks/usePipelineStream.ts';
import { LiveStatus, LiveTools, useFocusedPipeline } from '../monitor/LiveStream.tsx';
import { ConsumerLagTable, JournalStreamsTable, SignalsCard } from '../monitor/panels.tsx';
import { lossTotals, readStageParam, refreshHealth, withStageParam, worstStage } from '../monitor/pipeline-view.ts';
import { collectSignals, deviationFromBaseline, signalsFor } from '../monitor/signals.ts';
import { Trend } from '../monitor/Trend.tsx';
import { UNREGISTERED_HREF } from '../devices/model.ts';
import '../monitor/monitor.css';

/** 분포·KPI에서 내려가는 검색의 기간. 이 화면은 "지금"을 보므로 최근 15분이다. */
const DRILLDOWN_SECONDS = 900;

const TREND_NOTE = `최근 ${HISTORY_WINDOW_SECONDS / 60}분`;

/** 형식 함수의 "데이터 없음" 글을 MetricList의 `null`(데이터 없음)로 바꾼다 — 두 번 적지 않게. */
const known = (text: string): string | null => (text === NO_DATA ? null : text);

/** 설정 리비전 상세를 다시 읽는 주기. 반영 지연 목표(5초, IC-N8)와 같다. */
const REVISION_POLL_MS = 5_000;

const SYNC_BADGE: Record<ConfigSyncState, { readonly tone: StatusTone; readonly label: string }> = {
  in_sync: { tone: 'good', label: '반영됨' },
  applying: { tone: 'warning', label: '반영 중' },
  failed: { tone: 'critical', label: '실패' },
  unknown: { tone: 'neutral', label: '모름' },
};

const DB_BADGE: Record<DatabaseStatus['status'], { readonly tone: StatusTone; readonly label: string }> = {
  ok: { tone: 'good', label: '정상' },
  unreachable: { tone: 'critical', label: '연결 안 됨' },
  error: { tone: 'critical', label: '검사 실패' },
  not_configured: { tone: 'neutral', label: '안 씀' },
};

export function IngestionStatusPage() {
  const live = useFocusedPipeline();
  const { snapshot, state, history } = live;
  const signals = signalsFor(collectSignals(snapshot, state), 'pipeline');
  // 화면을 열 때 한 번 읽는다. 바꾸면 replaceState로 주소만 고친다(해시 이동이 아니라 화면을 다시 그리지 않는다).
  const [picked, setPicked] = useState<StageName | null>(() => readStageParam(globalThis.location?.hash ?? ''));
  const stage: StageName = picked ?? worstStage(snapshot) ?? 'recv';

  const select = (next: StageName): void => {
    setPicked(next);
    globalThis.history?.replaceState(null, '', withStageParam(globalThis.location.hash, next));
  };

  return (
    <Page>
      <LiveTools live={live}>
        <a className="ds-button ds-button--empty" href={`#${PATHS.monitorSystem}`}>
          <Icon name="heart-pulse" size="sm" />
          시스템 상태
        </a>
        <a className="ds-button ds-button--empty" href={`#${PATHS.listeners}`}>
          <Icon name="radio" size="sm" />
          리스너 관리
        </a>
      </LiveTools>
      <LiveStatus live={live} />

      <KpiStrip snapshot={snapshot} history={history} />

      <div className="ds-g12">
        <h2 className="ds-group-title">
          흐름
          <HelpTip label="흐름 도움말">단계를 누르면 아래 상세가 그 단계로 바뀐다. 고르지 않으면 가장 나쁜 단계를 먼저 보인다.</HelpTip>
        </h2>
        <Card span={8} spanMd={7} title="처리 흐름" unit="events/s" meta={`상세: ${STAGE_LABELS[stage]}`}>
          <PipelineFlow snapshot={snapshot} selected={stage} onSelect={select} />
        </Card>
        <SignalsCard title="파이프라인 이상 신호" signals={signals} allClear="모든 단계가 정상 범위다." />

        <h2 className="ds-group-title">상세 · {STAGE_LABELS[stage]}</h2>
        <StageDetail stage={stage} snapshot={snapshot} />

        <h2 className="ds-group-title">
          설정 · DB
          <HelpTip label="설정·DB 도움말">
            장비·리스너·로그 유형을 바꾸면 server 리비전이 1 오르고, ingest가 그 리비전을 가져가 배치 경계에서 바꿔 끼운다(목표 5초). 두 값이 다르면 아직 반영 중이거나 실패한 것이다.
          </HelpTip>
        </h2>
        <RevisionCard snapshot={snapshot} />
        <DatabaseCard snapshot={snapshot} />

        <h2 className="ds-group-title">
          추이 · {TREND_NOTE}
          <HelpTip label="추이 도움말">서버 이력이 없어(O2) 이 화면이 열려 있는 동안 모은 값이다. 새로고침하면 사라진다.</HelpTip>
        </h2>
        <Card span={6} title="단계별 처리량" unit="events/s">
          <Trend
            history={history}
            series={[HISTORY_SERIES.recvEps, HISTORY_SERIES.parseEps, HISTORY_SERIES.journalEps, HISTORY_SERIES.storeEps]}
            labels={[STAGE_LABELS.recv, STAGE_LABELS.parse, STAGE_LABELS.journal_append, STAGE_LABELS.store_insert]}
            formatValue={(value) => formatNumber(value)}
          />
        </Card>
        <Card span={6} title="소비자 적체" unit="records">
          <Trend
            history={history}
            series={[HISTORY_SERIES.storeLag, HISTORY_SERIES.archiveLag]}
            labels={['store', 'archive']}
            formatValue={(value) => formatNumber(value)}
          />
        </Card>
      </div>
    </Page>
  );
}

function KpiStrip({ snapshot, history }: { readonly snapshot: PipelineSnapshot | null; readonly history: History }) {
  const eps = (name: StageName) => snapshot?.stages?.find((entry) => entry.stage === name)?.eps ?? null;
  const recv = eps('recv');
  const store = eps('store_insert');
  const ingest = snapshot?.ingest;
  const loss = lossTotals(snapshot);
  const lossTotal = loss.udpDropped === null && loss.stageDropped === null ? null : (loss.udpDropped ?? 0) + (loss.stageDropped ?? 0);
  const unregistered = ingest?.unregistered_devices ?? null;
  const modules = ingest?.by_module?.length ?? null;
  const deviceTypes = ingest?.by_device_type?.length ?? null;
  const missing = snapshot === null;

  return (
    <section className="mon-kpis" aria-label="수신 파이프라인 지표">
      <StatTile
        kpi
        label="수신 EPS"
        value={missing ? null : formatNumber(recv)}
        delta={deviationFromBaseline(history, HISTORY_SERIES.recvEps, recv)?.text}
        href={drilldownHash({ timeRange: recentRange(DRILLDOWN_SECONDS), scope: EMPTY_SCOPE })}
        hrefLabel="최근 15분 로그 보기"
      />
      <StatTile
        kpi
        label="저장 EPS"
        value={missing ? null : formatNumber(store)}
        delta={deviationFromBaseline(history, HISTORY_SERIES.storeEps, store)?.text}
      />
      <StatTile
        kpi
        label="수신→검색 가능 p95"
        value={missing ? null : formatMillis(snapshot.latency?.recv_to_searchable_p95_ms)}
        hint={`p50 ${formatMillis(snapshot?.latency?.recv_to_searchable_p50_ms)} · 처음부터 끝까지`}
      />
      <StatTile
        kpi
        label="유실(누적)"
        value={missing ? null : formatNumber(lossTotal)}
        tone={lossTotal !== null && lossTotal > 0 ? 'critical' : 'neutral'}
        toneLabel={lossTotal !== null && lossTotal > 0 ? '유실' : undefined}
        hint={`UDP drop ${formatNumber(loss.udpDropped)} · 단계 버림 ${formatNumber(loss.stageDropped)} · 유실률 ${formatRatio(snapshot?.latency?.event_loss_ratio)}`}
      />
      <StatTile
        kpi
        label="미등록 장비"
        value={missing ? null : formatNumber(unregistered)}
        tone={unregistered !== null && unregistered > 0 ? 'warning' : 'neutral'}
        toneLabel={unregistered !== null && unregistered > 0 ? '등록 필요' : undefined}
        href={UNREGISTERED_HREF}
        hrefLabel="미등록 출발지 보기"
      />
      <StatTile
        kpi
        label="로그 종류"
        value={missing || modules === null ? null : `모듈 ${formatNumber(modules)}`}
        hint={`장비 유형 ${formatNumber(deviceTypes)} · 상위 ${formatNumber(ingest?.top_n_limit)}개까지 센다`}
      />
    </section>
  );
}

/** 고른 단계의 상세. 단계마다 그 단계에서 무엇이 잘못될 수 있는지를 보이는 표·지표다. */
function StageDetail({ stage, snapshot }: { readonly stage: StageName; readonly snapshot: PipelineSnapshot | null }) {
  const metrics = snapshot?.stages?.find((entry) => entry.stage === stage);
  const ingest = snapshot?.ingest;
  const io = snapshot?.io;
  const latency = snapshot?.latency;
  const stageCommon = [
    { label: '처리 EPS', value: known(formatNumber(metrics?.eps)) },
    { label: '오류(누적)', value: known(formatNumber(metrics?.errors_total)) },
    { label: '버림(누적)', value: known(formatNumber(metrics?.dropped_total)) },
    {
      label: '큐',
      value:
        metrics?.queue_depth == null
          ? null
          : `${formatNumber(metrics.queue_depth)}${metrics.queue_capacity == null ? '' : ` / ${formatNumber(metrics.queue_capacity)}`}`,
    },
  ];

  switch (stage) {
    case 'recv':
      return (
        <>
          <Card span={4} spanMd={12} title="수신">
            <MetricList
              items={[
                ...stageCommon,
                // 미등록 장비 수는 맨 위 KPI와 "파이프라인 이상 신호"가 이미 보인다(J35 중복 정리).
                { label: '수신 p99', value: known(formatMillis(latency?.recv_p99_ms)), hint: '소켓에서 읽어 파싱 큐에 넣기까지' },
              ]}
            />
          </Card>
          <ListenerTable snapshot={snapshot} />
          <Card span={12} title="장비 유형별" meta={topNote(snapshot)}>
            <Distribution snapshot={snapshot} kind="deviceType" />
          </Card>
        </>
      );
    case 'parse':
      return (
        <>
          <Card span={4} spanMd={12} title="파싱">
            <MetricList
              items={[
                ...stageCommon,
                { label: '파싱 p99', value: known(formatMillis(latency?.parse_p99_ms)) },
                {
                  label: '파싱 실패(누적)',
                  value: known(formatNumber(ingest?.parse_failed_total)),
                  ...((ingest?.parse_failed_total ?? 0) > 0 ? { tone: 'warning' as const, toneLabel: '실패' } : {}),
                },
                { label: '일부만 매핑(누적)', value: known(formatNumber(ingest?.parse_partial_total)) },
                {
                  // S16: 옛 ingest는 내놓지 않는다 — 명세대로 없으면 0. 수신 지표가 아예 없을 때만 '모름'.
                  label: '형식 불일치(누적)',
                  value: known(formatNumber(ingest ? (ingest.shape_unmatched_total ?? 0) : undefined)),
                  hint: '한 장비가 여러 형식(CSV·LEEF 등)을 보낼 때 어느 형식의 줄 모양에도 맞지 않은 줄. 파싱 실패에도 들어 있다',
                  ...((ingest?.shape_unmatched_total ?? 0) > 0 ? { tone: 'warning' as const, toneLabel: '불일치' } : {}),
                },
                { label: '격리(누적)', value: known(formatNumber(ingest?.quarantined_events_total)), hint: '등록 장비가 보낸 처음 보는 로그 종류(원본을 7일 보관)' },
              ]}
            />
          </Card>
          <Card
            span={8}
            spanMd={12}
            title="모듈별"
            meta={topNote(snapshot)}
            hint="실패 = 그 모듈로 골랐지만 줄을 읽지 못했다. 일부만 = 읽었지만 매핑하지 못한 칸이 있다. 맞는 모듈이 없는 줄은 여기 없고 '처음 보는 로그 종류'(Log types)로 간다."
          >
            <Distribution snapshot={snapshot} kind="module" />
          </Card>
          <QuarantineCard snapshot={snapshot} />
        </>
      );
    case 'journal_append':
      return (
        <>
          <Card span={4} spanMd={12} title="Journal 쓰기">
            <MetricList
              items={[
                ...stageCommon,
                { label: 'append p99', value: known(formatMillis(latency?.journal_append_p99_ms)) },
                { label: 'fsync p99', value: known(formatMillis(io?.journal_fsync_p99_ms)) },
                { label: '쓰기량', value: known(formatBytesPerSec(io?.journal_write_bytes_per_sec)) },
                { label: 'IOPS', value: known(formatNumber(io?.journal_write_iops)) },
                {
                  label: 'spill',
                  value: known(formatFlag(io?.spill_active)),
                  ...(io?.spill_active === true ? { tone: 'warning' as const, toneLabel: '발생 중' } : {}),
                },
              ]}
            />
          </Card>
          <Card
            span={8}
            spanMd={12}
            title="Journal 스트림"
            hint="강제 삭제가 0이 아니면 소비자가 읽기 전에 세그먼트가 지워진 것이다(유실)."
          >
            <JournalStreamsTable snapshot={snapshot} />
          </Card>
          <Card span={12} title="소비자 지연">
            <ConsumerLagTable snapshot={snapshot} />
          </Card>
        </>
      );
    case 'store_insert':
      return (
        <>
          <Card span={4} spanMd={12} title="저장">
            <MetricList
              items={[
                ...stageCommon,
                { label: 'insert p99', value: known(formatMillis(latency?.store_insert_p99_ms)) },
                { label: '배치 크기(평균)', value: known(formatNumber(metrics?.batch_size_avg)) },
                { label: '쓰기량', value: known(formatBytesPerSec(io?.store_write_bytes_per_sec)) },
                {
                  label: '병합 진행',
                  value: known(formatNumber(io?.store_merges_running)),
                  hint: `${formatBytes(io?.store_merge_bytes)} 처리 중`,
                },
                // S18: 새로 고침이 없는 저장소(ClickHouse)는 값이 없어 줄을 두지 않는다.
                ...(io?.store_last_refresh_age_seconds == null ? [] : [{ label: '검색기 새로 고침', ...refreshHealth(snapshot) }]),
              ]}
            />
          </Card>
          <Card span={8} spanMd={12} title="소비자 지연" hint="저장 소비자가 Journal head에서 뒤처진 정도. 적체가 늘면 검색 가능 지연이 늘어난다.">
            <ConsumerLagTable snapshot={snapshot} />
          </Card>
        </>
      );
    default: {
      const unreachable: never = stage;
      throw new Error(`모르는 단계: ${String(unreachable)}`);
    }
  }
}

function topNote(snapshot: PipelineSnapshot | null): string {
  const topN = snapshot?.ingest?.top_n_limit ?? null;
  return topN === null ? '분포' : `상위 ${topN}개 — 잘렸을 수 있다`;
}

/**
 * 리스너별 지표. 기본 여섯 열(가로 스크롤 없이) — 프로세스·누적 건수·누적 바이트·연결 수는 숨겨 두고 열 머리 `⋮`에서 켠다.
 * 리스너는 몇 개뿐이라 열 거르기는 끈다. 숫자 칸은 읽기 좋은 글로 그리고 정렬은 원래 수(`sortBy`)로 한다.
 */
const LISTENER_METRIC_COLUMNS: readonly TableColumn[] = [
  { key: 'id', label: '리스너' },
  { key: 'process', label: '프로세스', defaultHidden: true },
  { key: 'protocol', label: '프로토콜' },
  { key: 'port', label: '포트', numeric: true },
  { key: 'eps', label: 'EPS', numeric: true, sortBy: 'eps_n' },
  { key: 'bytes_per_sec', label: '바이트/s', numeric: true, sortBy: 'bytes_per_sec_n' },
  { key: 'received_events_total', label: '수신 건수', numeric: true, sortBy: 'received_events_total_n', defaultHidden: true },
  { key: 'received_bytes_total', label: '수신 바이트', numeric: true, sortBy: 'received_bytes_total_n', defaultHidden: true },
  { key: 'udp_dropped_total', label: 'UDP drop', numeric: true, sortBy: 'udp_dropped_total_n' },
  { key: 'connections', label: '연결 수', numeric: true, sortBy: 'connections_n', defaultHidden: true },
];

function ListenerTable({ snapshot }: { readonly snapshot: PipelineSnapshot | null }) {
  const cols = useTableColumns('ingest-listener-metrics', LISTENER_METRIC_COLUMNS, { filterable: false });
  const rows: readonly TableRow[] = (snapshot?.ingest?.listeners ?? []).map((listener) => ({
    key: `${processId(listener) ?? ''}/${listener.id}`,
    values: {
      id: listener.id,
      process: processId(listener),
      protocol: listener.protocol ?? null,
      port: listener.port ?? null,
      eps: formatNumber(listener.eps),
      eps_n: listener.eps,
      bytes_per_sec: formatBytesPerSec(listener.bytes_per_sec),
      bytes_per_sec_n: listener.bytes_per_sec,
      received_events_total: formatNumber(listener.received_events_total),
      received_events_total_n: listener.received_events_total,
      received_bytes_total: formatBytes(listener.received_bytes_total),
      received_bytes_total_n: listener.received_bytes_total,
      // UDP가 아닌 리스너는 "해당 없음"이라 null이다. 0으로 보여주면 거짓이다.
      udp_dropped_total: listener.udp_dropped_total == null ? null : formatNumber(listener.udp_dropped_total),
      udp_dropped_total_n: listener.udp_dropped_total ?? null,
      connections: listener.connections == null ? null : formatNumber(listener.connections),
      connections_n: listener.connections ?? null,
    },
  }));
  return (
    <Card span={8} spanMd={12} title="리스너별">
      <DataTable
        label="리스너별"
        columns={cols.columns}
        sort={cols.sort}
        onSortChange={cols.onSortChange}
        onReorder={cols.onReorder}
        control={cols.control}
        rows={rows}
        empty={<EmptyState icon="radio" title="리스너 지표 없음" detail="ingest 프로세스의 수집 상태를 확인한다." />}
      />
    </Card>
  );
}

const DEVICE_TYPE_DIST_COLUMNS: readonly TableColumn[] = [
  { key: 'label', label: '장비 유형' },
  { key: 'eps', label: 'EPS', numeric: true, sortBy: 'eps_n' },
  { key: 'events_total', label: '누적', numeric: true, sortBy: 'events_total_n' },
];

const MODULE_DIST_COLUMNS: readonly TableColumn[] = [
  { key: 'label', label: '모듈' },
  { key: 'log_type', label: '로그 유형' },
  { key: 'eps', label: 'EPS', numeric: true, sortBy: 'eps_n' },
  { key: 'events_total', label: '누적', numeric: true, sortBy: 'events_total_n' },
  { key: 'failed', label: '실패', numeric: true, sortBy: 'failed_n' },
  { key: 'partial', label: '일부만', numeric: true, sortBy: 'partial_n' },
];

/** 장비 유형별·모듈별 분포. 행에서 그 유형·모듈의 최근 15분 검색으로 내려간다(P2). */
function Distribution({ snapshot, kind }: { readonly snapshot: PipelineSnapshot | null; readonly kind: 'deviceType' | 'module' }) {
  // 분포는 server가 상위 N개만 준다(잘렸을 수 있다) — 받은 것만 거르면 틀린 답이라 열 거르기는 끈다.
  const cols = useTableColumns(kind === 'deviceType' ? 'ingest-by-device-type' : 'ingest-by-module', kind === 'deviceType' ? DEVICE_TYPE_DIST_COLUMNS : MODULE_DIST_COLUMNS, { filterable: false });
  const ingest = snapshot?.ingest;
  const recent = (scope: Partial<typeof EMPTY_SCOPE>) =>
    drilldownHash({ timeRange: recentRange(DRILLDOWN_SECONDS), scope: { ...EMPTY_SCOPE, ...scope } });
  const rows: readonly TableRow[] =
    kind === 'deviceType'
      ? (ingest?.by_device_type ?? []).map((entry) => ({
          key: String(entry.device_type),
          // 코드값 사전이 없으면 라벨이 null이다. 코드만 보여준다.
          values: { label: entry.label ?? String(entry.device_type), eps: formatNumber(entry.eps), eps_n: entry.eps, events_total: formatNumber(entry.events_total), events_total_n: entry.events_total },
        }))
      : (ingest?.by_module ?? []).map((entry) => ({
          key: String(entry.module_id),
          values: {
            label: entry.label ?? String(entry.module_id),
            log_type: entry.log_type_id ?? null,
            eps: formatNumber(entry.eps),
            eps_n: entry.eps,
            events_total: formatNumber(entry.events_total),
            events_total_n: entry.events_total,
            // 모르면(구버전 ingest) 빈칸 — 0으로 그리지 않는다(common.yaml §6).
            failed: entry.parse_failed_total == null ? null : formatNumber(entry.parse_failed_total),
            failed_n: entry.parse_failed_total ?? null,
            partial: entry.parse_partial_total == null ? null : formatNumber(entry.parse_partial_total),
            partial_n: entry.parse_partial_total ?? null,
          },
        }));
  return (
    <DataTable
      label={kind === 'deviceType' ? '장비 유형별' : '모듈별'}
      columns={cols.columns}
      sort={cols.sort}
      onSortChange={cols.onSortChange}
      onReorder={cols.onReorder}
      control={cols.control}
      rows={rows}
      rowLink={(row) => ({
        href: recent(kind === 'deviceType' ? { deviceTypes: [Number(row.key)] } : { modules: [Number(row.key)] }),
        label: '로그',
      })}
      empty={<EmptyState title="분포 없음" />}
    />
  );
}

/** 격리 보관 사용량(IC-R11, §4.10). 7일·1 GiB 상한, 넘으면 오래된 것부터 지운다. 쓰기가 밀려 버린 줄은 따로 센다. */
function QuarantineCard({ snapshot }: { readonly snapshot: PipelineSnapshot | null }) {
  const usage = snapshot?.ingest?.quarantine;
  const ratio = usage?.bytes_used != null && usage.bytes_limit != null && usage.bytes_limit > 0 ? usage.bytes_used / usage.bytes_limit : null;
  return (
    <Card
      span={12}
      title="격리 보관"
      meta={<a href={`#${PATHS.logTypes}`}>Log types에서 보기</a>}
      hint="등록 장비가 보냈지만 그 장비의 로그 유형에 맞는 모듈이 없던 줄의 원본이다. ingest 로컬 디스크에 7일 보관하고(검색에는 나오지 않는다), 로그 유형을 등록한 뒤 재처리하면 저장된다."
    >
      <MetricList
        items={[
          {
            label: '사용량',
            value: usage?.bytes_used == null ? null : `${formatBytes(usage.bytes_used)} / ${formatBytes(usage.bytes_limit)}`,
            ...(ratio !== null && ratio >= 0.8 ? { tone: 'warning' as const, toneLabel: '곧 지움' } : {}),
            hint: ratio === null ? undefined : formatRatio(ratio),
          },
          { label: '보관 줄', value: known(formatNumber(usage?.lines)), hint: `파일 ${formatNumber(usage?.files)}개` },
          {
            label: '가장 오래된 줄',
            value: usage?.oldest_received_at == null ? (usage === undefined ? null : '없음') : formatTimestampShort(usage.oldest_received_at),
          },
          { label: '기간 지나 지운 줄', value: known(formatNumber(usage?.deleted_lines_total)) },
          {
            label: '쓰기 밀려 버린 줄',
            value: known(formatNumber(usage?.dropped_total)),
            ...((usage?.dropped_total ?? 0) > 0 ? { tone: 'warning' as const, toneLabel: '유실' } : {}),
          },
          { label: '재처리한 줄', value: known(formatNumber(usage?.reprocessed_lines_total)) },
        ]}
      />
    </Card>
  );
}

function formatTimestampShort(iso: string): string {
  return formatDateTimeShort(iso) ?? iso;
}

/**
 * 설정 리비전(IC-R15): server 리비전과 ingest마다 적용한 리비전. 스냅샷의 요약(`config`)을 바로 그리고, 마지막 폴링·실패 이유 같은
 * 자세한 값은 `GET /api/v1/ingest/config/revision`을 5초마다 읽어 채운다(읽지 못하면 요약만 보인다).
 */
const REVISION_COLUMNS: readonly TableColumn[] = [
  { key: 'process', label: 'ingest' },
  { key: 'applied', label: '적용 리비전', numeric: true },
  { key: 'source', label: '출처' },
  { key: 'polled', label: '마지막 확인' },
  { key: 'error', label: '실패 이유' },
];

function RevisionCard({ snapshot }: { readonly snapshot: PipelineSnapshot | null }) {
  // ingest는 몇 개뿐이다 — 열 거르기는 뜻이 없어 끈다.
  const cols = useTableColumns('config-revision', REVISION_COLUMNS, { filterable: false });
  const detail = useRequest(useCallback((signal: AbortSignal) => getConfigRevision({ signal }), []));
  const { run } = detail;
  useEffect(() => {
    void run();
    const timer = setInterval(() => void run(), REVISION_POLL_MS);
    return () => clearInterval(timer);
  }, [run]);
  const status: ConfigRevisionStatus | null = detail.data;
  const summary = snapshot?.config;
  const server = status?.server_revision ?? summary?.server_revision ?? null;
  const rows: readonly TableRow[] =
    status !== null
      ? status.ingests.map((ingest) => ({
          key: processId(ingest) ?? ingest.process,
          values: {
            process: processId(ingest),
            state: ingest.state,
            applied: ingest.applied_revision,
            source: ingest.source ?? null,
            polled: ingest.last_poll_at == null ? null : formatTimestampShort(ingest.last_poll_at),
            error: ingest.last_error ?? null,
          },
        }))
      : (summary?.ingests ?? []).map((ingest) => ({
          key: processId(ingest) ?? ingest.process,
          values: {
            process: processId(ingest),
            state: ingest.state,
            applied: ingest.applied?.applied_revision ?? null,
            source: ingest.applied?.source ?? null,
            polled: null,
            error: ingest.applied?.last_error ?? null,
          },
        }));
  const states = new Map(rows.map((row) => [row.key, row.values['state'] as ConfigSyncState]));
  return (
    <Card
      span={7}
      spanMd={12}
      title="설정 리비전"
      meta={server === null ? undefined : `server ${formatNumber(server)}${status?.updated_at == null ? '' : ` · ${formatTimestampShort(status.updated_at)}`}`}
      hint="source: server = 최신 스냅샷, local = server에 닿지 못해 마지막으로 받은 것, seed = 설정 파일의 씨앗 리스너만, none = 아직 없음. 실패하면 ingest는 앞 판으로 계속 받는다."
    >
      {detail.error !== null && summary === undefined && <ProblemView error={detail.error} />}
      <DataTable
        label="설정 리비전"
        columns={cols.columns}
        sort={cols.sort}
        onSortChange={cols.onSortChange}
        onReorder={cols.onReorder}
        control={cols.control}
        rows={rows}
        rowActions={(row) => {
          const state = states.get(row.key) ?? 'unknown';
          return <StatusBadge tone={SYNC_BADGE[state].tone} label={SYNC_BADGE[state].label} />;
        }}
        empty={<EmptyState title="리비전 정보 없음" detail="server가 아직 ingest의 적용 보고를 받지 못했다." />}
      />
    </Card>
  );
}

/** DB 상태(IC-R11). server가 직접 검사한 연결 상태다. 복제·백업은 범위 밖(단계 2). */
const DB_COLUMNS: readonly TableColumn[] = [
  { key: 'kind', label: 'DB' },
  { key: 'latency', label: '응답', numeric: true, sortBy: 'latency_n' },
  { key: 'connections', label: '연결', numeric: true },
  { key: 'checked', label: '검사' },
];

function DatabaseCard({ snapshot }: { readonly snapshot: PipelineSnapshot | null }) {
  // DB는 둘뿐이다 — 열 거르기는 뜻이 없어 끈다.
  const cols = useTableColumns('databases', DB_COLUMNS, { filterable: false });
  const databases = snapshot?.databases ?? [];
  return (
    <Card span={5} spanMd={12} title="DB" hint="server가 10초쯤마다 가벼운 질의 한 번으로 검사한다. 연결 수는 server의 연결 풀 기준이다.">
      <DataTable
        label="DB"
        columns={cols.columns}
        sort={cols.sort}
        onSortChange={cols.onSortChange}
        onReorder={cols.onReorder}
        control={cols.control}
        rows={databases.map((db) => ({
          key: db.kind,
          values: {
            kind: db.kind === 'postgresql' ? 'PostgreSQL (설정)' : 'ClickHouse (로그)',
            latency: known(formatMillis(db.latency_ms)),
            latency_n: db.latency_ms ?? null,
            connections: db.connections_in_use == null ? null : `${formatNumber(db.connections_in_use)}${db.connections_max == null ? '' : ` / ${formatNumber(db.connections_max)}`}`,
            checked: db.checked_at == null ? null : formatTimestampShort(db.checked_at),
          },
        }))}
        rowActions={(row) => {
          const db = databases.find((entry) => entry.kind === row.key);
          if (db === undefined) return null;
          return <StatusBadge tone={DB_BADGE[db.status].tone} label={DB_BADGE[db.status].label} title={db.error ?? undefined} />;
        }}
        empty={<EmptyState title="DB 상태 없음" detail="server가 DB 검사 값을 주지 않았다(구버전 server)." />}
      />
    </Card>
  );
}
