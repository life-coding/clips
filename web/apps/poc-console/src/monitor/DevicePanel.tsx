/**
 * Monitor › Devices의 장비 상세 옆 패널(J43, MO-G2 · MO-R4 — 화면을 떠나지 않는다, 목록 + 오른쪽 상세 J36 틀).
 *
 * 한 패널에: **지금 상태와 이유**(장애·끊김·경고가 왜인지 — MO-K3 "원인 정보"), 수신량 추이(지난주 같은 시각 대비 — 평소 대비),
 * 이벤트 추이(카테고리별), 상위 공격·상위 차단 출발지, 최근 알람, 로그 끊김 상태, 검색·알람으로 가는 길.
 *
 * - 기간: 1시간·24시간(기본)·7일. 평소 대비는 같은 길이를 **7일 앞**으로 옮긴 구간이다(같은 요일·시각 — MO-R3, SC2 BL 규칙의 "지난주 같은 시각").
 * - 칸마다 따로 읽고 따로 실패한다(`useAsync`). 질의는 패널을 열 때 다섯(추이 둘·상위 둘·알람 하나) — 장비마다 미리 읽지 않는다(SS-N1).
 * - 장비가 보낸 글자(공격명·IP)는 글자로만 그린다(SC-N5). 값을 누르면 그 장비·그 값·그 기간의 로그 검색으로 간다(P4).
 */
import { useMemo, useState, type ReactNode } from 'react';
import { listAlerts, severityLabel, type Alert, type TimeRange } from '@web/api-client';
import {
  Flyout,
  OTHER_COLOR,
  SERIES_COLOR_VARS,
  SegmentedControl,
  Skeleton,
  StatCompare,
  StatusBadge,
  TimeSeriesChart,
  formatValue,
  sanitizeCell,
  type StatusTone,
} from '@web/design-system';
import { PATHS } from '@web/shell';
import { drilldownHash } from '../context/console-context.ts';
import { stats, useAsync, type Range } from '../alerts/data.ts';
import { andNode, eqNode, type IrNode } from '../alerts/model.ts';
import { intervalMs, pickInterval } from '../content/model.ts';
import { palette } from '../content/colors.ts';
import { DetailList } from '../pages/ListPanel.tsx';
import { deltaBadge } from '../content/S11Views.tsx';
import { HEALTH_LABELS, HEALTH_TONES, type HealthRow } from './device-health.ts';

type PanelRange = '1h' | '24h' | '7d';
const RANGE_MS: Readonly<Record<PanelRange, number>> = { '1h': 3_600_000, '24h': 86_400_000, '7d': 7 * 86_400_000 };
const RANGE_LABEL: Readonly<Record<PanelRange, string>> = { '1h': '1시간', '24h': '24시간', '7d': '7일' };
const WEEK_MS = 7 * 86_400_000;
const TOP = 5;
const RECENT_ALERTS = 10;
/** 차단 조치 묶음 — 콘텐츠 상수 `blocked_action`과 같은 값(공통 필드 `action`의 정규 라벨, 장비를 가리지 않는다). */
const BLOCKED = ['deny', 'reset', 'rate_limit', 'quarantine'] as const;
/** 15m·6h는 엔진이 거절할 수 있다(content/model.ts). */
const SKIP: ReadonlySet<string> = new Set(['15m', '6h']);

const SEVERITY_TONE: Readonly<Record<Alert['severity'], StatusTone>> = { informational: 'neutral', low: 'neutral', medium: 'warning', high: 'serious', critical: 'critical', fatal: 'critical' };

export interface DevicePanelProps {
  readonly row: HealthRow;
  readonly typeLabel: string;
  readonly staleAfterSeconds: number;
  readonly lastReceived: string | null;
  readonly onClose: () => void;
}

function toTimeRange(range: Range): TimeRange {
  return { from: new Date(range.fromMs).toISOString(), to: new Date(range.toMs).toISOString(), field: 'event_time' };
}

function num(value: unknown): number | null {
  if (typeof value === 'number' && Number.isFinite(value)) return value;
  if (typeof value === 'string' && value.trim() !== '' && Number.isFinite(Number(value))) return Number(value);
  return null;
}

/** 버킷 시작 시각 목록과 응답 행 → 0으로 채운 값(건수라 빈 버킷은 0이다 — StatsResult). */
function fill(buckets: readonly number[], rows: readonly Readonly<Record<string, unknown>>[], shiftMs = 0): (number | null)[] {
  const index = new Map(buckets.map((at, i) => [at, i] as const));
  const out: (number | null)[] = buckets.map(() => 0);
  for (const row of rows) {
    const at = Date.parse(String(row['bucket_start'] ?? '')) + shiftMs;
    const i = index.get(at);
    if (i !== undefined) out[i] = (out[i] ?? 0) + (num(row['count']) ?? 0);
  }
  return out;
}

export function DevicePanel({ row, typeLabel, staleAfterSeconds, lastReceived, onClose }: DevicePanelProps) {
  const [choice, setChoice] = useState<PanelRange>('24h');
  const device = row.device;
  const id = device.device_id;
  // 패널을 열거나 기간을 바꿀 때의 "지금"으로 고정한다 — 렌더마다 구간이 바뀌어 다시 묻지 않게.
  const range = useMemo<Range>(() => {
    const now = Date.now();
    return { fromMs: now - RANGE_MS[choice], toMs: now };
    // eslint-disable-next-line react-hooks/exhaustive-deps -- 장비가 바뀔 때도 다시 푼다.
  }, [choice, id]);
  const lastWeek: Range = { fromMs: range.fromMs - WEEK_MS, toMs: range.toMs - WEEK_MS };
  const interval = pickInterval(range.toMs - range.fromMs, SKIP, 60);
  const stepMs = intervalMs(interval);
  const buckets = useMemo(() => {
    const out: number[] = [];
    for (let at = Math.floor(range.fromMs / stepMs) * stepMs; at < range.toMs; at += stepMs) out.push(at);
    return out;
  }, [range, stepMs]);
  const deviceNode = eqNode('device_id', { type: 'int64', value: id });
  const key = `${id}|${range.fromMs}|${range.toMs}`;

  // 1) 이벤트 추이(카테고리별) — 합이 곧 수신량 추이다(질의 하나로 둘을 그린다).
  const trend = useAsync(`trend|${key}`, (signal) => stats(deviceNode, range, { kind: 'time_series', interval, metrics: [{ op: 'count' }], group_by: ['category'], limit: 8 }, signal));
  // 2) 평소 대비: 같은 길이, 7일 앞.
  const usual = useAsync(`usual|${key}`, (signal) => stats(deviceNode, lastWeek, { kind: 'time_series', interval, metrics: [{ op: 'count' }] }, signal));
  // 3) 상위 공격(공격명이 있는 로그만).
  const attacks = useAsync(`attacks|${key}`, (signal) => stats(andNode([deviceNode, { op: 'exists', field: 'signature' } as IrNode]), range, { kind: 'top_n', field: 'signature', metric: { op: 'count' }, order: 'desc', limit: TOP }, signal));
  // 4) 상위 차단 출발지.
  const blocked = useAsync(`blocked|${key}`, (signal) =>
    stats(andNode([deviceNode, { op: 'in', field: 'action', values: BLOCKED.map((value) => ({ type: 'string', value })) } as IrNode]), range, { kind: 'top_n', field: 'src_ip', metric: { op: 'count' }, order: 'desc', limit: TOP }, signal),
  );
  // 5) 최근 알람(이 장비가 대상인 것, 닫힌 것 포함).
  const alerts = useAsync(`alerts|${id}`, async (signal) => (await listAlerts({ scope: { type: 'device', id: String(id) }, sort: 'last_at', limit: RECENT_ALERTS }, { signal })).alerts);

  const timeRange = toTimeRange(range);
  const searchDevice = drilldownHash({ timeRange, conditions: [{ field: 'device_id', value: id }] });
  const searchWith = (field: string, value: unknown, extra?: { field: string; value: string }) =>
    drilldownHash({ timeRange, conditions: [{ field: 'device_id', value: id }, { field, value: typeof value === 'number' ? value : String(value) }, ...(extra === undefined ? [] : [extra])] });

  const categoryRows = useMemo(() => trend.data ?? [], [trend.data]);
  const total = fill(buckets, categoryRows);
  const usualValues = usual.data === null ? null : fill(buckets, usual.data, WEEK_MS);
  const sum = (values: readonly (number | null)[]) => values.reduce<number>((acc, value) => acc + (value ?? 0), 0);
  const categories = useMemo(() => {
    const byCat = new Map<string, Readonly<Record<string, unknown>>[]>();
    for (const entry of categoryRows) {
      const cat = String(entry['category'] ?? '');
      byCat.set(cat, [...(byCat.get(cat) ?? []), entry]);
    }
    const entries = [...byCat.entries()].map(([cat, rows]) => ({ key: cat, value: cat, total: rows.reduce((acc, r) => acc + (num(r['count']) ?? 0), 0), rows }));
    const paints = palette('category', entries);
    return entries
      .sort((a, b) => b.total - a.total)
      .map((entry) => ({ key: entry.key || '(없음)', label: entry.key || '(카테고리 없음)', color: paints.get(entry.key)?.color ?? OTHER_COLOR, muted: paints.get(entry.key)?.muted ?? false, values: fill(buckets, entry.rows) }));
  }, [categoryRows, buckets]);

  return (
    <Flyout
      title={
        <span className="mon-dp__title">
          <StatusBadge tone={HEALTH_TONES[row.health]} label={HEALTH_LABELS[row.health]} /> {device.name}
        </span>
      }
      label={`장비 ${device.name} 상세`}
      onClose={onClose}
      size="m"
      subhead={
        <div className="mon-dp__sub">
          <span className="ds-text-muted">
            {typeLabel} · 장비 #{id}
          </span>
          <SegmentedControl ariaLabel="기간" value={choice} options={(['1h', '24h', '7d'] as const).map((value) => ({ value, label: RANGE_LABEL[value] }))} onChange={setChoice} />
        </div>
      }
      footer={
        <div className="mon-dp__foot">
          <a className="ds-button ds-button--secondary" href={searchDevice}>
            이 장비 로그 검색
          </a>
          <a className="ds-button ds-button--secondary" href={`#${PATHS.monitorAlerts}`}>
            알람 화면
          </a>
        </div>
      }
    >
      <section className="mon-dp__section" aria-label="지금 상태">
        <h3 className="mon-dp__h">지금 상태 — 왜 {HEALTH_LABELS[row.health]}인가</h3>
        {row.reasons.length === 0 ? (
          <p className="ds-text-muted mon-dp__p">문제 없음 — 받는 중이고 열린 알람·자원 경보가 없다.</p>
        ) : (
          <ul className="mon-dp__reasons">
            {row.reasons.map((reason) => (
              <li key={reason}>{reason}</li>
            ))}
          </ul>
        )}
        <DetailList
          items={[
            { label: '수신', value: device.eps == null ? '모름' : `${formatValue(device.eps, 'count')} EPS` },
            { label: '마지막 수신', value: lastReceived },
            {
              label: '끊김 기준',
              value:
                row.device.stale_after_seconds !== undefined && row.device.stale_after_seconds > staleAfterSeconds
                  ? `${row.device.stale_after_seconds}초 넘게 안 들어오면 (평소 간격으로 배운 기준 — 알람과 같다, 기본 ${staleAfterSeconds}초)`
                  : `${row.device.stale_after_seconds ?? staleAfterSeconds}초 넘게 안 들어오면`,
            },
            { label: 'CPU·메모리 최고(15분)', value: row.resources === null ? '읽지 못함(장비 상태 로그 없음)' : `${row.resources.cpu === null ? '—' : `${row.resources.cpu.toFixed(0)}%`} · ${row.resources.memory === null ? '—' : `${row.resources.memory.toFixed(0)}%`}` },
            { label: '열린 알람', value: row.alerts.open === 0 ? '없음' : `${row.alerts.open}건` },
          ]}
        />
      </section>

      <section className="mon-dp__section" aria-label="수신량 추이">
        <h3 className="mon-dp__h">수신량 추이 — 지난주 같은 시각 대비</h3>
        <Cell loading={trend.loading} error={trend.error} hasData={trend.data !== null} retry={trend.retry} title="수신량 추이">
          <div className="mon-dp__stat">
            <StatCompare caption={`건 · ${RANGE_LABEL[choice]}`} value={sum(total)} delta={deltaBadge(sum(total), usualValues === null ? null : sum(usualValues), 'count', undefined, '지난주 같은 시각 대비')} help={false} />
            {usual.error !== null && <span className="ds-text-muted mon-dp__basis">지난주 값을 읽지 못했다</span>}
          </div>
          <TimeSeriesChart
            mode="line"
            label="수신량"
            height={120}
            bucketsMs={buckets}
            bucketSpanMs={stepMs}
            series={[{ key: 'total', label: '수신 건수', color: SERIES_COLOR_VARS[0], values: total }]}
            ghosts={usualValues === null ? [] : [{ label: '지난주 같은 시각', values: usualValues }]}
          />
        </Cell>
      </section>

      <section className="mon-dp__section" aria-label="이벤트 추이">
        <h3 className="mon-dp__h">이벤트 추이 — 카테고리별</h3>
        <Cell loading={trend.loading} error={trend.error} hasData={trend.data !== null} retry={trend.retry} title="이벤트 추이">
          {categories.length === 0 ? (
            <p className="ds-text-muted mon-dp__p">이 기간에 받은 로그가 없다.</p>
          ) : (
            <TimeSeriesChart mode="stacked" label="이벤트 추이" height={120} bucketsMs={buckets} bucketSpanMs={stepMs} series={categories} />
          )}
        </Cell>
      </section>

      <div className="mon-dp__pair">
        <section className="mon-dp__section" aria-label="상위 공격">
          <h3 className="mon-dp__h">상위 공격</h3>
          <Cell loading={attacks.loading} error={attacks.error} hasData={attacks.data !== null} retry={attacks.retry} title="상위 공격">
            <TopList rows={attacks.data ?? []} field="signature" empty="공격 로그가 없다" href={(value) => searchWith('signature', value)} />
          </Cell>
        </section>
        <section className="mon-dp__section" aria-label="상위 차단">
          <h3 className="mon-dp__h">상위 차단 출발지</h3>
          <Cell loading={blocked.loading} error={blocked.error} hasData={blocked.data !== null} retry={blocked.retry} title="상위 차단">
            <TopList rows={blocked.data ?? []} field="src_ip" empty="차단 로그가 없다" href={(value) => searchWith('src_ip', value)} />
          </Cell>
        </section>
      </div>

      <section className="mon-dp__section" aria-label="최근 알람">
        <h3 className="mon-dp__h">최근 알람</h3>
        <Cell loading={alerts.loading} error={alerts.error} hasData={alerts.data !== null} retry={alerts.retry} title="최근 알람">
          {(alerts.data ?? []).length === 0 ? (
            <p className="ds-text-muted mon-dp__p">이 장비가 대상인 알람이 없다.</p>
          ) : (
            <ul className="mon-dp__alerts">
              {(alerts.data ?? []).map((alert) => (
                <li key={alert.id}>
                  <StatusBadge tone={SEVERITY_TONE[alert.severity]} label={severityLabel(alert.severity) ?? alert.severity} />
                  <a href={`#${PATHS.monitorAlerts}?alert=${encodeURIComponent(alert.id)}`}>{sanitizeCell(alert.rule_title) ?? alert.rule_title}</a>
                  <span className="ds-text-muted">{alert.handling_state === 'resolved' ? '해결됨' : '열림'} · {new Date(alert.last_at).toLocaleString('ko-KR', { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false })}</span>
                </li>
              ))}
            </ul>
          )}
        </Cell>
      </section>
    </Flyout>
  );
}

function TopList({ rows, field, empty, href }: { readonly rows: readonly Readonly<Record<string, unknown>>[]; readonly field: string; readonly empty: string; readonly href: (value: unknown) => string }) {
  if (rows.length === 0) return <p className="ds-text-muted mon-dp__p">{empty}</p>;
  const max = Math.max(...rows.map((entry) => num(entry['count']) ?? 0), 1);
  return (
    <ol className="mon-dp__top">
      {rows.map((entry, at) => {
        const value = entry[field];
        const count = num(entry['count']) ?? 0;
        return (
          <li key={`${String(value)}-${at}`}>
            <a href={href(value)} title="그 값의 로그 검색">
              <span className="mon-dp__bar" style={{ width: `${(count / max) * 100}%` }} aria-hidden="true" />
              <span className="mon-dp__name">{sanitizeCell(value) ?? '(값 없음)'}</span>
              <span className="mon-dp__count">{formatValue(count, 'count')}</span>
            </a>
          </li>
        );
      })}
    </ol>
  );
}

/** 칸 하나: 읽는 중은 뼈대, 실패는 이유 + 다시 시도(다른 칸은 그대로). */
function Cell({ loading, error, hasData, retry, title, children }: { readonly loading: boolean; readonly error: unknown; readonly hasData: boolean; readonly retry: () => void; readonly title: string; readonly children: ReactNode }) {
  if (error !== null && error !== undefined && !hasData) {
    return (
      <p className="mon-dp__err" role="alert">
        {title}을(를) 읽지 못했다 — {error instanceof Error ? error.message : String(error)}.{' '}
        <button type="button" className="ds-button ds-button--empty" onClick={retry}>
          다시 시도
        </button>
      </p>
    );
  }
  if (!hasData && loading) return <Skeleton lines={3} label={`${title} 불러오는 중`} />;
  return <>{children}</>;
}
