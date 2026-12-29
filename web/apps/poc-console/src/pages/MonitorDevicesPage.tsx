/**
 * Monitor › 장비 상태 (`/monitor/devices`) — 모든 장비의 상태를 **한 표**에(J43, MO-G1): 정상·경고·장애·끊김, 문제 있는 것이 위로.
 *
 * 상태 = 수신(`GET /api/v1/devices/status`) + 장비가 로그로 보낸 상태(최근 15분 CPU·메모리, metrics 로그) + 열린 알람(대상이 장비).
 * 판정 규칙은 `monitor/device-health.ts`가 한 곳에 둔다.
 *
 * - 갱신: 수신 5초, 알람·자원 10초(MO-K1 "10초 이내"). 숨은 탭에서도 같은 주기다(브라우저가 타이머를 늦춘다).
 * - 행을 누르면 **오른쪽 패널**에 그 장비의 상세(지금 상태와 이유 · 수신량 추이 평소 대비 · 이벤트 추이 · 상위 공격·차단 · 최근 알람)가
 *   열린다. 화면을 떠나지 않는다(MO-R4, J36 목록 + 오른쪽 상세). `↑` `↓`로 패널을 연 채 다음 장비를 본다.
 * - 주소 `?device=<번호>`로 들어오면 그 장비의 패널을 바로 연다 — 통합 모니터링의 끊긴 장비 목록에서 한 번 눌러 여기로 오고,
 *   패널 첫 칸이 원인이다(MO-K3 "클릭 2번 이내").
 * - 자원을 못 읽으면(저장소에 metrics가 없음·질의 실패) 자원 칸은 "—"이고 자원 조건을 보지 않는다 — 0으로 그리지 않는다.
 */
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { BACKGROUND_HEADERS, formatNumber, formatTimestamp, listAlerts, listDeviceReceiveStatus, listDeviceTypes, listUnregisteredSources } from '@web/api-client';
import { Button, Card, DataTable, EmptyState, Page, ProblemView, SegmentedControl, StatTile, StatusBadge, ToolbarSlot, useTableColumns, type TableColumn } from '@web/design-system';
import { PATHS } from '@web/shell';
import { deviceLogsHref } from '../devices/links.ts';
import { useRequest } from '../hooks/useRequest.ts';
import { lastReceived } from '../monitor/device-reception.ts';
import { UNREGISTERED_HREF, deviceTypeLabel } from '../devices/model.ts';
import { stats } from '../alerts/data.ts';
import { DevicePanel } from '../monitor/DevicePanel.tsx';
import { ListPanelHost } from './ListPanel.tsx';
import {
  HEALTH_LABELS,
  HEALTH_RANK,
  HEALTH_TONES,
  RESOURCE_WINDOW_MS,
  alertsByDevice,
  deviceFromHash,
  healthRows,
  matchesFilter,
  resourcesByDevice,
  summarizeHealth,
  type DeviceHealth,
} from '../monitor/device-health.ts';
import '../monitor/monitor.css';

const STATUS_POLL_MS = 5_000;
/** 알람·자원 갱신(MO-K1 10초 이내). */
const DETAIL_POLL_MS = 10_000;
const OPEN_ALERT_LIMIT = 500;

type Filter = 'all' | 'problem' | DeviceHealth;

const KEEP = { keepDataOnError: true } as const;

/** 실패 시각 hh:mm:ss(브라우저 시간대 — 화면을 보는 사람의 시계와 맞춘다). */
function clockOf(ms: number): string {
  const at = new Date(ms);
  return [at.getHours(), at.getMinutes(), at.getSeconds()].map((part) => String(part).padStart(2, '0')).join(':');
}

/**
 * 장비 상태 표의 열. 아홉 열 모두 기본으로 보인다 — 숫자 열이 좁아 1440 폭에서도 가로 스크롤이 없고, CPU·메모리는 이 화면이 보는 상태 그 자체다.
 * 상태는 나쁜 순위(`HEALTH_RANK`)로 정렬한다 — 오름차순이 "문제 있는 것이 위로"다. 칸 글은 거르기·묶기가 읽는 값이다.
 */
const HEALTH_COLUMNS: readonly TableColumn[] = [
  { key: 'health', label: '상태', sortBy: 'health_rank', render: (value, row) => <StatusBadge tone={HEALTH_TONES[row.values.health_code as DeviceHealth]} label={String(value)} /> },
  { key: 'name', label: '장비' },
  { key: 'type', label: '장비 유형' },
  { key: 'eps', label: 'EPS', numeric: true, sortBy: 'eps_n' },
  { key: 'last', label: '마지막 수신' },
  { key: 'cpu', label: 'CPU', numeric: true, title: '최근 15분 최고', sortBy: 'cpu_n' },
  { key: 'memory', label: '메모리', numeric: true, title: '최근 15분 최고', sortBy: 'memory_n' },
  { key: 'alerts', label: '열린 알람', numeric: true, sortBy: 'alerts_n' },
  { key: 'reason', label: '원인' },
];

export function MonitorDevicesPage() {
  // 장비 목록은 다 받는다(1000대 상한 안) — 열 거르기를 켠다. 상태·유형으로 묶어 본다.
  const cols = useTableColumns('monitor-devices', HEALTH_COLUMNS, { groupable: true });
  // 폴링하는 값은 실패해도 마지막 값을 남긴다(KEEP) — 한 번의 실패로 장애 장비가 '정상'으로, 표가 '불러오는 중'으로 떨어지지 않게.
  const status = useRequest(useCallback((signal: AbortSignal) => listDeviceReceiveStatus({ limit: 1000 }, { signal, headers: BACKGROUND_HEADERS }), []), KEEP);
  const unregistered = useRequest(useCallback((signal: AbortSignal) => listUnregisteredSources({ limit: 1 }, { signal, headers: BACKGROUND_HEADERS }), []), KEEP);
  const types = useRequest(useCallback((signal: AbortSignal) => listDeviceTypes({}, { signal }), []));
  const alerts = useRequest(
    useCallback((signal: AbortSignal) => listAlerts({ handlingStates: ['new', 'acknowledged', 'assigned'], limit: OPEN_ALERT_LIMIT }, { signal, headers: BACKGROUND_HEADERS }), []),
    KEEP,
  );
  const resources = useRequest(
    useCallback((signal: AbortSignal) => {
      const now = Date.now();
      return stats(
        { op: 'eq', field: 'category', value: { type: 'string', value: 'metrics' } },
        { fromMs: now - RESOURCE_WINDOW_MS, toMs: now },
        {
          kind: 'group_by',
          fields: ['device_id'],
          metrics: [
            { op: 'max', field: 'cpu_usage', alias: 'cpu_max' },
            { op: 'max', field: 'memory_usage', alias: 'memory_max' },
          ],
          sort: [{ key: 'cpu_max', order: 'desc' }],
          limit: 1000,
        },
        signal,
      );
    }, []),
    KEEP,
  );
  const { run: runStatus } = status;
  const { run: runUnregistered } = unregistered;
  const { run: runTypes } = types;
  const { run: runAlerts } = alerts;
  const { run: runResources } = resources;
  const refreshStatus = useCallback(() => {
    void runStatus();
    void runUnregistered();
  }, [runStatus, runUnregistered]);
  const refreshDetail = useCallback(() => {
    void runAlerts();
    void runResources();
  }, [runAlerts, runResources]);

  useEffect(() => {
    void runTypes();
    refreshStatus();
    refreshDetail();
    const fast = setInterval(refreshStatus, STATUS_POLL_MS);
    const slow = setInterval(refreshDetail, DETAIL_POLL_MS);
    return () => {
      clearInterval(fast);
      clearInterval(slow);
    };
  }, [refreshStatus, refreshDetail, runTypes]);

  const data = status.data;
  const staleAfter = data?.stale_after_seconds ?? 300;
  const alertMap = useMemo(() => alertsByDevice(alerts.data?.alerts ?? []), [alerts.data]);
  // 자원을 한 번도 못 읽었으면 `null`(자원 조건을 보지 않는다). 읽은 뒤 실패하면 마지막 값을 쓴다(KEEP).
  // 알람·수신도 같다 — 실패 사실은 툴바의 '갱신 실패 hh:mm'으로 알린다.
  const resourceMap = useMemo(() => (resources.data === null ? null : resourcesByDevice(resources.data)), [resources.data]);
  const rows = useMemo(() => healthRows(data?.devices ?? [], alertMap, resourceMap, staleAfter), [data, alertMap, resourceMap, staleAfter]);
  const summary = summarizeHealth(rows);
  const problems = summary.down + summary.stale + summary.warning;
  const unregisteredTotal = unregistered.data?.counters.total ?? null;
  const typeList = types.data?.device_types ?? [];
  const errors = [status.error, unregistered.error].filter((error) => error !== null);

  const [filter, setFilter] = useState<Filter>('all');
  const shown = rows.filter((row) => matchesFilter(row, filter));

  // 열린 패널: 주소 `?device=`로 들어왔으면 그 장비(목록을 받은 뒤 한 번만).
  const [selected, setSelected] = useState<number | null>(null);
  const fromHash = useRef<number | null>(deviceFromHash(globalThis.location?.hash ?? ''));
  useEffect(() => {
    if (fromHash.current === null || data === null) return;
    if (data.devices.some((device) => device.device_id === fromHash.current)) setSelected(fromHash.current);
    fromHash.current = null;
  }, [data]);
  const selectedRow = selected === null ? undefined : rows.find((row) => row.device.device_id === selected);
  const open = selectedRow !== undefined;

  const total = (value: number) => (data === null ? null : formatNumber(value));

  return (
    <ListPanelHost open={open}>
      <Page
        toolbar={
          <>
            <ToolbarSlot>
              <span className="ds-text-muted">
                {data === null ? '불러오는 중' : `${formatTimestamp(data.collected_at)} 기준 · 수신 ${STATUS_POLL_MS / 1000}초·알람·자원 ${DETAIL_POLL_MS / 1000}초마다 갱신 · 끊김 기준 장비별(평소 간격으로 배운 기준, 기본 ${formatNumber(staleAfter)}초)`}
              </span>
              {data?.history_available === false && <StatusBadge tone="warning" label="일 요약 못 읽음" title="ClickHouse 일 요약을 읽지 못해 '마지막으로 받은 날'이 비었다." />}
              {status.errorAt !== null && data !== null && (
                <StatusBadge tone="warning" label={`수신 갱신 실패 ${clockOf(status.errorAt)}`} title="수신 상태를 다시 읽지 못했다. 표는 위 기준 시각의 마지막 값이다." />
              )}
              {alerts.errorAt !== null &&
                (alerts.data === null ? (
                  <StatusBadge tone="warning" label="알람 못 읽음" title="열린 알람을 읽지 못해 알람 조건을 보지 않았다." />
                ) : (
                  <StatusBadge tone="warning" label={`알람 갱신 실패 ${clockOf(alerts.errorAt)}`} title="열린 알람을 다시 읽지 못했다. 마지막으로 읽은 알람으로 판정한다." />
                ))}
              {resources.errorAt !== null &&
                (resources.data === null ? (
                  <StatusBadge tone="neutral" label="자원 못 읽음" title="장비 상태 로그(metrics)를 읽지 못해 CPU·메모리 조건을 보지 않았다." />
                ) : (
                  <StatusBadge tone="warning" label={`자원 갱신 실패 ${clockOf(resources.errorAt)}`} title="CPU·메모리를 다시 읽지 못했다. 마지막으로 읽은 값으로 판정한다." />
                ))}
            </ToolbarSlot>
            <ToolbarSlot end>
              <Button
                variant="secondary"
                icon="refresh-cw"
                onClick={() => {
                  refreshStatus();
                  refreshDetail();
                }}
              >
                새로 고침
              </Button>
            </ToolbarSlot>
          </>
        }
        status={errors.length > 0 ? errors.map((error, at) => <ProblemView key={at} error={error} />) : undefined}
      >
        <section className="ds-grid ds-grid--tiles-5" aria-label="장비 상태 요약">
          <StatTile kpi label="장애" value={total(summary.down)} tone={summary.down > 0 ? 'critical' : 'neutral'} toneLabel={summary.down > 0 ? '장애' : undefined} hint="장비가 대상인 심각·치명 알람이 열려 있거나 CPU·메모리 95% 이상" />
          <StatTile kpi label="끊김" value={total(summary.disconnected)} tone={summary.disconnected > 0 ? 'serious' : 'neutral'} toneLabel={summary.disconnected > 0 ? '끊김' : undefined} hint="받은 적이 있는데 그 장비의 끊김 기준(평소 간격으로 배운 기준, 없으면 기본) 동안 안 들어온 장비 — 알람 '장비 로그 끊김'·Dashboard·보고서와 같은 기준. 심각 알람이 함께 있어 상태가 장애인 장비도 센다." />
          <StatTile kpi label="받은 적 없음" value={total(summary.never)} hint="등록 뒤 아직 한 줄도 안 온 장비. 끊김이 아니라 따로 센다 — 수신 설정(출발지 IP·호스트 이름)을 확인한다." />
          <StatTile kpi label="경고" value={total(summary.warning)} tone={summary.warning > 0 ? 'warning' : 'neutral'} toneLabel={summary.warning > 0 ? '경고' : undefined} hint="열린 알람이 있거나 CPU·메모리 80% 이상" />
          <StatTile
            kpi
            label="정상"
            value={total(summary.ok)}
            hint={[
              summary.unknown > 0 ? `모름 ${formatNumber(summary.unknown)}대(ingest 지표 없음 — 끊김이 아니다)` : null,
              unregisteredTotal !== null && unregisteredTotal > 0 ? `미등록 출발지 ${formatNumber(unregisteredTotal)}곳` : null,
            ]
              .filter((line) => line !== null)
              .join(' · ') || undefined}
            href={unregisteredTotal !== null && unregisteredTotal > 0 ? UNREGISTERED_HREF : undefined}
            hrefLabel="미등록 출발지 보기"
          />
        </section>
        <div className="ds-g12">
          <Card
            list
            span={12}
            title="장비 상태"
            meta={problems > 0 ? `문제 ${formatNumber(problems)}대 — 위로` : '문제 있는 것이 위로'}
            actions={
              <SegmentedControl
                ariaLabel="상태로 거르기"
                value={filter}
                onChange={setFilter}
                options={[
                  { value: 'all', label: `전체 ${formatNumber(rows.length)}` },
                  { value: 'problem', label: `문제 ${formatNumber(problems)}` },
                  { value: 'down', label: `장애 ${formatNumber(summary.down)}` },
                  { value: 'stale', label: `끊김 ${formatNumber(summary.disconnected)}` },
                  { value: 'warning', label: `경고 ${formatNumber(summary.warning)}` },
                  { value: 'ok', label: `정상 ${formatNumber(summary.ok)}` },
                ]}
              />
            }
            hint="상태 = 수신 + 장비가 로그로 보낸 상태(최근 15분 CPU·메모리 최고) + 장비가 대상인 열린 알람. 장애 > 끊김 > 경고 > 모름 > 받은 적 없음 > 정상 순으로 가장 나쁜 것 하나다. 행을 누르면 오른쪽에 그 장비의 상세(원인·수신량 평소 대비·이벤트 추이·상위 공격·차단·최근 알람)가 열린다. 마지막 수신은 server가 ingest 지표로 모은 시각이다. 삭제한 장비는 보이지 않는다."
          >
            <DataTable
              label="장비 상태"
              columns={cols.columns}
              sort={cols.sort}
              onSortChange={cols.onSortChange}
              onReorder={cols.onReorder}
              control={cols.control}
              rows={shown.map((row) => ({
                key: String(row.device.device_id),
                values: {
                  health: HEALTH_LABELS[row.health],
                  health_code: row.health,
                  health_rank: HEALTH_RANK[row.health],
                  name: row.device.name,
                  type: deviceTypeLabel(typeList, row.device.device_type_code),
                  // 모르는 EPS는 0이 아니다(common.yaml §6) — 빈칸으로 둔다.
                  eps: row.device.eps == null ? null : formatNumber(row.device.eps),
                  eps_n: row.device.eps ?? null,
                  last: lastReceived(row.device, formatTimestamp),
                  cpu: row.resources?.cpu == null ? null : `${row.resources.cpu.toFixed(0)}%`,
                  cpu_n: row.resources?.cpu ?? null,
                  memory: row.resources?.memory == null ? null : `${row.resources.memory.toFixed(0)}%`,
                  memory_n: row.resources?.memory ?? null,
                  alerts: row.alerts.open === 0 ? null : formatNumber(row.alerts.open),
                  alerts_n: row.alerts.open === 0 ? null : row.alerts.open,
                  // 가장 나쁜 이유 하나 + 더 있으면 개수(나머지는 옆 패널 첫 칸).
                  reason: row.reasons.length === 0 ? null : row.reasons.length === 1 ? row.reasons[0] : `${row.reasons[0]} 외 ${row.reasons.length - 1}`,
                },
              }))}
              onRowSelect={(row) => setSelected(Number(row.key))}
              selectedKey={selected === null ? null : String(selected)}
              rowLink={(row) => ({
                // 그 장비(device_id) + 받은 시각 최근 15분 — System › 장비와 같은 링크(J45).
                href: deviceLogsHref(Number(row.key)),
                label: '로그',
              })}
              empty={
                rows.length > 0 ? (
                  <EmptyState icon="shield" title="이 상태의 장비가 없다" detail="위 거르기를 전체로 바꾼다." />
                ) : (
                  <EmptyState icon="shield" title="등록한 장비가 없다" detail="System › 장비에서 방화벽·IPS·DDoS 장비를 등록하면 장비별 상태가 여기 보인다.">
                    <a className="ds-button ds-button--secondary" href={`#${PATHS.devices}`}>
                      장비 등록
                    </a>
                  </EmptyState>
                )
              }
            />
          </Card>
        </div>
      </Page>
      {selectedRow !== undefined && (
        <DevicePanel
          key={selectedRow.device.device_id}
          row={selectedRow}
          typeLabel={deviceTypeLabel(typeList, selectedRow.device.device_type_code)}
          staleAfterSeconds={staleAfter}
          lastReceived={lastReceived(selectedRow.device, formatTimestamp)}
          onClose={() => setSelected(null)}
        />
      )}
    </ListPanelHost>
  );
}
