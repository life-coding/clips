/**
 * ② 알람 옆 패널(core-flow §2 ②, 시안 02·05): 머리(심각도·이름·조건·처리·담당·룰·실시간/주기·억제) + 탭(요약·근거 로그·처리 기록).
 *
 * - 요약 "무슨 일인가": 누가·어디로·얼마나·언제부터·어디서 봄. 개체 값은 파란 글자(패널이 그 개체로), 장비는 범주(목록 거르기).
 * - 주의 상자(CF-D13, S30): server가 근거 범위에서 룰 콘텐츠의 주의 질문으로 센 한 줄(`AlertDetail.caution`)을 글자 그대로 보인다.
 *   `null`(질문 없음·건수 미만·계산 실패)이면 상자를 그리지 않는다. 화면은 무엇을 셀지 모른다(ADR-0009).
 * - 근거 로그: 대상 + 묶음 키 값 조건으로 읽고 **드문 처분 먼저**(차단 알람 옆의 허용). 행 = 원본·앞뒤(이 패널 안).
 * - 처리 기록: 처리 단계(사람)와 조건(엔진)을 따로, 기록은 시간선(발생·통지·사람의 처리·메모). 고치지 않고 덧붙인다.
 */
import { useMemo } from 'react';
import {
  getAlert,
  getAlertRule,
  type AlertDetail,
  type AlertRule,
  type LogRow,
  type ManualResolutionReason,
  type NotificationRecord,
} from '@web/api-client';
import { sanitizeCell } from '@web/design-system';
import { PATHS } from '@web/shell';
import { search, stats, useAsync } from './data.ts';
import {
  HANDLING_LABEL,
  MANUAL_REASONS,
  REASON_LABEL,
  actionLabel,
  andNode,
  chooseInterval,
  clock,
  clockWithDay,
  contextFilter,
  durationMs,
  durationText,
  elapsed,
  entityOfField,
  fillSeries,
  formatCount,
  isInternalIp,
  rareFirst,
  relatedAlerts,
  eqNode,
  type IrNode,
} from './model.ts';
import { Action, CellState, Condition, DeviceValue, EntityValue, Handling, Severity, deviceNameOf, useAlertScreen } from './parts.tsx';
import { searchLink } from './links.ts';

/** 무거운 칸(집계)은 진행 중 알람에서 이 간격으로만 다시 읽는다 — 5초 폴링마다 집계를 다시 돌리지 않게. */
const HEAVY_REFRESH_MS = 15_000;
/** 근거 로그 칸에 보일 줄 수(시안 5줄)와 그중 드문 처분 몫. */
const EVIDENCE_ROWS = 5;
const RARE_ROWS = 2;

export type AlertTabId = 'summary' | 'evidence' | 'history';

export interface AlertPanelProps {
  readonly alertId: string;
  readonly tab: AlertTabId;
  readonly resolving: boolean;
  readonly onTab: (tab: AlertTabId) => void;
  /** 바뀌면 상세를 다시 읽는다(처리 뒤). */
  readonly version: number;
  readonly memo: string;
  readonly onResolve: (reason: ManualResolutionReason) => void;
  readonly onReopen: () => void;
}

export function useAlertDetail(alertId: string, version: number) {
  const screen = useAlertScreen();
  const listed = screen.alerts.find((alert) => alert.id === alertId);
  // 목록의 알람이 바뀌면(건수·마지막·처리) 상세도 다시 읽는다 — 실시간으로 오르는 건수가 패널에도 보이게.
  const key = `${alertId}|${listed?.updated_at ?? ''}|${listed?.last_at ?? ''}|${listed?.handling_state ?? ''}|${version}`;
  const state = useAsync<AlertDetail>(key, (signal) => getAlert(alertId, { signal }));
  // useAsync는 key가 바뀌어도(또는 실패해도) 앞 값을 남긴다. 다른 알람으로 바꾼 직후 앞 알람의 상세를 내주면
  // 머리·본문이 앞 알람으로 보이고 처리 단추가 앞 알람에 적용된다 — 이 알람의 상세가 아니면 아직 없는 것으로 본다.
  return state.data !== null && state.data.id !== alertId ? { ...state, data: null } : state;
}

export function AlertPanelHead({ detail, rule }: { readonly detail: AlertDetail; readonly rule: AlertRule | null }) {
  const screen = useAlertScreen();
  return (
    <>
      <div className="al-panel__title">
        <Severity value={detail.severity} onFilter={() => screen.addPill({ kind: 'severity', value: detail.severity })} />
        <h2>{sanitizeCell(detail.rule_title)}</h2>
      </div>
      <div className="al-small al-sec" style={{ marginTop: 2 }}>
        <Condition value={detail.condition_state} /> · <Handling alert={detail} /> · 담당{' '}
        {detail.assignee === null || detail.assignee === undefined ? '없음' : sanitizeCell(detail.assignee.display_name ?? detail.assignee.id)} · 룰{' '}
        {/* 룰 설정으로(J41) — 새 탭이 아니라 같은 콘솔의 룰 옆 패널. 임계·억제를 바로 고친다. */}
        <a className="al-mono" href={`#${PATHS.alertRules}?rule=${encodeURIComponent(detail.rule_id)}`} title="이 룰의 설정 — System › 알람 룰">
          {sanitizeCell(detail.rule_id)}
        </a>{' '}
        <KindTag kind={detail.kind} />{' '}
        {rule !== null && <span className="al-tag">억제 {durationText(rule.suppress)}</span>}
        {detail.in_maintenance && <span className="al-tag">유지보수 창 — 통지 안 함</span>}
        {detail.late_evaluated && <span className="al-tag al-tag--warn">늦게 판정됨</span>}
      </div>
    </>
  );
}

/** 실시간 5초 · 주기 30초 · 장애(AL-D16·AL-D22). */
function KindTag({ kind }: { readonly kind: AlertDetail['kind'] }) {
  const text = kind === 'realtime' ? '실시간 5초' : kind === 'periodic' ? '주기 30초' : '장애 5초';
  return <span className="al-tag">{text}</span>;
}

export function AlertPanelTabs({ tab, onTab, historyCount }: { readonly tab: AlertTabId; readonly onTab: (tab: AlertTabId) => void; readonly historyCount: number }) {
  const tabs: readonly [AlertTabId, string][] = [
    ['summary', '요약'],
    ['evidence', '근거 로그'],
    ['history', `처리 기록 ${historyCount}`],
  ];
  return (
    <div className="al-tabs" role="tablist" aria-label="알람 패널 탭" style={{ marginTop: 6 }}>
      {tabs.map(([id, label]) => (
        <button key={id} type="button" role="tab" aria-selected={tab === id} onClick={() => onTab(id)}>
          {label}
        </button>
      ))}
    </div>
  );
}

export function useAlertRule(ruleId: string | null) {
  return useAsync<AlertRule>(ruleId, (signal) => getAlertRule(ruleId ?? '', { signal }));
}

/** 처리 기록 줄 수: 발생 1 + 통지(채널마다 한 줄) + 사람·엔진 활동. */
export function historyCount(detail: AlertDetail): number {
  return 1 + new Set(detail.notifications.map((record) => record.channel_id)).size + detail.activities_total;
}

export function AlertPanelBody({ detail, rule, tab, resolving, onTab, memo, onResolve, onReopen }: { readonly detail: AlertDetail; readonly rule: AlertRule | null } & Omit<AlertPanelProps, 'alertId' | 'version'>) {
  if (tab === 'evidence') return <EvidenceTab detail={detail} />;
  if (tab === 'history') return <HistoryTab detail={detail} rule={rule} resolving={resolving} memo={memo} onResolve={onResolve} onReopen={onReopen} />;
  return <SummaryTab detail={detail} rule={rule} onTab={onTab} />;
}

// ---------------------------------------------------------------- 요약

/** 근거 구간: 진행 중이면 지금까지(15초 격자). 해소됐으면 알람이 준 구간 그대로. */
function evidenceRange(detail: AlertDetail, nowMs: number): { fromMs: number; toMs: number; field: 'recv_time' } {
  const fromMs = Date.parse(detail.evidence.time_range.from);
  const given = Date.parse(detail.evidence.time_range.to);
  const live = detail.condition_state === 'active' ? Math.ceil(nowMs / HEAVY_REFRESH_MS) * HEAVY_REFRESH_MS : given;
  return { fromMs, toMs: Math.max(given, live), field: 'recv_time' };
}

/** CF-D13 주의 상자. 문장은 server가 채운 것을 텍스트로만 넣는다(HTML로 해석하지 않는다 — coding-rules §3.2). */
function Caution({ caution }: { readonly caution: AlertDetail['caution'] }) {
  if (caution === null) return null;
  const range = { fromMs: Date.parse(caution.time_range.from), toMs: Date.parse(caution.time_range.to), field: 'recv_time' as const };
  return (
    <div className="al-callout" data-slot="cf-d13-callout" role="note" aria-label="주의">
      <b>주의</b> {caution.text}{' '}
      <a className="al-small" href={searchLink(caution.filter as IrNode, range)}>
        {formatCount(caution.count)}건 검색에서 열기 ↗
      </a>
    </div>
  );
}

function SummaryTab({ detail, rule, onTab }: { readonly detail: AlertDetail; readonly rule: AlertRule | null; readonly onTab: (tab: AlertTabId) => void }) {
  const screen = useAlertScreen();
  const range = evidenceRange(detail, screen.nowMs);
  const evidenceFilter = detail.evidence.filter as IrNode | null;
  const rangeKey = `${detail.id}|${range.fromMs}|${range.toMs}`;
  const hasLogs = evidenceFilter !== null;

  // 얼마나: 처분별 건수(근거 조건).
  const byAction = useAsync(hasLogs ? `act|${rangeKey}` : null, (signal) =>
    stats(evidenceFilter, range, { kind: 'group_by', fields: ['action'], metrics: [{ op: 'count', alias: 'n' }], sort: [{ key: 'n', order: 'desc' }], limit: 10 }, signal),
  );
  // 어디로: 목적지·포트.
  const targets = useAsync(hasLogs ? `dst|${rangeKey}` : null, (signal) =>
    stats(evidenceFilter, range, { kind: 'group_by', fields: ['dst_ip', 'dst_port'], metrics: [{ op: 'count', alias: 'n' }], sort: [{ key: 'n', order: 'desc' }], limit: 200 }, signal),
  );
  // 분당 그림: 알람 앞 4분 ~ 지금.
  const chartFrom = Date.parse(detail.first_at) - 4 * 60_000;
  const chartTo = Math.max(range.toMs, Date.parse(detail.last_at) + 60_000);
  const interval = chooseInterval(chartTo - chartFrom, 30);
  const series = useAsync(hasLogs ? `ser|${rangeKey}|${interval.text}` : null, (signal) =>
    stats(evidenceFilter, { fromMs: chartFrom, toMs: chartTo, field: 'recv_time' }, { kind: 'time_series', interval: interval.text, metrics: [{ op: 'count', alias: 'n' }] }, signal),
  );

  const actionCounts = new Map((byAction.data ?? []).map((row) => [String(row['action'] ?? ''), Number(row['n'] ?? 0)] as const));
  const evidenceTotal = [...actionCounts.values()].reduce((sum, n) => sum + n, 0);
  const points = new Map((series.data ?? []).map((row) => [Date.parse(String(row['bucket_start'])), Number(row['n'] ?? 0)] as const));
  const bars = fillSeries(points, chartFrom, chartTo, interval.ms);
  const peak = bars.reduce((max, bar) => Math.max(max, bar.value), 0);
  const thresholdWindow = durationMs(rule?.threshold?.window);
  const firstMs = Date.parse(detail.first_at);
  const lastMs = Date.parse(detail.last_at);
  const active = detail.condition_state === 'active';

  const groupValues = new Set(detail.group_values.map((group) => group.value));
  const related = relatedAlerts(screen.alerts, groupValues, detail.id);

  return (
    <>
      <div className="al-sect" style={{ marginTop: 4 }}>
        <h3>무슨 일인가</h3>
        <dl className="al-w4">
          <dt>누가</dt>
          <dd>
            <Who detail={detail} />
          </dd>
          {hasLogs && (
            <>
              <dt>어디로</dt>
              <dd>
                <CellState title="어디로" loading={targets.loading} error={targets.error} hasData={targets.data !== null} retry={targets.retry} lines={1}>
                  <Where rows={targets.data ?? []} />
                </CellState>
              </dd>
            </>
          )}
          <dt>얼마나</dt>
          <dd>
            {hasLogs ? (
              <CellState title="얼마나" loading={byAction.loading} error={byAction.error} hasData={byAction.data !== null} retry={byAction.retry} lines={1}>
                {[...actionCounts.entries()].map(([action, n], index) => (
                  <span key={action}>
                    {index > 0 && ' · '}
                    {actionLabel(action)} <b className="al-mono">{formatCount(n)}</b>건
                  </span>
                ))}
                {actionCounts.size === 0 && <span className="al-muted">근거 로그 0건</span>}
                {peak > 0 && interval.ms === 60_000 && (
                  <>
                    {' '}
                    (분당 최대 <span className="al-mono">{formatCount(peak)}</span>
                    {rule?.threshold !== null && rule?.threshold !== undefined && (
                      <>
                        {' '}
                        · 임계 <span className="al-mono">{formatCount(rule.threshold.count_gte)}</span>/{durationText(rule.threshold.window)}
                      </>
                    )}
                    )
                  </>
                )}
              </CellState>
            ) : (
              <span>
                건수 <b className="al-mono">{formatCount(detail.count)}</b>
              </span>
            )}{' '}
            · 발동 <span className="al-mono">{formatCount(detail.fire_count)}</span>회
            {hasLogs && evidenceTotal > 0 && evidenceTotal !== detail.count && <span className="al-muted al-small"> (알람 건수 {formatCount(detail.count)})</span>}
          </dd>
          <dt>언제부터</dt>
          <dd>
            <span className="al-mono">{clockWithDay(detail.first_at, screen.nowMs)}</span>
            {active && <> ({elapsed(screen.nowMs - firstMs)}째)</>} · 마지막 <span className="al-mono">{clock(detail.last_at)}</span> ·{' '}
            {active ? (screen.nowMs - lastMs < 60_000 ? '지금도 들어옴' : `${elapsed(screen.nowMs - lastMs)} 전이 마지막`) : '해소됨'}
          </dd>
          <dt>어디서 봄</dt>
          <dd>
            <Where0 detail={detail} />
          </dd>
        </dl>
        <Caution caution={detail.caution} />
      </div>

      {hasLogs && (
        <div className="al-sect">
          <h3>
            {interval.ms === 60_000 ? '분당' : `${interval.text}당`} 건수
            <span className="al-sect__r al-small al-muted">
              {clock(chartFrom).slice(0, 5)} – {clock(chartTo).slice(0, 5)}
              {thresholdWindow === interval.ms ? ' · 점선 = 임계' : ''}
            </span>
          </h3>
          <CellState title="분당 그림" loading={series.loading} error={series.error} hasData={series.data !== null} retry={series.retry} lines={2}>
            <Bars bars={bars} threshold={thresholdWindow === interval.ms ? (rule?.threshold?.count_gte ?? null) : null} active={active} />
          </CellState>
        </div>
      )}

      <EvidenceRows detail={detail} limit={EVIDENCE_ROWS} onAll={() => onTab('evidence')} />

      {related.length > 0 && (
        <div className="al-sect">
          <h3>같은 개체의 다른 알람</h3>
          <table className="al-logs">
            <tbody>
              {related.slice(0, 5).map((alert) => (
                <tr key={alert.id} className="al-row" tabIndex={0} onClick={() => screen.openAlert(alert.id)} onKeyDown={(event) => event.key === 'Enter' && screen.openAlert(alert.id)}>
                  <td>
                    <Severity value={alert.severity} />
                  </td>
                  <td>
                    {alert.id} {sanitizeCell(alert.rule_title)}
                  </td>
                  <td className="al-mono">{formatCount(alert.fire_count)}</td>
                  <td className="al-mono">{clock(alert.first_at)}~</td>
                  <td>
                    <Handling alert={alert} />
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </>
  );
}

function Who({ detail }: { readonly detail: AlertDetail }) {
  const screen = useAlertScreen();
  if (detail.group_values.length === 0) {
    return detail.scope_type === 'device' ? <DeviceValue id={detail.scope_id} withType /> : <span className="al-sec">{sanitizeCell(detail.scope_name ?? detail.scope_id)}</span>;
  }
  return (
    <>
      {detail.group_values.map((group, index) => {
        const entity = entityOfField(group.field, screen.entities);
        return (
          <span key={`${group.field}=${group.value}`}>
            {index > 0 && <span className="al-muted"> → </span>}
            <EntityValue field={group.field} value={group.value} />
            {entity?.type === 'ip' && (
              <>
                {' '}
                <span className="al-tag">{isInternalIp(group.value) ? '내부' : '외부'}</span>
                {index === 0 && <FirstSeenTag field={group.field} value={group.value} alertFirstAt={detail.first_at} />}
              </>
            )}
          </span>
        );
      })}
    </>
  );
}

/** 보관 기간(90일) 안 처음 본 시각이 알람 하루 전 안이면 "90일 안 처음 본 IP". */
function FirstSeenTag({ field, value, alertFirstAt }: { readonly field: string; readonly value: string; readonly alertFirstAt: string }) {
  const screen = useAlertScreen();
  const entity = entityOfField(field, screen.entities);
  const nowBucket = Math.floor(screen.nowMs / 60_000) * 60_000;
  const filter = entity === null ? null : entityFilterFor(entity, value);
  // 보관 기간(90일) 안 가장 이른 한 줄. 원천 entities의 처음 본 시각(entity_first_seen)은 날 단위라 분 단위 "처음"에는 이른 줄을 쓴다.
  const first = useAsync(filter === null ? null : `first|${field}|${value}|${Math.floor(nowBucket / 600_000)}`, (signal) =>
    search(filter, { fromMs: nowBucket - 90 * 86_400_000, toMs: nowBucket + 60_000 }, { limit: 1, order: 'asc' }, signal).then((rows) => [{ first: rows[0]?.fields['event_time'] ?? null }]),
  );
  const firstSeen = first.data?.[0]?.['first'];
  if (typeof firstSeen !== 'string') return null;
  const fresh = Date.parse(firstSeen) >= Date.parse(alertFirstAt) - 86_400_000;
  return fresh ? (
    <>
      {' '}
      <span className="al-tag al-tag--warn" title={`처음 본 시각 ${clockWithDay(firstSeen, screen.nowMs)}`}>
        90일 안 처음 본 IP
      </span>
    </>
  ) : null;
}

function entityFilterFor(entity: { readonly fields: readonly string[]; readonly type: string }, value: string): IrNode | null {
  const fields = entity.fields.filter((field) => !field.startsWith('entity_'));
  const literal = { type: entity.type as 'ip', value };
  const nodes = fields.map((field) => eqNode(field, literal));
  return nodes.length === 1 ? (nodes[0] ?? null) : nodes.length === 0 ? null : { op: 'or', nodes };
}

function Where({ rows }: { readonly rows: readonly Readonly<Record<string, unknown>>[] }) {
  const byIp = new Map<string, { total: number; ports: Map<string, number> }>();
  for (const row of rows) {
    const ip = typeof row['dst_ip'] === 'string' ? row['dst_ip'] : null;
    if (ip === null) continue;
    const entry = byIp.get(ip) ?? { total: 0, ports: new Map() };
    const n = Number(row['n'] ?? 0);
    entry.total += n;
    const port = row['dst_port'] === null || row['dst_port'] === undefined ? null : String(row['dst_port']);
    if (port !== null) entry.ports.set(port, (entry.ports.get(port) ?? 0) + n);
    byIp.set(ip, entry);
  }
  if (byIp.size === 0) return <span className="al-muted">목적지 칸이 없는 로그</span>;
  const top = [...byIp.entries()].sort((a, b) => b[1].total - a[1].total).slice(0, 2);
  const allInternal = [...byIp.keys()].every(isInternalIp);
  return (
    <>
      {allInternal ? '내부 ' : ''}대상 <b>{formatCount(byIp.size)}곳</b> — 주로{' '}
      {top.map(([ip, entry], index) => (
        <span key={ip}>
          {index > 0 && ', '}
          <EntityValue
            field="dst_ip"
            value={ip}
            suffix={
              <span className="al-mono">
                :
                {[...entry.ports.entries()]
                  .sort((a, b) => b[1] - a[1])
                  .slice(0, 2)
                  .map(([port]) => port)
                  .join('·')}
              </span>
            }
          />
        </span>
      ))}
    </>
  );
}

function Where0({ detail }: { readonly detail: AlertDetail }) {
  if (detail.scope_type === 'device') return <DeviceValue id={detail.scope_id} withType />;
  return (
    <span>
      {sanitizeCell(detail.scope_name ?? detail.scope_id)} <span className="al-muted al-small">{detail.scope_type === 'process' ? '시스템' : detail.scope_type}</span>
    </span>
  );
}

/** 막대 그림. 마지막 막대가 진행 중이면 옅게, 임계는 점선. */
function Bars({ bars, threshold, active }: { readonly bars: readonly { at: number; value: number }[]; readonly threshold: number | null; readonly active: boolean }) {
  const width = 520;
  const height = 74;
  const base = 60;
  const top = 8;
  const max = Math.max(1, threshold ?? 0, ...bars.map((bar) => bar.value));
  const slot = width / Math.max(1, bars.length);
  const y = (value: number): number => base - ((base - top) * value) / max;
  const peakIndex = bars.reduce((best, bar, index) => (bar.value > (bars[best]?.value ?? -1) ? index : best), 0);
  const label = bars.map((bar) => `${clock(bar.at).slice(0, 5)} ${formatCount(bar.value)}`).join(', ');
  return (
    <svg className="al-strip" viewBox={`0 0 ${width} ${height}`} role="img" aria-label={`건수: ${label}`}>
      <line className="al-ax" x1={0} y1={base} x2={width} y2={base} />
      {threshold !== null && <line x1={0} y1={y(threshold)} x2={width} y2={y(threshold)} stroke="var(--status-critical)" strokeDasharray="4 3" strokeWidth={1} />}
      <g fill="var(--series-1)">
        {bars.map((bar, index) => (
          <rect
            key={bar.at}
            x={index * slot + 2}
            y={bar.value === 0 ? base - 1 : y(bar.value)}
            width={Math.max(1, slot - 4)}
            height={bar.value === 0 ? 1 : base - y(bar.value)}
            opacity={active && index === bars.length - 1 ? 0.6 : 1}
          >
            <title>{`${clock(bar.at).slice(0, 5)} ${formatCount(bar.value)}건`}</title>
          </rect>
        ))}
      </g>
      {bars.length > 0 && (
        <>
          <text x={2} y={72}>
            {clock(bars[0]?.at ?? 0).slice(0, 5)}
          </text>
          <text x={width - 30} y={72}>
            {active ? '지금' : clock(bars.at(-1)?.at ?? 0).slice(0, 5)}
          </text>
          {(bars[peakIndex]?.value ?? 0) > 0 && (
            <text x={peakIndex * slot + 2} y={Math.max(8, y(bars[peakIndex]?.value ?? 0) - 2)}>
              {formatCount(bars[peakIndex]?.value)}
            </text>
          )}
        </>
      )}
    </svg>
  );
}

// ---------------------------------------------------------------- 근거 로그

/**
 * 근거 로그 줄: 드문 처분 먼저(최대 2줄) + 근거 조건의 최근 줄. 행 = 원본·앞뒤(이 패널 안).
 * 묶음 키가 없는 알람은 근거 조건 그대로 최근 줄만.
 */
function EvidenceRows({ detail, limit, onAll }: { readonly detail: AlertDetail; readonly limit: number; readonly onAll?: () => void }) {
  const screen = useAlertScreen();
  const evidenceFilter = detail.evidence.filter as IrNode | null;
  const range = evidenceRange(detail, screen.nowMs);
  const context = contextFilter(detail, screen.entities);
  const key = evidenceFilter === null ? null : `ev|${detail.id}|${range.fromMs}|${range.toMs}|${limit}`;
  const rows = useAsync<readonly LogRow[]>(key, async (signal) => {
    const latest = search(evidenceFilter, range, { limit }, signal);
    if (context === null) return latest;
    // 아래 질의를 기다리는 동안 패널을 닫으면(끊김) 이 약속이 먼저 거절된다. 끝에서 await하기 전이라 처리 안 된 거절로 남지
    // 않게 표시만 해 둔다 — 실패는 아래 `await latest`가 그대로 받는다.
    latest.catch(() => undefined);
    // 맥락 조건(대상 + 묶음 키, 룰 조건 없이)의 처분별 건수 → 가장 드문 처분의 줄을 먼저.
    const counts = await stats(context, range, { kind: 'group_by', fields: ['action'], metrics: [{ op: 'count', alias: 'n' }], limit: 10 }, signal);
    const order = rareFirst(new Map(counts.map((row) => [String(row['action'] ?? ''), Number(row['n'] ?? 0)] as const)));
    const rare = order.length > 1 ? order[0] : undefined;
    const rareRows = rare === undefined ? [] : await search(andNode([context, eqNode('action', { type: 'string', value: rare })]), range, { limit: RARE_ROWS }, signal);
    const rest = await latest;
    const seen = new Set(rareRows.map((row) => JSON.stringify(row.fields)));
    return [...rareRows, ...rest.filter((row) => !seen.has(JSON.stringify(row.fields)))].slice(0, limit);
  });
  const firstAt = detail.first_at;

  if (evidenceFilter === null) {
    return (
      <div className="al-sect" id="evidence">
        <h3>근거 로그</h3>
        <p className="al-small al-sec">
          장애 알람은 로그 조건이 없다(AlertEvidence). {detail.scope_type === 'device' ? '장비 상태는 Monitor › Devices에서 본다.' : '상태는 Monitor › System에서 본다.'}{' '}
          <a href={detail.scope_type === 'device' ? '#/monitor/devices' : '#/monitor/system'}>{detail.scope_type === 'device' ? 'Monitor › Devices ↗' : 'Monitor › System ↗'}</a>
        </p>
      </div>
    );
  }
  return (
    <div className="al-sect" id="evidence">
      <h3>
        근거 로그 <span className="al-sect__r al-small al-muted">행을 누르면 원본과 앞뒤 로그(이 패널 안)</span>
      </h3>
      <CellState title="근거 로그" loading={rows.loading} error={rows.error} hasData={rows.data !== null} retry={rows.retry} lines={4}>
        {(rows.data ?? []).length === 0 ? (
          <p className="al-small al-muted">이 구간에 근거 로그가 없다.</p>
        ) : (
          <table className="al-logs">
            <tbody>
              {(rows.data ?? []).map((row, index) => (
                <LogLine key={`${index}|${String(row.fields['event_time'])}`} row={row} note={String(row.fields['recv_time'] ?? '') === firstAt ? '첫 발동' : undefined} showDevice />
              ))}
            </tbody>
          </table>
        )}
      </CellState>
      <div className="al-small al-muted" style={{ marginTop: 4 }}>
        {context !== null && '드문 처분(허용 등)을 맨 위에 둔다 · '}
        {onAll !== undefined && (
          <>
            <button type="button" className="al-linkbtn" onClick={onAll}>
              근거 로그 더 보기
            </button>{' '}
            ·{' '}
          </>
        )}
        <a href={searchLink(evidenceFilter, range)}>근거 로그 전부 검색에서 열기 ↗</a>
      </div>
    </div>
  );
}

/** 로그 한 줄(근거·최근 로그). 행을 누르면 원본·앞뒤 패널. */
export function LogLine({ row, note, showDevice, millis = false, current = false, onOpen }: { readonly row: LogRow; readonly note?: string; readonly showDevice?: boolean; readonly millis?: boolean; readonly current?: boolean; readonly onOpen?: () => void }) {
  const screen = useAlertScreen();
  const f = row.fields;
  const open = onOpen ?? (() => screen.openLog(row));
  const sig = sanitizeCell(f['signature']);
  const policy = sanitizeCell(f['policy']);
  const dstPort = f['dst_port'] === undefined || f['dst_port'] === null ? '' : `:${String(f['dst_port'])}`;
  const srcPort = f['src_port'] === undefined || f['src_port'] === null ? '' : `:${String(f['src_port'])}`;
  return (
    <tr
      className={current ? 'al-cur' : 'al-row'}
      tabIndex={current ? undefined : 0}
      aria-current={current ? 'true' : undefined}
      onClick={current ? undefined : open}
      onKeyDown={(event) => {
        if (!current && event.key === 'Enter') open();
      }}
    >
      <td className="al-mono">{clock(String(f['event_time'] ?? ''), millis)}</td>
      {showDevice === true && <td>{deviceNameOf(screen, f['device_id'])}</td>}
      <td>
        <Action value={f['action']} />
      </td>
      <td className="al-mono">
        {sanitizeCell(f['src_ip']) ?? '–'}
        {srcPort} → {sanitizeCell(f['dst_ip']) ?? '–'}
        {dstPort}
      </td>
      <td className={current ? '' : 'al-muted'}>
        {[policy, sig, note].filter((part) => part !== null && part !== undefined && part !== '').join(' · ')}
        {current && ' ←'}
      </td>
    </tr>
  );
}

function EvidenceTab({ detail }: { readonly detail: AlertDetail }) {
  return <EvidenceRows detail={detail} limit={50} />;
}

// ---------------------------------------------------------------- 처리 기록

function channelText(record: NotificationRecord): string {
  const type = record.channel_type === 'console' ? '화면 알림' : record.channel_type === 'email' ? '메일' : record.channel_type === 'webhook' ? 'Webhook' : record.channel_type;
  return record.channel_type === 'console' ? type : `${type} ${record.channel_id}`;
}

interface TimelineItem {
  readonly at: string;
  readonly cls: string;
  readonly who: string;
  readonly text: string;
  readonly note?: string | null;
  readonly failed?: boolean;
}

/** 시간선(오래된 것 위). 통지는 채널마다 한 줄 — 마지막 시도의 결과와 시도 횟수. */
export function timeline(detail: AlertDetail, rule: AlertRule | null): readonly TimelineItem[] {
  const items: TimelineItem[] = [];
  const threshold = rule?.threshold;
  items.push({
    at: detail.first_at,
    cls: 'al-tl--sys',
    who: 'system',
    text: `발생${threshold !== null && threshold !== undefined ? ` — ${durationText(threshold.window)} 동안 ${formatCount(threshold.count_gte)}건 이상` : ''}`,
  });
  const byChannel = new Map<string, NotificationRecord[]>();
  for (const record of detail.notifications) byChannel.set(record.channel_id, [...(byChannel.get(record.channel_id) ?? []), record]);
  for (const records of byChannel.values()) {
    const sorted = [...records].sort((a, b) => a.at.localeCompare(b.at));
    const last = sorted.at(-1) as NotificationRecord;
    const failed = last.result === 'failed';
    const detailText =
      last.result === 'delivered'
        ? `수락${last.status_code !== null && last.status_code !== undefined ? ` ${last.status_code}` : ''}${last.latency_ms !== null && last.latency_ms !== undefined ? ` ${(last.latency_ms / 1000).toFixed(1)}초` : ''}`
        : last.result === 'skipped'
          ? '보내지 않음(유지보수 창 등)'
          : `실패${last.error_code !== null && last.error_code !== undefined ? ` (${last.error_code})` : ''} — ${sorted.length}번 시도`;
    items.push({ at: last.at, cls: failed ? 'al-tl--fail' : 'al-tl--sys', who: 'system', text: `통지 — ${channelText(last)} ${detailText}`, failed });
  }
  for (const activity of [...detail.activities].reverse()) {
    const who = activity.actor.kind === 'system' ? 'system' : (activity.actor.display_name ?? activity.actor.id ?? '–');
    switch (activity.kind) {
      case 'state': {
        const to = activity.to as keyof typeof HANDLING_LABEL | null;
        const label = to === null ? '–' : (HANDLING_LABEL[to] ?? to);
        const reason = to === 'resolved' && detail.resolution !== null && detail.resolution !== undefined && detail.resolution.at === activity.at ? ` · 사유 ${REASON_LABEL[detail.resolution.reason]}` : '';
        const cls = to === 'acknowledged' ? 'al-tl--ack' : to === 'resolved' ? 'al-tl--res' : to === 'assigned' ? 'al-tl--asg' : 'al-tl--sys';
        items.push({ at: activity.at, cls, who, text: `${to === 'new' ? '다시 열기' : label}${reason}`, note: activity.memo });
        break;
      }
      case 'assign': {
        // 활동의 `to`는 사용자 ID다. 아는 이름(행위자 본인·지금 담당자)이면 이름으로 보인다.
        const to = activity.to ?? null;
        const name =
          to !== null && to === activity.actor.id
            ? (activity.actor.display_name ?? to)
            : to !== null && to === detail.assignee?.id
              ? (detail.assignee.display_name ?? to)
              : (to ?? '–');
        items.push({ at: activity.at, cls: 'al-tl--asg', who, text: `담당 → ${name}`, note: activity.memo });
        break;
      }
      case 'memo':
        items.push({ at: activity.at, cls: 'al-tl--memo', who, text: '메모', note: activity.memo });
        break;
      case 'condition':
        items.push({ at: activity.at, cls: 'al-tl--sys', who, text: `조건 ${activity.to === 'cleared' ? '해소됨' : '진행 중'}` });
        break;
      case 'severity':
        items.push({ at: activity.at, cls: 'al-tl--sys', who, text: `심각도 오름 ${activity.from ?? ''} → ${activity.to ?? ''} (다시 통지)` });
        break;
      case 'count':
        items.push({ at: activity.at, cls: 'al-tl--sys', who, text: `건수 ${activity.from ?? ''} → ${activity.to ?? ''}` });
        break;
    }
  }
  return items.sort((a, b) => a.at.localeCompare(b.at));
}

function HistoryTab({ detail, rule, resolving, memo, onResolve, onReopen }: { readonly detail: AlertDetail; readonly rule: AlertRule | null; readonly resolving: boolean; readonly memo: string; readonly onResolve: (reason: ManualResolutionReason) => void; readonly onReopen: () => void }) {
  const screen = useAlertScreen();
  const items = useMemo(() => timeline(detail, rule), [detail, rule]);
  const order = ['new', 'acknowledged', 'assigned', 'resolved'] as const;
  const index = order.indexOf(detail.handling_state);
  const suppressed = Math.max(0, detail.fire_count - 1);
  return (
    <>
      <div className="al-sect" style={{ marginTop: 4 }}>
        <h3>
          처리 단계 <span className="al-sect__r al-small al-muted">발생 → 확인 → 담당 → 해결 (사람) · 진행 중 ⇄ 해소됨 (엔진)</span>
        </h3>
        <div className="al-small">
          {order.map((state, i) => (
            <span key={state}>
              {i > 0 && <span className="al-muted"> → </span>}
              <span className={i <= index ? `al-st al-st--${state}` : 'al-st al-st--off'}>{HANDLING_LABEL[state]}</span>
            </span>
          ))}
          <span className="al-muted"> · 조건 </span>
          <Condition value={detail.condition_state} />
        </div>
      </div>

      <div className="al-sect">
        <h3>
          기록 <span className="al-sect__r al-small al-muted">고치지 않고 덧붙인다</span>
        </h3>
        <ul className="al-tl">
          {items.map((item, i) => (
            <li key={`${item.at}|${i}`} className={item.cls}>
              <span className="al-tl__when">{clock(item.at)}</span>
              <span className="al-tl__who">{sanitizeCell(item.who)}</span>
              <span className={item.failed === true ? 'al-fail' : undefined}>{item.text}</span>
              {item.failed === true && (
                <>
                  {' '}
                  · <span className="al-small al-muted">System › 알림에서 받는 곳을 확인한다</span>
                </>
              )}
              {item.note !== null && item.note !== undefined && <div className="al-tl__note">{sanitizeCell(item.note)}</div>}
            </li>
          ))}
        </ul>
        {detail.activities_total > detail.activities.length && (
          <div className="al-small al-muted">최근 {detail.activities.length}건만 보인다(전체 {formatCount(detail.activities_total)}건).</div>
        )}
        {suppressed > 0 && (
          <div className="al-small al-muted">
            같은 일로 다시 발동한 {formatCount(suppressed)}번은 통지하지 않았다(묶음 · AL-K2). 심각도가 오르면 다시 통지한다.
          </div>
        )}
      </div>

      {screen.canManage && resolving && detail.handling_state !== 'resolved' && (
        <div className="al-sect" id="resolve">
          <h3>해결 사유</h3>
          <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap' }}>
            {MANUAL_REASONS.map((reason) => (
              <button key={reason} type="button" className="al-btn al-btn--sm" onClick={() => onResolve(reason)}>
                {REASON_LABEL[reason]}
              </button>
            ))}
          </div>
          <div className="al-small al-muted" style={{ marginTop: 4 }}>
            사유 하나를 누르면 바로 해결된다{memo.trim().length > 0 ? '(메모 칸의 글이 함께 남는다)' : '(메모 칸에 쓴 글이 있으면 함께 남는다)'}. 오탐은 룰 품질 통계에 쓴다.
            {detail.condition_state === 'active' && rule !== null && (
              <>
                {' '}
                <b>조건이 아직 진행 중</b>이면 해결해도 같은 일이 억제 창({durationText(rule.suppress)}) 안에 다시 오면 이 알람이 다시 열린다.
              </>
            )}
          </div>
        </div>
      )}

      {screen.canManage && detail.handling_state === 'resolved' && (
        <div className="al-sect">
          <h3>다시 열기</h3>
          <button type="button" className="al-btn al-btn--sm" onClick={onReopen}>
            다시 열기
          </button>{' '}
          <span className="al-small al-muted">잘못 해결했으면 다시 연다(기록이 남는다).</span>
        </div>
      )}

      {detail.evidence.filter !== null && (
        <div className="al-sect">
          <h3>근거 남기기</h3>
          <div className="al-small">
            <a href={searchLink(detail.evidence.filter as IrNode, { fromMs: Date.parse(detail.evidence.time_range.from), toMs: Date.parse(detail.evidence.time_range.to), field: 'recv_time' })}>
              이 알람의 근거 로그를 검색에서 열어 원본 내보내기 ↗
            </a>{' '}
            <span className="al-muted">(조건 전체 · 원본 그대로 · 비동기)</span>
          </div>
        </div>
      )}
    </>
  );
}
