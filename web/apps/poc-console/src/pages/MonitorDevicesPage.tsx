/**
 * Monitor › Devices (`/monitor/devices`, J10 → J11) — 보안 장비별 "로그가 들어오고 있나"(상태·EPS·마지막 수신).
 *
 * **장비 단위**다(J11). 값은 server의 `GET /api/v1/devices/status`(IC-R10)이고 5초마다 다시 읽는다(ops-metrics.yaml 권고 주기).
 * 마지막 수신 시각은 server 기준이라 화면을 새로 고쳐도 남는다(J10의 "이 화면이 본 시각"을 대신한다).
 * 미등록 출발지 수는 System › Devices의 미등록 표로 내려간다. 행의 "로그"는 그 장비 유형의 최근 15분 검색으로 내려간다(P2 —
 * 검색 범위에 장비 번호 조건이 아직 없다).
 */
import { useCallback, useEffect } from 'react';
import { formatNumber, formatTimestamp, listDeviceReceiveStatus, listDeviceTypes, listUnregisteredSources } from '@web/api-client';
import { Button, Card, DataTable, EmptyState, Page, ProblemView, StatTile, StatusBadge, ToolbarSlot, type StatusTone } from '@web/design-system';
import { PATHS } from '@web/shell';
import { EMPTY_SCOPE } from '../search/query.ts';
import { drilldownHash, recentRange } from '../context/console-context.ts';
import { useRequest } from '../hooks/useRequest.ts';
import { lastReceived, receptionRows, summarize } from '../monitor/device-reception.ts';
import { RECEIVE_STATE_LABELS, UNREGISTERED_HREF, deviceTypeLabel } from '../devices/model.ts';
import '../monitor/monitor.css';

const DRILLDOWN_SECONDS = 900;
const POLL_MS = 5_000;

const STATE_TONES: Record<keyof typeof RECEIVE_STATE_LABELS, StatusTone> = {
  receiving: 'good',
  stale: 'warning',
  never: 'neutral',
  unknown: 'neutral',
};

export function MonitorDevicesPage() {
  const status = useRequest(useCallback((signal: AbortSignal) => listDeviceReceiveStatus({ limit: 1000 }, { signal }), []));
  const unregistered = useRequest(useCallback((signal: AbortSignal) => listUnregisteredSources({ limit: 1 }, { signal }), []));
  const types = useRequest(useCallback((signal: AbortSignal) => listDeviceTypes({}, { signal }), []));
  const { run: runStatus } = status;
  const { run: runUnregistered } = unregistered;
  const { run: runTypes } = types;
  const refresh = useCallback(() => {
    void runStatus();
    void runUnregistered();
  }, [runStatus, runUnregistered]);

  useEffect(() => {
    void runTypes();
    refresh();
    const timer = setInterval(refresh, POLL_MS);
    return () => clearInterval(timer);
  }, [refresh, runTypes]);

  const data = status.data;
  const rows = receptionRows(data?.devices ?? []);
  const summary = summarize(rows);
  const unregisteredTotal = unregistered.data?.counters.total ?? null;
  const typeList = types.data?.device_types ?? [];
  const errors = [status.error, unregistered.error].filter((error) => error !== null);

  return (
    <Page
      toolbar={
        <>
          <ToolbarSlot>
            <span className="ds-text-muted">
              {data === null ? '불러오는 중' : `${formatTimestamp(data.collected_at)} 기준 · ${POLL_MS / 1000}초마다 갱신 · 끊김 기준 ${formatNumber(data.stale_after_seconds)}초`}
            </span>
            {data?.history_available === false && <StatusBadge tone="warning" label="일 요약 못 읽음" title="ClickHouse 일 요약을 읽지 못해 '마지막으로 받은 날'이 비었다." />}
          </ToolbarSlot>
          <ToolbarSlot end>
            <Button variant="secondary" icon="refresh-cw" onClick={refresh}>
              새로 고침
            </Button>
          </ToolbarSlot>
        </>
      }
      status={errors.length > 0 ? errors.map((error, at) => <ProblemView key={at} error={error} />) : undefined}
    >
      <section className="ds-grid ds-grid--tiles-4" aria-label="장비 수신 요약">
        <StatTile
          kpi
          label="수신 중인 장비"
          value={data === null ? null : formatNumber(summary.receiving)}
          hint={summary.eps === null ? undefined : `합계 ${formatNumber(summary.eps)} EPS`}
        />
        <StatTile
          kpi
          label="끊긴 장비"
          value={data === null ? null : formatNumber(summary.stale)}
          tone={summary.stale > 0 ? 'warning' : 'neutral'}
          toneLabel={summary.stale > 0 ? '끊김' : undefined}
          hint={summary.unknown > 0 ? `모름 ${formatNumber(summary.unknown)}대(ingest 지표 없음)` : undefined}
        />
        <StatTile kpi label="받은 적 없는 장비" value={data === null ? null : formatNumber(summary.never)} href={`#${PATHS.devices}`} hrefLabel="장비 등록 보기" />
        <StatTile
          kpi
          label="미등록 장비"
          value={unregisteredTotal === null ? null : formatNumber(unregisteredTotal)}
          tone={unregisteredTotal !== null && unregisteredTotal > 0 ? 'warning' : 'neutral'}
          toneLabel={unregisteredTotal !== null && unregisteredTotal > 0 ? '등록 필요' : undefined}
          href={UNREGISTERED_HREF}
          hrefLabel="미등록 출발지 보기"
        />
      </section>
      <div className="ds-g12">
        <Card
          span={12}
          title="장비별 수신"
          meta="끊긴 것이 위로"
          hint="마지막 수신은 server가 ingest 지표로 모은 시각이다. server·ingest를 다시 띄운 뒤 아직 받지 않았으면 일 요약의 날짜를 보인다. 끊김 = 받은 적이 있는데 기준 시간 동안 안 들어왔다. 모름 = ingest 지표를 못 받는 중(끊김이 아니다). 삭제한 장비는 보이지 않는다."
        >
          <DataTable
            columns={[
              { key: 'name', label: '장비' },
              { key: 'type', label: '장비 유형' },
              { key: 'eps', label: 'EPS', numeric: true },
              { key: 'last', label: '마지막 수신' },
            ]}
            rows={rows.map((row) => ({
              key: String(row.device_id),
              values: {
                name: row.name,
                type: deviceTypeLabel(typeList, row.device_type_code),
                // 모르는 EPS는 0이 아니다(common.yaml §6) — 빈칸으로 둔다.
                eps: row.eps == null ? null : formatNumber(row.eps),
                last: lastReceived(row, formatTimestamp),
              },
            }))}
            rowLink={(row) => {
              const found = rows.find((entry) => String(entry.device_id) === row.key);
              return {
                href: drilldownHash({
                  timeRange: recentRange(DRILLDOWN_SECONDS),
                  scope: { ...EMPTY_SCOPE, deviceTypes: found === undefined ? [] : [found.device_type_code] },
                }),
                label: '로그',
              };
            }}
            rowActions={(row) => {
              const found = rows.find((entry) => String(entry.device_id) === row.key);
              if (found === undefined) return null;
              return <StatusBadge tone={STATE_TONES[found.state]} label={RECEIVE_STATE_LABELS[found.state]} />;
            }}
            empty={
              <EmptyState icon="shield" title="등록한 장비가 없다" detail="System › Devices에서 방화벽·IPS·DDoS 장비를 등록하면 장비별 수신 상태가 여기 보인다.">
                <a className="ds-button ds-button--secondary" href={`#${PATHS.devices}`}>
                  장비 등록
                </a>
              </EmptyState>
            }
          />
        </Card>
      </div>
    </Page>
  );
}
