/**
 * FX7: 권한에 따라 단추를 끈다 — 검색 원본 내보내기는 `export` 권한이 있어야 한다(server도 403으로 막는다).
 * 문(AuthGate)을 지나 세션을 받은 뒤의 단추 상태를 본다. fetch는 대역이다(AGENTS.md §6).
 */
import { render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AuthGate } from '../access/AuthGate.tsx';
import { ExportButton } from '../search/ExportButton.tsx';

function serveSession(permissions: readonly string[]): void {
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string | URL | Request) => {
      const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
      if (url.pathname === '/api/v1/session') {
        return new Response(
          JSON.stringify({
            user: { id: 'u-103', login_id: 'view.soc', display_name: 'view.soc', email: null, kind: permissions.includes('change') ? 'admin' : 'readonly' },
            permissions,
            must_change_password: false,
            password_expires_at: null,
            kiosk: false,
            expires_at: '2026-12-31T00:00:00Z',
            idle_timeout_seconds: null,
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        );
      }
      return new Response(JSON.stringify({ type: 'about:blank', title: 'nope', status: 404 }), { status: 404, headers: { 'Content-Type': 'application/problem+json' } });
    }),
  );
}

const RANGE = { from: '2026-12-20T00:00:00Z', to: '2026-12-21T00:00:00Z' } as const;

afterEach(() => vi.unstubAllGlobals());

describe('검색 원본 내보내기 권한', () => {
  it('export 권한이 없으면(읽기 관리자) 내보내기 단추를 끄고 이유를 단다', async () => {
    serveSession(['view']);
    render(<AuthGate>{() => <ExportButton dsl="" timeRange={RANGE} />}</AuthGate>);
    const button = (await screen.findByRole('button', { name: /내보내기/ })) as HTMLButtonElement;
    expect(button.disabled).toBe(true);
    expect(button.title).toMatch(/내보내기 권한이 없다/);
  });

  it('export 권한이 있으면 단추가 켜져 있다', async () => {
    serveSession(['view', 'change', 'export']);
    render(<AuthGate>{() => <ExportButton dsl="" timeRange={RANGE} />}</AuthGate>);
    const button = (await screen.findByRole('button', { name: /내보내기/ })) as HTMLButtonElement;
    expect(button.disabled).toBe(false);
  });
});
