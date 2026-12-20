/**
 * Monitor › Devices의 "로그가 들어오고 있나" (J10 → J11: **장비 단위**).
 *
 * 값은 server의 `GET /api/v1/devices/status`(device-registry.yaml, IC-R10)다. 마지막 수신 시각은 server가 ingest 지표로 모은 값이고
 * (화면이 본 시각이 아니다), server·ingest를 다시 띄워도 ClickHouse 일 요약의 "마지막으로 받은 날"이 남는다.
 * `state`는 server가 정한다(기준 `stale_after_seconds`). `unknown`은 ingest 지표를 못 받는 중이라 "끊김"으로 그리지 않는다.
 */
import type { DeviceReceiveState, DeviceReceiveStatus } from '@web/api-client';

/** 표 순서: 끊긴 장비가 위(이상한 것이 위로, J4), 그다음 모름 → 받은 적 없음 → 수신 중. 같은 상태 안에서는 EPS가 큰 순, 이름 순. */
const RANK: Record<DeviceReceiveState, number> = { stale: 0, unknown: 1, never: 2, receiving: 3 };

export function receptionRows(devices: readonly DeviceReceiveStatus[]): readonly DeviceReceiveStatus[] {
  return [...devices].sort(
    (a, b) => RANK[a.state] - RANK[b.state] || (b.eps ?? -1) - (a.eps ?? -1) || a.name.localeCompare(b.name),
  );
}

export interface ReceptionSummary {
  readonly receiving: number;
  readonly stale: number;
  readonly never: number;
  readonly unknown: number;
  /** 수신 중인 장비의 EPS 합. 하나라도 모르면(`null`) 아는 것만 더하고, 다 모르면 `null`. */
  readonly eps: number | null;
}

export function summarize(devices: readonly DeviceReceiveStatus[]): ReceptionSummary {
  const count = (state: DeviceReceiveState) => devices.filter((device) => device.state === state).length;
  const known = devices.map((device) => device.eps).filter((eps): eps is number => eps != null);
  return {
    receiving: count('receiving'),
    stale: count('stale'),
    never: count('never'),
    unknown: count('unknown'),
    eps: known.length === 0 ? null : known.reduce((sum, eps) => sum + eps, 0),
  };
}

/** 마지막 수신 칸: 메모리의 시각이 있으면 그것, 없으면 일 요약의 날짜(`2026-12-06`, "그날 받았다"), 둘 다 없으면 `null`. */
export function lastReceived(device: DeviceReceiveStatus, format: (iso: string) => string): string | null {
  if (device.last_received_at != null) return format(device.last_received_at);
  if (device.last_received_date != null) return `${device.last_received_date} (일 요약)`;
  return null;
}
