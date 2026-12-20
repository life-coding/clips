/**
 * J18: 기준선이 있는 거울 차트(README §4.22 "mirror_area는 위·아래 띠 하나씩") — 띠·지난주 선·띠 밖 점이 `split.up`·`down`마다 따로,
 * 그리는 단위(`rate`)로 바뀐다. 네트워크에 붙지 않는다.
 */
import { describe, expect, it } from 'vitest';
import type { MirrorAreaViz } from '@web/api-client';
import { floorHour, weeksBefore } from '../content/compute/baseline.ts';
import { seriesOverlay } from '../content/S11Views.tsx';
import type { WidgetData } from '../content/useWidgetData.ts';

const H = 3_600_000;

describe('기준선 거울 차트 (J18)', () => {
  it('위·아래 띠가 따로, rate(×8 ÷ 버킷 초)로 바꿔 그리고, 위로 벗어난 버킷에 점', () => {
    const viz: MirrorAreaViz = {
      kind: 'mirror_area',
      measures: [{ column: 'sum_bytes', unit: 'bps', rate: { multiplier: 8 } }],
      split: { column: 'stat_direction', up: 'inbound', down: 'outbound' },
      delta_polarity: 'neutral',
      baseline: { weeks: 2, k: 0, min_width: { abs: 0, rel: 0 } },
    };
    const t = floorHour(Date.now() - 3 * H);
    const hourly = [1, 2].flatMap((week) => [
      { bucket_start: new Date(floorHour(weeksBefore(t, week))).toISOString(), stat_direction: 'inbound', sum_bytes: 3600 },
      { bucket_start: new Date(floorHour(weeksBefore(t, week))).toISOString(), stat_direction: 'outbound', sum_bytes: 1800 },
    ]);
    const data: WidgetData = {
      rows: [
        { bucket_start: new Date(t).toISOString(), stat_direction: 'inbound', sum_bytes: 36_000 },
        { bucket_start: new Date(t).toISOString(), stat_direction: 'outbound', sum_bytes: 1800 },
      ],
      previous: null,
      interval: '1h',
      range: { fromMs: t, toMs: t + 2 * H },
      meta: null,
      fetchedAt: 0,
      truncated: false,
      baseline: { hourly, lastWeek: null, dataStartMs: t - 60 * 86_400_000, failed: false },
    };
    const overlay = seriesOverlay(viz, data, [t, t + H], H, 0, Date.now());
    expect(overlay.bands.map((band) => band.side)).toEqual(['up', 'down']);
    // 3600바이트 × 8 ÷ 3600초 = 8 bps(가운데값), k = 0이라 띠 = 한 점.
    expect(overlay.bands[0]?.high[0]).toBe(8);
    expect(overlay.bands[1]?.high[0]).toBe(4);
    expect(overlay.marks).toEqual([{ index: 0, value: 80, tone: 'bad', direction: 'above', side: 'up' }]);
    expect(overlay.note).toBeNull();
  });
});
