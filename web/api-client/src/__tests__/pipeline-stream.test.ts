import { describe, expect, it, vi } from 'vitest';
import { subscribePipeline, type EventSourceLike, type StreamState } from '../pipeline-stream.js';

class FakeEventSource implements EventSourceLike {
  readonly listeners = new Map<string, (event: MessageEvent) => void>();
  onerror: ((event: unknown) => void) | null = null;
  closed = false;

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

function setup(stallAfterMs = 3000) {
  const source = new FakeEventSource();
  const states: StreamState[] = [];
  const snapshots: unknown[] = [];
  const errors: Error[] = [];
  const sub = subscribePipeline(
    {
      onSnapshot: (s) => snapshots.push(s),
      onState: (s) => states.push(s),
      onError: (e) => errors.push(e),
    },
    { stallAfterMs, eventSourceFactory: () => source },
  );
  return { source, states, snapshots, errors, sub };
}

describe('subscribePipeline', () => {
  it('첫 스냅샷에서 live로 올라간다', () => {
    const { source, states, snapshots } = setup();
    expect(states).toEqual(['connecting']);
    source.emit('snapshot', JSON.stringify({ collected_at: '2026-12-01T00:00:00Z' }));
    expect(states).toEqual(['connecting', 'live']);
    expect(snapshots).toHaveLength(1);
  });

  it('스냅샷이 끊기면 stalled로 내린다 (마지막 값을 계속 쓰지 않는다)', () => {
    vi.useFakeTimers();
    try {
      const { source, states } = setup(1000);
      source.emit('snapshot', JSON.stringify({ collected_at: '2026-12-01T00:00:00Z' }));
      vi.advanceTimersByTime(1001);
      expect(states.at(-1)).toBe('stalled');
    } finally {
      vi.useRealTimers();
    }
  });

  it('연결 오류는 disconnected다', () => {
    const { source, states } = setup();
    source.onerror?.({});
    expect(states.at(-1)).toBe('disconnected');
  });

  it('해석할 수 없는 data는 오류로 올리고 live로 두지 않는다', () => {
    const { source, states, errors, snapshots } = setup();
    source.emit('snapshot', '{not json');
    expect(errors).toHaveLength(1);
    expect(snapshots).toHaveLength(0);
    expect(states.at(-1)).toBe('stalled');
  });

  it('close 후에는 아무 것도 올리지 않는다', () => {
    const { source, states, sub } = setup();
    sub.close();
    sub.close();
    expect(source.closed).toBe(true);
    const before = states.length;
    source.emit('snapshot', JSON.stringify({}));
    expect(states.length).toBe(before);
  });
});
