/**
 * v2 콘솔 틀(J7): 전역 바(GNB) · 좌측 메뉴(LNB, 접으면 아이콘 레일) · 텔레메트리 줄 · 페이지 머리말 · 본문.
 *
 * 메뉴 구조·규칙은 v1(J6)과 같다 — `@web/shell`의 `NAV_SECTIONS`·`locate`·`useNavCollapse`(`[` 키·저장)를 그대로 쓴다.
 * 생김새만 v2 것이다: 클래스가 `v2-*`이고 콘셉트 CSS(`concepts/*.css`)가 `<html data-concept>`로 모양을 정한다.
 * 벨·연결 상태·테마 토글은 v1 컴포넌트를 쓰고 콘셉트 CSS가 덧칠한다(동작·접근성 규칙을 두 벌로 만들지 않는다).
 *
 * 화면의 도구는 v1 화면이 `PageTools`로 `PAGE_TOOLS_SLOT_ID` 자리에 꽂는다. 이 틀이 그 자리를 둔다.
 * 화면을 옮기면 제목(h1)으로 포커스를 옮긴다(해시 라우팅은 스크린 리더에 화면 바뀜을 알리지 않는다, J6과 같다).
 */
import { useEffect, useRef, type ReactNode } from 'react';
import { apiConfig } from '@web/api-client';
import { Icon } from '@web/design-system';
import {
  ConnectionBadge,
  NotificationBell,
  PAGE_TOOLS_SLOT_ID,
  ThemeToggle,
  hasSubmenu,
  locate,
  routeClick,
  sectionPath,
  useNavCollapse,
  useWallMode,
  visibleScreens,
  type NavSection,
  type NotificationBellProps,
} from '@web/shell';
import { ConceptSwitcher } from './ConceptSwitcher.tsx';

export interface V2ShellProps {
  readonly sections: readonly NavSection[];
  readonly current: string;
  readonly onNavigate: (path: string) => void;
  /** 전역 컨텍스트 요약(공유 기간·범위). */
  readonly context?: ReactNode;
  readonly alerts?: NotificationBellProps;
  /** 머리말 위 한 줄(텔레메트리). 없으면 그리지 않는다. */
  readonly strip?: ReactNode;
  readonly children: ReactNode;
}

const MAIN_ID = 'console-main';

export function V2Shell({ sections, current, onNavigate, context, alerts, strip, children }: V2ShellProps) {
  const target = apiConfig.baseUrl.length === 0 ? '같은 오리진 (개발 서버 프록시)' : apiConfig.baseUrl;
  const location = locate(current, sections);
  const collapse = useNavCollapse();
  const wall = useWallMode();
  const title = useRef<HTMLHeadingElement | null>(null);
  const shownPath = useRef(current);

  useEffect(() => {
    // 처음 열 때는 포커스를 옮기지 않는다. 직전 경로와 비교하는 이유는 shell/AppShell.tsx와 같다(StrictMode).
    if (shownPath.current === current) return;
    shownPath.current = current;
    title.current?.focus();
  }, [current]);

  return (
    <div className={collapse.collapsed ? 'v2 v2--collapsed' : 'v2'}>
      <a
        className="v2-skip"
        href={`#${MAIN_ID}`}
        onClick={(event) => {
          event.preventDefault();
          document.getElementById(MAIN_ID)?.focus();
        }}
      >
        본문으로 건너뛰기
      </a>
      <header className="v2-gnb">
        <div className="v2-brand">
          <span className="v2-brand__mark" aria-hidden="true" />
          <span className="v2-brand__name">콘솔</span>
          <span className="v2-brand__ver">v2</span>
        </div>
        <nav aria-label="주 메뉴" className="v2-gnb__nav">
          {sections.map((section) => {
            const path = sectionPath(section);
            if (path === null) return null;
            const active = section.id === location?.section.id;
            return (
              <a
                key={section.id}
                href={`#${path}`}
                className="v2-gnb__item"
                aria-current={active ? 'true' : undefined}
                onClick={(event) => routeClick(event, path, onNavigate)}
              >
                <Icon name={section.icon} />
                <span className="v2-gnb__label">{section.label}</span>
              </a>
            );
          })}
        </nav>
        <div className="v2-gnb__tools">
          {context !== undefined && (
            <div className="v2-context">
              <Icon name="clock" size="sm" />
              {context}
            </div>
          )}
          <ConceptSwitcher />
          {alerts !== undefined && <NotificationBell {...alerts} />}
          <ConnectionBadge target={target} />
          <button
            type="button"
            className="shell__iconbutton v2-wall"
            aria-pressed={wall.on}
            aria-label={wall.on ? '벽걸이 모드 끄기' : '벽걸이 모드'}
            title={wall.on ? '벽걸이 모드 끄기 (Esc)' : '벽걸이 모드: 전체 화면, 메뉴 숨김, 글자 확대'}
            onClick={wall.toggle}
          >
            <Icon name={wall.on ? 'minimize' : 'maximize'} />
          </button>
          <ThemeToggle />
          <button
            type="button"
            className="shell__iconbutton v2-user"
            aria-disabled="true"
            aria-label="사용자 메뉴 (준비 중)"
            title="사용자 메뉴: 로그인·권한은 단계 2에서 붙는다"
          >
            <Icon name="user" />
          </button>
        </div>
      </header>
      <aside className="v2-lnb">
        <nav aria-label="화면 메뉴">
          <ul className="v2-lnb__list">
            {sections.map((section) => {
              const path = sectionPath(section);
              if (path === null) return null;
              const active = section.id === location?.section.id;
              const sub = active && hasSubmenu(section);
              return (
                <li key={section.id}>
                  <a
                    href={`#${path}`}
                    className={active ? 'v2-lnb__item v2-lnb__item--active' : 'v2-lnb__item'}
                    aria-current={!sub && current === path ? 'page' : undefined}
                    data-label={section.label}
                    onClick={(event) => routeClick(event, path, onNavigate)}
                  >
                    <Icon name={section.icon} />
                    <span className="v2-lnb__text">{section.label}</span>
                  </a>
                  {sub && (
                    <ul className="v2-lnb__sub" aria-label={`${section.label} 화면`}>
                      {visibleScreens(section).map((screen) => (
                        <li key={screen.path}>
                          <a
                            href={`#${screen.path}`}
                            className="v2-lnb__item v2-lnb__item--sub"
                            aria-current={current === screen.path ? 'page' : undefined}
                            data-label={screen.label}
                            onClick={(event) => routeClick(event, screen.path, onNavigate)}
                          >
                            <Icon name={screen.icon} />
                            <span className="v2-lnb__text">{screen.label}</span>
                          </a>
                        </li>
                      ))}
                    </ul>
                  )}
                </li>
              );
            })}
          </ul>
        </nav>
        <div className="v2-lnb__foot">
          <span className="v2-lnb__target" title="api-client/config.ts의 VITE_API_BASE_URL">
            {target}
          </span>
          <button
            type="button"
            className="shell__iconbutton v2-lnb__collapse"
            aria-pressed={collapse.collapsed}
            aria-label={collapse.collapsed ? '메뉴 펼치기' : '메뉴 접기'}
            title={collapse.collapsed ? '메뉴 펼치기 ([)' : '메뉴 접기 ([)'}
            onClick={collapse.toggle}
          >
            <Icon name={collapse.collapsed ? 'panel-left-open' : 'panel-left-close'} />
          </button>
        </div>
      </aside>
      <div className="v2-body">
        {strip}
        <div className="v2-pagehead">
          {location !== null && hasSubmenu(location.section) && (
            <span className="v2-crumb">{location.section.label}</span>
          )}
          <h1 className="v2-title" ref={title} tabIndex={-1}>
            {location?.screen.label ?? ''}
          </h1>
          <div className="v2-pagetools" id={PAGE_TOOLS_SLOT_ID} />
        </div>
        <main className="v2-main" id={MAIN_ID} tabIndex={-1}>
          {children}
        </main>
      </div>
    </div>
  );
}
