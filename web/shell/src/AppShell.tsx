/**
 * 콘솔 틀(J6 구조 → J10 셸 스타일 2차): 상단 바(GNB) · 그 아래 막대(≡ · 경로 · 화면 도구) · 좌측 메뉴(지금 대메뉴의 하위 메뉴) · 본문.
 *
 * - 상단 바(전체 폭 고정): 로고 표식 + 제품명(한 곳에만) · 대메뉴 6개(아이콘 + 라벨) · 전역 도구 아이콘(알림·연결·벽걸이·테마·사용자).
 * - 아래 막대: 맨 왼쪽 ≡(좌측 메뉴 열고 닫기) · 경로("Search > Logs", 마지막이 화면 이름 h1) · 오른쪽에 화면 도구(PageTools)와 기간 알약.
 * - 좌측 메뉴는 고른 대메뉴의 하위 메뉴만 보인다. ≡로 완전히 닫힌다(폭 0) — 검색 표가 가장 넓어진다.
 *   근거와 바뀐 경위(1차 "상단 메뉴 없앰"을 2차에서 되돌림): docs/plan/tasks/J10.md "셸 스타일".
 * - 벽걸이 모드: 좌측 메뉴·대메뉴·≡를 숨기고 상단 바는 상태(알림·연결)와 모드 끄기만 남긴다(shell.css).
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
const SIDE_ID = 'console-side';

/** 제품 이름. 배포물 이름(ADR-0008)이 정해지기 전까지 PoC 이름을 쓴다. 상단 바 한 곳에만 쓴다. */
export const PRODUCT_NAME = 'PoC 콘솔';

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

  // 로고를 누르면 첫 대메뉴의 첫 화면(기본 화면)으로 간다.
  const homePath = sections[0] === undefined ? null : sectionPath(sections[0]);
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
        <a
          className="shell__brand"
          href={`#${homePath ?? ''}`}
          aria-label={`${PRODUCT_NAME} 처음 화면`}
          onClick={(event) => {
            if (homePath !== null) routeClick(event, homePath, onNavigate);
          }}
        >
          <LogoMark />
          <span className="shell__product">{PRODUCT_NAME}</span>
        </a>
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
                // 대메뉴는 화면이 아니라 화면 묶음이다. 지금 화면은 좌측 메뉴가 aria-current="page"로 알린다.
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
      <div className="shell__pagehead">
        <button
          type="button"
          className="shell__iconbutton shell__collapse"
          aria-label={collapse.collapsed ? '메뉴 열기' : '메뉴 닫기'}
          aria-expanded={!collapse.collapsed}
          aria-controls={SIDE_ID}
          title={`${collapse.collapsed ? '메뉴 열기' : '메뉴 닫기'} ( [ )`}
          onClick={collapse.toggle}
        >
          <Icon name="menu" />
        </button>
        <nav className="shell__crumbs" aria-label="경로">
          {/* 앞 경로(대메뉴 > 묶음, J10). 화면 이름은 제목(h1)이다. */}
          {location !== null &&
            crumbs(location).map((part) => (
              <span key={part} className="shell__crumb">
                {part}
              </span>
            ))}
          <h1 className="shell__title" ref={title} tabIndex={-1}>
            {location?.screen.label ?? ''}
          </h1>
        </nav>
        {/* 화면별 도구 자리(PageTools). */}
        <div className="shell__pagetools" id={PAGE_TOOLS_SLOT_ID} />
        {context !== undefined && (
          <div className="shell__context">
            <Icon name="clock" size="sm" />
            {context}
          </div>
        )}
      </div>
      <SideNav
        id={SIDE_ID}
        currentSection={location?.section ?? null}
        current={current}
        onNavigate={onNavigate}
        collapsed={collapse.collapsed}
        target={target}
      />
      <main className="shell__main" id={MAIN_ID} tabIndex={-1}>
        {children}
      </main>
    </div>
  );
}

/** 로고 표식: 굵은 기하 "T"(직접 그린 모양, 흰색). 타사 로고를 쓰지 않는다. */
function LogoMark() {
  return (
    <svg className="shell__logo" viewBox="0 0 24 24" aria-hidden="true" focusable="false">
      <path d="M3 3h18v5.5h-6.25V21h-5.5V8.5H3z" fill="currentColor" />
    </svg>
  );
}
