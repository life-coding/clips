/**
 * v2 콘솔(J7): v1 화면을 v2 틀에 꽂고, 콘셉트를 바꾸면 화면을 다시 그린다.
 *
 * 화면을 다시 마운트하는 이유: v1 차트(uPlot)는 캔버스라 CSS 변수를 만들 때 한 번 읽는다. 테마는
 * `data-theme`를 관찰해 다시 만들지만 `data-concept`는 모른다. design-system을 고치지 않으려고(v1 불변)
 * 화면을 `key`로 다시 그린다. 대가: 바꿀 때 모니터링의 추이(화면이 모은 최근 5분)가 비워진다. 검색 조건은 주소에 있어 남는다.
 */
import { useSyncExternalStore } from 'react';
import { NAV_SECTIONS, useHashRoute } from '@web/shell';
import { useConcept } from './concept.ts';
import { TelemetryStrip } from './shell/TelemetryStrip.tsx';
import { V2Shell } from './shell/V2Shell.tsx';
import { useLive } from './shell/useLive.ts';
import {
  IngestPage,
  MonitorPage,
  OnboardingPage,
  SearchPage,
  StatsPage,
  describeContext,
  readContext,
  subscribeContext,
} from './v1.ts';

function Route({ path }: { readonly path: string }) {
  switch (path) {
    case '/search':
      return <SearchPage />;
    case '/stats':
      return <StatsPage />;
    case '/ingest':
      return <IngestPage />;
    case '/ingest/onboarding':
      return <OnboardingPage />;
    default:
      // useHashRoute가 모르는 경로를 기본 경로(/monitor)로 바꾼다.
      return <MonitorPage />;
  }
}

export function App() {
  const { path, navigate } = useHashRoute();
  const context = useSyncExternalStore(subscribeContext, readContext);
  const concept = useConcept();
  const live = useLive();
  return (
    <V2Shell
      sections={NAV_SECTIONS}
      current={path}
      onNavigate={navigate}
      context={<span title="검색·통계 화면이 함께 쓰는 기간과 범위">공유 조건: {describeContext(context)}</span>}
      alerts={{
        items: live.signals,
        pending: live.pending,
        source: '모니터링 이상 신호',
        moreHref: '#/monitor',
        moreLabel: '모니터링에서 보기',
      }}
      // 모니터링은 같은 값을 KPI 줄로 크게 보인다. 두 번 보이지 않는다.
      strip={path === '/monitor' ? undefined : <TelemetryStrip live={live} />}
    >
      <Route key={concept} path={path} />
    </V2Shell>
  );
}
