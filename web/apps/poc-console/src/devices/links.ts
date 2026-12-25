/**
 * 장비 하나의 로그로 가는 검색 링크(J45). 장비 **유형**이 아니라 그 장비(`device_id`) 조건이다 — 같은 유형의 다른 장비 로그가 섞이지 않는다.
 *
 * 조건은 칩으로 싣는다(사용자가 검색 화면에서 끄거나 지울 수 있다). 기간은 **받은 시각(`recv_time`)** 기준 최근 15분이다 —
 * 장비 시계·시간대가 틀려도 방금 들어온 줄이 보인다. Monitor › Devices 등 다른 장비 화면도 이 함수를 쓴다.
 */
import { drilldownHash, recentRange } from '../context/console-context.ts';

/** 장비 로그 링크·첫 로그 확인이 보는 기간(초). */
export const FIRST_LOGS_SECONDS = 900;

export function deviceLogsHref(deviceId: number, seconds: number = FIRST_LOGS_SECONDS, now: number = Date.now()): string {
  return drilldownHash({
    timeRange: { ...recentRange(seconds, now), field: 'recv_time' },
    conditions: [{ field: 'device_id', value: deviceId }],
  });
}
