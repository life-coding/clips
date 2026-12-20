/**
 * 모니터링 이상 신호(나쁜 것이 위로)와 평소 대비 편차.
 */
import { describe, expect, it } from 'vitest';
import { appendPoint, emptyHistory, type PipelineSnapshot } from '@web/api-client';
import { BLOCKED_SNAPSHOT, SNAPSHOT } from './fixtures.ts';
import { MIN_BASELINE_POINTS, collectSignals, deviationFromBaseline } from '../monitor/signals.ts';

describe('이상 신호', () => {
  it('스트림이 끊기면 그것 하나만 말한다 (끊긴 뒤의 값은 믿을 수 없다)', () => {
    const signals = collectSignals(SNAPSHOT, 'disconnected');
    expect(signals.map((signal) => signal.key)).toEqual(['stream']);
  });

  it('역압은 critical이고 심각한 순으로 줄 세운다', () => {
    const snapshot: PipelineSnapshot = {
      ...BLOCKED_SNAPSHOT,
      io: { ...BLOCKED_SNAPSHOT.io, spill_active: true },
    };
    const signals = collectSignals(snapshot, 'live');
    expect(signals.some((signal) => signal.key.startsWith('bp:') && signal.tone === 'critical')).toBe(true);
    const order = { critical: 0, serious: 1, warning: 2 };
    const ranks = signals.map((signal) => order[signal.tone]);
    expect([...ranks].sort((a, b) => a - b)).toEqual(ranks);
  });

  it('구성에 없는 프로세스는 이상이 아니다', () => {
    const signals = collectSignals(SNAPSHOT, 'live');
    expect(signals.some((signal) => signal.title.includes('store-lucene'))).toBe(false);
  });
});

describe('평소 대비', () => {
  const series = 'recv.eps';
  const filled = (count: number, value: number) => {
    let history = emptyHistory();
    for (let at = 0; at < count; at += 1) history = appendPoint(history, { t: 1000 + at, values: { [series]: value } });
    return history;
  };

  it('점이 적으면 말하지 않는다', () => {
    expect(deviationFromBaseline(filled(MIN_BASELINE_POINTS - 1, 100), series, 300)).toBeNull();
  });

  it('평균의 몇 배인지 말하고, 흔들림 범위 안이면 비슷하다고 말한다', () => {
    const history = filled(MIN_BASELINE_POINTS, 100);
    expect(deviationFromBaseline(history, series, 320)?.text).toBe('5분 평균의 3.2배');
    expect(deviationFromBaseline(history, series, 105)?.text).toBe('5분 평균과 비슷');
    expect(deviationFromBaseline(history, series, null)).toBeNull();
    expect(deviationFromBaseline(filled(MIN_BASELINE_POINTS, 0), series, 5)).toBeNull();
  });
});
