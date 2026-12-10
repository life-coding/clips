/**
 * 무늬 일치 `wildcard`·`regex`(S15, spec/ir/README.md §3.7).
 *
 * 서버 기준 구현(data-query `ir/TextPattern`)과 같은 규칙을 옮긴다 — 화면이 서버와 같은 오류(위치 포함)를 받아 보게.
 * - 문법: 와일드카드(3.44 — 이스케이프 `\*` `\?` `\\`만), 정규식 부분 문법(3.45). 어기면 `invalid-pattern`(4.18),
 *   상한(4.19)을 넘으면 `query-too-complex`. 위치는 코드 포인트 번호다.
 * - 맞추기: 톰프슨 NFA를 코드 포인트 위에서 상태 집합으로 돌린다. JS `RegExp`(역추적)를 쓰지 않는 이유: 같은 입력에
 *   지수 시간이 걸리는 무늬가 있고(`(a|a)*b`), `\d`·둘러보기 같은 3.45 밖 문법도 받아 버린다.
 * - 값 전체에 맞춘다(3.43). `.`·`?`·클래스는 코드 포인트 하나, `.`은 줄바꿈 포함(3.46). 대소문자 무시는 ASCII만(3.47).
 */
import { HttpProblem } from './problems.ts';

export type PatternOp = 'wildcard' | 'regex';

export const MAX_LENGTH = 256;
export const MAX_REPEAT = 100;
export const MAX_DEPTH = 8;
export const MAX_BARS = 31;
export const MAX_QUANTIFIERS = 32;
export const MAX_STARS = 16;
export const MAX_PATTERN_NODES = 8;
/** 펼친 NFA 상태 수 상한 — 서버 기준 구현과 같은 자동자 한도(4.19). */
export const MAX_STATES = 20_000;

/** 정규식 메타 글자(3.45). 글자 그대로 쓰려면 앞에 `\`. */
const REGEX_META = '.*+?()[]{}|\\^$@&~<>#"';
const CLASS_ESCAPABLE = '\\][^-';

type Node =
  | { k: 'lit'; cp: number }
  | { k: 'any' }
  | { k: 'cls'; negated: boolean; ranges: number[] }
  | { k: 'cat'; parts: Node[] }
  | { k: 'alt'; branches: Node[] }
  | { k: 'rep'; node: Node; min: number; max: number };

export const invalidPattern = (pointer: string, position: number, reason: string): HttpProblem =>
  new HttpProblem(
    400,
    'urn:problem:data.query.invalid-pattern',
    '무늬가 문법에 맞지 않는다',
    `위치 ${position}: ${reason}`,
    [{ reason: `위치 ${position}: ${reason}`, pointer: `${pointer}/pattern` }],
  );

export const queryTooComplex = (pointer: string, reason: string): HttpProblem =>
  new HttpProblem(400, 'urn:problem:data.query.query-too-complex', '질의가 너무 복잡하다', reason, [
    { reason, pointer },
  ]);

/**
 * 무늬 안의 오류. `position`은 무늬의 코드 포인트 번호(0부터, IR 4.18 — 서버 `TextPattern`과 같은 자리).
 * `atEnd`는 무늬 끝에서야 아는 오류(닫히지 않은 `(`·`[`)다 — DSL은 이것을 "마지막 글자 바로 뒤" 열로 옮긴다(spec/dsl §6).
 */
export class PatternFault extends Error {
  constructor(
    readonly kind: 'invalid' | 'too-complex',
    readonly position: number,
    readonly reason: string,
    readonly atEnd = false,
  ) {
    super(`위치 ${position}: ${reason}`);
    this.name = 'PatternFault';
  }
}

const fault = (kind: PatternFault['kind'], position: number, reason: string, atEnd = false): PatternFault =>
  new PatternFault(kind, position, reason, atEnd);

const isMeta = (cp: number): boolean => cp < 0x10000 && REGEX_META.includes(String.fromCodePoint(cp));
const isAsciiLetter = (cp: number): boolean => (cp >= 65 && cp <= 90) || (cp >= 97 && cp <= 122);
const swapCase = (cp: number): number => cp ^ 0x20;
const ch = (s: string): number => s.codePointAt(0) ?? -1;

function parseWildcard(cps: number[]): Node {
  const parts: Node[] = [];
  let stars = 0;
  for (let i = 0; i < cps.length; i++) {
    const c = cps[i]!;
    if (c === ch('\\')) {
      const next = cps[i + 1];
      if (next !== ch('*') && next !== ch('?') && next !== ch('\\')) {
        throw fault('invalid', i, '와일드카드 이스케이프는 \\* \\? \\\\ 뿐이다');
      }
      parts.push({ k: 'lit', cp: next });
      i++;
    } else if (c === ch('*')) {
      if (++stars > MAX_STARS) throw fault('too-complex', i, `\`*\`가 ${MAX_STARS}개를 넘는다`);
      parts.push({ k: 'rep', node: { k: 'any' }, min: 0, max: -1 });
    } else if (c === ch('?')) {
      parts.push({ k: 'any' });
    } else {
      parts.push({ k: 'lit', cp: c });
    }
  }
  return { k: 'cat', parts };
}

/** 정규식 부분 문법(3.45). 서버 `TextPattern.RegexParser`와 같은 순서로 검사해 같은 위치를 낸다. */
class RegexParser {
  private i = 0;
  private depth = 0;
  private bars = 0;
  private quantifiers = 0;

  constructor(
    private readonly cps: number[],
  ) {}

  parse(): Node {
    const node = this.alt();
    if (this.i !== this.cps.length) throw fault('invalid', this.i, '짝 없는 `)`');
    return node;
  }

  private more(): boolean {
    return this.i < this.cps.length;
  }

  private at(c: string): boolean {
    return this.more() && this.cps[this.i] === ch(c);
  }

  private alt(): Node {
    const branches: Node[] = [];
    for (;;) {
      branches.push(this.concat());
      if (!this.at('|')) return branches.length === 1 ? branches[0]! : { k: 'alt', branches };
      if (++this.bars > MAX_BARS) {
        throw fault('too-complex', this.i, `가지가 ${MAX_BARS + 1}개를 넘는다`);
      }
      this.i++;
    }
  }

  private concat(): Node {
    const parts: Node[] = [];
    while (this.more() && !this.at('|') && !this.at(')')) {
      parts.push(this.quantifier(this.atom()));
    }
    if (parts.length === 0) throw fault('invalid', this.i, '빈 가지');
    return parts.length === 1 ? parts[0]! : { k: 'cat', parts };
  }

  private atom(): Node {
    const start = this.i;
    const c = this.cps[this.i]!;
    if (c === ch('(')) {
      if (this.cps[this.i + 1] === ch('?')) {
        throw fault('invalid', start, '`(?` 묶음(플래그·이름·둘러보기)은 받지 않는다');
      }
      if (++this.depth > MAX_DEPTH) {
        throw fault('too-complex', start, `묶음 깊이가 ${MAX_DEPTH}을 넘는다`);
      }
      this.i++;
      const inner = this.alt();
      if (!this.at(')')) throw fault('invalid', this.i, '닫히지 않은 `(`');
      this.i++;
      this.depth--;
      return inner;
    }
    if (c === ch('[')) return this.charClass();
    if (c === ch('.')) {
      this.i++;
      return { k: 'any' };
    }
    if (c === ch('\\')) {
      const next = this.cps[this.i + 1];
      if (next === undefined || !isMeta(next)) {
        throw fault(
          'invalid',
          start,
          '\\ 뒤에는 메타 글자만 온다(줄임 클래스 \\d \\w \\s \\b·역참조는 받지 않는다)',
        );
      }
      this.i += 2;
      return { k: 'lit', cp: next };
    }
    if (isMeta(c)) {
      throw fault('invalid', start, `이스케이프하지 않은 메타 글자 '${String.fromCodePoint(c)}'`);
    }
    this.i++;
    return { k: 'lit', cp: c };
  }

  private classChar(): number {
    const c = this.cps[this.i]!;
    if (c === ch('\\')) {
      const next = this.cps[this.i + 1];
      if (next === undefined || next >= 0x10000 || !CLASS_ESCAPABLE.includes(String.fromCodePoint(next))) {
        throw fault('invalid', this.i, '클래스 안 이스케이프는 \\\\ \\] \\[ \\^ \\- 뿐이다');
      }
      this.i += 2;
      return next;
    }
    if (c === ch('[') || c === ch(']') || c === ch('-')) {
      throw fault('invalid', this.i, `클래스 안의 '${String.fromCodePoint(c)}'는 이스케이프한다`);
    }
    this.i++;
    return c;
  }

  private charClass(): Node {
    const start = this.i;
    this.i++;
    let negated = false;
    if (this.at('^')) {
      negated = true;
      this.i++;
    }
    const ranges: number[] = [];
    for (;;) {
      if (!this.more()) throw fault('invalid', start, '닫히지 않은 `[`', true);
      if (this.at(']')) {
        if (ranges.length === 0) throw fault('invalid', start, '빈 클래스');
        this.i++;
        return { k: 'cls', negated, ranges };
      }
      const lo = this.classChar();
      let hi = lo;
      if (this.at('-')) {
        this.i++;
        if (!this.more()) throw fault('invalid', start, '닫히지 않은 `[`', true);
        hi = this.classChar();
        if (lo > hi) throw fault('invalid', this.i, '범위의 앞이 뒤보다 크다');
      }
      ranges.push(lo, hi);
    }
  }

  private quantifier(atom: Node): Node {
    if (!this.more()) return atom;
    const start = this.i;
    let min: number;
    let max: number;
    if (this.at('*')) {
      [min, max] = [0, -1];
      this.i++;
    } else if (this.at('+')) {
      [min, max] = [1, -1];
      this.i++;
    } else if (this.at('?')) {
      [min, max] = [0, 1];
      this.i++;
    } else if (this.at('{')) {
      this.i++;
      const n = this.number();
      if (n < 0) throw fault('invalid', start, '`{` 뒤에 수가 없다(`{,m}`은 받지 않는다)');
      let m = n;
      if (this.at(',')) {
        this.i++;
        if (this.at('}')) {
          m = -1;
        } else {
          m = this.number();
          if (m < 0) throw fault('invalid', this.i, '`{n,m}`의 m이 수가 아니다');
        }
      }
      if (!this.at('}')) throw fault('invalid', this.i, '닫히지 않은 `{`');
      this.i++;
      if (m >= 0 && n > m) throw fault('invalid', start, '`{n,m}`에서 n > m');
      if (n > MAX_REPEAT || m > MAX_REPEAT) {
        throw fault('too-complex', start, `반복 상한 ${MAX_REPEAT}을 넘는다`);
      }
      [min, max] = [n, m];
    } else {
      return atom;
    }
    if (++this.quantifiers > MAX_QUANTIFIERS) {
      throw fault('too-complex', start, `수량자가 ${MAX_QUANTIFIERS}개를 넘는다`);
    }
    if (this.at('*') || this.at('+') || this.at('?') || this.at('{')) {
      throw fault('invalid', this.i, '겹친 수량자(게으른·소유 수량자 포함)는 받지 않는다');
    }
    return { k: 'rep', node: atom, min, max };
  }

  /** 10진 수. 없으면 -1. 너무 크면 상한 검사가 걸리도록 잘라 둔다. */
  private number(): number {
    const start = this.i;
    let value = 0;
    while (this.more() && this.cps[this.i]! >= 48 && this.cps[this.i]! <= 57) {
      value = Math.min(value * 10 + (this.cps[this.i]! - 48), 1_000_000);
      this.i++;
    }
    return this.i > start ? value : -1;
  }
}

const SPLIT = -1;
const MATCH = -2;
type Test = Extract<Node, { k: 'lit' | 'any' | 'cls' }>;

/** 톰프슨 NFA. 상태마다 시험(SPLIT·MATCH 또는 글자 시험 번호)과 다음 상태 둘. */
class Nfa {
  readonly kind: number[] = [];
  readonly out1: number[] = [];
  readonly out2: number[] = [];
  readonly tests: Test[] = [];
  private start = 0;

  private add(kind: number, out1: number, out2: number): number {
    if (this.kind.length >= MAX_STATES) {
      throw fault('too-complex', 0, `무늬를 펼친 자동자가 ${MAX_STATES} 상태를 넘는다`);
    }
    this.kind.push(kind);
    this.out1.push(out1);
    this.out2.push(out2);
    return this.kind.length - 1;
  }

  /** 끝 상태를 두고 트리 전체를 만든다. */
  compile(root: Node): void {
    this.start = this.build(root, this.add(MATCH, -1, -1));
  }

  /** `node`를 맞춘 뒤 `next`로 가는 조각의 시작 상태. 뒤에서 앞으로 만든다. */
  build(node: Node, next: number): number {
    switch (node.k) {
      case 'lit':
      case 'any':
      case 'cls':
        this.tests.push(node);
        return this.add(this.tests.length - 1, next, -1);
      case 'cat':
        return node.parts.reduceRight((acc, part) => this.build(part, acc), next);
      case 'alt': {
        let s = this.build(node.branches[node.branches.length - 1]!, next);
        for (let b = node.branches.length - 2; b >= 0; b--) {
          s = this.add(SPLIT, this.build(node.branches[b]!, next), s);
        }
        return s;
      }
      case 'rep': {
        let cur = next;
        if (node.max < 0) {
          const loop = this.add(SPLIT, -1, next);
          this.out1[loop] = this.build(node.node, loop);
          cur = loop;
        } else {
          for (let k = 0; k < node.max - node.min; k++) {
            cur = this.add(SPLIT, this.build(node.node, cur), next);
          }
        }
        for (let k = 0; k < node.min; k++) cur = this.build(node.node, cur);
        return cur;
      }
    }
  }

  private testAt(state: number, cp: number, caseSensitive: boolean): boolean {
    const t = this.tests[this.kind[state]!]!;
    const fold = !caseSensitive && isAsciiLetter(cp);
    switch (t.k) {
      case 'any':
        return true;
      case 'lit':
        return t.cp === cp || (fold && t.cp === swapCase(cp));
      case 'cls': {
        const has = (c: number): boolean => {
          for (let r = 0; r < t.ranges.length; r += 2) if (c >= t.ranges[r]! && c <= t.ranges[r + 1]!) return true;
          return false;
        };
        return (has(cp) || (fold && has(swapCase(cp)))) !== t.negated;
      }
    }
  }

  private addClosure(set: number[], mark: Int32Array, gen: number, state: number): void {
    const stack = [state];
    while (stack.length > 0) {
      const s = stack.pop()!;
      if (s < 0 || mark[s] === gen) continue;
      mark[s] = gen;
      if (this.kind[s] === SPLIT) {
        stack.push(this.out2[s]!, this.out1[s]!);
      } else {
        set.push(s);
      }
    }
  }

  /** 값 전체가 맞는가. 시간은 값 길이 × 상태 수에 비례한다. */
  matches(value: string, caseSensitive: boolean): boolean {
    const mark = new Int32Array(this.kind.length);
    let gen = 1;
    let current: number[] = [];
    this.addClosure(current, mark, gen, this.start);
    for (const char of value) {
      const cp = char.codePointAt(0)!;
      gen++;
      const next: number[] = [];
      for (const s of current) {
        if (this.kind[s]! >= 0 && this.testAt(s, cp, caseSensitive)) this.addClosure(next, mark, gen, this.out1[s]!);
      }
      if (next.length === 0) return false;
      current = next;
    }
    return current.some((s) => this.kind[s] === MATCH);
  }
}

/** 검사를 마친 무늬. */
export interface CompiledPattern {
  matches(value: string, caseSensitive: boolean): boolean;
}

/**
 * 무늬를 검사하고 만든다 — 오류를 무늬 안 위치로 던진다(DSL 파서가 열로 옮긴다).
 * @throws PatternFault 문법(`invalid`)·상한(`too-complex`). 길이(1~256)는 부르는 쪽이 먼저 본다
 */
export function buildPattern(op: PatternOp, pattern: string): CompiledPattern {
  const cps = Array.from(pattern, (c) => c.codePointAt(0)!);
  const root = op === 'wildcard' ? parseWildcard(cps) : new RegexParser(cps).parse();
  const nfa = new Nfa();
  nfa.compile(root);
  return nfa;
}

/** 무늬 길이(코드 포인트). */
export const patternLength = (pattern: string): number => Array.from(pattern).length;

/**
 * IR 노드의 무늬를 검사하고 만든다.
 * @param pointer 오류에 적을 노드의 JSON Pointer
 * @throws HttpProblem 길이(`bad-request`), 문법(`invalid-pattern`), 상한(`query-too-complex`)
 */
export function compilePattern(op: PatternOp, pattern: string, pointer: string): CompiledPattern {
  const length = patternLength(pattern);
  if (length === 0 || length > MAX_LENGTH) {
    const reason = `무늬의 길이는 1~${MAX_LENGTH} 코드 포인트다`;
    throw new HttpProblem(400, 'urn:problem:common.bad-request', '요청 모양이 명세와 다르다', reason, [
      { reason, pointer: `${pointer}/pattern` },
    ]);
  }
  try {
    return buildPattern(op, pattern);
  } catch (e) {
    if (!(e instanceof PatternFault)) throw e;
    if (e.kind === 'invalid') throw invalidPattern(pointer, e.position, e.reason);
    throw queryTooComplex(`${pointer}/pattern`, `위치 ${e.position}: ${e.reason}`);
  }
}
