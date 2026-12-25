/**
 * 내 세션 (spec/openapi/access.yaml `GET /api/v1/session`, S28).
 *
 * 화면은 `permissions`로 단추를 **숨긴다**(AC-R12). 숨기기는 편의일 뿐이고 막는 것은 server다(AC-N5) — 그래서 이 값으로
 * 요청을 거르지 않는다. 권한 집합은 열거로 닫혀 있지 않다(MVP 값 `view`·`change`·`export`·`account`) — 모르는 값은 무시한다.
 */
import { getJson, query, sendJson, type RequestOptions } from './http.js';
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

// ---------------------------------------------------------------- 로그인·내 비밀번호 (J34)

export type LoginRequest = Schemas['LoginRequest'];
export type PasswordChangeRequest = Schemas['PasswordChangeRequest'];
export type SecuritySettings = Schemas['SecuritySettings'];
export type User = Schemas['User'];
export type UserDetail = Schemas['UserDetail'];
export type UserListResponse = Schemas['UserListResponse'];
export type UserCreateRequest = Schemas['UserCreateRequest'];
export type UserPatchRequest = Schemas['UserPatchRequest'];
export type UserWithTemporaryPassword = Schemas['UserWithTemporaryPassword'];
export type ManagedAccountKind = Schemas['ManagedAccountKind'];
export type SessionSummary = Schemas['SessionSummary'];
export type KioskSessionIssued = Schemas['KioskSessionIssued'];

/**
 * 로그인. 성공하면 server가 세션 쿠키를 주고 `SessionInfo`를 돌려준다.
 * 틀리면 `401 platform.iam.invalid-credentials`, 잠겼으면(비밀번호가 맞을 때만) `403 platform.iam.account-locked`, 시도 과다 `429`.
 */
export function login(body: LoginRequest, options?: RequestOptions): Promise<SessionInfo> {
  return sendJson('POST', '/api/v1/session', body, options);
}

/** 로그아웃. 이 세션만 지운다. */
export function logout(options?: RequestOptions): Promise<void> {
  return sendJson('DELETE', '/api/v1/session', undefined, options);
}

/**
 * 내 비밀번호 바꾸기. 정책 위반은 `422 platform.iam.password-policy`(`errors[].reason`), 현재 비밀번호가 틀리면
 * `422 platform.iam.current-password-mismatch`다. 바꾸면 내 다른 세션이 모두 끊기고 이 요청에 새 세션이 온다.
 */
export function changeMyPassword(body: PasswordChangeRequest, options?: RequestOptions): Promise<SessionInfo> {
  return sendJson('PUT', '/api/v1/session/password', body, options);
}

// ---------------------------------------------------------------- 계정 관리 (최상위 관리자)

const userPath = (userId: string, rest = ''): string => `/api/v1/users/${encodeURIComponent(userId)}${rest}`;

export function listUsers(params: { readonly includeDisabled?: boolean; readonly limit?: number } = {}, options?: RequestOptions): Promise<UserListResponse> {
  return getJson(`/api/v1/users${query({ include_disabled: params.includeDisabled === true ? 'true' : undefined, limit: params.limit })}`, options);
}

/** 계정 추가. **임시 비밀번호는 이 응답에만 있다**(AC-R7) — 부르는 쪽이 화면 상태에만 두고 저장하지 않는다. */
export function createUser(body: UserCreateRequest, options?: RequestOptions): Promise<UserWithTemporaryPassword> {
  return sendJson('POST', '/api/v1/users', body, options);
}

export function getUser(userId: string, options?: RequestOptions): Promise<UserDetail> {
  return getJson(userPath(userId), options);
}

/** 이름·메일·종류·상태 바꾸기(JSON Merge Patch). 삭제는 `state: 'disabled'`다(AC-R9). */
export function updateUser(userId: string, body: UserPatchRequest, options?: RequestOptions): Promise<User> {
  return sendJson('PATCH', userPath(userId), body, { ...options, contentType: 'application/merge-patch+json' });
}

/** 임시 비밀번호 재발급(한 번만 보인다). 그 계정의 세션은 모두 끊기고 잠금도 풀린다. */
export function resetUserPassword(userId: string, options?: RequestOptions): Promise<UserWithTemporaryPassword> {
  return sendJson('POST', userPath(userId, '/password-reset'), undefined, options);
}

export function unlockUser(userId: string, options?: RequestOptions): Promise<User> {
  return sendJson('POST', userPath(userId, '/unlock'), undefined, options);
}

export function revokeUserSessions(userId: string, options?: RequestOptions): Promise<void> {
  return sendJson('DELETE', userPath(userId, '/sessions'), undefined, options);
}

/** 벽걸이 세션 발급(읽기 관리자만). 1회용 코드는 이 응답에만 있다. */
export function issueKioskSession(userId: string, body: Schemas['KioskSessionRequest'] = {}, options?: RequestOptions): Promise<KioskSessionIssued> {
  return sendJson('POST', userPath(userId, '/kiosk-sessions'), body, options);
}

// ---------------------------------------------------------------- 보안 정책 (최상위 관리자)

export function getSecuritySettings(options?: RequestOptions): Promise<SecuritySettings> {
  return getJson('/api/v1/settings/security', options);
}

/** 보안 정책 전체 바꾸기. 감사를 남기지 못하면 바꾸지 않고 `503`이다(AC-N10). */
export function updateSecuritySettings(body: SecuritySettings, options?: RequestOptions): Promise<SecuritySettings> {
  return sendJson('PUT', '/api/v1/settings/security', body, options);
}

/** 계정 관리·보안 정책을 볼 수 있는가(굵은 권한 `account` — 최상위 관리자). */
export function canManageAccounts(session: Pick<SessionInfo, 'permissions'>): boolean {
  return session.permissions.includes('account');
}
