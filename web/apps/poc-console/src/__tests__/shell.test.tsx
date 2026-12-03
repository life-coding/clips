/**
 * 콘솔 틀(J4·J6): 전역 바(GNB)·좌측 메뉴(LNB) 2단계 내비, 접힘 유지, 알림 벨, 벽걸이 모드, HelpTip 키보드,
 * 연결 상태, 화면 도구 자리(PageTools), 화면 이동 시 포커스.
 * shell·design-system 패키지에는 DOM 테스트 도구가 없어 이 앱의 테스트에서 함께 확인한다(새 의존성을 들이지 않기 위해).
 */
import { act, fireEvent, render, screen, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { reportResponse, resetConnectionStatus } from '@web/api-client';
import { Card, Field, HelpTip } from '@web/design-system';
import {
  AppShell,
  NAV_COLLAPSED_KEY,
  NAV_SECTIONS,
  NotificationBell,
  PageTools,
  isKnownPath,
  locate,
  type NavSection,
} from '@web/shell';

/** Node 25의 메서드 없는 `localStorage` 대신 쓰는 메모리 저장소. */
function memoryStorage(): Storage {
  const values = new Map<string, string>();
  return {
    get length() {
      return values.size;
    },
    clear: () => values.clear(),
    getItem: (key) => values.get(key) ?? null,
    key: (index) => [...values.keys()][index] ?? null,
    removeItem: (key) => void values.delete(key),
    setItem: (key, value) => void values.set(key, String(value)),
  };
}

beforeEach(() => {
  vi.stubGlobal('localStorage', memoryStorage());
});

afterEach(() => {
  resetConnectionStatus();
  vi.unstubAllGlobals();
  delete document.documentElement.dataset['wall'];
});

/** 로그 등록 화면이 생긴 뒤(J5)의 모양. 2단계 동작을 화면 유무와 상관없이 확인한다. */
const WITH_ONBOARDING: readonly NavSection[] = NAV_SECTIONS.map((section) =>
  section.id === 'ingest'
    ? { ...section, screens: section.screens.map((screen) => ({ ...screen, enabled: true })) }
    : section,
);

/** 화면이 아직 없는 자리(`enabled: false`)를 숨기는 규칙을 보려고, 로그 등록(J5에서 생김)을 다시 꺼 둔 메뉴. */
const WITHOUT_ONBOARDING: readonly NavSection[] = NAV_SECTIONS.map((section) =>
  section.id === 'ingest'
    ? { ...section, screens: section.screens.map((screen) => (screen.path === '/ingest/onboarding' ? { ...screen, enabled: false } : screen)) }
    : section,
);

function shell(current: string, onNavigate: (path: string) => void = () => undefined, sections = NAV_SECTIONS) {
  return (
    <AppShell sections={sections} current={current} onNavigate={onNavigate}>
      <p>본문</p>
    </AppShell>
  );
}

describe('메뉴 구조(nav.ts)', () => {
  it('화면이 없는 자리(로그 등록)는 숨기고 그 경로를 모르는 경로로 다룬다', () => {
    expect(isKnownPath('/ingest')).toBe(true);
    expect(isKnownPath('/ingest/onboarding', WITHOUT_ONBOARDING)).toBe(false);
    expect(isKnownPath('/ingest/onboarding')).toBe(true);
    expect(isKnownPath('/ingest/onboarding', WITH_ONBOARDING)).toBe(true);
    expect(locate('/ingest/onboarding', WITH_ONBOARDING)?.section.id).toBe('ingest');
  });
});

describe('AppShell — 전역 바와 좌측 메뉴', () => {
  it('전역 바는 1단계 섹션을 아이콘과 함께 보이고, 지금 섹션을 aria-current로 알린다', () => {
    const onNavigate = vi.fn();
    render(shell('/search', onNavigate));
    const gnb = within(screen.getByRole('navigation', { name: '주 메뉴' }));
    expect(gnb.getAllByRole('link').map((link) => link.textContent)).toEqual([
      '모니터링',
      '로그 검색',
      '통계',
      '수신 설정',
    ]);
    expect(gnb.getByRole('link', { name: '로그 검색' }).getAttribute('aria-current')).toBe('true');
    expect(gnb.getByRole('link', { name: '로그 검색' }).querySelector('svg')).not.toBeNull();
    act(() => {
      gnb.getByRole('link', { name: '통계' }).click();
    });
    expect(onNavigate).toHaveBeenCalledWith('/stats');
    expect(screen.getByRole('heading', { level: 1 }).textContent).toBe('로그 검색');
  });

  it('2단계가 있는 섹션은 좌측에 하위 화면을 펼치고, 섹션을 누르면 첫 화면으로 간다', () => {
    const onNavigate = vi.fn();
    render(shell('/ingest/onboarding', onNavigate, WITH_ONBOARDING));
    const lnb = within(screen.getByRole('navigation', { name: '화면 메뉴' }));
    const sub = within(lnb.getByRole('list', { name: '수신 설정 화면' }));
    expect(sub.getAllByRole('link').map((link) => link.textContent)).toEqual(['리스너·수신 현황', '로그 등록']);
    expect(sub.getByRole('link', { name: '로그 등록' }).getAttribute('aria-current')).toBe('page');
    expect(sub.getByRole('link', { name: '로그 등록' }).getAttribute('href')).toBe('#/ingest/onboarding');
    // 페이지 머리말: 섹션 / 화면 제목
    expect(screen.getByRole('heading', { level: 1 }).textContent).toBe('로그 등록');
    expect(document.querySelector('.shell__crumb')?.textContent).toBe('수신 설정');
    act(() => {
      within(screen.getByRole('navigation', { name: '주 메뉴' })).getByRole('link', { name: '수신 설정' }).click();
    });
    expect(onNavigate).toHaveBeenCalledWith('/ingest');
  });

  it('하위 화면이 하나뿐이면(로그 등록을 꺼 둔 메뉴) 좌측 섹션 링크가 곧 화면이다', () => {
    render(shell('/ingest', () => undefined, WITHOUT_ONBOARDING));
    const lnb = within(screen.getByRole('navigation', { name: '화면 메뉴' }));
    expect(lnb.queryByRole('link', { name: '로그 등록' })).toBeNull();
    expect(lnb.getByRole('link', { name: '수신 설정' }).getAttribute('aria-current')).toBe('page');
    expect(screen.getByRole('heading', { level: 1 }).textContent).toBe('리스너·수신 현황');
  });

  it('좌측 메뉴는 접으면 레일이 되고, 접힘 상태를 저장해 다시 열어도 유지한다', () => {
    const { unmount } = render(shell('/monitor'));
    const toggle = screen.getByRole('button', { name: '메뉴 접기' });
    act(() => toggle.click());
    expect(document.querySelector('.shell')?.classList.contains('shell--collapsed')).toBe(true);
    expect(globalThis.localStorage.getItem(NAV_COLLAPSED_KEY)).toBe('1');
    // 접혀도 링크의 이름은 남는다(레일 툴팁·스크린 리더).
    expect(
      within(screen.getByRole('navigation', { name: '화면 메뉴' })).getByRole('link', { name: '통계' }),
    ).toBeTruthy();
    unmount();

    render(shell('/monitor'));
    expect(document.querySelector('.shell')?.classList.contains('shell--collapsed')).toBe(true);
    expect(screen.getByRole('button', { name: '메뉴 펼치기' }).getAttribute('aria-expanded')).toBe('false');
  });

  it('[ 키로 접고 펴지만, 입력 칸에서 누른 [ 는 무시한다', () => {
    render(
      <AppShell sections={NAV_SECTIONS} current="/monitor" onNavigate={() => undefined}>
        <input aria-label="입력" />
      </AppShell>,
    );
    act(() => {
      fireEvent.keyDown(document.body, { key: '[' });
    });
    expect(document.querySelector('.shell--collapsed')).not.toBeNull();
    act(() => {
      fireEvent.keyDown(screen.getByRole('textbox', { name: '입력' }), { key: '[' });
    });
    expect(document.querySelector('.shell--collapsed')).not.toBeNull();
  });

  it('벽걸이 모드는 전역 바에서 켜고 끄며 html에 표시를 찍는다', () => {
    render(shell('/monitor'));
    act(() => screen.getByRole('button', { name: '벽걸이 모드' }).click());
    expect(document.documentElement.dataset['wall']).toBe('on');
    act(() => screen.getByRole('button', { name: '벽걸이 모드 끄기' }).click());
    expect(document.documentElement.dataset['wall']).toBeUndefined();
  });

  it('연결 상태를 점과 글자로 보여주고, 요청 결과에 따라 바뀐다', () => {
    render(shell('/monitor'));
    expect(screen.getByText('연결 확인 전')).toBeTruthy();
    act(() => reportResponse(502));
    expect(screen.getByText('서버 연결 끊김')).toBeTruthy();
    act(() => reportResponse(200));
    expect(screen.getByText('서버 연결됨')).toBeTruthy();
  });

  it('화면 도구는 페이지 머리말 자리에 그리고, 자리가 없으면 제자리에 그린다', () => {
    const { unmount } = render(
      <AppShell sections={NAV_SECTIONS} current="/monitor" onNavigate={() => undefined}>
        <PageTools>
          <button type="button">도구</button>
        </PageTools>
      </AppShell>,
    );
    expect(screen.getByRole('button', { name: '도구' }).closest('.shell__pagehead')).not.toBeNull();
    unmount();
    render(
      <PageTools>
        <button type="button">도구</button>
      </PageTools>,
    );
    expect(screen.getByRole('button', { name: '도구' }).closest('.shell__pagehead')).toBeNull();
  });

  it('화면을 옮기면 화면 제목으로 포커스를 옮긴다(스크린 리더가 바뀐 것을 알게)', () => {
    const { rerender } = render(shell('/monitor'));
    rerender(shell('/stats'));
    expect(document.activeElement).toBe(screen.getByRole('heading', { level: 1 }));
  });
});

describe('NotificationBell', () => {
  const ITEMS = [
    { key: 'a', tone: 'critical' as const, title: '역압 발생', detail: 'journal_append 단계' },
    { key: 'b', tone: 'warning' as const, title: '적체 증가' },
  ];

  it('배지에 건수를 보이고, 누르면 목록을 펼치며 Esc로 닫고 벨로 포커스를 돌린다', () => {
    render(<NotificationBell items={ITEMS} moreHref="#/monitor" moreLabel="모니터링에서 보기" />);
    const bell = screen.getByRole('button', { name: '알림 2건' });
    expect(bell.textContent).toBe('2');
    // 닫힌 영역(hidden)은 접근성 트리에 없어 이름으로 찾을 수 없다. 버튼이 가리키는 id로 찾는다.
    const panel = document.getElementById(bell.getAttribute('aria-controls') ?? '') as HTMLElement;
    expect(panel.hidden).toBe(true);

    act(() => bell.click());
    expect(bell.getAttribute('aria-expanded')).toBe('true');
    expect(panel.hidden).toBe(false);
    expect(within(panel).getByText('역압 발생')).toBeTruthy();
    expect(within(panel).getByText('장애')).toBeTruthy();
    expect(within(panel).getByRole('link', { name: '모니터링에서 보기' }).getAttribute('href')).toBe('#/monitor');

    act(() => {
      fireEvent.keyDown(within(panel).getByRole('link'), { key: 'Escape' });
    });
    expect(panel.hidden).toBe(true);
    expect(document.activeElement).toBe(bell);
  });

  it('바깥을 누르면 닫는다', () => {
    render(
      <>
        <NotificationBell items={ITEMS} />
        <p>바깥</p>
      </>,
    );
    const bell = screen.getByRole('button', { name: '알림 2건' });
    act(() => bell.click());
    expect(screen.getByRole('region', { name: '알림 목록' })).toBeTruthy();
    act(() => {
      fireEvent.mouseDown(screen.getByText('바깥'));
    });
    expect(bell.getAttribute('aria-expanded')).toBe('false');
  });

  it('판단할 데이터가 없으면 0건(정상)이 아니라 "확인 중"이다', () => {
    render(<NotificationBell items={[]} pending />);
    expect(screen.getByRole('button', { name: '알림: 확인 중' }).textContent).toBe('');
  });
});

describe('HelpTip', () => {
  it('설명은 늘 DOM에 있고 aria-describedby로 이어진다. 포커스로 열고 Esc로 닫는다', () => {
    render(<HelpTip label="범위 도움말">건수는 현재 기간만 반영한다.</HelpTip>);
    const button = screen.getByRole('button', { name: '범위 도움말' });
    const tip = screen.getByRole('tooltip', { hidden: true });
    expect(button.getAttribute('aria-describedby')).toBe(tip.id);
    expect(tip.textContent).toBe('건수는 현재 기간만 반영한다.');
    expect(tip.classList.contains('ds-help__tip--open')).toBe(false);

    act(() => button.focus());
    expect(tip.classList.contains('ds-help__tip--open')).toBe(true);
    act(() => {
      fireEvent.keyDown(button, { key: 'Escape' });
    });
    expect(tip.classList.contains('ds-help__tip--open')).toBe(false);
    // 포커스는 버튼에 남는다(Esc가 포커스를 잃게 하지 않는다).
    expect(document.activeElement).toBe(button);
  });

  it('누르면 고정되어(aria-expanded) 마우스를 떼도 남고, 다시 누르면 닫힌다', () => {
    render(<HelpTip>설명</HelpTip>);
    const button = screen.getByRole('button', { name: '도움말' });
    const tip = screen.getByRole('tooltip', { hidden: true });
    act(() => button.click());
    expect(button.getAttribute('aria-expanded')).toBe('true');
    act(() => {
      fireEvent.mouseLeave(button.parentElement as HTMLElement);
    });
    expect(tip.classList.contains('ds-help__tip--open')).toBe(true);
    act(() => button.click());
    expect(button.getAttribute('aria-expanded')).toBe('false');
  });

  it('Card의 설명은 본문에 펼치지 않고 제목 옆 도움말 뒤에 둔다', () => {
    render(
      <Card title="범위" hint="장비 유형 → 카테고리 → 모듈">
        <p>본문</p>
      </Card>,
    );
    expect(document.querySelector('.ds-card__hint')).toBeNull();
    const button = screen.getByRole('button', { name: '범위 도움말' });
    expect(button.closest('.ds-card__head')).not.toBeNull();
  });

  it('Field의 도움말은 라벨 밖에 있어 입력의 이름을 흐리지 않는다', () => {
    render(
      <Field label="지속 시간(초)" hint="비우면 계속한다.">
        <input className="ds-input" />
      </Field>,
    );
    expect(screen.getByLabelText('지속 시간(초)').tagName).toBe('INPUT');
    expect(screen.getByRole('button', { name: '지속 시간(초) 도움말' }).closest('label')).toBeNull();
  });
});
