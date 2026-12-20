import { describe, expect, it } from 'vitest';
import {
  IR_EXAMPLES,
  exampleSpanSeconds,
  exampleTimeRange,
  examplesOfKind,
  withCursor,
  withTimeRange,
  withoutCursor,
} from '../examples.js';

describe('예제 질의 (spec/ir/examples에서 생성)', () => {
  it('검색·통계 예제를 모두 싣는다', () => {
    expect(examplesOfKind('search').length).toBeGreaterThan(0);
    expect(examplesOfKind('stats').length).toBeGreaterThan(0);
    expect(IR_EXAMPLES.length).toBe(
      examplesOfKind('search').length + examplesOfKind('stats').length,
    );
  });

  it('모든 예제가 version과 time_range를 가진다 (IR 루트 required)', () => {
    for (const example of IR_EXAMPLES) {
      expect(example.ir['version']).toBe('v0');
      expect(exampleTimeRange(example)).not.toBeNull();
    }
  });

  it('Q1~Q12 식별자를 붙인다', () => {
    const ids = new Set(IR_EXAMPLES.map((e) => e.querySetId));
    expect(ids.has('Q1')).toBe(true);
    expect(ids.has('Q7')).toBe(true);
    expect(ids.has('Q12')).toBe(true);
  });

  it('시간 범위와 커서만 바꾸고 나머지는 그대로 둔다', () => {
    const base = IR_EXAMPLES.find((e) => e.id === 'q02-field-match');
    expect(base).toBeDefined();
    const replaced = withTimeRange(base!.ir, {
      field: 'recv_time',
      from: '2026-12-01T00:00:00Z',
      to: '2026-12-01T01:00:00Z',
    });
    expect(replaced['time_range']).toEqual({
      field: 'recv_time',
      from: '2026-12-01T00:00:00Z',
      to: '2026-12-01T01:00:00Z',
    });
    expect(replaced['filter']).toEqual(base!.ir['filter']);
    expect(withCursor(replaced, 'abc')['page']).toEqual({ cursor: 'abc' });
  });

  it('자리 표시 커서를 떼낸다 (q01-page2의 커서는 실제 커서가 아니다)', () => {
    const page2 = IR_EXAMPLES.find((e) => e.id === 'q01-recent-logs-page2');
    expect(page2?.ir['page']).toBeDefined();
    expect(withoutCursor(page2!.ir)['page']).toBeUndefined();
    // 나머지는 그대로다.
    expect(withoutCursor(page2!.ir)['sort']).toEqual(page2!.ir['sort']);
  });

  it('예제가 보는 기간의 길이를 알려준다 (화면이 지금 기준으로 다시 푼다)', () => {
    const spans = new Map(
      IR_EXAMPLES.map((example) => [example.id, exampleSpanSeconds(example)]),
    );
    // Q1은 1시간, Q3는 30일 (docs/architecture.md §13.1).
    expect(spans.get('q01-recent-logs')).toBe(3600);
    expect(spans.get('q03-ip-history')).toBe(30 * 86_400);
    // 모든 예제가 양수 기간을 가진다. from >= to면 서버가 거절한다.
    for (const [id, span] of spans) {
      expect(span, `${id}의 기간`).not.toBeNull();
      expect(span ?? 0).toBeGreaterThan(0);
    }
  });
});
