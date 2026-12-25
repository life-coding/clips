/**
 * FC1 계약 — DSL 해석 요청 모양, 알람 목록의 장비 유형 인자. fetch를 바꿔 끼운다(네트워크 없음, AGENTS.md §6).
 */
import { afterEach, describe, expect, it, vi } from 'vitest';
import { parseQueryDsl } from '../data-query.js';
import { alertListQuery } from '../alerting.js';

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('parseQueryDsl', () => {
  it('POST /api/v1/query/parse에 {dsl}만 보낸다', async () => {
    const calls: { url: string; method: string | undefined; body: unknown }[] = [];
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: string, init?: RequestInit) => {
        calls.push({ url: input, method: init?.method, body: JSON.parse(String(init?.body)) });
        return new Response(JSON.stringify({ filter: null }), { status: 200, headers: { 'Content-Type': 'application/json' } });
      }),
    );
    expect(await parseQueryDsl('')).toEqual({ filter: null });
    expect(calls).toEqual([{ url: '/api/v1/query/parse', method: 'POST', body: { dsl: '' } }]);
  });
});

describe('alertListQuery', () => {
  it('device_type_code는 코드마다 한 번 넣는다(explode)', () => {
    expect(alertListQuery({ deviceTypeCodes: [1, 5], ruleId: 'fw.a' })).toBe('?rule_id=fw.a&device_type_code=1&device_type_code=5');
    expect(alertListQuery({ deviceTypeCodes: [] })).toBe('');
  });
});
