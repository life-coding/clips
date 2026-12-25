// J42: 목의 맨 값 해석이 spec 표·골든(spec/dsl/bare-values.json·examples/bare-values.golden.json)과 같은가.
// 같은 골든을 server(Java BareValueGoldenTest)·spec/verify(Go)도 돌린다 — 세 곳이 같은 입력에 같은 필드·같은 IR을 낸다.
import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';

import { BARE_RULES, MAX_BARE_VALUE_LENGTH, cidrBounds, classifyBareValue } from '../bare-values.ts';
import { parseMockDslDetailed } from '../dsl.ts';
import { HttpProblem } from '../problems.ts';
import { startMockServer, type RunningMockServer } from '../server.ts';
import { buildSpecValidators } from '../spec-schemas.ts';

const here = dirname(fileURLToPath(import.meta.url));
const DSL_DIR = resolve(here, '../../../../spec/dsl');

interface Golden {
  readonly classify: readonly { value: string; shape: string }[];
  readonly parse: readonly {
    dsl: string;
    filter?: unknown;
    bare_values?: readonly Record<string, unknown>[];
    error?: { type: string; line: number; column: number };
  }[];
}

const golden = JSON.parse(readFileSync(resolve(DSL_DIR, 'examples/bare-values.golden.json'), 'utf8')) as Golden;
const table = JSON.parse(readFileSync(resolve(DSL_DIR, 'bare-values.json'), 'utf8')) as {
  max_value_length: number;
  shapes: { shape: string; label: string; reason?: string; fields: { field: string; match: string }[] }[];
};

/** 스키마 기본값과 같은 칸(case_sensitive false, include_from true, include_to false)을 지운다 — 골든은 정규형이다. */
function canonical(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(canonical);
  if (value === null || typeof value !== 'object') return value;
  const out: Record<string, unknown> = {};
  for (const [key, v] of Object.entries(value as Record<string, unknown>)) {
    if ((key === 'case_sensitive' || key === 'include_to') && v === false) continue;
    if (key === 'include_from' && v === true) continue;
    out[key] = canonical(v);
  }
  return out;
}

describe('맨 값 모양 (골든 classify)', () => {
  it.each(golden.classify.map((c) => [c.value, c.shape] as const))('%s → %s', (value, shape) => {
    expect(classifyBareValue(value)).toBe(shape);
  });
});

describe('맨 값 해석 (골든 parse)', () => {
  it.each(golden.parse.map((c) => [c.dsl, c] as const))('%s', (dsl, c) => {
    if (c.error !== undefined) {
      try {
        parseMockDslDetailed(dsl);
      } catch (e) {
        if (!(e instanceof HttpProblem)) throw e;
        const body = e.toBody('r');
        expect(body.type).toBe(c.error.type);
        expect(body.errors?.[0]?.line).toBe(c.error.line);
        expect(body.errors?.[0]?.column).toBe(c.error.column);
        return;
      }
      throw new Error(`오류가 나야 한다: ${dsl}`);
    }
    const parsed = parseMockDslDetailed(dsl);
    expect(canonical(parsed.filter)).toEqual(canonical(c.filter));
    expect(parsed.bareValues).toEqual(c.bare_values);
  });
});

describe('규칙 표', () => {
  it('spec/dsl/bare-values.json과 순서·필드·match·문구가 같다', () => {
    expect(MAX_BARE_VALUE_LENGTH).toBe(table.max_value_length);
    expect(BARE_RULES.map((r) => ({ shape: r.shape, label: r.label, fields: r.fields, ...(r.reason === undefined ? {} : { reason: r.reason }) })))
      .toEqual(table.shapes);
  });

  it('대역 끝 주소 — 호스트 비트를 채우고 IPv6는 RFC 5952', () => {
    expect(cidrBounds('10.9.8.7/8')).toEqual(['10.0.0.0', '10.255.255.255']);
    expect(cidrBounds('2001:DB8::/32')).toEqual(['2001:db8::', '2001:db8:ffff:ffff:ffff:ffff:ffff:ffff']);
    expect(cidrBounds('1:0:0:1:0:0:1:1/128')[0]).toBe('1::1:0:0:1:1');
    expect(cidrBounds('::ffff:192.0.2.1/128')[0]).toBe('::ffff:c000:201');
  });
});

describe('목 경로 — parse의 bare_values, suggest, saved-searches, export/estimate (계약 모양)', () => {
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

  async function call(method: string, path: string, body?: unknown): Promise<{ status: number; body: unknown }> {
    const response = await fetch(`${base}${path}`, {
      method,
      headers: { 'Content-Type': 'application/json' },
      body: body === undefined ? undefined : JSON.stringify(body),
    });
    const text = await response.text();
    return { status: response.status, body: text === '' ? null : (JSON.parse(text) as unknown) };
  }

  function valid(schema: string, body: unknown): void {
    const validate = spec.validator('data-query.yaml', schema);
    expect(validate(body), spec.explain(validate)).toBe(true);
  }

  it('parse가 bare_values를 싣는다', async () => {
    const res = await call('POST', '/api/v1/query/parse', { dsl: '203.0.113.45 AND action = deny' });
    expect(res.status).toBe(200);
    valid('QueryParseResponse', res.body);
    expect((res.body as { bare_values: { fields: string[] }[] }).bare_values[0]?.fields).toContain('src_ip');
  });

  it('suggest — 상위 값, limit 상한 20', async () => {
    const now = Date.now();
    const range = { from: new Date(now - 3_600_000).toISOString(), to: new Date(now).toISOString() };
    const ok = await call('POST', '/api/v1/logs/suggest', { field: 'action', prefix: '', time_range: range });
    expect(ok.status).toBe(200);
    valid('ValueSuggestResponse', ok.body);
    const tooMany = await call('POST', '/api/v1/logs/suggest', { field: 'action', time_range: range, limit: 21 });
    expect(tooMany.status).toBe(400);
  });

  it('saved-searches — 만들기·목록·고치기·지우기', async () => {
    const input = { name: '차단 많은 IP', visibility: 'private', dsl: 'action = deny', time: { relative_seconds: 3600 }, columns: null };
    const created = await call('POST', '/api/v1/logs/saved-searches', input);
    expect(created.status).toBe(201);
    valid('SavedSearch', created.body);
    const id = (created.body as { id: string }).id;
    const list = await call('GET', '/api/v1/logs/saved-searches');
    valid('SavedSearchList', list.body);
    expect((list.body as { items: { id: string }[] }).items.some((item) => item.id === id)).toBe(true);
    const bad = await call('POST', '/api/v1/logs/saved-searches', { ...input, dsl: 'action = deny AND' });
    expect(bad.status).toBe(400);
    const updated = await call('PUT', `/api/v1/logs/saved-searches/${id}`, { ...input, name: '새 이름' });
    expect(updated.status).toBe(200);
    expect((await call('DELETE', `/api/v1/logs/saved-searches/${id}`)).status).toBe(204);
    expect((await call('DELETE', `/api/v1/logs/saved-searches/${id}`)).status).toBe(404);
  });

  it('export/estimate — 어림 바이트와 상한', async () => {
    const now = Date.now();
    const res = await call('POST', '/api/v1/logs/export/estimate', {
      time_range: { from: new Date(now - 3_600_000).toISOString(), to: new Date(now).toISOString() },
    });
    expect(res.status).toBe(200);
    valid('LogExportEstimate', res.body);
  });
});
