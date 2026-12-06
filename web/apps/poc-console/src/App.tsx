/**
 * 화면들을 shell에 꽂는다.
 *
 * 경로별로 **다른 컴포넌트가 마운트**된다. 모니터링·수신 화면이 각자 SSE를 열고, 떠날 때
 * 정리 함수에서 닫는다 (usePipelineStream 계약). 전역 바의 알림 벨은 앱 수준 구독 하나를 쓴다(useAlerts).
 */
import { useEffect, useState, useSyncExternalStore } from 'react';
import { AppShell, NAV_SECTIONS, useHashRoute } from '@web/shell';
import { describeContext, readContext, subscribeContext } from './context/console-context.ts';
import { useAlerts } from './monitor/useAlerts.ts';
import { MonitorPage } from './pages/MonitorPage.tsx';
import { SearchPage } from './pages/SearchPage.tsx';
import { StatsPage } from './pages/StatsPage.tsx';
import { IngestPage } from './pages/IngestPage.tsx';
import { OnboardingPage } from './pages/OnboardingPage.tsx';
import { interceptSearchLink } from './search/tab-links.ts';

/** 알림을 보여 주는 시간(ms). */
const TOAST_MS = 4000;

function Route({ path }: { readonly path: string }) {
  switch (path) {
    case '/monitor':
      return <MonitorPage />;
    case '/search':
      return <SearchPage />;
    case '/stats':
      return <StatsPage />;
    case '/ingest':
      return <IngestPage />;
    case '/ingest/onboarding':
      return <OnboardingPage />;
    default:
      // useHashRoute가 모르는 경로를 기본 경로로 바꾸므로 여기 오지 않는다.
      // 그래도 조용히 빈 화면을 보여주지 않는다.
      return <MonitorPage />;
  }
}

export function App() {
  const { path, navigate } = useHashRoute();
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
      sections={NAV_SECTIONS}
      current={path}
      onNavigate={navigate}
      context={<span title="검색·통계 화면이 함께 쓰는 기간과 범위">공유 조건: {describeContext(context)}</span>}
      alerts={{
        items: alerts.items,
        pending: alerts.pending,
        source: '모니터링 이상 신호',
        moreHref: '#/monitor',
        moreLabel: '모니터링에서 보기',
      }}
    >
      <Route path={path} />
      {toast !== null && (
        <div className="ds-toast" role="status">
          {toast}
        </div>
      )}
    </AppShell>
  );
}
