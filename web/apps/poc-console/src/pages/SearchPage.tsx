/**
 * 화면 2. 로그 검색 (`/search`) — 검색 탭(J8 범위 추가 2026-12-06, Discover의 탭 방식).
 *
 * 탭 하나 = 검색 세션 하나(search/SearchSession.tsx). 사용자는 여러 검색을 탭으로 열어 두고 동시에 돌린다.
 * - 탭 상태(조건·기간·필터·열·정렬·밀도·차트·쪽·열린 문서)는 탭마다 따로이고, 결과 없이 저장소에 남아 새로 고침 뒤에도 돌아온다.
 * - 결과는 최근에 본 5개 탭만 들고 있다(그 탭의 세션만 마운트). 그 밖의 탭은 다시 열면 다시 검색한다.
 *   새로 고침 직후에는 지금 탭만 검색하고, 저장된 다른 탭은 처음 열 때 검색한다.
 *   탭을 닫거나 밀어내면 세션이 언마운트되며 진행 중 요청을 끊는다. 숨은 탭은 폴링하지 않는다(검색 화면에 폴링이 없다).
 * - URL은 지금 탭의 상태다. 다른 검색 링크가 들어오면(새로 열기·드릴다운·주소창) 사용자의 탭을 덮지 않고 **새 탭**으로 연다.
 * - 단축키: Alt+T 새 탭, Alt+W 닫기, Alt+] / Alt+[ 다음·이전(브라우저가 넘겨주면 Ctrl+PageDown/PageUp도).
 *   Ctrl+T·Ctrl+W는 브라우저 몫이라 쓰지 않는다.
 *
 * 기간(J8 결정 2026-12-06): 상대 기간("최근 1시간")은 탭 상태·URL에 상대로 남고, 탭을 열 때·새로 고칠 때 다시 푼다.
 * 사용자가 고른 절대 기간은 절대로 남는다. 장애 공유는 머리말 "공유"가 기간을 굳힌 링크를 만든다. API는 늘 절대 시각을 받는다.
 */
import { useCallback, useEffect, useMemo, useState } from 'react';
import { freshSearchState, initialSearchState, SearchSession } from '../search/SearchSession.tsx';
import { SearchTabBar, tabPanelId } from '../search/SearchTabBar.tsx';
import { hashQuery, parseState, serializeState, type SearchState } from '../search/state.ts';
import {
  MAX_TABS,
  activateTab,
  addTab,
  cachedTabIds,
  closeOthers,
  closeTabs,
  closeToRight,
  createTab,
  duplicateTab,
  loadTabs,
  moveTab,
  renameTab,
  saveTabs,
  setTabStatus,
  singleTabModel,
  stepTab,
  tabTitle,
  updateTab,
  type TabsModel,
  type TabStatus,
  type TabUi,
} from '../search/tabs.ts';
import '../search/search.css';

/** 상한 알림을 보여 주는 시간(ms). */
const NOTICE_MS = 5000;

const FULL_NOTICE = `탭은 ${MAX_TABS}개까지 열 수 있다. 안 쓰는 탭을 닫는다.`;

function sameState(left: SearchState, right: SearchState): boolean {
  return serializeState(left) === serializeState(right);
}

/** 결과를 들지 않는 탭은 실행 상태가 없다(세션이 언마운트되며 요청을 끊었다). */
function normalize(model: TabsModel): TabsModel {
  const cached = cachedTabIds(model);
  let next = model;
  for (const tab of model.tabs) {
    if (!cached.has(tab.id) && tab.status !== 'idle') next = updateTab(next, tab.id, { status: 'idle' });
  }
  return next;
}

/**
 * 처음 탭 모델: 저장된 탭이 있으면 그것, URL에 저장된 지금 탭과 다른 검색이 있으면 그것을 **새 탭**으로 더한다.
 * 저장된 탭이 없으면 URL(또는 공유 조건·기본값)로 탭 하나.
 */
function boot(): { readonly model: TabsModel; readonly notice: string | null } {
  const stored = loadTabs();
  if (stored === null) return { model: singleTabModel(createTab(initialSearchState())), notice: null };
  const linked = parseState(hashQuery(globalThis.location?.hash ?? ''));
  if (linked === null) return { model: stored, notice: null };
  const same = stored.tabs.find((tab) => sameState(tab.state, linked));
  if (same !== undefined) return { model: activateTab(stored, same.id), notice: null };
  const result = addTab(stored, createTab(linked));
  return { model: result.model, notice: result.full ? FULL_NOTICE : null };
}

export function SearchPage() {
  const [start] = useState(boot);
  const [model, setModelRaw] = useState<TabsModel>(start.model);
  const [notice, setNotice] = useState<string | null>(start.notice);
  // 이 페이지에서 한 번이라도 연 탭. 새로 고침 직후에는 지금 탭만 검색한다 — 저장된 탭 여럿이 한꺼번에 질의를 보내지 않게.
  // 나머지 탭은 처음 열 때 검색한다(결과 캐시는 그다음부터 최근 5개).
  const [visited, setVisited] = useState<ReadonlySet<string>>(() => new Set([start.model.activeId]));
  useEffect(() => {
    if (!visited.has(model.activeId)) setVisited((current) => new Set([...current, model.activeId]));
  }, [model.activeId, visited]);
  const setModel = useCallback((change: (current: TabsModel) => TabsModel) => {
    setModelRaw((current) => normalize(change(current)));
  }, []);

  // 탭 상태(결과 없이)를 저장한다. 새로 고침 뒤에 같은 탭으로 돌아온다.
  useEffect(() => {
    saveTabs(model);
  }, [model]);

  useEffect(() => {
    if (notice === null) return undefined;
    const timer = setTimeout(() => setNotice(null), NOTICE_MS);
    return () => clearTimeout(timer);
  }, [notice]);

  const open = useCallback(
    (state: SearchState, options: { readonly background?: boolean } = {}) => {
      setModel((current) => {
        const result = addTab(current, createTab(state), { ...options, afterId: current.activeId });
        if (result.full) setNotice(FULL_NOTICE);
        return result.model;
      });
    },
    [setModel],
  );
  const fresh = useCallback(() => createTab(freshSearchState()), []);
  const close = useCallback((id: string) => setModel((current) => closeTabs(current, new Set([id]), fresh)), [setModel, fresh]);

  // 다른 검색 링크가 들어오면(주소창에 붙여넣기·같은 화면의 링크) 지금 탭을 덮지 않고 새 탭으로 연다.
  // 같은 검색의 탭이 이미 있으면 그 탭으로 바꾼다 — 세션이 주소를 replaceState로 고쳐 뒤로·앞으로 가기도 hashchange라,
  // 새 탭을 열면 오갈 때마다 같은 탭이 복제되어 탭 상한에 닿는다.
  useEffect(() => {
    const onHashChange = (): void => {
      const linked = parseState(hashQuery(globalThis.location.hash));
      if (linked === null) return;
      setModel((current) => {
        const same = current.tabs.find((tab) => sameState(tab.state, linked));
        if (same !== undefined) return same.id === current.activeId ? current : activateTab(current, same.id);
        const result = addTab(current, createTab(linked), { afterId: current.activeId });
        if (result.full) setNotice(FULL_NOTICE);
        return result.model;
      });
    };
    window.addEventListener('hashchange', onHashChange);
    return () => window.removeEventListener('hashchange', onHashChange);
  }, [setModel]);

  // 단축키. Alt 조합은 입력 중에도 듣는다(글자를 넣지 않는다). event.code를 써서 한글 자판에서도 같다.
  useEffect(() => {
    const onKey = (event: KeyboardEvent): void => {
      const step = (delta: 1 | -1): void => {
        event.preventDefault();
        setModel((current) => stepTab(current, delta));
      };
      if (event.altKey && !event.ctrlKey && !event.metaKey) {
        if (event.code === 'KeyT') {
          event.preventDefault();
          open(freshSearchState());
        } else if (event.code === 'KeyW') {
          event.preventDefault();
          setModel((current) => closeTabs(current, new Set([current.activeId]), fresh));
        } else if (event.code === 'BracketRight') {
          step(1);
        } else if (event.code === 'BracketLeft') {
          step(-1);
        }
      } else if (event.ctrlKey && !event.altKey && (event.key === 'PageDown' || event.key === 'PageUp')) {
        step(event.key === 'PageDown' ? 1 : -1);
      }
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [open, setModel, fresh]);

  const recent = cachedTabIds(model);
  const cached = new Set([...recent].filter((id) => visited.has(id) || id === model.activeId));
  const views = useMemo(
    () => model.tabs.map((tab) => ({ id: tab.id, title: tabTitle(tab), status: tab.status, unseen: tab.unseen })),
    [model.tabs],
  );

  return (
    <div className="page-bleed stabs">
      <SearchTabBar
        tabs={views}
        activeId={model.activeId}
        notice={notice}
        onActivate={(id) => setModel((current) => activateTab(current, id))}
        onNew={() => open(freshSearchState())}
        onClose={close}
        onDuplicate={(id) =>
          setModel((current) => {
            const result = duplicateTab(current, id);
            if (result.full) setNotice(FULL_NOTICE);
            return result.model;
          })
        }
        onRename={(id, title) => setModel((current) => renameTab(current, id, title))}
        onCloseOthers={(id) => setModel((current) => closeOthers(current, id, fresh))}
        onCloseRight={(id) => setModel((current) => closeToRight(current, id, fresh))}
        onMove={(from, to) => setModel((current) => moveTab(current, from, to))}
      />
      {model.tabs
        .filter((tab) => cached.has(tab.id))
        .map((tab) => (
          <div
            key={tab.id}
            id={tabPanelId(tab.id)}
            role="tabpanel"
            aria-label={tabTitle(tab)}
            className="stabs__panel"
            hidden={tab.id !== model.activeId}
          >
            <SearchSession
              active={tab.id === model.activeId}
              initial={{ state: tab.state, ui: tab.ui }}
              onChange={(state: SearchState, ui: TabUi) => setModel((current) => updateTab(current, tab.id, { state, ui }))}
              onStatus={(status: TabStatus) => setModel((current) => setTabStatus(current, tab.id, status))}
            />
          </div>
        ))}
    </div>
  );
}
