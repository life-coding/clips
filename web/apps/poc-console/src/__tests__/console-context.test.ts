/**
 * 화면 간 컨텍스트 공유(P1)와 드릴다운 링크(P2).
 */
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  clearContext,
  describeContext,
  drilldownHash,
  readContext,
  recentRange,
  subscribeContext,
  writeContext,
} from '../context/console-context.ts';
import { EMPTY_SCOPE } from '../search/query.ts';
import { hashQuery, parseState } from '../search/state.ts';

const RANGE = { from: '2026-12-03T05:00:00.000Z', to: '2026-12-03T06:00:00.000Z', field: 'event_time' } as const;

afterEach(() => clearContext());

describe('공유 컨텍스트', () => {
  it('쓴 기간·범위를 다시 읽고, 바뀔 때만 구독자를 부른다', () => {
    const listener = vi.fn();
    const unsubscribe = subscribeContext(listener);
    const context = { timeRange: RANGE, scope: { ...EMPTY_SCOPE, deviceTypes: [1] } };
    writeContext(context);
    writeContext(context);
    expect(listener).toHaveBeenCalledTimes(1);
    expect(readContext()).toEqual(context);
    // 같은 값이면 같은 객체를 돌려준다(렌더 루프 방지).
    expect(readContext()).toBe(readContext());
    unsubscribe();
  });

  it('깨진 저장값은 없는 것으로 본다', () => {
    sessionStorage.setItem('console.context', 's=%7Bbroken');
    expect(readContext()).toBeNull();
  });

  it('요약 문구에 범위 개수를 적는다', () => {
    expect(describeContext(null)).toBe('공유 기간 없음');
    expect(describeContext({ timeRange: RANGE, scope: EMPTY_SCOPE })).toContain('범위 전체');
    expect(describeContext({ timeRange: RANGE, scope: { ...EMPTY_SCOPE, modules: [1, 2] } })).toContain('모듈 2');
  });

  it('기간은 지역 시각 MM-DD HH:mm 으로 적는다', () => {
    const from = new Date(2026, 11, 3, 0, 5, 0).toISOString();
    const to = new Date(2026, 11, 3, 14, 55, 0).toISOString();
    expect(describeContext({ timeRange: { from, to, field: 'event_time' }, scope: EMPTY_SCOPE })).toMatch(
      /^12-03 00:05 → 12-03 14:55 · /,
    );
  });
});

describe('드릴다운', () => {
  it('검색 화면이 읽는 상태로 기간·범위·조건·DSL을 싣는다', () => {
    const hash = drilldownHash({
      timeRange: RANGE,
      scope: { ...EMPTY_SCOPE, deviceTypes: [3] },
      conditions: [{ field: 'src_ip', value: '203.0.113.45' }],
      dsl: 'action = deny',
    });
    expect(hash.startsWith('#/search?')).toBe(true);
    const state = parseState(hashQuery(hash));
    expect(state?.timeRange).toEqual(RANGE);
    expect(state?.scope.deviceTypes).toEqual([3]);
    expect(state?.chips.map((chip) => [chip.field, chip.value, chip.exclude, chip.enabled])).toEqual([
      ['src_ip', '203.0.113.45', false, true],
    ]);
    expect(state?.dsl).toBe('action = deny');
  });

  it('최근 N초는 지금에서 끝난다', () => {
    const range = recentRange(900, Date.parse('2026-12-03T06:00:00Z'));
    expect(range).toEqual({ from: '2026-12-03T05:45:00.000Z', to: '2026-12-03T06:00:00.000Z', field: 'event_time' });
  });
});
