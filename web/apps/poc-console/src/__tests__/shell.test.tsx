/**
 * 콘솔 틀(J4): 사이드 내비, 연결 상태, 화면 도구 자리(PageTools), 화면 이동 시 포커스.
 * shell 패키지에는 DOM 테스트 도구가 없어 이 앱의 테스트에서 함께 확인한다(새 의존성을 들이지 않기 위해).
 */
import { act, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { reportResponse, resetConnectionStatus } from '@web/api-client';
import { AppShell, NAV_ITEMS, PageTools } from '@web/shell';

afterEach(() => resetConnectionStatus());

describe('AppShell', () => {
  it('내비는 링크이고 지금 화면을 aria-current로 알린다. 보통 클릭은 해시 라우팅으로 넘긴다', () => {
    const onNavigate = vi.fn();
    render(
      <AppShell nav={NAV_ITEMS} current="/search" onNavigate={onNavigate}>
        <p>본문</p>
      </AppShell>,
    );
    const current = screen.getByRole('link', { name: /로그 검색/ });
    expect(current.getAttribute('aria-current')).toBe('page');
    expect(current.getAttribute('href')).toBe('#/search');
    act(() => {
      screen.getByRole('link', { name: /통계/ }).click();
    });
    expect(onNavigate).toHaveBeenCalledWith('/stats');
    expect(screen.getByRole('heading', { level: 1 }).textContent).toBe('로그 검색');
  });

  it('연결 상태를 점과 글자로 보여주고, 요청 결과에 따라 바뀐다', () => {
    render(
      <AppShell nav={NAV_ITEMS} current="/monitor" onNavigate={() => undefined}>
        <p>본문</p>
      </AppShell>,
    );
    expect(screen.getByText('연결 확인 전')).toBeTruthy();
    act(() => reportResponse(502));
    expect(screen.getByText('서버 연결 끊김')).toBeTruthy();
    act(() => reportResponse(200));
    expect(screen.getByText('서버 연결됨')).toBeTruthy();
  });

  it('화면 도구는 머리말 자리에 그리고, 자리가 없으면 제자리에 그린다', () => {
    const { unmount } = render(
      <AppShell nav={NAV_ITEMS} current="/monitor" onNavigate={() => undefined}>
        <PageTools>
          <button type="button">도구</button>
        </PageTools>
      </AppShell>,
    );
    expect(screen.getByRole('button', { name: '도구' }).closest('header')).not.toBeNull();
    unmount();
    render(
      <PageTools>
        <button type="button">도구</button>
      </PageTools>,
    );
    expect(screen.getByRole('button', { name: '도구' }).closest('header')).toBeNull();
  });

  it('화면을 옮기면 화면 제목으로 포커스를 옮긴다(스크린 리더가 바뀐 것을 알게)', () => {
    const { rerender } = render(
      <AppShell nav={NAV_ITEMS} current="/monitor" onNavigate={() => undefined}>
        <p>본문</p>
      </AppShell>,
    );
    rerender(
      <AppShell nav={NAV_ITEMS} current="/stats" onNavigate={() => undefined}>
        <p>본문</p>
      </AppShell>,
    );
    expect(document.activeElement).toBe(screen.getByRole('heading', { level: 1 }));
  });
});
