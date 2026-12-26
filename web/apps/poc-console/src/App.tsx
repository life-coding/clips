/**
 * 화면들을 shell에 꽂는다.
 *
 * 경로별로 **다른 컴포넌트가 마운트**된다. 실시간 지표 화면(Ingestion Status·Monitor Devices·Monitor System·Listeners)이 각자 SSE를 열고, 떠날 때
 * 정리 함수에서 닫는다 (usePipelineStream 계약). 전역 바의 알림 벨은 앱 수준 구독 하나를 쓴다(useAlerts).
 */
import { useEffect, useMemo, useState, useSyncExternalStore, type ReactNode } from 'react';
import { BACKGROUND_HEADERS, getSystemInfo } from '@web/api-client';
import { AppShell, PATHS, buildNavSections, contentBoardId, useHashRoute, type NavSection } from '@web/shell';
import { BoardPage } from './content/BoardPage.tsx';
import { ContentEnvContext, useContentEnvLoader } from './content/environment.tsx';
import { mergeContentMenu } from './content/menu.ts';
import { learnSystemTimeZone, systemTimeZone } from './content/report.ts';
import { entityOfPage, rewriteBoardHref } from './content/routes.ts';
import { DashboardScreen, InvestigateScreen, ReportScreen, SecurityMonitorScreen } from './content/screens.tsx';
import { describeContext, readContext, subscribeContext } from './context/console-context.ts';
import { AlertsPage } from './alerts/AlertsPage.tsx';
import { AuditPage } from './access/AuditPage.tsx';
import { AuthGate, type Auth } from './access/AuthGate.tsx';
import { KIND_LABELS, has } from './access/model.ts';
import { SecurityPolicyPage } from './access/SecurityPolicyPage.tsx';
import { UsersPage } from './access/UsersPage.tsx';
import { ForwardingPage } from './forwarding/ForwardingPage.tsx';
import { ReportHistoryPage } from './report/ReportHistoryPage.tsx';
import { ReportSchedulesPage } from './report/ReportSchedulesPage.tsx';
import { ChannelsPage } from './alerting/ChannelsPage.tsx';
import { MaintenancePage } from './alerting/MaintenancePage.tsx';
import { RulesPage } from './alerting/RulesPage.tsx';
import { useBellAlerts } from './monitor/useBellAlerts.ts';
import { DevicesPage } from './pages/DevicesPage.tsx';
import { IngestionStatusPage } from './pages/IngestionStatusPage.tsx';
import { ListenersPage } from './pages/ListenersPage.tsx';
import { MonitorDevicesPage } from './pages/MonitorDevicesPage.tsx';
import { MonitorSystemPage } from './pages/MonitorSystemPage.tsx';
import { OnboardingPage } from './pages/OnboardingPage.tsx';
import { SearchPage } from './pages/SearchPage.tsx';
import { StatsPage } from './pages/StatsPage.tsx';
import { BackupPage } from './system/BackupPage.tsx';
import { interceptSearchLink } from './search/tab-links.ts';
import { bundleToolsEnv, resolveLoggenUrl } from './tools.ts';

/** Log generator 바로가기는 빌드 설정이 정한다 — 번들 안에서 바뀌지 않으므로 한 번만 읽는다. */
const LOGGEN_URL = resolveLoggenUrl(bundleToolsEnv());

/**
 * 메뉴에서 숨긴 화면(최상위 관리자가 아닐 때의 Users·보안 정책, J34)의 제목. 주소로 열면 메뉴에서 찾지 못하므로 머리말 제목을 여기서 준다 —
 * 화면은 "권한 없음"을 그린다(access-forwarding.md §1.2).
 */
const HIDDEN_TITLES: Readonly<Record<string, string>> = {
  [PATHS.accessUsers]: 'Users',
  [PATHS.accessSecurity]: '보안 정책',
  [PATHS.systemBackup]: 'Backup',
};

/** 콘텐츠를 그리는 내장 화면(J16, J39 탭 화면 — Report 포함). 자기 기간을 화면 도구에 둔다 — 검색·통계의 공유 조건 알약을 숨긴다. */
const CONTENT_SCREENS: ReadonlySet<string> = new Set([PATHS.dashboard, PATHS.monitorSecurity, PATHS.investigate, PATHS.report]);
/** 공유 조건 알약과 무관한 화면(J40 Report › 예약·이력 — 기간이 실행마다 따로 있다). */
const NO_SHARED_CONTEXT: ReadonlySet<string> = new Set([PATHS.reportSchedules, PATHS.reportHistory]);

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
    case PATHS.reportSchedules:
      return <ReportSchedulesPage />;
    case PATHS.reportHistory:
      return <ReportHistoryPage />;
    case PATHS.listeners:
      return <ListenersPage />;
    case PATHS.logTypes:
      return <OnboardingPage />;
    case PATHS.ingestionStatus:
      return <IngestionStatusPage />;
    case PATHS.devices:
      return <DevicesPage />;
    case PATHS.forwarding:
      return <ForwardingPage />;
    case PATHS.alertRules:
      return <RulesPage />;
    case PATHS.alertChannels:
      return <ChannelsPage />;
    case PATHS.alertMaintenance:
      return <MaintenancePage />;
    case PATHS.accessUsers:
      return <UsersPage />;
    case PATHS.accessSecurity:
      return <SecurityPolicyPage />;
    case PATHS.accessAudit:
      return <AuditPage />;
    case PATHS.systemBackup:
      return <BackupPage />;
    default:
      // useHashRoute가 모르는 경로를 기본 경로로 바꾸므로 여기 오지 않는다. 그래도 조용히 빈 화면을 보여주지 않는다.
      return <DashboardScreen />;
  }
}

/**
 * 앱 진입. 로그인 문(AuthGate, J34)을 지나야 셸이 그려진다. 개발 중에는 목 기본 세션·server 개발 우회·세션 API 없음(개발 우회 켬)이면
 * 입력 없이 바로 들어간다(사용자 요청 2026-12-23).
 */
export function App({ authBypass }: { readonly authBypass?: boolean } = {}) {
  return (
    <AuthGate {...(authBypass === undefined ? {} : { devEntry: authBypass })}>
      {(auth, overlay) => <Console auth={auth} overlay={overlay} />}
    </AuthGate>
  );
}

/**
 * 시스템 시간대를 앱을 열 때 한 번 받는다(`GET /system/info`). 보고서 기간·"어제·지난주"·알람 "오늘 해결"·기준선의 날 경계가 모두
 * 이 시간대다 — Report 이력을 들르기 전후로 같은 링크의 결과가 달라지지 않게. 못 읽으면 기본값(보고서 API가 알려 주면 그때 바뀐다).
 * 바뀌면 그 값을 돌려줘 화면을 새 시간대로 다시 그리게 한다.
 */
function useSystemTimeZone(): string {
  const [zone, setZone] = useState(systemTimeZone);
  useEffect(() => {
    const controller = new AbortController();
    getSystemInfo({ signal: controller.signal, headers: BACKGROUND_HEADERS }).then(
      (info) => {
        if (!controller.signal.aborted && learnSystemTimeZone(info.time_zone?.id)) setZone(systemTimeZone());
      },
      () => undefined,
    );
    return () => controller.abort();
  }, []);
  return zone;
}

function Console({ auth, overlay }: { readonly auth: Auth; readonly overlay: ReactNode }) {
  const zone = useSystemTimeZone();
  const { path, navigate } = useHashRoute();
  // 메뉴 트리(J10). Users·보안 정책은 최상위 관리자(`account`)에게만 보인다(J34, AF-D1).
  const accountAdmin = has(auth.session, 'account');
  const baseSections = useMemo(() => buildNavSections({ loggenUrl: LOGGEN_URL, accountAdmin }), [accountAdmin]);
  const env = useContentEnvLoader(path);
  const { boards, entities, boardTitles, pageParams } = env;
  const alerts = useBellAlerts();
  // Monitor › 알람 메뉴 옆에 열린 알람 수(시안 core-flow ①).
  const sections = useMemo(
    () => withAlertBadge(mergeContentMenu(baseSections, boards, entities), alerts.openCount),
    [baseSections, boards, entities, alerts.openCount],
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
      {...(contentBoardId(path) === null
        ? Object.hasOwn(HIDDEN_TITLES, path)
          ? { fallbackTitle: HIDDEN_TITLES[path] ?? '' }
          : {}
        : { fallbackTitle: boardTitles.get(contentBoardId(path) ?? '') ?? '' })}
      account={{
        name: auth.session.user.display_name.length > 0 ? auth.session.user.display_name : auth.session.user.login_id,
        kindLabel: auth.bypass ? '개발 우회' : KIND_LABELS[auth.session.user.kind],
        detail: `${auth.session.user.login_id} · ${auth.bypass ? '개발 우회(세션 API 없음)' : KIND_LABELS[auth.session.user.kind]}`,
        ...(auth.bypass ? {} : { onChangePassword: auth.changePassword, onLogout: auth.logout }),
        onShowPermissions: auth.showPermissions,
      }}
      overlay={overlay}
      // 콘텐츠 화면은 자기 기간을 화면 도구에 둔다(SC-R10). 검색·통계의 공유 조건 알약은 그 화면과 무관해 숨긴다.
      {...(contentBoardId(path) !== null || CONTENT_SCREENS.has(path) || NO_SHARED_CONTEXT.has(path)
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
        {/* 시스템 시간대가 바뀌면(앱을 연 직후 한 번) 화면을 새로 그려 날 경계를 다시 계산한다. */}
        <Route key={zone} path={path} />
      </ContentEnvContext.Provider>
      {toast !== null && (
        <div className="ds-toast" role="status">
          {toast}
        </div>
      )}
    </AppShell>
  );
}
