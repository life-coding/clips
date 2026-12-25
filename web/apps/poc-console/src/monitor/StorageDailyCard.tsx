/**
 * 일별 저장 사용량(작업 H39, ST-K6, ops-metrics.yaml getStorageDailyUsage). 최근 30일 막대 + 하루 평균·최대.
 *
 * 지금 사용량·남은 일수(디스크 카드)만으로는 "하루에 얼마씩 쌓이는가"를 모른다 — 그 이력이다. 값은 그 날 발생한 로그가 **지금**
 * 차지하는 디스크(원본 일 파티션 합)라, 보관 기간·디스크 상한으로 지운 날은 0이다. 평균·최대는 끝난 날(오늘 UTC 제외)만으로 낸다.
 */
import { useCallback, useEffect } from 'react';
import { formatBytes, getStorageDailyUsage, type StorageDailyUsage } from '@web/api-client';
import { Card, CategoryBarChart, MetricList, ProblemView, SERIES_COLOR_VARS, type BarCategory, type MetricItem } from '@web/design-system';
import { useRequest } from '../hooks/useRequest.ts';

/** 다시 읽는 간격. 날 단위 값이라 자주 볼 까닭이 없다. */
const REFRESH_MS = 5 * 60_000;
const WINDOW_DAYS = 30;

/** 막대 범주(날마다 하나, 오래된 날부터). 이름은 `MM-DD`(UTC 날 — 파티션 기준). */
export function dailyBars(usage: StorageDailyUsage): BarCategory[] {
  return usage.days.map((day) => ({ key: day.day, label: day.day.slice(5), values: [day.bytes] }));
}

/** 요약 줄: 하루 평균·최대(끝난 날), 롤업·상태 표 크기. */
export function dailySummary(usage: StorageDailyUsage): MetricItem[] {
  return [
    { label: '하루 평균', value: usage.average_bytes === null ? '끝난 날 없음' : formatBytes(usage.average_bytes, 1), hint: '오늘(UTC)을 뺀 끝난 날만' },
    {
      label: '하루 최대',
      value: usage.max_bytes === null ? '끝난 날 없음' : `${formatBytes(usage.max_bytes, 1)}${usage.max_day === null ? '' : ` (${usage.max_day})`}`,
    },
    { label: '롤업·상태 표', value: formatBytes(usage.rollup_bytes, 1), hint: '연 단위 파티션이라 날로 나누지 않는다 — 지금 크기 합' },
  ];
}

export function StorageDailyCard() {
  const usage = useRequest(useCallback((signal: AbortSignal) => getStorageDailyUsage(WINDOW_DAYS, { signal }), []));
  const { run } = usage;
  useEffect(() => {
    void run();
    const timer = setInterval(() => {
      if (globalThis.document?.hidden !== true) void run();
    }, REFRESH_MS);
    return () => clearInterval(timer);
  }, [run]);
  return (
    <Card
      span={12}
      title="일별 저장 사용량"
      unit="bytes"
      hint="그 날(UTC) 발생한 로그가 지금 차지하는 디스크(원본 일 파티션 합). 보관 기간·디스크 상한으로 지운 날은 0이다."
    >
      {usage.error !== null && <ProblemView error={usage.error} />}
      {usage.data !== null && (
        <>
          <MetricList items={dailySummary(usage.data)} />
          <CategoryBarChart
            categories={dailyBars(usage.data)}
            series={[{ key: 'bytes', label: '저장 사용량', color: SERIES_COLOR_VARS[0] }]}
            unit="bytes"
            orientation="vertical"
            label={`최근 ${String(WINDOW_DAYS)}일 일별 저장 사용량`}
          />
        </>
      )}
    </Card>
  );
}
