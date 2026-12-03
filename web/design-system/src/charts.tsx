/**
 * 차트 — uPlot 래퍼 두 개(선, 막대).
 *
 * **왜 uPlot인가:** 의존성 0개, 압축 ~17 kB, 1초 주기 갱신에 견딜 만큼 빠르다. 라이선스는 MIT다.
 * J1은 "의존성이 가벼운 것 하나"를 요구한다 — 선(시간 추이)과 막대(Top-N)를 한 라이브러리로
 * 덮는다. 고른 이유와 라이선스는 PR에도 적었다 (AGENTS.md §8).
 *
 * 색 규칙:
 * - 계열 색은 **고정 순서**로 배정한다. 순환시키지 않는다. 계열이 4개를 넘으면 호출자가 잘라야 한다.
 * - 축·격자는 뒤로 물린다. 라이트 모드에서 계열 3·4는 표면 대비가 낮아 **표나 직접 라벨이
 *   반드시 함께** 있어야 한다(tokens.css 머리말).
 * - 축 하나만 쓴다. 단위가 다른 값은 차트를 나눈다.
 *
 * `null` 값은 선을 끊는다. 지표의 `null`은 "모른다"이므로 0으로 이어 그리면 거짓이 된다
 * (common.yaml §6).
 */
import { useEffect, useLayoutEffect, useRef, useState } from 'react';
import uPlot from 'uplot';
import 'uplot/dist/uPlot.min.css';

/** 계열 색 슬롯. 순서가 CVD 안전성의 근거다 — 임의로 바꾸지 않는다. */
const SERIES_VARS = ['--series-1', '--series-2', '--series-3', '--series-4'] as const;

/** 한 차트에 그릴 계열 수 상한. 넘으면 호출자가 "기타"로 묶거나 차트를 나눈다. */
export const MAX_SERIES = SERIES_VARS.length;

function cssValue(root: Element, name: string, fallback: string): string {
  const value = getComputedStyle(root).getPropertyValue(name).trim();
  return value.length > 0 ? value : fallback;
}

/** 축 라벨 글꼴. uPlot은 캔버스에 그려 CSS를 상속하지 않으므로 토큰에서 읽어 넘긴다. */
function axisFont(root: Element): string {
  const size = cssValue(root, '--font-size-xs', '11px');
  const family = cssValue(root, '--font-sans', 'system-ui, sans-serif');
  return `${size} ${family}`;
}

/** 테마가 바뀌면 차트를 다시 만들어야 한다. CSS 변수는 캔버스에 자동 반영되지 않는다. */
function useThemeKey(): string {
  const [key, setKey] = useState(
    () => document.documentElement.dataset['theme'] ?? 'system',
  );
  useEffect(() => {
    const observer = new MutationObserver(() => {
      setKey(document.documentElement.dataset['theme'] ?? 'system');
    });
    observer.observe(document.documentElement, {
      attributes: true,
      attributeFilter: ['data-theme'],
    });
    const media = window.matchMedia('(prefers-color-scheme: dark)');
    const onMedia = (): void => setKey((current) => `${current}:${media.matches ? 'd' : 'l'}`);
    media.addEventListener('change', onMedia);
    // 관찰자와 리스너를 반드시 해제한다. 화면을 오래 열어두면 누적된다.
    return () => {
      observer.disconnect();
      media.removeEventListener('change', onMedia);
    };
  }, []);
  return key;
}

/** 컨테이너 폭을 따라간다. uPlot은 크기를 직접 알려줘야 한다. */
function useElementWidth(ref: React.RefObject<HTMLDivElement | null>): number {
  const [width, setWidth] = useState(0);
  useLayoutEffect(() => {
    const element = ref.current;
    if (element === null) return;
    const observer = new ResizeObserver((entries) => {
      const next = entries[0]?.contentRect.width ?? 0;
      setWidth(Math.max(0, Math.floor(next)));
    });
    observer.observe(element);
    return () => observer.disconnect();
  }, [ref]);
  return width;
}

export interface SeriesSpec {
  readonly label: string;
  /** 값. `null`은 "모른다"이고 선이 끊긴다. */
  readonly values: readonly (number | null)[];
}

export interface LineChartProps {
  /** x축 값. epoch 초다 (uPlot의 기본 시간 단위). */
  readonly x: readonly number[];
  readonly series: readonly SeriesSpec[];
  readonly height?: number;
  /** y축 값 서식. 축과 커서 모두에 쓴다. */
  readonly formatValue?: (value: number) => string;
  /**
   * 촘촘한 패널용(J4). 범례에 커서 값을 싣지 않고 계열 이름만 한 줄로 둔다 — 값 글자가 범례를 여러 줄로
   * 늘려 차트보다 커지는 것을 막는다. 범례 자체는 남긴다(색만으로 구분하지 않기 위해).
   */
  readonly compact?: boolean;
}

/**
 * 시간 추이 선 차트.
 *
 * 계열이 2개 이상이면 범례를 켠다(색만으로 구분하지 않기 위해). 1개면 제목이 이름을 말하므로
 * 범례를 두지 않는다.
 */
export function LineChart({ x, series, height = 140, formatValue, compact = false }: LineChartProps) {
  const holder = useRef<HTMLDivElement | null>(null);
  const chart = useRef<uPlot | null>(null);
  const width = useElementWidth(holder);
  const themeKey = useThemeKey();
  const visible = series.slice(0, MAX_SERIES);

  useEffect(() => {
    const element = holder.current;
    if (element === null || width === 0) return;

    const stroke = cssValue(element, '--text-muted', '#757c8b');
    const grid = cssValue(element, '--grid-line', '#eceef2');
    const axis = cssValue(element, '--axis-line', '#d3d7de');
    const font = axisFont(element);

    const plot = new uPlot(
      {
        width,
        height,
        // 범례는 계열이 2개 이상일 때만. 색만으로 식별하게 두지 않는다.
        legend: { show: visible.length > 1, live: !compact },
        cursor: { y: false, drag: { x: false, y: false } },
        axes: [
          { stroke, font, grid: { stroke: grid, width: 1 }, ticks: { stroke: axis } },
          {
            stroke,
            font,
            grid: { stroke: grid, width: 1 },
            ticks: { stroke: axis },
            size: 56,
            values: (_u, splits) =>
              splits.map((value) =>
                formatValue === undefined ? String(value) : formatValue(value),
              ),
          },
        ],
        series: [
          {},
          ...visible.map((spec, at) => ({
            label: spec.label,
            // 2px 선. 얇은 마크가 기본이다.
            width: 2,
            stroke: cssValue(element, SERIES_VARS[at] ?? '--series-1', '#3563d9'),
            // null에서 선을 끊는다. 0으로 잇지 않는다.
            spanGaps: false,
            value: (_u: uPlot, value: number | null) =>
              value === null ? '데이터 없음' : formatValue === undefined ? String(value) : formatValue(value),
          })),
        ],
      },
      [[...x], ...visible.map((spec) => [...spec.values])] as uPlot.AlignedData,
      element,
    );
    chart.current = plot;
    // 차트를 반드시 파괴한다. 안 하면 캔버스와 리스너가 쌓인다.
    return () => {
      plot.destroy();
      chart.current = null;
    };
    // visible.length와 themeKey가 바뀌면 다시 만든다. 데이터만 바뀌면 아래 effect가 처리한다.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [width, height, visible.length, themeKey, formatValue, compact]);

  useEffect(() => {
    chart.current?.setData(
      [[...x], ...visible.map((spec) => [...spec.values])] as uPlot.AlignedData,
    );
  }, [x, visible]);

  return <div className={compact ? 'ds-chart ds-chart--compact' : 'ds-chart'} ref={holder} />;
}

export interface BarChartProps {
  /** 가로축 라벨. 로그에서 온 값일 수 있으므로 호출자가 미리 정리해서 넘긴다. */
  readonly categories: readonly string[];
  readonly values: readonly (number | null)[];
  readonly label: string;
  readonly height?: number;
  readonly formatValue?: (value: number) => string;
}

/**
 * Top-N 막대 차트.
 *
 * 범주형 x축이므로 x를 0..n-1 색인으로 두고 축 라벨만 바꿔 끼운다. 막대는 하나의 계열이므로
 * 범례를 두지 않고, 값은 표에서 정확히 읽는다(통계 화면은 차트와 표를 함께 보여준다).
 */
export function BarChart({
  categories,
  values,
  label,
  height = 220,
  formatValue,
}: BarChartProps) {
  const holder = useRef<HTMLDivElement | null>(null);
  const chart = useRef<uPlot | null>(null);
  const width = useElementWidth(holder);
  const themeKey = useThemeKey();

  useEffect(() => {
    const element = holder.current;
    if (element === null || width === 0 || categories.length === 0) return;

    const stroke = cssValue(element, '--text-muted', '#757c8b');
    const grid = cssValue(element, '--grid-line', '#eceef2');
    const fill = cssValue(element, '--series-1', '#3563d9');
    const font = axisFont(element);

    const plot = new uPlot(
      {
        width,
        height,
        legend: { show: false },
        cursor: { y: false, drag: { x: false, y: false } },
        scales: { x: { time: false } },
        axes: [
          {
            stroke,
            font,
            grid: { show: false },
            // 범주 라벨. 색인 → 이름.
            values: (_u, splits) =>
              splits.map((value) => categories[Math.round(value)] ?? ''),
            rotate: -30,
            size: 72,
          },
          {
            stroke,
            font,
            grid: { stroke: grid, width: 1 },
            size: 64,
            values: (_u, splits) =>
              splits.map((value) =>
                formatValue === undefined ? String(value) : formatValue(value),
              ),
          },
        ],
        series: [
          {},
          {
            label,
            fill,
            stroke: fill,
            // 막대 사이에 표면 간격을 둔다.
            paths: uPlot.paths.bars?.({ size: [0.7, 60], radius: 0.2 }),
            value: (_u: uPlot, value: number | null) =>
              value === null ? '데이터 없음' : formatValue === undefined ? String(value) : formatValue(value),
          },
        ],
      },
      [categories.map((_, at) => at), [...values]] as uPlot.AlignedData,
      element,
    );
    chart.current = plot;
    return () => {
      plot.destroy();
      chart.current = null;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [width, height, themeKey, categories.length, label, formatValue]);

  useEffect(() => {
    chart.current?.setData(
      [categories.map((_, at) => at), [...values]] as uPlot.AlignedData,
    );
  }, [categories, values]);

  return <div className="ds-chart" ref={holder} />;
}
