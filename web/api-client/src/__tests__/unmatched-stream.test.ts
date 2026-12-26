/**
 * 미등록 원본 SSE 구독(log-onboarding.yaml `streamUnmatched`). 네트워크 없이 가짜 EventSource로 본다.
 */
import { describe, expect, it, vi } from 'vitest';
import { apiConfig, subscribeUnmatched, type EventSourceLike, type UnmatchedBatch } from '../index.js';

class FakeSource implements EventSourceLike {
  readonly listeners = new Map<string, (event: MessageEvent) => void>();
  onerror: ((event: unknown) => void) | null = null;
  closed = false;
  readyState = 1;
  constructor(readonly url: string) {}
  addEventListener(type: string, listener: (event: MessageEvent) => void): void {
    this.listeners.set(type, listener);
  }
  emit(type: string, data: string): void {
    this.listeners.get(type)?.({ data } as MessageEvent);
  }
  close(): void {
    this.closed = true;
  }
}

describe('subscribeUnmatched', () => {
  it('후보를 질의에 싣고, 묶음을 넘기고, 깨진 묶음은 오류로 알린다', () => {
    let source: FakeSource | undefined;
    const batches: UnmatchedBatch[] = [];
    const states: string[] = [];
    const errors: Error[] = [];
    const subscription = subscribeUnmatched(
      { onBatch: (batch) => batches.push(batch), onState: (state) => states.push(state), onError: (error) => errors.push(error) },
      {
        candidateId: 'cand-1',
        // 기준 주소만 비운다. 나머지(자격 증명 방식)는 기본 설정을 그대로 쓴다.
        config: { ...apiConfig, baseUrl: '' },
        eventSourceFactory: (url) => (source = new FakeSource(url)),
      },
    );
    expect(source?.url).toBe('/api/v1/ingest/unmatched/stream?candidate_id=cand-1');
    source?.emit('unmatched', JSON.stringify({ sent_at: '2026-12-03T10:00:00Z', events: [], suppressed: 3 }));
    source?.emit('unmatched', '{broken');
    source?.onerror?.({});
    expect(batches).toHaveLength(1);
    expect(batches[0]?.suppressed).toBe(3);
    expect(errors).toHaveLength(1);
    expect(states).toEqual(['connecting', 'live', 'disconnected']);
    subscription.close();
    expect(source?.closed).toBe(true);
  });

  it('브라우저가 연결을 아주 닫으면(CLOSED) 1초 뒤 새로 연다', () => {
    vi.useFakeTimers();
    try {
      const sources: FakeSource[] = [];
      const states: string[] = [];
      const subscription = subscribeUnmatched(
        { onBatch: () => undefined, onState: (state) => states.push(state) },
        { config: { ...apiConfig, baseUrl: '' }, eventSourceFactory: (url) => (sources.push(new FakeSource(url)), sources.at(-1) as FakeSource) },
      );
      (sources[0] as FakeSource).readyState = 2;
      sources[0]?.onerror?.({});
      expect(states.at(-1)).toBe('disconnected');
      vi.advanceTimersByTime(1000);
      expect(sources).toHaveLength(2);
      expect(sources[1]?.url).toBe(sources[0]?.url);
      sources[1]?.listeners.get('open')?.({} as MessageEvent);
      expect(states.at(-1)).toBe('live');
      subscription.close();
    } finally {
      vi.useRealTimers();
    }
  });
});
