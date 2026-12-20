/**
 * 숫자 타일 + 이전 기간 비교(J14 `stat`, SC-R2). 값 아래에 "이전 기간 대비 ▲ +120 (+12%)"를 적는다.
 *
 * - 비교 값이 0이거나 없으면 "비교 불가"다 — 0으로 나누지 않는다(SC-R2, README §4.3).
 * - `warnWhenNonzero`(D3 고위험): 0이 아니면 경고색 + "주의" 라벨(색만으로 알리지 않는다, StatTile 규칙).
 * - 증감의 좋고 나쁨은 위젯마다 다르므로(차단 증가는 좋을 수도) 증감에 색을 입히지 않는다. 기호(▲▼)와 부호만.
 */
import { formatValue, pickHandlers, type PickIntent, type ValueUnit } from './shared.tsx';
import { Sparkline } from './Sparkline.tsx';

/**
 * 좋고 나쁨이 있는 변화 배지(J15, README §4.22 `delta_polarity`): 나쁨 = 위험 상태색, 좋음 = 성공 상태색, 중립 = 보조 글자색.
 * 색만으로 알리지 않는다 — ▲▼ + 문구 + 화면 읽기 문구.
 */
export interface DeltaBadge {
  readonly text: string;
  readonly tone: 'bad' | 'good' | 'neutral';
  /** 화면 읽기 문구(예 "지난주 같은 시각보다 많음 — 나쁨"). */
  readonly spoken: string;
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
}

/**
 * 숫자 타일(docs/ui/security-boards-design.md §6 배치): 값(크게) → 단위·기간 → 변화 줄. 상태가 있으면 왼쪽 3px 막대 + "● 주의" 라벨
 * (색만으로 알리지 않는다). 변화 배지의 좋고 나쁨 색·작은 추이·평소 범위는 콘텐츠 `delta_polarity`·`spark`(S11) 뒤 J15에서.
 */
export function StatCompare({ caption, value, unit = 'count', previous, warnWhenNonzero = false, atLeast = false, href, hrefLabel, onPick, pickLabel, delta = null, baseline = null, spark = null }: StatCompareProps) {
  // 상태 테두리: 주의 라벨(warn_when_nonzero) 또는 나쁜 쪽 벗어남(§6 "상태가 있을 때만 왼쪽 3px 막대 + 아이콘 + 라벨").
  const warn = (warnWhenNonzero && value !== null && value !== 0) || baseline?.deviation?.tone === 'bad';
  const link = href !== undefined && href.startsWith('#') ? href : undefined;
  const shown = value === null ? null : `${formatValue(value, unit)}${atLeast ? '+' : ''}`;
  return (
    <div className={warn ? 'ds-stat ds-stat--warning' : 'ds-stat'}>
      {onPick !== undefined && shown !== null ? (
        <button type="button" className="ds-stat__value ds-stat__value--button" aria-label={pickLabel} title={pickLabel} {...pickHandlers(onPick, false)}>
          {shown}
        </button>
      ) : (
        <span className={shown === null ? 'ds-stat__value ds-stat__value--nodata' : 'ds-stat__value'}>{shown ?? '데이터 없음'}</span>
      )}
      <span className="ds-stat__caption">
        {caption}
        {warn && (
          <span className="ds-stat__status">
            <span className="ds-badge__dot ds-stat__dot" aria-hidden="true" />
            주의
          </span>
        )}
      </span>
      {delta !== null && shown !== null ? (
        <span className={`ds-stat__delta ds-stat__delta--${delta.tone}`}>
          <span aria-hidden="true">{delta.text}</span>
          <span className="ds-sr-only">{delta.spoken}</span>
        </span>
      ) : (
        previous !== undefined && shown !== null && <span className="ds-stat__delta">{describeChange(changeFor(value, previous, unit), unit)}</span>
      )}
      {spark !== null && spark.length > 1 && (
        <span className="ds-stat__spark">
          <Sparkline values={spark} width={160} height={24} label="작은 추이" band={null} />
        </span>
      )}
      {baseline !== null && (baseline.rangeText !== null || baseline.note !== null) && (
        <span className="ds-stat__usual">
          {baseline.note ?? baseline.rangeText}
          {baseline.deviation !== null && (
            <span className={`ds-stat__dev ds-stat__dev--${baseline.deviation.tone}`}>
              {' '}
              {baseline.deviation.direction === 'above' ? '▲' : '▼'} {baseline.deviation.text}
            </span>
          )}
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
