/**
 * 좌측 메뉴(LNB, J6). 접으면 아이콘만 남는 레일이 된다.
 *
 * 규칙(모든 섹션에서 같다, 근거: docs/plan/tasks/J6.md "좌측 메뉴 규칙"): 섹션 전체를 아이콘과 함께 늘어놓고,
 * 지금 섹션에 2단계가 있으면 그 화면들을 바로 아래에 펼친다. 2단계가 없는 섹션은 섹션 항목이 곧 화면 링크다.
 * 대메뉴 안의 묶음(System › Ingestion, J10)은 누를 수 없는 작은 제목과 그 아래 목록으로 그린다. 바깥 도구는 새 탭으로 연다.
 *
 * J10 셸 스타일 3차: 네비게이션 막대 아래에서 시작한다(브랜드 막대·제품명 없음 — 제품명은 GNB 한 곳). 접기는 네비게이션 막대의 ≡.
 * 설정(System)은 일하는 메뉴와 가는 선으로 나눈다. 고른 화면은 메인 색 옅은 바탕 + 메인 색 글자·아이콘 + 왼쪽 3px 막대, 고른 대메뉴는 글자·아이콘만 메인 색.
 *
 * 접힘 상태는 저장해서 다시 열어도 유지한다. `[` 키로도 접고 편다(입력 중에는 듣지 않는다).
 * 접힌 레일에서도 글자는 화면에서만 숨기고 접근성 이름으로 남긴다. 이름은 hover·포커스 때 툴팁으로 보인다.
 */
import { useCallback, useEffect, useState } from 'react';
import { Icon } from '@web/design-system';
import { hasSubmenu, navBlocks, sectionPath, type NavScreen, type NavSection } from './nav.ts';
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
  readonly sections: readonly NavSection[];
  readonly currentSection: NavSection | null;
  readonly current: string;
  readonly onNavigate: (path: string) => void;
  /** 접혔는가(아이콘 레일). 열고 닫는 단추는 네비게이션 막대에 있다. */
  readonly collapsed: boolean;
  /** 레일 아래쪽에 작게 적는 API 주소. 접히면 숨긴다. */
  readonly target: string;
}

/** 이 대메뉴 앞에 가는 구분선을 둔다: 일하는 메뉴(보기·찾기·지켜보기)와 설정(System)을 나눈다. */
const DIVIDER_BEFORE = new Set(['system']);

export function SideNav({ id, sections, currentSection, current, onNavigate, collapsed, target }: SideNavProps) {
  return (
    <aside className={collapsed ? 'shell__side shell__side--rail' : 'shell__side'} id={id}>
      <nav aria-label="화면 메뉴" className="shell__lnb">
        <ul className="shell__lnblist">
          {sections.map((section) => {
            const path = sectionPath(section);
            if (path === null) return null;
            const active = section.id === currentSection?.id;
            const submenu = hasSubmenu(section);
            return (
              <li key={section.id} className={DIVIDER_BEFORE.has(section.id) ? 'shell__lnbdivided' : undefined}>
                <a
                  href={`#${path}`}
                  className={active ? 'shell__lnbitem shell__lnbitem--active' : 'shell__lnbitem'}
                  data-label={section.label}
                  // 2단계가 없는 섹션은 이 링크가 곧 화면이다. 2단계가 있으면 화면은 아래 하위 항목이 알린다.
                  aria-current={!submenu && path === current ? 'page' : undefined}
                  onClick={(event) => routeClick(event, path, onNavigate)}
                >
                  <Icon name={section.icon} />
                  <span className="shell__lnbtext">{section.label}</span>
                </a>
                {submenu && active && (
                  <ul className="shell__lnbsub" aria-label={`${section.label} 화면`}>
                    {navBlocks(section).map((block) =>
                      block.kind === 'screen' ? (
                        <li key={block.screen.path}>
                          <ScreenLink screen={block.screen} current={current} onNavigate={onNavigate} />
                        </li>
                      ) : (
                        <li key={`group:${block.label}`} className="shell__lnbgroup">
                          <span className="shell__lnbgrouplabel" aria-hidden="true">
                            {block.label}
                          </span>
                          <ul className="shell__lnbsub shell__lnbsub--group" aria-label={block.label}>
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
                )}
              </li>
            );
          })}
        </ul>
      </nav>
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
        className="shell__lnbitem shell__lnbitem--sub"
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
  const dimmed = screen.dimmed === true;
  return (
    <a
      href={`#${screen.path}`}
      className={dimmed ? 'shell__lnbitem shell__lnbitem--sub shell__lnbitem--dimmed' : 'shell__lnbitem shell__lnbitem--sub'}
      data-label={screen.note === undefined ? screen.label : `${screen.label} — ${screen.note}`}
      title={screen.note}
      aria-current={screen.path === current ? 'page' : undefined}
      onClick={(event) => routeClick(event, screen.path, onNavigate)}
    >
      <Icon name={screen.icon} />
      <span className="shell__lnbtext">
        {screen.label}
        {screen.note !== undefined && <span className="ds-sr-only"> ({screen.note})</span>}
      </span>
      {screen.badge !== undefined && screen.badge > 0 && (
        <span className="shell__lnbbadge" aria-label={`${screen.badge}건`}>
          {screen.badge > 99 ? '99+' : screen.badge}
        </span>
      )}
    </a>
  );
}
