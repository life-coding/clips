/**
 * System › Ingestion › Status (`/system/ingestion/status`, J10) — **수신 → 파싱 → Journal → 저장 전 구간을 한 화면에.**
 *
 * 사용자 결정(2026-12-06): 파이프라인을 두 화면으로 끊지 않는다. docs/ui/monitoring-analysis.md §2.1(한 화면에서 구성 관계와 상세),
 * §2.2(장애가 나면 그 자리에서 분석)를 따른다. 위에서 아래로:
 *
 * 1. **KPI 한 줄** — 수신·저장 EPS(평소 대비), 처음부터 끝까지 지연(수신→검색 p95), 유실(UDP drop·단계 버림), 미등록 장비, 로그 종류.
 * 2. **흐름** — 단계도(단계마다 처리량·지연·오류·버림·큐·적체) | 파이프라인 이상 신호. 단계를 누르면 아래 상세가 그 단계로 바뀐다.
 * 3. **상세** — 수신: 리스너별·장비 유형별 / 파싱: 파싱 실패·부분 파싱·격리·모듈별 / Journal: 쓰기·스트림·소비자 지연 / 저장: 오류·배치·소비자 지연.
 *    아무것도 고르지 않았으면 가장 나쁜 단계(역압 > 적체 > 큐)를, 모두 정상이면 수신을 보인다. 고른 단계는 `?stage=`로 링크에 남는다.
 * 4. **추이** — 단계별 처리량·소비자 적체(이 화면이 모은 최근 5분).
 *
 * 값은 모두 `PipelineSnapshot`에서 온다(새 API 없음). 지표가 끊기면 수치를 비운다(마지막 값을 그리지 않는다).
 */
import { useState } from 'react';
import {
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
import { Card, DataTable, EmptyState, HelpTip, Icon, MetricList, Page, PipelineFlow, StatTile, type TableRow } from '@web/design-system';
import { PATHS } from '@web/shell';
import { EMPTY_SCOPE } from '../search/query.ts';
import { drilldownHash, recentRange } from '../context/console-context.ts';
import { HISTORY_SERIES } from '../hooks/usePipelineStream.ts';
import { LiveStatus, LiveTools, useFocusedPipeline } from '../monitor/LiveStream.tsx';
import { ConsumerLagTable, JournalStreamsTable, SignalsCard } from '../monitor/panels.tsx';
import { lossTotals, readStageParam, withStageParam, worstStage } from '../monitor/pipeline-view.ts';
import { collectSignals, deviationFromBaseline, signalsFor } from '../monitor/signals.ts';
import { Trend } from '../monitor/Trend.tsx';
import { UNREGISTERED_HREF } from '../devices/model.ts';
import '../monitor/monitor.css';

/** 분포·KPI에서 내려가는 검색의 기간. 이 화면은 "지금"을 보므로 최근 15분이다. */
const DRILLDOWN_SECONDS = 900;

const TREND_NOTE = `최근 ${HISTORY_WINDOW_SECONDS / 60}분`;

/** 형식 함수의 "데이터 없음" 글을 MetricList의 `null`(데이터 없음)로 바꾼다 — 두 번 적지 않게. */
const known = (text: string): string | null => (text === NO_DATA ? null : text);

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
          <ListenerTable snapshot={snapshot} />
          <Card span={4} spanMd={12} title="장비 유형별" meta={topNote(snapshot)}>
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
                { label: '격리(누적)', value: known(formatNumber(ingest?.quarantined_events_total)), hint: '미등록 장비·해석 못 한 로그' },
              ]}
            />
          </Card>
          <Card
            span={8}
            spanMd={12}
            title="모듈별"
            meta={topNote(snapshot)}
            hint="모듈별 파싱 실패·부분 파싱 건수는 명세(ops-metrics.yaml)에 없어 전체 합만 왼쪽에 보인다(J10 남은 문제)."
          >
            <Distribution snapshot={snapshot} kind="module" />
          </Card>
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

function ListenerTable({ snapshot }: { readonly snapshot: PipelineSnapshot | null }) {
  const rows: readonly TableRow[] = (snapshot?.ingest?.listeners ?? []).map((listener) => ({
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
      udp_dropped_total: listener.udp_dropped_total == null ? null : formatNumber(listener.udp_dropped_total),
      connections: listener.connections == null ? null : formatNumber(listener.connections),
    },
  }));
  return (
    <Card span={8} spanMd={12} title="리스너별">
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
        rows={rows}
        empty={<EmptyState icon="radio" title="리스너 지표 없음" detail="ingest 프로세스의 수집 상태를 확인한다." />}
      />
    </Card>
  );
}

/** 장비 유형별·모듈별 분포. 행에서 그 유형·모듈의 최근 15분 검색으로 내려간다(P2). */
function Distribution({ snapshot, kind }: { readonly snapshot: PipelineSnapshot | null; readonly kind: 'deviceType' | 'module' }) {
  const ingest = snapshot?.ingest;
  const recent = (scope: Partial<typeof EMPTY_SCOPE>) =>
    drilldownHash({ timeRange: recentRange(DRILLDOWN_SECONDS), scope: { ...EMPTY_SCOPE, ...scope } });
  const rows: readonly TableRow[] =
    kind === 'deviceType'
      ? (ingest?.by_device_type ?? []).map((entry) => ({
          key: String(entry.device_type),
          // 코드값 사전이 없으면 라벨이 null이다. 코드만 보여준다.
          values: { label: entry.label ?? String(entry.device_type), eps: formatNumber(entry.eps), events_total: formatNumber(entry.events_total) },
        }))
      : (ingest?.by_module ?? []).map((entry) => ({
          key: String(entry.module_id),
          values: { label: entry.label ?? String(entry.module_id), eps: formatNumber(entry.eps), events_total: formatNumber(entry.events_total) },
        }));
  return (
    <DataTable
      columns={[
        { key: 'label', label: kind === 'deviceType' ? '장비 유형' : '모듈' },
        { key: 'eps', label: 'EPS', numeric: true },
        { key: 'events_total', label: '누적', numeric: true },
      ]}
      rows={rows}
      rowLink={(row) => ({
        href: recent(kind === 'deviceType' ? { deviceTypes: [Number(row.key)] } : { modules: [Number(row.key)] }),
        label: '로그',
      })}
      empty={<EmptyState title="분포 없음" />}
    />
  );
}
