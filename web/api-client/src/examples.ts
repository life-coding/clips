/**
 * Q1~Q12 예제 질의 (docs/architecture.md §13.1).
 *
 * 본문은 `spec/ir/examples/`에서 생성한다 (`generated/ir-examples.ts`).
 * 화면에 IR을 손으로 다시 적지 않는다.
 */
import { IR_EXAMPLES, type IrExample, type IrExampleKind } from './generated/ir-examples.js';
import type { TimeRange } from './data-query.js';

export { IR_EXAMPLES };
export type { IrExample, IrExampleKind };

export function examplesOfKind(kind: IrExampleKind): readonly IrExample[] {
  return IR_EXAMPLES.filter((e) => e.kind === kind);
}

/** 예제의 시간 범위. 예제 IR은 절대 시각을 담고 있다 (common.yaml §3: v0는 절대 시각만). */
export function exampleTimeRange(example: IrExample): TimeRange | null {
  const range = example.ir['time_range'];
  if (typeof range !== 'object' || range === null) return null;
  const { from, to, field } = range as Partial<TimeRange>;
  if (typeof from !== 'string' || typeof to !== 'string') return null;
  return { from, to, field: field === 'recv_time' ? 'recv_time' : 'event_time' };
}

/**
 * 예제 IR의 시간 범위를 화면이 고른 범위로 바꾼다.
 *
 * 예제의 절대 시각은 2026-11-30 전후로 고정돼 있다. 목·실제 서버의 데이터가 다른
 * 구간에 있으면 결과가 비므로, 화면이 "현재 시간 범위 적용"을 고를 수 있게 한다.
 */
export function withTimeRange(
  ir: Readonly<Record<string, unknown>>,
  timeRange: TimeRange,
): Record<string, unknown> {
  return { ...ir, time_range: { ...timeRange } };
}

/**
 * 예제가 보는 기간의 길이(초).
 *
 * 예제 IR의 시간 범위는 **절대 시각**이고 `2026-11-30` 전후로 고정돼 있다 (v0는 절대 시각만
 * 받으므로 예제도 그래야 한다 — common.yaml §3). 그래서 지금 돌리면 데이터가 있는 구간을
 * 벗어나기 쉽다. 화면은 이 길이를 "지금부터 N 전까지"로 다시 풀어서 쓴다.
 *
 * @returns 기간(초). 시간 범위를 읽을 수 없으면 `null`.
 */
export function exampleSpanSeconds(example: IrExample): number | null {
  const range = exampleTimeRange(example);
  if (range === null) return null;
  const span = (Date.parse(range.to) - Date.parse(range.from)) / 1000;
  return Number.isFinite(span) && span > 0 ? span : null;
}

/**
 * 예제 IR에서 `page`를 뗀다.
 *
 * `q01-recent-logs-page2`의 커서는 "커서는 불투명 문자열이다"를 보여주는 **자리 표시**다.
 * 그 값으로 실제 서버를 부르면 `invalid-cursor`로 거절된다(맞는 동작이다). 그래서 예제를
 * 실을 때는 커서를 떼고 첫 페이지부터 읽고, 다음 페이지는 응답의 `next_cursor`로 간다.
 */
export function withoutCursor(
  ir: Readonly<Record<string, unknown>>,
): Record<string, unknown> {
  const { page: _page, ...rest } = ir;
  return rest;
}

/** 예제 IR에 커서를 붙인다. 검색 IR의 커서 자리는 `page.cursor`다 (spec/ir/query.schema.json). */
export function withCursor(
  ir: Readonly<Record<string, unknown>>,
  cursor: string,
): Record<string, unknown> {
  return { ...ir, page: { cursor } };
}
