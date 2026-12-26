// FX7: 목이 실제 server처럼 권한을 본다(바꾸는 요청은 change, 원본 내보내기는 export)와 원본 내보내기 작업 흐름(만들기 → 상태 → 받기).
// 목을 읽기 관리자로 띄워(MOCK_SESSION=readonly) 화면의 권한 처리를 점검할 수 있어야 한다. 네트워크 밖으로 나가지 않는다(127.0.0.1).
import { afterAll, beforeAll, describe, expect, it } from 'vitest';

import { changeTarget, startMockServer, type RunningMockServer } from '../server.ts';
import { buildSpecValidators } from '../spec-schemas.ts';

const spec = buildSpecValidators();

async function boot(session: 'superadmin' | 'readonly'): Promise<{ server: RunningMockServer; base: string }> {
  const server = await startMockServer({ port: 0, host: '127.0.0.1', scenario: { processStatusOverrides: {}, session } });
  return { server, base: `http://127.0.0.1:${server.port}` };
}

const json = (body: unknown, headers: Record<string, string> = {}): RequestInit => ({
  method: 'POST',
  headers: { 'Content-Type': 'application/json', ...headers },
  body: JSON.stringify(body),
});

describe('바꾸는 요청의 권한 분류', () => {
  it('로그 유형 등록(제안·미리보기 포함)·수신기·장비 대장의 쓰기만 change다', () => {
    expect(changeTarget('/api/v1/ingest/mapping-preview', 'POST')).not.toBeNull();
    expect(changeTarget('/api/v1/ingest/candidates/c1/reprocess', 'POST')).not.toBeNull();
    expect(changeTarget('/api/v1/ingest/log-types/x/draft', 'PUT')).not.toBeNull();
    expect(changeTarget('/api/v1/ops/listeners', 'POST')).not.toBeNull();
    expect(changeTarget('/api/v1/devices/3', 'DELETE')).not.toBeNull();
    expect(changeTarget('/api/v1/ingest/log-types', 'GET')).toBeNull();
    expect(changeTarget('/api/v1/logs/search', 'POST')).toBeNull();
  });
});

describe('읽기 관리자 세션의 목', () => {
  let server: RunningMockServer;
  let base: string;
  beforeAll(async () => {
    ({ server, base } = await boot('readonly'));
  });
  afterAll(async () => {
    await server.close();
  });

  it('로그 유형 등록·수신기·장비를 바꾸려 하면 403, 읽기는 된다', async () => {
    expect((await fetch(`${base}/api/v1/ingest/mapping-preview`, json({}))).status).toBe(403);
    expect((await fetch(`${base}/api/v1/ops/listeners`, json({}))).status).toBe(403);
    expect((await fetch(`${base}/api/v1/devices`, json({}))).status).toBe(403);
    expect((await fetch(`${base}/api/v1/ingest/log-types`)).status).toBe(200);
    expect((await fetch(`${base}/api/v1/devices`)).status).toBe(200);
  });

  it('원본 내보내기는 403', async () => {
    const response = await fetch(`${base}/api/v1/logs/export`, json({ time_range: { from: '2026-12-01T00:00:00Z', to: '2026-12-02T00:00:00Z' } }));
    expect(response.status).toBe(403);
  });
});

describe('원본 내보내기 작업 흐름', () => {
  let server: RunningMockServer;
  let base: string;
  beforeAll(async () => {
    ({ server, base } = await boot('superadmin'));
  });
  afterAll(async () => {
    await server.close();
  });

  const now = Date.now();
  const body = { target: 'search', format: 'raw', dsl: '', time_range: { from: new Date(now - 3_600_000).toISOString(), to: new Date(now + 60_000).toISOString() } };

  it('만들기(202, Job) → 대기·도는 중 → 끝(결과) → 파일 받기, 같은 멱등 키면 같은 작업', async () => {
    const created = await fetch(`${base}/api/v1/logs/export`, json(body, { 'Idempotency-Key': 'k-1' }));
    expect(created.status).toBe(202);
    const job = (await created.json()) as { id: string; state: string };
    const validate = spec.validator('jobs.yaml', 'Job');
    expect(validate(job), spec.explain(validate)).toBe(true);
    expect(['pending', 'running']).toContain(job.state);

    const again = (await (await fetch(`${base}/api/v1/logs/export`, json(body, { 'Idempotency-Key': 'k-1' }))).json()) as { id: string };
    expect(again.id).toBe(job.id);
    const other = (await (await fetch(`${base}/api/v1/logs/export`, json(body, { 'Idempotency-Key': 'k-2' }))).json()) as { id: string };
    expect(other.id).not.toBe(job.id);

    const early = await fetch(`${base}/api/v1/logs/export/${job.id}/download`);
    expect(early.status).toBe(409);
    await new Promise((resolve) => setTimeout(resolve, 1_600));
    const done = (await (await fetch(`${base}/api/v1/jobs/${job.id}`)).json()) as { state: string; result: { bytes: number; truncated: boolean } };
    expect(validate(done), spec.explain(validate)).toBe(true);
    expect(done.state).toBe('succeeded');
    expect(done.result.truncated).toBe(false);
    const file = await fetch(`${base}/api/v1/logs/export/${job.id}/download`);
    expect(file.status).toBe(200);
    expect(file.headers.get('content-disposition')).toContain('attachment');
  });

  it('취소하면 cancelled, 모르는 작업은 404', async () => {
    const job = (await (await fetch(`${base}/api/v1/logs/export`, json(body))).json()) as { id: string };
    const cancelled = (await (await fetch(`${base}/api/v1/jobs/${job.id}`, { method: 'DELETE' })).json()) as { state: string };
    expect(cancelled.state).toBe('cancelled');
    expect((await fetch(`${base}/api/v1/jobs/job-logexport-999999`)).status).toBe(404);
  });
});
