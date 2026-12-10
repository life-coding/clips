/**
 * 공격 전·중·후(J15, spec/content/README.md §4.25 `time.anchor`·`phase_compare`, DL1·DL4) — 순수 계산.
 */
import type { PhaseCompareViz, VizDeriveTerm } from '@web/api-client';
import type { ResultRow } from '../model.ts';
import { matches, matchesAll, timeMs } from './rows.ts';

export const DEFAULT_PAD_MS = 30 * 60_000;

export interface AnchorSpec {
  readonly input: string;
  readonly start: string;
  readonly end: string;
  readonly open_when?: { readonly column: string; readonly equals: string | number };
  readonly part?: 'span' | 'pre' | 'during' | 'post';
  readonly pad?: string;
}

export interface AnchorWindow {
  readonly startMs: number;
  readonly endMs: number;
  /** 끝이 없거나 open_when이 맞아 끝 = 지금. */
  readonly open: boolean;
  readonly padMs: number;
}

const PAD = /^([1-9][0-9]{0,2})([mh])$/;

export function padMs(pad: string | undefined): number {
  const match = pad === undefined ? null : PAD.exec(pad);
  if (match === null) return DEFAULT_PAD_MS;
  return Number(match[1]) * (match[2] === 'h' ? 3_600_000 : 60_000);
}

/** 기준 행 → 공격 구간. 행이 없거나 시작이 없으면 `null`(“공격을 찾지 못했습니다”). */
export function anchorWindow(spec: AnchorSpec, row: ResultRow | undefined, nowMs: number): AnchorWindow | null {
  if (row === undefined) return null;
  const startMs = timeMs(row[spec.start]);
  if (startMs === null) return null;
  const end = timeMs(row[spec.end]);
  const open = end === null || (spec.open_when !== undefined && matches(row, { column: spec.open_when.column, equals: spec.open_when.equals }));
  return { startMs, endMs: open ? nowMs : Math.min(end ?? nowMs, nowMs), open, padMs: padMs(spec.pad) };
}

/** 구간 `part`의 질의 기간(지금보다 뒤는 지금에서 자른다). */
export function anchorRange(window: AnchorWindow, part: AnchorSpec['part'], nowMs: number): { fromMs: number; toMs: number } {
  const clip = (ms: number): number => Math.min(ms, nowMs);
  switch (part ?? 'span') {
    case 'pre':
      return { fromMs: window.startMs - window.padMs, toMs: window.startMs };
    case 'during':
      return { fromMs: window.startMs, toMs: Math.max(window.startMs + 1, clip(window.endMs)) };
    case 'post':
      return { fromMs: window.endMs, toMs: Math.max(window.endMs + 1, clip(window.endMs + window.padMs)) };
    default:
      return { fromMs: window.startMs - window.padMs, toMs: Math.max(window.startMs + 1, clip(window.endMs + window.padMs)) };
  }
}

export type Phase = 'pre' | 'during' | 'post';

export interface PhaseCells {
  readonly pre: number | null;
  readonly during: number | null;
  /** 진행 중이면 `null`(“진행 중”). */
  readonly post: number | null;
  /** 중 ÷ 전 × 100(vs_pre). */
  readonly vsPre: number | null;
}

function phaseOf(bucketMs: number, window: AnchorWindow): Phase {
  if (bucketMs < window.startMs) return 'pre';
  if (bucketMs < window.endMs || window.open) return 'during';
  return 'post';
}

/** 구간마다 버킷 시작 목록(빈 버킷 포함)과 그 버킷의 행 합. */
function bucketsByPhase(rows: readonly ResultRow[], buckets: readonly number[], window: AnchorWindow, keep: (row: ResultRow) => boolean, column: string): Record<Phase, number[]> {
  const sums = new Map<number, number>();
  for (const row of rows) {
    if (!keep(row)) continue;
    const at = timeMs(row['bucket_start']);
    const value = row[column];
    if (at === null || typeof value !== 'number') continue;
    sums.set(at, (sums.get(at) ?? 0) + value);
  }
  const out: Record<Phase, number[]> = { pre: [], during: [], post: [] };
  for (const bucket of buckets) out[phaseOf(bucket, window)].push(sums.get(bucket) ?? 0);
  return out;
}

/**
 * 줄 하나: sum = 합, max = 가장 큰 버킷, avg_rate = 합 × multiplier ÷ 구간 초(그 구간 버킷 수 × 간격, 빈 버킷 포함),
 * max_rate = max(버킷 합) × multiplier ÷ 간격 초.
 */
export function phaseRow(
  row: PhaseCompareViz['rows'][number],
  rows: readonly ResultRow[],
  buckets: readonly number[],
  intervalMs: number,
  window: AnchorWindow,
): PhaseCells {
  const phases = bucketsByPhase(rows, buckets, window, (candidate) => matchesAll(candidate, row.where), row.column);
  const multiplier = row.multiplier ?? 1;
  const reduce = (values: readonly number[]): number | null => {
    if (values.length === 0) return null;
    switch (row.reduce) {
      case 'sum':
        return values.reduce((sum, value) => sum + value, 0);
      case 'max':
        return Math.max(...values);
      case 'avg_rate':
        return (values.reduce((sum, value) => sum + value, 0) * multiplier) / ((values.length * intervalMs) / 1000);
      case 'max_rate':
        return (Math.max(...values) * multiplier) / (intervalMs / 1000);
      default:
        return null;
    }
  };
  const pre = reduce(phases.pre);
  const during = reduce(phases.during);
  const post = window.open ? null : reduce(phases.post);
  return { pre, during, post, vsPre: row.vs_pre === true && pre !== null && pre !== 0 && during !== null ? (during / pre) * 100 : null };
}

function termSum(rows: readonly ResultRow[], buckets: ReadonlySet<number>, term: VizDeriveTerm): { sum: number; matched: number } {
  let sum = 0;
  let matched = 0;
  for (const row of rows) {
    const at = timeMs(row['bucket_start']);
    if (at === null || !buckets.has(at)) continue;
    const where = term.where;
    if (where !== undefined && !('const_ref' in where) && !matches(row, where)) continue;
    if (where !== undefined && 'const_ref' in where) continue;
    const value = row[term.column];
    if (typeof value === 'number') {
      sum += value;
      matched += 1;
    }
  }
  return { sum, matched };
}

/** 비율 줄: 구간마다 분자 합 ÷ 분모 합 × scale(분모 0·행 없음이면 `null` — "–"). */
export function phaseRatio(
  ratio: NonNullable<PhaseCompareViz['ratios']>[number],
  rows: readonly ResultRow[],
  buckets: readonly number[],
  window: AnchorWindow,
): PhaseCells {
  const sets: Record<Phase, Set<number>> = { pre: new Set(), during: new Set(), post: new Set() };
  for (const bucket of buckets) sets[phaseOf(bucket, window)].add(bucket);
  const of = (phase: Phase): number | null => {
    const numerator = termSum(rows, sets[phase], ratio.numerator);
    const denominator = termSum(rows, sets[phase], ratio.denominator);
    return denominator.matched === 0 || denominator.sum === 0 ? null : (numerator.sum / denominator.sum) * (ratio.scale ?? 100);
  };
  return { pre: of('pre'), during: of('during'), post: window.open ? null : of('post'), vsPre: null };
}
