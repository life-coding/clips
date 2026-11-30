import { describe, expect, it } from 'vitest';
import {
  appendGap,
  appendPoint,
  emptyHistory,
  hasAnyValue,
  toSeriesData,
} from '../history.js';

describe('history (미결정 O2: 클라이언트 누적)', () => {
  it('창을 벗어난 점을 버린다', () => {
    let h = emptyHistory(10);
    for (let t = 0; t <= 20; t += 1) h = appendPoint(h, { t, values: { a: t } });
    // t=20 기준으로 cutoff는 10이므로 11..20만 남는다.
    expect(h.points.map((p) => p.t)).toEqual([11, 12, 13, 14, 15, 16, 17, 18, 19, 20]);
  });

  it('같은 시각이 다시 오면 덮어쓴다 (재연결 후 중복 스냅샷)', () => {
    let h = emptyHistory(60);
    h = appendPoint(h, { t: 5, values: { a: 1 } });
    h = appendPoint(h, { t: 5, values: { a: 2 } });
    expect(h.points).toHaveLength(1);
    expect(h.points[0]?.values['a']).toBe(2);
  });

  it('모르는 값은 null로 남긴다 (0으로 채우지 않는다)', () => {
    let h = emptyHistory(60);
    h = appendPoint(h, { t: 1, values: { a: 10, b: null } });
    h = appendGap(h, 2);
    h = appendPoint(h, { t: 3, values: { a: 30, b: 3 } });
    expect(toSeriesData(h, ['a', 'b'])).toEqual([
      [1, 2, 3],
      [10, null, 30],
      [null, null, 3],
    ]);
  });

  it('값이 하나도 없으면 차트를 그리지 않도록 알린다', () => {
    let h = emptyHistory(60);
    h = appendPoint(h, { t: 1, values: { a: null } });
    expect(hasAnyValue(h, ['a'])).toBe(false);
    h = appendPoint(h, { t: 2, values: { a: 0 } });
    // 0은 "값이 0"이다. 데이터 없음이 아니다.
    expect(hasAnyValue(h, ['a'])).toBe(true);
  });
});
