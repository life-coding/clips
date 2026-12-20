/**
 * 쌓기 막대 히스토그램 — 검색 화면 상단 (docs/ui/search.md §3.6).
 *
 * uPlot(charts.tsx)을 쓰지 않고 SVG로 그린다. 필요한 것이 "막대를 눌러 그 구간 보기"와
 * "여러 막대를 끌어 기간 확대"인데, 이것은 **막대 단위**의 동작이라 좌표 → 시각 변환 없이
 * 막대마다 잡을 자리(hit area)를 두면 된다. uPlot의 커서·선택 플러그인을 들이는 것보다 작다.
 *
 * - 값은 숫자만 받는다. 라벨 문자열은 호출자가 `sanitizeCell`로 다듬어 넘긴다(로그 값일 수 있다).
 * - 합계가 `null`인 막대는 "모름"이다. 0 높이로 그리지 않고 점선 표시와 툴팁으로 구분한다 (common.yaml §6).
 * - 계열 색은 charts.tsx와 같은 고정 슬롯(`--series-1..4`)을 쓴다. 넘치는 계열은 호출자가 "기타"로 묶는다.
 */
import { useRef, useState } from 'react';

export interface HistogramBar {
  readonly startMs: number;
  readonly endMs: number;
  /** `null`이면 엔진이 건수를 모른다. 0이 아니다. */
  readonly total: number | null;
  /** 계열 key → 건수. 분할이 없으면 비워 둔다. */
  readonly parts: ReadonlyMap<string, number>;
}

export interface HistogramLegendItem {
  readonly key: string;
  readonly label: string;
}

export interface StackedHistogramProps {
  readonly bars: readonly HistogramBar[];
  /** 그리는 순서(아래부터). 비어 있으면 합계 막대 하나로 그린다. */
  readonly series: readonly HistogramLegendItem[];
  /** "기타" 계열 key. 있으면 회색으로 맨 위에 쌓는다. */
  readonly otherKey?: string;
  readonly formatTime: (ms: number) => string;
  /**
   * 막대 구간을 골랐다. 한 막대 클릭이면 `first === last`.
   * 호출자가 기간을 그 구간으로 바꾼다(확대).
   */
  readonly onSelect?: (first: number, last: number) => void;
  readonly height?: number;
  /** x축 눈금 글자. 주면 막대 아래에 몇 개의 시각을 적는다(J8). 없으면 축을 그리지 않는다. */
  readonly formatTick?: (ms: number) => string;
  /** y축 최댓값 글자. 주면 왼쪽 위에 적고 가로 보조선을 긋는다. */
  readonly formatCount?: (value: number) => string;
}

/** x축 눈금 수. 1440 폭 가운데 영역에서도 글자가 겹치지 않는 수다. */
const X_TICKS = 6;

/** 눈금을 둘 막대 위치. 처음·끝을 포함해 고르게 나눈다. */
export function tickIndexes(count: number, ticks: number = X_TICKS): readonly number[] {
  if (count <= 0) return [];
  if (count <= ticks) return Array.from({ length: count }, (_, at) => at);
  const step = (count - 1) / (ticks - 1);
  return [...new Set(Array.from({ length: ticks }, (_, at) => Math.round(at * step)))];
}

/** 계열 색 슬롯. charts.tsx와 같은 순서다 — CVD 안전성이 순서에 달려 있다. */
const SERIES_COLORS = [
  'var(--series-1)',
  'var(--series-2)',
  'var(--series-3)',
  'var(--series-4)',
] as const;
const OTHER_COLOR = 'var(--text-muted)';
const TOTAL_COLOR = 'var(--series-1)';

/** viewBox 안의 막대 폭. 실제 폭은 SVG가 늘린다(`preserveAspectRatio="none"`). */
const BAR_WIDTH = 10;
const BAR_GAP = 1;

export function seriesColor(index: number): string {
  return SERIES_COLORS[index] ?? OTHER_COLOR;
}

function tooltip(
  bar: HistogramBar,
  series: readonly HistogramLegendItem[],
  otherKey: string | undefined,
  formatTime: (ms: number) => string,
): string {
  const head = `${formatTime(bar.startMs)} ~ ${formatTime(bar.endMs)}`;
  if (bar.total === null) return `${head}\n건수: 모름 (엔진이 값을 주지 않았다)`;
  const lines = [`${head}\n합계 ${bar.total.toLocaleString('ko-KR')}`];
  for (const item of series) {
    const value = bar.parts.get(item.key);
    if (value !== undefined) lines.push(`${item.label}: ${value.toLocaleString('ko-KR')}`);
  }
  if (otherKey !== undefined) {
    const value = bar.parts.get(otherKey);
    if (value !== undefined) lines.push(`기타: ${value.toLocaleString('ko-KR')}`);
  }
  return lines.join('\n');
}

export function StackedHistogram({
  bars,
  series,
  otherKey,
  formatTime,
  onSelect,
  height = 120,
  formatTick,
  formatCount,
}: StackedHistogramProps) {
  // 누른 막대는 ref에도 둔다. mousedown과 mouseup이 한 번의 렌더 안에 오면(빠른 클릭) state는 아직 옛 값이다.
  const anchorRef = useRef<number | null>(null);
  const [anchor, setAnchor] = useState<number | null>(null);
  const [hover, setHover] = useState<number | null>(null);

  const max = Math.max(1, ...bars.map((bar) => bar.total ?? 0));
  const width = Math.max(1, bars.length) * BAR_WIDTH;
  const selecting = anchor !== null && hover !== null;
  const low = selecting ? Math.min(anchor, hover) : -1;
  const high = selecting ? Math.max(anchor, hover) : -1;

  const reset = (): void => {
    anchorRef.current = null;
    setAnchor(null);
    setHover(null);
  };

  const finish = (index: number): void => {
    const start = anchorRef.current;
    if (start === null) return;
    reset();
    onSelect?.(start, index);
  };

  const stackOrder: { key: string; color: string }[] = series.map((item, at) => ({
    key: item.key,
    color: seriesColor(at),
  }));
  if (otherKey !== undefined) stackOrder.push({ key: otherKey, color: OTHER_COLOR });

  return (
    <div className="ds-histogram">
      <div className="ds-histogram__plot">
      {formatCount !== undefined && bars.length > 0 && (
        <span className="ds-histogram__ymax" aria-hidden="true">
          {formatCount(max)}
        </span>
      )}
      <svg
        role="img"
        aria-label={`히스토그램 막대 ${bars.length}개. 막대를 누르면 그 구간, 끌면 여러 구간으로 기간을 좁힌다`}
        viewBox={`0 0 ${width} ${height}`}
        preserveAspectRatio="none"
        width="100%"
        height={height}
        onMouseLeave={reset}
      >
        {formatCount !== undefined && (
          <>
            <line x1={0} x2={width} y1={0.5} y2={0.5} className="ds-histogram__grid" vectorEffect="non-scaling-stroke" />
            <line
              x1={0}
              x2={width}
              y1={height / 2}
              y2={height / 2}
              className="ds-histogram__grid"
              vectorEffect="non-scaling-stroke"
            />
          </>
        )}
        {bars.map((bar, index) => {
          const x = index * BAR_WIDTH;
          const inSelection = index >= low && index <= high;
          const segments: { key: string; y: number; h: number; color: string }[] = [];
          if (bar.total !== null) {
            if (stackOrder.length === 0) {
              const h = (bar.total / max) * height;
              segments.push({ key: 'total', y: height - h, h, color: TOTAL_COLOR });
            } else {
              let y = height;
              for (const item of stackOrder) {
                const value = bar.parts.get(item.key) ?? 0;
                if (value <= 0) continue;
                const h = (value / max) * height;
                y -= h;
                segments.push({ key: item.key, y, h, color: item.color });
              }
            }
          }
          return (
            <g key={bar.startMs}>
              {inSelection && (
                <rect
                  x={x}
                  y={0}
                  width={BAR_WIDTH}
                  height={height}
                  className="ds-histogram__brush"
                />
              )}
              {segments.map((segment) => (
                <rect
                  key={segment.key}
                  x={x + BAR_GAP / 2}
                  y={segment.y}
                  width={BAR_WIDTH - BAR_GAP}
                  height={segment.h}
                  fill={segment.color}
                />
              ))}
              {bar.total === null && (
                <rect
                  x={x + BAR_GAP / 2}
                  y={height - 4}
                  width={BAR_WIDTH - BAR_GAP}
                  height={4}
                  fill="none"
                  stroke="var(--text-muted)"
                  strokeDasharray="2 2"
                />
              )}
              <rect
                data-testid="histogram-bar"
                data-index={index}
                x={x}
                y={0}
                width={BAR_WIDTH}
                height={height}
                fill="transparent"
                style={{ cursor: onSelect === undefined ? 'default' : 'col-resize' }}
                onMouseDown={(event) => {
                  event.preventDefault();
                  anchorRef.current = index;
                  setAnchor(index);
                  setHover(index);
                }}
                onMouseEnter={() => {
                  if (anchorRef.current !== null) setHover(index);
                }}
                onMouseUp={() => finish(index)}
              >
                <title>{tooltip(bar, series, otherKey, formatTime)}</title>
              </rect>
            </g>
          );
        })}
      </svg>
      </div>
      {formatTick !== undefined && bars.length > 0 && (
        <div className="ds-histogram__axis" aria-hidden="true">
          {tickIndexes(bars.length).map((index) => {
            const bar = bars[index];
            if (bar === undefined) return null;
            const left = ((index + 0.5) / bars.length) * 100;
            return (
              <span
                key={index}
                className="ds-histogram__tick"
                style={{ left: `${left}%` }}
              >
                {formatTick(bar.startMs)}
              </span>
            );
          })}
        </div>
      )}
      {(series.length > 0 || otherKey !== undefined) && (
        <ul className="ds-histogram__legend">
          {series.map((item, at) => (
            <li key={item.key}>
              <span className="ds-histogram__swatch" style={{ background: seriesColor(at) }} />
              {item.label}
            </li>
          ))}
          {otherKey !== undefined && (
            <li>
              <span className="ds-histogram__swatch" style={{ background: OTHER_COLOR }} />
              기타
            </li>
          )}
        </ul>
      )}
    </div>
  );
}
