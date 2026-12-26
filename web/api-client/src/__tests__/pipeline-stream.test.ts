import { describe, expect, it, vi } from 'vitest';
import { subscribePipeline, type EventSourceLike, type StreamState } from '../pipeline-stream.js';

class FakeEventSource implements EventSourceLike {
  readonly listeners = new Map<string, (event: MessageEvent) => void>();
  onerror: ((event: unknown) => void) | null = null;
  closed = false;
  readyState = 1;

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

  it('끊긴 뒤에는 멈춤 타이머가 끊김을 "값 멈춤"으로 덮지 않는다', () => {
    vi.useFakeTimers();
    try {
      const { source, states } = setup(1000);
      source.emit('snapshot', JSON.stringify({ collected_at: '2026-12-01T00:00:00Z' }));
      source.onerror?.({});
      vi.advanceTimersByTime(5000);
      expect(states.at(-1)).toBe('disconnected');
    } finally {
      vi.useRealTimers();
    }
  });

  it('브라우저가 연결을 아주 닫으면(CLOSED) 백오프로 새로 열고, 값이 오면 다시 live다', () => {
    vi.useFakeTimers();
    try {
      const sources: FakeEventSource[] = [];
      const states: StreamState[] = [];
      const sub = subscribePipeline(
        { onSnapshot: () => undefined, onState: (s) => states.push(s) },
        { eventSourceFactory: () => (sources.push(new FakeEventSource()), sources.at(-1) as FakeEventSource) },
      );
      // 네트워크 끊김(브라우저가 재연결 중)은 새로 열지 않는다.
      (sources[0] as FakeEventSource).readyState = 0;
      sources[0]?.onerror?.({});
      vi.advanceTimersByTime(60_000);
      expect(sources).toHaveLength(1);
      // HTTP 오류로 아주 닫혔다.
      (sources[0] as FakeEventSource).readyState = 2;
      sources[0]?.onerror?.({});
      expect(sources[0]?.closed).toBe(true);
      vi.advanceTimersByTime(999);
      expect(sources).toHaveLength(1);
      vi.advanceTimersByTime(1);
      expect(sources).toHaveLength(2);
      // 또 닫히면 2초 뒤.
      (sources[1] as FakeEventSource).readyState = 2;
      sources[1]?.onerror?.({});
      vi.advanceTimersByTime(1999);
      expect(sources).toHaveLength(2);
      vi.advanceTimersByTime(1);
      expect(sources).toHaveLength(3);
      sources[2]?.emit('snapshot', JSON.stringify({ collected_at: '2026-12-01T00:00:00Z' }));
      expect(states.at(-1)).toBe('live');
      // 닫은 뒤에는 새로 열지 않는다.
      (sources[2] as FakeEventSource).readyState = 2;
      sources[2]?.onerror?.({});
      sub.close();
      vi.advanceTimersByTime(60_000);
      expect(sources).toHaveLength(3);
    } finally {
      vi.useRealTimers();
    }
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
