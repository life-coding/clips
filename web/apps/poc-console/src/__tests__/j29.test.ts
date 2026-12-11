// J29: 수집 › 상태의 검색기 새로 고침 줄(S18) — 멈춤·실패를 경고 색으로.
import { describe, expect, it } from 'vitest';
import type { PipelineSnapshot } from '@web/api-client';

import { refreshHealth } from '../monitor/pipeline-view.ts';

function snapshot(io: Record<string, unknown>): PipelineSnapshot {
  return { io } as unknown as PipelineSnapshot;
}

describe('refreshHealth (S18)', () => {
  it('새로 고침이 없는 저장소(값 없음)는 값 없음, 경고 없음', () => {
    expect(refreshHealth(snapshot({}))).toMatchObject({ value: null });
    expect(refreshHealth(null).tone).toBeUndefined();
  });

  it('정상: 1초 주기 안, 실패 0', () => {
    const health = refreshHealth(snapshot({ store_last_refresh_age_seconds: 0.4, store_refresh_failures_total: 0 }));
    expect(health).toMatchObject({ value: '0.4초 전' });
    expect(health.tone).toBeUndefined();
    expect(health.hint).toContain('실패 누적 0회');
  });

  it('실패가 한 번이라도 있으면 경고', () => {
    expect(refreshHealth(snapshot({ store_last_refresh_age_seconds: 0.5, store_refresh_failures_total: 3 }))).toMatchObject({
      tone: 'warning',
      toneLabel: '실패 3회',
    });
  });

  it('10초 넘게 멈추면 경고, 1분 넘으면 위험(store-lucene이 조회를 내리는 한도)', () => {
    expect(refreshHealth(snapshot({ store_last_refresh_age_seconds: 25, store_refresh_failures_total: 0 }))).toMatchObject({
      value: '25초 전',
      tone: 'warning',
      toneLabel: '늦음',
    });
    expect(refreshHealth(snapshot({ store_last_refresh_age_seconds: 2400, store_refresh_failures_total: 0 }))).toMatchObject({
      tone: 'critical',
      toneLabel: '검색 멈춤',
    });
  });
});
