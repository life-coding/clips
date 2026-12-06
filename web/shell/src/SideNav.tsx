/**
 * 좌측 메뉴(LNB, J6 → J10 셸 스타일 2차): **고른 대메뉴의 하위 메뉴만** 보인다(섹션 제목 + 묶음 제목 + 항목).
 * 대메뉴 이동은 상단 바가 한다. 아래 막대의 ≡ 단추로 **완전히 닫힌다**(폭 0, 본문이 넓어진다).
 *
 * 고른 화면은 메인 색 옅은 바탕 + 메인 색 글자·아이콘 + 메뉴 왼쪽 끝 3px 막대로 알린다(색만으로 알리지 않게 굵기도 함께).
 * 하위 화면이 하나뿐인 대메뉴(Dashboard·Report 등)도 메뉴를 그대로 두고 항목 하나만 보인다 — 열고 닫을 때 본문 폭이 화면마다 바뀌지 않게.
 *
 * 열림 상태는 저장해서 다시 열어도 유지한다. `[` 키로도 열고 닫는다(입력 중에는 듣지 않는다).
 */
import { useCallback, useEffect, useState } from 'react';
import { Icon } from '@web/design-system';
import { navBlocks, type NavScreen, type NavSection } from './nav.ts';
import { preferenceStorage } from './storage.ts';

export const NAV_COLLAPSED_KEY = 'console.nav.collapsed';

/** 접고 펴는 단축키. 단일 키라서 입력 칸에서는 듣지 않는다. */
const TOGGLE_KEY = '[';

function isEditable(target: EventTarget | null): boolean {
  if (!(target instanceof HTMLElement)) return false;
  return target.isContentEditable || ['INPUT', 'TEXTAREA', 'SELECT'].includes(target.tagName);
}

export interface NavCollapse {
  readonly collapsed: boolean;
  readonly toggle: () => void;
}

/** 좌측 메뉴 접힘 상태. 저장소를 쓸 수 없으면 펼친 상태로 시작하고 기억하지 않는다. */
export function useNavCollapse(): NavCollapse {
  const [collapsed, setCollapsed] = useState(() => preferenceStorage()?.getItem(NAV_COLLAPSED_KEY) === '1');

  useEffect(() => {
    preferenceStorage()?.setItem(NAV_COLLAPSED_KEY, collapsed ? '1' : '0');
  }, [collapsed]);

  const toggle = useCallback(() => setCollapsed((current) => !current), []);

  useEffect(() => {
    const onKey = (event: KeyboardEvent): void => {
      if (event.key !== TOGGLE_KEY || event.ctrlKey || event.metaKey || event.altKey) return;
      if (isEditable(event.target)) return;
      event.preventDefault();
      toggle();
    };
    document.addEventListener('keydown', onKey);
    return () => document.removeEventListener('keydown', onKey);
  }, [toggle]);

  return { collapsed, toggle };
}

/** 보통 클릭만 해시 라우팅으로 넘긴다. 보조 키(새 탭 열기)는 브라우저에 맡긴다. */
export function routeClick(
  event: { metaKey: boolean; ctrlKey: boolean; shiftKey: boolean; button: number; preventDefault: () => void },
  path: string,
  onNavigate: (path: string) => void,
): void {
  if (event.metaKey || event.ctrlKey || event.shiftKey || event.button !== 0) return;
  event.preventDefault();
  onNavigate(path);
}

export interface SideNavProps {
  /** 좌측 메뉴 요소의 id. ≡ 단추가 `aria-controls`로 가리킨다. */
  readonly id: string;
  readonly currentSection: NavSection | null;
  readonly current: string;
  readonly onNavigate: (path: string) => void;
  /** 닫혔는가. 닫히면 그리지 않는다(폭 0). */
  readonly collapsed: boolean;
  /** 메뉴 아래쪽에 작게 적는 API 주소. */
  readonly target: string;
}

export function SideNav({ id, currentSection, current, onNavigate, collapsed, target }: SideNavProps) {
  // 닫힌 메뉴는 DOM에서도 숨긴다(hidden) — 탭 키가 보이지 않는 링크로 가지 않게. 폭은 shell.css가 0으로 접는다.
  return (
    <aside className="shell__side" id={id} hidden={collapsed}>
      {currentSection !== null && (
        <nav aria-label="화면 메뉴" className="shell__lnb">
          <div className="shell__lnbhead">
            <Icon name={currentSection.icon} />
            <span>{currentSection.label}</span>
          </div>
          <ul className="shell__lnblist" aria-label={`${currentSection.label} 화면`}>
            {navBlocks(currentSection).map((block) =>
              block.kind === 'screen' ? (
                <li key={block.screen.path}>
                  <ScreenLink screen={block.screen} current={current} onNavigate={onNavigate} />
                </li>
              ) : (
                <li key={`group:${block.label}`} className="shell__lnbgroup">
                  <span className="shell__lnbgrouplabel" aria-hidden="true">
                    {block.label}
                  </span>
                  <ul className="shell__lnbsub" aria-label={block.label}>
                    {block.screens.map((screen) => (
                      <li key={screen.path}>
                        <ScreenLink screen={screen} current={current} onNavigate={onNavigate} />
                      </li>
                    ))}
                  </ul>
                </li>
              ),
            )}
          </ul>
        </nav>
      )}
      <div className="shell__sidefoot">
        <span className="shell__target" title="api-client/config.ts의 VITE_API_BASE_URL">
          API: {target}
        </span>
      </div>
    </aside>
  );
}

/** 좌측 메뉴의 화면 링크 하나. 바깥 도구(`externalUrl`)는 해시 라우팅을 거치지 않고 새 탭으로 연다. */
function ScreenLink({
  screen,
  current,
  onNavigate,
}: {
  readonly screen: NavScreen;
  readonly current: string;
  readonly onNavigate: (path: string) => void;
}) {
  if (screen.externalUrl !== undefined) {
    // noopener: 열린 도구 창이 콘솔 창(window.opener)을 건드리지 못하게. noreferrer: 콘솔 주소·상태를 넘기지 않게.
    return (
      <a
        href={screen.externalUrl}
        target="_blank"
        rel="noopener noreferrer"
        className="shell__lnbitem"
        data-label={`${screen.label} (새 탭)`}
      >
        <Icon name={screen.icon} />
        <span className="shell__lnbtext">
          {screen.label}
          <span className="ds-sr-only"> (새 탭)</span>
        </span>
        <Icon name="external-link" size="sm" className="shell__lnbexternal" />
      </a>
    );
  }
  return (
    <a
      href={`#${screen.path}`}
      className="shell__lnbitem"
      data-label={screen.label}
      aria-current={screen.path === current ? 'page' : undefined}
      onClick={(event) => routeClick(event, screen.path, onNavigate)}
    >
      <Icon name={screen.icon} />
      <span className="shell__lnbtext">{screen.label}</span>
    </a>
  );
}
