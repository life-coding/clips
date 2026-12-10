// J28: 목 DSL이 검색 DSL v1(spec/dsl/README.md)과 같은 IR·같은 오류 열을 내는가.
import { describe, expect, it } from 'vitest';

import { parseMockDsl } from '../dsl.ts';
import { HttpProblem } from '../problems.ts';

const CI = { case_sensitive: false } as const;

function problem(dsl: string): { type: string; column: number | undefined; reason: string } {
  try {
    parseMockDsl(dsl);
  } catch (e) {
    if (!(e instanceof HttpProblem)) throw e;
    const body = e.toBody('r');
    const item = body.errors?.[0];
    return { type: body.type, column: item?.column, reason: item?.reason ?? '' };
  }
  throw new Error(`오류가 나야 한다: ${dsl}`);
}

describe('§3.1 `:` 뒤 맨 낱말 분류표', () => {
  it.each([
    ['user : *', { op: 'exists', field: 'user' }],
    ['url : login*', { op: 'starts_with', field: 'url', value: 'login', ...CI }],
    ['url : *login*', { op: 'contains', field: 'url', value: 'login', ...CI }],
    ['file_name : *.exe', { op: 'ends_with', field: 'file_name', value: '.exe', ...CI }],
    ['signature : EXPLOIT*SMB*', { op: 'wildcard', field: 'signature', pattern: 'EXPLOIT*SMB*', ...CI }],
    ['host : web-??', { op: 'wildcard', field: 'host', pattern: 'web-??', ...CI }],
    ['signature : *a?c', { op: 'wildcard', field: 'signature', pattern: '*a?c', ...CI }],
    ['url : /login*', { op: 'starts_with', field: 'url', value: '/login', ...CI }],
    ['action : deny', { op: 'eq', field: 'action', value: { type: 'string', value: 'deny' } }],
    ['url : "*login*"', { op: 'eq', field: 'url', value: { type: 'string', value: '*login*' } }],
    ['host = a?b', { op: 'eq', field: 'host', value: { type: 'string', value: 'a?b' } }],
  ])('%s', (dsl, expected) => {
    expect(parseMockDsl(dsl)).toEqual(expected);
  });

  it('`**`는 오류 — 존재는 `f : *`', () => {
    expect(problem('file_name : **')).toMatchObject({ type: 'urn:problem:data.query.dsl-parse-error', column: 13 });
  });

  it('`=` 뒤 맨 `*`는 오류', () => {
    expect(problem('url = *').type).toBe('urn:problem:data.query.dsl-parse-error');
  });
});

describe('§3.2 연산자 표기', () => {
  it.each([
    ['url contains login', { op: 'contains', field: 'url', value: 'login', ...CI }],
    ['url CONTAINS "login page"', { op: 'contains', field: 'url', value: 'login page', ...CI }],
    ['url starts_with /admin', { op: 'starts_with', field: 'url', value: '/admin', ...CI }],
    ['file_name ends_with .exe', { op: 'ends_with', field: 'file_name', value: '.exe', ...CI }],
    ['url contains a*b?', { op: 'contains', field: 'url', value: 'a*b?', ...CI }],
    ['signature wildcard "ET * SMB?"', { op: 'wildcard', field: 'signature', pattern: 'ET * SMB?', ...CI }],
    ['signature regex "ET (SCAN|POLICY) .*"', { op: 'regex', field: 'signature', pattern: 'ET (SCAN|POLICY) .*', ...CI }],
    ['signature ~ /ET (SCAN|POLICY) .*/', { op: 'regex', field: 'signature', pattern: 'ET (SCAN|POLICY) .*', ...CI }],
    ['host ~/web[0-9]+\\.lab/', { op: 'regex', field: 'host', pattern: 'web[0-9]+\\.lab', ...CI }],
    ['host regex "web[0-9]+\\\\.lab"', { op: 'regex', field: 'host', pattern: 'web[0-9]+\\.lab', ...CI }],
    ['url ~ /\\/admin\\/.*/', { op: 'regex', field: 'url', pattern: '/admin/.*', ...CI }],
    ['file_name wildcard "a\\\\*b"', { op: 'wildcard', field: 'file_name', pattern: 'a\\*b', ...CI }],
    ['mitre_attack wildcard T15*', { op: 'wildcard', field: 'mitre_attack', pattern: 'T15*', ...CI }],
  ])('%s', (dsl, expected) => {
    expect(parseMockDsl(dsl)).toEqual(expected);
  });

  it('키워드는 값 자리에서 값이다', () => {
    expect(parseMockDsl('action = AND')).toEqual({ op: 'eq', field: 'action', value: { type: 'string', value: 'AND' } });
  });

  it('범위 [a TO b]·{a TO *}', () => {
    expect(parseMockDsl('dst_port : [80 TO 443]')).toEqual({
      op: 'range',
      field: 'dst_port',
      from: { type: 'int64', value: 80 },
      include_from: true,
      to: { type: 'int64', value: 443 },
      include_to: true,
    });
    expect(parseMockDsl('dst_port : {1024 TO *}')).toEqual({
      op: 'range',
      field: 'dst_port',
      from: { type: 'int64', value: 1024 },
      include_from: false,
    });
  });
});

describe('§6 오류 열 (UTF-16)', () => {
  it.each([
    // spec/dsl §6 첫 예는 `/ET (SCAN/`로 적혀 있지만 그 글은 닫혀 있다(무늬 오류). 닫히지 않은 글은 아래 — 여는 `/`의 열.
    ['signature ~ /ET (SCAN', 'urn:problem:data.query.dsl-parse-error', 13],
    ['signature ~ /ET (SCAN/', 'urn:problem:data.query.invalid-pattern', 22],
    ['signature ~ /ET (SCAN|POLICY/', 'urn:problem:data.query.invalid-pattern', 29],
    ['signature ~ /ET \\d+/', 'urn:problem:data.query.invalid-pattern', 17],
    ['file_name : **', 'urn:problem:data.query.dsl-parse-error', 13],
    ['dst_port ends_with 45', 'urn:problem:data.query.field-type-mismatch', 10],
    ['signature ~ ET', 'urn:problem:data.query.dsl-parse-error', 13],
    ['nope = 1', 'urn:problem:data.query.unknown-field', 1],
    ['signature = "abc', 'urn:problem:data.query.dsl-parse-error', 13],
    // 따옴표 글: 무늬의 `\`는 첫 `\`의 열. "a\\b" → 무늬 a\b, 와일드카드가 받지 않는 이스케이프.
    ['file_name wildcard "a\\\\b"', 'urn:problem:data.query.invalid-pattern', 22],
    // 이모지(UTF-16 2단위) 뒤의 열.
    ['signature ~ /😀\\d/', 'urn:problem:data.query.invalid-pattern', 16],
    ['signature ~ /a{101}/', 'urn:problem:data.query.query-too-complex', 15],
  ])('%s → %s @%i', (dsl, type, column) => {
    expect(problem(dsl)).toMatchObject({ type, column });
  });

  it('무늬 오류 이유에 무늬 안 위치를 적는다', () => {
    expect(problem('signature ~ /ET \\d+/').reason).toMatch(/^무늬 4번째 글자: /);
    expect(problem('signature ~ /ET (SCAN|POLICY/').reason).toMatch(/^무늬 끝: /);
  });

  it('질의 하나의 무늬 노드는 8개까지(짧은 표기 포함)', () => {
    const nine = Array.from({ length: 9 }, (_, i) => `host : w${i}?`).join(' OR ');
    expect(problem(nine).type).toBe('urn:problem:data.query.query-too-complex');
    const eight = Array.from({ length: 8 }, (_, i) => `host : w${i}?`).join(' OR ');
    expect(() => parseMockDsl(eight)).not.toThrow();
  });

  it('맨 낱말 안 `~`와 역슬래시는 오류', () => {
    expect(problem('action = de~ny').type).toBe('urn:problem:data.query.dsl-parse-error');
    expect(problem('action = a\\b')).toMatchObject({ type: 'urn:problem:data.query.dsl-parse-error', column: 11 });
  });
});

describe('콘솔 irToDsl 출력(J28 poc-console j28.test.tsx와 같은 글)을 되읽으면 원래 IR', () => {
  it.each([
    ['url contains "a* OR b"', { op: 'contains', field: 'url', value: 'a* OR b', ...CI }],
    ['file_name ends_with ".exe"', { op: 'ends_with', field: 'file_name', value: '.exe', ...CI }],
    ['file_name wildcard "a\\\\*b\\""', { op: 'wildcard', field: 'file_name', pattern: 'a\\*b"', ...CI }],
    ['host regex "web[0-9]+\\\\.lab"', { op: 'regex', field: 'host', pattern: 'web[0-9]+\\.lab', ...CI }],
    ['NOT (host wildcard "web-??")', { op: 'not', node: { op: 'wildcard', field: 'host', pattern: 'web-??', ...CI } }],
  ])('%s', (dsl, expected) => {
    expect(parseMockDsl(dsl)).toEqual(expected);
  });
});
