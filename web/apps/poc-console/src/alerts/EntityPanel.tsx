/**
 * ③ 개체 조사 — IP(옆 패널 안, core-flow §2 ③, 시안 03). EN1 요약판.
 *
 * 머리 카드(처음 본 시각 — 보관 90일 안, 마지막, 필드별 건수) → 장비 유형별 사건 띠(같은 시간축) → 장비별 활동(처음·마지막·허용·차단·탐지)
 * → 관련 알람 → 상대·공격명·포트 상위 3 → 최근 로그 10(드문 처분 먼저).
 *
 * - 기간(CF-D11): 알람에서 열면 **알람 ±1시간**, 그 밖은 24시간. 24시간·7일은 한 번에 바꾼다.
 * - 로그가 끊긴 장비는 0이 아니라 **"알 수 없음"**(P4) — 장비 대장의 수신 상태로 가른다.
 * - 개체의 필드는 개체 사전이 정한다(IP = 출발지·목적지 …). IP가 아닌 개체도 같은 틀로 그린다(core-flow §6 — 외부/내부 꼬리표만 IP 전용).
 * - 칸마다 따로 읽고 따로 실패한다.
 */
import { type Alert, type ContentEntity, type LogRow } from '@web/api-client';
import { sanitizeCell } from '@web/design-system';
import { search, stats, useAsync, type Range } from './data.ts';
import {
  actionGroup,
  andNode,
  chooseInterval,
  clock,
  clockWithDay,
  entityFilter,
  eqNode,
  fieldLabel,
  formatCount,
  isInternalIp,
  logFieldsOf,
  rareFirst,
  relatedAlerts,
  type EntityRangeChoice,
} from './model.ts';
import { CellState, DeviceValue, EntityValue, Handling, Severity, deviceNameOf, useAlertScreen } from './parts.tsx';
import { LogLine } from './AlertPanel.tsx';
import { searchLink } from './links.ts';
import { investigateHref } from '../content/routes.ts';

type RangeChoice = EntityRangeChoice;

const RANGE_LABEL: Readonly<Record<RangeChoice, string>> = { alert: '알람 ±1시간', '24h': '24시간', '7d': '7일' };
/** 처음 본 시각을 찾는 지평 = 보관 기간 기본 90일(EN1 머리 카드). */
const RETENTION_MS = 90 * 86_400_000;
const LANE_COLORS: Readonly<Record<string, string>> = {
  allow: 'var(--status-critical)',
  block: 'var(--series-1)',
  detect: 'var(--status-serious)',
};

export interface EntityPanelProps {
  readonly entity: ContentEntity;
  readonly value: string;
  /** 알람에서 열었으면 그 알람(기간 ±1시간, 관련 알람의 "지금 보는 알람"). */
  readonly fromAlert: Alert | null;
}

/** 머리 제목·꼬리표·기간 고르개. 패널 머리에 들어간다. */
export function EntityHead({ entity, value, choice, onChoice, hasAlert }: { readonly entity: ContentEntity; readonly value: string; readonly choice: RangeChoice; readonly onChoice: (choice: RangeChoice) => void; readonly hasAlert: boolean }) {
  const choices: readonly RangeChoice[] = hasAlert ? ['alert', '24h', '7d'] : ['24h', '7d'];
  return (
    <div className="al-panel__title">
      <h2 className="al-mono">{sanitizeCell(value)}</h2>
      {entity.type === 'ip' && <span className="al-tag">{isInternalIp(value) ? '내부' : '외부'}</span>}
      <span style={{ flex: 1 }} />
      <span className="al-seg" role="group" aria-label="기간">
        {choices.map((id) => (
          <button key={id} type="button" aria-pressed={choice === id} onClick={() => onChoice(id)}>
            {RANGE_LABEL[id]}
          </button>
        ))}
      </span>
    </div>
  );
}

export function EntityBody({ entity, value, fromAlert, range, onWiden }: EntityPanelProps & { readonly range: Range; readonly onWiden: () => void }) {
  const screen = useAlertScreen();
  const filter = entityFilter(entity, value);
  const key = `${entity.kind}|${value}|${range.fromMs}|${range.toMs}`;
  const fields = logFieldsOf(entity);

  // 머리 카드: 보관 기간 안 처음 본 줄 + 기간 안 마지막 줄 + 필드별 건수.
  const head = useAsync(filter === null ? null : `head|${key}`, async (signal) => {
    const horizon = { fromMs: range.toMs - RETENTION_MS, toMs: range.toMs };
    const [first, last, ...perField] = await Promise.all([
      search(filter, horizon, { limit: 1, order: 'asc' }, signal),
      search(filter, range, { limit: 1, order: 'desc' }, signal),
      ...fields.map((field) =>
        stats(eqNode(field, { type: entity.type as 'ip', value }), range, { kind: 'count' }, signal).then((rows) => Number(rows[0]?.['count'] ?? 0)),
      ),
    ]);
    return { first: first[0] ?? null, last: last[0] ?? null, perField: perField as number[] };
  });
  // 장비별 활동: 장비 × 처분 건수와 처음·마지막.
  const byDevice = useAsync(filter === null ? null : `dev|${key}`, (signal) =>
    stats(filter, range, {
      kind: 'group_by',
      fields: ['device_id', 'action'],
      metrics: [{ op: 'count', alias: 'n' }, { op: 'min', field: 'event_time', alias: 'first' }, { op: 'max', field: 'event_time', alias: 'last' }],
      limit: 500,
    }, signal),
  );
  // 사건 띠: 장비 유형 × 처분, 같은 시간축.
  const interval = chooseInterval(range.toMs - range.fromMs, 90);
  const strip = useAsync(filter === null ? null : `strip|${key}`, (signal) =>
    stats(filter, range, { kind: 'time_series', interval: interval.text, group_by: ['device_type', 'action'], metrics: [{ op: 'count', alias: 'n' }], limit: 20 }, signal),
  );
  // 상위 3: 상대(목적지)·처분, 공격명, 포트.
  const top = useAsync(filter === null ? null : `top|${key}`, async (signal) => {
    const [pairs, signatures, ports] = await Promise.all([
      stats(filter, range, { kind: 'group_by', fields: ['dst_ip', 'action'], metrics: [{ op: 'count', alias: 'n' }], limit: 200 }, signal),
      stats(filter, range, { kind: 'group_by', fields: ['dst_ip', 'signature'], metrics: [{ op: 'count', alias: 'n' }], limit: 200 }, signal),
      stats(filter, range, { kind: 'group_by', fields: ['dst_ip', 'dst_port'], metrics: [{ op: 'count', alias: 'n' }], limit: 200 }, signal),
    ]);
    return { pairs, signatures, ports };
  });
  // 최근 로그 10: 드문 처분 먼저(최대 3줄).
  const recent = useAsync<readonly LogRow[]>(filter === null ? null : `recent|${key}`, async (signal) => {
    const latest = search(filter, range, { limit: 10 }, signal);
    // 아래 질의를 기다리는 동안 끊기면 이 약속이 먼저 거절된다 — 처리 안 된 거절로 남지 않게 표시만 한다(실패는 끝의 await가 받는다).
    latest.catch(() => undefined);
    const counts = await stats(filter, range, { kind: 'group_by', fields: ['action'], metrics: [{ op: 'count', alias: 'n' }], limit: 10 }, signal);
    const order = rareFirst(new Map(counts.map((row) => [String(row['action'] ?? ''), Number(row['n'] ?? 0)] as const)));
    const rare = order.length > 1 ? order[0] : undefined;
    const rareRows = rare === undefined ? [] : await search(andNode([filter, eqNode('action', { type: 'string', value: rare })]), range, { limit: 3 }, signal);
    const seen = new Set(rareRows.map((row) => JSON.stringify(row.fields)));
    return [...rareRows, ...(await latest).filter((row) => !seen.has(JSON.stringify(row.fields)))].slice(0, 10);
  });

  const related = relatedAlerts(screen.alerts, new Set([value]), null);
  const total = (head.data?.perField ?? []).reduce((sum, n) => sum + n, 0);
  // 머리 카드의 필드별 건수: 건수가 있는 필드만(없으면 앞의 둘 — 출발지로 / 목적지로). NAT 칸 같은 빈 필드로 칸이 넘치지 않게.
  const perField = fields.map((field, index) => [field, head.data?.perField[index] ?? 0] as const);
  const hit = perField.filter(([, n]) => n > 0);
  const shownFields = hit.length >= 2 ? hit : perField.slice(0, 2);

  if (filter === null) return <p className="al-small al-muted">이 개체에는 로그에서 찾을 필드가 없다(개체 사전).</p>;

  if (head.data !== null && total === 0 && head.data.first === null) {
    return (
      <div className="al-empty" style={{ padding: 'var(--space-3)' }}>
        <div className="al-empty__t">이 기간에 {sanitizeCell(value)} 기록이 없습니다</div>
        보관 90일 안에서도 처음 본 기록이 없습니다.
        <div style={{ marginTop: 6 }}>
          <button type="button" className="al-btn al-btn--sm" onClick={onWiden}>
            7일로 넓히기
          </button>
        </div>
      </div>
    );
  }

  return (
    <>
      <CellState title="머리 카드" loading={head.loading} error={head.error} hasData={head.data !== null} retry={head.retry} lines={1}>
        <div className="al-kv" style={{ marginTop: 4 }}>
          <div>
            <div className="al-kv__k">처음 본 시각 (보관 90일 안)</div>
            <div className="al-kv__v">{clockWithDay(stringOf(head.data?.first?.fields['event_time']), screen.nowMs)}</div>
          </div>
          <div>
            <div className="al-kv__k">마지막</div>
            <div className="al-kv__v">{clockWithDay(stringOf(head.data?.last?.fields['event_time']), screen.nowMs)}</div>
          </div>
          <div>
            <div className="al-kv__k">{shownFields.map(([field]) => `${fieldLabel(field)}로`).join(' / ')}</div>
            <div className="al-kv__v">{shownFields.map(([, n]) => formatCount(n)).join(' / ')}</div>
          </div>
        </div>
      </CellState>

      <div className="al-sect">
        <h3>
          장비 유형별 사건 띠
          <span className="al-sect__r al-small al-muted">
            {clock(range.fromMs).slice(0, 5)} – {clock(range.toMs).slice(0, 5)} · 같은 시간축
          </span>
        </h3>
        <CellState title="사건 띠" loading={strip.loading} error={strip.error} hasData={strip.data !== null} retry={strip.retry} lines={3}>
          <Strip rows={strip.data ?? []} range={range} stepMs={interval.ms} />
          {head.data?.first !== null && head.data?.first !== undefined && <FirstTouch row={head.data.first} />}
        </CellState>
      </div>

      <div className="al-sect">
        <h3>
          장비별 활동 <span className="al-sect__r al-small al-muted">다른 장비에서도 보였나</span>
        </h3>
        <CellState title="장비별 활동" loading={byDevice.loading} error={byDevice.error} hasData={byDevice.data !== null} retry={byDevice.retry}>
          <DeviceActivity rows={byDevice.data ?? []} />
        </CellState>
      </div>

      {related.length > 0 && (
        <div className="al-sect">
          <h3>관련 알람</h3>
          <table className="al-logs">
            <tbody>
              {related.slice(0, 6).map((alert) => (
                <tr
                  key={alert.id}
                  className={alert.id === fromAlert?.id ? 'al-cur' : 'al-row'}
                  tabIndex={alert.id === fromAlert?.id ? undefined : 0}
                  onClick={alert.id === fromAlert?.id ? undefined : () => screen.openAlert(alert.id)}
                  onKeyDown={(event) => alert.id !== fromAlert?.id && event.key === 'Enter' && screen.openAlert(alert.id)}
                >
                  <td>
                    <Severity value={alert.severity} />
                  </td>
                  <td>
                    {alert.id} {sanitizeCell(alert.rule_title)}
                  </td>
                  <td>{alert.id === fromAlert?.id ? <span className="al-muted">지금 보는 알람</span> : <Handling alert={alert} />}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}

      <div className="al-sect">
        <h3>상대·공격명·포트 상위 3</h3>
        <CellState title="상위 3" loading={top.loading} error={top.error} hasData={top.data !== null} retry={top.retry} lines={2}>
          <TopThree data={top.data} value={value} />
        </CellState>
        <div className="al-small al-muted" style={{ marginTop: 4 }}>
          파란 글자(개체)를 누르면 이 패널이 그 개체로 바뀌고 위에 ‹ 뒤로가 쌓인다(최대 5단).
        </div>
      </div>

      <div className="al-sect">
        <h3>
          최근 로그 10 <span className="al-sect__r al-small al-muted">행 = 원본·앞뒤 로그 · 드문 처분 먼저</span>
        </h3>
        <CellState title="최근 로그" loading={recent.loading} error={recent.error} hasData={recent.data !== null} retry={recent.retry} lines={4}>
          <table className="al-logs">
            <tbody>
              {(recent.data ?? []).map((row, index) => (
                <LogLine key={`${index}|${String(row.fields['event_time'])}`} row={row} showDevice />
              ))}
            </tbody>
          </table>
        </CellState>
        <div className="al-small al-muted" style={{ marginTop: 4 }}>
          <a href={searchLink(filter, range)}>이 {entity.title}로 검색에서 열기 ↗</a> · <a href={investigateHref(entity.kind, value)}>조사 화면 전체로 ↗</a> — 화면을 떠나는 것은 이 두 링크뿐이다
        </div>
      </div>
    </>
  );
}

function stringOf(value: unknown): string | null {
  return typeof value === 'string' ? value : null;
}

function FirstTouch({ row }: { readonly row: LogRow }) {
  const screen = useAlertScreen();
  const f = row.fields;
  const port = f['dst_port'] === null || f['dst_port'] === undefined ? '' : `(${String(f['dst_port'])})`;
  return (
    <div className="al-small al-sec">
      처음 닿은 것은{' '}
      <b>
        {clockWithDay(stringOf(f['event_time']), screen.nowMs)} {deviceNameOf(screen, f['device_id'])} {sanitizeCell(f['action'] === undefined ? '' : String(f['action'])) ?? ''}
        {port}
      </b>
    </div>
  );
}

/** 사건 띠: 줄 = 장비 유형 × 처분 묶음(허용·차단·탐지). 등록된 장비 유형 중 기록이 없는 것은 "기록 없음" 줄. */
function Strip({ rows, range, stepMs }: { readonly rows: readonly Readonly<Record<string, unknown>>[]; readonly range: Range; readonly stepMs: number }) {
  const screen = useAlertScreen();
  const lanes = new Map<string, { label: string; group: string; points: Map<number, number> }>();
  for (const row of rows) {
    const type = Number(row['device_type']);
    const group = actionGroup(row['action']) ?? 'other';
    const key = `${type}|${group}`;
    const typeName = screen.devices.typeNames.get(type) ?? `유형 ${type}`;
    const label = `${typeName} ${group === 'allow' ? '허용' : group === 'block' ? '차단' : group === 'detect' ? '탐지' : '기타'}`;
    const lane = lanes.get(key) ?? { label, group, points: new Map() };
    const at = Date.parse(String(row['bucket_start']));
    lane.points.set(at, (lane.points.get(at) ?? 0) + Number(row['n'] ?? 0));
    lanes.set(key, lane);
  }
  const seenTypes = new Set([...lanes.keys()].map((key) => Number(key.split('|')[0])));
  const silent = [...new Set([...screen.devices.devices.values()].map((device) => device.typeCode))].filter((code) => !seenTypes.has(code));
  const ordered = [...lanes.values()].sort((a, b) => a.label.localeCompare(b.label));
  const all = [...ordered.map((lane) => ({ ...lane, silent: false })), ...silent.map((code) => ({ label: screen.devices.typeNames.get(code) ?? `유형 ${code}`, group: 'none', points: new Map<number, number>(), silent: true }))];
  const width = 520;
  const left = 72;
  const laneHeight = 20;
  const height = all.length * laneHeight + 16;
  const x = (ms: number): number => left + ((width - left - 5) * (ms - range.fromMs)) / Math.max(1, range.toMs - range.fromMs);
  const barWidth = Math.max(2, ((width - left - 5) * stepMs) / Math.max(1, range.toMs - range.fromMs) - 1);
  const description = ordered.map((lane) => `${lane.label} ${formatCount([...lane.points.values()].reduce((s, n) => s + n, 0))}건`).join(', ');
  if (all.length === 0) return <p className="al-small al-muted">이 기간에 기록이 없다.</p>;
  return (
    <svg className="al-strip" viewBox={`0 0 ${width} ${height}`} role="img" aria-label={`장비 유형별 사건: ${description}${silent.length > 0 ? ' · 기록 없는 유형 있음' : ''}`}>
      {all.map((lane, index) => {
        const y = 4 + index * laneHeight;
        return (
          <g key={`${lane.label}|${index}`}>
            <line className="al-gl" x1={left} y1={y + 10} x2={width - 5} y2={y + 10} />
            <text x={0} y={y + 13}>
              {lane.label}
            </text>
            {lane.silent ? (
              <text x={left + 4} y={y + 13} style={{ fontStyle: 'italic' }}>
                기록 없음
              </text>
            ) : (
              [...lane.points.entries()]
                .filter(([, n]) => n > 0)
                .map(([at, n]) => (
                  <rect key={at} x={x(at)} y={y + 5} width={barWidth} height={10} fill={LANE_COLORS[lane.group] ?? 'var(--series-3)'}>
                    <title>{`${clock(at).slice(0, 5)} ${lane.label} ${formatCount(n)}건`}</title>
                  </rect>
                ))
            )}
          </g>
        );
      })}
      <line className="al-ax" x1={left} y1={height - 12} x2={width - 5} y2={height - 12} />
      <text x={left} y={height - 2}>
        {clock(range.fromMs).slice(0, 5)}
      </text>
      <text x={width - 34} y={height - 2}>
        {clock(range.toMs).slice(0, 5)}
      </text>
    </svg>
  );
}

/** 장비별 활동 표. 기록 없는 장비: 받는 중이면 "이 기간 기록 없음", 끊겼으면 "알 수 없음"(0으로 그리지 않는다, P4). */
function DeviceActivity({ rows }: { readonly rows: readonly Readonly<Record<string, unknown>>[] }) {
  const screen = useAlertScreen();
  const byDevice = new Map<number, { allow: number; block: number; detect: number; first: string | null; last: string | null }>();
  for (const row of rows) {
    const id = Number(row['device_id']);
    const entry = byDevice.get(id) ?? { allow: 0, block: 0, detect: 0, first: null, last: null };
    const group = actionGroup(row['action']);
    const n = Number(row['n'] ?? 0);
    if (group !== null) entry[group] += n;
    const first = stringOf(row['first']);
    const last = stringOf(row['last']);
    if (first !== null && (entry.first === null || first < entry.first)) entry.first = first;
    if (last !== null && (entry.last === null || last > entry.last)) entry.last = last;
    byDevice.set(id, entry);
  }
  const silent = [...screen.devices.devices.values()].filter((device) => !byDevice.has(device.id));
  const cell = (n: number, cls: string) => <td className={`al-num ${n === 0 ? 'al-muted' : cls}`}>{n === 0 ? '–' : formatCount(n)}</td>;
  return (
    <table className="al-logs">
      <tbody>
        <tr>
          <td className="al-muted">장비</td>
          <td className="al-muted">처음</td>
          <td className="al-muted">마지막</td>
          <td className="al-muted al-num">허용</td>
          <td className="al-muted al-num">차단</td>
          <td className="al-muted al-num">탐지</td>
        </tr>
        {[...byDevice.entries()].map(([id, entry]) => (
          <tr key={id}>
            <td>
              <DeviceValue id={id} withType />
            </td>
            <td className="al-mono">{clock(entry.first)}</td>
            <td className="al-mono">{clock(entry.last)}</td>
            {cell(entry.allow, 'al-act--allow')}
            {cell(entry.block, '')}
            {cell(entry.detect, 'al-act--detect')}
          </tr>
        ))}
        {silent.map((device) => {
          const gap = screen.alerts.find((alert) => alert.kind === 'health' && alert.scope_type === 'device' && alert.scope_id === String(device.id) && alert.handling_state !== 'resolved');
          const unknown = device.state !== 'receiving';
          return (
            <tr key={device.id}>
              <td>
                {sanitizeCell(device.name)} <span className="al-muted">{sanitizeCell(device.typeName)}</span>
              </td>
              <td colSpan={5} className="al-wrap">
                {unknown ? (
                  <>
                    <span className="al-sev al-sev--medium">알 수 없음</span>{' '}
                    <span className="al-small al-sec">
                      {device.lastReceivedAt === null ? '로그를 받은 적이 없다' : `${clockWithDay(device.lastReceivedAt, screen.nowMs)}부터 로그 끊김`}
                      {gap !== undefined && (
                        <>
                          {' '}
                          (
                          <button type="button" className="al-linkbtn" onClick={() => screen.openAlert(gap.id)}>
                            {gap.id}
                          </button>
                          )
                        </>
                      )}{' '}
                      — 이 값을 봤는지 확인할 수 없다
                    </span>
                  </>
                ) : (
                  <span className="al-muted">이 기간 기록 없음</span>
                )}
              </td>
            </tr>
          );
        })}
      </tbody>
    </table>
  );
}

function TopThree({ data, value }: { readonly data: { pairs: readonly Readonly<Record<string, unknown>>[]; signatures: readonly Readonly<Record<string, unknown>>[]; ports: readonly Readonly<Record<string, unknown>>[] } | null; readonly value: string }) {
  if (data === null) return null;
  const peers = new Map<string, { total: number; groups: Map<string, number> }>();
  for (const row of data.pairs) {
    const ip = stringOf(row['dst_ip']);
    if (ip === null || ip === value) continue;
    const entry = peers.get(ip) ?? { total: 0, groups: new Map() };
    const n = Number(row['n'] ?? 0);
    entry.total += n;
    const group = actionGroup(row['action']) ?? 'other';
    entry.groups.set(group, (entry.groups.get(group) ?? 0) + n);
    peers.set(ip, entry);
  }
  const top = [...peers.entries()].sort((a, b) => b[1].total - a[1].total).slice(0, 3);
  if (top.length === 0) return <p className="al-small al-muted">상대가 없다(이 값이 목적지인 로그만 있다).</p>;
  const bestOf = (rows: readonly Readonly<Record<string, unknown>>[], ip: string, field: string): [string, number] | null => {
    const candidates = rows.filter((row) => row['dst_ip'] === ip && row[field] !== null && row[field] !== undefined);
    candidates.sort((a, b) => Number(b['n'] ?? 0) - Number(a['n'] ?? 0));
    const best = candidates[0];
    return best === undefined ? null : [String(best[field]), Number(best['n'] ?? 0)];
  };
  const groupLabel: Readonly<Record<string, string>> = { allow: '허용', block: '차단', detect: '탐지', other: '기타' };
  return (
    <table className="al-logs">
      <tbody>
        {top.map(([ip, entry]) => {
          const sig = bestOf(data.signatures, ip, 'signature');
          const port = bestOf(data.ports, ip, 'dst_port');
          return (
            <tr key={ip}>
              <td>
                <EntityValue field="dst_ip" value={ip} />
              </td>
              <td className="al-small al-wrap">
                {['allow', 'block', 'detect', 'other']
                  .filter((group) => (entry.groups.get(group) ?? 0) > 0)
                  .map((group, index) => (
                    <span key={group}>
                      {index > 0 ? ' · ' : ''}
                      {groupLabel[group]} <b className={group === 'allow' ? 'al-act--allow' : undefined}>{formatCount(entry.groups.get(group))}</b>
                    </span>
                  ))}
              </td>
              <td>{sig === null ? <span className="al-muted">–</span> : <EntityValue field="signature" value={sig[0]} suffix={<span className="al-mono">{` ${formatCount(sig[1])}`}</span>} />}</td>
              <td className="al-mono">{port === null ? '–' : `${sanitizeCell(port[0])} · ${formatCount(port[1])}`}</td>
            </tr>
          );
        })}
      </tbody>
    </table>
  );
}

