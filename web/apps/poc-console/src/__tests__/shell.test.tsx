/**
 * 콘솔 틀(J4·J6): 전역 바(GNB)·좌측 메뉴(LNB) 2단계 내비, 접힘 유지, 알림 벨, 벽걸이 모드, HelpTip 키보드,
 * 연결 상태, 화면 도구 자리(PageTools), 화면 이동 시 포커스.
 * shell·design-system 패키지에는 DOM 테스트 도구가 없어 이 앱의 테스트에서 함께 확인한다(새 의존성을 들이지 않기 위해).
 */
import { act, fireEvent, render, screen, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { reportResponse, resetConnectionStatus } from '@web/api-client';
import { BRAND_MARK_BLUE, Card, Field, HelpTip } from '@web/design-system';
import {
  AppShell,
  DEFAULT_PATH,
  LEGACY_REDIRECTS,
  NAV_COLLAPSED_KEY,
  NAV_SECTIONS,
  NotificationBell,
  PATHS,
  PageTools,
  buildNavSections,
  flyoutAnchor,
  isKnownPath,
  legacyRedirect,
  locate,
  navBlocks,
  redirectHash,
  sectionPath,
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

/** 화면이 아직 없는 자리(`enabled: false`)를 숨기는 규칙을 보려고, Log types를 꺼 둔 메뉴. */
const WITHOUT_LOG_TYPES: readonly NavSection[] = NAV_SECTIONS.map((section) =>
  section.id === 'system'
    ? { ...section, screens: section.screens.map((screen) => (screen.path === PATHS.logTypes ? { ...screen, enabled: false } : screen)) }
    : section,
);

/** 화면이 하나만 남은 대메뉴(2단계 없음)의 규칙을 보려고, System에 Devices만 남긴 메뉴. */
const SYSTEM_DEVICES_ONLY: readonly NavSection[] = NAV_SECTIONS.map((section) =>
  section.id === 'system'
    ? { ...section, screens: section.screens.map((screen) => (screen.path === PATHS.devices ? screen : { ...screen, enabled: false })) }
    : section,
);

const WITH_LOGGEN = buildNavSections({ loggenUrl: 'http://127.0.0.1:8090/' });

function shell(current: string, onNavigate: (path: string) => void = () => undefined, sections = NAV_SECTIONS) {
  return (
    <AppShell sections={sections} current={current} onNavigate={onNavigate}>
      <p>본문</p>
    </AppShell>
  );
}

describe('메뉴 구조(nav.ts, J10)', () => {
  it('대메뉴 6개를 이 순서로 두고, 기본 화면은 Dashboard다', () => {
    expect(NAV_SECTIONS.map((section) => section.label)).toEqual(['Dashboard', 'Search', 'Analysis', 'Monitor', 'Report', 'System']);
    expect(DEFAULT_PATH).toBe('/dashboard');
    expect(NAV_SECTIONS.map((section) => sectionPath(section))).toEqual([
      '/dashboard',
      '/search',
      '/analysis/investigate',
      '/monitor/security',
      '/report',
      '/system/devices',
    ]);
  });

  it('Monitor는 보안 관제 · 알람 · 장비 상태 · 시스템 상태, System은 묶음 넷(수신·전송 / 알람 / 계정·감사 / 운영)이고 묶음 밖 화면이 없다', () => {
    const monitor = NAV_SECTIONS.find((section) => section.id === 'monitor');
    expect(monitor?.screens.map((screen) => [screen.label, screen.path])).toEqual([
      ['보안 관제', '/monitor/security'],
      ['알람', '/monitor/alerts'],
      ['장비 상태', '/monitor/devices'],
      ['시스템 상태', '/monitor/system'],
    ]);
    const system = NAV_SECTIONS.find((section) => section.id === 'system');
    expect(system).toBeDefined();
    const blocks = navBlocks(system as NavSection).map((block) =>
      block.kind === 'group' ? `${block.label}: ${block.screens.map((screen) => screen.label).join(', ')}` : block.screen.label,
    );
    // 수신·전송의 순서는 처음 붙일 때의 순서다: 장비 → 리스너 → 로그 유형 → 수신 상태 → 로그 전송(사용자 결정 2026-12-27).
    expect(blocks).toEqual([
      '수신·전송: 장비, 리스너, 로그 유형, 수신 상태, 로그 전송',
      '알람: 알람 룰, 알림 채널, 유지보수',
      '계정·감사: 사용자, 보안 정책, 감사 기록',
      '운영: 설정 백업',
    ]);
    // 최상위 관리자가 아니면 사용자·보안 정책·설정 백업(OP2 — 모든 계정 해시·비밀 값이 든 파일)은 메뉴에 없다(AF-D1). 감사 기록은 세 종류 모두 본다.
    const limited = buildNavSections({ loggenUrl: null, accountAdmin: false }).find((section) => section.id === 'system') as NavSection;
    expect(navBlocks(limited).map((block) => (block.kind === 'group' ? `${block.label}: ${block.screens.map((screen) => screen.label).join(', ')}` : block.screen.label))).toEqual([
      '수신·전송: 장비, 리스너, 로그 유형, 수신 상태, 로그 전송',
      '알람: 알람 룰, 알림 채널, 유지보수',
      '계정·감사: 감사 기록',
    ]);
  });

  it('로그 생성기는 주소가 있을 때만 System › 운영에 있고, 경로로는 열리지 않는다', () => {
    const tools = (sections: readonly NavSection[]) =>
      sections.flatMap((section) => section.screens).filter((screen) => screen.externalUrl !== undefined);
    expect(tools(NAV_SECTIONS)).toEqual([]);
    expect(tools(WITH_LOGGEN).map((screen) => screen.externalUrl)).toEqual(['http://127.0.0.1:8090/']);
    expect(isKnownPath('/system/tools/log-generator', WITH_LOGGEN)).toBe(false);
  });

  it('화면이 없는 자리는 숨기고 그 경로를 모르는 경로로 다룬다', () => {
    expect(isKnownPath(PATHS.logTypes)).toBe(true);
    expect(isKnownPath(PATHS.logTypes, WITHOUT_LOG_TYPES)).toBe(false);
    expect(locate(PATHS.ingestionStatus)?.section.id).toBe('system');
  });

  it('옛 경로를 새 경로로 돌리고 ? 뒤 화면 상태를 그대로 옮긴다', () => {
    expect(LEGACY_REDIRECTS).toEqual({
      '/monitor': '/system/ingestion/status',
      '/system/health': '/monitor/system',
      '/stats': '/analysis/stats',
      '/ingest': '/system/ingestion/listeners',
      '/ingest/onboarding': '/system/ingestion/log-types',
    });
    expect(redirectHash('#/ingest/onboarding?c=cand-1')).toBe('#/system/ingestion/log-types?c=cand-1');
    expect(redirectHash('#/stats')).toBe('#/analysis/stats');
    expect(redirectHash('#/monitor')).toBe('#/system/ingestion/status');
    expect(redirectHash('#/system/health')).toBe('#/monitor/system');
    expect(redirectHash('#/search?s=abc')).toBeNull();
    // 객체 원형의 키에 속지 않는다.
    expect(legacyRedirect('/constructor')).toBeNull();
    expect(legacyRedirect('/toString')).toBeNull();
  });
});

describe('AppShell — 전역 바와 좌측 메뉴', () => {
  it('GNB에는 대메뉴가 없고 로고 표식 + 제품명(한 번)만 있다. 경로는 네비게이션 막대, 대메뉴는 좌측 메뉴에 아이콘과 함께 있다', () => {
    const onNavigate = vi.fn();
    render(shell('/search', onNavigate));
    expect(screen.queryByRole('navigation', { name: '주 메뉴' })).toBeNull();
    expect(document.querySelectorAll('.shell__product')).toHaveLength(1);
    expect(document.querySelector('.shell__gnb .shell__product')?.textContent).toBe('Clips PoC 콘솔');
    expect(document.querySelector('.shell__gnb .shell__logo')).not.toBeNull();
    expect(screen.getByRole('heading', { level: 1 }).closest('.shell__pagehead')).not.toBeNull();
    const lnb = within(screen.getByRole('navigation', { name: '화면 메뉴' }));
    const gnb = lnb;
    // 대메뉴 여섯: 2단계가 없는 둘은 화면 링크, 2단계가 있는 넷은 줄 전체가 펼침 단추다.
    expect([...document.querySelectorAll('.shell__lnbrow > .shell__lnbitem')].map((item) => item.textContent)).toEqual([
      'Dashboard',
      'Search',
      'Analysis',
      'Monitor',
      'Report',
      'System',
    ]);
    expect(lnb.getAllByRole('link').map((link) => link.textContent)).toEqual(['Dashboard', 'Search']);
    // Search는 화면이 하나라 대메뉴 링크가 곧 지금 화면이다.
    expect(gnb.getByRole('link', { name: 'Search' }).getAttribute('aria-current')).toBe('page');
    expect(gnb.getByRole('link', { name: 'Search' }).querySelector('svg')).not.toBeNull();
    // 2단계가 있는 대메뉴를 누르면 화면을 옮기지 않고 펼친다. 화면은 펼친 목록에서 고른다 — Analysis의 첫 화면은 조사(J16, SC2-D18).
    act(() => {
      gnb.getByRole('button', { name: 'Analysis' }).click();
    });
    expect(onNavigate).not.toHaveBeenCalled();
    act(() => {
      within(gnb.getByRole('list', { name: 'Analysis 화면' })).getByRole('link', { name: '조사' }).click();
    });
    expect(onNavigate).toHaveBeenCalledWith('/analysis/investigate');
    // 화면 이름이 대메뉴 이름과 다르면 머리말에 대메뉴를 앞에 적는다.
    expect(screen.getByRole('heading', { level: 1 }).textContent).toBe('Logs');
    expect([...document.querySelectorAll('.shell__crumb')].map((crumb) => crumb.textContent)).toEqual(['Search']);
  });

  it('System은 좌측에 묶음 소제목과 그 화면들을 펼치고, 머리말은 System / 묶음 / 화면이다', () => {
    const onNavigate = vi.fn();
    render(shell(PATHS.logTypes, onNavigate));
    const lnb = within(screen.getByRole('navigation', { name: '화면 메뉴' }));
    const sub = within(lnb.getByRole('list', { name: 'System 화면' }));
    const pipeline = within(sub.getByRole('list', { name: '수신·전송' }));
    expect(pipeline.getAllByRole('link').map((link) => link.textContent)).toEqual(['장비', '리스너', '로그 유형', '수신 상태', '로그 전송']);
    expect(pipeline.getByRole('link', { name: '로그 유형' }).getAttribute('aria-current')).toBe('page');
    expect(pipeline.getByRole('link', { name: '로그 유형' }).getAttribute('href')).toBe('#/system/ingestion/log-types');
    expect(pipeline.getByRole('link', { name: '장비' }).getAttribute('href')).toBe('#/system/devices');
    // 묶음 밖 화면이 없다 — 화면은 모두 어느 묶음의 목록 안에 있다.
    expect(document.querySelectorAll('.shell__lnbloose').length).toBe(0);
    expect(sub.getAllByRole('list').map((list) => list.getAttribute('aria-label'))).toEqual(['수신·전송', '알람', '계정·감사', '운영']);
    expect(screen.getByRole('heading', { level: 1 }).textContent).toBe('로그 유형');
    expect([...document.querySelectorAll('.shell__crumb')].map((crumb) => crumb.textContent)).toEqual(['System', '수신·전송']);
    // 펼쳐 있는 대메뉴를 다시 누르면 접힌다 — 화면은 옮기지 않는다(사용자 결정 2026-12-27).
    const systemRow = lnb.getByRole('button', { name: 'System' });
    expect(systemRow.getAttribute('aria-expanded')).toBe('true');
    act(() => systemRow.click());
    expect(systemRow.getAttribute('aria-expanded')).toBe('false');
    expect(lnb.queryByRole('list', { name: 'System 화면' })).toBeNull();
    expect(onNavigate).not.toHaveBeenCalled();
  });

  it('로그 생성기는 새 탭으로 여는 바깥 링크다(해시 라우팅을 거치지 않는다)', () => {
    const onNavigate = vi.fn();
    render(shell(PATHS.devices, onNavigate, WITH_LOGGEN));
    const tools = within(screen.getByRole('list', { name: '운영' }));
    const link = tools.getByRole('link', { name: '로그 생성기 (새 탭)' });
    expect(link.getAttribute('href')).toBe('http://127.0.0.1:8090/');
    expect(link.getAttribute('target')).toBe('_blank');
    expect(link.getAttribute('rel')).toBe('noopener noreferrer');
    act(() => link.click());
    expect(onNavigate).not.toHaveBeenCalled();
  });

  it('하위 화면이 하나뿐이면 좌측 대메뉴 링크가 곧 화면이다', () => {
    render(shell(PATHS.devices, () => undefined, SYSTEM_DEVICES_ONLY));
    const lnb = within(screen.getByRole('navigation', { name: '화면 메뉴' }));
    expect(lnb.queryByRole('link', { name: '리스너' })).toBeNull();
    expect(lnb.getByRole('link', { name: 'System' }).getAttribute('aria-current')).toBe('page');
    expect(screen.getByRole('heading', { level: 1 }).textContent).toBe('장비');
  });

  it('좌측 메뉴는 접으면 레일이 되고, 접힘 상태를 저장해 다시 열어도 유지한다', () => {
    const { unmount } = render(shell(PATHS.monitorSystem));
    const toggle = screen.getByRole('button', { name: '메뉴 접기' });
    // 접기 단추(≡)는 네비게이션 막대 맨 왼쪽에 있고 좌측 메뉴를 가리킨다(J10 3차).
    expect(toggle.closest('.shell__pagehead')).not.toBeNull();
    expect(document.getElementById(toggle.getAttribute('aria-controls') ?? '')?.classList.contains('shell__side')).toBe(true);
    act(() => toggle.click());
    expect(document.querySelector('.shell')?.classList.contains('shell--collapsed')).toBe(true);
    expect(globalThis.localStorage.getItem(NAV_COLLAPSED_KEY)).toBe('1');
    // 접혀도 링크의 이름은 남는다(레일 툴팁·스크린 리더).
    expect(
      within(screen.getByRole('navigation', { name: '화면 메뉴' })).getByRole('link', { name: 'Analysis' }),
    ).toBeTruthy();
    unmount();

    render(shell(PATHS.monitorSystem));
    expect(document.querySelector('.shell')?.classList.contains('shell--collapsed')).toBe(true);
    expect(screen.getByRole('button', { name: '메뉴 펼치기' }).getAttribute('aria-expanded')).toBe('false');
  });

  it('아이콘은 대메뉴에만 있다. 하위 화면은 글자만 그린다', () => {
    render(shell(PATHS.logTypes));
    const lnb = within(screen.getByRole('navigation', { name: '화면 메뉴' }));
    expect(lnb.getByRole('button', { name: 'System' }).querySelector('svg')).not.toBeNull();
    const sub = within(lnb.getByRole('list', { name: 'System 화면' }));
    for (const link of sub.getAllByRole('link')) {
      expect(link.querySelector('svg'), link.textContent ?? '').toBeNull();
    }
  });

  it('대메뉴 줄을 누르면 이동 없이 펼치고, 다시 누르면 접는다. 한 번에 하나만 펼친다(기본은 지금 대메뉴)', () => {
    const onNavigate = vi.fn();
    render(shell(PATHS.devices, onNavigate));
    const lnb = within(screen.getByRole('navigation', { name: '화면 메뉴' }));
    // 기본: 지금 대메뉴(System)만 펼쳐 있다. 2단계가 없는 대메뉴(Dashboard·Search)에는 단추가 없다.
    expect(lnb.queryByRole('list', { name: 'System 화면' })).not.toBeNull();
    expect(lnb.queryByRole('list', { name: 'Monitor 화면' })).toBeNull();
    expect(lnb.queryByRole('button', { name: 'Dashboard' })).toBeNull();

    // 다른 대메뉴를 펼치면 그것만 펼친다 — 화면은 옮기지 않고, 펼쳐 있던 System은 접힌다.
    const openMonitor = lnb.getByRole('button', { name: 'Monitor' });
    expect(openMonitor.getAttribute('aria-expanded')).toBe('false');
    act(() => openMonitor.click());
    expect(onNavigate).not.toHaveBeenCalled();
    const monitor = within(lnb.getByRole('list', { name: 'Monitor 화면' }));
    expect(monitor.getAllByRole('link').map((link) => link.textContent)).toEqual(['보안 관제', '알람', '장비 상태', '시스템 상태']);
    expect(lnb.queryByRole('list', { name: 'System 화면' })).toBeNull();
    expect(lnb.getByRole('button', { name: 'System' }).getAttribute('aria-expanded')).toBe('false');

    // 펼친 것을 다시 누르면 모두 접힌다.
    expect(openMonitor.getAttribute('aria-expanded')).toBe('true');
    act(() => openMonitor.click());
    expect(lnb.queryByRole('list', { name: 'Monitor 화면' })).toBeNull();
    expect(lnb.queryByRole('list', { name: 'System 화면' })).toBeNull();

    // 지금 대메뉴를 다시 펼칠 수 있다.
    act(() => lnb.getByRole('button', { name: 'System' }).click());
    expect(lnb.queryByRole('list', { name: 'System 화면' })).not.toBeNull();
  });

  it('다른 대메뉴로 들어가면 그 대메뉴만 펼친다(지금 화면이 메뉴에서 보이게)', () => {
    const { rerender } = render(shell(PATHS.devices));
    const lnb = within(screen.getByRole('navigation', { name: '화면 메뉴' }));
    // System에 있으면서 Report를 펼쳐 둔다.
    act(() => lnb.getByRole('button', { name: 'Report' }).click());
    expect(lnb.queryByRole('list', { name: 'Report 화면' })).not.toBeNull();
    // Monitor로 들어가면 Monitor만 펼쳐 있다.
    rerender(shell(PATHS.monitorAlerts));
    const monitor = within(lnb.getByRole('list', { name: 'Monitor 화면' }));
    expect(monitor.getByRole('link', { name: '알람' }).getAttribute('aria-current')).toBe('page');
    expect(lnb.queryByRole('list', { name: 'Report 화면' })).toBeNull();
    expect(lnb.queryByRole('list', { name: 'System 화면' })).toBeNull();
  });

  it('레일에서는 대메뉴 아이콘만 보이고, 2단계가 있는 대메뉴에 마우스·포커스를 두면 하위 화면이 옆에 뜬다', () => {
    globalThis.localStorage.setItem(NAV_COLLAPSED_KEY, '1');
    const onNavigate = vi.fn();
    render(shell(PATHS.devices, onNavigate));
    const lnb = within(screen.getByRole('navigation', { name: '화면 메뉴' }));
    // 레일: 펼친 목록도 펼침 단추도 없다.
    expect(lnb.queryByRole('list', { name: 'System 화면' })).toBeNull();
    // 레일의 대메뉴는 첫 화면으로 가는 링크다(펼침 단추가 아니다).
    expect(lnb.queryByRole('button', { name: 'System' })).toBeNull();
    expect(lnb.getByRole('link', { name: 'System' }).getAttribute('href')).toBe('#/system/devices');

    const monitorRow = lnb.getByRole('link', { name: 'Monitor' }).closest('li');
    expect(monitorRow).not.toBeNull();
    fireEvent.mouseEnter(monitorRow as HTMLElement);
    const flyout = within(lnb.getByRole('list', { name: 'Monitor 화면' }));
    expect(flyout.getAllByRole('link').map((link) => link.textContent)).toEqual(['보안 관제', '알람', '장비 상태', '시스템 상태']);
    expect(document.querySelector('.shell__lnbflyout')).not.toBeNull();
    act(() => flyout.getByRole('link', { name: '알람' }).click());
    expect(onNavigate).toHaveBeenCalledWith(PATHS.monitorAlerts);
    fireEvent.mouseLeave(monitorRow as HTMLElement);
    expect(lnb.queryByRole('list', { name: 'Monitor 화면' })).toBeNull();

    // 키보드: 대메뉴 링크에 포커스가 오면 뜨고, 메뉴 밖으로 나가면 닫는다.
    fireEvent.focus(lnb.getByRole('link', { name: 'Report' }));
    expect(lnb.queryByRole('list', { name: 'Report 화면' })).not.toBeNull();
    fireEvent.blur(lnb.getByRole('link', { name: 'Report' }), { relatedTarget: document.body });
    expect(lnb.queryByRole('list', { name: 'Report 화면' })).toBeNull();
  });

  it('레일에서 뜨는 목록은 자리가 넓은 쪽으로 펴고 화면 밖으로 나가지 않는다', () => {
    // 위쪽 대메뉴: 아이콘 위쪽에 맞춰 아래로.
    expect(flyoutAnchor({ top: 120, bottom: 156 }, 800)).toEqual({ top: 120, maxHeight: 672 });
    // 아래쪽 대메뉴: 아이콘 아래쪽에 맞춰 위로.
    expect(flyoutAnchor({ top: 700, bottom: 736 }, 800)).toEqual({ bottom: 64, maxHeight: 728 });
    // 화면 가장자리에 붙지 않는다.
    expect(flyoutAnchor({ top: 0, bottom: 36 }, 800)).toEqual({ top: 8, maxHeight: 784 });
  });

  it('[ 키로 접고 펴지만, 입력 칸에서 누른 [ 는 무시한다', () => {
    render(
      <AppShell sections={NAV_SECTIONS} current={PATHS.monitorSystem} onNavigate={() => undefined}>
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
    render(shell(PATHS.monitorSystem));
    act(() => screen.getByRole('button', { name: '벽걸이 모드' }).click());
    expect(document.documentElement.dataset['wall']).toBe('on');
    act(() => screen.getByRole('button', { name: '벽걸이 모드 끄기' }).click());
    expect(document.documentElement.dataset['wall']).toBeUndefined();
  });

  it('연결 상태를 점과 글자로 보여주고, 요청 결과에 따라 바뀐다', () => {
    render(shell(PATHS.monitorSystem));
    expect(screen.getByText('연결 확인 전')).toBeTruthy();
    act(() => reportResponse(502));
    expect(screen.getByText('서버 연결 끊김')).toBeTruthy();
    act(() => reportResponse(200));
    expect(screen.getByText('서버 연결됨')).toBeTruthy();
  });

  it('화면 도구는 페이지 머리말 자리에 그리고, 자리가 없으면 제자리에 그린다', () => {
    const { unmount } = render(
      <AppShell sections={NAV_SECTIONS} current={PATHS.monitorSystem} onNavigate={() => undefined}>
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
    const { rerender } = render(shell(PATHS.monitorSystem));
    rerender(shell(PATHS.stats));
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

describe('J12 — 제품 표지(BrandMark)', () => {
  it('헤더 T 자리에 메인 파란색 둥근 정사각형 + 흰 T(가로 막대·세로 기둥 두 조각)가 있다', () => {
    render(shell(PATHS.search));
    const mark = document.querySelector('.shell__brand svg.shell__logo');
    expect(mark).not.toBeNull();
    expect(mark?.querySelector('rect')?.getAttribute('fill')).toBe(BRAND_MARK_BLUE);
    expect(mark?.querySelectorAll('[fill="#ffffff"]')).toHaveLength(2);
    // 장식이다 — 이름은 옆 제품명 글자와 링크 이름이 전한다.
    expect(mark?.getAttribute('aria-hidden')).toBe('true');
  });
});
