/**
 * 요일 × 시간 히트맵·행 추이·순위 변화(J15, spec/content/README.md §4.26, VA1·VA4) — 순수 계산.
 */
import type { HeatmapWeekViz } from '@web/api-client';
import type { ResultRow } from '../model.ts';
import { keyOf, matchesAll, timeMs } from './rows.ts';

export const HOURS = 24;
export const WEEKDAY_LABELS = ['일', '월', '화', '수', '목', '금', '토'] as const;

export interface WeekCell {
  /** 칸 값(avg면 평균). 기간 안에 한 번도 나오지 않은 칸은 `null`("없음" — 0과 다르다). */
  readonly value: number | null;
  /** 평균에 쓴 횟수(주 수). */
  readonly samples: number;
  /** 그 칸의 가장 최근 버킷 시작(누르기 대상 `clicked_bucket`). */
  readonly latestMs: number | null;
}

/**
 * 1시간 버킷을 **브라우저 시간대**(SC2-D10)의 (요일, 시)로 접는다. `fold: avg` = 칸 합 ÷ 기간 안에 그 칸이 나온 횟수(빈 버킷 0 포함),
 * `sum` = 칸 합. 행 순서 = `week_start`(기본 월)부터. 결과[행][시].
 */
export function foldWeek(viz: HeatmapWeekViz, rows: readonly ResultRow[], fromMs: number, toMs: number): { readonly days: readonly number[]; readonly cells: readonly (readonly WeekCell[])[] } {
  const sums = new Map<number, number>();
  for (const row of rows) {
    if (!matchesAll(row, viz.where)) continue;
    const at = timeMs(row['bucket_start']);
    const value = row[viz.value.column];
    if (at === null || typeof value !== 'number') continue;
    sums.set(at, (sums.get(at) ?? 0) + value);
  }
  const total = Array.from({ length: 7 }, () => new Array<number>(HOURS).fill(0));
  const count = Array.from({ length: 7 }, () => new Array<number>(HOURS).fill(0));
  const latest = Array.from({ length: 7 }, () => new Array<number | null>(HOURS).fill(null));
  // 기간 안의 시 칸을 모두 센다(빈 버킷 0 포함). 시작은 시 경계로 올린다.
  const first = new Date(fromMs);
  if (first.getMinutes() !== 0 || first.getSeconds() !== 0 || first.getMilliseconds() !== 0) first.setHours(first.getHours() + 1, 0, 0, 0);
  for (let at = first.getTime(); at < toMs; at += 3_600_000) {
    const date = new Date(at);
    const day = date.getDay();
    const hour = date.getHours();
    const row = total[day] as number[];
    row[hour] = (row[hour] ?? 0) + (sums.get(at) ?? 0);
    (count[day] as number[])[hour] = ((count[day] as number[])[hour] ?? 0) + 1;
    (latest[day] as (number | null)[])[hour] = at;
  }
  const start = viz.week_start === 'sun' ? 0 : 1;
  const days = Array.from({ length: 7 }, (_value, at) => (start + at) % 7);
  const cells = days.map((day) =>
    Array.from({ length: HOURS }, (_value, hour): WeekCell => {
      const samples = count[day]?.[hour] ?? 0;
      const sum = total[day]?.[hour] ?? 0;
      return { value: samples === 0 ? null : (viz.fold ?? 'avg') === 'sum' ? sum : sum / samples, samples, latestMs: latest[day]?.[hour] ?? null };
    }),
  );
  return { days, cells };
}

/** 행 추이 간격: 사다리에서 버킷 48개 이하가 되는 가장 작은 값(§4.26). */
export const ROW_TREND_MAX_BUCKETS = 48;

/** 행 추이: 키 → 버킷별 값(빈 버킷 0). 계열이 없는 키는 표에 없다(빈 칸 — 0선이 아니다). */
export function rowTrends(rows: readonly ResultRow[], key: string, column: string, buckets: readonly number[]): Map<string, (number | null)[]> {
  const byKey = new Map<string, Map<number, number>>();
  for (const row of rows) {
    const id = keyOf(row[key]);
    const at = timeMs(row['bucket_start']);
    const value = row[column];
    if (id === null || at === null || typeof value !== 'number') continue;
    let series = byKey.get(id);
    if (series === undefined) {
      series = new Map();
      byKey.set(id, series);
    }
    series.set(at, (series.get(at) ?? 0) + value);
  }
  return new Map([...byKey].map(([id, series]) => [id, buckets.map((bucket) => series.get(bucket) ?? 0)]));
}

export type RankChange = { readonly kind: 'up' | 'down'; readonly by: number } | { readonly kind: 'same' } | { readonly kind: 'new' };

/** 순위 변화: 이전 결과(같은 정렬)에서 같은 키의 순위. 없으면 신규. `key`가 없으면 첫 필드 칸. */
export function rankChanges(current: readonly ResultRow[], previous: readonly ResultRow[] | null, key: string): (RankChange | null)[] {
  if (previous === null) return current.map(() => null);
  const before = new Map<string, number>();
  previous.forEach((row, at) => {
    const id = keyOf(row[key]);
    if (id !== null && !before.has(id)) before.set(id, at);
  });
  return current.map((row, at) => {
    const id = keyOf(row[key]);
    if (id === null) return null;
    const was = before.get(id);
    if (was === undefined) return { kind: 'new' };
    if (was === at) return { kind: 'same' };
    return was > at ? { kind: 'up', by: was - at } : { kind: 'down', by: at - was };
  });
}

export function rankChangeText(change: RankChange | null): string | null {
  if (change === null) return null;
  switch (change.kind) {
    case 'new':
      return '신규';
    case 'same':
      return '=';
    case 'up':
      return `↑${change.by}`;
    case 'down':
      return `↓${change.by}`;
    default:
      return null;
  }
}
