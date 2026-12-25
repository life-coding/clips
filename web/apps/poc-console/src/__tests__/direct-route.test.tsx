/**
 * 주소로 바로 들어오기(J37): 새 브라우저에 화면 주소를 붙여 넣거나 새로고침해도 그 화면이 열린다.
 *
 * 앱의 메뉴(`buildNavSections` + Log generator 주소, 알람 배지, 콘텐츠 메뉴)와 경로 판별(`useHashRoute`의 기본 메뉴
 * `NAV_SECTIONS`)은 서로 다른 목록이다. 둘이 어긋나면 메뉴에 있는 화면이 첫 진입에서 기본 화면으로 튄다 — 그것을 막는다.
 */
import { renderHook } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import type { ContentBoardSummary } from '@web/api-client';
import { DEFAULT_PATH, PATHS, buildNavSections, contentBoardPath, isRoutable, useHashRoute, visibleScreens } from '@web/shell';
import { rewriteBoardHref } from '../content/routes.ts';

function enter(hash: string): string {
  globalThis.location.hash = hash;
  const { result, unmount } = renderHook(() => useHashRoute());
  const path = result.current.path;
  unmount();
  return path;
}

afterEach(() => {
  globalThis.location.hash = '';
});

/** 앱이 실제로 쓰는 메뉴(바깥 도구 주소가 있는 빌드)의 해시 화면 전부. */
const APP_PATHS = buildNavSections({ loggenUrl: 'http://127.0.0.1:7070/' })
  .flatMap((section) => visibleScreens(section))
  .filter(isRoutable)
  .map((screen) => screen.path);

describe('주소로 바로 들어오기 (J37)', () => {
  it('앱 메뉴의 모든 화면은 첫 진입에서 그 화면이고, 기본 화면으로 해시를 바꾸지 않는다', () => {
    expect(APP_PATHS).toContain(PATHS.monitorAlerts);
    expect(APP_PATHS).toContain(PATHS.logTypes);
    for (const path of APP_PATHS) {
      expect(enter(`#${path}`), path).toBe(path);
      expect(globalThis.location.hash, path).toBe(`#${path}`);
    }
  });

  it('? 뒤 화면 상태(알람 옆 패널 등)는 첫 진입에서도 그대로 남는다', () => {
    expect(enter(`#${PATHS.monitorAlerts}?alert=A-1042`)).toBe(PATHS.monitorAlerts);
    expect(globalThis.location.hash).toBe(`#${PATHS.monitorAlerts}?alert=A-1042`);
  });

  it('콘텐츠 화면 주소(#/board/<id>)는 화면 목록이 오기 전에도 아는 경로다', () => {
    const path = contentBoardPath('report.summary');
    expect(enter(`#${path}?from=2026-12-21T15:00:00.000Z`)).toBe(path);
    expect(globalThis.location.hash).toContain(path);
  });

  it('옛 보고서 주소(report.daily|weekly|monthly, J38)는 보고서 하나로 — 기간이 없으면 그 화면의 프리셋, 있으면 그 기간', () => {
    const summary = contentBoardPath('report.summary');
    expect(enter('#/board/report.daily')).toBe(summary);
    expect(globalThis.location.hash).toBe(`#${summary}?preset=yesterday`);
    expect(enter('#/board/report.weekly?device=3')).toBe(summary);
    expect(globalThis.location.hash).toBe(`#${summary}?device=3&preset=last_week`);
    expect(enter('#/board/report.monthly')).toBe(summary);
    expect(globalThis.location.hash).toBe(`#${summary}?preset=last_month`);
    // 공유한 옛 링크에 기간이 있으면 그 기간 그대로(프리셋을 덧붙이지 않는다).
    expect(enter('#/board/report.weekly?from=2026-12-07T00:00:00.000Z&to=2026-12-14T00:00:00.000Z')).toBe(summary);
    expect(globalThis.location.hash).toBe(`#${summary}?from=2026-12-07T00%3A00%3A00.000Z&to=2026-12-14T00%3A00%3A00.000Z`);
  });

  it('옛 경로는 새 경로로 돌리고(? 뒤 유지), 모르는 경로만 기본 화면으로 간다', () => {
    expect(enter('#/ingest/onboarding?c=cand-1')).toBe(PATHS.logTypes);
    expect(globalThis.location.hash).toBe(`#${PATHS.logTypes}?c=cand-1`);
    expect(enter('#/no/such/screen')).toBe(DEFAULT_PATH);
    expect(globalThis.location.hash).toBe(`#${DEFAULT_PATH}`);
  });
});

describe('탭 보드의 옛 주소 (J39, README §4.34)', () => {
  const tabBoard = (id: string, section: 'dashboard' | 'monitor' | 'analysis' | 'report', order: number, tab: string): ContentBoardSummary => ({
    id,
    title: id,
    description: null,
    menu: { section, order, label: tab, tab, tab_label: tab === 'overview' ? null : tab },
    device_types: [],
    enabled: true,
    disabled_reason: null,
    presentation: 'page',
  });
  const boards = [
    tabBoard('dashboard.overview', 'dashboard', 10, 'overview'),
    tabBoard('monitor.firewall', 'monitor', 20, 'firewall'),
    tabBoard('analysis.ddos_history', 'analysis', 20, 'ddos'),
    tabBoard('report.summary', 'report', 10, 'overview'),
  ];

  it('옛 메뉴 줄(#/board/analysis.ddos_history 등)은 그 구역 탭 화면의 탭으로 바꿔 보낸다', () => {
    expect(rewriteBoardHref('#/board/analysis.ddos_history?range=30d', boards, [])).toBe(`#${PATHS.investigate}?tab=ddos&range=30d`);
    expect(rewriteBoardHref('#/board/monitor.firewall', boards, [])).toBe(`#${PATHS.monitorSecurity}?tab=firewall`);
    // J38 옛 보고서 주소는 shell이 report.summary?preset=으로, 앱이 다시 보고서 탭 화면으로(프리셋 유지).
    expect(rewriteBoardHref('#/board/report.summary?preset=last_week', boards, [])).toBe(`#${PATHS.report}?preset=last_week`);
    // 옛 Dashboard 고르개 주소의 view=는 남긴다 — 탭 화면이 탭 키로 읽는다(옛 화면 id dashboard.overview는 이제 통합 탭 보드).
    expect(rewriteBoardHref('#/board/dashboard.overview?view=ips', boards, [])).toBe(`#${PATHS.dashboard}?view=ips`);
  });

  it('탭 화면 경로(?tab=)는 첫 진입에서 그 화면이다', () => {
    for (const path of [PATHS.dashboard, PATHS.monitorSecurity, PATHS.investigate, PATHS.report]) {
      expect(enter(`#${path}?tab=ddos&range=24h`)).toBe(path);
      expect(globalThis.location.hash).toBe(`#${path}?tab=ddos&range=24h`);
    }
  });
});
