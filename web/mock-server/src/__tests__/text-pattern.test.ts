// J27: 목의 무늬 일치(S15)가 서버 기준 구현과 같게 답하는가 — H21·G22 대조와 같은 값 14개 × 무늬, 기대 건수를 손으로 적는다.
import { describe, expect, it } from 'vitest';

import { checkFilterPatterns, evaluateFilter } from '../ir-filter.ts';
import type { MockEvent } from '../log-store.ts';
import { HttpProblem } from '../problems.ts';
import { compilePattern } from '../text-pattern.ts';

const SIGNATURES: readonly (string | null)[] = [
  'EXPLOIT SMB RCE',
  'exploit smb rce',
  'ET SCAN Possible SSH Scan',
  'ET POLICY curl',
  'Trojan/Win32.SmartFortress2012',
  'a가c',
  'a가나c',
  'a😀c',
  '멀티\n줄',
  '100%_x',
  '1000x',
  'é',
  'É',
  null,
];

const EVENTS = SIGNATURES.map((signature) => ({ signature }) as unknown as MockEvent);

const count = (filter: unknown): number => {
  checkFilterPatterns(filter, '/ir/filter');
  return EVENTS.filter((event) => evaluateFilter(filter, event)).length;
};

const node = (op: string, pattern: string, cs: boolean) => ({
  op,
  field: 'signature',
  pattern,
  case_sensitive: cs,
});

const problem = (fn: () => unknown): HttpProblem => {
  try {
    fn();
  } catch (e) {
    if (e instanceof HttpProblem) return e;
    throw e;
  }
  throw new Error('오류가 나야 한다');
};

describe('무늬 일치 (spec/ir/README.md §3.7)', () => {
  it.each([
    [{ op: 'ends_with', field: 'signature', value: 'RCE', case_sensitive: false }, 2],
    [{ op: 'ends_with', field: 'signature', value: 'RCE', case_sensitive: true }, 1],
    [{ op: 'ends_with', field: 'signature', value: '가c', case_sensitive: false }, 1],
    [{ op: 'ends_with', field: 'signature', value: '_x', case_sensitive: true }, 1],
    [node('wildcard', 'EXPLOIT*SMB*', false), 2],
    [node('wildcard', 'EXPLOIT*SMB*', true), 1],
    [node('wildcard', 'a?c', true), 2],
    [node('wildcard', 'a??c', true), 1],
    [node('wildcard', '멀티?줄', true), 1],
    [node('wildcard', '100%_x', true), 1],
    [node('wildcard', '1*', true), 2],
    [node('wildcard', 'É', false), 1],
    [node('regex', 'ET (SCAN|POLICY) .*', true), 2],
    [node('regex', 'et (scan|policy) .*', false), 2],
    [node('regex', '(Trojan|Win32)/[A-Za-z0-9_.\\-]+', true), 1],
    [node('regex', 'a.c', true), 2],
    [node('regex', 'a.{2}c', true), 1],
    [node('regex', '멀티.줄', true), 1],
    [node('regex', '[^a-z ]+', false), 3],
    [node('regex', '100%_x', true), 1],
    [node('regex', 'é', false), 1],
    [node('regex', '.*', true), 13],
    [{ op: 'not', node: node('regex', '.*S.*', true) }, 11],
  ])('%j → %i건', (filter, expected) => {
    expect(count(filter)).toBe(expected);
  });

  it('대소문자 무시(기본)는 ASCII만 접는다 — 클래스 범위·부정 클래스도', () => {
    const p = compilePattern('regex', '[^b-c]X', '/f');
    expect(p.matches('ax', false)).toBe(true);
    expect(p.matches('Bx', false)).toBe(false);
    expect(p.matches('BX', true)).toBe(true);
    expect(p.matches('bX', true)).toBe(false);
  });

  it('문법 오류는 invalid-pattern(400), 위치는 코드 포인트 번호', () => {
    const e = problem(() => compilePattern('regex', '가\\d', '/ir/filter'));
    expect(e.status).toBe(400);
    expect(e.type).toBe('urn:problem:data.query.invalid-pattern');
    expect(e.detail).toMatch(/^위치 1:/);
    expect(e.items?.[0]?.pointer).toBe('/ir/filter/pattern');
    for (const bad of ['(?i)a', 'a**', '[]', '[a-]', 'a{,3}', '(a', 'a)', '^a$', 'a|']) {
      expect(problem(() => compilePattern('regex', bad, '/f')).type).toBe(
        'urn:problem:data.query.invalid-pattern',
      );
    }
    expect(problem(() => compilePattern('wildcard', 'a\\b', '/f')).type).toBe(
      'urn:problem:data.query.invalid-pattern',
    );
  });

  it('상한은 query-too-complex — 반복, 무늬 노드 9개, 자동자 상태', () => {
    const tooComplex = 'urn:problem:data.query.query-too-complex';
    expect(problem(() => compilePattern('regex', 'a{101}', '/f')).type).toBe(tooComplex);
    expect(problem(() => compilePattern('regex', '((a{100}){100}){100}', '/f')).type).toBe(tooComplex);
    const nine = { op: 'or', nodes: Array.from({ length: 9 }, () => node('wildcard', 'a*', false)) };
    expect(problem(() => checkFilterPatterns(nine, '/ir/filter')).type).toBe(tooComplex);
  });

  it('적대적 무늬도 선형 시간 — 역추적 실행기를 쓰지 않는다', () => {
    const value = 'a'.repeat(20_000);
    const started = Date.now();
    for (const text of ['(a|a)*b', '(a*)*b', '(.*a){20}b']) {
      expect(compilePattern('regex', text, '/f').matches(value, true)).toBe(false);
    }
    expect(Date.now() - started).toBeLessThan(5_000);
  });

  it('맞는 레코드가 없어도 무늬 오류를 먼저 돌려준다', () => {
    expect(() => checkFilterPatterns({ op: 'not', node: node('regex', '[', false) }, '/ir/filter')).toThrow(
      HttpProblem,
    );
  });
});
