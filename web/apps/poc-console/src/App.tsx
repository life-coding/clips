/**
 * 화면 네 개를 shell에 꽂는다.
 *
 * 경로별로 **다른 컴포넌트가 마운트**된다. 모니터링·수신 화면이 각자 SSE를 열고, 떠날 때
 * 정리 함수에서 닫는다 (usePipelineStream 계약).
 */
import { AppShell, NAV_ITEMS, useHashRoute } from '@web/shell';
import { MonitorPage } from './pages/MonitorPage.tsx';
import { SearchPage } from './pages/SearchPage.tsx';
import { StatsPage } from './pages/StatsPage.tsx';
import { IngestPage } from './pages/IngestPage.tsx';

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
    default:
      // useHashRoute가 모르는 경로를 기본 경로로 바꾸므로 여기 오지 않는다.
      // 그래도 조용히 빈 화면을 보여주지 않는다.
      return <MonitorPage />;
  }
}

export function App() {
  const { path, navigate } = useHashRoute();
  return (
    <AppShell nav={NAV_ITEMS} current={path} onNavigate={navigate}>
      <Route path={path} />
    </AppShell>
  );
}
