/**
 * 내 세션 (spec/openapi/access.yaml `GET /api/v1/session`, S28).
 *
 * 화면은 `permissions`로 단추를 **숨긴다**(AC-R12). 숨기기는 편의일 뿐이고 막는 것은 server다(AC-N5) — 그래서 이 값으로
 * 요청을 거르지 않는다. 권한 집합은 열거로 닫혀 있지 않다(MVP 값 `view`·`change`·`export`·`account`) — 모르는 값은 무시한다.
 */
import { getJson, type RequestOptions } from './http.js';
import type { components } from './generated/access.js';

type Schemas = components['schemas'];

export type SessionInfo = Schemas['SessionInfo'];
export type SessionUser = Schemas['UserSummary'];
export type AccountKind = Schemas['AccountKind'];

export function getSession(options?: RequestOptions): Promise<SessionInfo> {
  return getJson('/api/v1/session', options);
}

/**
 * 알람을 처리(확인·담당·해결·메모)할 수 있는가. 알람 처리는 굵은 권한 `change`다(alerting.yaml "권한", AC-R11) —
 * 읽기 관리자(`view`만)는 못 한다. MVP 다음의 권한 문자열(`alerts:alert:manage`)도 받아 둔다.
 */
export function canManageAlerts(session: Pick<SessionInfo, 'permissions'>): boolean {
  return session.permissions.includes('change') || session.permissions.includes('alerts:alert:manage');
}
