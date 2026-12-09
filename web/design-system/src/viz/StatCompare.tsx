/**
 * 숫자 타일 + 이전 기간 비교(J14 `stat`, SC-R2). 값 아래에 "이전 기간 대비 ▲ +120 (+12%)"를 적는다.
 *
 * - 비교 값이 0이거나 없으면 "비교 불가"다 — 0으로 나누지 않는다(SC-R2, README §4.3).
 * - `warnWhenNonzero`(D3 고위험): 0이 아니면 경고색 + "주의" 라벨(색만으로 알리지 않는다, StatTile 규칙).
 * - 증감의 좋고 나쁨은 위젯마다 다르므로(차단 증가는 좋을 수도) 증감에 색을 입히지 않는다. 기호(▲▼)와 부호만.
 */
import { StatTile } from '../primitives.tsx';
import { formatValue, type ValueUnit } from './shared.tsx';

export interface PeriodChange {
  readonly delta: number;
  /** 비교 값이 0이면 `null`(비율을 낼 수 없다). */
  readonly percent: number | null;
}

/** 지금 값과 이전 값의 변화. 이전 값이 없거나 0이면 `null` — "비교 불가". */
export function periodChange(current: number | null, previous: number | null): PeriodChange | null {
  if (current === null || previous === null || previous === 0) return null;
  return { delta: current - previous, percent: ((current - previous) / previous) * 100 };
}

export function describeChange(change: PeriodChange | null, unit: ValueUnit): string {
  if (change === null) return '이전 기간 대비: 비교 불가';
  const sign = change.delta > 0 ? '▲ +' : change.delta < 0 ? '▼ −' : '– ';
  const magnitude = formatValue(Math.abs(change.delta), unit);
  const pct = change.percent === null ? '' : ` (${change.percent >= 0 ? '+' : '−'}${Math.abs(change.percent).toFixed(1)}%)`;
  return `이전 기간 대비 ${sign}${magnitude}${pct}`;
}

export interface StatCompareProps {
  readonly label: string;
  readonly value: number | null;
  readonly unit?: ValueUnit;
  /** 비교를 하지 않는 위젯이면 `undefined`. 비교했는데 값이 없으면 `null`. */
  readonly previous?: number | null;
  readonly warnWhenNonzero?: boolean;
  /** 드릴다운 주소(같은 앱 해시). */
  readonly href?: string;
  readonly hrefLabel?: string;
}

export function StatCompare({ label, value, unit = 'count', previous, warnWhenNonzero = false, href, hrefLabel }: StatCompareProps) {
  const warn = warnWhenNonzero && value !== null && value !== 0;
  return (
    <StatTile
      label={label}
      value={value === null ? null : formatValue(value, unit)}
      kpi
      {...(warn ? { tone: 'warning' as const, toneLabel: '주의' } : {})}
      {...(previous === undefined ? {} : { delta: describeChange(periodChange(value, previous), unit) })}
      {...(href === undefined ? {} : { href, hrefLabel: hrefLabel ?? `${label} 근거 보기` })}
    />
  );
}
