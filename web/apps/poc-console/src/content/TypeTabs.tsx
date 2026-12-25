/**
 * 장비 유형 탭 줄(J39, docs/ui/type-tabs.md T1) — Dashboard·Monitor·Analysis·Report가 함께 쓰는 한 모양.
 *
 * - 첫 탭 "통합", 그다음 등록된 장비 유형(부르는 쪽이 순서대로 준다), 줄 끝 흐린 "＋ 다른 장비 유형"(SC2-D16).
 * - WAI-ARIA 탭: `role="tablist"`, 초점은 고른 탭 하나(roving tabindex), `←` `→` `Home` `End`로 옮기며 고른다.
 * - 탭 이름 앞 작은 숫자(1~9)는 화면 단축키 안내다(키 처리는 화면이 한다 — 패널·메뉴가 열렸을 때 막아야 해서).
 * - 탭 이름 옆 머리 숫자(`badge`)는 부르는 쪽이 그려 준다 — 무엇을 셀지는 콘텐츠가 정하고 이 부품은 자리만 둔다.
 *
 * 탭의 원천(한 보드의 보기 `views[]`든, 메뉴 × 유형 보드든)과 무관하게 같은 모양이 되도록 원천을 모르는 순수 표시 부품으로 둔다.
 */
import { useEffect, useRef, useState, type ReactNode } from 'react';
import { Popover } from '@web/design-system';
import { PATHS } from '@web/shell';

export interface TypeTab {
  /** 탭 키(주소 `?tab=`·`?view=` 값). 화면 안에서 유일. */
  readonly id: string;
  readonly label: string;
  /** 탭 이름 옆 머리 숫자. 없으면 그리지 않는다. */
  readonly badge?: ReactNode;
}

export interface TypeTabsProps {
  /** 탭 줄 이름(화면 낭독용, 예: "보안 관제 탭"). */
  readonly label: string;
  readonly tabs: readonly TypeTab[];
  /** 장비가 등록되지 않아 숨긴 유형의 이름들. 비면 "＋" 칸을 그리지 않는다. */
  readonly hidden: readonly string[];
  /** 주소가 숨은 유형을 가리켰다 — "＋" 목록을 처음부터 연다. */
  readonly openHidden?: boolean;
  readonly current: string | null;
  readonly onSelect: (id: string) => void;
  /** 탭 패널 id(`aria-controls`). 탭 id는 이 값에서 만든다(`typeTabId`). */
  readonly panelId: string;
}

export function typeTabId(panelId: string, tabId: string): string {
  return `${panelId}-tab-${tabId}`;
}

export function TypeTabs({ label, tabs, hidden, openHidden = false, current, onSelect, panelId }: TypeTabsProps) {
  const holder = useRef<HTMLDivElement | null>(null);

  const focusTab = (tabId: string): void => {
    holder.current?.querySelector<HTMLButtonElement>(`#${CSS.escape(typeTabId(panelId, tabId))}`)?.focus();
  };

  return (
    <div className="cb-tabs" ref={holder}>
      <div className="cb-tabs__list" role="tablist" aria-label={label}>
        {tabs.map((tab, at) => (
          <button
            key={tab.id}
            id={typeTabId(panelId, tab.id)}
            type="button"
            role="tab"
            className="cb-tabs__tab"
            aria-selected={tab.id === current}
            aria-controls={panelId}
            tabIndex={tab.id === current ? 0 : -1}
            onClick={() => onSelect(tab.id)}
            onKeyDown={(event) => {
              if (event.key !== 'ArrowRight' && event.key !== 'ArrowLeft' && event.key !== 'Home' && event.key !== 'End') return;
              event.preventDefault();
              const n = tabs.length;
              const next =
                event.key === 'Home' ? 0 : event.key === 'End' ? n - 1 : (at + (event.key === 'ArrowRight' ? 1 : -1) + n) % n;
              const target = tabs[next];
              if (target === undefined) return;
              onSelect(target.id);
              requestAnimationFrame(() => focusTab(target.id));
            }}
          >
            <span className="cb-tabs__key" aria-hidden="true">
              {at + 1 <= 9 ? at + 1 : ''}
            </span>
            {tab.label}
            {tab.badge}
          </button>
        ))}
      </div>
      <HiddenTypes hidden={hidden} openFirst={openHidden} />
    </div>
  );
}

function HiddenTypes({ hidden, openFirst }: { readonly hidden: readonly string[]; readonly openFirst: boolean }) {
  const anchor = useRef<HTMLButtonElement | null>(null);
  const [open, setOpen] = useState(openFirst);
  useEffect(() => {
    if (openFirst) setOpen(true);
  }, [openFirst]);
  if (hidden.length === 0) return null;
  return (
    <>
      <button
        ref={anchor}
        type="button"
        className="cb-tabs__more"
        aria-haspopup="dialog"
        aria-expanded={open}
        title="장비가 등록되지 않은 유형"
        onClick={() => setOpen((value) => !value)}
      >
        ＋ 다른 장비 유형
      </button>
      <Popover open={open} onClose={() => setOpen(false)} anchor={anchor} label="다른 장비 유형" align="end" width={280}>
        <div className="cb-hidden">
          <p className="cb-hidden__head">등록된 장비가 없어 숨긴 유형</p>
          <ul>
            {hidden.map((name) => (
              <li key={name}>{name}</li>
            ))}
          </ul>
          <p className="cb-hidden__sub">
            <a href={`#${PATHS.devices}`}>System › Devices</a>에서 이 유형의 장비를 등록하면 탭이 생긴다.
          </p>
        </div>
      </Popover>
    </>
  );
}
