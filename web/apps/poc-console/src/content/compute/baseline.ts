/**
 * 기준선 띠(J15, spec/content/README.md §4.22, BL1·BL2) — 순수 계산.
 *
 * "어제보다 +133%" 대신 **같은 요일·같은 시각의 지난 W주**와 견준다. 화면이 원천 질의를 1시간 간격으로 한 번 더 읽고(기준선 질의)
 * 가운데값·MAD로 띠를 만든다. 엔진은 바꾸지 않는다.
 *
 * - 7일 앞 = 브라우저 시간대의 **달력으로 7일**(SC2-D10): 서머타임이 있어도 같은 벽시계 시각을 잇는다(`Date#setDate`).
 * - 빈 버킷 = 0(조용한 시각의 0도 평소다, IR 3.8).
 * - 반폭 h = max(k × 1.4826 × MAD, min_width.abs, c × min_width.rel), 띠 = [max(0, c − h), c + h].
 */
import type { DeltaPolarity, VizBaseline, VizRowConditions } from '@web/api-client';
import { matchesAll } from './rows.ts';
import type { ResultRow } from '../model.ts';
import { startOfSystemDay } from '../report.ts';

export const HOUR_MS = 3_600_000;
export const DAY_MS = 86_400_000;
/** 기본값(widget.schema.json `Baseline`). */
export const DEFAULT_WEEKS = 4;
export const DEFAULT_K = 3;
const DEFAULT_MIN_ABS = 1;
const DEFAULT_MIN_REL = 0.1;
/** MAD → 표준편차 어림 배수(정규분포). */
const MAD_SCALE = 1.4826;
/** 데이터 시작 질의가 보는 주 수(§4.22: 오늘 0시 − 8×7일). */
export const DATA_START_WEEKS = 8;

/** 브라우저 시간대의 달력으로 `weeks`주 앞(같은 벽시계 시각). */
export function weeksBefore(ms: number, weeks: number): number {
  const date = new Date(ms);
  date.setDate(date.getDate() - weeks * 7);
  return date.getTime();
}

export function floorHour(ms: number): number {
  const date = new Date(ms);
  date.setMinutes(0, 0, 0);
  return date.getTime();
}

export function ceilHour(ms: number): number {
  const floor = floorHour(ms);
  return floor === ms ? ms : floorHour(ms + HOUR_MS);
}

/** 그 시각이 든 날의 0시(시스템 시간대 — 보고서·알람과 같은 날 경계). */
export function startOfDay(ms: number): number {
  return startOfSystemDay(ms);
}

/** 기준선 질의 기간 [⌊from⌋ₕ − W×7일, ⌈to⌉ₕ − 7일). */
export function baselineRange(fromMs: number, toMs: number, weeks: number): { fromMs: number; toMs: number } {
  return { fromMs: weeksBefore(floorHour(fromMs), weeks), toMs: weeksBefore(ceilHour(toMs), 1) };
}

/** 지난주 기간 [from − 7일, to − 7일). */
export function lastWeekRange(fromMs: number, toMs: number): { fromMs: number; toMs: number } {
  return { fromMs: weeksBefore(fromMs, 1), toMs: weeksBefore(toMs, 1) };
}

/** 데이터 시작 질의 기간 [오늘 0시 − 8×7일, 지금). */
export function dataStartRange(nowMs: number): { fromMs: number; toMs: number } {
  return { fromMs: weeksBefore(startOfDay(nowMs), DATA_START_WEEKS), toMs: nowMs };
}

/** 데이터 시작 = 건수 > 0인 가장 이른 날(버킷 시작). 없으면 `null`. */
export function dataStartOf(rows: readonly ResultRow[], countColumn = 'count'): number | null {
  let earliest: number | null = null;
  for (const row of rows) {
    const count = row[countColumn];
    const at = typeof row['bucket_start'] === 'string' ? Date.parse(row['bucket_start']) : NaN;
    if (typeof count === 'number' && count > 0 && Number.isFinite(at)) earliest = earliest === null ? at : Math.min(earliest, at);
  }
  return earliest;
}

/**
 * 쓸 주 수 = min(weeks, ⌊(from − 데이터 시작) ÷ 7일⌋). 0이면 "쌓는 중". 데이터 시작을 모르면(빈 결과) 0.
 */
export function usableWeeks(dataStartMs: number | null, fromMs: number, weeks: number): number {
  if (dataStartMs === null) return 0;
  return Math.max(0, Math.min(weeks, Math.floor((fromMs - dataStartMs) / (7 * DAY_MS))));
}

/** "쌓는 중(N일)"의 N = 지금 − 데이터 시작(일, 내림). 모르면 0. */
export function collectingDays(dataStartMs: number | null, nowMs: number): number {
  return dataStartMs === null ? 0 : Math.max(0, Math.floor((nowMs - dataStartMs) / DAY_MS));
}

/**
 * 기준선 질의 결과 → 시 칸 시작(ms) → 값. `column` 칸을, 행이 여럿이면 `where`에 맞는 행을 시마다 더한다.
 * 시계열 결과의 `bucket_start`는 UTC 정시라 브라우저 시간대의 정시와 같다고 본다(시 단위 오프셋 시간대). 30분 오프셋 시간대는 어림이다.
 */
export function hourlyValues(rows: readonly ResultRow[], column: string, where?: VizRowConditions): Map<number, number> {
  const out = new Map<number, number>();
  for (const row of rows) {
    if (where !== undefined && !matchesAll(row, where)) continue;
    const at = typeof row['bucket_start'] === 'string' ? Date.parse(row['bucket_start']) : NaN;
    const value = row[column];
    if (!Number.isFinite(at) || typeof value !== 'number' || !Number.isFinite(value)) continue;
    const hour = floorHour(at);
    out.set(hour, (out.get(hour) ?? 0) + value);
  }
  return out;
}

export function median(values: readonly number[]): number {
  if (values.length === 0) return 0;
  const sorted = [...values].sort((a, b) => a - b);
  const middle = Math.floor(sorted.length / 2);
  return sorted.length % 2 === 1 ? (sorted[middle] ?? 0) : ((sorted[middle - 1] ?? 0) + (sorted[middle] ?? 0)) / 2;
}

export interface Band {
  readonly center: number;
  readonly low: number;
  readonly high: number;
}

/** 표본 → 띠. 표본이 없으면 `null`. */
export function bandOf(samples: readonly number[], baseline: Pick<VizBaseline, 'k' | 'min_width'>): Band | null {
  if (samples.length === 0) return null;
  const center = median(samples);
  const mad = median(samples.map((sample) => Math.abs(sample - center)));
  const k = baseline.k ?? DEFAULT_K;
  const half = Math.max(k * MAD_SCALE * mad, baseline.min_width?.abs ?? DEFAULT_MIN_ABS, center * (baseline.min_width?.rel ?? DEFAULT_MIN_REL));
  return { center, low: Math.max(0, center - half), high: center + half };
}

/**
 * 시계열 띠: 버킷 시작 t마다 표본 = 주 w = 1…W의 "t − w×7일이 든 1시간 칸" 값 × (버킷 초 ÷ 3600). 1분·5분 화면은 시 칸을 버킷 길이로 나눠 쓴다.
 */
export function seriesBand(
  bucketsMs: readonly number[],
  bucketSpanMs: number,
  hourly: ReadonlyMap<number, number>,
  weeks: number,
  baseline: Pick<VizBaseline, 'k' | 'min_width'>,
): (Band | null)[] {
  const factor = bucketSpanMs / HOUR_MS;
  return bucketsMs.map((startMs) => {
    if (weeks <= 0) return null;
    const samples: number[] = [];
    for (let week = 1; week <= weeks; week += 1) samples.push((hourly.get(floorHour(weeksBefore(startMs, week))) ?? 0) * factor);
    return bandOf(samples, baseline);
  });
}

/**
 * 타일 띠: 주 w마다 [⌊from⌋ₕ − w×7일, ⌈to⌉ₕ − w×7일)의 1시간 칸 합 × ((to − from) ÷ (⌈to⌉ₕ − ⌊from⌋ₕ)).
 */
export function tileBand(
  fromMs: number,
  toMs: number,
  hourly: ReadonlyMap<number, number>,
  weeks: number,
  baseline: Pick<VizBaseline, 'k' | 'min_width'>,
): Band | null {
  if (weeks <= 0) return null;
  const start = floorHour(fromMs);
  const end = ceilHour(toMs);
  const scale = end > start ? (toMs - fromMs) / (end - start) : 1;
  const samples: number[] = [];
  for (let week = 1; week <= weeks; week += 1) {
    let sum = 0;
    for (let hour = start; hour < end; hour += HOUR_MS) sum += hourly.get(floorHour(weeksBefore(hour, week))) ?? 0;
    samples.push(sum * scale);
  }
  return bandOf(samples, baseline);
}

export type Deviation = 'above' | 'below' | null;

export function deviationOf(value: number | null, band: Band | null): Deviation {
  if (value === null || band === null) return null;
  if (value > band.high) return 'above';
  if (value < band.low) return 'below';
  return null;
}

/** 벗어난 정도 문구: c ≥ 1이면 "평소의 ×2.1", 아니면 "평소보다 +37"(값 − c). */
export function deviationText(value: number, band: Band, format: (value: number) => string): string {
  if (band.center >= 1) return `평소의 ×${(value / band.center).toFixed(1)}`;
  const delta = value - band.center;
  return `평소보다 ${delta >= 0 ? '+' : '−'}${format(Math.abs(delta))}`;
}

/** 좋고 나쁨(§4.22 표): 변화·벗어남 방향 → 나쁨·좋음·중립. */
export function polarityOf(polarity: DeltaPolarity | undefined, direction: 'up' | 'down'): 'bad' | 'good' | 'neutral' {
  switch (polarity ?? 'neutral') {
    case 'up_bad':
      return direction === 'up' ? 'bad' : 'neutral';
    case 'up_good':
      return direction === 'down' ? 'bad' : 'good';
    default:
      return 'neutral';
  }
}

/** 탭 머리 "!" — 나쁜 쪽으로 벗어났는가(up_bad = 위, up_good = 아래, neutral = 양쪽). */
export function badDeviation(polarity: DeltaPolarity | undefined, deviation: Deviation): boolean {
  if (deviation === null) return false;
  if ((polarity ?? 'neutral') === 'neutral') return true;
  return polarityOf(polarity, deviation === 'above' ? 'up' : 'down') === 'bad';
}

/** 띠 밖 점의 색 이름(§4.22 표): 나쁜 쪽 = 주황(series-2), 그 밖 = 파랑(series-1). */
export function deviationColor(polarity: DeltaPolarity | undefined, deviation: Exclude<Deviation, null>): 'bad' | 'low' {
  if ((polarity ?? 'neutral') === 'neutral') return deviation === 'above' ? 'bad' : 'low';
  return badDeviation(polarity, deviation) ? 'bad' : 'low';
}

/** 기준선의 기본값을 채운 것. */
export function withDefaults(baseline: VizBaseline): Required<Pick<VizBaseline, 'weeks' | 'k' | 'last_week'>> & VizBaseline {
  return { ...baseline, weeks: baseline.weeks ?? DEFAULT_WEEKS, k: baseline.k ?? DEFAULT_K, last_week: baseline.last_week ?? true };
}
