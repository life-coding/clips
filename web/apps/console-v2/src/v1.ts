/**
 * v1(poc-console)에서 가져다 쓰는 것을 한 곳에 모은다(J7 결정 "화면 로직은 v1을 그대로 쓴다").
 *
 * v2 1단계의 목적은 **디자인 비교**다. 화면 로직(검색 상태·SSE·폼 검증)을 복사하면 두 벌이 갈라지고, 같은 데이터로
 * 디자인만 비교한다는 전제가 깨진다. 그래서 v1 파일을 고치지 않고 읽기만 한다. 콘셉트가 정해지면(2단계)
 * 화면을 공용 패키지로 옮기거나 v2로 가져와 이 파일을 없앤다 — 앱끼리 소스를 직접 참조하는 것은 임시다.
 */
export { MonitorPage } from '../../poc-console/src/pages/MonitorPage.tsx';
export { SearchPage } from '../../poc-console/src/pages/SearchPage.tsx';
export { StatsPage } from '../../poc-console/src/pages/StatsPage.tsx';
export { IngestPage } from '../../poc-console/src/pages/IngestPage.tsx';
export { OnboardingPage } from '../../poc-console/src/pages/OnboardingPage.tsx';
export { HISTORY_SERIES, usePipelineStream } from '../../poc-console/src/hooks/usePipelineStream.ts';
export { collectSignals, type Signal } from '../../poc-console/src/monitor/signals.ts';
export { describeContext, readContext, subscribeContext } from '../../poc-console/src/context/console-context.ts';
