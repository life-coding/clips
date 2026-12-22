/**
 * 숫자 타일 + 이전 기간 비교(J14 `stat`, SC-R2). 값 아래에 "이전 기간 대비 ▲ +120 (+12%)"를 적는다.
 *
 * - 비교 값이 0이거나 없으면 "비교 불가"다 — 0으로 나누지 않는다(SC-R2, README §4.3).
 * - `warnWhenNonzero`(D3 고위험): 0이 아니면 경고색 + "주의" 라벨(색만으로 알리지 않는다, StatTile 규칙).
 * - 증감의 좋고 나쁨은 위젯마다 다르므로(차단 증가는 좋을 수도) 증감에 색을 입히지 않는다. 기호(▲▼)와 부호만.
 */
import { formatValue, pickHandlers, type PickIntent, type ValueUnit } from './shared.tsx';
import { Sparkline } from './Sparkline.tsx';
import { HelpTip } from '../HelpTip.tsx';

/**
 * 좋고 나쁨이 있는 변화 배지(J15, README §4.22 `delta_polarity`): 나쁨 = 위험 상태색, 좋음 = 성공 상태색, 중립 = 보조 글자색.
 * 색만으로 알리지 않는다 — ▲▼ + 문구 + 화면 읽기 문구.
 */
export interface DeltaBadge {
  readonly text: string;
  readonly tone: 'bad' | 'good' | 'neutral';
  /** 화면 읽기 문구(예 "지난주 같은 시각보다 많음 — 나쁨"). */
  readonly spoken: string;
  /** J35 타일 칩: 화살표. 없으면 칩을 그리지 않는다. */
  readonly arrow?: '▲' | '▼' | '–';
  /** J35 타일 칩: 짧은 크기("12%", "1.2%p"). `null`이면 비교 불가. */
  readonly amount?: string | null;
  /** J35 비교 기준 한 단어(예 "지난주 대비"). */
  readonly basis?: string;
}

/** 기준선(J15): 평소 범위·벗어남·쌓는 중. */
export interface StatBaseline {
  /** "평소 900~1,400". */
  readonly rangeText: string | null;
  /** 띠 밖이면 "평소의 ×2.1"과 나쁨 여부. */
  readonly deviation: { readonly text: string; readonly tone: 'bad' | 'low'; readonly direction: 'above' | 'below' } | null;
  /** "기준선 쌓는 중(5일)" 같은 안내(띠 없음). */
  readonly note: string | null;
  readonly band: { readonly low: number; readonly high: number } | null;
}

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
  if (unit === 'percent') {
    // 비율 지표의 변화는 %p(차이)로 적고 %의 %는 적지 않는다(README §4.12 "비교").
    return `이전 기간 대비 ${sign}${Math.abs(change.delta).toFixed(1)}%p`;
  }
  const magnitude = formatValue(Math.abs(change.delta), unit);
  const pct = change.percent === null ? '' : ` (${change.percent >= 0 ? '+' : '−'}${Math.abs(change.percent).toFixed(1)}%)`;
  return `이전 기간 대비 ${sign}${magnitude}${pct}`;
}

/** 비율 지표는 이전 값이 0이어도 차이(%p)를 낼 수 있다. 그 밖은 {@link periodChange}. */
export function changeFor(current: number | null, previous: number | null, unit: ValueUnit): PeriodChange | null {
  if (unit === 'percent') return current === null || previous === null ? null : { delta: current - previous, percent: null };
  return periodChange(current, previous);
}

export interface StatCompareProps {
  /** 값 아래 작은 글씨: 단위·기간(예 "건 · 지난 24h"). 위젯 제목은 카드 머리에 있으므로 되풀이하지 않는다. */
  readonly caption: string;
  readonly value: number | null;
  readonly unit?: ValueUnit;
  /** 비교를 하지 않는 위젯이면 `undefined`. 비교했는데 값이 없으면 `null`. */
  readonly previous?: number | null;
  readonly warnWhenNonzero?: boolean;
  /** 받은 행이 전부가 아니다(장비 상태 `has_more`) — 값 뒤에 "+"(README §4.13 "N+"). */
  readonly atLeast?: boolean;
  /** 드릴다운 주소(같은 앱 해시). */
  readonly href?: string;
  readonly hrefLabel?: string;
  /**
   * 타일 누르기(J16): 값이 단추가 되고 그 숫자의 조건으로 화면을 거른다(짝 문서 §2.3). 오른쪽 누르기·`Shift+F10`은 메뉴.
   * 주면 `href`보다 앞선다.
   */
  readonly onPick?: (pick: PickIntent) => void;
  readonly pickLabel?: string;
  /** J15: 지난주 같은 시각 대비 변화(기준선이 있으면 이전 기간 비교 대신). */
  readonly delta?: DeltaBadge | null;
  /** J15: 평소 범위. */
  readonly baseline?: StatBaseline | null;
  /** J15: 작은 추이(버킷 값). */
  readonly spark?: readonly (number | null)[] | null;
  /**
   * 타일 자체의 ⓘ를 그릴지(기본 그린다). 카드 머리에 이미 ⓘ가 있으면 `false`로 끄고, 자세한 값은
   * {@link statDetailLines}로 그 ⓘ에 합친다 — 한 카드에 ⓘ가 두 개면 어느 것을 눌러야 할지 모른다(J38).
   */
  readonly help?: boolean;
}

/**
 * 타일 ⓘ에 들어가는 자세한 줄: 단위·기간, 증감의 자세한 값, 평소 범위·벗어남. 카드 머리 ⓘ에 합칠 때도 이것을 쓴다.
 */
export function statDetailLines({
  caption,
  value,
  unit = 'count',
  previous,
  delta = null,
  baseline = null,
}: Pick<StatCompareProps, 'caption' | 'value' | 'unit' | 'previous' | 'delta' | 'baseline'>): readonly string[] {
  const shown = value !== null;
  const lines: string[] = [caption];
  if (shown && delta !== null) lines.push(delta.text);
  else if (shown && previous !== undefined) lines.push(describeChange(changeFor(value, previous, unit), unit));
  if (baseline !== null) {
    const usual = baseline.note ?? baseline.rangeText;
    if (usual !== null) lines.push(baseline.deviation === null ? usual : `${usual} · ${baseline.deviation.direction === 'above' ? '▲' : '▼'} ${baseline.deviation.text}`);
  }
  return lines;
}

/**
 * 숫자 타일(J35, 스플렁크형): **큰 값 + 증감 칩(▲▼ %, 좋고 나쁨 색) + 비교 기준 한 단어 + 작은 추이**만 늘 보인다.
 * 단위·기간, 증감의 자세한 값, 평소 범위·벗어남은 ⓘ 뒤로 내린다(사용자 피드백 2026-12-23 "지표에 글씨가 많다").
 * ⓘ 설명은 닫혀 있어도 DOM에 있어(`aria-describedby`) 화면 낭독기는 전부 읽는다.
 * 상태가 있으면 왼쪽 3px 막대 + "● 주의" 라벨(색만으로 알리지 않는다).
 */
export function StatCompare({ caption, value, unit = 'count', previous, warnWhenNonzero = false, atLeast = false, href, hrefLabel, onPick, pickLabel, delta = null, baseline = null, spark = null, help = true }: StatCompareProps) {
  // 상태 테두리: 주의 라벨(warn_when_nonzero) 또는 나쁜 쪽 벗어남(§6 "상태가 있을 때만 왼쪽 3px 막대 + 아이콘 + 라벨").
  const warn = (warnWhenNonzero && value !== null && value !== 0) || baseline?.deviation?.tone === 'bad';
  const link = href !== undefined && href.startsWith('#') ? href : undefined;
  const shown = value === null ? null : `${formatValue(value, unit)}${atLeast ? '+' : ''}`;
  const chip = shown === null ? null : delta !== null ? chipOfBadge(delta) : previous !== undefined ? chipOfChange(changeFor(value, previous, unit), unit) : null;
  const detail = help ? statDetailLines({ caption, value, unit, previous, delta, baseline }) : [];
  return (
    <div className={warn ? 'ds-stat ds-stat--warning' : 'ds-stat'}>
      <span className="ds-stat__main">
        {onPick !== undefined && shown !== null ? (
          <button type="button" className="ds-stat__value ds-stat__value--button" aria-label={pickLabel} title={pickLabel} {...pickHandlers(onPick, false)}>
            {shown}
          </button>
        ) : (
          <span className={shown === null ? 'ds-stat__value ds-stat__value--nodata' : 'ds-stat__value'}>{shown ?? '데이터 없음'}</span>
        )}
        {chip !== null && chip.amount !== null && (
          <span className={`ds-stat__chip ds-stat__chip--${chip.tone}`}>
            <span aria-hidden="true">
              {chip.arrow} {chip.amount}
            </span>
            <span className="ds-sr-only">{chip.spoken}</span>
          </span>
        )}
      </span>
      <span className="ds-stat__meta">
        {chip !== null && <span className="ds-stat__basis">{chip.amount === null ? `${chip.basis} · 비교 불가` : chip.basis}</span>}
        {warn && (
          <span className="ds-stat__status">
            <span className="ds-badge__dot ds-stat__dot" aria-hidden="true" />
            주의
          </span>
        )}
        {help && (
          <HelpTip label="지표 자세히">
            {detail.map((line) => (
              <span key={line} className="ds-stat__detail">
                {line}
              </span>
            ))}
          </HelpTip>
        )}
      </span>
      {spark !== null && spark.length > 1 && (
        <span className="ds-stat__spark">
          <Sparkline values={spark} height={32} fluid label="작은 추이" band={null} tone={warn ? 'warning' : 'default'} />
        </span>
      )}
      {link !== undefined && onPick === undefined && (
        <a className="ds-stat__link" href={link}>
          {hrefLabel ?? '근거 보기'}
        </a>
      )}
    </div>
  );
}

/** 타일 칩 한 개: 화살표·크기(없으면 비교 불가)·좋고 나쁨·비교 기준 한 단어. */
export interface StatChip {
  readonly arrow: '▲' | '▼' | '–';
  /** "12%", "1.2%p", "+4". `null`이면 비교 불가. */
  readonly amount: string | null;
  readonly tone: 'bad' | 'good' | 'neutral';
  readonly basis: string;
  readonly spoken: string;
}

/** 칩에 쓰는 짧은 비율: 100% 이상은 정수(743%), 그 아래는 소수 한 자리. */
export function compactPercent(percent: number): string {
  const size = Math.abs(percent);
  return `${size >= 100 ? Math.round(size).toLocaleString('en-US') : size.toFixed(1)}%`;
}

function chipOfBadge(badge: DeltaBadge): StatChip {
  const basis = badge.basis ?? '비교';
  if (badge.amount === undefined || badge.amount === null) return { arrow: '–', amount: null, tone: 'neutral', basis, spoken: badge.spoken };
  return { arrow: badge.arrow ?? '–', amount: badge.amount, tone: badge.tone, basis, spoken: badge.spoken };
}

/** 좋고 나쁨이 정해지지 않은 이전 기간 비교 — 색 없이 기호만(이 파일 머리 규칙). */
export function chipOfChange(change: PeriodChange | null, unit: ValueUnit): StatChip {
  const basis = '이전 기간 대비';
  if (change === null) return { arrow: '–', amount: null, tone: 'neutral', basis, spoken: `${basis} 비교 불가` };
  const arrow = change.delta > 0 ? '▲' : change.delta < 0 ? '▼' : '–';
  const amount =
    unit === 'percent'
      ? `${Math.abs(change.delta).toFixed(1)}%p`
      : change.percent === null
        ? formatValue(Math.abs(change.delta), unit)
        : compactPercent(change.percent);
  return { arrow, amount, tone: 'neutral', basis, spoken: `${basis} ${arrow === '▲' ? '늘었음' : arrow === '▼' ? '줄었음' : '같음'} ${amount}` };
}
