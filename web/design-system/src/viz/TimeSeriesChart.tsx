/**
 * 시계열 부품 세 가지(J14, spec/content/README.md §4.8): `line`(선), `stacked`(누적 막대), `mirror`(위·아래 거울 영역).
 *
 * - x = 버킷(시작 시각), 버킷 사이 간격은 같다. 빈 버킷은 부르는 쪽이 0으로 채워 넘긴다(StatsResult: 빈 버킷은 행이 없다).
 * - `null` 값은 "모른다"라서 선을 끊고 막대를 그리지 않는다. 0으로 잇지 않는다(common.yaml §6).
 * - 거울: `side: 'up'` 계열은 0 위로, `'down'` 계열은 0 아래로 쌓는다. 축은 하나(위·아래 같은 눈금, 아래는 부호만 뒤집어 적는다).
 * - 마우스: 버킷 칸 전체가 누를 자리다(마크보다 크게). 올리면 세로선과 그 버킷의 계열 값 풍선, 누르면 `onPick(버킷, 계열)`.
 *   누적 막대·거울은 누른 조각의 계열, 선은 포인터에 가장 가까운 선의 계열을 넘긴다.
 * - 십자선 맞추기(J23): `CrosshairProvider` 아래면 올린 시각을 알리고, 다른 그림이 알린 시각에 옅은 세로선을 긋는다.
 * - 끌어서 고르기(J23): `onRange`가 있으면 버킷 칸을 누른 채 끌어 구간을 고른다(놓은 버킷까지 포함). 같은 칸에서 놓으면 그냥 누르기다.
 * 키보드·화면 낭독기는 위젯 틀의 "표로 보기"가 같은 값을 표로 준다(그림은 `role="img"` + 요약).
 */
import { useEffect, useId, useMemo, useRef, useState, type MouseEvent } from 'react';
import { bucketOf, useCrosshair } from './crosshair.tsx';
import { formatDateTime } from '@web/api-client';
import {
  ChartLegend,
  ChartTooltip,
  formatTick,
  formatValue,
  niceTicks,
  timeTickIndexes,
  pickFromPointer,
  useElementWidth,
  VizEmpty,
  type LegendItem,
  type PickIntent,
  type ValueUnit,
} from './shared.tsx';

export type TimeSeriesMode = 'line' | 'stacked' | 'mirror';

export interface TimeSeries {
  readonly key: string;
  readonly label: string;
  readonly color: string;
  /** `bucketsMs`와 같은 길이. */
  readonly values: readonly (number | null)[];
  /** 거울 모드에서 위·아래. 다른 모드는 무시한다. */
  readonly side?: 'up' | 'down';
  /** 앞 계열과 같은 색을 나눠 쓴다(차단 묶음의 deny·drop) — 선은 점선, 막대·영역은 옅게. 색만으로 가르지 않게 범례에도 같은 표시. */
  readonly muted?: boolean;
}

export interface TimeSeriesChartProps {
  readonly mode: TimeSeriesMode;
  /** 버킷 시작 시각(epoch ms), 오름차순. */
  readonly bucketsMs: readonly number[];
  /** 버킷 길이(ms). 풍선의 구간 끝을 적는 데 쓴다. */
  readonly bucketSpanMs: number;
  readonly series: readonly TimeSeries[];
  readonly unit?: ValueUnit;
  /** 그림 높이(px). 범례는 따로 더해진다. */
  readonly height?: number;
  /** 그림의 접근성 이름(위젯 제목). */
  readonly label: string;
  /** 거울 모드의 위·아래 이름(예: 인바운드·아웃바운드). */
  readonly upLabel?: string;
  readonly downLabel?: string;
  /** `pick`(J16): 어떻게 눌렀는지(그냥·Ctrl·오른쪽 누르기). */
  readonly onPick?: (bucketIndex: number, seriesKey: string | null, pick?: PickIntent) => void;
  /** 끌어서 고른 버킷 구간(J23, 양 끝 포함, from ≤ to, 둘이 다름). 없으면 끌기를 받지 않는다. */
  readonly onRange?: (fromIndex: number, toIndex: number) => void;
  /**
   * 기준선 띠(J15, README §4.22): 버킷마다 [low, high]. 본문 글자색 옅은 띠로 데이터 뒤에. 거울 모드는 `side`(위·아래)마다 하나.
   */
  readonly bands?: readonly ChartBand[];
  /** 지난주 같은 시각 흐린 선(J15). */
  readonly ghosts?: readonly ChartGhost[];
  /** 띠 밖 버킷 점(J15): 나쁜 쪽 = 주황, 그 밖 = 파랑. 화면 읽기 문구는 그림 요약에 센다. */
  readonly marks?: readonly ChartMark[];
  /** 음영 구간(J15 `layers.shade` — 공격 시간): 상태 "위험" 색 옅게, 모든 계열 뒤. 위에 작은 글자. */
  readonly shades?: readonly ChartShade[];
  /** x축 눈금을 그리지 않는다(겹쳐 그린 층의 위쪽 층). */
  readonly hideTimeAxis?: boolean;
}

export interface ChartBand {
  readonly side?: 'up' | 'down';
  readonly low: readonly (number | null)[];
  readonly high: readonly (number | null)[];
}

export interface ChartGhost {
  readonly label: string;
  readonly side?: 'up' | 'down';
  readonly values: readonly (number | null)[];
}

export interface ChartMark {
  readonly index: number;
  readonly value: number;
  readonly side?: 'up' | 'down';
  readonly tone: 'bad' | 'low';
  readonly direction: 'above' | 'below';
}

export interface ChartShade {
  readonly fromMs: number;
  readonly toMs: number;
  readonly label?: string;
}

const MARGIN = { left: 60, right: 10, top: 10, bottom: 22 } as const;
/** 막대 사이 표면 간격(dataviz: 2px). 버킷이 좁으면 줄인다. */
const BAR_GAP = 2;

interface Geometry {
  readonly width: number;
  readonly plotW: number;
  readonly plotH: number;
  readonly bucketW: number;
  /** 값 → y 좌표. */
  readonly y: (value: number) => number;
  readonly ticks: readonly number[];
  readonly zeroY: number;
}

function stackTotals(series: readonly TimeSeries[], length: number, side?: 'up' | 'down'): number[] {
  const totals = new Array<number>(length).fill(0);
  for (const s of series) {
    if (side !== undefined && (s.side ?? 'up') !== side) continue;
    s.values.forEach((value, at) => {
      if (value !== null && value > 0) totals[at] = (totals[at] ?? 0) + value;
    });
  }
  return totals;
}

export function TimeSeriesChart({
  mode,
  bucketsMs,
  bucketSpanMs,
  series,
  unit = 'count',
  height = 180,
  label,
  upLabel,
  downLabel,
  onPick,
  onRange,
  bands = [],
  ghosts = [],
  marks = [],
  shades = [],
  hideTimeAxis = false,
}: TimeSeriesChartProps) {
  const holder = useRef<HTMLDivElement | null>(null);
  const width = useElementWidth(holder);
  const [hover, setHover] = useState<{ readonly index: number; readonly x: number; readonly y: number } | null>(null);
  const n = bucketsMs.length;
  const chartId = useId();
  const shared = useCrosshair();
  // 끌기: 누른·지금 버킷은 ref가 원본이다 — 빠른 끌기는 React가 그리기 전에 놓기까지 끝난다. 상태(brush)는 그리기용.
  const dragFrom = useRef<number | null>(null);
  const dragTo = useRef<number | null>(null);
  const dragged = useRef(false);
  const [brush, setBrush] = useState<{ readonly from: number; readonly to: number } | null>(null);
  useEffect(() => {
    if (onRange === undefined) return undefined;
    // 그림 밖에서 놓아도 끝낸다.
    const onUp = (): void => {
      const from = dragFrom.current;
      const to = dragTo.current;
      dragFrom.current = null;
      dragTo.current = null;
      if (from === null) return;
      setBrush(null);
      if (to !== null && from !== to) {
        dragged.current = true;
        onRange(Math.min(from, to), Math.max(from, to));
      }
    };
    globalThis.addEventListener('mouseup', onUp);
    return () => globalThis.removeEventListener('mouseup', onUp);
  }, [onRange]);
  const leaveShared = shared?.leave;
  useEffect(() => () => leaveShared?.(chartId), [leaveShared, chartId]);

  const geometry = useMemo<Geometry>(() => {
    const plotW = Math.max(40, width - MARGIN.left - MARGIN.right);
    const plotH = Math.max(40, height - MARGIN.top - MARGIN.bottom);
    let max = 0;
    if (mode === 'line') {
      for (const s of series) for (const v of s.values) if (v !== null && v > max) max = v;
    } else if (mode === 'stacked') {
      max = Math.max(0, ...stackTotals(series, n));
    } else {
      max = Math.max(0, ...stackTotals(series, n, 'up'), ...stackTotals(series, n, 'down'));
    }
    // 띠·지난주 선도 눈금 안에 든다(잘리면 "평소보다 많음"을 잘못 읽는다).
    for (const band of bands) for (const v of band.high) if (v !== null && v > max) max = v;
    for (const ghost of ghosts) for (const v of ghost.values) if (v !== null && v > max) max = v;
    const ticks = niceTicks(max, mode === 'mirror' ? 2 : 4);
    const top = ticks.at(-1) ?? 1;
    if (mode === 'mirror') {
      const half = plotH / 2;
      const zeroY = MARGIN.top + half;
      return { width, plotW, plotH, bucketW: plotW / Math.max(1, n), ticks, zeroY, y: (v) => zeroY - (v / top) * half };
    }
    const zeroY = MARGIN.top + plotH;
    return { width, plotW, plotH, bucketW: plotW / Math.max(1, n), ticks, zeroY, y: (v) => zeroY - (v / top) * plotH };
  }, [width, height, mode, series, n, bands, ghosts]);

  if (n === 0 || series.length === 0) return <VizEmpty />;

  const x0 = (at: number): number => MARGIN.left + at * geometry.bucketW;
  const spanMs = (bucketsMs.at(-1) ?? 0) - (bucketsMs[0] ?? 0) + bucketSpanMs;
  const legend: LegendItem[] = series.map((s) => ({ key: s.key, label: s.label, color: s.color, ...(s.muted === true ? { muted: true } : {}) }));

  const nearestLine = (index: number, pointerY: number): string | null => {
    let best: { key: string; distance: number } | null = null;
    for (const s of series) {
      const value = s.values[index];
      if (value === null || value === undefined) continue;
      const distance = Math.abs(geometry.y(value) - pointerY);
      if (best === null || distance < best.distance) best = { key: s.key, distance };
    }
    return best?.key ?? null;
  };

  const onMove = (event: MouseEvent<SVGRectElement>, index: number): void => {
    const box = holder.current?.getBoundingClientRect();
    setHover({ index, x: event.clientX - (box?.left ?? 0), y: event.clientY - (box?.top ?? 0) });
    const at = bucketsMs[index];
    if (at !== undefined) shared?.point(at, chartId);
    if (dragFrom.current !== null && dragTo.current !== index) {
      dragTo.current = index;
      setBrush({ from: dragFrom.current, to: index });
    }
  };
  const echoIndex =
    hover === null && shared !== null && shared.state.timeMs !== null && shared.state.source !== chartId ? bucketOf(bucketsMs, bucketSpanMs, shared.state.timeMs) : -1;

  const above = marks.filter((mark) => mark.direction === 'above').length;
  const below = marks.length - above;
  const summary = `${label}: ${formatDateTime(bucketsMs[0] ?? 0) ?? ''}부터 버킷 ${n}개, 계열 ${series.map((s) => s.label).join(', ')}${
    bands.length > 0 ? `. 평소 범위 띠, 평소보다 많음 ${above}개·적음 ${below}개` : ''
  }${shades.length > 0 ? `. 음영 구간 ${shades.length}개` : ''}`;
  const sideY = (value: number, side?: 'up' | 'down'): number => (mode === 'mirror' && side === 'down' ? 2 * geometry.zeroY - geometry.y(value) : geometry.y(value));
  const startMs = bucketsMs[0] ?? 0;
  const endMs = (bucketsMs.at(-1) ?? 0) + bucketSpanMs;
  const xOfTime = (ms: number): number => MARGIN.left + ((Math.min(Math.max(ms, startMs), endMs) - startMs) / Math.max(1, endMs - startMs)) * geometry.plotW;

  return (
    <div className="ds-viz ds-viz--timeseries" ref={holder}>
      <svg
        className="ds-viz__svg"
        width={geometry.width}
        height={height}
        role="img"
        aria-label={summary}
        onMouseLeave={() => {
          setHover(null);
          shared?.leave(chartId);
        }}
      >
        {/* 격자·축은 뒤로 물린다. */}
        {geometry.ticks.map((tick) => (
          <g key={`t${tick}`}>
            <line className="ds-viz__grid" x1={MARGIN.left} x2={MARGIN.left + geometry.plotW} y1={geometry.y(tick)} y2={geometry.y(tick)} />
            <text className="ds-viz__axis" x={MARGIN.left - 6} y={geometry.y(tick)} textAnchor="end" dominantBaseline="middle">
              {formatValue(tick, unit)}
            </text>
            {mode === 'mirror' && tick > 0 && (
              <>
                <line className="ds-viz__grid" x1={MARGIN.left} x2={MARGIN.left + geometry.plotW} y1={2 * geometry.zeroY - geometry.y(tick)} y2={2 * geometry.zeroY - geometry.y(tick)} />
                <text className="ds-viz__axis" x={MARGIN.left - 6} y={2 * geometry.zeroY - geometry.y(tick)} textAnchor="end" dominantBaseline="middle">
                  {formatValue(tick, unit)}
                </text>
              </>
            )}
          </g>
        ))}
        <line className="ds-viz__baseline" x1={MARGIN.left} x2={MARGIN.left + geometry.plotW} y1={geometry.zeroY} y2={geometry.zeroY} />
        {mode === 'mirror' && upLabel !== undefined && (
          <text className="ds-viz__sidelabel" x={MARGIN.left + 6} y={MARGIN.top + 10}>
            ▲ {upLabel}
          </text>
        )}
        {mode === 'mirror' && downLabel !== undefined && (
          <text className="ds-viz__sidelabel" x={MARGIN.left + 6} y={MARGIN.top + geometry.plotH - 4}>
            ▼ {downLabel}
          </text>
        )}
        {(hideTimeAxis ? [] : timeTickIndexes(n)).map((at) => (
          <text key={`x${at}`} className="ds-viz__axis" x={x0(at) + geometry.bucketW / 2} y={height - 6} textAnchor="middle">
            {formatTick(bucketsMs[at] ?? 0, spanMs)}
          </text>
        ))}

        {shades.map((shade, at) => {
          if (shade.toMs <= startMs || shade.fromMs >= endMs) return null;
          const left = xOfTime(shade.fromMs);
          const right = Math.max(left + 2, xOfTime(shade.toMs));
          return (
            <g key={`s${at}`} className="ds-viz__shade">
              <rect x={left} y={MARGIN.top} width={right - left} height={geometry.plotH} />
              {shade.label !== undefined && (
                <text className="ds-viz__shadelabel" x={left + 3} y={MARGIN.top + 10}>
                  {shade.label}
                </text>
              )}
            </g>
          );
        })}
        {bands.map((band, at) => {
          const upper: string[] = [];
          const lower: string[] = [];
          for (let i = 0; i < n; i += 1) {
            const low = band.low[i];
            const high = band.high[i];
            if (low === null || low === undefined || high === null || high === undefined) continue;
            const px = x0(i) + geometry.bucketW / 2;
            upper.push(`${px.toFixed(1)},${sideY(high, band.side).toFixed(1)}`);
            lower.push(`${px.toFixed(1)},${sideY(low, band.side).toFixed(1)}`);
          }
          if (upper.length === 0) return null;
          return <path key={`b${at}`} className="ds-viz__band" d={`M${upper.join('L')}L${lower.reverse().join('L')}Z`} />;
        })}
        {mode === 'line' && <Lines series={series} x0={x0} geometry={geometry} />}
        {mode === 'stacked' && <Bars series={series} x0={x0} geometry={geometry} n={n} onPick={onPick} />}
        {mode === 'mirror' && <MirrorAreas series={series} x0={x0} geometry={geometry} n={knownLength(series, n)} />}
        {ghosts.map((ghost, at) => {
          const points: string[] = [];
          ghost.values.forEach((value, i) => {
            if (value === null || value === undefined) return;
            points.push(`${(x0(i) + geometry.bucketW / 2).toFixed(1)},${sideY(value, ghost.side).toFixed(1)}`);
          });
          return points.length < 2 ? null : <path key={`g${at}`} className="ds-viz__ghost" d={`M${points.join('L')}`} />;
        })}
        {marks.map((mark) => (
          <circle
            key={`m${mark.index}:${mark.side ?? ''}`}
            className={mark.tone === 'bad' ? 'ds-viz__mark ds-viz__mark--bad' : 'ds-viz__mark ds-viz__mark--low'}
            cx={x0(mark.index) + geometry.bucketW / 2}
            cy={sideY(mark.value, mark.side)}
            r={3}
          />
        ))}

        {brush !== null && brush.from !== brush.to && (
          <rect
            className="ds-viz__brush"
            data-testid="chart-brush"
            x={x0(Math.min(brush.from, brush.to))}
            y={MARGIN.top}
            width={(Math.abs(brush.to - brush.from) + 1) * geometry.bucketW}
            height={geometry.plotH}
          />
        )}
        {echoIndex >= 0 && (
          <line
            className="ds-viz__crosshair ds-viz__crosshair--echo"
            data-testid="crosshair-echo"
            x1={x0(echoIndex) + geometry.bucketW / 2}
            x2={x0(echoIndex) + geometry.bucketW / 2}
            y1={MARGIN.top}
            y2={MARGIN.top + geometry.plotH}
          />
        )}
        {hover !== null && (
          <line
            className="ds-viz__crosshair"
            x1={x0(hover.index) + geometry.bucketW / 2}
            x2={x0(hover.index) + geometry.bucketW / 2}
            y1={MARGIN.top}
            y2={MARGIN.top + geometry.plotH}
          />
        )}
        {/* 누를 자리: 버킷 칸 전체(마크보다 크게, dataviz 상호작용 규칙). 누적 막대는 조각이 먼저 받는다. */}
        {bucketsMs.map((startMs, at) => (
          <rect
            key={startMs}
            className="ds-viz__hit"
            x={x0(at)}
            y={MARGIN.top}
            width={geometry.bucketW}
            height={geometry.plotH}
            onMouseMove={(event) => onMove(event, at)}
            onMouseDown={
              onRange === undefined
                ? undefined
                : (event) => {
                    // 왼쪽 단추만, 고치개 없이(Ctrl·Shift 누르기는 메뉴·새 탭 뜻이 있다).
                    if (event.button !== 0 || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return;
                    event.preventDefault();
                    dragFrom.current = at;
                    dragTo.current = at;
                    dragged.current = false;
                    setBrush({ from: at, to: at });
                  }
            }
            onClick={
              onPick === undefined
                ? undefined
                : (event) => {
                    // 끌기를 마친 놓기에서 생긴 누르기는 버린다.
                    if (dragged.current) {
                      dragged.current = false;
                      return;
                    }
                    const box = holder.current?.getBoundingClientRect();
                    const pointerY = event.clientY - (box?.top ?? 0);
                    onPick(at, mode === 'line' ? nearestLine(at, pointerY) : mirrorSide(pointerY, geometry, series, at), pickFromPointer(event));
                  }
            }
            onContextMenu={
              onPick === undefined
                ? undefined
                : (event) => {
                    event.preventDefault();
                    const box = holder.current?.getBoundingClientRect();
                    const pointerY = event.clientY - (box?.top ?? 0);
                    onPick(at, mode === 'line' ? nearestLine(at, pointerY) : mirrorSide(pointerY, geometry, series, at), pickFromPointer(event, true));
                  }
            }
            style={onPick === undefined ? undefined : { cursor: 'pointer' }}
          />
        ))}
      </svg>
      {hover !== null && (
        <ChartTooltip x={Math.min(hover.x + 12, geometry.width - 200)} y={Math.max(0, hover.y - 10)}>
          <div className="ds-viz__tiphead">
            {formatDateTime(bucketsMs[hover.index] ?? 0)} ~ {formatDateTime((bucketsMs[hover.index] ?? 0) + bucketSpanMs)?.slice(11)}
          </div>
          {series.map((s) => (
            <div key={s.key} className="ds-viz__tiprow">
              <span className="ds-viz__swatch" style={{ background: s.color }} aria-hidden="true" />
              <span className="ds-viz__tiplabel">
                {mode === 'mirror' ? `${s.side === 'down' ? '▼' : '▲'} ` : ''}
                {s.label}
              </span>
              <span className="ds-viz__tipvalue">{formatValue(s.values[hover.index] ?? null, unit)}</span>
            </div>
          ))}
          {bands.map((band, at) => {
            const low = band.low[hover.index];
            const high = band.high[hover.index];
            if (low === null || low === undefined || high === null || high === undefined) return null;
            return (
              <div key={`tb${at}`} className="ds-viz__tiprow ds-viz__tiprow--muted">
                <span className="ds-viz__tiplabel">{band.side === 'down' ? '▼ ' : band.side === 'up' ? '▲ ' : ''}평소</span>
                <span className="ds-viz__tipvalue">
                  {formatValue(low, unit)}~{formatValue(high, unit)}
                </span>
              </div>
            );
          })}
          {ghosts.map((ghost, at) => (
            <div key={`tg${at}`} className="ds-viz__tiprow ds-viz__tiprow--muted">
              <span className="ds-viz__tiplabel">{ghost.label}</span>
              <span className="ds-viz__tipvalue">{formatValue(ghost.values[hover.index] ?? null, unit)}</span>
            </div>
          ))}
        </ChartTooltip>
      )}
      <ChartLegend items={dedupeLegend(legend)} />
    </div>
  );
}

/** 끝에서부터 모든 계열이 `null`(모른다)인 버킷을 뺀 길이. 영역은 모르는 끝을 0으로 떨어뜨려 그리지 않는다. */
function knownLength(series: readonly TimeSeries[], n: number): number {
  let length = n;
  while (length > 0 && series.every((s) => s.values[length - 1] === null || s.values[length - 1] === undefined)) length -= 1;
  return length;
}

/** 거울 모드는 같은 계열(색)이 위·아래 두 번 나온다. 범례는 색당 한 번. */
function dedupeLegend(items: readonly LegendItem[]): LegendItem[] {
  const seen = new Map<string, LegendItem>();
  for (const item of items) if (!seen.has(item.label)) seen.set(item.label, item);
  return [...seen.values()];
}

/** 거울·누적에서 포인터가 가리키는 조각의 계열. 못 찾으면 `null`. */
function mirrorSide(pointerY: number, geometry: Geometry, series: readonly TimeSeries[], at: number): string | null {
  let upBase = 0;
  let downBase = 0;
  for (const s of series) {
    const value = s.values[at];
    if (value === null || value === undefined || value <= 0) continue;
    if ((s.side ?? 'up') === 'up') {
      const top = geometry.y(upBase + value);
      const bottom = geometry.y(upBase);
      if (pointerY >= top && pointerY <= bottom) return s.key;
      upBase += value;
    } else {
      const top = 2 * geometry.zeroY - geometry.y(downBase);
      const bottom = 2 * geometry.zeroY - geometry.y(downBase + value);
      if (pointerY >= top && pointerY <= bottom) return s.key;
      downBase += value;
    }
  }
  return null;
}

function Lines({ series, x0, geometry }: { readonly series: readonly TimeSeries[]; readonly x0: (at: number) => number; readonly geometry: Geometry }) {
  return (
    <>
      {series.map((s) => {
        // null에서 선을 끊는다: 이어진 구간마다 path 조각 하나.
        let d = '';
        let open = false;
        s.values.forEach((value, at) => {
          if (value === null) {
            open = false;
            return;
          }
          const px = x0(at) + geometry.bucketW / 2;
          d += `${open ? 'L' : 'M'}${px.toFixed(1)},${geometry.y(value).toFixed(1)}`;
          open = true;
        });
        return <path key={s.key} className={s.muted === true ? 'ds-viz__line ds-viz__line--muted' : 'ds-viz__line'} d={d} stroke={s.color} />;
      })}
    </>
  );
}

function Bars({
  series,
  x0,
  geometry,
  n,
  onPick,
}: {
  readonly series: readonly TimeSeries[];
  readonly x0: (at: number) => number;
  readonly geometry: Geometry;
  readonly n: number;
  /** `pick`(J16): 어떻게 눌렀는지(그냥·Ctrl·오른쪽 누르기). */
  readonly onPick?: (bucketIndex: number, seriesKey: string | null, pick?: PickIntent) => void;
}) {
  const gap = geometry.bucketW > 6 ? BAR_GAP : 0;
  const barW = Math.max(1, geometry.bucketW - gap);
  const marks = [];
  for (let at = 0; at < n; at += 1) {
    let base = 0;
    for (const s of series) {
      const value = s.values[at];
      if (value === null || value === undefined || value <= 0) continue;
      const top = geometry.y(base + value);
      const bottom = geometry.y(base);
      base += value;
      marks.push(
        <rect
          key={`${at}:${s.key}`}
          className={s.muted === true ? 'ds-viz__bar ds-viz__bar--muted' : 'ds-viz__bar'}
          x={x0(at) + gap / 2}
          y={top}
          width={barW}
          height={Math.max(0.5, bottom - top)}
          fill={s.color}
          onClick={onPick === undefined ? undefined : (event) => {
            // 칸 전체(hit)보다 조각이 먼저: 누른 계열을 그대로 넘긴다.
            event.stopPropagation();
            onPick(at, s.key, pickFromPointer(event));
          }}
          onContextMenu={onPick === undefined ? undefined : (event) => {
            event.preventDefault();
            event.stopPropagation();
            onPick(at, s.key, pickFromPointer(event, true));
          }}
        />,
      );
    }
  }
  return <g className="ds-viz__bars">{marks}</g>;
}

function MirrorAreas({
  series,
  x0,
  geometry,
  n,
}: {
  readonly series: readonly TimeSeries[];
  readonly x0: (at: number) => number;
  readonly geometry: Geometry;
  readonly n: number;
}) {
  const upBase = new Array<number>(n).fill(0);
  const downBase = new Array<number>(n).fill(0);
  const paths = series.map((s) => {
    const down = s.side === 'down';
    const base = down ? downBase : upBase;
    const yOf = (v: number): number => (down ? 2 * geometry.zeroY - geometry.y(v) : geometry.y(v));
    const lower: string[] = [];
    const upper: string[] = [];
    for (let at = 0; at < n; at += 1) {
      const px = x0(at) + geometry.bucketW / 2;
      const from = base[at] ?? 0;
      const value = s.values[at];
      const to = from + (value !== null && value !== undefined && value > 0 ? value : 0);
      lower.push(`${px.toFixed(1)},${yOf(from).toFixed(1)}`);
      upper.push(`${px.toFixed(1)},${yOf(to).toFixed(1)}`);
      base[at] = to;
    }
    const d = `M${upper.join('L')}L${lower.reverse().join('L')}Z`;
    return <path key={`${s.key}:${down ? 'd' : 'u'}`} className={s.muted === true ? 'ds-viz__area ds-viz__area--muted' : 'ds-viz__area'} d={d} fill={s.color} />;
  });
  return <g className="ds-viz__areas">{paths}</g>;
}
