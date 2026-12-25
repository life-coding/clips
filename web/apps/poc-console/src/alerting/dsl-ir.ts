/**
 * 검색 DSL v1(spec/dsl/README.md) → IR 필터 노드 — 알람 룰 조건용(J41).
 *
 * 왜 화면에 있나: 룰 API(`AlertRuleSpec.filter`)는 IR만 받고(AL-R11 "검색 IR을 그대로"), 검색 화면의 조건은 DSL이다.
 * DSL을 IR로 바꾸는 server 경로가 없다 — 그래서 검색 조건으로 룰을 만들 때 화면이 바꾼다. 뜻을 정하는 것은 여전히 server다:
 * 만든 IR은 server가 IR 스키마로 다시 검증하고(`400 data.query.*`) 무늬 문법·상한도 server가 본다. 여기서는 §1 문법·§2 값 읽기·
 * §3.1 짧은 표기만 한다(목 서버 `dsl.ts`와 같은 규칙). 값은 늘 IR 리터럴 안의 글자다 — 로그 값이 조건 구조를 바꾸지 못한다.
 *
 * 남은 문제: 같은 문법을 server·목·화면이 따로 읽는다. server에 "DSL → IR" 경로가 생기면 이 파일을 지운다(PR에 적음).
 */

export type FieldTypeOf = (field: string) => string | null;

export class DslError extends Error {
  /** 1부터 세는 열(UTF-16, 한 줄 기준). */
  readonly column: number;
  constructor(message: string, column: number) {
    super(message);
    this.name = 'DslError';
    this.column = column;
  }
}

type Kind = 'term' | 'quoted' | 'regex' | 'lparen' | 'rparen' | 'lbracket' | 'rbracket' | 'lbrace' | 'rbrace' | 'comma' | 'op' | 'colon' | 'tilde';

interface Token {
  readonly kind: Kind;
  readonly text: string;
  readonly column: number;
}

const MAX_DSL = 8192;
const MAX_DEPTH = 32;
const MAX_IN = 4096;
const SPECIAL = '()[]{}:,=<>!"\'\\~';
const PUNCT: Readonly<Record<string, Kind>> = { '(': 'lparen', ')': 'rparen', '[': 'lbracket', ']': 'rbracket', '{': 'lbrace', '}': 'rbrace', ',': 'comma', ':': 'colon', '~': 'tilde' };
const TEXT_OPS = new Set(['contains', 'starts_with', 'ends_with', 'wildcard', 'regex']);
const TEXT_TYPES = new Set(['string', 'string[]', 'country']);
const COMPARE: Readonly<Record<string, string>> = { '=': 'eq', '!=': 'ne', '<': 'lt', '<=': 'lte', '>': 'gt', '>=': 'gte' };

function lex(dsl: string): Token[] {
  const out: Token[] = [];
  let at = 0;
  // 열은 줄 안에서 센다. 검색창은 한 줄이 대부분이라 줄 번호는 오류 글에 넣지 않는다.
  let lineStart = 0;
  const column = (index: number): number => index - lineStart + 1;
  while (at < dsl.length) {
    const ch = dsl[at] as string;
    if (ch === '\n') {
      at += 1;
      lineStart = at;
      continue;
    }
    if (/\s/.test(ch)) {
      at += 1;
      continue;
    }
    const start = at;
    const punct = PUNCT[ch];
    if (punct !== undefined) {
      out.push({ kind: punct, text: ch, column: column(start) });
      at += 1;
      if (punct === 'tilde') {
        while (at < dsl.length && dsl[at] !== '\n' && /\s/.test(dsl[at] as string)) at += 1;
        if (dsl[at] !== '/') throw new DslError("'~' 뒤에는 /…/ 정규식 글이 와야 한다", column(start));
        const open = at;
        at += 1;
        let text = '';
        for (;;) {
          if (at >= dsl.length || dsl[at] === '\n') throw new DslError('정규식 글이 닫히지 않았다', column(open));
          if (dsl[at] === '/') break;
          if (dsl[at] === '\\' && dsl[at + 1] === '/') {
            text += '/';
            at += 2;
            continue;
          }
          text += dsl[at];
          at += 1;
        }
        at += 1;
        out.push({ kind: 'regex', text, column: column(open) });
      }
      continue;
    }
    if (ch === '=' || ch === '!' || ch === '<' || ch === '>') {
      const two = dsl.slice(at, at + 2);
      const op = two === '!=' || two === '<=' || two === '>=' ? two : ch;
      if (op === '!') throw new DslError("'!' 뒤에는 '='가 와야 한다", column(start));
      out.push({ kind: 'op', text: op, column: column(start) });
      at += op.length;
      continue;
    }
    if (ch === '"' || ch === "'") {
      at += 1;
      let text = '';
      for (;;) {
        if (at >= dsl.length || dsl[at] === '\n') throw new DslError('따옴표가 닫히지 않았다', column(start));
        const c = dsl[at] as string;
        if (c === ch) break;
        if (c === '\\') {
          at += 1;
          if (at >= dsl.length || dsl[at] === '\n') throw new DslError('따옴표가 닫히지 않았다', column(start));
        }
        text += dsl[at];
        at += 1;
      }
      at += 1;
      out.push({ kind: 'quoted', text, column: column(start) });
      continue;
    }
    if (ch === '\\') throw new DslError('역슬래시는 따옴표 안에서만 쓴다', column(start));
    let text = '';
    while (at < dsl.length) {
      const c = dsl[at] as string;
      if (/\s/.test(c) || SPECIAL.includes(c)) break;
      text += c;
      at += 1;
    }
    out.push({ kind: 'term', text, column: column(start) });
  }
  return out;
}

type Node = Record<string, unknown>;

/** 필드 타입으로 값을 읽는다(spec/dsl §2). 맞지 않으면 `null`. */
function literalAs(type: string, text: string): Node | null {
  switch (type) {
    case 'int32':
    case 'int64':
    case 'int64[]':
      return /^-?\d{1,18}$/.test(text) ? { type: 'int64', value: Number(text) } : null;
    case 'double': {
      const value = Number(text);
      return text.trim().length > 0 && Number.isFinite(value) ? { type: 'double', value } : null;
    }
    case 'bool': {
      const lower = text.toLowerCase();
      return lower === 'true' || lower === 'false' ? { type: 'bool', value: lower === 'true' } : null;
    }
    case 'ip':
      return /^[0-9A-Fa-f.:]+$/.test(text) ? { type: 'ip', value: text } : null;
    case 'country':
      return /^[A-Z]{2}$/.test(text) ? { type: 'country', value: text } : null;
    case 'timestamp':
      return { type: 'timestamp', value: text };
    case 'string':
    case 'string[]':
      return { type: 'string', value: text };
    default:
      return null;
  }
}

class Parser {
  private at = 0;
  constructor(
    private readonly tokens: readonly Token[],
    private readonly typeOf: FieldTypeOf,
    private readonly endColumn: number,
  ) {}

  private peek(): Token | undefined {
    return this.tokens[this.at];
  }

  private next(): Token {
    const token = this.tokens[this.at];
    if (token === undefined) throw new DslError('조건이 끝나지 않았다', this.endColumn);
    this.at += 1;
    return token;
  }

  private keyword(token: Token | undefined, word: string): boolean {
    return token?.kind === 'term' && token.text.toUpperCase() === word;
  }

  parse(): Node {
    const node = this.or(0);
    const rest = this.peek();
    if (rest !== undefined) throw new DslError('AND 또는 OR가 와야 한다 (암묵적 AND는 없다)', rest.column);
    return node;
  }

  private or(depth: number): Node {
    const nodes = [this.and(depth)];
    while (this.keyword(this.peek(), 'OR')) {
      this.next();
      nodes.push(this.and(depth));
    }
    return nodes.length === 1 ? (nodes[0] as Node) : { op: 'or', nodes };
  }

  private and(depth: number): Node {
    const nodes = [this.not(depth)];
    while (this.keyword(this.peek(), 'AND')) {
      this.next();
      nodes.push(this.not(depth));
    }
    // 괄호로 묶인 AND가 겹치면 펴서 둔다 — 같은 뜻이고 조건 줄(빌더)로 읽기 쉽다.
    const flat = nodes.flatMap((node) => (node['op'] === 'and' && Array.isArray(node['nodes']) ? (node['nodes'] as Node[]) : [node]));
    return flat.length === 1 ? (flat[0] as Node) : { op: 'and', nodes: flat };
  }

  private not(depth: number): Node {
    if (depth > MAX_DEPTH) throw new DslError(`조건이 너무 깊다(${MAX_DEPTH}단)`, this.peek()?.column ?? this.endColumn);
    if (this.keyword(this.peek(), 'NOT')) {
      this.next();
      return { op: 'not', node: this.not(depth + 1) };
    }
    return this.primary(depth);
  }

  private field(token: Token): string {
    if (token.kind !== 'term') throw new DslError('필드 이름이 와야 한다', token.column);
    if (this.typeOf(token.text) === null) throw new DslError(`모르는 필드다: ${token.text.slice(0, 64)}`, token.column);
    return token.text;
  }

  private literal(field: string, token: Token): Node {
    if (token.kind !== 'term' && token.kind !== 'quoted') throw new DslError('값이 와야 한다', token.column);
    const type = this.typeOf(field) ?? 'string';
    const value = literalAs(type, token.text);
    if (value === null) throw new DslError(`${field}은(는) ${type} 필드다 — 맞지 않는 값`, token.column);
    return value;
  }

  private requireText(field: string, at: Token): void {
    const type = this.typeOf(field) ?? 'string';
    if (!TEXT_TYPES.has(type)) throw new DslError(`${field}은(는) ${type} 필드다. 부분 일치는 문자열 필드에만`, at.column);
  }

  private primary(depth: number): Node {
    const token = this.next();
    if (token.kind === 'lparen') {
      const node = this.or(depth + 1);
      if (this.peek()?.kind !== 'rparen') throw new DslError("')'가 와야 한다", token.column);
      this.next();
      return node;
    }
    if (token.kind === 'term' && token.text === '_exists_') {
      const colon = this.next();
      if (colon.kind !== 'colon') throw new DslError("_exists_ 뒤에는 ':'가 와야 한다", colon.column);
      return { op: 'exists', field: this.field(this.next()) };
    }
    const field = this.field(token);
    const operator = this.next();
    if (this.keyword(operator, 'IN')) return this.inList(field);
    if (operator.kind === 'colon') return this.colon(field);
    if (operator.kind === 'tilde') {
      this.requireText(field, operator);
      const value = this.next();
      if (value.kind !== 'regex') throw new DslError("'~' 뒤에는 /…/ 정규식 글이 와야 한다", value.column);
      return { op: 'regex', field, pattern: value.text, case_sensitive: false };
    }
    if (operator.kind === 'term' && TEXT_OPS.has(operator.text.toLowerCase())) {
      const op = operator.text.toLowerCase();
      this.requireText(field, operator);
      const value = this.next();
      if (value.kind !== 'term' && value.kind !== 'quoted') throw new DslError('값이 와야 한다', value.column);
      if (value.text.length === 0) throw new DslError('값이 비었다', value.column);
      return op === 'wildcard' || op === 'regex' ? { op, field, pattern: value.text, case_sensitive: false } : { op, field, value: value.text, case_sensitive: false };
    }
    const op = operator.kind === 'op' ? COMPARE[operator.text] : undefined;
    if (op === undefined) throw new DslError('=, !=, <, <=, >, >=, :, ~, IN, contains … 중 하나가 와야 한다', operator.column);
    const value = this.next();
    if (value.kind === 'term' && value.text === '*') throw new DslError("'*'는 ':' 뒤에서만 와일드카드다", value.column);
    return { op, field, value: this.literal(field, value) };
  }

  private inList(field: string): Node {
    const open = this.next();
    if (open.kind !== 'lparen') throw new DslError("IN 뒤에는 '('가 와야 한다", open.column);
    const values = [this.literal(field, this.next())];
    for (;;) {
      const separator = this.next();
      if (separator.kind === 'rparen') break;
      if (separator.kind !== 'comma') throw new DslError("',' 또는 ')'가 와야 한다", separator.column);
      if (values.length >= MAX_IN) throw new DslError(`IN 값은 ${MAX_IN}개까지다`, separator.column);
      values.push(this.literal(field, this.next()));
    }
    return { op: 'in', field, values };
  }

  private colon(field: string): Node {
    const value = this.next();
    if (value.kind === 'lbracket' || value.kind === 'lbrace') return this.range(field, value);
    if (value.kind === 'quoted') return { op: 'eq', field, value: this.literal(field, value) };
    if (value.kind !== 'term') throw new DslError('값이 와야 한다', value.column);
    const text = value.text;
    if (!text.includes('*') && !text.includes('?')) return { op: 'eq', field, value: this.literal(field, value) };
    if (text === '*') return { op: 'exists', field };
    if (/^\*+$/.test(text)) throw new DslError(`와일드카드만으로는 조건이 아니다. 존재는 '${field} : *'`, value.column);
    this.requireText(field, value);
    const lead = text.startsWith('*');
    const trail = text.endsWith('*');
    const core = text.slice(lead ? 1 : 0, trail ? -1 : undefined);
    if (text.includes('?') || core.includes('*') || core.length === 0) return { op: 'wildcard', field, pattern: text, case_sensitive: false };
    if (lead && trail) return { op: 'contains', field, value: core, case_sensitive: false };
    if (trail) return { op: 'starts_with', field, value: core, case_sensitive: false };
    return { op: 'ends_with', field, value: core, case_sensitive: false };
  }

  private range(field: string, open: Token): Node {
    const from = this.next();
    if (!this.keyword(this.next(), 'TO')) throw new DslError("범위에는 'TO'가 와야 한다", open.column);
    const to = this.next();
    const close = this.next();
    if (close.kind !== 'rbracket' && close.kind !== 'rbrace') throw new DslError("']' 또는 '}'가 와야 한다", open.column);
    const isOpen = (token: Token): boolean => token.kind === 'term' && token.text === '*';
    if (isOpen(from) && isOpen(to)) throw new DslError("범위의 양 끝이 모두 *다 — 존재는 'field : *'", open.column);
    const node: Node = { op: 'range', field };
    if (!isOpen(from)) {
      node['from'] = this.literal(field, from);
      node['include_from'] = open.kind === 'lbracket';
    }
    if (!isOpen(to)) {
      node['to'] = this.literal(field, to);
      node['include_to'] = close.kind === 'rbracket';
    }
    return node;
  }
}

/**
 * DSL → IR 필터 노드.
 *
 * @param typeOf 필드 이름 → 선언 타입(`GET /api/v1/logs/fields`의 `type`). 모르는 필드면 `null`.
 * @returns 빈 글이면 `null`(조건 없음).
 * @throws DslError 문법·타입 오류(열 담음)
 */
export function dslToIr(dsl: string, typeOf: FieldTypeOf): Node | null {
  if (dsl.length > MAX_DSL) throw new DslError(`조건 글은 ${MAX_DSL}자까지다`, MAX_DSL);
  const tokens = lex(dsl);
  if (tokens.length === 0) return null;
  const lastLine = dsl.split('\n').at(-1) ?? '';
  return new Parser(tokens, typeOf, lastLine.length + 1).parse();
}
