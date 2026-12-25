/**
 * 콘솔 틀(J6 구조 → J10 셸 스타일 3차): 상단 2단(GNB · 네비게이션 막대) · 좌측 메뉴 · 본문.
 *
 * - GNB(고정): 제품 표지(J12 BrandMark — 메인 파란색 둥근 정사각형 위 흰 "T") + 제품명(한 곳에만) · 전역 도구 아이콘(알림·연결·벽걸이·테마·사용자). 대메뉴 탭은 두지 않는다.
 * - 네비게이션 막대(밝은 바탕): 맨 왼쪽 ≡(좌측 메뉴 접기·펼치기) · 경로(알약 모양, 마지막 = 화면 이름 h1) · 화면 도구(PageTools) · 기간 알약.
 * - 좌측 메뉴는 네비게이션 막대 아래에서 시작한다(대메뉴 6개 + 지금 대메뉴의 하위 메뉴). 접으면 아이콘 레일.
 *   2차(남색 GNB에 대메뉴)를 사용자가 되돌렸다 — 경위는 docs/plan/tasks/J10.md "셸 스타일".
 * - 벽걸이 모드: 좌측 메뉴·≡를 숨기고 GNB는 상태(알림·연결)와 모드 끄기만 남긴다(shell.css).
 *
 * 단계 2의 `web/shell`로 이어진다 (target-architecture.md §3.2). 로그인은 앱의 문(AuthGate, J34)이 하고, 셸은 내 계정 메뉴(`account`)와
 * 세션 만료 창(`overlay`)을 받아 그린다. 권한으로 메뉴를 거르는 것은 앱이 메뉴 트리를 만들 때 한다(`buildNavSections`의 `accountAdmin`).
 *
 * 접근성: 본문 건너뛰기 링크를 두고, 화면을 옮기면 화면 제목(h1)으로 포커스를 옮긴다 —
 * 해시 라우팅은 페이지를 다시 읽지 않아서 스크린 리더가 화면이 바뀐 것을 모른다.
 */
import { useEffect, useRef, type ReactNode } from 'react';
import { apiConfig } from '@web/api-client';
import { BrandMark, Icon } from '@web/design-system';
import { AccountMenu, type AccountMenuProps } from './AccountMenu.tsx';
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
  /**
   * 메뉴에 없는 화면(드릴다운 전용 콘텐츠 화면, J14)의 제목. 메뉴에서 경로를 찾지 못했을 때만 쓴다.
   */
  readonly fallbackTitle?: string;
  /** 내 계정 메뉴(J34, AF-D10). 없으면 자리만 둔 사용자 단추를 그린다(로그인이 없는 구성). */
  readonly account?: AccountMenuProps;
  /** 본문 위에 덮는 것(세션 만료 로그인 창 등, AF-D7). 셸은 그대로 두고 그 위에 그린다. */
  readonly overlay?: ReactNode;
  readonly children: ReactNode;
}

const MAIN_ID = 'console-main';
const SIDE_ID = 'console-side';

/** 제품 이름(GNB 한 곳에만). 배포물 이름 Clips(ADR-0008 — 제품명은 배포물에만) + 이 빌드가 PoC 콘솔이라는 것. */
export const PRODUCT_NAME = 'Clips PoC 콘솔';

export function AppShell({ sections, current, onNavigate, context, alerts, fallbackTitle, account, overlay, children }: AppShellProps) {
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
          <BrandMark size={28} className="shell__logo" />
          <span className="shell__product">{PRODUCT_NAME}</span>
        </a>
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
          {account === undefined ? (
            <button
              type="button"
              className="shell__iconbutton shell__user"
              aria-disabled="true"
              aria-label="사용자 메뉴 (준비 중)"
              title="사용자 메뉴: 로그인이 없는 구성이다"
            >
              <Icon name="user" />
            </button>
          ) : (
            <AccountMenu {...account} />
          )}
        </div>
      </header>
      <div className="shell__pagehead">
        <button
          type="button"
          className="shell__iconbutton shell__collapse"
          aria-label={collapse.collapsed ? '메뉴 펼치기' : '메뉴 접기'}
          aria-expanded={!collapse.collapsed}
          aria-controls={SIDE_ID}
          title={`${collapse.collapsed ? '메뉴 펼치기' : '메뉴 접기'} ( [ )`}
          onClick={collapse.toggle}
        >
          <Icon name="menu" />
        </button>
        <nav className="shell__crumbs" aria-label="경로">
          {/* 앞 경로(대메뉴 › 묶음, J10)는 알약, 마지막 화면 이름(h1)은 강조한 알약. */}
          {location !== null &&
            crumbs(location).map((part) => (
              <span key={part} className="shell__crumb">
                {part}
              </span>
            ))}
          <h1 className="shell__title" ref={title} tabIndex={-1}>
            {location?.screen.label ?? fallbackTitle ?? ''}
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
        sections={sections}
        currentSection={location?.section ?? null}
        current={current}
        onNavigate={onNavigate}
        collapsed={collapse.collapsed}
        target={target}
      />
      <main className="shell__main" id={MAIN_ID} tabIndex={-1}>
        {children}
      </main>
      {overlay}
    </div>
  );
}

