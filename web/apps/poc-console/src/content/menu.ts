/**
 * 메뉴 섞기(J14 → J16, spec/content/README.md §4.6, navigation.md §1 보안 화면 정보 구조).
 *
 * - Dashboard: 내장 "Overview"(`#/dashboard`) 하나. 그 화면이 구역 dashboard의 콘텐츠 화면을 그린다(보기 고르개, SC2-D17).
 * - Monitor: 내장 "보안 관제 · Devices · System". 구역 monitor의 콘텐츠 화면은 메뉴에 따로 두지 않고 보안 관제의 **탭**이 된다(SC2-D15).
 *   보안 관제 탭 화면이 꺼져 있으면(장비 없음, SC-D4) 흐리게.
 * - Analysis: 내장 "조사"(5) · 콘텐츠 화면 · "Statistics"(90). 개체 사전의 전체 화면(v1 "대상 조사")은 조사가 그리므로 메뉴에서 뺀다(SC2-D18).
 * - Report: 콘텐츠 화면이 오면 빈 자리를 대신한다.
 * - 같은 구역에서 `order` 오름차순, 같으면 내장이 먼저. `enabled: false` 화면은 숨기지 않고 흐리게 둔다(SC-D4).
 * - J39(README §4.34): 탭 보드(`menu.tab`)는 메뉴 줄이 되지 않는다 — 구역의 탭 화면(내장 경로) 하나가 탭으로 그린다.
 *   Analysis는 조사 화면이 탭 화면, Report는 빈 자리(`#/report`)가 탭 화면이 된다.
 */
import type { ContentBoardSummary, ContentEntity, ContentMenuSection } from '@web/api-client';
import type { IconName } from '@web/design-system';
import { PATHS, contentBoardPath, type NavScreen, type NavSection } from '@web/shell';
import { tabOf } from './views.ts';

/** 내장 화면의 메뉴 자리(§4.6 표). 콘텐츠는 이 값을 피한다. */
export const BUILTIN_ORDER: Readonly<Record<string, number>> = {
  [PATHS.monitorSecurity]: 5,
  [PATHS.investigate]: 5,
  [PATHS.monitorDevices]: 10,
  [PATHS.monitorSystem]: 90,
  [PATHS.stats]: 90,
};

/** 구역의 빈 자리 화면(콘텐츠가 오면 빠진다). */
const PLACEHOLDERS: Readonly<Record<string, string>> = { report: PATHS.report };

/** 콘텐츠 화면을 메뉴에 따로 두지 않는 구역 — 내장 화면(Overview·보안 관제)이 그 화면들을 그린다. */
const ABSORBED: ReadonlySet<string> = new Set(['dashboard', 'monitor']);

/** 구역별 콘텐츠 화면 아이콘. 장비 이름으로 고르지 않는다(ADR-0009) — 구역만 본다. */
const SECTION_ICON: Readonly<Record<ContentMenuSection, IconName>> = {
  dashboard: 'layout-dashboard',
  monitor: 'activity',
  analysis: 'chart-column',
  report: 'file-text',
};

/** SC-D4 흐린 메뉴의 설명. */
export const DISABLED_NOTE = '등록된 장비 없음';

export function mergeContentMenu(
  sections: readonly NavSection[],
  boards: readonly ContentBoardSummary[],
  entities: readonly ContentEntity[] = [],
): NavSection[] {
  const entityPages = new Set(entities.map((entity) => entity.page));
  return sections.map((section) => {
    if (section.id === 'monitor') {
      const security = boards.find((board) => board.menu?.section === 'monitor' && board.presentation === 'tabs');
      const own = boards.filter((board) => board.menu?.section === 'monitor');
      // 탭 화면이 꺼졌거나(호환: 탭이 될 화면이 모두 꺼졌으면) 보안 관제를 흐리게.
      const off = security !== undefined ? !security.enabled : own.length > 0 && own.every((board) => !board.enabled);
      return {
        ...section,
        screens: section.screens.map((screen) =>
          screen.path === PATHS.monitorSecurity && off ? { ...screen, dimmed: true, note: DISABLED_NOTE } : screen,
        ),
      };
    }
    if (ABSORBED.has(section.id)) return section;
    const own = boards.filter(
      (board) =>
        board.menu?.section === section.id && board.presentation !== 'drawer' && !entityPages.has(board.id) && tabOf(board) === null,
    );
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
