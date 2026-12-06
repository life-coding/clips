/**
 * System › Ingestion › Status (`/system/ingestion/status`, J10) — 옛 모니터링 화면의 **수신 지표**를 떼어 온 화면.
 *
 * 위에서 아래로: 수신 KPI 한 줄(수신 EPS·리스너·파싱 실패·일부 매핑·격리·미등록 장비) → 수신 추이 | 리스너별 →
 * 장비 유형별 | 모듈별(근거 로그로 내려가는 링크). 값은 모두 `PipelineSnapshot.ingest`에서 온다(새 API 없음).
 *
 * 미등록 장비 수는 System › Devices의 "미등록 출발지"로 이어진다(docs/ui/navigation.md §3.3).
 */
import { formatBytes, formatBytesPerSec, formatNumber, processId, type PipelineSnapshot } from '@web/api-client';
import { Card, DataTable, EmptyState, Icon, Page, StatTile, type TableRow } from '@web/design-system';
import { PATHS } from '@web/shell';
import { EMPTY_SCOPE } from '../search/query.ts';
import { drilldownHash, recentRange } from '../context/console-context.ts';
import { HISTORY_SERIES } from '../hooks/usePipelineStream.ts';
import { LiveStatus, LiveTools, useFocusedPipeline } from '../monitor/LiveStream.tsx';
import { deviationFromBaseline } from '../monitor/signals.ts';
import { Trend } from '../monitor/Trend.tsx';
import { UNREGISTERED_HREF } from '../devices/model.ts';
import '../monitor/monitor.css';

/** 분포에서 내려가는 검색의 기간. 이 화면은 "지금"을 보므로 최근 15분이다. */
const DRILLDOWN_SECONDS = 900;

export function IngestionStatusPage() {
  const live = useFocusedPipeline();
  const { snapshot, history } = live;
  const ingest = snapshot?.ingest;
  const recv = snapshot?.stages?.find((entry) => entry.stage === 'recv')?.eps ?? null;
  const listening = ingest?.listeners?.length ?? null;
  const unregistered = ingest?.unregistered_devices ?? null;

  return (
    <Page>
      <LiveTools live={live}>
        <a className="ds-button ds-button--empty" href={`#${PATHS.listeners}`}>
          <Icon name="radio" size="sm" />
          리스너 관리
        </a>
      </LiveTools>
      <LiveStatus live={live} />

      <section className="mon-kpis" aria-label="수신 지표">
        <StatTile
          kpi
          label="수신 EPS"
          value={snapshot === null ? null : formatNumber(recv)}
          delta={deviationFromBaseline(history, HISTORY_SERIES.recvEps, recv)?.text}
          href={drilldownHash({ timeRange: recentRange(DRILLDOWN_SECONDS), scope: EMPTY_SCOPE })}
          hrefLabel="최근 15분 로그 보기"
        />
        <StatTile kpi label="리스너" value={snapshot === null || listening === null ? null : `${formatNumber(listening)}개`} />
        <StatTile kpi label="파싱 실패(누적)" value={snapshot === null ? null : formatNumber(ingest?.parse_failed_total)} />
        <StatTile kpi label="일부만 매핑(누적)" value={snapshot === null ? null : formatNumber(ingest?.parse_partial_total)} />
        <StatTile kpi label="격리(누적)" value={snapshot === null ? null : formatNumber(ingest?.quarantined_events_total)} />
        <StatTile
          kpi
          label="미등록 장비"
          value={snapshot === null ? null : formatNumber(unregistered)}
          tone={unregistered !== null && unregistered > 0 ? 'warning' : 'neutral'}
          toneLabel={unregistered !== null && unregistered > 0 ? '등록 필요' : undefined}
          href={UNREGISTERED_HREF}
          hrefLabel="미등록 출발지 보기"
        />
      </section>

      <div className="ds-g12">
        <Card span={4} spanMd={12} title="수신 추이" unit="events/s">
          <Trend
            history={history}
            series={[HISTORY_SERIES.recvEps, HISTORY_SERIES.parseEps]}
            labels={['수신', '파싱']}
            formatValue={(value) => formatNumber(value)}
          />
        </Card>
        <ListenerTable snapshot={snapshot} />
        <Distributions snapshot={snapshot} />
      </div>
    </Page>
  );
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

function Distributions({ snapshot }: { readonly snapshot: PipelineSnapshot | null }) {
  const ingest = snapshot?.ingest;
  const topN = ingest?.top_n_limit ?? null;
  const topNote = topN === null ? '분포' : `상위 ${topN}개 — 잘렸을 수 있다`;
  const recent = (scope: Partial<typeof EMPTY_SCOPE>) =>
    drilldownHash({ timeRange: recentRange(DRILLDOWN_SECONDS), scope: { ...EMPTY_SCOPE, ...scope } });

  return (
    <>
      <Card span={6} title="장비 유형별" meta={topNote}>
        <DataTable
          columns={[
            { key: 'label', label: '장비 유형' },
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
      <Card span={6} title="모듈별" meta={topNote}>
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
