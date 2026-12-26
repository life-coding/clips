// FX12: 보고서 시계열의 버킷 시간대(spec/ir README §3.8 3.8a, spec/content README §4.3). 보고서 보드만 시스템 시간대 자정에서 자르고,
// 대시보드·관제는 지금처럼 UTC 내림이다. server `TimeBuckets`와 같은 경계여야 화면과 PDF·Excel의 막대가 같다.
import { afterEach, describe, expect, it } from 'vitest';
import { buildStatsRequest } from '../content/model.ts';
import { bucketList, bucketZoneFor, learnSystemTimeZone, resetSystemTimeZone } from '../content/report.ts';

const iso = (ms: number): string => new Date(ms).toISOString().replace('.000Z', 'Z');
const range = (from: string, to: string) => ({ fromMs: Date.parse(from), toMs: Date.parse(to) });
const HOUR = 3_600_000;
const DAY = 24 * HOUR;

afterEach(() => resetSystemTimeZone());

describe('버킷 목록', () => {
  it('Asia/Seoul 1일: 서울 자정(15:00Z)에서 시작하고 7일이면 7개', () => {
    const buckets = bucketList(range('2026-12-19T15:00:00Z', '2026-12-26T15:00:00Z'), DAY, 'Asia/Seoul');
    expect(buckets.length).toBe(7);
    expect(iso(buckets[0] ?? 0)).toBe('2026-12-19T15:00:00Z');
    expect(iso(buckets[6] ?? 0)).toBe('2026-12-25T15:00:00Z');
  });

  it('시간대가 없으면 옛 뜻(UTC 내림) — 같은 기간이 양 끝 반쪽 막대 8개', () => {
    const buckets = bucketList(range('2026-12-19T15:00:00Z', '2026-12-26T15:00:00Z'), DAY, null);
    expect(buckets.length).toBe(8);
    expect(iso(buckets[0] ?? 0)).toBe('2026-12-19T00:00:00Z');
  });

  it('Asia/Seoul 6시간: 서울 00·06·12·18시(15·21·03·09Z)', () => {
    const buckets = bucketList(range('2026-12-19T15:00:00Z', '2026-12-20T15:00:00Z'), 6 * HOUR, 'Asia/Seoul');
    expect(buckets.map(iso)).toEqual(['2026-12-19T15:00:00Z', '2026-12-19T21:00:00Z', '2026-12-20T03:00:00Z', '2026-12-20T09:00:00Z']);
  });

  it('여름 시간이 끝나는 25시간인 날(America/New_York 2026-11-01)도 하루 하나, 6h는 다음 자정에서 끊는다', () => {
    const days = bucketList(range('2026-11-01T04:00:00Z', '2026-11-03T05:00:00Z'), DAY, 'America/New_York');
    expect(days.map(iso)).toEqual(['2026-11-01T04:00:00Z', '2026-11-02T05:00:00Z']);
    const sixHours = bucketList(range('2026-11-01T04:00:00Z', '2026-11-02T05:00:00Z'), 6 * HOUR, 'America/New_York');
    expect(sixHours.map(iso)).toEqual(['2026-11-01T04:00:00Z', '2026-11-01T10:00:00Z', '2026-11-01T16:00:00Z', '2026-11-01T22:00:00Z', '2026-11-02T04:00:00Z']);
  });
});

describe('질의의 버킷 시간대', () => {
  const source = { kind: 'stats', request: { version: 'v0', aggregation: { kind: 'time_series', interval: '1h', metrics: [{ op: 'count' }] } }, auto_interval: true, compare: 'none' } as never;
  const conditions = { pills: [], extra: [] } as never;

  it('보고서 보드는 시스템 시간대, 그 밖은 넣지 않는다(대시보드·관제 추이는 그대로)', () => {
    learnSystemTimeZone('Asia/Tokyo');
    expect(bucketZoneFor({ menu: { section: 'report' } } as never)).toBe('Asia/Tokyo');
    expect(bucketZoneFor({ menu: { section: 'dashboard' } } as never)).toBeNull();
    const r = range('2026-12-19T15:00:00Z', '2026-12-26T15:00:00Z');
    const report = buildStatsRequest(source, { params: [] } as never, conditions, r, '1d', undefined, 'Asia/Tokyo') as { ir: Record<string, unknown> };
    expect((report.ir['aggregation'] as Record<string, unknown>)['time_zone']).toBe('Asia/Tokyo');
    const dashboard = buildStatsRequest(source, { params: [] } as never, conditions, r, '1d') as { ir: Record<string, unknown> };
    expect('time_zone' in (dashboard.ir['aggregation'] as Record<string, unknown>)).toBe(false);
  });
});
