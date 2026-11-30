/**
 * 목 전용 최소 DSL 파서.
 *
 * **진짜 DSL 문법은 H1이 정한다** (data-query.yaml `SearchRequestDsl`: "DSL 문법은 H1이
 * 정한다. F4 범위 밖"). 그래서 여기서 하는 일은 문법을 정하는 것이 아니라,
 * 콘솔이 `urn:problem:data.query.dsl-parse-error`의 **열 번호 표시를 실제로 할 수 있게**
 * 오류를 명세 모양으로 만들어 주는 것이다.
 *
 * TODO(J1): H1이 DSL 문법을 확정하면 이 파서를 버리고 server에 맡긴다.
 *
 * 목이 받는 모양: `<필드> <연산> <값>` 을 `AND`/`OR`로 이은 것.
 * 연산은 `=`, `!=`, `>`, `>=`, `<`, `<=`, `~`(부분 일치).
 */
import { KNOWN_FIELDS } from './log-store.ts';
import { dslParseError, type ProblemItem } from './problems.ts';

/** DSL 길이 상한. data-query.yaml의 `dsl.maxLength`와 같다. */
export const MAX_DSL_LENGTH = 8192;

const OPERATORS = ['>=', '<=', '!=', '=', '>', '<', '~'] as const;
type Operator = (typeof OPERATORS)[number];

const OPERATOR_TO_IR: Record<Operator, string> = {
  '=': 'eq',
  '!=': 'ne',
  '>': 'range_from_exclusive',
  '>=': 'range_from',
  '<': 'range_to',
  '<=': 'range_to_inclusive',
  '~': 'contains',
};

interface Token {
  readonly text: string;
  /** 1부터 세는 열 번호. common.yaml `ProblemItem.column`이 1-base다. */
  readonly column: number;
}

function tokenize(dsl: string): readonly Token[] {
  const tokens: Token[] = [];
  const pattern = /"([^"]*)"|(\S+)/g;
  let match: RegExpExecArray | null;
  while ((match = pattern.exec(dsl)) !== null) {
    const text = match[1] ?? match[2] ?? '';
    tokens.push({ text, column: match.index + 1 });
  }
  return tokens;
}

function splitClause(token: Token): { field: string; op: Operator; value: string } | null {
  for (const op of OPERATORS) {
    const at = token.text.indexOf(op);
    if (at > 0) {
      return {
        field: token.text.slice(0, at),
        op,
        value: token.text.slice(at + op.length),
      };
    }
  }
  return null;
}

/** `field = value` 세 토큰 또는 `field=value` 한 토큰을 모두 받는다. */
function readClause(
  tokens: readonly Token[],
  at: number,
): { node: Record<string, unknown>; next: number } {
  const first = tokens[at];
  if (!first) {
    throw dslParseError('조건이 끝나지 않았다', [
      { reason: '조건이 와야 한다', column: Math.max(1, at) },
    ]);
  }

  const joined = splitClause(first);
  let field: string;
  let op: Operator;
  let value: string;
  let next: number;

  if (joined && joined.value.length > 0) {
    ({ field, op, value } = joined);
    next = at + 1;
  } else {
    const opToken = tokens[at + 1];  // gitleaks:allow — 토큰 배열 접근이다. 비밀값이 아니다
    const valueToken = tokens[at + 2];  // gitleaks:allow — 토큰 배열 접근이다. 비밀값이 아니다
    const candidate = OPERATORS.find((o) => o === opToken?.text);
    if (!opToken || candidate === undefined) {
      throw dslParseError('연산자가 없다', [
        {
          reason: `연산자(${OPERATORS.join(' ')}) 중 하나가 와야 한다`,
          column: (opToken ?? first).column,
          snippet: (opToken ?? first).text,
        },
      ]);
    }
    if (!valueToken) {
      throw dslParseError('값이 없다', [
        { reason: '값이 와야 한다', column: opToken.column + opToken.text.length },
      ]);
    }
    field = joined?.field ?? first.text;
    op = candidate;
    value = valueToken.text;
    next = at + 3;
  }

  if (!KNOWN_FIELDS.has(field)) {
    throw dslParseError(`모르는 필드 이름이다: ${field}`, [
      { reason: '목이 아는 필드가 아니다', column: first.column, field, snippet: field },
    ]);
  }

  const node = toIrNode(field, op, value, first);
  return { node, next };
}

function literal(value: string): Record<string, unknown> {
  // 따옴표 없는 정수는 int64로 본다. 그 밖은 string이다.
  // 목이 비교할 때는 문자열로 맞추므로 타입이 결과를 바꾸지 않는다.
  return /^-?\d+$/.test(value)
    ? { type: 'int64', value: Number(value) }
    : { type: 'string', value };
}

function toIrNode(
  field: string,
  op: Operator,
  value: string,
  token: Token,
): Record<string, unknown> {
  const irOp = OPERATOR_TO_IR[op];
  switch (irOp) {
    case 'eq':
    case 'ne':
      return { op: irOp, field, value: literal(value) };
    case 'contains':
      return { op: 'contains', field, value, case_sensitive: false };
    case 'range_from':
      return { op: 'range', field, from: literal(value) };
    case 'range_to':
      return { op: 'range', field, to: literal(value) };
    case 'range_from_exclusive':
      // IR의 range는 [from, to)다. 배타적 하한을 그대로 표현할 수 없다.
      return { op: 'range', field, from: literal(String(Number(value) + 1)) };
    case 'range_to_inclusive':
      return { op: 'range', field, to: literal(String(Number(value) + 1)) };
    default:
      throw dslParseError(`목이 지원하지 않는 연산자다: ${op}`, [
        { reason: '지원하지 않는 연산자', column: token.column, snippet: op },
      ]);
  }
}

/**
 * DSL 문자열을 IR 필터 노드로 바꾼다.
 *
 * @returns 조건이 없으면 `null` (빈 문자열은 "조건 없음"이다 — data-query.yaml).
 * @throws HttpProblem `dsl-parse-error`. `errors[].column`에 1-base 열 번호가 담긴다.
 */
export function parseMockDsl(dsl: string): Record<string, unknown> | null {
  if (dsl.length > MAX_DSL_LENGTH) {
    throw dslParseError(`DSL이 상한(${MAX_DSL_LENGTH}자)을 넘었다`, [
      { reason: '길이 상한 초과', column: MAX_DSL_LENGTH },
    ]);
  }
  const tokens = tokenize(dsl.trim());
  if (tokens.length === 0) return null;

  const nodes: Record<string, unknown>[] = [];
  const joiners: ('and' | 'or')[] = [];
  let at = 0;

  for (;;) {
    const clause = readClause(tokens, at);
    nodes.push(clause.node);
    at = clause.next;
    const joinToken = tokens[at];  // gitleaks:allow — 토큰 배열 접근이다. 비밀값이 아니다
    if (!joinToken) break;
    const joiner = joinToken.text.toUpperCase();
    if (joiner !== 'AND' && joiner !== 'OR') {
      const items: ProblemItem[] = [
        {
          reason: 'AND 또는 OR가 와야 한다',
          column: joinToken.column,
          snippet: joinToken.text,
        },
      ];
      throw dslParseError('조건을 잇는 말이 아니다', items);
    }
    joiners.push(joiner === 'AND' ? 'and' : 'or');
    at += 1;
    if (!tokens[at]) {
      throw dslParseError(`${joiner} 뒤에 조건이 없다`, [
        {
          reason: '조건이 와야 한다',
          column: joinToken.column + joinToken.text.length,
          snippet: dsl.trim(),
        },
      ]);
    }
  }

  if (nodes.length === 1) return nodes[0] ?? null;
  // 목은 AND/OR 우선순위를 섞지 않는다. 섞여 있으면 전부 AND로 묶지 않고 거절한다.
  const unique = new Set(joiners);
  if (unique.size > 1) {
    throw dslParseError('AND와 OR를 섞으려면 괄호가 필요하다', [
      { reason: '목 DSL은 괄호를 지원하지 않는다', column: 1, snippet: dsl.trim() },
    ]);
  }
  return { op: joiners[0] ?? 'and', nodes };
}
