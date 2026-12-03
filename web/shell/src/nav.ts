/**
 * 콘솔 메뉴 (J6: 2단계).
 *
 * - 1단계(섹션)는 상단 전역 바(GNB)에, 지금 섹션의 2단계(화면)는 좌측 메뉴(LNB)에 보인다.
 * - 좌측 메뉴는 **모든 섹션에서 같은 규칙**으로 전체 메뉴 트리를 보인다(섹션 아이콘 + 지금 섹션의 화면). 근거는
 *   docs/plan/tasks/J6.md "좌측 메뉴 규칙".
 * - 화면이 아직 없는 항목은 `enabled: false`로 자리만 둔다. 숨겨지고, 그 경로로 와도 기본 화면으로 돌린다.
 *
 * 단계 2에서는 capability·권한으로 걸러진다 (target-architecture.md §3.2). PoC는 권한 검사가 없다 —
 * **권한은 서버에서 한다** (docs/coding-rules.md §3.3).
 */
import type { IconName } from '@web/design-system';

export interface NavScreen {
  /** 해시 경로(`/ingest` 등). */
  readonly path: string;
  readonly label: string;
  readonly icon: IconName;
  /** `false`면 화면이 아직 없다. 메뉴에서 숨기고 경로로도 열지 않는다. 기본 `true`. */
  readonly enabled?: boolean;
}

export interface NavSection {
  readonly id: string;
  readonly label: string;
  readonly icon: IconName;
  /**
   * 섹션의 화면들. 2단계가 없는 섹션은 화면 하나(섹션 자신)만 둔다 — 그러면 섹션 경로 = 그 화면 경로다.
   * 첫 번째로 보이는 화면이 섹션의 기본 화면이다.
   */
  readonly screens: readonly NavScreen[];
}

export const NAV_SECTIONS: readonly NavSection[] = [
  {
    id: 'monitor',
    label: '모니터링',
    icon: 'activity',
    screens: [{ path: '/monitor', label: '모니터링', icon: 'activity' }],
  },
  {
    id: 'search',
    label: '로그 검색',
    icon: 'search',
    screens: [{ path: '/search', label: '로그 검색', icon: 'search' }],
  },
  {
    id: 'stats',
    label: '통계',
    icon: 'chart-column',
    screens: [{ path: '/stats', label: '통계', icon: 'chart-column' }],
  },
  {
    id: 'ingest',
    label: '수신 설정',
    icon: 'inbox',
    screens: [
      { path: '/ingest', label: '리스너·수신 현황', icon: 'radio' },
      // TODO(J5): 로그 등록(OCSF 매핑) 화면을 붙이면 enabled를 지운다.
      { path: '/ingest/onboarding', label: '로그 등록', icon: 'list-plus', enabled: false },
    ],
  },
];

/** 기본 화면. 부하를 걸고 바로 보는 것이 이 콘솔의 핵심 사용 방식이다 (J1 화면 4). */
export const DEFAULT_PATH = '/monitor';

/** 메뉴에 보일 화면. 화면이 없는 자리(`enabled: false`)를 뺀다. */
export function visibleScreens(section: NavSection): readonly NavScreen[] {
  return section.screens.filter((screen) => screen.enabled !== false);
}

/** 화면이 둘 이상 보이는 섹션만 2단계가 있다. 하나뿐이면 섹션이 곧 화면이다. */
export function hasSubmenu(section: NavSection): boolean {
  return visibleScreens(section).length > 1;
}

/** 섹션을 누르면 갈 경로(첫 번째로 보이는 화면). 보이는 화면이 없으면 `null`. */
export function sectionPath(section: NavSection): string | null {
  return visibleScreens(section)[0]?.path ?? null;
}

export interface NavLocation {
  readonly section: NavSection;
  readonly screen: NavScreen;
}

/** 경로가 가리키는 섹션과 화면. 모르는 경로나 숨긴 화면이면 `null`. */
export function locate(path: string, sections: readonly NavSection[] = NAV_SECTIONS): NavLocation | null {
  for (const section of sections) {
    const screen = visibleScreens(section).find((candidate) => candidate.path === path);
    if (screen !== undefined) return { section, screen };
  }
  return null;
}

export function isKnownPath(path: string, sections: readonly NavSection[] = NAV_SECTIONS): boolean {
  return locate(path, sections) !== null;
}
