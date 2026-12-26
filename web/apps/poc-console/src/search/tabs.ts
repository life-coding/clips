/**
 * 검색 탭 모델과 저장 (J8 범위 추가 2026-12-06, Discover의 탭 방식).
 *
 * 탭 하나 = 검색 세션 하나. 탭마다 검색 상태(URL 상태와 같은 `SearchState`)와 화면 상태(밀도·차트·필드 목록·쪽·열린 문서)를
 * 따로 들고 다닌다. 결과 데이터는 여기 없다 — 결과는 탭 화면(SearchSession)이 마운트된 동안만 메모리에 있다.
 *
 * 자원 상한:
 * - 탭은 `MAX_TABS`개까지. 넘으면 열지 않고 이유를 돌려준다(화면이 알린다).
 * - 결과는 최근에 쓴 `RESULT_CACHE_TABS`개 탭만 들고 있다(그 탭들의 화면만 마운트한다). 밀려난 탭은 상태만 남고,
 *   다시 열면 질의를 다시 보낸다. 탭을 닫거나 밀어내면 화면이 언마운트되며 진행 중 요청을 끊는다(useRequest).
 *
 * 저장: 탭 상태(결과 제외)를 `localStorage`에 둔다. 읽을 때는 외부 입력으로 보고 검증한다(URL 상태와 같은 `parseState`).
 * 저장소를 쓸 수 없으면(사생활 모드·테스트) 모듈 안 메모리에만 둔다.
 *
 * 이 파일의 함수는 모두 순수하다(저장 함수 제외). 모델을 바꾸지 않고 새 모델을 돌려준다.
 */
import type { TimeRange } from '@web/api-client';
import { formatRangeEnd, formatSpan } from '@web/design-system';
import { TABS_BASE_KEY, onSearchOwnerChange, ownedKey } from './owner.ts';
import { parseState, serializeState, type SearchState } from './state.ts';

/** 열 수 있는 탭 수. 탭마다 화면·요청을 들 수 있어 상한을 둔다. */
export const MAX_TABS = 20;
/** 결과를 메모리에 들고 있는 탭 수(최근에 쓴 순). */
export const RESULT_CACHE_TABS = 5;
/** 탭 이름 상한(글자). */
export const MAX_TAB_TITLE = 64;
/** 저장 키. */
/** 기본 열쇠. 로그인한 뒤에는 사용자마다 다른 열쇠를 쓴다(owner.ts). */
export const TABS_STORAGE_KEY = TABS_BASE_KEY;
/** 저장 형식 버전. */
const STORAGE_VERSION = 1;
/** 저장된 JSON 크기 상한. 탭 20개 × URL 상태 상한보다 넉넉하고, 깨진 값으로 큰 파싱을 하지 않게 막는다. */
const MAX_STORED_BYTES = 512 * 1024;
/** 쪽 커서 수 상한(앞으로 넘긴 쪽 수). */
const MAX_CURSORS = 200;

export type Density = 'compact' | 'normal' | 'expanded';

/** 탭마다 따로 기억하는 화면 상태. 검색 조건이 아니라서 URL에는 싣지 않는다. */
export interface TabUi {
  readonly density: Density;
  /** 히스토그램을 숨겼는가. 숨긴 동안은 요청하지 않는다. */
  readonly chartHidden: boolean;
  readonly sidebarOpen: boolean;
  /** 지나온 쪽 커서(첫 쪽은 비어 있음). 마지막이 지금 쪽이다. */
  readonly cursors: readonly string[];
  /** 열린 문서(받은 쪽 안의 위치). */
  readonly selectedRow: number | null;
}

export const DEFAULT_UI: TabUi = {
  density: 'normal',
  chartHidden: false,
  sidebarOpen: true,
  cursors: [],
  selectedRow: null,
};

/** 탭의 실행 상태. 저장하지 않는다. */
export type TabStatus = 'idle' | 'running' | 'done';

export interface SearchTab {
  readonly id: string;
  /** 사용자가 붙인 이름. `null`이면 질의에서 지은 이름을 쓴다. */
  readonly title: string | null;
  readonly state: SearchState;
  readonly ui: TabUi;
  readonly status: TabStatus;
  /** 뒤에서 검색이 끝났고 아직 보지 않았다. */
  readonly unseen: boolean;
}

export interface TabsModel {
  readonly tabs: readonly SearchTab[];
  readonly activeId: string;
  /** 최근에 쓴 순서(맨 앞이 가장 최근). 결과 캐시를 고를 때 쓴다. */
  readonly mru: readonly string[];
}

export function newTabId(): string {
  return globalThis.crypto.randomUUID();
}

export function createTab(state: SearchState, ui: TabUi = DEFAULT_UI, title: string | null = null): SearchTab {
  return { id: newTabId(), title, state, ui, status: 'idle', unseen: false };
}

export function singleTabModel(tab: SearchTab): TabsModel {
  return { tabs: [tab], activeId: tab.id, mru: [tab.id] };
}

function touch(mru: readonly string[], id: string): readonly string[] {
  return [id, ...mru.filter((other) => other !== id)];
}

/** 탭을 연다. 상한이면 모델을 그대로 두고 `full: true`. `background`면 지금 탭을 그대로 둔다. */
export function addTab(
  model: TabsModel,
  tab: SearchTab,
  options: { readonly background?: boolean; readonly afterId?: string } = {},
): { readonly model: TabsModel; readonly full: boolean } {
  if (model.tabs.length >= MAX_TABS) return { model, full: true };
  const at = options.afterId === undefined ? -1 : model.tabs.findIndex((other) => other.id === options.afterId);
  const tabs = at < 0 ? [...model.tabs, tab] : [...model.tabs.slice(0, at + 1), tab, ...model.tabs.slice(at + 1)];
  if (options.background === true) {
    // 뒤에 연 탭은 캐시 순서의 맨 뒤에 둔다(지금 보는 탭들의 결과를 밀어내지 않게).
    return { model: { ...model, tabs, mru: [...model.mru, tab.id] }, full: false };
  }
  return { model: { tabs, activeId: tab.id, mru: touch(model.mru, tab.id) }, full: false };
}

export function activateTab(model: TabsModel, id: string): TabsModel {
  if (!model.tabs.some((tab) => tab.id === id)) return model;
  return {
    tabs: model.tabs.map((tab) => (tab.id === id && tab.unseen ? { ...tab, unseen: false } : tab)),
    activeId: id,
    mru: touch(model.mru, id),
  };
}

/**
 * 탭들을 닫는다. 지금 탭을 닫으면 최근에 쓴 남은 탭으로 옮긴다. 모두 닫히면 `fallback`(새 빈 탭) 하나를 남긴다 —
 * 검색 화면에 탭이 없는 상태는 두지 않는다.
 */
export function closeTabs(model: TabsModel, ids: ReadonlySet<string>, fallback: () => SearchTab): TabsModel {
  const tabs = model.tabs.filter((tab) => !ids.has(tab.id));
  const mru = model.mru.filter((id) => !ids.has(id));
  if (tabs.length === 0) return singleTabModel(fallback());
  const activeId = ids.has(model.activeId) ? (mru[0] ?? tabs[0]?.id ?? model.activeId) : model.activeId;
  return activateTab({ tabs, activeId, mru }, activeId);
}

export function closeOthers(model: TabsModel, keepId: string, fallback: () => SearchTab): TabsModel {
  return closeTabs(model, new Set(model.tabs.filter((tab) => tab.id !== keepId).map((tab) => tab.id)), fallback);
}

export function closeToRight(model: TabsModel, id: string, fallback: () => SearchTab): TabsModel {
  const at = model.tabs.findIndex((tab) => tab.id === id);
  if (at < 0) return model;
  return closeTabs(model, new Set(model.tabs.slice(at + 1).map((tab) => tab.id)), fallback);
}

export function duplicateTab(model: TabsModel, id: string): { readonly model: TabsModel; readonly full: boolean } {
  const source = model.tabs.find((tab) => tab.id === id);
  if (source === undefined) return { model, full: false };
  const copy = createTab(source.state, source.ui, source.title === null ? null : `${source.title} 사본`.slice(0, MAX_TAB_TITLE));
  return addTab(model, copy, { afterId: id });
}

/** 이름을 바꾼다. 빈 이름은 "질의에서 지은 이름"으로 되돌린다. */
export function renameTab(model: TabsModel, id: string, title: string): TabsModel {
  const trimmed = title.trim().slice(0, MAX_TAB_TITLE);
  return updateTab(model, id, { title: trimmed.length === 0 ? null : trimmed });
}

/** `from` 위치의 탭을 `to` 위치로 옮긴다(끌어 놓기). */
export function moveTab(model: TabsModel, from: number, to: number): TabsModel {
  if (from === to || from < 0 || to < 0 || from >= model.tabs.length || to >= model.tabs.length) return model;
  const tabs = [...model.tabs];
  const [moved] = tabs.splice(from, 1);
  if (moved === undefined) return model;
  tabs.splice(to, 0, moved);
  return { ...model, tabs };
}

export function updateTab(model: TabsModel, id: string, change: Partial<Omit<SearchTab, 'id'>>): TabsModel {
  return { ...model, tabs: model.tabs.map((tab) => (tab.id === id ? { ...tab, ...change } : tab)) };
}

/** 실행 상태를 바꾼다. 뒤의 탭에서 검색이 끝나면 "새 결과" 표시를 단다. */
export function setTabStatus(model: TabsModel, id: string, status: TabStatus): TabsModel {
  const tab = model.tabs.find((candidate) => candidate.id === id);
  if (tab === undefined || tab.status === status) return model;
  const unseen = status === 'done' && tab.status === 'running' && id !== model.activeId ? true : tab.unseen;
  return updateTab(model, id, { status, unseen });
}

/** 결과를 들고 있을(화면을 마운트할) 탭. 최근에 쓴 `limit`개와 지금 탭. */
export function cachedTabIds(model: TabsModel, limit: number = RESULT_CACHE_TABS): ReadonlySet<string> {
  const ids = new Set(model.mru.slice(0, limit));
  ids.add(model.activeId);
  return ids;
}

export function stepTab(model: TabsModel, delta: 1 | -1): TabsModel {
  const at = model.tabs.findIndex((tab) => tab.id === model.activeId);
  const next = model.tabs[(at + delta + model.tabs.length) % model.tabs.length];
  return next === undefined ? model : activateTab(model, next.id);
}

// --- 이름 --------------------------------------------------------------------

function timeLabel(state: SearchState): string {
  // 상대 기간은 "최근 1시간"(열 때마다 다시 푼다), 사용자가 고른 절대 기간은 그 날짜·길이(J8 결정 2026-12-06).
  if (state.relative !== null) return `최근 ${formatSpan(state.relative * 1000)}`;
  const range: TimeRange = state.timeRange;
  return `${formatRangeEnd(range.from).slice(0, 11)} · ${formatSpan(Date.parse(range.to) - Date.parse(range.from))}`;
}

/** 질의에서 지은 탭 이름(예: `action:deny · 최근 1시간`). */
export function autoTitle(state: SearchState): string {
  const parts: string[] = [];
  if (state.exampleId !== null) {
    parts.push(`예제 ${state.exampleId}`);
  } else {
    const dsl = state.dsl.replace(/\s+/g, ' ').replace(/\s*=\s*/g, ':').trim();
    if (dsl.length > 0) parts.push(dsl);
    for (const chip of state.chips) {
      if (chip.enabled) parts.push(`${chip.exclude ? 'NOT ' : ''}${chip.field}:${String(chip.value ?? '—')}`);
    }
    const scoped = state.scope.deviceTypes.length + state.scope.categories.length + state.scope.modules.length;
    if (scoped > 0) parts.push(`범위 ${scoped}`);
  }
  const what = parts.length === 0 ? '모든 로그' : parts.join(' ');
  const short = what.length > 40 ? `${what.slice(0, 39)}…` : what;
  return `${short} · ${timeLabel(state)}`;
}

export function tabTitle(tab: SearchTab): string {
  return tab.title ?? autoTitle(tab.state);
}

// --- 저장 --------------------------------------------------------------------

interface StoredTab {
  id: string;
  title: string | null;
  s: string;
  ui: TabUi;
}

interface StoredModel {
  v: number;
  activeId: string;
  tabs: StoredTab[];
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function readUi(raw: unknown): TabUi {
  if (!isRecord(raw)) return DEFAULT_UI;
  const density = raw['density'];
  const cursors = Array.isArray(raw['cursors'])
    ? raw['cursors'].filter((cursor): cursor is string => typeof cursor === 'string' && cursor.length <= 4096).slice(0, MAX_CURSORS)
    : [];
  const selected = raw['selectedRow'];
  return {
    density: density === 'compact' || density === 'expanded' ? density : 'normal',
    chartHidden: raw['chartHidden'] === true,
    sidebarOpen: raw['sidebarOpen'] !== false,
    cursors,
    selectedRow: typeof selected === 'number' && Number.isSafeInteger(selected) && selected >= 0 ? selected : null,
  };
}

/** 모델을 저장 형식(JSON 글자)으로. 결과·실행 상태는 싣지 않는다. */
export function serializeTabs(model: TabsModel): string {
  const stored: StoredModel = {
    v: STORAGE_VERSION,
    activeId: model.activeId,
    tabs: model.tabs.map((tab) => ({ id: tab.id, title: tab.title, s: serializeState(tab.state), ui: tab.ui })),
  };
  return JSON.stringify(stored);
}

/**
 * 저장 형식을 읽는다. 외부 입력이다(다른 버전·손으로 고친 값). 맞지 않는 탭은 버리고, 남는 탭이 없으면 `null`.
 * 탭 순서는 저장된 순서, 최근 사용 순서는 지금 탭을 맨 앞에 둔 저장 순서다.
 */
export function deserializeTabs(text: string | null): TabsModel | null {
  if (text === null || text.length > MAX_STORED_BYTES) return null;
  let raw: unknown;
  try {
    raw = JSON.parse(text);
  } catch {
    return null;
  }
  if (!isRecord(raw) || raw['v'] !== STORAGE_VERSION || !Array.isArray(raw['tabs'])) return null;
  const tabs: SearchTab[] = [];
  const seen = new Set<string>();
  for (const entry of raw['tabs'].slice(0, MAX_TABS)) {
    if (!isRecord(entry) || typeof entry['id'] !== 'string' || typeof entry['s'] !== 'string') continue;
    const id = entry['id'];
    if (id.length === 0 || id.length > 64 || seen.has(id)) continue;
    const state = parseState(entry['s']);
    if (state === null) continue;
    const title = typeof entry['title'] === 'string' && entry['title'].trim().length > 0 ? entry['title'].slice(0, MAX_TAB_TITLE) : null;
    seen.add(id);
    tabs.push({ id, title, state, ui: readUi(entry['ui']), status: 'idle', unseen: false });
  }
  const first = tabs[0];
  if (first === undefined) return null;
  const wanted = raw['activeId'];
  const activeId = typeof wanted === 'string' && seen.has(wanted) ? wanted : first.id;
  return { tabs, activeId, mru: touch(tabs.map((tab) => tab.id), activeId) };
}

/** 저장소를 쓸 수 없을 때의 자리. 같은 페이지 안에서는 화면을 옮겨 다녀도 탭이 남는다. */
let memory: string | null = null;
// 사용자가 바뀌면 앞 사용자의 메모리 사본을 버린다.
onSearchOwnerChange(() => {
  memory = null;
});

function storage(): Storage | null {
  try {
    const candidate = globalThis.localStorage;
    // Node 25는 메서드 없는 localStorage 전역을 둔다. 쓸 수 있는 것만 쓴다.
    return candidate !== undefined && typeof candidate.getItem === 'function' ? candidate : null;
  } catch {
    return null;
  }
}

export function loadTabs(): TabsModel | null {
  const store = storage();
  let text = memory;
  try {
    text = store?.getItem(ownedKey(TABS_STORAGE_KEY)) ?? memory;
  } catch {
    // 읽을 수 없으면 메모리 값을 쓴다.
  }
  return deserializeTabs(text);
}

export function saveTabs(model: TabsModel): void {
  const text = serializeTabs(model);
  memory = text;
  try {
    storage()?.setItem(ownedKey(TABS_STORAGE_KEY), text);
  } catch {
    // 저장소가 가득 찼거나 막혔다. 이번 페이지 안에서는 메모리 값으로 이어 간다.
  }
}

/** 테스트용: 저장한 탭을 지운다. */
export function clearStoredTabs(): void {
  memory = null;
  try {
    storage()?.removeItem(ownedKey(TABS_STORAGE_KEY));
  } catch {
    // 지울 수 없으면 그대로 둔다.
  }
}

/**
 * 검색 화면이 열려 있지 않을 때(모니터링·통계에서 Ctrl+누르기) 탭을 뒤에 더한다. 저장된 탭 목록 끝에 붙이고 지금 탭은 그대로 둔다.
 *
 * @returns `added` 더했다, `full` 상한이라 더하지 않았다, `invalid` 링크 상태를 읽지 못했다.
 */
export function addBackgroundTab(stateQuery: string): 'added' | 'full' | 'invalid' {
  const state = parseState(stateQuery);
  if (state === null) return 'invalid';
  const tab = createTab(state);
  const current = loadTabs();
  if (current === null) {
    saveTabs(singleTabModel(tab));
    return 'added';
  }
  const result = addTab(current, tab, { background: true });
  if (result.full) return 'full';
  saveTabs(result.model);
  return 'added';
}
