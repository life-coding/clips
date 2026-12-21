/**
 * 화면을 떠나는 링크(사용자가 고를 때만 — core-flow §2 ③): 검색에서 열기, 조사 화면 전체로.
 *
 * 검색 주소는 검색 화면의 URL 상태(`?s=`, search/state.ts)를 그대로 만든다. 조건은 IR → DSL로 옮긴다(content/drilldown.ts `irToDsl`).
 * DSL로 옮기지 못하는 조건이면 기간만 실어 보낸다 — 조용히 다른 조건으로 바꾸지 않는다.
 */
import { PATHS } from '@web/shell';
import { irToDsl } from '../content/drilldown.ts';
import { defaultState, serializeState } from '../search/state.ts';
import type { IrNode } from './model.ts';

export function searchLink(filter: IrNode | null, range: { readonly fromMs: number; readonly toMs: number; readonly field?: 'event_time' | 'recv_time' }): string {
  const state = defaultState({
    from: new Date(range.fromMs).toISOString(),
    to: new Date(range.toMs).toISOString(),
    ...(range.field === undefined ? {} : { field: range.field }),
  });
  const dsl = filter === null ? '' : (irToDsl(filter) ?? '');
  return `#${PATHS.search}?${serializeState({ ...state, dsl })}`;
}
