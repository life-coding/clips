/**
 * 지표 값을 다루는 규칙 — **`null`과 0을 섞지 않는다.**
 *
 * ops-metrics.yaml §"지표 수집 상태": 숫자 지표가 `null`이면 **값을 모른다**는 뜻이고
 * 0이 아니다. 화면은 "데이터 없음"으로 표시한다. (common.yaml §6)
 */
import type { CollectStatus, PipelineSnapshot, ProcessName, ProcessStatus } from './ops-metrics.js';

/** 모르는 값을 그릴 때 쓰는 표시. 0으로 바꾸지 않는다. */
export const NO_DATA = '—';

export function isKnown<T>(value: T | null | undefined): value is T {
  return value !== null && value !== undefined;
}

/** 모르는 값은 `null`로 남긴다. 차트는 이 자리를 끊어 그린다. */
export function toChartValue(value: number | null | undefined): number | null {
  return isKnown(value) ? value : null;
}

export const COLLECT_STATUS_LABELS: Record<CollectStatus, string> = {
  ok: '정상',
  stale: '오래된 값',
  unreachable: '연결 실패',
  error: '해석 실패',
  not_configured: '구성에 없음',
};

/** `ok`가 아니면 그 프로세스가 원천인 모든 지표는 `null`이다 (규칙 1). */
export function isCollecting(status: CollectStatus | undefined): boolean {
  return status === 'ok';
}

/** 수집이 깨진 프로세스. 화면 맨 위에 그대로 보여준다. */
export function brokenProcesses(snapshot: PipelineSnapshot | null): readonly ProcessStatus[] {
  if (!snapshot) return [];
  return snapshot.processes.filter((p) => !isCollecting(p.status));
}

export function findProcess(
  snapshot: PipelineSnapshot | null,
  process: ProcessName,
): ProcessStatus | undefined {
  return snapshot?.processes.find((p) => p.process === process);
}

const UNITS = ['B', 'KiB', 'MiB', 'GiB', 'TiB', 'PiB'] as const;

export function formatBytes(value: number | null | undefined, digits = 1): string {
  if (!isKnown(value)) return NO_DATA;
  let scaled = value;
  let unit = 0;
  while (scaled >= 1024 && unit < UNITS.length - 1) {
    scaled /= 1024;
    unit += 1;
  }
  return `${scaled.toFixed(unit === 0 ? 0 : digits)} ${UNITS[unit]}`;
}

export function formatRate(value: number | null | undefined, suffix: string): string {
  if (!isKnown(value)) return NO_DATA;
  return `${formatNumber(value)} ${suffix}`;
}

export function formatBytesPerSec(value: number | null | undefined): string {
  if (!isKnown(value)) return NO_DATA;
  return `${formatBytes(value)}/s`;
}

export function formatNumber(value: number | null | undefined, digits?: number): string {
  if (!isKnown(value)) return NO_DATA;
  const fractionDigits = digits ?? (Number.isInteger(value) ? 0 : Math.abs(value) < 10 ? 2 : 0);
  return value.toLocaleString('ko-KR', {
    minimumFractionDigits: fractionDigits,
    maximumFractionDigits: fractionDigits,
  });
}

export function formatMillis(value: number | null | undefined): string {
  if (!isKnown(value)) return NO_DATA;
  return `${formatNumber(value, value < 10 ? 2 : 0)} ms`;
}

export function formatRatio(value: number | null | undefined): string {
  if (!isKnown(value)) return NO_DATA;
  return `${(value * 100).toFixed(1)}%`;
}

export function formatFlag(value: boolean | null | undefined): string {
  if (!isKnown(value)) return NO_DATA;
  return value ? '예' : '아니오';
}

export function formatTimestamp(value: string | null | undefined): string {
  if (!isKnown(value)) return NO_DATA;
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return value;
  // 시각은 RFC 3339 UTC로 오고, 타임존 변환은 화면이 한다 (common.yaml §3).
  return date.toLocaleString('ko-KR', { hour12: false });
}
