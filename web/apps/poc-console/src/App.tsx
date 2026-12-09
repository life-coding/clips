/**
 * 화면들을 shell에 꽂는다.
 *
 * 경로별로 **다른 컴포넌트가 마운트**된다. 실시간 지표 화면(Ingestion Status·Monitor Devices·Monitor System·Listeners)이 각자 SSE를 열고, 떠날 때
 * 정리 함수에서 닫는다 (usePipelineStream 계약). 전역 바의 알림 벨은 앱 수준 구독 하나를 쓴다(useAlerts).
 */
import { useEffect, useMemo, useState, useSyncExternalStore } from 'react';
import { listContentBoards, type ContentBoardSummary } from '@web/api-client';
import { AppShell, PATHS, buildNavSections, contentBoardId, useHashRoute } from '@web/shell';
import { BoardPage } from './content/BoardPage.tsx';
import { firstBoardPath, mergeContentMenu } from './content/menu.ts';
import { describeContext, readContext, subscribeContext } from './context/console-context.ts';
import { useAlerts } from './monitor/useAlerts.ts';
import { DashboardPage, ReportPage } from './pages/PlaceholderPage.tsx';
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

/** 알림을 보여 주는 시간(ms). */
const TOAST_MS = 4000;

function Route({ path, boardTitles }: { readonly path: string; readonly boardTitles: ReadonlyMap<string, string> }) {
  const boardId = contentBoardId(path);
  if (boardId !== null) return <BoardPage boardId={boardId} boardTitles={boardTitles} />;
  switch (path) {
    case PATHS.dashboard:
      return <DashboardPage />;
    case PATHS.search:
      return <SearchPage />;
    case PATHS.stats:
      return <StatsPage />;
    case PATHS.monitorDevices:
      return <MonitorDevicesPage />;
    case PATHS.monitorSystem:
      return <MonitorSystemPage />;
    case PATHS.report:
      return <ReportPage />;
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
      return <DashboardPage />;
  }
}

/**
 * 콘텐츠 화면 목록(J14, content.yaml `listContentBoards`). 메뉴 섞기에 쓴다. 화면을 옮길 때마다 다시 읽는다 — 장비를 처음 등록하면
 * 흐린 메뉴가 켜져야 한다(SC-D4). 못 읽으면 내장 메뉴만 보인다(콘텐츠 화면 주소는 그래도 열린다).
 */
function useContentBoards(path: string): readonly ContentBoardSummary[] {
  const [boards, setBoards] = useState<readonly ContentBoardSummary[]>([]);
  useEffect(() => {
    const controller = new AbortController();
    listContentBoards(undefined, { signal: controller.signal }).then(
      (response) => setBoards(response.items),
      () => {
        // 목록 실패는 메뉴만 줄인다. 화면 자체의 오류는 BoardPage가 보인다. 앞서 받은 목록은 그대로 둔다.
      },
    );
    return () => controller.abort();
  }, [path]);
  return boards;
}

export function App() {
  const { path, navigate } = useHashRoute();
  const boards = useContentBoards(path);
  const sections = useMemo(() => mergeContentMenu(SECTIONS, boards), [boards]);
  const boardTitles = useMemo(() => new Map(boards.map((board) => [board.id, board.title])), [boards]);
  const dashboardBoard = firstBoardPath(boards, 'dashboard');

  useEffect(() => {
    // Dashboard의 빈 자리(#/dashboard, 기본 화면)는 콘텐츠 Dashboard 화면이 오면 그 화면으로 옮긴다. 뒤로 가기에 빈 자리가 남지 않게 replace.
    if (path === PATHS.dashboard && dashboardBoard !== null) globalThis.location.replace(`#${dashboardBoard}`);
  }, [path, dashboardBoard]);
  // 검색·통계가 고른 기간·범위(P1). 전역 바에 보여 주어 화면을 옮겨도 같은 조건이라는 것을 알린다.
  const context = useSyncExternalStore(subscribeContext, readContext);
  const alerts = useAlerts();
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
      {...(contentBoardId(path) !== null
        ? {}
        : { context: <span title="검색·통계 화면이 함께 쓰는 기간과 범위">공유 조건: {describeContext(context)}</span> })}
      alerts={{
        items: alerts.items,
        pending: alerts.pending,
        source: '파이프라인·시스템 이상 신호',
        // 가장 나쁜 신호가 있는 화면으로 보낸다: 어플라이언스 쪽이면 Monitor › System, 아니면 파이프라인 전 구간(Ingestion › Status).
        ...(alerts.items[0]?.scope === 'system'
          ? { moreHref: `#${PATHS.monitorSystem}`, moreLabel: 'Monitor › System에서 보기' }
          : { moreHref: `#${PATHS.ingestionStatus}`, moreLabel: 'Ingestion › Status에서 보기' }),
      }}
    >
      <Route path={path} boardTitles={boardTitles} />
      {toast !== null && (
        <div className="ds-toast" role="status">
          {toast}
        </div>
      )}
    </AppShell>
  );
}
