/**
 * 프로세스 구분(S4)과 리스너 instance 인자. fetch를 바꿔 끼운다 — 네트워크에 붙지 않는다 (AGENTS.md §6).
 */
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  createListener,
  deleteListener,
  focusInstance,
  instancesOf,
  multiInstanceNames,
  processId,
  sameProcess,
  type PipelineSnapshot,
} from '../ops-metrics.js';

afterEach(() => {
  vi.unstubAllGlobals();
});

/** 실제 server가 ingest-go·ingest-java를 함께 모았을 때의 모양 (S4 규칙 4: 행마다 process·instance). */
const TWO_INGESTS = {
  collected_at: '2026-12-01T00:00:00Z',
  window_seconds: 1,
  processes: [
    { process: 'server', status: 'ok' },
    { process: 'ingest', instance: 'go', status: 'ok' },
    { process: 'ingest', instance: 'java', status: 'unreachable' },
  ],
  stages: [
    { stage: 'recv', process: 'ingest', instance: 'go', eps: 10 },
    { stage: 'recv', process: 'ingest', instance: 'java', eps: null },
  ],
  consumers: [
    { stream: 'event', consumer: 'store', process: 'ingest', instance: 'go', lag_records: 1 },
    { stream: 'event', consumer: 'store', process: 'ingest', instance: 'java', lag_records: null },
  ],
  resources: [
    { process: 'server', runtime: 'jvm' },
    { process: 'ingest', instance: 'go', runtime: 'go' },
    { process: 'ingest', instance: 'java', runtime: 'jvm' },
  ],
  ingest: {
    listeners: [
      { id: 'udp-514', process: 'ingest', instance: 'go' },
      { id: 'udp-514', process: 'ingest', instance: 'java' },
    ],
  },
} as unknown as PipelineSnapshot;

describe('프로세스 구분 (S4 규칙 1·4·5)', () => {
  it('processId는 instance가 있을 때만 붙인다', () => {
    expect(processId({ process: 'server' })).toBe('server');
    expect(processId({ process: 'ingest', instance: 'go' })).toBe('ingest/go');
    expect(processId({})).toBeNull();
  });

  it('이름만 같고 instance가 다르면 다른 프로세스다', () => {
    expect(sameProcess({ process: 'ingest', instance: 'go' }, { process: 'ingest', instance: 'java' })).toBe(false);
    expect(sameProcess({ process: 'server' }, { process: 'server', instance: null })).toBe(true);
  });

  it('여러 개 뜬 역할의 instance만 고를 거리로 낸다', () => {
    expect(multiInstanceNames(TWO_INGESTS)).toEqual(['go', 'java']);
    expect(instancesOf(TWO_INGESTS, 'ingest')).toEqual(['go', 'java']);
    expect(instancesOf(TWO_INGESTS, 'server')).toEqual([]);
    const single = { processes: [{ process: 'ingest', instance: 'go', status: 'ok' }] } as unknown as PipelineSnapshot;
    // 하나뿐이면 instance를 생략하는 것이 명세다 — 고를 것이 없다.
    expect(multiInstanceNames(single)).toEqual([]);
    expect(instancesOf(single, 'ingest')).toEqual([]);
  });

  it('focusInstance는 고른 instance의 행만 남기고 합산하지 않는다', () => {
    const java = focusInstance(TWO_INGESTS, 'java');
    expect(java.processes.map(processId)).toEqual(['server', 'ingest/java']);
    expect(java.stages?.map((s) => s.eps)).toEqual([null]);
    expect(java.consumers?.map((c) => c.lag_records)).toEqual([null]);
    expect(java.resources?.map(processId)).toEqual(['server', 'ingest/java']);
    expect(java.ingest?.listeners?.map(processId)).toEqual(['ingest/java']);
    expect(focusInstance(TWO_INGESTS, null)).toBe(TWO_INGESTS);
  });
});

describe('리스너 API의 instance 인자 (ops-metrics.yaml ListenerInstance)', () => {
  it('instance를 주면 질의 인자로 보내고, 없으면 붙이지 않는다', async () => {
    const calls: string[] = [];
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: string) => {
        calls.push(input);
        return input.includes('/listeners/')
          ? new Response(null, { status: 204 })
          : new Response(JSON.stringify({ id: 'l1', protocol: 'udp', port: 514, status: 'listening' }), {
              status: 201,
              headers: { 'content-type': 'application/json' },
            });
      }),
    );
    await createListener({ protocol: 'udp', port: 514 }, undefined, 'java');
    await createListener({ protocol: 'udp', port: 514 });
    await deleteListener('l 1', undefined, 'go');
    expect(calls).toEqual([
      '/api/v1/ops/listeners?instance=java',
      '/api/v1/ops/listeners',
      '/api/v1/ops/listeners/l%201?instance=go',
    ]);
  });
});
