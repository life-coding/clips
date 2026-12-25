/**
 * 검색창 자동완성의 순수 계산(J42, SS-R2 "필드명 → 연산자 → 값").
 *
 * - 커서 앞 글에서 "지금 치는 것"이 필드 이름인지(조건의 처음) 값인지(연산자 뒤)를 강조 조각(`highlightDsl`)으로 가린다 — 뜻을 정하는 것은
 *   서버 파서이고, 여기서는 후보를 무엇으로 보일지만 고른다.
 * - 고른 후보를 그 자리에 넣는다. 값은 DSL 따옴표 규칙(spec/dsl §4)대로 필요할 때만 감싼다.
 * - 맨 값(§11)을 `필드 = 값`으로 바꾼다(알약에서 필드 하나를 고를 때).
 */
import type { BareValue } from '@web/api-client';
import { highlightDsl, type DslSpan } from './dsl-syntax.ts';

export type CompletionContext =
  | {
      readonly kind: 'field';
      /** 바꿀 자리 [start, end) — 지금 치는 낱말. */
      readonly start: number;
      readonly end: number;
      readonly prefix: string;
    }
  | {
      readonly kind: 'value';
      readonly start: number;
      readonly end: number;
      readonly prefix: string;
      /** 좌변 필드(입력 그대로 — 별칭일 수 있다). */
      readonly field: string;
    };

/** 맨 낱말에 쓸 수 없는 글자(spec/dsl §4.1) — 이것이 든 값은 따옴표로 감싼다. 공백도. */
const NEEDS_QUOTE = /[\s()[\]{}:,=<>!"'\\~*?]/;
const KEYWORDS = new Set(['AND', 'OR', 'NOT', 'IN', 'TO']);

/**
 * 커서 자리의 자동완성 문맥.
 *
 * @param caret UTF-16 색인. 선택 영역이 있으면 호출자가 그 끝을 준다
 * @returns 후보를 보일 자리가 아니면(범위 괄호 안, 무늬, 연산자 바로 위 등) `null`
 */
export function completionContext(text: string, caret: number): CompletionContext | null {
  const spans = highlightDsl(text).filter((span) => span.kind !== 'space');
  // 커서가 낱말 끝(또는 안)에 있으면 그 낱말을 친다. 공백 뒤면 새 낱말을 시작한다.
  const current = spans.find((span) => span.start < caret && caret <= span.end);
  const before = (at: number): DslSpan | undefined => [...spans].reverse().find((span) => span.end <= at);
  const valueContext = (operatorEnd: number, start: number, end: number, prefix: string): CompletionContext | null => {
    const operator = before(operatorEnd);
    if (operator?.kind !== 'operator') return null;
    const field = before(operator.start);
    if (field?.kind !== 'field') return null;
    return { kind: 'value', start, end, prefix, field: text.slice(field.start, field.end) };
  };

  if (current === undefined) {
    const previous = before(caret);
    // 공백 뒤 새 자리: 연산자 바로 뒤면 값(빈 prefix — 상위 값), 그 밖에는 후보를 띄우지 않는다(아직 아무것도 치지 않았다).
    if (previous?.kind === 'operator') return valueContext(caret, caret, caret, '');
    return null;
  }
  const word = text.slice(current.start, caret);
  if (current.kind === 'string') {
    // 따옴표 글: 여는 따옴표 뒤가 prefix다(닫혔든 아니든 커서까지).
    return valueContext(current.start, current.start, current.end, word.slice(1).replace(/["']$/, ''));
  }
  if (current.kind === 'value' || current.kind === 'field') {
    const previous = before(current.start);
    if (previous?.kind === 'operator') return valueContext(current.start, current.start, current.end, word);
    if (KEYWORDS.has(word.toUpperCase())) return null;
    // 범위(`[a TO b]`)·`IN (…)` 안의 값 자리다 — 좌변 필드를 여기서 되짚지 않는다(후보를 띄우지 않는다).
    if (previous?.kind === 'keyword' && ['TO', 'IN'].includes(text.slice(previous.start, previous.end).toUpperCase())) return null;
    if (previous === undefined || previous.kind === 'keyword' || (previous.kind === 'punct' && text[previous.start] === '(')) {
      return { kind: 'field', start: current.start, end: current.end, prefix: word };
    }
  }
  return null;
}

/** 값 → DSL 글. 맨 낱말로 쓸 수 있으면 그대로, 아니면 따옴표로 감싸고 `\`·`"`를 이스케이프한다(§4.2). */
export function quoteValue(value: string): string {
  if (value.length > 0 && !NEEDS_QUOTE.test(value) && !KEYWORDS.has(value.toUpperCase())) return value;
  return `"${value.replace(/[\\"]/g, (ch) => `\\${ch}`)}"`;
}

/** 후보를 넣은 결과와 새 커서 자리. 필드는 `이름 = `까지 넣어 바로 값을 치게 한다(문법을 몰라도 — P5). */
export function applyCompletion(
  text: string,
  context: CompletionContext,
  insert: { readonly kind: 'field'; readonly name: string } | { readonly kind: 'value'; readonly value: string },
): { readonly text: string; readonly caret: number } {
  const piece = insert.kind === 'field' ? `${insert.name} = ` : `${quoteValue(insert.value)} `;
  const tail = text.slice(context.end).replace(/^ /, '');
  const next = text.slice(0, context.start) + piece + tail;
  return { text: next, caret: context.start + piece.length };
}

/**
 * 맨 값 하나를 `필드 = 값`으로 바꾼다. 따옴표 글은 원문 그대로 둔다(이스케이프를 다시 만들지 않는다).
 *
 * @returns 바꾼 글. 자리가 입력과 맞지 않으면(입력이 그새 바뀌었다) 그대로
 */
export function pinBareValue(text: string, bare: Pick<BareValue, 'line' | 'column' | 'length' | 'value'>, field: string): string {
  const lines = text.split('\n');
  let offset = 0;
  for (let i = 0; i < bare.line - 1 && i < lines.length; i++) offset += (lines[i] as string).length + 1;
  const start = offset + bare.column - 1;
  const source = text.slice(start, start + bare.length);
  const unquoted = source.length >= 2 && (source[0] === '"' || source[0] === "'") ? source.slice(1, -1) : source;
  if (start < 0 || unquoted.replace(/\\(.)/g, '$1') !== bare.value) return text;
  return `${text.slice(0, start)}${field} = ${source}${text.slice(start + bare.length)}`;
}

/** 계층 순서: 공통 모델이 먼저, 장비 고유 칸이 나중(문법을 몰라도 쓰는 필드부터 — P5). */
const TIER_RANK: Readonly<Record<string, number>> = { common: 0, category: 1, device: 2 };

/** 필드 후보를 고른다: 이름 접두어가 먼저, 그다음 이름·별칭 안에 든 것. 각 묶음 안은 계층 → 짧은 이름 → 이름 순. */
export function rankFields<T extends { readonly name: string; readonly aliases?: readonly string[]; readonly tier?: string }>(
  fields: readonly T[],
  prefix: string,
  limit: number,
): T[] {
  const needle = prefix.toLowerCase();
  if (needle.length === 0) return [];
  const starts: T[] = [];
  const contains: T[] = [];
  for (const field of fields) {
    const names = [field.name, ...(field.aliases ?? [])].map((name) => name.toLowerCase());
    if (names.some((name) => name.startsWith(needle))) starts.push(field);
    else if (names.some((name) => name.includes(needle))) contains.push(field);
  }
  const order = (a: T, b: T): number =>
    (TIER_RANK[a.tier ?? 'device'] ?? 2) - (TIER_RANK[b.tier ?? 'device'] ?? 2) || a.name.length - b.name.length || a.name.localeCompare(b.name);
  return [...starts.sort(order), ...contains.sort(order)].slice(0, limit);
}
