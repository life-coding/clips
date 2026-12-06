/**
 * 검색 탭 줄 (J8 범위 추가, Discover의 탭 배치·동작).
 *
 * - 탭: 상태 표시(도는 표시 = 검색 중, 점 = 뒤에서 끝난 새 결과) · 이름 · 메뉴(…) · 닫기(×).
 *   가운데 단추 누르기로 닫고, 두 번 누르면 이름을 바꾼다, 끌어서 순서를 바꾼다, 오른쪽 누르기도 메뉴를 연다.
 * - 메뉴: 복제 · 이름 바꾸기 · 다른 탭 닫기 · 오른쪽 탭 닫기 · 닫기.
 * - 오른쪽: 새 탭(+) · 모든 탭 목록 · 단축키 도움말. 탭이 넘치면 줄이 가로로 스크롤된다.
 *
 * 탭 이름은 질의에서 온 글자다(로그 값이 섞일 수 있다). React 글자로만 넣는다.
 */
import { useEffect, useRef, useState, type KeyboardEvent as ReactKeyboardEvent } from 'react';
import { HelpTip, Icon, MenuList, Popover, PopoverButton, usePopover, type MenuItem } from '@web/design-system';
import { MAX_TAB_TITLE, MAX_TABS, type TabStatus } from './tabs.ts';

export interface TabView {
  readonly id: string;
  readonly title: string;
  readonly status: TabStatus;
  readonly unseen: boolean;
}

export interface SearchTabBarProps {
  readonly tabs: readonly TabView[];
  readonly activeId: string;
  readonly onActivate: (id: string) => void;
  readonly onNew: () => void;
  readonly onClose: (id: string) => void;
  readonly onDuplicate: (id: string) => void;
  readonly onRename: (id: string, title: string) => void;
  readonly onCloseOthers: (id: string) => void;
  readonly onCloseRight: (id: string) => void;
  readonly onMove: (from: number, to: number) => void;
  /** 상한 등 알림. 없으면 비운다. */
  readonly notice: string | null;
}

/** 탭 패널 id. 탭 단추의 `aria-controls`와 세션 화면이 같이 쓴다. */
export function tabPanelId(id: string): string {
  return `search-tab-panel-${id}`;
}

function accessibleName(tab: TabView): string {
  if (tab.status === 'running') return `${tab.title} (검색 중)`;
  if (tab.unseen) return `${tab.title} (새 결과)`;
  return tab.title;
}

/** 끌기 중인 탭 위치를 담는 데이터 형식. 다른 끌기(글자·파일)와 섞이지 않게 따로 둔다. */
const DRAG_TYPE = 'application/x-search-tab';

function Tab({
  tab,
  index,
  count,
  active,
  props,
}: {
  readonly tab: TabView;
  readonly index: number;
  readonly count: number;
  readonly active: boolean;
  readonly props: SearchTabBarProps;
}) {
  const menu = usePopover();
  const root = useRef<HTMLDivElement | null>(null);
  const [renaming, setRenaming] = useState(false);
  const [draft, setDraft] = useState(tab.title);
  const [dropTarget, setDropTarget] = useState(false);

  useEffect(() => {
    // 지금 탭이 넘친 줄 밖에 있으면 보이게 굴린다(jsdom에는 scrollIntoView가 없다).
    if (active) root.current?.scrollIntoView?.({ block: 'nearest', inline: 'nearest' });
  }, [active]);

  const startRename = (): void => {
    setDraft(tab.title);
    setRenaming(true);
  };
  const commit = (): void => {
    setRenaming(false);
    if (draft !== tab.title) props.onRename(tab.id, draft);
  };

  const onKeyDown = (event: ReactKeyboardEvent<HTMLButtonElement>): void => {
    if (event.key === 'ArrowRight' || event.key === 'ArrowLeft') {
      event.preventDefault();
      const next = props.tabs[(index + (event.key === 'ArrowRight' ? 1 : -1) + count) % count];
      if (next !== undefined) props.onActivate(next.id);
    } else if (event.key === 'Delete') {
      event.preventDefault();
      props.onClose(tab.id);
    } else if (event.key === 'F2') {
      event.preventDefault();
      startRename();
    }
  };

  const classes = ['stab'];
  if (active) classes.push('stab--active');
  if (dropTarget) classes.push('stab--drop');

  return (
    <div
      ref={root}
      className={classes.join(' ')}
      draggable={!renaming}
      onDragStart={(event) => {
        event.dataTransfer.setData(DRAG_TYPE, String(index));
        event.dataTransfer.effectAllowed = 'move';
      }}
      onDragOver={(event) => {
        if (!event.dataTransfer.types.includes(DRAG_TYPE)) return;
        event.preventDefault();
        setDropTarget(true);
      }}
      onDragLeave={() => setDropTarget(false)}
      onDrop={(event) => {
        setDropTarget(false);
        const from = Number(event.dataTransfer.getData(DRAG_TYPE));
        if (Number.isInteger(from)) props.onMove(from, index);
      }}
      onMouseDown={(event) => {
        // 가운데 단추의 자동 스크롤을 막는다(닫기는 auxclick에서).
        if (event.button === 1) event.preventDefault();
      }}
      onAuxClick={(event) => {
        if (event.button !== 1) return;
        event.preventDefault();
        props.onClose(tab.id);
      }}
      onContextMenu={(event) => {
        event.preventDefault();
        menu.setOpen(true);
      }}
    >
      {renaming ? (
        <input
          className="stab__rename"
          aria-label="탭 이름"
          value={draft}
          maxLength={MAX_TAB_TITLE}
          // 이름 바꾸기를 막 시작했다 — 입력으로 바로 들어가야 한다.
          autoFocus
          onChange={(event) => setDraft(event.target.value)}
          onBlur={commit}
          onKeyDown={(event) => {
            if (event.key === 'Enter') {
              event.preventDefault();
              commit();
            } else if (event.key === 'Escape') {
              event.preventDefault();
              event.stopPropagation();
              setRenaming(false);
            }
          }}
        />
      ) : (
        <button
          type="button"
          role="tab"
          className="stab__main"
          aria-selected={active}
          aria-controls={tabPanelId(tab.id)}
          aria-label={accessibleName(tab)}
          tabIndex={active ? 0 : -1}
          title={`${tab.title}\n두 번 누르면 이름 바꾸기 · 가운데 단추로 닫기`}
          onClick={() => props.onActivate(tab.id)}
          onDoubleClick={startRename}
          onKeyDown={onKeyDown}
        >
          {tab.status === 'running' ? (
            <Icon name="loader-circle" size="sm" className="stab__spin" />
          ) : tab.unseen ? (
            <span className="stab__dot" aria-hidden="true" />
          ) : (
            <Icon name="search" size="sm" className="stab__icon" />
          )}
          <span className="stab__title">{tab.title}</span>
        </button>
      )}
      <button
        ref={menu.anchor}
        type="button"
        className="stab__btn stab__more"
        aria-label={`${tab.title} 탭 메뉴`}
        aria-haspopup="dialog"
        aria-expanded={menu.open}
        tabIndex={-1}
        onClick={menu.toggle}
      >
        <Icon name="ellipsis" size="sm" />
      </button>
      <button
        type="button"
        className="stab__btn stab__close"
        aria-label={`${tab.title} 탭 닫기`}
        title="닫기 (Alt+W)"
        tabIndex={-1}
        onClick={() => props.onClose(tab.id)}
      >
        <Icon name="x" size="sm" />
      </button>
      <Popover open={menu.open} onClose={menu.close} anchor={menu.anchor} label={`${tab.title} 탭 동작`}>
        <MenuList
          items={(
            [
            { key: 'dup', label: '복제', icon: 'copy', onSelect: () => props.onDuplicate(tab.id), disabled: count >= MAX_TABS },
            { key: 'rename', label: '이름 바꾸기', icon: 'pencil', onSelect: startRename },
            { key: 'others', label: '다른 탭 닫기', icon: 'x', onSelect: () => props.onCloseOthers(tab.id), disabled: count <= 1 },
            { key: 'right', label: '오른쪽 탭 닫기', icon: 'chevron-right', onSelect: () => props.onCloseRight(tab.id), disabled: index >= count - 1 },
            { key: 'close', label: '닫기', icon: 'trash-2', danger: true, onSelect: () => props.onClose(tab.id) },
            ] satisfies MenuItem[]
          ).map((item) => ({
            ...item,
            onSelect: () => {
              menu.close();
              item.onSelect();
            },
          }))}
        />
      </Popover>
    </div>
  );
}

export function SearchTabBar(props: SearchTabBarProps) {
  const full = props.tabs.length >= MAX_TABS;
  return (
    <div className="stabs__bar">
      <div className="stabs__list" role="tablist" aria-label="검색 탭">
        {props.tabs.map((tab, index) => (
          <Tab key={tab.id} tab={tab} index={index} count={props.tabs.length} active={tab.id === props.activeId} props={props} />
        ))}
      </div>
      <button
        type="button"
        className="ds-iconbutton stabs__new"
        aria-label="새 검색 탭"
        title={full ? `탭은 ${MAX_TABS}개까지 열 수 있다` : '새 검색 탭 (Alt+T)'}
        disabled={full}
        onClick={props.onNew}
      >
        <Icon name="plus" />
      </button>
      <span className="stabs__spacer" />
      {props.notice !== null && (
        <span className="stabs__notice" role="status">
          {props.notice}
        </span>
      )}
      <span className="stabs__count">
        {props.tabs.length}/{MAX_TABS}
      </span>
      <PopoverButton
        icon="list-plus"
        ariaLabel="모든 탭"
        title="모든 탭"
        panelLabel="모든 탭"
        align="end"
        width={320}
        buttonClassName="ds-iconbutton stabs__all"
      >
        {(close) => (
          <MenuList
            items={props.tabs.map((tab) => ({
              key: tab.id,
              label: accessibleName(tab),
              icon: tab.status === 'running' ? 'loader-circle' : 'search',
              pressed: tab.id === props.activeId,
              onSelect: () => {
                close();
                props.onActivate(tab.id);
              },
            }))}
          />
        )}
      </PopoverButton>
      <HelpTip label="검색 탭 단축키">
        새 탭 Alt+T · 탭 닫기 Alt+W · 다음·이전 탭 Alt+] / Alt+[ (브라우저가 넘겨주면 Ctrl+PageDown / Ctrl+PageUp도). 탭은
        {` ${MAX_TABS}`}개까지, 결과는 최근에 본 탭 5개만 들고 있고 그 밖의 탭은 다시 열 때 다시 검색한다.
      </HelpTip>
    </div>
  );
}
