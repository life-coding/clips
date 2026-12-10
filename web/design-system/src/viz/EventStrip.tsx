/**
 * 사건 띠(J19, spec/content/README.md §4.31, EN1·EN2): 개체 하나가 **어느 장비에서 언제** 보였는지 — 줄(보통 장비 유형)마다 같은 시간축에 점.
 *
 * - 점 = 버킷 값 > 0. 크기 3단계 = 위젯 안 0 아닌 값의 ⅓·⅔ 분위(작음·중간·큼). 크기만이 아니라 말풍선·화면 낭독에 값을 적는다.
 * - 점이 가까워 겹치면(줄 안에서 이웃 점 간격 < 지름) 한 점으로 묶고 묶인 수를 적는다.
 * - 구간 막대(`spans`, 보통 공격): 맨 아래 줄에 [시작, 끝 또는 지금). 화면 기간 밖은 자른다. 위에 작은 글자.
 * - 점·막대가 단추다(키보드로 닿고 이름이 있다). 어떻게 눌렀는지(`PickIntent`)만 알린다.
 */
import { useRef } from 'react';
import { formatDateTime } from '@web/api-client';
import { formatTick, formatValue, pickHandlers, timeTickIndexes, useElementWidth, VizEmpty, type PickIntent, type ValueUnit } from './shared.tsx';

export interface StripLane {
  readonly key: string;
  readonly label: string;
  /** `bucketsMs`와 같은 길이. */
  readonly values: readonly (number | null)[];
}

export interface StripSpan {
  readonly key: string;
  readonly fromMs: number;
  readonly toMs: number;
  readonly label?: string;
  readonly open: boolean;
}

export interface EventStripProps {
  readonly lanes: readonly StripLane[];
  readonly bucketsMs: readonly number[];
  readonly bucketSpanMs: number;
  readonly spans?: readonly StripSpan[];
  readonly spanLaneLabel?: string;
  readonly unit?: ValueUnit;
  readonly label: string;
  readonly onPick?: (laneKey: string, bucketIndex: number, pick?: PickIntent) => void;
  readonly onPickSpan?: (spanKey: string, pick?: PickIntent) => void;
}

const LABEL_W = 96;
const RIGHT = 10;
const LANE_H = 26;
const AXIS_H = 20;
/** 점 반지름 3단계. */
export const DOT_RADII = [2.5, 4, 6] as const;

/** 0 아닌 값의 ⅓·⅔ 분위 → 크기 단계(0·1·2). */
export function sizeSteps(values: readonly number[]): (value: number) => 0 | 1 | 2 {
  const sorted = values.filter((value) => value > 0).sort((a, b) => a - b);
  if (sorted.length === 0) return () => 0;
  // 분위 경계 = 아래 ⅓·⅔ 구간의 마지막 값(구간 안의 값은 그 단계).
  const q = (fraction: number): number => sorted[Math.max(0, Math.ceil(fraction * sorted.length) - 1)] ?? 0;
  const low = q(1 / 3);
  const high = q(2 / 3);
  return (value) => (value > high ? 2 : value > low ? 1 : 0);
}

interface Dot {
  readonly first: number;
  readonly last: number;
  readonly total: number;
  readonly count: number;
  readonly step: 0 | 1 | 2;
}

/** 줄 하나의 점: 이웃 점과 `minGap` px보다 가까우면 묶는다. */
export function clusterDots(values: readonly (number | null)[], x: (index: number) => number, size: (value: number) => 0 | 1 | 2, minGap: number): Dot[] {
  const dots: Dot[] = [];
  values.forEach((value, index) => {
    if (value === null || value <= 0) return;
    const step = size(value);
    const last = dots.at(-1);
    if (last !== undefined && x(index) - x(last.last) < minGap) {
      dots[dots.length - 1] = { first: last.first, last: index, total: last.total + value, count: last.count + 1, step: Math.max(last.step, step) as 0 | 1 | 2 };
    } else {
      dots.push({ first: index, last: index, total: value, count: 1, step });
    }
  });
  return dots;
}

export function EventStrip({ lanes, bucketsMs, bucketSpanMs, spans = [], spanLaneLabel = '구간', unit = 'count', label, onPick, onPickSpan }: EventStripProps) {
  const holder = useRef<HTMLDivElement | null>(null);
  const width = useElementWidth(holder);
  const n = bucketsMs.length;
  if (n === 0 || (lanes.length === 0 && spans.length === 0)) return <VizEmpty />;
  const plotW = Math.max(40, width - LABEL_W - RIGHT);
  const startMs = bucketsMs[0] ?? 0;
  const endMs = (bucketsMs.at(-1) ?? 0) + bucketSpanMs;
  const x = (index: number): number => LABEL_W + ((index + 0.5) / n) * plotW;
  const xOfTime = (ms: number): number => LABEL_W + ((Math.min(Math.max(ms, startMs), endMs) - startMs) / Math.max(1, endMs - startMs)) * plotW;
  const size = sizeSteps(lanes.flatMap((lane) => lane.values.filter((value): value is number => value !== null)));
  const rows = lanes.length + (spans.length > 0 ? 1 : 0);
  const height = rows * LANE_H + AXIS_H;
  const spanMs = endMs - startMs;
  return (
    <div className="ds-viz ds-viz--strip" ref={holder}>
      <svg className="ds-viz__svg" width={width} height={height} role="group" aria-label={`${label}: 줄 ${lanes.length}개${spans.length > 0 ? `, ${spanLaneLabel} ${spans.length}개` : ''}`}>
        {lanes.map((lane, row) => {
          const y = row * LANE_H + LANE_H / 2;
          const dots = clusterDots(lane.values, x, size, DOT_RADII[2] * 2 + 2);
          return (
            <g key={lane.key}>
              <line className="ds-viz__grid" x1={LABEL_W} x2={LABEL_W + plotW} y1={y} y2={y} />
              <text className="ds-viz__axis" x={LABEL_W - 8} y={y} textAnchor="end" dominantBaseline="middle">
                {lane.label}
              </text>
              {dots.map((dot) => {
                const cx = (x(dot.first) + x(dot.last)) / 2;
                const name = `${lane.label} · ${formatDateTime(bucketsMs[dot.first] ?? 0)}${dot.count > 1 ? ` ~ ${formatDateTime((bucketsMs[dot.last] ?? 0) + bucketSpanMs)?.slice(11)}` : ''} · ${formatValue(dot.total, unit)}`;
                return (
                  <g
                    key={dot.first}
                    className="ds-viz__stripdot"
                    tabIndex={onPick === undefined ? undefined : 0}
                    role={onPick === undefined ? 'img' : 'button'}
                    aria-label={name}
                    {...pickHandlers(onPick === undefined ? undefined : (pick) => onPick(lane.key, dot.first, pick))}
                  >
                    <title>{name}</title>
                    <circle cx={cx} cy={y} r={DOT_RADII[dot.step]} />
                    {dot.count > 1 && (
                      <text className="ds-viz__stripcount" x={cx} y={y - DOT_RADII[2] - 3} textAnchor="middle">
                        {dot.count}
                      </text>
                    )}
                  </g>
                );
              })}
            </g>
          );
        })}
        {spans.length > 0 && (
          <g>
            <text className="ds-viz__axis" x={LABEL_W - 8} y={lanes.length * LANE_H + LANE_H / 2} textAnchor="end" dominantBaseline="middle">
              {spanLaneLabel}
            </text>
            {spans.map((span) => {
              if (span.toMs <= startMs || span.fromMs >= endMs) return null;
              const left = xOfTime(span.fromMs);
              const right = Math.max(left + 3, xOfTime(span.toMs));
              const y = lanes.length * LANE_H + 6;
              const name = `${spanLaneLabel}${span.label === undefined ? '' : ` ${span.label}`} · ${formatDateTime(span.fromMs)} ~ ${span.open ? '진행 중' : formatDateTime(span.toMs)}`;
              return (
                <g
                  key={span.key}
                  className={span.open ? 'ds-viz__stripspan ds-viz__stripspan--open' : 'ds-viz__stripspan'}
                  tabIndex={onPickSpan === undefined ? undefined : 0}
                  role={onPickSpan === undefined ? 'img' : 'button'}
                  aria-label={name}
                  {...pickHandlers(onPickSpan === undefined ? undefined : (pick) => onPickSpan(span.key, pick))}
                >
                  <title>{name}</title>
                  <rect x={left} y={y} width={right - left} height={LANE_H - 12} rx={span.open ? 0 : 2} />
                  {span.label !== undefined && right - left > 24 && (
                    <text className="ds-viz__shadelabel" x={left + 3} y={y - 1}>
                      {span.label}
                    </text>
                  )}
                </g>
              );
            })}
          </g>
        )}
        {timeTickIndexes(n).map((at) => (
          <text key={`x${at}`} className="ds-viz__axis" x={x(at)} y={height - 6} textAnchor="middle">
            {formatTick(bucketsMs[at] ?? 0, spanMs)}
          </text>
        ))}
      </svg>
    </div>
  );
}
