/**
 * v2 틀(J7): 콘셉트 전환기(라디오·화살표 키·주소), 메뉴 규칙이 v1과 같은지, 화면 도구 자리, 레일 접기, 벽걸이,
 * 앱에서 벨이 하나의 스트림으로 이상 신호를 받는 것.
 */
import { act, fireEvent, render, screen, within } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { NAV_SECTIONS, PageTools } from '@web/shell';
import { startConcept } from '../concept.ts';
import { V2Shell } from '../shell/V2Shell.tsx';
import { App } from '../App.tsx';
import { FakeEventSource } from './setup.ts';
import { BLOCKED_SNAPSHOT } from '../../../poc-console/src/__tests__/fixtures.ts';

function shell(path: string, children = <p>본문</p>) {
  return (
    <V2Shell sections={NAV_SECTIONS} current={path} onNavigate={() => undefined}>
      {children}
    </V2Shell>
  );
}

describe('콘셉트 전환기', () => {
  it('세 콘셉트를 라디오로 보이고, 누르면 html의 data-concept가 바뀐다', () => {
    startConcept('');
    render(shell('/monitor'));
    const group = screen.getByRole('radiogroup', { name: '디자인 콘셉트' });
    const radios = within(group).getAllByRole('radio');
    expect(radios).toHaveLength(3);
    expect(radios[0]?.getAttribute('aria-checked')).toBe('true');
    act(() => radios[1]?.click());
    expect(document.documentElement.dataset['concept']).toBe('hud');
    expect(radios[1]?.getAttribute('aria-checked')).toBe('true');
    expect(location.search).toBe('?concept=hud');
  });

  it('화살표 키로 옮기면 바로 바뀌고 끝에서 처음으로 돈다. 고른 것만 Tab 순서에 있다', () => {
    startConcept('?concept=neo');
    render(shell('/monitor'));
    const group = screen.getByRole('radiogroup', { name: '디자인 콘셉트' });
    const checked = within(group).getByRole('radio', { checked: true });
    expect(checked.tabIndex).toBe(0);
    fireEvent.keyDown(checked, { key: 'ArrowRight' });
    expect(document.documentElement.dataset['concept']).toBe('glass');
    expect(document.activeElement?.getAttribute('aria-checked')).toBe('true');
    expect(within(group).getAllByRole('radio').filter((radio) => radio.tabIndex === 0)).toHaveLength(1);
  });
});

describe('V2Shell', () => {
  it('전역 바는 1단계를 아이콘과 함께, 지금 섹션을 aria-current로 알린다', () => {
    render(shell('/search'));
    const main = screen.getByRole('navigation', { name: '주 메뉴' });
    const links = within(main).getAllByRole('link');
    expect(links.map((link) => link.textContent)).toEqual(['모니터링', '로그 검색', '통계', '수신 설정']);
    expect(links.every((link) => link.querySelector('svg') !== null)).toBe(true);
    expect(within(main).getByRole('link', { name: '로그 검색' }).getAttribute('aria-current')).toBe('true');
  });

  it('2단계 섹션은 좌측에 하위 화면을 펼치고 지금 화면을 page로 알린다', () => {
    render(shell('/ingest/onboarding'));
    const side = screen.getByRole('navigation', { name: '화면 메뉴' });
    const sub = within(side).getByRole('list', { name: '수신 설정 화면' });
    expect(within(sub).getByRole('link', { name: '로그 등록' }).getAttribute('aria-current')).toBe('page');
    expect(screen.getByRole('heading', { level: 1 }).textContent).toBe('로그 등록');
  });

  it('화면 도구(PageTools)는 머리말 자리에 그려진다', async () => {
    render(
      shell(
        '/monitor',
        <PageTools>
          <button type="button">도구</button>
        </PageTools>,
      ),
    );
    const tool = await screen.findByRole('button', { name: '도구' });
    expect(tool.closest('.v2-pagetools')).not.toBeNull();
  });

  it('좌측 메뉴를 접으면 레일이 되고 [ 키로도 바뀐다', () => {
    const { container } = render(shell('/monitor'));
    act(() => screen.getByRole('button', { name: '메뉴 접기' }).click());
    expect(container.querySelector('.v2--collapsed')).not.toBeNull();
    act(() => {
      fireEvent.keyDown(document.body, { key: '[' });
    });
    expect(container.querySelector('.v2--collapsed')).toBeNull();
  });

  it('벽걸이 모드는 전역 바에서 켜고 html에 표시를 찍는다', () => {
    render(shell('/monitor'));
    act(() => screen.getByRole('button', { name: '벽걸이 모드' }).click());
    expect(document.documentElement.dataset['wall']).toBe('on');
  });
});

describe('App', () => {
  it('앱 수준 스트림 하나로 벨이 이상 신호를 받고, 모니터링이 아닌 화면에 텔레메트리 줄을 보인다', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async () => new Response(JSON.stringify(BLOCKED_SNAPSHOT), { status: 200, headers: { 'Content-Type': 'application/json' } })),
    );
    startConcept('');
    globalThis.location.hash = '#/monitor';
    render(<App />);
    expect(screen.getByRole('button', { name: '알림: 확인 중' })).toBeTruthy();
    expect(screen.queryByRole('region', { name: '파이프라인 요약' })).toBeNull();
    await act(async () => {
      for (const source of FakeEventSource.instances) source.emit('snapshot', BLOCKED_SNAPSHOT);
    });
    const bell = await screen.findByRole('button', { name: /^알림 \d+건$/ });
    act(() => bell.click());
    expect(screen.getByRole('region', { name: '알림 목록' }).textContent).toMatch(/역압/);
  });
});
