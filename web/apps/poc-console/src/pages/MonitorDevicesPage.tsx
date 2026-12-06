/**
 * Monitor › Devices (`/monitor/devices`, J10) — 보안 장비별 "로그가 들어오고 있나"(EPS·마지막 수신·끊김).
 *
 * 장비 대장이 없어서 **장비 유형 단위**로 보인다(`monitor/device-reception.ts`). 마지막 수신 시각은 이 화면이 본 것이다.
 * 미등록 장비 수는 System › Devices의 미등록 출발지로 내려간다. 행의 "로그"는 그 유형의 최근 15분 검색으로 내려간다(P2).
 */
import { formatNumber, formatTimestamp, type PipelineSnapshot } from '@web/api-client';
import { Card, DataTable, EmptyState, Page, StatTile, StatusBadge, type StatusTone } from '@web/design-system';
import { useState } from 'react';
import { EMPTY_SCOPE } from '../search/query.ts';
import { drilldownHash, recentRange } from '../context/console-context.ts';
import { LiveStatus, LiveTools, useFocusedPipeline } from '../monitor/LiveStream.tsx';
import { receptionRows, updateLastSeen, type LastSeen, type ReceptionState } from '../monitor/device-reception.ts';
import { UNREGISTERED_HREF } from '../devices/model.ts';
import '../monitor/monitor.css';

const DRILLDOWN_SECONDS = 900;

const STATE_BADGE: Record<ReceptionState, { readonly tone: StatusTone; readonly label: string }> = {
  receiving: { tone: 'good', label: '수신 중' },
  stopped: { tone: 'warning', label: '끊김' },
  unknown: { tone: 'neutral', label: '모름' },
};

/** 스냅샷이 바뀔 때마다 마지막 수신 시각을 갱신한다. effect 대신 렌더 중 갱신(스냅샷이 같으면 건너뜀)이라 한 번 더 그리지 않는다. */
function useLastSeen(snapshot: PipelineSnapshot | null): LastSeen {
  const [tracked, setTracked] = useState<{ readonly snapshot: PipelineSnapshot | null; readonly lastSeen: LastSeen }>({
    snapshot: null,
    lastSeen: new Map(),
  });
  if (tracked.snapshot !== snapshot) {
    setTracked({ snapshot, lastSeen: updateLastSeen(tracked.lastSeen, snapshot) });
  }
  return tracked.lastSeen;
}

export function MonitorDevicesPage() {
  const live = useFocusedPipeline();
  const { snapshot } = live;
  const lastSeen = useLastSeen(snapshot);
  const rows = receptionRows(snapshot, lastSeen);
  const receiving = rows.filter((row) => row.state === 'receiving').length;
  const stopped = rows.filter((row) => row.state === 'stopped').length;
  const unregistered = snapshot?.ingest?.unregistered_devices ?? null;

  return (
    <Page>
      <LiveTools live={live} />
      <LiveStatus live={live} />
      <section className="ds-grid ds-grid--tiles-4" aria-label="장비 수신 요약">
        <StatTile label="수신 중인 장비 유형" value={snapshot === null ? null : formatNumber(receiving)} />
        <StatTile
          label="끊긴 장비 유형"
          value={snapshot === null ? null : formatNumber(stopped)}
          tone={stopped > 0 ? 'warning' : 'neutral'}
          toneLabel={stopped > 0 ? '끊김' : undefined}
        />
        <StatTile
          label="미등록 장비"
          value={snapshot === null ? null : formatNumber(unregistered)}
          tone={unregistered !== null && unregistered > 0 ? 'warning' : 'neutral'}
          toneLabel={unregistered !== null && unregistered > 0 ? '등록 필요' : undefined}
          href={UNREGISTERED_HREF}
          hrefLabel="미등록 출발지 보기"
        />
        <StatTile label="등록 장비" value={null} hint="장비 대장(System › Devices) 백엔드가 생기면 장비 단위로 본다" />
      </section>
      <div className="ds-g12">
        <Card
          span={12}
          title="장비 유형별 수신"
          meta="끊긴 것이 위로"
          hint="장비 대장이 아직 없어 장비 유형 단위로 본다. 마지막 수신은 이 화면이 열린 동안 EPS가 0보다 컸던 마지막 시각이다(새로 고치면 사라진다). 끊김 = 받은 적이 있는데 지금 창의 EPS가 0."
        >
          <DataTable
            columns={[
              { key: 'label', label: '장비 유형' },
              { key: 'eps', label: 'EPS', numeric: true },
              { key: 'events', label: '누적', numeric: true },
              { key: 'last', label: '마지막 수신(이 화면 기준)' },
            ]}
            rows={rows.map((row) => ({
              key: String(row.deviceType),
              values: {
                label: row.label,
                eps: formatNumber(row.eps),
                events: formatNumber(row.eventsTotal),
                last: row.lastSeenAt === null ? null : formatTimestamp(row.lastSeenAt),
              },
            }))}
            rowLink={(row) => ({
              href: drilldownHash({
                timeRange: recentRange(DRILLDOWN_SECONDS),
                scope: { ...EMPTY_SCOPE, deviceTypes: [Number(row.key)] },
              }),
              label: '로그',
            })}
            rowActions={(row) => {
              const found = rows.find((entry) => String(entry.deviceType) === row.key);
              if (found === undefined) return null;
              const badge = STATE_BADGE[found.state];
              return <StatusBadge tone={badge.tone} label={badge.label} />;
            }}
            empty={
              <EmptyState
                icon="shield"
                title="들어오는 보안 장비 로그가 없다"
                detail="방화벽·IPS·DDoS 장비가 리스너로 로그를 보내면 유형별로 여기 보인다."
              />
            }
          />
        </Card>
      </div>
    </Page>
  );
}
