/**
 * 목 DSL 파서 — H1 문법(services/server/data-query/README.md §1)의 **부분집합**.
 *
 * 진짜 파서는 server(H1)다. 목은 콘솔이 보내는 모양을 같은 뜻으로 받고, 오류를 명세 모양
 * (`urn:problem:data.query.dsl-parse-error` + `errors[].column`)으로 돌려줄 만큼만 구현한다.
 *
 * 받는 것:
 * ```
 * filter     := or
 * or         := and ( "OR" and )*
 * and        := not ( "AND" not )*
 * not        := "NOT" not | primary
 * primary    := "(" or ")" | predicate
 * predicate  := field op value | field "IN" "(" value ("," value)* ")"
 *             | field ":" wildcard | "_exists_" ":" field
 * op         := "=" | ":" | "!=" | "<" | "<=" | ">" | ">="
 * wildcard   := "*" | term "*" | "*" term "*"
 * ```
 * 범위 표기(`[a TO b]`)·`contains`·`starts_with` 연산자 표기는 받지 않고 거절한다(목 미지원).
 * 값은 맨값 또는 따옴표 문자열이고, 따옴표 안의 `\`는 다음 한 글자를 그대로 넣는다(H1 §1.2).
 * 리터럴 타입은 **좌변 필드의 선언 타입**으로 정한다(H1 §1.2) — 타입 원천은 `catalog.ts`.
 */
import { FIELDS_BY_NAME, resolveFieldName } from './catalog.ts';
import { dslParseError, unknownField, type ProblemItem } from './problems.ts';

/** DSL 길이 상한. data-query.yaml의 `dsl.maxLength`와 같다. */
export const MAX_DSL_LENGTH = 8192;
/** 필터 깊이 상한 (H1 결정 I6: 32단). 재귀 하강이 스택을 다 쓰지 않게 한다. */
const MAX_DEPTH = 32;

type TokenKind = 'term' | 'quoted' | 'lparen' | 'rparen' | 'comma' | 'op' | 'colon';

interface Token {
  readonly kind: TokenKind;
  readonly text: string;
  /** 1부터 세는 줄·열 (common.yaml `ProblemItem.line`·`column`). */
  readonly line: number;
  readonly column: number;
}

const SPECIAL = '()[]{}:,=<>!"\'\\';

function fail(detail: string, token: { line: number; column: number }, reason: string, snippet?: string): never {
  const item: ProblemItem = { reason, line: token.line, column: token.column };
  if (snippet !== undefined) item.snippet = snippet.slice(0, 256);
  throw dslParseError(detail, [item]);
}

function tokenize(dsl: string): Token[] {
  const tokens: Token[] = [];
  let line = 1;
  let lineStart = 0;
  let at = 0;
  const here = (): { line: number; column: number } => ({ line, column: at - lineStart + 1 });

  while (at < dsl.length) {
    const ch = dsl[at] as string;
    if (ch === '\n') {
      at += 1;
      line += 1;
      lineStart = at;
      continue;
    }
    if (/\s/.test(ch)) {
      at += 1;
      continue;
    }
    const position = here();
    if (ch === '(' || ch === ')' || ch === ',' || ch === ':') {
      const kind: TokenKind = ch === '(' ? 'lparen' : ch === ')' ? 'rparen' : ch === ',' ? 'comma' : 'colon';
      tokens.push({ kind, text: ch, ...position });
      at += 1;
      continue;
    }
    if (ch === '=' || ch === '!' || ch === '<' || ch === '>') {
      const two = dsl.slice(at, at + 2);
      const op = two === '!=' || two === '<=' || two === '>=' ? two : ch;
      if (op === '!') fail('연산자를 읽을 수 없다', position, "'!' 뒤에는 '='가 와야 한다", '!');
      tokens.push({ kind: 'op', text: op, ...position });
      at += op.length;
      continue;
    }
    if (ch === '"' || ch === "'") {
      let value = '';
      at += 1;
      for (;;) {
        if (at >= dsl.length) fail('따옴표가 닫히지 않았다', position, '따옴표가 닫히지 않았다', ch);
        const c = dsl[at] as string;
        at += 1;
        if (c === ch) break;
        if (c === '\\') {
          if (at >= dsl.length) fail('이스케이프가 끊겼다', position, '이스케이프가 끊겼다', '\\');
          value += dsl[at] as string;
          at += 1;
        } else if (c === '\n') {
          fail('따옴표 안에 줄바꿈을 넣지 않는다', position, '따옴표 안에 줄바꿈을 넣지 않는다', '\\n');
        } else {
          value += c;
        }
      }
      tokens.push({ kind: 'quoted', text: value, ...position });
      continue;
    }
    if (SPECIAL.includes(ch)) fail('읽을 수 없는 문자다', position, '목 DSL이 받지 않는 문자다', ch);
    let term = '';
    while (at < dsl.length && !/\s/.test(dsl[at] as string) && !SPECIAL.includes(dsl[at] as string)) {
      term += dsl[at] as string;
      at += 1;
    }
    tokens.push({ kind: 'term', text: term, ...position });
  }
  return tokens;
}

type Node = Record<string, unknown>;

/** 필드 타입에 맞는 리터럴. 맞지 않으면 field-type-mismatch 대신 파싱 오류로 거절한다(목은 둘을 가르지 않는다). */
function literal(field: string, token: Token): Node {
  if (token.kind !== 'term' && token.kind !== 'quoted') fail('값이 와야 한다', token, '값이 와야 한다', token.text);
  const type = FIELDS_BY_NAME.get(field)?.types[0] ?? 'string';
  switch (type) {
    case 'int32':
    case 'int64':
    case 'int64[]': {
      if (!/^-?\d{1,18}$/.test(token.text)) fail(`${field}에는 정수를 적어야 한다`, token, '정수를 적어야 한다', token.text);
      return { type: 'int64', value: Number(token.text) };
    }
    case 'double': {
      const value = Number(token.text);
      if (!Number.isFinite(value)) fail(`${field}에는 수를 적어야 한다`, token, '수를 적어야 한다', token.text);
      return { type: 'double', value };
    }
    case 'bool': {
      const lower = token.text.toLowerCase();
      if (lower !== 'true' && lower !== 'false') fail(`${field}에는 true·false를 적어야 한다`, token, 'true 또는 false', token.text);
      return { type: 'bool', value: lower === 'true' };
    }
    case 'ip':
      return { type: 'ip', value: token.text };
    case 'country':
      return { type: 'country', value: token.text };
    case 'timestamp':
      return { type: 'timestamp', value: token.text };
    case 'string':
    case 'string[]':
      return { type: 'string', value: token.text };
    default: {
      const exhaustive: never = type;
      return { type: 'string', value: String(exhaustive) };
    }
  }
}

class Parser {
  private at = 0;

  constructor(
    private readonly tokens: readonly Token[],
    private readonly endPosition: { line: number; column: number },
  ) {}

  private peek(): Token | undefined {
    return this.tokens[this.at];
  }

  private next(): Token {
    const token = this.tokens[this.at];
    if (token === undefined) fail('질의가 끝나지 않았다', this.endPosition, '조건이 와야 한다');
    this.at += 1;
    return token;
  }

  private isKeyword(token: Token | undefined, keyword: string): boolean {
    return token?.kind === 'term' && token.text.toUpperCase() === keyword;
  }

  parse(): Node {
    const node = this.or(0);
    const rest = this.peek();
    if (rest !== undefined) {
      fail('조건을 잇는 말이 아니다', rest, 'AND 또는 OR가 와야 한다 (암묵적 AND는 없다)', rest.text);
    }
    return node;
  }

  private or(depth: number): Node {
    const nodes = [this.and(depth)];
    while (this.isKeyword(this.peek(), 'OR')) {
      this.next();
      nodes.push(this.and(depth));
    }
    return nodes.length === 1 ? (nodes[0] as Node) : { op: 'or', nodes };
  }

  private and(depth: number): Node {
    const nodes = [this.not(depth)];
    while (this.isKeyword(this.peek(), 'AND')) {
      this.next();
      nodes.push(this.not(depth));
    }
    return nodes.length === 1 ? (nodes[0] as Node) : { op: 'and', nodes };
  }

  private not(depth: number): Node {
    if (depth > MAX_DEPTH) fail('질의가 너무 깊다', this.peek() ?? this.endPosition, `깊이 상한 ${MAX_DEPTH}`);
    if (this.isKeyword(this.peek(), 'NOT')) {
      this.next();
      return { op: 'not', node: this.not(depth + 1) };
    }
    return this.primary(depth);
  }

  private primary(depth: number): Node {
    const token = this.next();
    if (token.kind === 'lparen') {
      const node = this.or(depth + 1);
      const close = this.next();
      if (close.kind !== 'rparen') fail('괄호가 닫히지 않았다', close, "')'가 와야 한다", close.text);
      return node;
    }
    if (token.kind !== 'term') fail('필드 이름이 와야 한다', token, '필드 이름이 와야 한다', token.text);
    if (token.text === '_exists_') {
      const colon = this.next();
      if (colon.kind !== 'colon') fail("_exists_ 뒤에는 ':'가 와야 한다", colon, "':'가 와야 한다", colon.text);
      return { op: 'exists', field: this.field(this.next()) };
    }
    const field = this.field(token);
    const operator = this.next();
    if (this.isKeyword(operator, 'IN')) return this.inList(field);
    if (operator.kind === 'colon') return this.colon(field);
    if (operator.kind !== 'op') {
      fail('연산자가 없다', operator, '=, !=, <, <=, >, >=, :, IN 중 하나가 와야 한다', operator.text);
    }
    const value = this.next();
    const lit = literal(field, value);
    switch (operator.text) {
      case '=':
        return { op: 'eq', field, value: lit };
      case '!=':
        return { op: 'ne', field, value: lit };
      case '<':
        return { op: 'lt', field, value: lit };
      case '<=':
        return { op: 'lte', field, value: lit };
      case '>':
        return { op: 'gt', field, value: lit };
      case '>=':
        return { op: 'gte', field, value: lit };
      default:
        return fail('연산자를 읽을 수 없다', operator, '모르는 연산자', operator.text);
    }
  }

  private field(token: Token): string {
    if (token.kind !== 'term') fail('필드 이름이 와야 한다', token, '필드 이름이 와야 한다', token.text);
    const name = resolveFieldName(token.text);
    if (name === null) {
      throw unknownField(token.text, {
        reason: '스키마에 없는 필드다',
        line: token.line,
        column: token.column,
        field: token.text,
        snippet: token.text.slice(0, 256),
      });
    }
    return name;
  }

  private inList(field: string): Node {
    const open = this.next();
    if (open.kind !== 'lparen') fail("IN 뒤에는 '('가 와야 한다", open, "'('가 와야 한다", open.text);
    const values = [literal(field, this.next())];
    for (;;) {
      const separator = this.next();
      if (separator.kind === 'rparen') break;
      if (separator.kind !== 'comma') fail("값 사이에는 ','가 와야 한다", separator, "',' 또는 ')'", separator.text);
      values.push(literal(field, this.next()));
    }
    return { op: 'in', field, values };
  }

  private colon(field: string): Node {
    const value = this.next();
    if (value.kind === 'quoted') return { op: 'eq', field, value: literal(field, value) };
    if (value.kind !== 'term') fail('값이 와야 한다', value, '값이 와야 한다 (범위 표기는 목이 받지 않는다)', value.text);
    const text = value.text;
    if (text === '*') return { op: 'exists', field };
    const lead = text.startsWith('*');
    const trail = text.endsWith('*') && text.length > 1;
    const inner = text.slice(lead ? 1 : 0, trail ? -1 : undefined);
    if (inner.includes('*') || (lead && !trail)) {
      // 접미어·중간 와일드카드는 H1이 거절한다(§1.3). 목도 같게 한다.
      fail('접미어·중간 와일드카드는 쓸 수 없다', value, '접두어(abc*)나 포함(*abc*)만 쓴다', text);
    }
    if (lead && trail) return { op: 'contains', field, value: inner, case_sensitive: false };
    if (trail) return { op: 'starts_with', field, value: inner, case_sensitive: false };
    return { op: 'eq', field, value: literal(field, value) };
  }
}

/**
 * DSL 문자열을 IR 필터 노드로 바꾼다.
 *
 * @returns 조건이 없으면 `null` (빈 문자열은 "조건 없음"이다 — data-query.yaml).
 * @throws HttpProblem `dsl-parse-error`(줄·열 담음) 또는 `unknown-field`
 */
export function parseMockDsl(dsl: string): Record<string, unknown> | null {
  if (dsl.length > MAX_DSL_LENGTH) {
    fail(`DSL이 상한(${MAX_DSL_LENGTH}자)을 넘었다`, { line: 1, column: MAX_DSL_LENGTH }, '길이 상한 초과');
  }
  const tokens = tokenize(dsl);
  if (tokens.length === 0) return null;
  const lines = dsl.split('\n');
  const end = { line: lines.length, column: (lines.at(-1) ?? '').length + 1 };
  return new Parser(tokens, end).parse();
}
