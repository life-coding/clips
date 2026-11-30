/**
 * 콘솔 틀: 레이아웃, 내비게이션, 테마 토글.
 *
 * 단계 2의 `web/shell`로 이어진다 (target-architecture.md §3.2). 지금은 **로그인·권한 기반
 * 메뉴가 없다** — PoC 콘솔은 개발용이고 인증 화면은 J1 범위 밖이다. 자리만 남겨둔다.
 */
import type { ReactNode } from 'react';
import { apiConfig } from '@web/api-client';
import { ThemeToggle } from './ThemeToggle.tsx';
import type { NavItem } from './nav.ts';

export interface AppShellProps {
  readonly nav: readonly NavItem[];
  /** 지금 열린 경로 (`/monitor` 등). */
  readonly current: string;
  readonly onNavigate: (path: string) => void;
  readonly children: ReactNode;
}

export function AppShell({ nav, current, onNavigate, children }: AppShellProps) {
  // 설정 한 곳(api-client/config.ts)이 정한 주소를 머리말에 그대로 보여준다.
  // 목에 붙었는지 실제 서버에 붙었는지 화면에서 바로 알 수 있어야 한다.
  const target = apiConfig.baseUrl.length === 0 ? '같은 오리진 (개발 서버 프록시)' : apiConfig.baseUrl;

  return (
    <div style={{ minHeight: '100vh', display: 'flex', flexDirection: 'column' }}>
      <header
        style={{
          display: 'flex',
          alignItems: 'center',
          gap: 'var(--space-4)',
          padding: 'var(--space-3) var(--space-4)',
          borderBottom: '1px solid var(--border-hairline)',
          background: 'var(--surface-1)',
          position: 'sticky',
          top: 0,
          zIndex: 10,
        }}
      >
        <strong style={{ fontSize: 15 }}>PoC 콘솔</strong>
        <nav aria-label="주 메뉴" style={{ display: 'flex', gap: 'var(--space-1)' }}>
          {nav.map((item) => {
            const active = item.path === current;
            return (
              <button
                key={item.path}
                type="button"
                className="ds-segmented__item"
                aria-current={active ? 'page' : undefined}
                aria-pressed={active}
                style={{ borderRadius: 'var(--radius-sm)', border: '1px solid transparent' }}
                onClick={() => onNavigate(item.path)}
                title={item.description}
              >
                {item.label}
              </button>
            );
          })}
        </nav>
        <span
          style={{ marginLeft: 'auto', fontSize: 11, color: 'var(--text-muted)' }}
          title="api-client/config.ts의 VITE_API_BASE_URL"
        >
          API: {target}
        </span>
        <ThemeToggle />
      </header>
      <main style={{ flex: 1, padding: 'var(--space-4)', display: 'grid', gap: 'var(--space-4)' }}>
        {children}
      </main>
    </div>
  );
}
