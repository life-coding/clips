/**
 * 콘텐츠 위젯 부품(J14)이 함께 쓰는 조각: 폭 재기, 축 눈금, 값 서식, 계열 색, 범례, 마우스 풍선.
 *
 * 부품은 SVG로 직접 그린다(uPlot이 아니라). 이유: 막대·칸·간트 막대마다 누를 수 있어야 하고(드릴다운, SC-R5), 키보드로 닿고
 * 접근성 이름을 가져야 한다. 캔버스는 마크 하나하나가 DOM에 없어 둘 다 어렵다. 점 수는 버킷 360개 × 계열 5개가 상한이라
 * (spec/content/README.md §4.3 사다리) SVG로 충분하다.
 *
 * 색 규칙(dataviz, tokens.css J12 검사값): 계열 색은 `--series-1..4` 고정 순서, 다섯째부터는 "기타"(무채색)로 접는다.
 * 같은 값은 같은 색 — 색은 순위가 아니라 키 순서로 정한다(`assignSeriesColors`). 축 하나만 쓴다.
 */
import { useLayoutEffect, useRef, useState, type ReactNode, type RefObject } from 'react';
import { formatDateTime, formatDateTimeShort } from '@web/api-client';
import './viz.css';

/** 계열 색 슬롯(tokens.css). 순서가 CVD 안전성의 근거다(J12 validate_palette 통과). */
export const SERIES_COLOR_VARS = ['var(--series-1)', 'var(--series-2)', 'var(--series-3)', 'var(--series-4)'] as const;
/** "기타"·모르는 계열. 계열 색과 겹치지 않는 무채색. */
export const OTHER_COLOR = 'var(--text-muted)';
/** 한 부품에 색으로 구분하는 계열 수 상한. 넘으면 "기타"로 접는다(dataviz: 순환시키지 않는다). */
export const MAX_COLORED_SERIES = SERIES_COLOR_VARS.length;
/** 접은 계열의 키. 로그 값과 겹치지 않게 제어문자를 쓴다. */
export const OTHER_KEY = '\u0000other';

export interface SeriesKey {
  readonly key: string;
  readonly label: string;
}

/**
 * 계열 키 → 색. 많이 나온 순서로 `MAX_COLORED_SERIES`개를 고른 뒤 **키 순서**로 색을 준다 — 기간을 바꿔 순위가 바뀌어도
 * 같은 값이 같은 색을 유지하게(색은 대상에 붙는다, dataviz 규칙). 고르지 못한 키는 `OTHER_COLOR`.
 */
export function assignSeriesColors(keys: readonly string[]): ReadonlyMap<string, string> {
  const sorted = [...keys].slice(0, MAX_COLORED_SERIES).sort((a, b) => a.localeCompare(b));
  const colors = new Map<string, string>();
  sorted.forEach((key, at) => colors.set(key, SERIES_COLOR_VARS[at] ?? OTHER_COLOR));
  for (const key of keys) if (!colors.has(key)) colors.set(key, OTHER_COLOR);
  return colors;
}

/** 값 단위(spec/content/common.schema.json `Unit`). 부품은 단위 이름만 알고 계산은 하지 않는다. */
export type ValueUnit = 'count' | 'eps' | 'bytes' | 'bps' | 'pkts' | 'pps' | 'percent' | 'ms' | 'seconds' | 'timestamp' | 'text';

const SI = [
  { at: 1e12, suffix: 'T' },
  { at: 1e9, suffix: 'G' },
  { at: 1e6, suffix: 'M' },
  { at: 1e3, suffix: 'K' },
] as const;

function compact(value: number): string {
  const abs = Math.abs(value);
  for (const step of SI) {
    if (abs >= step.at) return `${trim(value / step.at)}${step.suffix}`;
  }
  return trim(value);
}

function trim(value: number): string {
  const abs = Math.abs(value);
  const digits = abs >= 100 || Number.isInteger(value) ? 0 : abs >= 10 ? 1 : 2;
  return value.toFixed(digits).replace(/\.0+$/, '').replace(/(\.\d*?)0+$/, '$1');
}

/**
 * 걸린 시간(초)을 읽기 쉬운 단위로: 1분 안은 초, 1시간 안은 분, 하루 안은 시간(소수 한 자리), 그 위는 일.
 * 평균 처리 시간·끊긴 시간이 "5400s"처럼 보이지 않게(FX12). server 보고서(Labels.number "seconds")와 같은 규칙이다.
 */
export function formatSeconds(value: number): string {
  const abs = Math.abs(value);
  const sign = value < 0 ? '-' : '';
  if (abs < 60) return `${sign}${Math.round(abs)}초`;
  if (abs < 3600) return `${sign}${Math.round(abs / 60)}분`;
  if (abs < 86_400) return `${sign}${trim(Math.round(abs / 360) / 10)}시간`;
  return `${sign}${trim(Math.round(abs / 8640) / 10)}일`;
}

/**
 * 값을 단위에 맞게 짧게 적는다. 축·칸·풍선이 같은 함수를 쓴다(같은 값이 자리마다 다르게 보이지 않게).
 * `null`은 "데이터 없음"을 뜻하는 대시다 — 0과 섞지 않는다(common.yaml §6).
 */
export function formatValue(value: number | null, unit: ValueUnit = 'count'): string {
  if (value === null || !Number.isFinite(value)) return '–';
  switch (unit) {
    case 'count':
    case 'pkts':
      return Number.isInteger(value) && Math.abs(value) < 1e5 ? value.toLocaleString('en-US') : compact(value);
    case 'eps':
      return `${compact(value)}/s`;
    case 'bytes':
      return `${compact(value)}B`;
    case 'bps':
      return `${compact(value)}bps`;
    case 'pps':
      return `${compact(value)}pps`;
    case 'percent':
      return `${trim(value)}%`;
    case 'ms':
      return `${trim(value)}ms`;
    case 'seconds':
      return formatSeconds(value);
    case 'timestamp':
      return formatDateTime(value) ?? '–';
    case 'text':
      return String(value);
    default: {
      const exhaustive: never = unit;
      return String(exhaustive);
    }
  }
}

/**
 * 표의 한 열에 있는 건수(`count`·`pkts`)를 짧게(K·M) 적어야 하나. `formatValue`는 10만 이상만 짧게 적어서, 한 열에
 * "90,928"과 "119K"가 섞이면 크기를 견주기 어렵다(R3-22) — 열 안에 짧게 적을 값이 하나라도 있으면 열 전체를 짧게 적는다.
 */
export function columnNeedsCompact(values: readonly (number | null)[]): boolean {
  return values.some((value) => value !== null && Number.isFinite(value) && (!Number.isInteger(value) || Math.abs(value) >= 1e5));
}

/** 표 칸 값. 건수는 열 하나가 같은 꼴(`columnNeedsCompact`), 나머지 단위는 `formatValue`와 같다. */
export function formatInColumn(value: number | null, unit: ValueUnit, compactColumn: boolean): string {
  if ((unit === 'count' || unit === 'pkts') && value !== null && Number.isFinite(value)) {
    return compactColumn ? compact(value) : value.toLocaleString('en-US');
  }
  return formatValue(value, unit);
}

/** 0부터 `max`까지 보기 좋은 눈금(1·2·5 단계). 값이 모두 0이면 [0, 1]. */
export function niceTicks(max: number, count = 4): readonly number[] {
  if (!(max > 0) || !Number.isFinite(max)) return [0, 1];
  const raw = max / count;
  const power = 10 ** Math.floor(Math.log10(raw));
  const step = ([1, 2, 2.5, 5, 10].find((m) => m * power >= raw) ?? 10) * power;
  const ticks: number[] = [];
  for (let v = 0; v <= max + step * 0.5 && ticks.length <= count + 1; v += step) ticks.push(v);
  if ((ticks.at(-1) ?? 0) < max) ticks.push((ticks.at(-1) ?? 0) + step);
  return ticks;
}

/** 시간 축 눈금 글자. 하루 안이면 시:분, 넘으면 월-일(넘으면 시각이 의미가 작다). */
export function formatTick(ms: number, spanMs: number): string {
  const short = formatDateTimeShort(ms) ?? '';
  if (spanMs <= 36 * 3600_000) return short.slice(6);
  if (spanMs <= 8 * 86400_000) return short;
  return short.slice(0, 5);
}

/** 시간 축 눈금 위치(버킷 색인). 대략 `count`개를 고르게. */
export function timeTickIndexes(length: number, count = 6): readonly number[] {
  if (length <= 0) return [];
  if (length <= count) return Array.from({ length }, (_, at) => at);
  const step = (length - 1) / (count - 1);
  return Array.from({ length: count }, (_, at) => Math.round(at * step));
}

/** 요소 폭을 따라간다. ResizeObserver가 없는 환경(테스트)에서는 `fallback`을 쓴다. */
export function useElementWidth(ref: RefObject<HTMLElement | null>, fallback = 640): number {
  const [width, setWidth] = useState(fallback);
  useLayoutEffect(() => {
    const element = ref.current;
    if (element === null || typeof ResizeObserver === 'undefined') return undefined;
    const observer = new ResizeObserver((entries) => {
      const next = Math.floor(entries[0]?.contentRect.width ?? 0);
      if (next > 0) setWidth(next);
    });
    observer.observe(element);
    // 관찰자를 반드시 끊는다. 화면을 오래 열어 두면 쌓인다.
    return () => observer.disconnect();
  }, [ref]);
  return width;
}

export interface LegendItem {
  readonly key: string;
  readonly label: string;
  readonly color: string;
  /** 같은 색을 나눠 쓰는 계열(옅은 사각형). */
  readonly muted?: boolean;
}

/**
 * 범례. 계열이 둘 이상이면 늘 둔다(색만으로 구분하지 않는다). 글자는 본문 잉크, 색은 옆 사각형만.
 */
export function ChartLegend({ items }: { readonly items: readonly LegendItem[] }) {
  if (items.length < 2) return null;
  return (
    <ul className="ds-viz__legend" aria-label="범례">
      {items.map((item) => (
        <li key={item.key} className="ds-viz__legenditem">
          <span className={item.muted === true ? 'ds-viz__swatch ds-viz__swatch--muted' : 'ds-viz__swatch'} style={{ background: item.color }} aria-hidden="true" />
          <span className="ds-viz__legendlabel" title={item.label}>
            {item.label}
          </span>
        </li>
      ))}
    </ul>
  );
}

/** 마우스 풍선. 부모(`position: relative`) 안의 좌표로 둔다. 화면 낭독기는 마크의 `aria-label`을 읽는다. */
export function ChartTooltip({ x, y, children }: { readonly x: number; readonly y: number; readonly children: ReactNode }) {
  return (
    <div className="ds-viz__tooltip" style={{ left: x, top: y }} role="presentation">
      {children}
    </div>
  );
}

/** 키보드로 마크를 누르는 처리: Enter·Space. */
export function onActivate(handler: (() => void) | undefined) {
  return (event: { key: string; preventDefault: () => void }): void => {
    if (handler === undefined) return;
    if (event.key === 'Enter' || event.key === ' ') {
      event.preventDefault();
      handler();
    }
  };
}

/** 부품 안의 빈 상태. "데이터 없음"과 0을 다른 모양으로(primitives NoData와 같은 뜻). */
export function VizEmpty({ text = '데이터 없음' }: { readonly text?: string }) {
  return <div className="ds-viz__empty">{text}</div>;
}

/** 측정 위치용 ref를 만들 때 쓴다. */
export function useHolder(): RefObject<HTMLDivElement | null> {
  return useRef<HTMLDivElement | null>(null);
}

/**
 * 누르기의 뜻(J16, docs/ui/security-boards-design.md §2.3·§2.6). 부품은 무엇을 할지 모르고 **어떻게 눌렀는지**만 알린다 —
 * 그냥 누르기(`default`), 전체 메뉴(오른쪽 누르기·`Shift+F10`·메뉴 키·`Shift+Enter`), 빼기(`-`), 옆 패널(`i`).
 * `newTab`은 `Ctrl`·`⌘`·가운데 누르기(이동하는 동작을 새 탭에서). 메뉴 자리는 누른 곳(`x`·`y`) 또는 초점 요소(`anchor`).
 */
export interface PickIntent {
  readonly intent: 'default' | 'menu' | 'exclude' | 'peek';
  readonly newTab: boolean;
  readonly x: number;
  readonly y: number;
  readonly anchor: HTMLElement | null;
}

interface PointerLike {
  readonly clientX?: number;
  readonly clientY?: number;
  readonly ctrlKey?: boolean;
  readonly metaKey?: boolean;
  readonly button?: number;
  readonly currentTarget: EventTarget | null;
}

/** 마우스 사건 → 누르기. */
export function pickFromPointer(event: PointerLike, menu = false): PickIntent {
  const anchor = event.currentTarget instanceof HTMLElement ? event.currentTarget : null;
  return {
    intent: menu ? 'menu' : 'default',
    newTab: event.ctrlKey === true || event.metaKey === true || event.button === 1,
    x: event.clientX ?? 0,
    y: event.clientY ?? 0,
    anchor,
  };
}

/** 키 → 누르기. 누르기 키가 아니면 `null`(부르는 쪽이 사건을 그대로 둔다). */
export function pickFromKey(event: { readonly key: string; readonly shiftKey: boolean; readonly ctrlKey?: boolean; readonly metaKey?: boolean; readonly currentTarget: EventTarget | null }): PickIntent | null {
  const anchor = event.currentTarget instanceof HTMLElement ? event.currentTarget : null;
  const rect = anchor?.getBoundingClientRect();
  const at = { x: rect === undefined ? 0 : rect.left, y: rect === undefined ? 0 : rect.bottom, anchor };
  const newTab = event.ctrlKey === true || event.metaKey === true;
  if ((event.key === 'F10' && event.shiftKey) || event.key === 'ContextMenu' || (event.key === 'Enter' && event.shiftKey)) {
    return { intent: 'menu', newTab: false, ...at };
  }
  if (event.key === 'Enter' || event.key === ' ') return { intent: 'default', newTab, ...at };
  if (event.key === '-') return { intent: 'exclude', newTab: false, ...at };
  if (event.key === 'i') return { intent: 'peek', newTab: false, ...at };
  return null;
}

/**
 * 누를 수 있는 요소에 붙일 처리기 묶음: 누르기·가운데 누르기·오른쪽 누르기·키. `handler`가 없으면 빈 묶음(누를 수 없는 그림).
 * `withKeys`가 거짓이면 키 처리는 붙이지 않는다(단추는 Enter를 브라우저가 click으로 바꾼다 — 두 번 불리지 않게 click만 쓴다).
 */
export function pickHandlers(handler: ((pick: PickIntent) => void) | undefined, withKeys = true) {
  if (handler === undefined) return {};
  return {
    onClick: (event: { clientX: number; clientY: number; ctrlKey: boolean; metaKey: boolean; button: number; currentTarget: EventTarget | null; detail?: number; stopPropagation?: () => void }) => {
      // 키보드 Enter로 생긴 click(detail 0)은 초점 요소 자리에 메뉴를 놓도록 좌표 없이 넘긴다.
      handler(pickFromPointer(event));
    },
    onAuxClick: (event: { clientX: number; clientY: number; ctrlKey: boolean; metaKey: boolean; button: number; currentTarget: EventTarget | null }) => {
      if (event.button === 1) handler(pickFromPointer(event));
    },
    onContextMenu: (event: { clientX: number; clientY: number; ctrlKey: boolean; metaKey: boolean; button: number; currentTarget: EventTarget | null; preventDefault: () => void; stopPropagation: () => void }) => {
      event.preventDefault();
      event.stopPropagation();
      handler(pickFromPointer(event, true));
    },
    onKeyDown: (event: { key: string; shiftKey: boolean; ctrlKey: boolean; metaKey: boolean; currentTarget: EventTarget | null; preventDefault: () => void; stopPropagation: () => void }) => {
      const pick = pickFromKey(event);
      if (pick === null) return;
      if (!withKeys && pick.intent === 'default') return;
      event.preventDefault();
      event.stopPropagation();
      handler(pick);
    },
  };
}
