/**
 * 목 서버의 HTTP 계층: 라우팅, SSE 프레임, 오류 본문, 헤더.
 *
 * 서버를 **같은 프로세스 안에서** 임의 포트로 띄운다. 외부 서비스에 의존하지 않는다
 * (AGENTS.md §6). 여기서 보는 것은 스키마가 아니라 **전송 규약**이다 — 스키마는
 * spec-conformance.test.ts가 본다.
 */
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { startMockServer, type RunningMockServer } from '../server.ts';

let server: RunningMockServer;
let base: string;

beforeAll(async () => {
  // 포트 0은 "비어 있는 포트를 골라라"다. 테스트가 서로 부딪히지 않는다.
  server = await startMockServer({ port: 0, host: '127.0.0.1' });
  base = `http://127.0.0.1:${server.port}`;
});

afterAll(async () => {
  await server.close();
});

describe('요청 추적 (common.yaml §4)', () => {
  it('보낸 X-Request-Id를 그대로 돌려준다', async () => {
    const response = await fetch(`${base}/api/v1/ops/pipeline`, {
      headers: { 'X-Request-Id': 'test-request-id' },
    });
    expect(response.status).toBe(200);
    expect(response.headers.get('X-Request-Id')).toBe('test-request-id');
  });

  it('없으면 서버가 만들어 돌려준다', async () => {
    const response = await fetch(`${base}/api/v1/ops/pipeline`);
    expect(response.headers.get('X-Request-Id')).toMatch(/[0-9a-f-]{36}/);
  });
});

describe('오류 본문 (RFC 9457)', () => {
  it('모르는 경로는 404 problem+json이다 (200으로 덮지 않는다)', async () => {
    const response = await fetch(`${base}/api/v1/nope`);
    expect(response.status).toBe(404);
    expect(response.headers.get('Content-Type')).toContain('application/problem+json');
    const body = (await response.json()) as { type: string; request_id?: string };
    expect(body.type).toBe('urn:problem:common.not-found');
    expect(body.request_id).toBe(response.headers.get('X-Request-Id'));
  });

  it('깨진 JSON 본문은 400으로 거절한다', async () => {
    const response = await fetch(`${base}/api/v1/logs/search`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: '{not json',
    });
    expect(response.status).toBe(400);
    const body = (await response.json()) as { type: string };
    expect(body.type).toBe('urn:problem:common.bad-request');
  });

  it('시간 범위가 없으면 전용 problem 유형으로 거절한다', async () => {
    const response = await fetch(`${base}/api/v1/logs/search`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ dsl: '' }),
    });
    expect(response.status).toBe(400);
    const body = (await response.json()) as { type: string };
    expect(body.type).toBe('urn:problem:data.query.time-range-required');
  });
});

describe('SSE 프레임 (ops-metrics.yaml streamPipelineSnapshots)', () => {
  it('event: snapshot · id · data 한 줄로 내려보낸다', async () => {
    const controller = new AbortController();
    const response = await fetch(`${base}/api/v1/ops/pipeline/stream`, {
      signal: controller.signal,
    });
    expect(response.status).toBe(200);
    expect(response.headers.get('Content-Type')).toContain('text/event-stream');

    const reader = response.body?.getReader();
    expect(reader).toBeDefined();
    const chunk = await reader!.read();
    controller.abort();

    const text = new TextDecoder().decode(chunk.value);
    const lines = text.split('\n');
    expect(lines[0]).toBe('event: snapshot');
    // id는 collected_at의 epoch 밀리초다. 재연결 시 Last-Event-ID로 쓴다.
    expect(lines[1]).toMatch(/^id: \d+$/);
    expect(lines[2]?.startsWith('data: ')).toBe(true);

    const snapshot = JSON.parse(lines[2]!.slice('data: '.length)) as {
      collected_at: string;
      window_seconds: number;
    };
    expect(Date.parse(snapshot.collected_at)).toBe(Number(lines[1]!.slice('id: '.length)));
    expect(snapshot.window_seconds).toBe(1);
  });
});

describe('리스너 (ops-metrics.yaml)', () => {
  it('추가는 201 + Location, 중지는 204이고 멱등이다', async () => {
    const created = await fetch(`${base}/api/v1/ops/listeners`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ protocol: 'tcp', port: 15140, name: 'http-test' }),
    });
    expect(created.status).toBe(201);
    const listener = (await created.json()) as { id: string };
    expect(created.headers.get('Location')).toBe(`/api/v1/ops/listeners/${listener.id}`);

    // 같은 protocol·port는 409다.
    const conflict = await fetch(`${base}/api/v1/ops/listeners`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ protocol: 'tcp', port: 15140 }),
    });
    expect(conflict.status).toBe(409);
    const problem = (await conflict.json()) as { type: string };
    expect(problem.type).toBe('urn:problem:data.ops.listener-port-in-use');

    const first = await fetch(`${base}/api/v1/ops/listeners/${listener.id}`, {
      method: 'DELETE',
    });
    expect(first.status).toBe(204);
    // 없는 리스너를 지워도 204다 (멱등).
    const second = await fetch(`${base}/api/v1/ops/listeners/${listener.id}`, {
      method: 'DELETE',
    });
    expect(second.status).toBe(204);

    const missing = await fetch(`${base}/api/v1/ops/listeners/${listener.id}`);
    expect(missing.status).toBe(404);
  });
});

describe('테스트 로그 보내기 (J10 초안, 명세 없음)', () => {
  const post = (id: string, body: unknown) =>
    fetch(`${base}/api/v1/ops/listeners/${id}/test-logs`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    });

  it('있는 리스너에 상한 안의 값이면 202와 예상 시간을 준다', async () => {
    const list = (await (await fetch(`${base}/api/v1/ops/listeners`)).json()) as { listeners: { id: string }[] };
    const id = list.listeners[0]?.id ?? '';
    const response = await post(id, { count: 100, eps: 10, device_type: 'NGFW' });
    expect(response.status).toBe(202);
    expect(await response.json()).toEqual({ listener_id: id, count: 100, eps: 10, estimated_seconds: 10, device_type: 'NGFW' });
  });

  it('상한(1,000건·100 EPS)을 넘거나 리스너가 없으면 거절한다', async () => {
    const list = (await (await fetch(`${base}/api/v1/ops/listeners`)).json()) as { listeners: { id: string }[] };
    const id = list.listeners[0]?.id ?? '';
    expect((await post(id, { count: 1001, eps: 10 })).status).toBe(400);
    expect((await post(id, { count: 10, eps: 101 })).status).toBe(400);
    expect((await post(id, { count: 10, eps: 10, device_type: '<x>' })).status).toBe(400);
    expect((await post('l-none-1-99', { count: 10, eps: 10 })).status).toBe(404);
  });
});

describe('부하 생성 (ops-metrics.yaml)', () => {
  it('목표 EPS가 생성기 상한을 넘으면 503으로 알린다', async () => {
    const response = await fetch(`${base}/api/v1/ops/loadgen`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        action: 'start',
        target_eps: 10_000_000,
        modules: [{ module_id: 101, weight: 1 }],
      }),
    });
    expect(response.status).toBe(503);
    const problem = (await response.json()) as { type: string };
    expect(problem.type).toBe('urn:problem:data.ops.loadgen-unavailable');
  });

  it('start 후 상태를 조회하면 running이다', async () => {
    const started = await fetch(`${base}/api/v1/ops/loadgen`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        action: 'start',
        target_eps: 1000,
        modules: [{ module_id: 101, weight: 1 }],
      }),
    });
    expect(started.status).toBe(200);
    const state = (await (await fetch(`${base}/api/v1/ops/loadgen`)).json()) as {
      state: string;
      actual_eps: number | null;
    };
    expect(state.state).toBe('running');
    expect(state.actual_eps).toBeGreaterThan(0);

    const stopped = await fetch(`${base}/api/v1/ops/loadgen`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ action: 'stop' }),
    });
    expect(((await stopped.json()) as { state: string }).state).toBe('stopped');
  });
});

describe('/internal/metrics는 목에 없다', () => {
  it('web이 부르지 않는 경로이므로 구현하지 않았다 (ADR-0008)', async () => {
    const response = await fetch(`${base}/internal/metrics`);
    expect(response.status).toBe(404);
  });
});

describe('리스너 instance 인자 (ops-metrics.yaml ListenerInstance, S4)', () => {
  it('ingest가 둘이면 instance 없이 추가하면 400, 있으면 201이고 행에 instance가 있다', async () => {
    const multi = await startMockServer({
      port: 0,
      host: '127.0.0.1',
      scenario: { processStatusOverrides: {}, ingestInstances: ['go', 'java'] },
    });
    try {
      const url = `http://127.0.0.1:${multi.port}/api/v1/ops/listeners`;
      const body = JSON.stringify({ protocol: 'udp', port: 15514 });
      const headers = { 'Content-Type': 'application/json' };
      const missing = await fetch(url, { method: 'POST', headers, body });
      expect(missing.status).toBe(400);
      expect(((await missing.json()) as { type: string }).type).toBe('urn:problem:common.bad-request');

      const created = await fetch(`${url}?instance=go`, { method: 'POST', headers, body });
      expect(created.status).toBe(201);
      const listener = (await created.json()) as { id: string; process: string; instance: string };
      expect([listener.process, listener.instance]).toEqual(['ingest', 'go']);

      const removed = await fetch(`${url}/${listener.id}?instance=go`, { method: 'DELETE' });
      expect(removed.status).toBe(204);
    } finally {
      await multi.close();
    }
  });
});
