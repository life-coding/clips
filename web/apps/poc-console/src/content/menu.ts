/**
 * 메뉴 섞기(J14, spec/content/README.md §4.6): 내장 화면 + 콘텐츠 화면 목록의 `menu`가 있는 화면.
 *
 * - 같은 구역에서 `order` 오름차순. 내장 화면의 `order`는 고정이다(Monitor: Devices 10, System 90 · Analysis: Statistics 90).
 *   그래서 Monitor는 "Devices · Firewall · IPS · DDoS · System"이 된다(§4.7).
 * - Dashboard에는 내장 화면이 없다(§4.6 표). 콘텐츠 Dashboard 화면이 있으면 J10의 빈 자리(`#/dashboard`)를 대신하고, 하나도 없으면 빈 자리를 남긴다.
 * - Report도 같다(1차 콘텐츠에 없다 — 빈 자리 그대로).
 * - `enabled: false` 화면은 숨기지 않고 흐리게 둔다(SC-D4).
 */
import type { ContentBoardSummary, ContentMenuSection } from '@web/api-client';
import type { IconName } from '@web/design-system';
import { PATHS, contentBoardPath, type NavScreen, type NavSection } from '@web/shell';

/** 내장 화면의 메뉴 자리(§4.6 표). 콘텐츠는 이 값을 피한다. */
export const BUILTIN_ORDER: Readonly<Record<string, number>> = {
  [PATHS.monitorDevices]: 10,
  [PATHS.monitorSystem]: 90,
  [PATHS.stats]: 90,
};

/** 구역의 빈 자리 화면(콘텐츠가 오면 빠진다). */
const PLACEHOLDERS: Readonly<Record<string, string>> = { dashboard: PATHS.dashboard, report: PATHS.report };

/** 구역별 콘텐츠 화면 아이콘. 장비 이름으로 고르지 않는다(ADR-0009) — 구역만 본다. */
const SECTION_ICON: Readonly<Record<ContentMenuSection, IconName>> = {
  dashboard: 'layout-dashboard',
  monitor: 'activity',
  analysis: 'chart-column',
  report: 'file-text',
};

/** SC-D4 흐린 메뉴의 설명. */
export const DISABLED_NOTE = '등록된 장비 없음';

export function mergeContentMenu(sections: readonly NavSection[], boards: readonly ContentBoardSummary[]): NavSection[] {
  return sections.map((section) => {
    const own = boards.filter((board) => board.menu?.section === section.id);
    if (own.length === 0) return section;
    const content = own.map((board) => ({
      order: board.menu?.order ?? 0,
      screen: {
        path: contentBoardPath(board.id),
        label: board.menu?.label ?? board.title,
        icon: SECTION_ICON[board.menu?.section ?? 'dashboard'],
        ...(board.enabled ? {} : { dimmed: true, note: DISABLED_NOTE }),
      } satisfies NavScreen,
    }));
    const placeholder = PLACEHOLDERS[section.id];
    const builtin = section.screens
      .filter((screen) => screen.path !== placeholder)
      .map((screen, at) => ({ order: BUILTIN_ORDER[screen.path] ?? (at + 1) * 10, screen }));
    // 정렬은 안정적이다: 같은 order면 내장 화면이 먼저(내장 목록이 앞에 있다).
    const merged = [...builtin, ...content].sort((a, b) => a.order - b.order).map((entry) => entry.screen);
    return { ...section, screens: merged };
  });
}

/** 구역의 첫 콘텐츠 화면 경로(빈 자리 `#/dashboard`로 왔을 때 옮겨 갈 곳). 없으면 `null`. */
export function firstBoardPath(boards: readonly ContentBoardSummary[], section: ContentMenuSection): string | null {
  const first = boards
    .filter((board) => board.menu?.section === section)
    .sort((a, b) => (a.menu?.order ?? 0) - (b.menu?.order ?? 0))[0];
  return first === undefined ? null : contentBoardPath(first.id);
}
