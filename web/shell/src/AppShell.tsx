/**
 * 콘솔 틀(J6): 상단 전역 바(GNB) · 좌측 메뉴(LNB) · 페이지 머리말 · 본문.
 *
 * - GNB 왼쪽: 이름 + 1단계 메뉴. 오른쪽: 전역 컨텍스트(공유 기간·범위), 알림 벨, 연결 상태, 벽걸이 모드, 테마,
 *   사용자 메뉴 자리. 화면마다 바뀌지 않는 것은 모두 여기 있다.
 * - 페이지 머리말: 화면 제목과 화면 전용 도구(PageTools)만 둔다.
 * - 벽걸이 모드: 좌측 메뉴를 숨기고 GNB는 상태(알림·연결)와 모드 끄기만 남긴다(shell.css).
 *
 * 단계 2의 `web/shell`로 이어진다 (target-architecture.md §3.2). 로그인·권한 기반 메뉴는 없다 — 사용자 메뉴는 자리만 둔다.
 *
 * 접근성: 본문 건너뛰기 링크를 두고, 화면을 옮기면 화면 제목(h1)으로 포커스를 옮긴다 —
 * 해시 라우팅은 페이지를 다시 읽지 않아서 스크린 리더가 화면이 바뀐 것을 모른다.
 */
import { useEffect, useRef, type ReactNode } from 'react';
import { apiConfig } from '@web/api-client';
import { Icon } from '@web/design-system';
import { ConnectionBadge } from './ConnectionBadge.tsx';
import { NotificationBell, type NotificationBellProps } from './NotificationBell.tsx';
import { PAGE_TOOLS_SLOT_ID } from './PageTools.tsx';
import { SideNav, routeClick, useNavCollapse } from './SideNav.tsx';
import { ThemeToggle } from './ThemeToggle.tsx';
import { useWallMode } from './WallMode.ts';
import { crumbs, locate, sectionPath, type NavSection } from './nav.ts';
import './shell.css';

export interface AppShellProps {
  readonly sections: readonly NavSection[];
  /** 지금 열린 경로 (`/monitor/system` 등). */
  readonly current: string;
  readonly onNavigate: (path: string) => void;
  /** GNB에 보여줄 전역 컨텍스트 요약(공유 기간·범위). 없으면 그리지 않는다. */
  readonly context?: ReactNode;
  /** 알림 벨에 넘길 목록. 없으면 벨을 그리지 않는다. */
  readonly alerts?: NotificationBellProps;
  readonly children: ReactNode;
}

const MAIN_ID = 'console-main';

export function AppShell({ sections, current, onNavigate, context, alerts, children }: AppShellProps) {
  // 설정 한 곳(api-client/config.ts)이 정한 주소를 그대로 보여준다.
  // 목에 붙었는지 실제 서버에 붙었는지 화면에서 바로 알 수 있어야 한다.
  const target = apiConfig.baseUrl.length === 0 ? '같은 오리진 (개발 서버 프록시)' : apiConfig.baseUrl;
  const location = locate(current, sections);
  const collapse = useNavCollapse();
  const wall = useWallMode();
  const title = useRef<HTMLHeadingElement | null>(null);
  const shownPath = useRef(current);

  useEffect(() => {
    // 처음 열 때는 포커스를 옮기지 않는다(주소창·브라우저 기본 흐름을 깨지 않게). "첫 렌더" 표시 대신 직전 경로와
    // 비교한다 — 개발 모드(StrictMode)는 effect를 두 번 돌려서 첫 렌더 표시가 두 번째에 풀려 버린다.
    if (shownPath.current === current) return;
    shownPath.current = current;
    title.current?.focus();
  }, [current]);

  const classes = ['shell'];
  if (collapse.collapsed) classes.push('shell--collapsed');

  return (
    <div className={classes.join(' ')}>
      <a
        className="shell__skip"
        href={`#${MAIN_ID}`}
        onClick={(event) => {
          // 해시 라우팅과 겹치지 않게 해시를 바꾸지 않고 포커스만 옮긴다.
          event.preventDefault();
          document.getElementById(MAIN_ID)?.focus();
        }}
      >
        본문으로 건너뛰기
      </a>
      <header className="shell__gnb">
        <div className="shell__brand">PoC 콘솔</div>
        <nav aria-label="주 메뉴" className="shell__gnbnav">
          {sections.map((section) => {
            const path = sectionPath(section);
            if (path === null) return null;
            const active = section.id === location?.section.id;
            return (
              <a
                key={section.id}
                href={`#${path}`}
                className="shell__gnbitem"
                // 섹션은 화면이 아니라 화면 묶음이다. 지금 화면은 좌측 메뉴가 aria-current="page"로 알린다.
                aria-current={active ? 'true' : undefined}
                onClick={(event) => routeClick(event, path, onNavigate)}
              >
                <Icon name={section.icon} />
                <span className="shell__gnblabel">{section.label}</span>
              </a>
            );
          })}
        </nav>
        <div className="shell__gnbtools">
          {context !== undefined && (
            <div className="shell__context">
              <Icon name="clock" size="sm" />
              {context}
            </div>
          )}
          {alerts !== undefined && <NotificationBell {...alerts} />}
          <ConnectionBadge target={target} />
          <button
            type="button"
            className="shell__iconbutton"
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
            className="shell__iconbutton shell__user"
            aria-disabled="true"
            aria-label="사용자 메뉴 (준비 중)"
            title="사용자 메뉴: 로그인·권한은 단계 2에서 붙는다"
          >
            <Icon name="user" />
          </button>
        </div>
      </header>
      <SideNav
        sections={sections}
        currentSection={location?.section ?? null}
        current={current}
        onNavigate={onNavigate}
        collapse={collapse}
        target={target}
      />
      <div className="shell__body">
        <div className="shell__pagehead">
          {/* 앞 경로(대메뉴 / 묶음, J10). 화면 이름은 제목이다. */}
          {location !== null &&
            crumbs(location).map((part) => (
              <span key={part} className="shell__crumb">
                {part}
              </span>
            ))}
          <h1 className="shell__title" ref={title} tabIndex={-1}>
            {location?.screen.label ?? ''}
          </h1>
          {/* 화면별 도구 자리(PageTools). */}
          <div className="shell__pagetools" id={PAGE_TOOLS_SLOT_ID} />
        </div>
        <main className="shell__main" id={MAIN_ID} tabIndex={-1}>
          {children}
        </main>
      </div>
    </div>
  );
}
