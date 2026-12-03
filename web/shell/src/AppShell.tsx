/**
 * 콘솔 틀: 사이드 내비, 머리말(화면 이름·공유 컨텍스트·연결 상태·테마), 본문.
 *
 * 단계 2의 `web/shell`로 이어진다 (target-architecture.md §3.2). 지금은 **로그인·권한 기반
 * 메뉴가 없다** — PoC 콘솔은 개발용이고 인증 화면은 J1 범위 밖이다. 자리만 남겨둔다.
 *
 * 접근성: 본문 건너뛰기 링크를 두고, 화면을 옮기면 화면 제목(h1)으로 포커스를 옮긴다 —
 * 해시 라우팅은 페이지를 다시 읽지 않아서 스크린 리더가 화면이 바뀐 것을 모른다.
 */
import { useEffect, useRef, type ReactNode } from 'react';
import { apiConfig } from '@web/api-client';
import { ConnectionBadge } from './ConnectionBadge.tsx';
import { PAGE_TOOLS_SLOT_ID } from './PageTools.tsx';
import { ThemeToggle } from './ThemeToggle.tsx';
import type { NavItem } from './nav.ts';
import './shell.css';

export interface AppShellProps {
  readonly nav: readonly NavItem[];
  /** 지금 열린 경로 (`/monitor` 등). */
  readonly current: string;
  readonly onNavigate: (path: string) => void;
  /** 머리말에 보여줄 공유 컨텍스트 요약(기간·범위). 없으면 그리지 않는다. */
  readonly context?: ReactNode;
  readonly children: ReactNode;
}

const MAIN_ID = 'console-main';

export function AppShell({ nav, current, onNavigate, context, children }: AppShellProps) {
  // 설정 한 곳(api-client/config.ts)이 정한 주소를 그대로 보여준다.
  // 목에 붙었는지 실제 서버에 붙었는지 화면에서 바로 알 수 있어야 한다.
  const target = apiConfig.baseUrl.length === 0 ? '같은 오리진 (개발 서버 프록시)' : apiConfig.baseUrl;
  const active = nav.find((item) => item.path === current);
  const title = useRef<HTMLHeadingElement | null>(null);
  const firstRender = useRef(true);

  useEffect(() => {
    // 처음 열 때는 포커스를 옮기지 않는다(주소창·브라우저 기본 흐름을 깨지 않게).
    if (firstRender.current) {
      firstRender.current = false;
      return;
    }
    title.current?.focus();
  }, [current]);

  return (
    <div className="shell">
      <a className="shell__skip" href={`#${MAIN_ID}`} onClick={(event) => {
        // 해시 라우팅과 겹치지 않게 해시를 바꾸지 않고 포커스만 옮긴다.
        event.preventDefault();
        document.getElementById(MAIN_ID)?.focus();
      }}>
        본문으로 건너뛰기
      </a>
      <aside className="shell__side">
        <div className="shell__brand">PoC 콘솔</div>
        <nav aria-label="주 메뉴" className="shell__nav">
          {nav.map((item) => {
            const selected = item.path === current;
            return (
              <a
                key={item.path}
                href={`#${item.path}`}
                className="shell__navitem"
                aria-current={selected ? 'page' : undefined}
                onClick={(event) => {
                  // 보조 키(새 탭 열기)는 브라우저에 맡긴다.
                  if (event.metaKey || event.ctrlKey || event.shiftKey || event.button !== 0) return;
                  event.preventDefault();
                  onNavigate(item.path);
                }}
              >
                <span className="shell__navlabel">{item.label}</span>
                <span className="shell__navdesc">{item.description}</span>
              </a>
            );
          })}
        </nav>
        <div className="shell__sidefoot">
          <span className="shell__target" title="api-client/config.ts의 VITE_API_BASE_URL">
            API: {target}
          </span>
        </div>
      </aside>
      <div className="shell__body">
        <header className="shell__header">
          <h1 className="shell__title" ref={title} tabIndex={-1}>
            {active?.label ?? ''}
          </h1>
          {context !== undefined && <div className="shell__context">{context}</div>}
          {/* 화면별 도구 자리(PageTools). */}
          <div className="shell__pagetools" id={PAGE_TOOLS_SLOT_ID} />
          <div className="shell__tools">
            <ConnectionBadge target={target} />
            <ThemeToggle />
          </div>
        </header>
        <main className="shell__main" id={MAIN_ID} tabIndex={-1}>
          {children}
        </main>
      </div>
    </div>
  );
}
