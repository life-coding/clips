/**
 * 목 DSL 파서 — 검색 DSL v1(spec/dsl/README.md, S17).
 *
 * 진짜 파서는 server(`DslParser`, H)다. 목은 콘솔이 보내는 글을 같은 뜻의 IR로 바꾸고, 오류를 명세 모양
 * (`errors[]`의 `line`·`column` — column은 줄 안의 UTF-16 코드 단위, §6)으로 돌려준다.
 *
 * 받는 것(spec/dsl §1):
 * ```
 * predicate   := field cmp value | field "IN" "(" value ("," value)* ")"
 *              | field ":" ( range | value | shorthand ) | field textop text | field "~" regex_lit
 *              | "_exists_" ":" field
 * textop      := contains | starts_with | ends_with | wildcard | regex   (대소문자 무시)
 * range       := ( "[" | "{" ) bound "TO" bound ( "]" | "}" )
 * ```
 * `:` 뒤 맨 낱말은 §3.1 분류표대로 `exists`·`starts_with`·`contains`·`ends_with`·`wildcard`·`eq`가 된다. DSL이 만드는 문자열 노드는
 * 모두 `case_sensitive: false`다. 무늬 문법·상한은 IR 검사기와 같은 규칙(`text-pattern.ts`)으로 먼저 보고, 오류 열은 DSL 글 안의
 * 그 글자다(따옴표 글은 이스케이프를 푼 글자를 원래 자리로 되짚는다).
 */
import { FIELDS_BY_NAME, resolveFieldName } from './catalog.ts';
import { dslParseError, HttpProblem, unknownField, type ProblemItem } from './problems.ts';
import { bareRule, classifyBareValue, cidrBounds, MAX_BARE_VALUE_LENGTH, type BareShape } from './bare-values.ts';
import { buildPattern, MAX_LENGTH, MAX_PATTERN_NODES, PatternFault, patternLength, type PatternOp } from './text-pattern.ts';

/** DSL 길이 상한. data-query.yaml의 `dsl.maxLength`와 같다. */
export const MAX_DSL_LENGTH = 8192;
/** 필터 깊이 상한 (H1 결정 I6: 32단). 재귀 하강이 스택을 다 쓰지 않게 한다. */
const MAX_DEPTH = 32;
/** `IN` 값 상한(spec/dsl §5). */
const MAX_IN_VALUES = 4096;
/** `contains`·`starts_with`·`ends_with` 값 길이 상한(IR `Match.value`). */
const MAX_MATCH_LENGTH = 1024;

type TokenKind =
  | 'term'
  | 'quoted'
  | 'regex'
  | 'lparen'
  | 'rparen'
  | 'lbracket'
  | 'rbracket'
  | 'lbrace'
  | 'rbrace'
  | 'comma'
  | 'op'
  | 'colon'
  | 'tilde';

interface Position {
  /** 1부터 세는 줄·열. 열은 UTF-16 코드 단위(common.yaml `ProblemItem.column`, spec/dsl §6). */
  readonly line: number;
  readonly column: number;
}

interface Token extends Position {
  readonly kind: TokenKind;
  /** 값 글(따옴표·이스케이프를 푼 것). */
  readonly text: string;
  /** `text`의 코드 포인트마다 DSL 글의 열 — 무늬 오류를 DSL 열로 옮긴다. */
  readonly columns: readonly number[];
  /** 값 글 마지막 글자 바로 뒤의 열(따옴표·`/…/`는 닫는 글자). */
  readonly end: number;
}

/** 맨 낱말에 쓸 수 없는 글자(spec/dsl §4.1). 공백은 따로 본다. */
const SPECIAL = '()[]{}:,=<>!"\'\\~';
const PUNCT: Readonly<Record<string, TokenKind>> = {
  '(': 'lparen',
  ')': 'rparen',
  '[': 'lbracket',
  ']': 'rbracket',
  '{': 'lbrace',
  '}': 'rbrace',
  ',': 'comma',
  ':': 'colon',
  '~': 'tilde',
};
const TEXT_OPS = new Set(['contains', 'starts_with', 'ends_with', 'wildcard', 'regex']);
/** 부분 일치·무늬를 쓸 수 있는 타입(IR 4.5 — 문자열 필드). */
const TEXT_TYPES = new Set(['string', 'string[]', 'country']);

function item(at: Position, reason: string, snippet?: string): ProblemItem {
  const out: ProblemItem = { reason, line: at.line, column: at.column };
  // 발췌는 입력에서 온다 — 제어문자를 빼고 256자로 자른다(spec/dsl §6).
  if (snippet !== undefined) out.snippet = snippet.replace(/\p{Cc}/gu, '').slice(0, 256);
  return out;
}

function fail(detail: string, at: Position, reason: string, snippet?: string): never {
  throw dslParseError(detail, [item(at, reason, snippet)]);
}

function typeMismatch(detail: string, at: Position, reason: string, snippet?: string): never {
  throw new HttpProblem(400, 'urn:problem:data.query.field-type-mismatch', '필드 타입과 맞지 않는다', detail, [
    item(at, reason, snippet),
  ]);
}

function tooComplex(detail: string, at: Position, reason: string, snippet?: string): never {
  throw new HttpProblem(400, 'urn:problem:data.query.query-too-complex', '질의가 너무 복잡하다', detail, [
    item(at, reason, snippet),
  ]);
}

class Lexer {
  private at = 0;
  private line = 1;
  private lineStart = 0;
  readonly tokens: Token[] = [];

  constructor(private readonly dsl: string) {}

  private here(): Position {
    return { line: this.line, column: this.at - this.lineStart + 1 };
  }

  private columnOf(index: number): number {
    return index - this.lineStart + 1;
  }

  /** 공백을 건너뛴다. 줄바꿈이면 줄 번호를 올린다. */
  private skipSpace(): void {
    while (this.at < this.dsl.length) {
      const ch = this.dsl[this.at] as string;
      if (ch === '\n') {
        this.at += 1;
        this.line += 1;
        this.lineStart = this.at;
      } else if (/\s/.test(ch)) {
        this.at += 1;
      } else {
        return;
      }
    }
  }

  /** `index`의 코드 포인트 하나(UTF-16 1~2 단위). */
  private codePointAt(index: number): string {
    return String.fromCodePoint(this.dsl.codePointAt(index) as number);
  }

  run(): Token[] {
    for (;;) {
      this.skipSpace();
      if (this.at >= this.dsl.length) return this.tokens;
      const position = this.here();
      const ch = this.dsl[this.at] as string;
      const punct = PUNCT[ch];
      if (punct !== undefined) {
        this.push(punct, ch, position);
        this.at += 1;
        if (punct === 'tilde') this.regex(position);
        continue;
      }
      if (ch === '=' || ch === '!' || ch === '<' || ch === '>') {
        const two = this.dsl.slice(this.at, this.at + 2);
        const op = two === '!=' || two === '<=' || two === '>=' ? two : ch;
        if (op === '!') fail('연산자를 읽을 수 없다', position, "'!' 뒤에는 '='가 와야 한다", '!');
        this.push('op', op, position);
        this.at += op.length;
        continue;
      }
      if (ch === '"' || ch === "'") {
        this.quoted(ch, position);
        continue;
      }
      if (ch === '\\') fail('역슬래시는 따옴표 안에서만 쓴다', position, '역슬래시는 따옴표 안에서만 쓴다', '\\');
      this.term(position);
    }
  }

  private push(kind: TokenKind, text: string, position: Position, columns: readonly number[] = [], end = position.column): void {
    this.tokens.push({ kind, text, ...position, columns, end });
  }

  private term(position: Position): void {
    let text = '';
    const columns: number[] = [];
    while (this.at < this.dsl.length) {
      const ch = this.dsl[this.at] as string;
      if (/\s/.test(ch) || SPECIAL.includes(ch)) break;
      const cp = this.codePointAt(this.at);
      columns.push(this.columnOf(this.at));
      text += cp;
      this.at += cp.length;
    }
    this.push('term', text, position, columns, this.columnOf(this.at));
  }

  /** 따옴표 글(§4.2): `\` 다음 한 글자를 그대로. 푼 글자의 열은 원래 자리(이스케이프면 `\`의 열). */
  private quoted(quote: string, position: Position): void {
    let text = '';
    const columns: number[] = [];
    this.at += 1;
    for (;;) {
      if (this.at >= this.dsl.length) fail('따옴표가 닫히지 않았다', position, '따옴표가 닫히지 않았다', quote);
      const ch = this.dsl[this.at] as string;
      if (ch === quote) break;
      if (ch === '\n') fail('따옴표 안에 줄바꿈을 넣지 않는다', position, '따옴표 안에 줄바꿈을 넣지 않는다', quote);
      const from = this.at;
      if (ch === '\\') {
        this.at += 1;
        if (this.at >= this.dsl.length) fail('따옴표가 닫히지 않았다', position, '따옴표가 닫히지 않았다', quote);
        if (this.dsl[this.at] === '\n') fail('따옴표 안에 줄바꿈을 넣지 않는다', position, '따옴표 안에 줄바꿈을 넣지 않는다', quote);
      }
      const cp = this.codePointAt(this.at);
      columns.push(this.columnOf(from));
      text += cp;
      this.at += cp.length;
    }
    const end = this.columnOf(this.at);
    this.at += 1;
    this.push('quoted', text, position, columns, end);
  }

  /** `~` 뒤의 정규식 글(§4.3). 역슬래시를 풀지 않는다 — `\/`만 `/` 하나(열은 `\`). */
  private regex(tilde: Position): void {
    while (this.at < this.dsl.length && this.dsl[this.at] !== '\n' && /\s/.test(this.dsl[this.at] as string)) this.at += 1;
    const position = this.here();
    if (this.dsl[this.at] !== '/') {
      fail("'~' 뒤에는 /…/ 정규식 글이 와야 한다", this.at < this.dsl.length ? position : tilde, "'~' 뒤에 '/'가 없다", '~');
    }
    let text = '';
    const columns: number[] = [];
    this.at += 1;
    for (;;) {
      if (this.at >= this.dsl.length) fail('정규식 글이 닫히지 않았다', position, '정규식 글이 닫히지 않았다', '/');
      const ch = this.dsl[this.at] as string;
      if (ch === '/') break;
      if (ch === '\n') fail('정규식 글 안에 줄바꿈을 넣지 않는다', position, '정규식 글이 닫히지 않았다', '/');
      if (ch === '\\' && this.dsl[this.at + 1] === '/') {
        columns.push(this.columnOf(this.at));
        text += '/';
        this.at += 2;
        continue;
      }
      const cp = this.codePointAt(this.at);
      columns.push(this.columnOf(this.at));
      text += cp;
      this.at += cp.length;
    }
    const end = this.columnOf(this.at);
    this.at += 1;
    this.push('regex', text, position, columns, end);
  }
}

type Node = Record<string, unknown>;

/** 필드 타입 하나로 값을 읽는다. 맞지 않으면 `null`. */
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

/** 좌변 필드의 선언 타입으로 값을 읽는다 — `types` 순서로 처음 맞는 것(spec/dsl §2). */
function literal(field: string, token: Token): Node {
  if (token.kind !== 'term' && token.kind !== 'quoted') fail('값이 와야 한다', token, '값이 와야 한다', token.text);
  const types = FIELDS_BY_NAME.get(field)?.types ?? ['string'];
  for (const type of types) {
    const value = literalAs(type, token.text);
    if (value !== null) return value;
  }
  return typeMismatch(`${field}에 맞지 않는 값이다`, token, `${field}은(는) ${types.join('·')} 필드다`, token.text);
}

/** 맨 값 하나의 해석(data-query.yaml `BareValue`, spec/dsl §11.5). */
export interface MockBareValue {
  readonly value: string;
  readonly shape: Exclude<BareShape, 'number'>;
  readonly line: number;
  readonly column: number;
  readonly length: number;
  readonly fields: readonly string[];
}

/** 연산자 자리를 여는 토큰인가(§11.1) — 아니면 앞 낱말은 맨 값이다. */
function startsOperator(token: Token | undefined): boolean {
  if (token === undefined) return false;
  if (token.kind === 'op' || token.kind === 'colon' || token.kind === 'tilde') return true;
  return token.kind === 'term' && (token.text.toUpperCase() === 'IN' || TEXT_OPS.has(token.text.toLowerCase()));
}

class Parser {
  private at = 0;
  private patterns = 0;
  readonly bareValues: MockBareValue[] = [];

  constructor(
    private readonly tokens: readonly Token[],
    private readonly endPosition: Position,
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
    if (depth > MAX_DEPTH) tooComplex('질의가 너무 깊다', this.peek() ?? this.endPosition, `깊이 상한 ${MAX_DEPTH}`);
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
      const close = this.peek();
      if (close?.kind !== 'rparen') fail('괄호가 닫히지 않았다', token, "')'가 와야 한다", '(');
      this.next();
      return node;
    }
    if (this.isBare(token)) return this.bare(token);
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
    if (operator.kind === 'tilde') return this.pattern(field, 'regex', operator, this.next());
    if (operator.kind === 'term' && TEXT_OPS.has(operator.text.toLowerCase())) {
      return this.textOp(field, operator.text.toLowerCase(), operator);
    }
    if (operator.kind !== 'op') {
      fail(
        '연산자가 없다',
        operator,
        '=, !=, <, <=, >, >=, :, ~, IN, contains, starts_with, ends_with, wildcard, regex 중 하나가 와야 한다',
        operator.text,
      );
    }
    const value = this.next();
    if (value.kind === 'term' && value.text === '*') {
      fail("'*'는 ':' 뒤에서만 와일드카드다", value, "존재는 'field : *', 글자 *는 따옴표로", '*');
    }
    const lit = literal(field, value);
    const op = { '=': 'eq', '!=': 'ne', '<': 'lt', '<=': 'lte', '>': 'gt', '>=': 'gte' }[operator.text];
    if (op === undefined) fail('연산자를 읽을 수 없다', operator, '모르는 연산자', operator.text);
    return { op, field, value: lit };
  }

  /** 따옴표 글이거나, 낱말 뒤에 연산자가 없다(§11.1). `_exists_`와 묶음 키워드는 아니다. */
  private isBare(token: Token): boolean {
    if (token.kind === 'quoted') return true;
    if (token.kind !== 'term' || token.text === '_exists_') return false;
    if (['AND', 'OR', 'NOT'].includes(token.text.toUpperCase())) return false;
    return !startsOperator(this.peek());
  }

  /** 맨 값 → 후보 필드의 or 묶음(§11.3). 지금 필드 목록에 없는 후보는 건너뛴다. */
  private bare(token: Token): Node {
    const value = token.text;
    if (token.kind === 'term' && (value.includes('*') || value.includes('?'))) {
      fail('필드 없는 값에는 무늬를 쓸 수 없다', token, "필드 없는 값에는 무늬(*, ?)를 쓸 수 없다. 'url : login*'처럼 필드를 적거나, 글자 그대로면 따옴표로 감싼다", value);
    }
    if (value.length === 0 || value.length > MAX_BARE_VALUE_LENGTH) {
      fail(`값 길이는 1~${MAX_BARE_VALUE_LENGTH}자다`, token, `필드 없는 값의 길이는 1~${MAX_BARE_VALUE_LENGTH}자다`, value);
    }
    const shape = classifyBareValue(value);
    const rule = bareRule(shape);
    if (shape === 'number' || rule.fields.length === 0) {
      fail(rule.reason ?? '필드를 적는다', token, rule.reason ?? '필드를 적는다', value);
    }
    const nodes: Node[] = [];
    const used: string[] = [];
    for (const candidate of rule.fields) {
      const name = resolveFieldName(candidate.field);
      if (name === null) continue;
      used.push(name);
      if (candidate.match === 'contains') {
        nodes.push({ op: 'contains', field: name, value, case_sensitive: false });
      } else if (candidate.match === 'cidr_range') {
        const [from, to] = cidrBounds(value);
        nodes.push({ op: 'range', field: name, from: { type: 'ip', value: from }, to: { type: 'ip', value: to }, include_to: true });
      } else {
        nodes.push({ op: 'eq', field: name, value: literal(name, token) });
      }
    }
    if (nodes.length === 0) fail('찾을 필드가 없다', token, `이 값(${rule.label})을 찾을 필드가 지금 필드 목록에 없다. 필드를 적는다`, value);
    // 따옴표 글의 end는 닫는 따옴표 자리, 낱말의 end는 마지막 글자 바로 뒤다.
    const length = token.kind === 'quoted' ? token.end - token.column + 1 : token.end - token.column;
    this.bareValues.push({ value, shape, line: token.line, column: token.column, length, fields: used });
    return nodes.length === 1 ? (nodes[0] as Node) : { op: 'or', nodes };
  }

  private field(token: Token): string {
    if (token.kind !== 'term') fail('필드 이름이 와야 한다', token, '필드 이름이 와야 한다', token.text);
    const name = resolveFieldName(token.text);
    if (name === null) {
      throw unknownField(token.text, { ...item(token, '스키마에 없는 필드다', token.text), field: token.text });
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
      const value = this.next();
      if (values.length >= MAX_IN_VALUES) fail(`IN 값이 ${MAX_IN_VALUES}개를 넘는다`, value, `IN 값 상한 ${MAX_IN_VALUES}`, value.text);
      values.push(literal(field, value));
    }
    return { op: 'in', field, values };
  }

  /** 문자열 연산은 문자열 필드에만(IR 4.5). */
  private requireText(field: string, at: Token): void {
    const types = FIELDS_BY_NAME.get(field)?.types ?? ['string'];
    if (!types.some((type) => TEXT_TYPES.has(type))) {
      typeMismatch(
        `${field}에는 부분 일치·무늬를 쓸 수 없다`,
        at,
        `${field}은(는) ${types.join('·')} 필드다. 부분 일치는 문자열 필드에만`,
        at.text,
      );
    }
  }

  private textValue(token: Token): Token {
    if (token.kind !== 'term' && token.kind !== 'quoted') fail('값이 와야 한다', token, '맨 낱말이나 따옴표 글이 와야 한다', token.text);
    return token;
  }

  private textOp(field: string, op: string, operator: Token): Node {
    this.requireText(field, operator);
    const value = this.textValue(this.next());
    if (op === 'wildcard' || op === 'regex') return this.pattern(field, op, operator, value);
    return this.match(field, op, value);
  }

  private match(field: string, op: string, value: Token): Node {
    if (value.text.length === 0 || value.text.length > MAX_MATCH_LENGTH) {
      fail(`값 길이는 1~${MAX_MATCH_LENGTH}자다`, value, `값 길이는 1~${MAX_MATCH_LENGTH}자다`, value.text);
    }
    return { op, field, value: value.text, case_sensitive: false };
  }

  /** 무늬 노드. 무늬 문법·상한을 IR 규칙으로 먼저 보고 오류 열을 DSL 글 안의 그 글자로(§6). */
  private pattern(field: string, op: PatternOp, operator: Token, value: Token): Node {
    this.requireText(field, operator);
    if (op === 'regex' && operator.kind === 'tilde' && value.kind !== 'regex') {
      fail("'~' 뒤에는 /…/ 정규식 글이 와야 한다", value, "'~' 뒤에 '/'가 없다", value.text);
    }
    const length = patternLength(value.text);
    if (length === 0 || length > MAX_LENGTH) {
      fail(`무늬 길이는 1~${MAX_LENGTH} 코드 포인트다`, value, `무늬 길이는 1~${MAX_LENGTH} 코드 포인트다`, value.text);
    }
    if (++this.patterns > MAX_PATTERN_NODES) {
      tooComplex(`무늬 노드가 ${MAX_PATTERN_NODES}개를 넘는다`, value, `질의 하나의 wildcard·regex는 ${MAX_PATTERN_NODES}개까지`, value.text);
    }
    try {
      buildPattern(op, value.text);
    } catch (e) {
      if (!(e instanceof PatternFault)) throw e;
      const index = e.atEnd ? length : e.position;
      const column = index < length ? (value.columns[index] as number) : value.end;
      const reason = index < length ? `무늬 ${index + 1}번째 글자: ${e.reason}` : `무늬 끝: ${e.reason}`;
      const at = { line: value.line, column };
      if (e.kind === 'invalid') {
        throw new HttpProblem(400, 'urn:problem:data.query.invalid-pattern', '무늬가 문법에 맞지 않는다', reason, [
          item(at, reason, value.text),
        ]);
      }
      tooComplex(reason, at, reason, value.text);
    }
    return { op, field, pattern: value.text, case_sensitive: false };
  }

  private colon(field: string): Node {
    const value = this.next();
    if (value.kind === 'lbracket' || value.kind === 'lbrace') return this.range(field, value);
    // 따옴표 값은 짧은 표기가 아니다 — 글자 그대로의 eq(§3.1).
    if (value.kind === 'quoted') return { op: 'eq', field, value: literal(field, value) };
    if (value.kind !== 'term') fail('값이 와야 한다', value, '값이 와야 한다', value.text);
    const text = value.text;
    if (!text.includes('*') && !text.includes('?')) return { op: 'eq', field, value: literal(field, value) };
    if (text === '*') return { op: 'exists', field };
    if (/^\*+$/.test(text)) {
      fail('와일드카드만으로는 조건이 아니다', value, `와일드카드만으로는 조건이 아니다. 존재는 '${field} : *'`, text);
    }
    // §3.1 분류표: `?`가 있거나 `*`가 앞뒤 말고 또 있으면 값 전체 무늬(wildcard).
    const lead = text.startsWith('*');
    const trail = text.endsWith('*');
    const core = text.slice(lead ? 1 : 0, trail ? -1 : undefined);
    if (text.includes('?') || core.includes('*') || core.length === 0) return this.pattern(field, 'wildcard', value, value);
    this.requireText(field, value);
    const shorthand: Token = { ...value, text: core };
    if (lead && trail) return this.match(field, 'contains', shorthand);
    if (trail) return this.match(field, 'starts_with', shorthand);
    return this.match(field, 'ends_with', shorthand);
  }

  /** `[a TO b]`(양 끝 포함)·`{a TO b}`(양 끝 제외), 한쪽 `*`는 열린 끝. */
  private range(field: string, open: Token): Node {
    const from = this.next();
    const to = this.isKeyword(this.next(), 'TO') ? this.next() : fail("범위에는 'TO'가 와야 한다", this.tokens[this.at - 1] ?? open, "'TO'가 와야 한다");
    const close = this.next();
    if (close.kind !== 'rbracket' && close.kind !== 'rbrace') fail('범위가 닫히지 않았다', open, "']' 또는 '}'가 와야 한다", open.text);
    const node: Node = { op: 'range', field };
    const isOpen = (token: Token): boolean => token.kind === 'term' && token.text === '*';
    if (!isOpen(from)) {
      node['from'] = literal(field, from);
      node['include_from'] = open.kind === 'lbracket';
    }
    if (!isOpen(to)) {
      node['to'] = literal(field, to);
      node['include_to'] = close.kind === 'rbracket';
    }
    if (isOpen(from) && isOpen(to)) fail('범위의 양 끝이 모두 *다', open, "존재는 'field : *'", open.text);
    return node;
  }
}

/**
 * DSL 문자열을 IR 필터 노드로 바꾼다.
 *
 * @returns 조건이 없으면 `null` (빈 문자열은 "조건 없음"이다 — data-query.yaml).
 * @throws HttpProblem `dsl-parse-error`·`unknown-field`·`field-type-mismatch`·`invalid-pattern`·`query-too-complex` (줄·열 담음)
 */
export function parseMockDsl(dsl: string): Record<string, unknown> | null {
  return parseMockDslDetailed(dsl).filter;
}

/** `parseMockDsl`과 같고 맨 값의 해석(`bare_values`)을 함께 돌려준다(J42). */
export function parseMockDslDetailed(dsl: string): { filter: Record<string, unknown> | null; bareValues: MockBareValue[] } {
  if (dsl.length > MAX_DSL_LENGTH) {
    fail(`DSL이 상한(${MAX_DSL_LENGTH}자)을 넘었다`, { line: 1, column: MAX_DSL_LENGTH }, '길이 상한 초과');
  }
  const tokens = new Lexer(dsl).run();
  if (tokens.length === 0) return { filter: null, bareValues: [] };
  const lines = dsl.split('\n');
  const end = { line: lines.length, column: (lines.at(-1) ?? '').length + 1 };
  const parser = new Parser(tokens, end);
  const filter = parser.parse();
  return { filter, bareValues: parser.bareValues };
}
