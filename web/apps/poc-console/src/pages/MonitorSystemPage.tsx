/**
 * Monitor › System (`/monitor/system`, J10) — **어플라이언스 자체 상태만.**
 *
 * 사용자 결정(2026-12-06): Monitor는 계속 지켜보는 화면, System은 설정이다. 그래서 옛 Health를 Monitor 아래로 옮기고
 * 수신 파이프라인 상세는 System › Ingestion › Status 한 곳에 모았다(파이프라인을 두 화면으로 끊지 않는다).
 * 이 화면에는 파이프라인 요약 카드 하나만 두고 누르면 Status로 간다.
 *
 * 위에서 아래로: KPI(프로세스 생존·CPU·메모리·디스크·디스크 여유 예상·시스템 이상 신호) → 운영 정보(판·프로파일·Journal 모드·
 * 시스템 시간대·최근 백업·마지막 업그레이드, OP2) → 프로세스 표 | 시스템 이상 신호 → 파이프라인 요약 | 디스크 | DB·저장소 → 추이(메모리·디스크 쓰기).
 */
import {
  HISTORY_WINDOW_SECONDS,
  NO_DATA,
  formatBytes,
  formatBytesPerSec,
  formatFlag,
  formatMillis,
  formatNumber,
  formatRatio,
  isCollecting,
  processId,
  type PipelineSnapshot,
} from '@web/api-client';
import { Card, HelpTip, Icon, MetricList, Page, StatTile, StatusBadge } from '@web/design-system';
import { PATHS } from '@web/shell';
import { HISTORY_SERIES } from '../hooks/usePipelineStream.ts';
import { LiveStatus, LiveTools, useFocusedPipeline } from '../monitor/LiveStream.tsx';
import { ProcessBadge, ProcessTable, SignalsCard } from '../monitor/panels.tsx';
import { TMPFS_WARN_RATIO, collectSignals, signalsFor, type Signal } from '../monitor/signals.ts';
import { diskDaysLeft, storeProcesses } from '../monitor/system-view.ts';
import { Trend } from '../monitor/Trend.tsx';
import { SystemInfoCard } from '../monitor/SystemInfoCard.tsx';
import { StorageDailyCard } from '../monitor/StorageDailyCard.tsx';
import { RetentionCard } from '../monitor/RetentionCard.tsx';
import { useAuth } from '../access/AuthGate.tsx';
import { has } from '../access/model.ts';
import '../monitor/monitor.css';

const TREND_NOTE = `최근 ${HISTORY_WINDOW_SECONDS / 60}분`;

/** 디스크 여유 예상이 이보다 적으면 경고한다. 보관 정책이 없는 PoC에서 고른 값이다 — 일주일이면 증설·정리를 준비할 시간이 된다. */
const DISK_DAYS_WARN = 7;

const known = (text: string): string | null => (text === NO_DATA ? null : text);

export function MonitorSystemPage() {
  const live = useFocusedPipeline();
  const { snapshot, full, state, history } = live;
  const all = collectSignals(snapshot, state);
  const systemSignals = signalsFor(all, 'system');
  const pipelineSignals = signalsFor(all, 'pipeline');
  // 백업 화면은 최상위 관리자만 연다(system.yaml §6). 로그인 문이 없는 개발 실행(auth 없음)은 보인다 — 막는 것은 server다.
  const auth = useAuth();
  const canBackup = auth === null || has(auth.session, 'account');

  return (
    <Page>
      <LiveTools live={live} />
      <LiveStatus live={live} />

      <KpiStrip snapshot={full} signals={systemSignals} />

      <div className="ds-g12">
        <SystemInfoCard canBackup={canBackup} />

        <h2 className="ds-group-title">프로세스</h2>
        <Card span={8} spanMd={12} title="프로세스 생존 · 자원" hint="JVM 값(heap·GC)은 runtime이 jvm인 프로세스에만 있다. 수집이 끊긴 프로세스가 위로 온다.">
          <ProcessTable snapshot={full} />
        </Card>
        {/* 1600 아래에서는 프로세스 표가 12칸이 되므로 이 패널도 12칸 — 반쪽 외톨이를 남기지 않는다(J13). */}
        <SignalsCard title="시스템 이상 신호" signals={systemSignals} allClear="프로세스·디스크가 정상 범위다." spanMd={12} />

        <h2 className="ds-group-title">파이프라인 · 저장 공간</h2>
        <PipelineSummary snapshot={snapshot} signals={pipelineSignals} />
        <DiskPanel snapshot={snapshot} />
        <StorePanel snapshot={full} />
        <StorageDailyCard />
        {/* 원본 보관 기간(FX11): 바꾸기는 최상위 관리자만(줄이면 로그가 지워진다, system.yaml §7). 막는 것은 server다. */}
        <RetentionCard canChange={canBackup} />

        <h2 className="ds-group-title">
          추이 · {TREND_NOTE}
          <HelpTip label="추이 도움말">서버 이력이 없어(O2) 이 화면이 열려 있는 동안 모은 값이다. 새로고침하면 사라진다.</HelpTip>
        </h2>
        <Card span={6} title="메모리" unit="bytes">
          <Trend
            history={history}
            series={[HISTORY_SERIES.ingestRss, HISTORY_SERIES.journalRss, HISTORY_SERIES.storeRss, HISTORY_SERIES.heapUsed]}
            labels={['ingest RSS', 'journal RSS', 'store RSS', 'server heap']}
            formatValue={(value) => formatBytes(value, 0)}
          />
        </Card>
        <Card span={6} title="디스크 쓰기" unit="B/s">
          <Trend
            history={history}
            series={[HISTORY_SERIES.journalBytesPerSec, HISTORY_SERIES.storeBytesPerSec]}
            labels={['Journal 쓰기', '저장소 쓰기']}
            formatValue={(value) => formatBytes(value, 0)}
          />
        </Card>
      </div>
    </Page>
  );
}

function KpiStrip({ snapshot, signals }: { readonly snapshot: PipelineSnapshot | null; readonly signals: readonly Signal[] }) {
  const processes = (snapshot?.processes ?? []).filter((process) => process.status !== 'not_configured');
  const alive = processes.filter((process) => isCollecting(process.status)).length;
  const resources = snapshot?.resources ?? [];
  const busiest = [...resources].sort((a, b) => (b.cpu_percent ?? -1) - (a.cpu_percent ?? -1))[0];
  const rss = resources.reduce<number | null>((sum, resource) => (resource.rss_bytes == null ? sum : (sum ?? 0) + resource.rss_bytes), null);
  const io = snapshot?.io;
  const diskRatio =
    io?.disk_used_bytes != null && io.disk_total_bytes != null && io.disk_total_bytes > 0 ? io.disk_used_bytes / io.disk_total_bytes : null;
  const days = diskDaysLeft(snapshot);
  const worst = signals[0]?.tone;
  const missing = snapshot === null;

  return (
    <section className="mon-kpis" aria-label="시스템 지표">
      <StatTile
        kpi
        label="프로세스"
        value={missing ? null : `${formatNumber(alive)} / ${formatNumber(processes.length)}`}
        tone={alive < processes.length ? 'critical' : 'neutral'}
        toneLabel={alive < processes.length ? `${processes.length - alive}개 끊김` : undefined}
        hint="지표를 보내는 프로세스 / 구성된 프로세스"
      />
      <StatTile
        kpi
        label="CPU 최고"
        value={missing || busiest?.cpu_percent == null ? null : `${formatNumber(busiest.cpu_percent)}%`}
        hint={busiest === undefined ? undefined : (processId(busiest) ?? busiest.process)}
      />
      <StatTile kpi label="메모리(RSS 합)" value={missing ? null : formatBytes(rss)} />
      <StatTile
        kpi
        label="Journal 디스크"
        value={missing || diskRatio === null ? null : formatRatio(diskRatio)}
        hint={`${formatBytes(io?.disk_used_bytes)} / ${formatBytes(io?.disk_total_bytes)}`}
      />
      <StatTile
        kpi
        label="디스크 여유(예상)"
        value={missing || days === null ? null : `${formatNumber(Math.floor(days))}일`}
        tone={days !== null && days < DISK_DAYS_WARN ? 'warning' : 'neutral'}
        toneLabel={days !== null && days < DISK_DAYS_WARN ? '부족' : undefined}
        hint="남은 디스크 ÷ 일 사용량 예상. 보관 정책 삭제는 셈하지 않았다"
      />
      <StatTile
        kpi
        label="시스템 이상 신호"
        value={`${signals.length}건`}
        tone={worst ?? 'neutral'}
        toneLabel={worst === undefined ? undefined : worst === 'critical' ? '장애' : worst === 'serious' ? '심각' : '주의'}
        // 정상일 때 문구("정상 범위다")는 아래 "시스템 이상 신호" 카드가 이미 말한다(J35 중복 정리) — 가장 심한 신호 제목만.
        {...(signals[0] === undefined ? {} : { hint: signals[0].title })}
      />
    </section>
  );
}

/** 수신 파이프라인 요약 카드 하나. 상세는 System › Ingestion › Status 한 곳에만 둔다 — 카드 전체가 그리로 가는 링크다. */
function PipelineSummary({ snapshot, signals }: { readonly snapshot: PipelineSnapshot | null; readonly signals: readonly Signal[] }) {
  const eps = (name: 'recv' | 'store_insert') => snapshot?.stages?.find((entry) => entry.stage === name)?.eps;
  const lag = snapshot?.consumers?.find((consumer) => consumer.consumer === 'store')?.lag_records;
  const worst = signals[0];
  return (
    <Card
      span={4}
      spanMd={12}
      title="수신 파이프라인"
      actions={<StatusBadge tone={worst?.tone ?? 'good'} label={worst === undefined ? '정상' : `${signals.length}건`} title={worst?.title} />}
    >
      <a className="mon-summary-link" href={`#${PATHS.ingestionStatus}`} aria-label="수신 파이프라인 상세: Ingestion › Status에서 보기">
        <MetricList
          items={[
            { label: '수신 EPS', value: known(formatNumber(eps('recv'))) },
            { label: '저장 EPS', value: known(formatNumber(eps('store_insert'))) },
            { label: '수신→검색 p95', value: known(formatMillis(snapshot?.latency?.recv_to_searchable_p95_ms)) },
            { label: '저장 적체', value: known(formatNumber(lag)) },
          ]}
        />
        <span className="mon-summary-link__more">
          {worst === undefined ? '전 구간 보기' : worst.title}
          <Icon name="arrow-right" size="sm" />
        </span>
      </a>
    </Card>
  );
}

function DiskPanel({ snapshot }: { readonly snapshot: PipelineSnapshot | null }) {
  const io = snapshot?.io;
  const ratio = io?.tmpfs_used_ratio ?? null;
  return (
    <Card span={4} spanMd={6} title="디스크">
      <MetricList
        items={[
          { label: 'Journal 디스크', value: known(formatBytes(io?.disk_used_bytes)), hint: `전체 ${formatBytes(io?.disk_total_bytes)}` },
          { label: '저장소 디스크', value: known(formatBytes(io?.store_disk_used_bytes)) },
          {
            label: 'tmpfs 사용률',
            value: known(formatRatio(ratio)),
            hint: `${formatBytes(io?.tmpfs_used_bytes)} / ${formatBytes(io?.tmpfs_total_bytes)}`,
            ...(ratio !== null && ratio >= TMPFS_WARN_RATIO ? { tone: 'warning' as const, toneLabel: `임계 ${Math.round(TMPFS_WARN_RATIO * 100)}%` } : {}),
          },
          {
            label: 'spill',
            value: known(formatFlag(io?.spill_active)),
            hint: `누적 ${formatNumber(io?.spill_events_total)}건 · ${formatBytes(io?.spill_bytes_total)}`,
            ...(io?.spill_active === true ? { tone: 'warning' as const, toneLabel: '발생 중' } : {}),
          },
          { label: '일 사용량 예상', value: known(formatBytes(io?.daily_bytes_estimate)) },
          { label: '보관 삭제 중', value: known(formatFlag(io?.retention_delete_active)), hint: `누적 ${formatBytes(io?.retention_deleted_bytes_total)} 삭제` },
        ]}
      />
    </Card>
  );
}

/** DB·저장소 상태. 저장 엔진 프로세스의 생존과 디스크·병합. PoC에는 DB 전용 지표가 없어 프로세스 수집 상태로 본다. */
function StorePanel({ snapshot }: { readonly snapshot: PipelineSnapshot | null }) {
  const stores = storeProcesses(snapshot);
  const io = snapshot?.io;
  return (
    <Card span={4} spanMd={6} title="DB · 저장소" hint="저장 엔진(store-clickhouse·store-lucene 등)의 지표 수집 상태로 생존을 본다. DB 전용 상태 지표(연결·복제)는 명세에 없다.">
      <div className="mon-processes">
        {stores.length === 0 ? (
          <StatusBadge tone="neutral" label="저장 엔진 지표 없음" />
        ) : (
          stores.map((process) => <ProcessBadge key={`${process.process}/${process.instance ?? ''}`} process={process} />)
        )}
      </div>
      <MetricList
        items={[
          { label: '쓰기량', value: known(formatBytesPerSec(io?.store_write_bytes_per_sec)) },
          { label: '병합 진행', value: known(formatNumber(io?.store_merges_running)), hint: `${formatBytes(io?.store_merge_bytes)} 처리 중` },
        ]}
      />
    </Card>
  );
}
