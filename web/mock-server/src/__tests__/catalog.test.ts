/**
 * J2가 더한 목 엔드포인트(사전·프리셋·필드 범위 좁히기)와 DSL 부분집합이 명세대로인지 본다.
 * 네트워크에 붙지 않는다 — HTTP 테스트는 루프백의 빈 포트에 목을 띄운다 (AGENTS.md §6).
 */
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { buildSpecValidators, type SpecFile } from '../spec-schemas.ts';
import { startMockServer, type RunningMockServer } from '../server.ts';
import { MockState } from '../state.ts';
import { runSearch, runStats } from '../query.ts';
import { parseMockDsl } from '../dsl.ts';
import { HttpProblem } from '../problems.ts';
import { MAPPED_MODULES } from '../catalog.ts';

const spec = buildSpecValidators();
const NOW_MS = Date.parse('2026-12-01T00:00:00Z');
const DAY = { from: '2026-11-30T00:00:00Z', to: '2026-12-01T00:00:00Z' };

function check(file: SpecFile, schema: string, value: unknown): void {
  const validate = spec.validator(file, schema);
  expect(validate(value), `${file}#${schema}: ${spec.explain(validate)}`).toBe(true);
}

let server: RunningMockServer;
let base: string;

beforeAll(async () => {
  server = await startMockServer({ port: 0, host: '127.0.0.1' });
  base = `http://127.0.0.1:${server.port}`;
});

afterAll(async () => {
  await server.close();
});

async function getJson(path: string, headers: Record<string, string> = {}): Promise<{ status: number; body: unknown; etag: string | null }> {
  const response = await fetch(`${base}${path}`, { headers });
  const text = await response.text();
  return { status: response.status, body: text.length > 0 ? JSON.parse(text) : null, etag: response.headers.get('ETag') };
}

describe('코드값 사전 (data-query.yaml dictionaries)', () => {
  it('목록과 사전 하나가 명세를 지킨다', async () => {
    const list = await getJson('/api/v1/dictionaries');
    expect(list.status).toBe(200);
    check('data-query.yaml', 'DictionaryListResponse', list.body);
    const names = (list.body as { dictionaries: { name: string }[] }).dictionaries.map((d) => d.name);
    expect(names).toEqual(expect.arrayContaining(['device_type', 'module_id', 'severity', 'proto']));

    const modules = await getJson('/api/v1/dictionaries/module_id');
    expect(modules.status).toBe(200);
    check('data-query.yaml', 'Dictionary', modules.body);
  });

  it('ETag를 돌려보내면 304다 (본문 없음)', async () => {
    const first = await getJson('/api/v1/dictionaries/severity');
    expect(first.etag).not.toBeNull();
    const second = await getJson('/api/v1/dictionaries/severity', { 'If-None-Match': first.etag ?? '' });
    expect(second.status).toBe(304);
    expect(second.body).toBeNull();
  });

  it('없는 사전은 404, 이름 규칙을 어기면 400이다', async () => {
    expect((await getJson('/api/v1/dictionaries/nope')).status).toBe(404);
    expect((await getJson('/api/v1/dictionaries/Bad-Name')).status).toBe(400);
  });
});

describe('검색 프리셋 (data-query.yaml getSearchPreset)', () => {
  it('범위가 없으면 공통 프리셋이다', async () => {
    const { status, body } = await getJson('/api/v1/logs/presets');
    expect(status).toBe(200);
    check('data-query.yaml', 'SearchPreset', body);
    expect((body as { sources: Record<string, string> }).sources.default_columns).toBe('common');
  });

  it('모듈만 주면 카테고리를 채우고, 항목마다 가장 좁은 단계를 쓴다', async () => {
    const threat = MAPPED_MODULES.find((module) => module.category === 'threat');
    expect(threat).toBeDefined();
    const { body } = await getJson(`/api/v1/logs/presets?module_id=${threat?.code}`);
    check('data-query.yaml', 'SearchPreset', body);
    const preset = body as { scope: { category: string }; histogram_split: string; sources: Record<string, string> };
    expect(preset.scope.category).toBe('threat');
    expect(preset.histogram_split).toBe('severity');
    expect(preset.sources.histogram_split).toBe('category');
  });

  it('사전에 없는 값은 400이다 (공통 프리셋으로 조용히 바꾸지 않는다)', async () => {
    expect((await getJson('/api/v1/logs/presets?category=nope')).status).toBe(400);
    expect((await getJson('/api/v1/logs/presets?device_type=999')).status).toBe(400);
  });
});

describe('필드 목록 범위 좁히기 (H2 규칙)', () => {
  it('카테고리는 공통 + 그 카테고리 필드다', async () => {
    const { status, body } = await getJson('/api/v1/logs/fields?category=traffic&limit=1000');
    expect(status).toBe(200);
    check('data-query.yaml', 'FieldListResponse', body);
    const fields = (body as { fields: { name: string; tier: string; category?: string | null }[] }).fields;
    expect(fields.some((f) => f.name === 'policy')).toBe(true);
    expect(fields.some((f) => f.name === 'signature')).toBe(false);
    expect(fields.some((f) => f.tier === 'device')).toBe(false);
  });

  it('모듈 하나면 장비 고유 필드가 들어온다', async () => {
    const module = MAPPED_MODULES[0];
    const { body } = await getJson(`/api/v1/logs/fields?module_id=${module?.code}&limit=1000`);
    const fields = (body as { fields: { tier: string }[] }).fields;
    expect(fields.some((f) => f.tier === 'device')).toBe(true);
  });

  it('매핑 없는 모듈은 422, 사전에 없는 모듈은 400이다', async () => {
    // 2405(ssl_vpn_event)는 모듈 사전에 있지만 매핑이 없다(예시값 없음, A23). 이 예는 늘 '매핑 없는 모듈'이어야 한다 — 매핑하면 바꾼다.
    const unmapped = await getJson('/api/v1/logs/fields?module_id=2405');
    expect(unmapped.status).toBe(422);
    expect((unmapped.body as { type: string }).type).toBe('urn:problem:data.query.unsupported-capability');
    expect((await getJson('/api/v1/logs/fields?module_id=12345')).status).toBe(400);
  });

  it('tenant_id는 내놓지 않는다 (실행 계층이 주입하는 값)', async () => {
    const { body } = await getJson('/api/v1/logs/fields?limit=1000');
    expect((body as { fields: { name: string }[] }).fields.some((f) => f.name === 'tenant_id')).toBe(false);
  });
});

describe('DSL 부분집합 (H1 문법)', () => {
  const state = new MockState(undefined, NOW_MS);

  it('화면이 묶은 질의(괄호·NOT·IN·_exists_·따옴표)를 받는다', () => {
    const dsl =
      '(action = deny OR action = drop) AND device_type IN ("1", "2") AND NOT dst_port = "22" AND _exists_ : src_ip';
    const outcome = runSearch({ dsl, time_range: DAY, limit: 50 }, state.events, 'r');
    check('data-query.yaml', 'SearchResponse', outcome.response);
    expect(outcome.response.rows.length).toBeGreaterThan(0);
    for (const row of outcome.response.rows) {
      expect(['deny', 'drop']).toContain(row.fields['action']);
      expect([1, 2]).toContain(row.fields['device_type']);
      expect(row.fields['dst_port']).not.toBe(22);
    }
  });

  it('따옴표 안의 이스케이프는 글자 그대로다', () => {
    expect(parseMockDsl('signature = "a \\"b\\" \\\\ c"')).toEqual({
      op: 'eq',
      field: 'signature',
      value: { type: 'string', value: 'a "b" \\ c' },
    });
  });

  it('값 없음 칩(NOT _exists_)은 필드가 없는 레코드만 남긴다', () => {
    const outcome = runSearch({ dsl: 'NOT _exists_ : signature', time_range: DAY, limit: 100 }, state.events, 'r');
    expect(outcome.response.rows.every((row) => row.fields['signature'] === undefined)).toBe(true);
  });

  it('오류는 줄·열을 담는다', () => {
    try {
      parseMockDsl('action = deny AND\n  (dst_port = 445');
      expect.unreachable();
    } catch (problem) {
      expect(problem).toBeInstanceOf(HttpProblem);
      const body = (problem as HttpProblem).toBody('r');
      expect(body.type).toBe('urn:problem:data.query.dsl-parse-error');
      expect(body.errors?.[0]?.line).toBe(2);
    }
  });

  it('접미어 짧은 표기는 v1부터 ends_with다 (spec/dsl §7)', () => {
    expect(parseMockDsl('signature : *scan')).toEqual({ op: 'ends_with', field: 'signature', value: 'scan', case_sensitive: false });
  });

  it('범위 트리 건수(group_by 3차원)가 명세를 지킨다', () => {
    const outcome = runStats(
      {
        time_range: DAY,
        aggregation: {
          kind: 'group_by',
          fields: ['device_type', 'category', 'module_id'],
          metrics: [{ op: 'count' }],
          limit: 2000,
        },
      },
      state.events,
      'r',
    );
    check('data-query.yaml', 'StatsResponse', outcome.response);
    expect(outcome.response.result.columns.map((c) => c.name)).toEqual([
      'device_type',
      'category',
      'module_id',
      'count',
    ]);
  });
});
