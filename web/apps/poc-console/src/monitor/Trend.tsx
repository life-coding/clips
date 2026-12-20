/**
 * 추이 차트 하나(Ingestion › Status·Monitor › System). 이 화면이 열려 있는 동안 모은 값이다(서버 이력 없음, 미결정 O2).
 * 이력에 값이 없으면 차트 대신 빈 상태를 그린다 — 0으로 그리지 않는다.
 */
import { hasAnyValue, toSeriesData, type History } from '@web/api-client';
import { EmptyState, LineChart } from '@web/design-system';

/**
 * 추이 차트 높이. 네 개를 한 줄에 두고도 1080 화면에 들어가는 값이다.
 * J6에서 전역 바가 생겨 88에서 72로, J8에서 페이지 머리말·패널 머리줄이 커져 56으로 줄였다(1920×1080 한 화면 유지, J4 원칙).
 */
const TREND_HEIGHT = 56;

export function Trend({
  history,
  series,
  labels,
  formatValue,
}: {
  readonly history: History;
  readonly series: readonly string[];
  readonly labels: readonly string[];
  readonly formatValue: (value: number) => string;
}) {
  if (!hasAnyValue(history, series)) {
    return (
      <div className="mon-trend-empty">
        <EmptyState title="추이 없음" detail="아직 쌓인 값이 없다." />
      </div>
    );
  }
  const [x = [], ...rows] = toSeriesData(history, series);
  return (
    <LineChart
      x={x as readonly number[]}
      series={rows.map((values, at) => ({ label: labels[at] ?? series[at] ?? '', values }))}
      formatValue={formatValue}
      height={TREND_HEIGHT}
      compact
    />
  );
}
