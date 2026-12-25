/**
 * 화면들을 shell에 꽂는다.
 *
 * 경로별로 **다른 컴포넌트가 마운트**된다. 실시간 지표 화면(Ingestion Status·Monitor Devices·Monitor System·Listeners)이 각자 SSE를 열고, 떠날 때
 * 정리 함수에서 닫는다 (usePipelineStream 계약). 전역 바의 알림 벨은 앱 수준 구독 하나를 쓴다(useAlerts).
 */
import { useEffect, useMemo, useState, useSyncExternalStore } from 'react';
import { AppShell, PATHS, buildNavSections, contentBoardId, useHashRoute, type NavSection } from '@web/shell';
import { BoardPage } from './content/BoardPage.tsx';
import { ContentEnvContext, useContentEnvLoader } from './content/environment.tsx';
import { mergeContentMenu } from './content/menu.ts';
import { entityOfPage, rewriteBoardHref } from './content/routes.ts';
import { DashboardScreen, InvestigateScreen, ReportScreen, SecurityMonitorScreen } from './content/screens.tsx';
import { describeContext, readContext, subscribeContext } from './context/console-context.ts';
import { AlertsPage } from './alerts/AlertsPage.tsx';
import { useBellAlerts } from './monitor/useBellAlerts.ts';
import { DevicesPage } from './pages/DevicesPage.tsx';
import { IngestionStatusPage } from './pages/IngestionStatusPage.tsx';
import { ListenersPage } from './pages/ListenersPage.tsx';
import { MonitorDevicesPage } from './pages/MonitorDevicesPage.tsx';
import { MonitorSystemPage } from './pages/MonitorSystemPage.tsx';
import { OnboardingPage } from './pages/OnboardingPage.tsx';
import { SearchPage } from './pages/SearchPage.tsx';
import { StatsPage } from './pages/StatsPage.tsx';
import { interceptSearchLink } from './search/tab-links.ts';
import { bundleToolsEnv, resolveLoggenUrl } from './tools.ts';

/** 메뉴 트리(J10). Log generator 바로가기는 빌드 설정이 정한다 — 번들 안에서 바뀌지 않으므로 한 번만 만든다. */
const SECTIONS = buildNavSections({ loggenUrl: resolveLoggenUrl(bundleToolsEnv()) });

/** 콘텐츠를 그리는 내장 화면(J16, J39 탭 화면 — Report 포함). 자기 기간을 화면 도구에 둔다 — 검색·통계의 공유 조건 알약을 숨긴다. */
const CONTENT_SCREENS: ReadonlySet<string> = new Set([PATHS.dashboard, PATHS.monitorSecurity, PATHS.investigate, PATHS.report]);

/** 메뉴의 Monitor › 알람 항목에 열린 알람 수를 단다. 모르면(`null`) 그대로. */
function withAlertBadge(sections: readonly NavSection[], openCount: number | null): readonly NavSection[] {
  if (openCount === null) return sections;
  return sections.map((section) => ({
    ...section,
    screens: section.screens.map((screen) => (screen.path === PATHS.monitorAlerts ? { ...screen, badge: openCount } : screen)),
  }));
}

/** 알림을 보여 주는 시간(ms). */
const TOAST_MS = 4000;

function Route({ path }: { readonly path: string }) {
  const boardId = contentBoardId(path);
  if (boardId !== null) return <BoardPage boardId={boardId} />;
  switch (path) {
    case PATHS.dashboard:
      return <DashboardScreen />;
    case PATHS.monitorSecurity:
      return <SecurityMonitorScreen />;
    case PATHS.investigate:
      return <InvestigateScreen />;
    case PATHS.search:
      return <SearchPage />;
    case PATHS.stats:
      return <StatsPage />;
    case PATHS.monitorAlerts:
      return <AlertsPage />;
    case PATHS.monitorDevices:
      return <MonitorDevicesPage />;
    case PATHS.monitorSystem:
      return <MonitorSystemPage />;
    case PATHS.report:
      return <ReportScreen />;
    case PATHS.listeners:
      return <ListenersPage />;
    case PATHS.logTypes:
      return <OnboardingPage />;
    case PATHS.ingestionStatus:
      return <IngestionStatusPage />;
    case PATHS.devices:
      return <DevicesPage />;
    default:
      // useHashRoute가 모르는 경로를 기본 경로로 바꾸므로 여기 오지 않는다. 그래도 조용히 빈 화면을 보여주지 않는다.
      return <DashboardScreen />;
  }
}

export function App() {
  const { path, navigate } = useHashRoute();
  const env = useContentEnvLoader(path);
  const { boards, entities, boardTitles, pageParams } = env;
  const alerts = useBellAlerts();
  // Monitor › 알람 메뉴 옆에 열린 알람 수(시안 core-flow ①).
  const sections = useMemo(
    () => withAlertBadge(mergeContentMenu(SECTIONS, boards, entities), alerts.openCount),
    [boards, entities, alerts.openCount],
  );

  useEffect(() => {
    // 새 정보 구조로 옮겨 간 콘텐츠 화면 주소(J16): 탭 화면 → 보안 관제, Dashboard 화면 → #/dashboard, 개체 전체 화면(v1 대상 조사) → 조사.
    // 개체 사전·화면 목록을 알아야 해서 shell의 고정 옛 경로 표가 아니라 여기서 한다. 뒤로 가기에 옛 주소가 남지 않게 replace.
    const id = contentBoardId(path);
    if (id === null) return;
    const known = boards.some((board) => board.id === id) || entityOfPage(id, entities) !== null;
    if (!known) return;
    const hash = globalThis.location.hash;
    const next = rewriteBoardHref(hash, boards, entities, (board) => pageParams.get(board) ?? null);
    if (next !== hash) globalThis.location.replace(next);
  }, [path, boards, entities, pageParams]);
  // 검색·통계가 고른 기간·범위(P1). 전역 바에 보여 주어 화면을 옮겨도 같은 조건이라는 것을 알린다.
  const context = useSyncExternalStore(subscribeContext, readContext);
  const [toast, setToast] = useState<string | null>(null);

  useEffect(() => {
    const onClick = (event: MouseEvent): void => {
      const message = interceptSearchLink(event, path);
      if (message !== null) setToast(message);
    };
    // 캡처 단계: 링크의 기본 동작(새 브라우저 탭)보다 먼저 받는다.
    document.addEventListener('click', onClick, true);
    return () => document.removeEventListener('click', onClick, true);
  }, [path]);

  useEffect(() => {
    if (toast === null) return undefined;
    const timer = setTimeout(() => setToast(null), TOAST_MS);
    return () => clearTimeout(timer);
  }, [toast]);

  return (
    <AppShell
      sections={sections}
      current={path}
      onNavigate={navigate}
      {...(contentBoardId(path) === null ? {} : { fallbackTitle: boardTitles.get(contentBoardId(path) ?? '') ?? '' })}
      // 콘텐츠 화면은 자기 기간을 화면 도구에 둔다(SC-R10). 검색·통계의 공유 조건 알약은 그 화면과 무관해 숨긴다.
      {...(contentBoardId(path) !== null || CONTENT_SCREENS.has(path)
        ? {}
        : { context: <span title="검색·통계 화면이 함께 쓰는 기간과 범위">공유 조건: {describeContext(context)}</span> })}
      alerts={
        alerts.fromAlerts
          ? {
              items: alerts.items,
              pending: alerts.pending,
              source: '열린 알람',
              // 전역 종 → Monitor › 알람(CF-D1).
              moreHref: `#${PATHS.monitorAlerts}`,
              moreLabel: 'Monitor › 알람에서 보기',
            }
          : {
              items: alerts.items,
              pending: alerts.pending,
              source: '파이프라인·시스템 이상 신호',
              // 알람 API를 못 쓸 때: 가장 나쁜 신호가 있는 화면으로 보낸다(J6).
              ...(alerts.systemFirst
                ? { moreHref: `#${PATHS.monitorSystem}`, moreLabel: 'Monitor › System에서 보기' }
                : { moreHref: `#${PATHS.ingestionStatus}`, moreLabel: 'Ingestion › Status에서 보기' }),
            }
      }
    >
      <ContentEnvContext.Provider value={env}>
        <Route path={path} />
      </ContentEnvContext.Provider>
      {toast !== null && (
        <div className="ds-toast" role="status">
          {toast}
        </div>
      )}
    </AppShell>
  );
}
