/**
 * 히스토그램 계산 (docs/ui/search.md §3.6).
 *
 * - 간격은 엔진이 반드시 지원하는 값(`1m`·`5m`·`1h`·`1d`, spec/ir/common.schema.json `Interval`)에서만 고른다.
 *   다른 값은 엔진이 capability 오류로 거절할 수 있다.
 * - **비어 있는 버킷은 행으로 오지 않는다**(spec/ir/README.md §3.8). 0으로 채우는 일은 여기서 한다.
 * - 버킷 경계는 UTC 기준으로 간격에 맞춰 내림한다(같은 §3.8). 화면도 같은 규칙으로 버킷을 만든다.
 */
import type { StatsResult, TimeRange } from '@web/api-client';

interface IntervalOption {
  readonly interval: string;
  readonly ms: number;
  /** 이 길이 이하의 기간에 쓴다. */
  readonly maxSpanMs: number;
}

const MINUTE = 60_000;
const HOUR = 60 * MINUTE;
const DAY = 24 * HOUR;

/**
 * 기간 길이 → 간격. 막대가 30~170개 사이가 되게 잡았다(화면 폭 1000px 안팎에서 막대가 5px 이상).
 * 롤업 단위(1분·1시간·1일, docs/architecture.md §5.1)와 겹치게 고른 것은 엔진이 롤업을 탈 수 있게 하려는 것이다.
 */
const INTERVALS: readonly IntervalOption[] = [
  { interval: '1m', ms: MINUTE, maxSpanMs: 2 * HOUR },
  { interval: '5m', ms: 5 * MINUTE, maxSpanMs: 12 * HOUR },
  { interval: '1h', ms: HOUR, maxSpanMs: 7 * DAY },
  { interval: '1d', ms: DAY, maxSpanMs: Number.POSITIVE_INFINITY },
];

/** 버킷 수 상한. 아주 긴 기간(수년)이 화면에 수천 개 막대를 만들지 않게 한다. */
export const MAX_BUCKETS = 400;

export function chooseInterval(range: TimeRange): { interval: string; ms: number } {
  const span = Date.parse(range.to) - Date.parse(range.from);
  const option = INTERVALS.find((candidate) => span <= candidate.maxSpanMs) ?? INTERVALS.at(-1);
  // INTERVALS가 비어 있지 않으므로 undefined가 오지 않는다.
  const chosen = option as IntervalOption;
  return { interval: chosen.interval, ms: chosen.ms };
}

/** 분할 계열 하나. `value`는 응답의 원래 값(코드값일 수 있다), `key`는 비교용 문자열이다. */
export interface HistogramSeries {
  readonly key: string;
  readonly value: unknown;
  readonly total: number;
}

export interface HistogramBucket {
  readonly startMs: number;
  readonly endMs: number;
  /** 버킷 합계. 응답의 건수가 `null`(모름)이었으면 `null`이고 0이 아니다. */
  readonly total: number | null;
  /** 계열 key → 건수. 표시 계열 밖은 `OTHER_KEY`에 모인다. */
  readonly parts: ReadonlyMap<string, number>;
}

export interface Histogram {
  readonly buckets: readonly HistogramBucket[];
  /** 그릴 계열(건수 많은 순). 분할이 없으면 비어 있다. */
  readonly series: readonly HistogramSeries[];
  /** 표시 계열 밖을 "기타"로 묶었는가. */
  readonly hasOther: boolean;
  readonly intervalMs: number;
}

export const OTHER_KEY = '\u0000other';

function columnIndex(result: StatsResult, predicate: (name: string, role: string) => boolean): number {
  return result.columns.findIndex((column) => predicate(column.name, column.role));
}

/**
 * 집계 결과 표를 버킷 배열로 바꾼다.
 *
 * @param result `time_series` 결과(`bucket_start`, [분할 필드], `count`)
 * @param split 분할 필드. 없으면 `null`
 * @param maxSeries 그릴 계열 수. 나머지는 "기타"로 합친다(차트 색 슬롯이 4개다 — design-system charts)
 */
export function buildHistogram(
  result: StatsResult,
  range: TimeRange,
  intervalMs: number,
  split: string | null,
  maxSeries: number,
): Histogram {
  const fromMs = Date.parse(range.from);
  const toMs = Date.parse(range.to);
  const firstStart = Math.floor(fromMs / intervalMs) * intervalMs;
  const count = Math.min(MAX_BUCKETS, Math.max(1, Math.ceil((toMs - firstStart) / intervalMs)));

  const bucketCol = columnIndex(result, (name, role) => role === 'bucket' || name === 'bucket_start');
  const metricCol = columnIndex(result, (_name, role) => role === 'metric');
  const splitCol = split === null ? -1 : columnIndex(result, (name) => name === split);

  // 계열 합계를 먼저 센다. 계열 순서는 전체 건수가 많은 순이다.
  const seriesTotals = new Map<string, { value: unknown; total: number }>();
  const cells: { bucket: number; key: string; count: number | null }[] = [];
  for (const row of result.rows) {
    const startMs = Date.parse(String(row[bucketCol]));
    if (Number.isNaN(startMs)) continue;
    const bucket = Math.floor((startMs - firstStart) / intervalMs);
    if (bucket < 0 || bucket >= count) continue;
    const raw = row[metricCol];
    const value = typeof raw === 'number' && Number.isFinite(raw) ? raw : null;
    const splitValue = splitCol < 0 ? null : row[splitCol] ?? null;
    const key = splitCol < 0 ? '' : JSON.stringify(splitValue);
    cells.push({ bucket, key, count: value });
    if (splitCol >= 0) {
      const current = seriesTotals.get(key) ?? { value: splitValue, total: 0 };
      seriesTotals.set(key, { value: splitValue, total: current.total + (value ?? 0) });
    }
  }

  const ranked = [...seriesTotals.entries()]
    .map(([key, entry]) => ({ key, value: entry.value, total: entry.total }))
    .sort((a, b) => b.total - a.total);
  const shown = ranked.length > maxSeries ? ranked.slice(0, Math.max(0, maxSeries - 1)) : ranked;
  const shownKeys = new Set(shown.map((series) => series.key));
  const hasOther = ranked.length > shown.length;

  const totals: (number | null)[] = Array.from({ length: count }, () => 0);
  const parts: Map<string, number>[] = Array.from({ length: count }, () => new Map());
  for (const cell of cells) {
    if (cell.count === null) {
      // 엔진이 건수를 모른다. 0으로 채우면 거짓이 되므로 버킷 전체를 "모름"으로 둔다 (common.yaml §6).
      totals[cell.bucket] = null;
      continue;
    }
    const current = totals[cell.bucket];
    if (current !== null && current !== undefined) totals[cell.bucket] = current + cell.count;
    if (splitCol < 0) continue;
    const target = shownKeys.has(cell.key) ? cell.key : OTHER_KEY;
    const bucketParts = parts[cell.bucket] as Map<string, number>;
    bucketParts.set(target, (bucketParts.get(target) ?? 0) + cell.count);
  }

  const buckets: HistogramBucket[] = totals.map((total, at) => ({
    startMs: firstStart + at * intervalMs,
    endMs: firstStart + (at + 1) * intervalMs,
    total: total ?? null,
    parts: parts[at] as Map<string, number>,
  }));
  return { buckets, series: shown, hasOther, intervalMs };
}

/**
 * 막대 구간 → 새 기간. 드래그(여러 막대)와 클릭(한 막대)이 같은 함수를 쓴다.
 * 첫 버킷은 기간 시작보다 앞에서 시작할 수 있으므로(내림) 원래 기간 안으로 자른다.
 */
export function rangeOfBuckets(
  histogram: Histogram,
  range: TimeRange,
  firstIndex: number,
  lastIndex: number,
): TimeRange | null {
  const low = Math.min(firstIndex, lastIndex);
  const high = Math.max(firstIndex, lastIndex);
  const first = histogram.buckets[low];
  const last = histogram.buckets[high];
  if (first === undefined || last === undefined) return null;
  const fromMs = Math.max(first.startMs, Date.parse(range.from));
  const toMs = Math.min(last.endMs, Date.parse(range.to));
  if (fromMs >= toMs) return null;
  return {
    from: new Date(fromMs).toISOString(),
    to: new Date(toMs).toISOString(),
    field: range.field ?? 'event_time',
  };
}
