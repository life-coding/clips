/**
 * 검색·통계 클라이언트의 계약 — 커서 끝까지 읽기, 끝나지 않은 본문, 사전 이름 검사.
 * fetch를 바꿔 끼운다. 네트워크에 붙지 않는다 (AGENTS.md §6).
 */
import { afterEach, describe, expect, it, vi } from 'vitest';
import { MAX_FIELD_PAGES, getDictionary, listAllLogFields, searchLogs } from '../data-query.js';

afterEach(() => {
  vi.unstubAllGlobals();
});

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
}

describe('listAllLogFields', () => {
  it('커서를 그대로 돌려보내며 끝까지 읽는다', async () => {
    const seen: (string | null)[] = [];
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: string) => {
        const cursor = new URL(input, 'http://localhost').searchParams.get('cursor');
        seen.push(cursor);
        return cursor === null
          ? json({ fields: [{ name: 'a', type: 'string', tier: 'common' }], page: { has_more: true, next_cursor: 'opaque-1' } })
          : json({ schema_version: 3, fields: [{ name: 'b', type: 'ip', tier: 'common' }], page: { has_more: false, next_cursor: null } });
      }),
    );
    const result = await listAllLogFields({ category: 'threat' });
    expect(result.fields.map((f) => f.name)).toEqual(['a', 'b']);
    expect(result.schema_version).toBe(3);
    expect(seen).toEqual([null, 'opaque-1']);
  });

  it('커서가 끝나지 않으면 상한에서 멈추고 실패한다 (무한 요청 금지)', async () => {
    const fetchMock = vi.fn(async () =>
      json({ fields: [], page: { has_more: true, next_cursor: 'again' } }),
    );
    vi.stubGlobal('fetch', fetchMock);
    await expect(listAllLogFields()).rejects.toThrow(/페이지를 넘었다/);
    expect(fetchMock).toHaveBeenCalledTimes(MAX_FIELD_PAGES);
  });
});

describe('끝나지 않은 본문', () => {
  it('200이어도 JSON이 닫히지 않았으면 실패로 올린다 (잘린 결과를 성공으로 보이지 않는다)', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async () => new Response('{"rows":[{"fields":{}}', { status: 200 })),
    );
    await expect(
      searchLogs({ dsl: '', time_range: { from: '2026-12-01T00:00:00Z', to: '2026-12-01T01:00:00Z' } }),
    ).rejects.toThrow(/완결된 JSON이 아니다/);
  });
});

describe('getDictionary', () => {
  it('이름 규칙을 어기면 요청하지 않는다 (경로 조작 방지)', async () => {
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);
    await expect(getDictionary('../ops')).rejects.toThrow(/규칙/);
    expect(fetchMock).not.toHaveBeenCalled();
  });
});
