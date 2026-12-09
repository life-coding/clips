/**
 * 간트형 가로 막대(J14, M-DD1 공격 타임라인). 행 = 묶음(존), 막대 하나 = 대상 하나(공격), 길이 = 시작~끝.
 *
 * 진행 중(`endMs: null`)인 막대는 오른쪽 끝을 지금 시각까지 늘리고 **끝을 열어 둔다**: 막대 끝에 둥근 모서리가 없고 점선 꼬리와
 * "진행 중" 글자를 단다(security-content.md §4.3 M-DD1: 오른쪽 끝이 열림, 깜박임 없음). 색만으로 알리지 않는다.
 * 기간 밖에서 시작한 막대는 왼쪽 끝에서 잘린다(◀ 표시).
 * 같은 행에서 겹치는 막대는 줄(lane)을 나눠 아래로 쌓는다 — 한 존에 공격이 동시에 둘이면 포개져 하나로 보이면 안 된다.
 */
import { useRef, useState } from 'react';
import { formatDateTime } from '@web/api-client';
import { ChartTooltip, formatTick, onActivate, useElementWidth, VizEmpty } from './shared.tsx';

export interface GanttRow {
  readonly key: string;
  readonly label: string;
}

export interface GanttBar {
  readonly key: string;
  readonly rowKey: string;
  readonly label: string;
  readonly startMs: number;
  /** `null`이면 진행 중. */
  readonly endMs: number | null;
  /** 풍선에 더 적을 줄(예: 최고 속도). 글자로만 그린다. */
  readonly details?: readonly string[];
}

export interface GanttChartProps {
  readonly rows: readonly GanttRow[];
  readonly bars: readonly GanttBar[];
  readonly fromMs: number;
  readonly toMs: number;
  /** 진행 중 막대를 늘릴 끝. 보통 지금 시각(기간 끝과 같다). */
  readonly nowMs: number;
  readonly label: string;
  readonly onPick?: (bar: GanttBar) => void;
}

const LABEL_W = 96;
const ROW_H = 28;
const BAR_H = 14;
const AXIS_H = 22;
/** 너무 짧은 막대도 누를 수 있게 최소 폭(px). */
const MIN_BAR_W = 4;

export function GanttChart({ rows, bars, fromMs, toMs, nowMs, label, onPick }: GanttChartProps) {
  const holder = useRef<HTMLDivElement | null>(null);
  const width = useElementWidth(holder);
  const [hover, setHover] = useState<{ readonly bar: GanttBar; readonly x: number; readonly y: number } | null>(null);
  if (rows.length === 0 || bars.length === 0 || toMs <= fromMs) return <VizEmpty text="기간 안에 막대가 없다" />;

  const lanes = assignLanes(rows, bars, nowMs);
  const plotW = Math.max(60, width - LABEL_W - 12);
  const xOf = (ms: number): number => LABEL_W + ((Math.min(Math.max(ms, fromMs), toMs) - fromMs) / (toMs - fromMs)) * plotW;
  const totalLanes = lanes.rowStart.at(-1) ?? 0;
  const height = totalLanes * ROW_H + AXIS_H;
  const ticks = Array.from({ length: 6 }, (_, at) => fromMs + ((toMs - fromMs) * at) / 5);
  const open = bars.filter((bar) => bar.endMs === null).length;

  return (
    <div className="ds-viz ds-viz--gantt" ref={holder}>
      <svg
        className="ds-viz__svg"
        width={width}
        height={height}
        role="group"
        aria-label={`${label}: 막대 ${bars.length}개, 진행 중 ${open}개`}
        onMouseLeave={() => setHover(null)}
      >
        {ticks.map((tick) => (
          <g key={tick}>
            <line className="ds-viz__grid" x1={xOf(tick)} x2={xOf(tick)} y1={0} y2={totalLanes * ROW_H} />
            <text className="ds-viz__axis" x={xOf(tick)} y={height - 6} textAnchor="middle">
              {formatTick(tick, toMs - fromMs)}
            </text>
          </g>
        ))}
        {rows.map((row, at) => (
          <g key={row.key}>
            <line className="ds-viz__rowline" x1={0} x2={LABEL_W + plotW} y1={(lanes.rowStart[at + 1] ?? 0) * ROW_H} y2={(lanes.rowStart[at + 1] ?? 0) * ROW_H} />
            <text className="ds-viz__rowlabel" x={LABEL_W - 8} y={(lanes.rowStart[at] ?? 0) * ROW_H + ROW_H / 2} textAnchor="end" dominantBaseline="middle">
              {row.label.length > 14 ? `${row.label.slice(0, 13)}…` : row.label}
              <title>{row.label}</title>
            </text>
          </g>
        ))}
        {bars.map((bar) => {
          const lane = lanes.laneOf.get(bar.key);
          if (lane === undefined) return null;
          const inProgress = bar.endMs === null;
          const x1 = xOf(bar.startMs);
          const x2 = Math.max(x1 + MIN_BAR_W, xOf(bar.endMs ?? nowMs));
          const y = lane * ROW_H + (ROW_H - BAR_H) / 2;
          const clippedLeft = bar.startMs < fromMs;
          const name = `${bar.label}, ${formatDateTime(bar.startMs)} 시작, ${inProgress ? '진행 중' : `${formatDateTime(bar.endMs ?? 0)} 끝`}`;
          return (
            <g
              key={bar.key}
              className={inProgress ? 'ds-viz__gbar ds-viz__gbar--open' : 'ds-viz__gbar'}
              tabIndex={onPick === undefined ? undefined : 0}
              role={onPick === undefined ? undefined : 'button'}
              aria-label={name}
              onClick={onPick === undefined ? undefined : () => onPick(bar)}
              onKeyDown={onActivate(onPick === undefined ? undefined : () => onPick(bar))}
              onMouseMove={(event) => {
                const box = holder.current?.getBoundingClientRect();
                setHover({ bar, x: event.clientX - (box?.left ?? 0), y: event.clientY - (box?.top ?? 0) });
              }}
            >
              {/* 진행 중은 오른쪽 모서리를 둥글리지 않는다(닫히지 않았다). 끝난 막대는 양쪽 4px 둥근 끝. */}
              <rect className="ds-viz__gbarrect" x={x1} y={y} width={x2 - x1} height={BAR_H} rx={inProgress ? 0 : 3} />
              {inProgress && (
                <>
                  <line className="ds-viz__gbartail" x1={x2} x2={x2 + 10} y1={y + BAR_H / 2} y2={y + BAR_H / 2} />
                  <text className="ds-viz__gbaropen" x={Math.max(LABEL_W + 4, x2 - 4)} y={y - 2} textAnchor="end">
                    진행 중
                  </text>
                </>
              )}
              {clippedLeft && (
                <text className="ds-viz__gbarclip" x={x1 + 2} y={y + BAR_H / 2} dominantBaseline="middle">
                  ◀
                </text>
              )}
              <rect className="ds-viz__hit" x={x1 - 2} y={lane * ROW_H} width={x2 - x1 + 14} height={ROW_H} />
            </g>
          );
        })}
      </svg>
      {hover !== null && (
        <ChartTooltip x={Math.min(hover.x + 12, width - 220)} y={Math.max(0, hover.y - 10)}>
          <div className="ds-viz__tiphead">{hover.bar.label}</div>
          <div className="ds-viz__tiprow">시작 {formatDateTime(hover.bar.startMs)}</div>
          <div className="ds-viz__tiprow">{hover.bar.endMs === null ? '진행 중' : `마지막 ${formatDateTime(hover.bar.endMs)}`}</div>
          {(hover.bar.details ?? []).map((line) => (
            <div key={line} className="ds-viz__tiprow">
              {line}
            </div>
          ))}
        </ChartTooltip>
      )}
    </div>
  );
}

interface Lanes {
  /** 행마다 첫 줄 번호. 길이 = 행 수 + 1(마지막은 전체 줄 수). */
  readonly rowStart: readonly number[];
  /** 막대 키 → 그릴 줄 번호(전체 기준). */
  readonly laneOf: ReadonlyMap<string, number>;
}

/** 행 안에서 겹치는 막대를 줄로 나눈다(시작 순, 들어갈 수 있는 첫 줄). 진행 중 막대의 끝은 `nowMs`. */
export function assignLanes(rows: readonly GanttRow[], bars: readonly GanttBar[], nowMs: number): Lanes {
  const rowStart: number[] = [];
  const laneOf = new Map<string, number>();
  let next = 0;
  for (const row of rows) {
    rowStart.push(next);
    const ends: number[] = [];
    const own = bars.filter((bar) => bar.rowKey === row.key).sort((a, b) => a.startMs - b.startMs);
    for (const bar of own) {
      let lane = ends.findIndex((end) => end <= bar.startMs);
      if (lane < 0) {
        lane = ends.length;
        ends.push(0);
      }
      ends[lane] = bar.endMs ?? nowMs;
      laneOf.set(bar.key, next + lane);
    }
    next += Math.max(1, ends.length);
  }
  rowStart.push(next);
  return { rowStart, laneOf };
}
