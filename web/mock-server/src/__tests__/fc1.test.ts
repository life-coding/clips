/**
 * FC1 목 계약 — DSL 해석 경로(data-query.yaml parseQueryDsl), 알람 목록 `device_type_code`, 룰 `defaults`(alerting.yaml).
 * 포트 0의 목 서버에 붙는다(로컬만, 외부 네트워크 없음 — AGENTS.md §6).
 */
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { startMockServer, type RunningMockServer } from '../server.ts';
import { buildSpecValidators } from '../spec-schemas.ts';
import { deviceTypeCodeOf } from '../catalog.ts';

const spec = buildSpecValidators();
let server: RunningMockServer;
let base: string;

beforeAll(async () => {
  server = await startMockServer({ port: 0, host: '127.0.0.1' });
  base = `http://127.0.0.1:${server.port}`;
});

afterAll(async () => {
  await server.close();
});

async function post(path: string, body: unknown): Promise<{ status: number; body: Record<string, unknown> }> {
  const response = await fetch(`${base}${path}`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
  return { status: response.status, body: (await response.json()) as Record<string, unknown> };
}

async function get(path: string): Promise<{ status: number; body: Record<string, unknown> }> {
  const response = await fetch(`${base}${path}`);
  return { status: response.status, body: (await response.json()) as Record<string, unknown> };
}

describe('POST /api/v1/query/parse', () => {
  it('DSL을 IR 필터 노드로, 빈 DSL은 null로', async () => {
    const ok = await post('/api/v1/query/parse', { dsl: 'action = deny' });
    expect(ok.status).toBe(200);
    expect(ok.body).toEqual({ filter: { op: 'eq', field: 'action', value: { type: 'string', value: 'deny' } }, bare_values: [] });
    const validate = spec.validator('data-query.yaml', 'QueryParseResponse');
    expect(validate(ok.body), spec.explain(validate)).toBe(true);
    expect((await post('/api/v1/query/parse', { dsl: '  ' })).body).toEqual({ filter: null, bare_values: [] });
  });

  it('파싱 오류는 400 dsl-parse-error와 열 번호, 모양이 틀리면 bad-request', async () => {
    const bad = await post('/api/v1/query/parse', { dsl: 'action = deny AND' });
    expect(bad.status).toBe(400);
    expect(bad.body['type']).toBe('urn:problem:data.query.dsl-parse-error');
    expect((bad.body['errors'] as { column: number }[])[0]?.column).toBeGreaterThan(0);
    const shape = await post('/api/v1/query/parse', { dsl: 'a = 1', time_range: {} });
    expect(shape.status).toBe(400);
    expect(shape.body['type']).toBe('urn:problem:common.bad-request');
  });
});

describe('GET /api/v1/alerts?device_type_code', () => {
  it('룰 applies_to가 그 유형에 걸린 알람만 — "*" 룰(시스템)은 들지 않는다', async () => {
    const ngfw = deviceTypeCodeOf('NGFW');
    expect(ngfw).not.toBeNull();
    const all = (await get('/api/v1/alerts?limit=1000')).body['alerts'] as { rule_id: string }[];
    const fw = (await get(`/api/v1/alerts?limit=1000&device_type_code=${String(ngfw)}`)).body['alerts'] as { rule_id: string }[];
    expect(fw.length).toBeGreaterThan(0);
    expect(fw.length).toBeLessThan(all.length);
    expect(fw.every((alert) => alert.rule_id.startsWith('fw.'))).toBe(true);
    expect(((await get('/api/v1/alerts?device_type_code=999999')).body['alerts'] as unknown[]).length).toBe(0);
    expect((await get('/api/v1/alerts?device_type_code=0')).status).toBe(400);
  });
});

describe('AlertRule.defaults', () => {
  it('기본 룰은 덮어쓰기 전 콘텐츠 값, 사용자 룰은 null', async () => {
    const rule = (await get('/api/v1/alert-rules/fw.mass_block_same_src')).body;
    const validate = spec.validator('alerting.yaml', 'AlertRule');
    expect(validate(rule), spec.explain(validate)).toBe(true);
    // 목은 이 룰의 임계·채널을 덮어써 둔다 — 적용 값과 기본값이 다르다.
    expect(rule['threshold']).toEqual({ window: '1m', count_gte: 500 });
    expect(rule['defaults']).toMatchObject({ channels: [], health_params: null, health_levels: null });
    expect((rule['defaults'] as { threshold: { count_gte: number } }).threshold.count_gte).not.toBe(500);
    const rules = (await get('/api/v1/alert-rules?origin=user')).body['rules'] as Record<string, unknown>[];
    for (const user of rules) expect(user['defaults']).toBeNull();
  });
});
