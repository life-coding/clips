/**
 * 검색 DSL v1 글자 강조(spec/dsl/README.md §9)와 오류 자리 되짚기.
 *
 * 강조는 **입력 중인 글**을 다룬다 — 틀린 글(닫히지 않은 따옴표 등)에서도 던지지 않고 끝까지 조각을 낸다. 뜻을 정하는 것은 서버
 * 파서다. 여기서는 §9 표의 종류(키워드·연산자·필드·문자열·무늬·범위 괄호)만 가린다. 조각의 글자를 이으면 입력과 같다.
 */

export type DslSpanKind = 'keyword' | 'operator' | 'field' | 'string' | 'pattern' | 'bracket' | 'value' | 'punct' | 'space';

export interface DslSpan {
  readonly kind: DslSpanKind;
  /** UTF-16 색인 [start, end). */
  readonly start: number;
  readonly end: number;
}

type RawKind = 'term' | 'quoted' | 'regex' | 'op' | 'punct' | 'space';

interface Raw {
  readonly kind: RawKind;
  readonly start: number;
  readonly end: number;
  readonly text: string;
}

/** 맨 낱말에 쓸 수 없는 글자(spec/dsl §4.1). */
const SPECIAL = '()[]{}:,=<>!"\'\\~';
const KEYWORDS = new Set(['AND', 'OR', 'NOT']);
const TEXT_OPS = new Set(['contains', 'starts_with', 'ends_with', 'wildcard', 'regex']);
const PATTERN_OPS = new Set(['wildcard', 'regex']);

function lex(text: string): Raw[] {
  const out: Raw[] = [];
  let at = 0;
  let afterTilde = false;
  const push = (kind: RawKind, start: number, end: number): void => {
    out.push({ kind, start, end, text: text.slice(start, end) });
  };
  while (at < text.length) {
    const start = at;
    const ch = text[at] as string;
    if (/\s/.test(ch)) {
      while (at < text.length && /\s/.test(text[at] as string)) at += 1;
      push('space', start, at);
      continue;
    }
    if (afterTilde && ch === '/') {
      // `/…/`: `\/`만 건너뛴다. 닫히지 않으면 줄 끝까지(입력 중).
      at += 1;
      while (at < text.length && text[at] !== '/' && text[at] !== '\n') at += text[at] === '\\' && text[at + 1] === '/' ? 2 : 1;
      if (text[at] === '/') at += 1;
      push('regex', start, at);
      afterTilde = false;
      continue;
    }
    afterTilde = false;
    if (ch === '"' || ch === "'") {
      at += 1;
      while (at < text.length && text[at] !== ch && text[at] !== '\n') at += text[at] === '\\' ? 2 : 1;
      at = Math.min(text.length, text[at] === ch ? at + 1 : at);
      push('quoted', start, at);
      continue;
    }
    if (ch === '=' || ch === '!' || ch === '<' || ch === '>') {
      const two = text.slice(at, at + 2);
      at += two === '!=' || two === '<=' || two === '>=' ? 2 : 1;
      push('op', start, at);
      continue;
    }
    if (SPECIAL.includes(ch)) {
      at += 1;
      push('punct', start, at);
      if (ch === '~') afterTilde = true;
      continue;
    }
    while (at < text.length && !/\s/.test(text[at] as string) && !SPECIAL.includes(text[at] as string)) at += 1;
    push('term', start, at);
  }
  return out;
}

type Expect = 'field' | 'operator' | 'value' | 'colon-value' | 'pattern' | 'exists-colon' | 'exists-field' | 'in-list' | 'range';

/**
 * 입력을 강조 조각으로 나눈다(§9).
 *
 * | 종류 | 토큰 |
 * |---|---|
 * | keyword | `AND` `OR` `NOT` `IN` `TO`(범위 안), `_exists_` |
 * | operator | `=` `!=` `<` `<=` `>` `>=` `:` `~`, `contains`·`starts_with`·`ends_with`·`wildcard`·`regex` |
 * | field | 연산자 앞 낱말, `_exists_ :` 뒤 낱말 |
 * | string | 따옴표 글 |
 * | pattern | `:` 뒤 `*`·`?` 든 낱말, `wildcard`·`regex` 우변, `/…/` |
 * | bracket | 범위의 `[` `]` `{` `}` |
 *
 * 값 자리의 키워드(`action = AND`)는 값이다(§1).
 */
export function highlightDsl(text: string): DslSpan[] {
  const raws = lex(text);
  const spans: DslSpan[] = [];
  let expect: Expect = 'field';
  const emit = (raw: Raw, kind: DslSpanKind): void => {
    spans.push({ kind, start: raw.start, end: raw.end });
  };
  const nextSolid = (from: number): Raw | undefined => raws.slice(from + 1).find((raw) => raw.kind !== 'space');
  raws.forEach((raw, index) => {
    if (raw.kind === 'space') {
      emit(raw, 'space');
      return;
    }
    const upper = raw.text.toUpperCase();
    const lower = raw.text.toLowerCase();
    switch (expect) {
      case 'field': {
        if (raw.kind === 'term' && KEYWORDS.has(upper)) return emit(raw, 'keyword');
        if (raw.kind === 'term' && raw.text === '_exists_') {
          expect = 'exists-colon';
          return emit(raw, 'keyword');
        }
        if (raw.kind === 'term') {
          // 다음 토큰이 연산자일 때만 필드로 칠한다 — 아직 연산자를 치지 않은 낱말도 필드로 보이게 하면 흐름이 끊긴다.
          const next = nextSolid(index);
          const isOperator =
            next === undefined ||
            next.kind === 'op' ||
            next.text === ':' ||
            next.text === '~' ||
            (next.kind === 'term' && (TEXT_OPS.has(next.text.toLowerCase()) || next.text.toUpperCase() === 'IN'));
          expect = 'operator';
          return emit(raw, isOperator ? 'field' : 'value');
        }
        return emit(raw, raw.kind === 'quoted' ? 'string' : 'punct');
      }
      case 'operator': {
        if (raw.kind === 'op') {
          expect = 'value';
          return emit(raw, 'operator');
        }
        if (raw.text === ':') {
          expect = 'colon-value';
          return emit(raw, 'operator');
        }
        if (raw.text === '~') {
          expect = 'pattern';
          return emit(raw, 'operator');
        }
        if (raw.kind === 'term' && upper === 'IN') {
          expect = 'in-list';
          return emit(raw, 'keyword');
        }
        if (raw.kind === 'term' && TEXT_OPS.has(lower)) {
          expect = PATTERN_OPS.has(lower) ? 'pattern' : 'value';
          return emit(raw, 'operator');
        }
        // 맨 값(§11, J42) 뒤의 묶음 키워드: `alice AND …`의 AND는 키워드다.
        if (raw.kind === 'term' && KEYWORDS.has(upper)) {
          expect = 'field';
          return emit(raw, 'keyword');
        }
        expect = 'field';
        return emit(raw, raw.kind === 'quoted' ? 'string' : 'value');
      }
      case 'value':
        expect = 'field';
        return emit(raw, raw.kind === 'quoted' ? 'string' : raw.kind === 'term' ? 'value' : 'punct');
      case 'colon-value':
        if (raw.text === '[' || raw.text === '{') {
          expect = 'range';
          return emit(raw, 'bracket');
        }
        expect = 'field';
        if (raw.kind === 'quoted') return emit(raw, 'string');
        if (raw.kind === 'term') return emit(raw, /[*?]/.test(raw.text) ? 'pattern' : 'value');
        return emit(raw, 'punct');
      case 'pattern':
        expect = 'field';
        return emit(raw, raw.kind === 'term' || raw.kind === 'quoted' || raw.kind === 'regex' ? 'pattern' : 'punct');
      case 'exists-colon':
        expect = raw.text === ':' ? 'exists-field' : 'field';
        return emit(raw, raw.text === ':' ? 'operator' : 'punct');
      case 'exists-field':
        expect = 'field';
        return emit(raw, raw.kind === 'term' ? 'field' : 'punct');
      case 'in-list':
        if (raw.text === ')') expect = 'field';
        return emit(raw, raw.kind === 'quoted' ? 'string' : raw.kind === 'term' ? 'value' : 'punct');
      case 'range':
        if (raw.text === ']' || raw.text === '}') {
          expect = 'field';
          return emit(raw, 'bracket');
        }
        if (raw.kind === 'term' && upper === 'TO') return emit(raw, 'keyword');
        return emit(raw, raw.kind === 'quoted' ? 'string' : raw.kind === 'term' ? 'value' : 'punct');
    }
  });
  return spans;
}

/**
 * 서버가 준 오류 자리(`line`·`column`, column = UTF-16 코드 단위)를 **보낸 DSL**의 색인으로 바꾸고, 그것이 사용자 입력 안이면
 * 입력의 색인을 돌려준다. 보낸 DSL = `combineDsl` — 사용자 입력이 있으면 `(입력) AND 범위·칩`이라 한 글자 밀린다.
 *
 * @returns 입력 안의 UTF-16 색인(입력 길이와 같으면 "끝 바로 뒤"). 입력 밖(칩·범위 조각)이면 `null`
 */
export function userErrorOffset(sent: string, userDsl: string, line: number | undefined, column: number | undefined): number | null {
  if (column === undefined || userDsl.trim().length === 0) return null;
  const lines = sent.split('\n');
  const row = (line ?? 1) - 1;
  if (row < 0 || row >= lines.length) return null;
  let offset = column - 1;
  for (let i = 0; i < row; i += 1) offset += (lines[i] as string).length + 1;
  if (!sent.startsWith(`(${userDsl})`)) return null;
  const inUser = offset - 1;
  return inUser >= 0 && inUser <= userDsl.length ? inUser : null;
}
