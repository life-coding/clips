/** 일별 저장 사용량 카드의 값 만들기(H39, ST-K6). */
import { describe, expect, it } from 'vitest';
import { dailyBars, dailySummary } from '../monitor/StorageDailyCard.tsx';

const usage = {
  measured_at: '2026-12-26T06:00:00Z',
  days: [
    { day: '2026-12-25', bytes: 2_000_000_000, rows: 10 },
    { day: '2026-12-26', bytes: 500_000_000, rows: 2 },
  ],
  rollup_bytes: 1_000_000,
  average_bytes: 2_000_000_000,
  max_bytes: 2_000_000_000,
  max_day: '2026-12-25',
};

describe('StorageDailyCard', () => {
  it('날마다 막대 하나, 이름은 MM-DD', () => {
    expect(dailyBars(usage).map((bar) => bar.label)).toEqual(['12-25', '12-26']);
    expect(dailyBars(usage)[0]?.values).toEqual([2_000_000_000]);
  });
  it('끝난 날이 없으면 평균·최대를 그렇게 적는다', () => {
    const empty = { ...usage, average_bytes: null, max_bytes: null, max_day: null };
    expect(dailySummary(empty).map((item) => item.value).slice(0, 2)).toEqual(['끝난 날 없음', '끝난 날 없음']);
    expect(dailySummary(usage)[1]?.value).toContain('(2026-12-25)');
  });
});
