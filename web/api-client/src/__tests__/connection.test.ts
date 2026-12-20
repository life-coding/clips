/**
 * 연결 상태 판단(connection.ts): 응답·프록시 실패·네트워크 오류·사용자 중단을 구분한다.
 */
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  getConnectionStatus,
  reportFailure,
  reportResponse,
  reportStream,
  resetConnectionStatus,
  subscribeConnection,
} from '../connection.js';
import { getJson } from '../http.js';

afterEach(() => {
  resetConnectionStatus();
  vi.unstubAllGlobals();
});

describe('연결 상태', () => {
  it('처음에는 모른다', () => {
    expect(getConnectionStatus().state).toBe('unknown');
  });

  it('4xx·5xx도 서버가 답한 것이라 reachable, 502·503·504는 프록시가 못 닿은 것이라 unreachable', () => {
    reportResponse(400);
    expect(getConnectionStatus().state).toBe('reachable');
    reportResponse(502);
    expect(getConnectionStatus().state).toBe('unreachable');
    reportResponse(500);
    expect(getConnectionStatus().state).toBe('reachable');
  });

  it('사용자가 끊은 요청은 상태를 바꾸지 않는다', () => {
    reportResponse(200);
    reportFailure(new DOMException('aborted', 'AbortError'));
    expect(getConnectionStatus().state).toBe('reachable');
    reportFailure(new TypeError('Failed to fetch'));
    expect(getConnectionStatus().state).toBe('unreachable');
  });

  it('상태가 바뀔 때만 구독자를 부르고, 푼 뒤에는 부르지 않는다', () => {
    const listener = vi.fn();
    const unsubscribe = subscribeConnection(listener);
    reportStream(true);
    reportStream(true);
    expect(listener).toHaveBeenCalledTimes(1);
    unsubscribe();
    reportStream(false);
    expect(listener).toHaveBeenCalledTimes(1);
  });

  it('HTTP 호출이 결과를 알린다', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async () => new Response('{}', { status: 200, headers: { 'content-type': 'application/json' } })),
    );
    await getJson('/api/v1/dictionaries');
    expect(getConnectionStatus().state).toBe('reachable');

    vi.stubGlobal('fetch', vi.fn(async () => Promise.reject(new TypeError('Failed to fetch'))));
    await expect(getJson('/api/v1/dictionaries')).rejects.toThrow('Failed to fetch');
    expect(getConnectionStatus().state).toBe('unreachable');
  });
});
