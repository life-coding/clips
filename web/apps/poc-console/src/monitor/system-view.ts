/**
 * Monitor › System의 순수 계산 (J10). 테스트: __tests__/menu-ia.test.tsx.
 */
import type { PipelineSnapshot, ProcessStatus } from '@web/api-client';

/**
 * 디스크가 차기까지 남은 날(예상) = (Journal 디스크 전체 − 사용) ÷ 일 사용량 예상.
 * 셋 중 하나라도 모르거나 일 사용량이 0이면 `null`(모른다). 보관 정책 삭제는 셈하지 않는다 — 보관 설정이 API에 없다.
 */
export function diskDaysLeft(snapshot: PipelineSnapshot | null): number | null {
  const io = snapshot?.io;
  const total = io?.disk_total_bytes ?? null;
  const used = io?.disk_used_bytes ?? null;
  const daily = io?.daily_bytes_estimate ?? null;
  if (total === null || used === null || daily === null || daily <= 0) return null;
  return Math.max(0, total - used) / daily;
}

/** 저장 엔진(DB) 프로세스. 이름이 `store-`로 시작하는 프로세스다(store-clickhouse·store-lucene, ops-metrics.yaml ProcessName). */
export function storeProcesses(snapshot: PipelineSnapshot | null): readonly ProcessStatus[] {
  return (snapshot?.processes ?? []).filter((process) => process.process.startsWith('store-'));
}
