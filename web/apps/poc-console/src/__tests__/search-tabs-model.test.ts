/**
 * 검색 탭 모델(search/tabs.ts)과 링크 가로채기(search/tab-links.ts). 순수 함수라 화면 없이 고정한다.
 */
import { describe, expect, it } from 'vitest';
import { defaultState } from '../search/state.ts';
import {
  DEFAULT_UI,
  MAX_TABS,
  activateTab,
  addBackgroundTab,
  addTab,
  autoTitle,
  cachedTabIds,
  closeOthers,
  closeTabs,
  closeToRight,
  createTab,
  deserializeTabs,
  duplicateTab,
  loadTabs,
  moveTab,
  renameTab,
  saveTabs,
  serializeTabs,
  setTabStatus,
  singleTabModel,
  stepTab,
  type TabsModel,
} from '../search/tabs.ts';
import { interceptSearchLink } from '../search/tab-links.ts';
import { serializeState } from '../search/state.ts';

const RANGE = { from: '2026-12-05T00:00:00.000Z', to: '2026-12-05T01:00:00.000Z', field: 'event_time' } as const;
const base = defaultState(RANGE);
const tab = (dsl = '') => createTab({ ...base, dsl });

function modelOf(count: number): TabsModel {
  let model = singleTabModel(tab('t0'));
  for (let at = 1; at < count; at += 1) model = addTab(model, tab(`t${at}`)).model;
  return model;
}

describe('검색 탭 모델', () => {
  it(`탭은 ${MAX_TABS}개까지 열고, 넘으면 모델을 그대로 두고 full을 알린다`, () => {
    const model = modelOf(MAX_TABS);
    expect(model.tabs).toHaveLength(MAX_TABS);
    const result = addTab(model, tab('넘침'));
    expect(result.full).toBe(true);
    expect(result.model).toBe(model);
    expect(duplicateTab(model, model.activeId).full).toBe(true);
  });

  it('결과 캐시는 최근에 본 5개 탭 + 지금 탭이다', () => {
    let model = modelOf(7);
    const first = model.tabs[0]?.id ?? '';
    expect(cachedTabIds(model).has(first)).toBe(false);
    model = activateTab(model, first);
    const cached = cachedTabIds(model);
    expect(cached.has(first)).toBe(true);
    expect(cached.size).toBe(5);
  });

  it('지금 탭을 닫으면 최근에 본 탭으로, 모두 닫으면 새 빈 탭 하나를 남긴다', () => {
    let model = modelOf(3);
    const [a, b, c] = model.tabs.map((entry) => entry.id);
    model = activateTab(activateTab(model, a ?? ''), c ?? '');
    model = closeTabs(model, new Set([c ?? '']), () => tab('fallback'));
    expect(model.activeId).toBe(a);
    const fallback = tab('fallback');
    const empty = closeTabs(model, new Set([a ?? '', b ?? '']), () => fallback);
    expect(empty.tabs.map((entry) => entry.id)).toEqual([fallback.id]);
  });

  it('다른 탭 닫기·오른쪽 탭 닫기·옮기기·이름 바꾸기', () => {
    const model = modelOf(4);
    const ids = model.tabs.map((entry) => entry.id);
    expect(closeOthers(model, ids[1] ?? '', () => tab()).tabs.map((entry) => entry.id)).toEqual([ids[1]]);
    expect(closeToRight(model, ids[1] ?? '', () => tab()).tabs.map((entry) => entry.id)).toEqual(ids.slice(0, 2));
    expect(moveTab(model, 0, 3).tabs.map((entry) => entry.id)).toEqual([ids[1], ids[2], ids[3], ids[0]]);
    const renamed = renameTab(model, ids[0] ?? '', '  야간 차단  ');
    expect(renamed.tabs[0]?.title).toBe('야간 차단');
    // 빈 이름은 질의에서 지은 이름으로 되돌린다.
    expect(renameTab(renamed, ids[0] ?? '', ' ').tabs[0]?.title).toBeNull();
  });

  it('뒤의 탭에서 검색이 끝나면 새 결과 표시, 그 탭을 열면 지운다', () => {
    let model = modelOf(2);
    const back = model.tabs[0]?.id ?? '';
    model = setTabStatus(model, back, 'running');
    model = setTabStatus(model, back, 'done');
    expect(model.tabs[0]?.unseen).toBe(true);
    model = activateTab(model, back);
    expect(model.tabs[0]?.unseen).toBe(false);
    // 지금 탭에서 끝난 검색은 표시하지 않는다.
    model = setTabStatus(setTabStatus(model, back, 'running'), back, 'done');
    expect(model.tabs[0]?.unseen).toBe(false);
  });

  it('다음·이전 탭은 끝에서 처음으로 돈다', () => {
    const model = modelOf(3);
    expect(stepTab(model, 1).activeId).toBe(model.tabs[0]?.id);
    expect(stepTab(model, -1).activeId).toBe(model.tabs[1]?.id);
  });

  it('이름은 질의에서 짓고, 상대 기간은 "최근 …", 고른 절대 기간은 날짜·길이다', () => {
    const rel = { ...base, relative: 3600 };
    expect(autoTitle({ ...rel, dsl: 'action = deny' })).toBe('action:deny · 최근 1시간');
    expect(autoTitle(rel)).toBe('모든 로그 · 최근 1시간');
    expect(autoTitle({ ...rel, chips: [{ id: 'x', field: 'severity', value: 4, exclude: true, enabled: true }] })).toBe(
      'NOT severity:4 · 최근 1시간',
    );
    // 절대 기간(직접 고름·공유 링크)은 "최근"이라 하지 않는다.
    expect(autoTitle(base)).toContain('1시간');
    expect(autoTitle(base)).not.toContain('최근');
  });
});

describe('검색 탭 저장', () => {
  it('저장 형식을 오가도 탭·이름·상태·화면 상태가 같다(결과·실행 상태는 싣지 않는다)', () => {
    let model = modelOf(3);
    const id = model.tabs[1]?.id ?? '';
    model = renameTab(model, id, '내 탭');
    model = activateTab(model, id);
    model = setTabStatus(model, id, 'running');
    const ui = { ...DEFAULT_UI, density: 'compact' as const, chartHidden: true, cursors: ['c1'], selectedRow: 3 };
    model = { ...model, tabs: model.tabs.map((entry) => (entry.id === id ? { ...entry, ui } : entry)) };

    const back = deserializeTabs(serializeTabs(model));
    expect(back?.activeId).toBe(id);
    expect(back?.tabs.map((entry) => entry.id)).toEqual(model.tabs.map((entry) => entry.id));
    const restored = back?.tabs[1];
    expect(restored?.title).toBe('내 탭');
    expect(restored?.ui).toEqual(ui);
    expect(restored?.status).toBe('idle');
    expect(serializeState(restored?.state ?? base)).toBe(serializeState(model.tabs[1]?.state ?? base));
  });

  it('깨진 값·다른 버전·검증에 걸린 탭은 버린다', () => {
    expect(deserializeTabs('not json')).toBeNull();
    expect(deserializeTabs(JSON.stringify({ v: 99, tabs: [] }))).toBeNull();
    const good = JSON.parse(serializeTabs(modelOf(1))) as { tabs: unknown[] };
    const mixed = { v: 1, activeId: 'gone', tabs: [...good.tabs, { id: 'bad', s: 's=%7B%7D' }, 42] };
    const model = deserializeTabs(JSON.stringify(mixed));
    expect(model?.tabs).toHaveLength(1);
    // 없는 지금 탭 id는 첫 탭으로.
    expect(model?.activeId).toBe(model?.tabs[0]?.id);
  });

  it('저장하고 다시 읽는다(저장소를 쓸 수 없으면 메모리)', () => {
    const model = modelOf(2);
    saveTabs(model);
    expect(loadTabs()?.tabs.map((entry) => entry.id)).toEqual(model.tabs.map((entry) => entry.id));
  });

  it('뒤에 여는 탭은 지금 탭을 바꾸지 않고, 상한이면 열지 않는다', () => {
    const model = modelOf(2);
    saveTabs(model);
    expect(addBackgroundTab(serializeState({ ...base, dsl: 'x = 1' }))).toBe('added');
    const after = loadTabs();
    expect(after?.tabs).toHaveLength(3);
    expect(after?.activeId).toBe(model.activeId);
    saveTabs(modelOf(MAX_TABS));
    expect(addBackgroundTab(serializeState(base))).toBe('full');
    expect(addBackgroundTab('s=broken')).toBe('invalid');
  });
});

describe('검색 링크 Ctrl+누르기', () => {
  function clickOn(href: string, init: MouseEventInit): MouseEvent {
    const anchor = document.createElement('a');
    anchor.setAttribute('href', href);
    document.body.append(anchor);
    const event = new MouseEvent('click', { bubbles: true, cancelable: true, ...init });
    Object.defineProperty(event, 'target', { value: anchor });
    return event;
  }

  it('다른 화면에서 Ctrl+누르면 탭을 뒤에 열고 화면을 옮기지 않는다', () => {
    const href = `#/search?${serializeState({ ...base, dsl: 'a = 1' })}`;
    const event = clickOn(href, { ctrlKey: true });
    expect(interceptSearchLink(event, '/system/health')).toMatch(/뒤에 열었다/);
    expect(event.defaultPrevented).toBe(true);
    expect(loadTabs()?.tabs.some((entry) => entry.state.dsl === 'a = 1')).toBe(true);
  });

  it('보통 누르기·검색 화면 안·검색이 아닌 링크는 가로채지 않는다', () => {
    const href = `#/search?${serializeState(base)}`;
    expect(interceptSearchLink(clickOn(href, {}), '/system/health')).toBeNull();
    expect(interceptSearchLink(clickOn(href, { ctrlKey: true }), '/search')).toBeNull();
    expect(interceptSearchLink(clickOn('#/analysis/stats', { ctrlKey: true }), '/system/health')).toBeNull();
  });
});
