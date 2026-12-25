/**
 * 계정·세션·보안 정책 목 (spec/openapi/access.yaml, S28). J31(내 세션) → J34(로그인·계정 관리·보안 정책).
 *
 * - 세션 상황(`MOCK_SESSION`): `superadmin`(기본 — 최상위 관리자로 늘 로그인, 개발 중 모든 화면을 입력 없이 본다 — lead 결정 2026-12-25), `admin`(일반 관리자),
 *   `readonly`(읽기 관리자), `first`(최상위 관리자의 첫 로그인 — 비밀번호를 바꾸기 전엔 다른 화면이 없다), `none`(세션 없음 → 로그인 화면).
 * - 목은 세션이 **하나**다(쿠키를 보지 않는다). 로그인하면 그 계정이 지금 세션이 되고, 로그아웃하면 `none`이 된다.
 * - **비밀번호를 검사하지 않는다.** 저장소에 비밀번호(가짜라도)를 두지 않기 위해서다(AGENTS.md §8) — 빈 값만 거절한다.
 *   ID가 없거나 비활성이면 `401 platform.iam.invalid-credentials`, 잠긴 계정은 `403 platform.iam.account-locked`(명세 순서 그대로).
 * - 임시 비밀번호·벽걸이 코드는 응답 때 무작위로 만들고 **저장하지 않는다**(AC-R7 "한 번만").
 * - 바꾸는 요청은 감사(audit.ts)에 전후를 남긴다. 비밀번호 칸은 `masked_fields`로만 남는다.
 * - 값은 전부 가짜다(사설·문서용 대역, example.com).
 */
import { randomBytes } from 'node:crypto';
import type { AccessComponents } from '@web/api-client';
import { HttpProblem, badRequest, notFound } from './problems.ts';

type S = AccessComponents['schemas'];
type User = S['User'];
type SessionInfo = S['SessionInfo'];
type SessionSummary = S['SessionSummary'];
type SecuritySettings = S['SecuritySettings'];
type AccountKind = S['AccountKind'];

export type SessionMode = 'admin' | 'superadmin' | 'readonly' | 'first' | 'none';
export const SESSION_MODES: readonly SessionMode[] = ['admin', 'superadmin', 'readonly', 'first', 'none'];

/** 감사를 남기는 쪽(audit.ts). 순환 의존을 피하려고 함수 모양만 받는다. */
export type AuditSink = (entry: {
  readonly action: string;
  readonly actorId: string | null;
  readonly target: { readonly resource_type: string; readonly resource_id: string; readonly name: string };
  readonly before?: Record<string, unknown> | null;
  readonly after?: Record<string, unknown> | null;
  readonly masked?: readonly string[];
  readonly outcome?: 'success' | 'failure' | 'denied';
  readonly reason?: string | null;
}) => void;

/** 지금 세션의 계정(알람 목이 처리한 사람으로 쓴다). */
export interface CurrentUser {
  readonly id: string;
  readonly login_id: string;
  readonly display_name: string;
  readonly kind: AccountKind;
}

export const PERMISSIONS: Readonly<Record<AccountKind, readonly string[]>> = {
  superadmin: ['view', 'change', 'export', 'account'],
  admin: ['view', 'change', 'export'],
  readonly: ['view'],
};

/** 명세 기본값(access.yaml SecuritySettings). */
export const DEFAULT_SECURITY: SecuritySettings = {
  password: { min_length: 10, min_char_classes: 2, history: 2, max_age_days: 90 },
  lockout: { threshold: 5, duration_minutes: 10 },
  session: { idle_minutes: 30, max_hours: 12 },
  audit: { retention_days: 365 },
};

const RANGES: readonly { readonly pointer: string; readonly get: (s: SecuritySettings) => number | null; readonly min: number; readonly max: number; readonly nullable?: boolean }[] = [
  { pointer: '/password/min_length', get: (s) => s.password.min_length, min: 8, max: 64 },
  { pointer: '/password/min_char_classes', get: (s) => s.password.min_char_classes, min: 1, max: 4 },
  { pointer: '/password/history', get: (s) => s.password.history, min: 0, max: 10 },
  { pointer: '/password/max_age_days', get: (s) => s.password.max_age_days, min: 1, max: 365, nullable: true },
  { pointer: '/lockout/threshold', get: (s) => s.lockout.threshold, min: 3, max: 10 },
  { pointer: '/lockout/duration_minutes', get: (s) => s.lockout.duration_minutes, min: 1, max: 10_080, nullable: true },
  { pointer: '/session/idle_minutes', get: (s) => s.session.idle_minutes, min: 10, max: 120 },
  { pointer: '/session/max_hours', get: (s) => s.session.max_hours, min: 1, max: 24 },
  { pointer: '/audit/retention_days', get: (s) => s.audit.retention_days, min: 183, max: 3650 },
];

const LOGIN_ID = /^[A-Za-z0-9._-]{3,64}$/;
const iso = (ms: number): string => new Date(ms).toISOString();
const MIN = 60_000;

interface UserRecord {
  user: User;
  sessions: SessionSummary[];
}

/** 1회용 값(임시 비밀번호·벽걸이 코드). 응답에만 싣고 저장하지 않는다. */
function otp(): string {
  return randomBytes(12).toString('base64url');
}

/** 비밀번호 정책 위반 이유(access.md §4.3.2). 화면의 안내와 같은 규칙이다 — 막는 것은 여기(server)다. */
export function passwordProblems(candidate: string, loginId: string, policy: SecuritySettings['password']): readonly string[] {
  const problems: string[] = [];
  if (candidate.length < policy.min_length) problems.push(`${policy.min_length}자 이상`);
  if (candidate.length > 128) problems.push('128자 이하');
  const classes = [/[a-z]/, /[A-Z]/, /[0-9]/, /[^A-Za-z0-9]/].filter((re) => re.test(candidate)).length;
  if (classes < policy.min_char_classes) problems.push(`문자 종류 ${policy.min_char_classes}가지 이상`);
  if (loginId.length > 0 && candidate.toLowerCase().includes(loginId.toLowerCase())) problems.push('로그인 ID를 넣지 않는다');
  if (/(.)\1{3}/.test(candidate)) problems.push('같은 문자 4번 연속 금지');
  return problems;
}

export class AccessStore {
  private readonly users = new Map<string, UserRecord>();
  private current: { userId: string; mustChange: boolean } | null;
  private settings: SecuritySettings = structuredClone(DEFAULT_SECURITY);
  private settingsUpdatedAt: string | null = null;
  private nextUser = 106;
  private nextSession = 1;
  /** 감사를 남기지 못하는 상황(AC-N10 재현). 바꾸는 요청이 `503`이다. */
  auditDown = false;

  constructor(
    private readonly startMs: number,
    mode: SessionMode,
    private readonly audit: AuditSink = () => undefined,
  ) {
    const seed = (
      id: string,
      loginId: string,
      name: string,
      kind: AccountKind,
      extra: Partial<User> = {},
      sessions: number = 0,
    ): void => {
      const user: User = {
        id,
        login_id: loginId,
        display_name: name,
        email: kind === 'superadmin' ? null : `${loginId}@example.com`,
        kind,
        state: 'active',
        permissions: [...PERMISSIONS[kind]],
        must_change_password: false,
        locked: false,
        locked_until: null,
        failed_count: 0,
        last_login_at: iso(startMs - 40 * MIN),
        last_login_ip: '10.20.0.15',
        password_changed_at: iso(startMs - 20 * 86_400_000),
        created_at: iso(startMs - 60 * 86_400_000),
        updated_at: null,
        disabled_at: null,
        ...extra,
      };
      const list: SessionSummary[] = [];
      for (let at = 0; at < sessions; at += 1) list.push(this.newSession(startMs - (at + 1) * 25 * MIN, '10.20.0.' + String(15 + at), at === 0 ? 'Chrome 131 · Windows' : 'Edge 131 · Windows', false));
      this.users.set(id, { user, sessions: list });
    };
    seed('u-100', 'admin', 'admin', 'superadmin', {}, 1);
    seed('u-101', 'kim.sec', 'kim.sec', 'admin', {}, 2);
    seed('u-102', 'lee.soc', 'lee.soc', 'admin', { locked: true, failed_count: 5, locked_until: iso(startMs + 7 * MIN), last_login_at: iso(startMs - 3 * 86_400_000) });
    seed('u-103', 'view.soc', 'view.soc', 'readonly', {}, 1);
    seed('u-104', 'new.ops', 'new.ops', 'readonly', { must_change_password: true, last_login_at: null, last_login_ip: null, password_changed_at: null, created_at: iso(startMs - 2 * 3_600_000) });
    seed('u-105', 'old.ops', 'old.ops', 'admin', { state: 'disabled', disabled_at: iso(startMs - 9 * 86_400_000), last_login_at: iso(startMs - 30 * 86_400_000) });
    const who: Record<SessionMode, { userId: string; mustChange: boolean } | null> = {
      admin: { userId: 'u-101', mustChange: false },
      superadmin: { userId: 'u-100', mustChange: false },
      readonly: { userId: 'u-103', mustChange: false },
      first: { userId: 'u-100', mustChange: true },
      none: null,
    };
    this.current = who[mode];
  }

  private newSession(createdMs: number, ip: string, agent: string, kiosk: boolean): SessionSummary {
    return {
      id: `s-${this.nextSession++}`,
      created_at: iso(createdMs),
      last_seen_at: iso(Math.max(createdMs, this.startMs - 2 * MIN)),
      expires_at: iso(createdMs + (kiosk ? 7 * 24 : 12) * 3_600_000),
      source_ip: ip,
      user_agent: agent,
      kiosk,
    };
  }

  // ---------------------------------------------------------------- 세션

  /** 지금 세션의 계정. 없으면 `null`. */
  currentUser(): CurrentUser | null {
    if (this.current === null) return null;
    const record = this.users.get(this.current.userId);
    if (record === undefined) return null;
    return { id: record.user.id, login_id: record.user.login_id, display_name: record.user.display_name, kind: record.user.kind };
  }

  /** 로그인 세션이 있어야 하는 경로. 없으면 `401`. */
  requireSession(): CurrentUser {
    const me = this.currentUser();
    if (me === null) throw new HttpProblem(401, 'urn:problem:common.unauthorized', '인증이 필요하다', '로그인 세션이 없다.');
    return me;
  }

  /**
   * 굵은 권한 판정(access.md §4.5.3). 비밀번호를 바꿔야 하면 변경·내 정보·로그아웃 말고는 `403 common.password-change-required`.
   */
  require(permission: 'view' | 'change' | 'export' | 'account', what: string): CurrentUser {
    const me = this.requireSession();
    if (this.current?.mustChange === true) {
      throw new HttpProblem(403, 'urn:problem:common.password-change-required', '비밀번호를 먼저 바꿔야 한다', '비밀번호를 바꾸기 전에는 다른 요청을 할 수 없다(AC-R3).');
    }
    if (!PERMISSIONS[me.kind].includes(permission)) {
      throw new HttpProblem(403, 'urn:problem:common.forbidden', '권한이 없다', `${what}은(는) ${permission === 'account' ? '최상위 관리자' : '일반 관리자 이상'}만 한다.`);
    }
    return me;
  }

  session(nowMs: number): SessionInfo {
    const me = this.requireSession();
    const record = this.users.get(me.id) as UserRecord;
    return {
      user: { id: me.id, login_id: me.login_id, display_name: me.display_name, email: record.user.email ?? null, kind: me.kind },
      permissions: [...PERMISSIONS[me.kind]],
      must_change_password: Boolean(this.current?.mustChange),
      password_expires_at: null,
      kiosk: false,
      expires_at: iso(nowMs + this.settings.session.max_hours * 3_600_000),
      idle_timeout_seconds: this.settings.session.idle_minutes * 60,
    };
  }

  login(body: unknown, nowMs: number): SessionInfo {
    const record = asObject(body);
    if (typeof record['kiosk_code'] === 'string') {
      throw new HttpProblem(401, 'urn:problem:platform.iam.invalid-credentials', 'ID 또는 비밀번호가 틀렸다', '벽걸이 코드가 없거나 만료됐다.');
    }
    const loginId = record['login_id'];
    const secret = record['password'];
    if (typeof loginId !== 'string' || loginId.length === 0 || loginId.length > 64) throw badRequest('login_id는 1~64자다.', [{ pointer: '/login_id', reason: '1~64자' }]);
    if (typeof secret !== 'string' || secret.length === 0 || secret.length > 128) throw badRequest('password는 1~128자다.', [{ pointer: '/password', reason: '1~128자' }]);
    const found = [...this.users.values()].find((candidate) => candidate.user.login_id === loginId.toLowerCase());
    if (found === undefined || found.user.state === 'disabled') {
      throw new HttpProblem(401, 'urn:problem:platform.iam.invalid-credentials', 'ID 또는 비밀번호가 틀렸다');
    }
    if (found.user.locked && (found.user.locked_until === null || Date.parse(found.user.locked_until ?? '') > nowMs)) {
      const until = found.user.locked_until == null ? '최상위 관리자 해제' : found.user.locked_until;
      throw new HttpProblem(403, 'urn:problem:platform.iam.account-locked', '계정이 잠겼다', `풀리는 시각: ${until}`);
    }
    found.user = { ...found.user, last_login_at: iso(nowMs), last_login_ip: '10.20.0.15', failed_count: 0 };
    found.sessions.unshift(this.newSession(nowMs, '10.20.0.15', 'Chrome 131 · Windows', false));
    this.current = { userId: found.user.id, mustChange: found.user.must_change_password };
    return this.session(nowMs);
  }

  logout(): void {
    this.requireSession();
    this.current = null;
  }

  changePassword(body: unknown, nowMs: number): SessionInfo {
    const me = this.requireSession();
    const record = asObject(body);
    const now = record['current_password'];
    const next = record['new_password'];
    if (typeof now !== 'string' || typeof next !== 'string') throw badRequest('current_password·new_password가 필요하다.');
    if (now.length === 0) {
      throw new HttpProblem(422, 'urn:problem:platform.iam.current-password-mismatch', '현재 비밀번호가 맞지 않다');
    }
    const problems = [...passwordProblems(next, me.login_id, this.settings.password)];
    if (next === now) problems.push(`직전 ${this.settings.password.history}개 재사용 금지`);
    if (problems.length > 0) {
      throw new HttpProblem(422, 'urn:problem:platform.iam.password-policy', '비밀번호 정책에 맞지 않다', problems.join(' · '), problems.map((reason) => ({ pointer: '/new_password', reason })));
    }
    this.assertAudit();
    const found = this.users.get(me.id) as UserRecord;
    found.user = { ...found.user, must_change_password: false, password_changed_at: iso(nowMs), updated_at: iso(nowMs) };
    found.sessions = [this.newSession(nowMs, '10.20.0.15', 'Chrome 131 · Windows', false)];
    this.current = { userId: me.id, mustChange: false };
    this.audit({ action: 'platform:user:password', actorId: me.id, target: target(found.user), before: null, after: null, masked: ['password'] });
    return this.session(nowMs);
  }

  // ---------------------------------------------------------------- 계정 관리 (최상위 관리자)

  list(params: URLSearchParams): S['UserListResponse'] {
    this.require('account', '계정 목록');
    const includeDisabled = params.get('include_disabled') === 'true';
    const users = [...this.users.values()]
      .map((record) => this.view(record))
      .filter((user) => includeDisabled || user.state === 'active')
      .sort((a, b) => a.login_id.localeCompare(b.login_id));
    return { users, page: { has_more: false, next_cursor: null } };
  }

  detail(userId: string): S['UserDetail'] {
    this.require('account', '계정 상세');
    const record = this.find(userId);
    return { user: this.view(record), sessions: record.sessions.map((session) => ({ ...session })) };
  }

  create(body: unknown, nowMs: number): S['UserWithTemporaryPassword'] {
    const me = this.require('account', '계정 추가');
    const record = asObject(body);
    const loginId = record['login_id'];
    const name = record['display_name'];
    const kind = record['kind'];
    const email = record['email'];
    const items: { pointer: string; reason: string }[] = [];
    if (typeof loginId !== 'string' || !LOGIN_ID.test(loginId)) items.push({ pointer: '/login_id', reason: '3~64자 영문·숫자·. _ -' });
    if (typeof name !== 'string' || name.length === 0 || name.length > 128) items.push({ pointer: '/display_name', reason: '1~128자' });
    if (kind !== 'admin' && kind !== 'readonly') items.push({ pointer: '/kind', reason: 'admin 또는 readonly' });
    if (email !== undefined && email !== null && (typeof email !== 'string' || !/^[^\s@]+@[^\s@]+$/.test(email) || email.length > 254)) {
      items.push({ pointer: '/email', reason: '메일 주소 모양' });
    }
    if (items.length > 0) throw badRequest('계정 칸이 명세와 다르다.', items);
    const normalized = (loginId as string).toLowerCase();
    if ([...this.users.values()].some((candidate) => candidate.user.login_id === normalized)) {
      throw new HttpProblem(409, 'urn:problem:platform.iam.login-id-taken', '이미 쓴 로그인 ID다', '비활성 계정의 ID도 다시 쓰지 않는다(AC-R9).');
    }
    this.assertAudit();
    const id = `u-${this.nextUser++}`;
    const user: User = {
      id,
      login_id: normalized,
      display_name: name as string,
      email: typeof email === 'string' ? email : null,
      kind: kind as 'admin' | 'readonly',
      state: 'active',
      permissions: [...PERMISSIONS[kind as 'admin' | 'readonly']],
      must_change_password: true,
      locked: false,
      locked_until: null,
      failed_count: 0,
      last_login_at: null,
      last_login_ip: null,
      password_changed_at: null,
      created_at: iso(nowMs),
      updated_at: null,
      disabled_at: null,
    };
    this.users.set(id, { user, sessions: [] });
    this.audit({ action: 'platform:user:manage', actorId: me.id, target: target(user), before: null, after: auditView(user), masked: ['password'] });
    return { user: { ...user }, temporary_password: otp() };
  }

  patch(userId: string, body: unknown, nowMs: number): User {
    const me = this.require('account', '계정 바꾸기');
    const record = this.find(userId);
    const patch = asObject(body);
    if (record.user.kind === 'superadmin' && ('kind' in patch || 'state' in patch)) {
      throw new HttpProblem(409, 'urn:problem:platform.iam.superadmin-immutable', '최상위 관리자는 바꿀 수 없다', '종류·상태는 바꾸지 않는다 — 하나뿐이다(AC-R10).');
    }
    const next: User = { ...record.user };
    if ('display_name' in patch) {
      if (typeof patch['display_name'] !== 'string' || patch['display_name'].length === 0 || patch['display_name'].length > 128) throw badRequest('display_name은 1~128자다.');
      next.display_name = patch['display_name'];
    }
    if ('email' in patch) next.email = typeof patch['email'] === 'string' ? patch['email'] : null;
    if ('kind' in patch) {
      if (patch['kind'] !== 'admin' && patch['kind'] !== 'readonly') throw badRequest('kind는 admin 또는 readonly다.');
      next.kind = patch['kind'];
      next.permissions = [...PERMISSIONS[patch['kind']]];
    }
    if ('state' in patch) {
      if (patch['state'] !== 'active' && patch['state'] !== 'disabled') throw badRequest('state는 active 또는 disabled다.');
      next.state = patch['state'];
      next.disabled_at = patch['state'] === 'disabled' ? iso(nowMs) : null;
    }
    this.assertAudit();
    const before = auditView(record.user);
    next.updated_at = iso(nowMs);
    // 종류·상태를 바꾸면 세션을 모두 끊는다(AC-R6).
    if (next.kind !== record.user.kind || next.state !== record.user.state) record.sessions = [];
    record.user = next;
    this.audit({ action: 'platform:user:manage', actorId: me.id, target: target(next), before, after: auditView(next) });
    return this.view(record);
  }

  resetPassword(userId: string, nowMs: number): S['UserWithTemporaryPassword'] {
    const me = this.require('account', '임시 비밀번호 재발급');
    const record = this.find(userId);
    if (record.user.kind === 'superadmin') {
      throw new HttpProblem(409, 'urn:problem:platform.iam.superadmin-immutable', '최상위 관리자는 여기서 재설정하지 않는다', '내 비밀번호 바꾸기 또는 root 복구 명령을 쓴다(AC-R13).');
    }
    if (record.user.state === 'disabled') throw new HttpProblem(409, 'urn:problem:common.conflict', '비활성 계정이다');
    this.assertAudit();
    record.user = { ...record.user, must_change_password: true, locked: false, locked_until: null, failed_count: 0, updated_at: iso(nowMs) };
    record.sessions = [];
    this.audit({ action: 'platform:user:manage', actorId: me.id, target: target(record.user), before: null, after: { must_change_password: true }, masked: ['password'] });
    return { user: this.view(record), temporary_password: otp() };
  }

  unlock(userId: string, nowMs: number): User {
    const me = this.require('account', '잠금 해제');
    const record = this.find(userId);
    if (!record.user.locked && record.user.failed_count === 0) return this.view(record);
    this.assertAudit();
    const before = { locked: record.user.locked, failed_count: record.user.failed_count };
    record.user = { ...record.user, locked: false, locked_until: null, failed_count: 0, updated_at: iso(nowMs) };
    this.audit({ action: 'platform:user:manage', actorId: me.id, target: target(record.user), before, after: { locked: false, failed_count: 0 } });
    return this.view(record);
  }

  revokeSessions(userId: string): void {
    const me = this.require('account', '세션 끊기');
    const record = this.find(userId);
    this.assertAudit();
    const count = record.sessions.length;
    record.sessions = [];
    this.audit({ action: 'platform:user:manage', actorId: me.id, target: target(record.user), before: { sessions: count }, after: { sessions: 0 } });
    if (userId === me.id) this.current = null;
  }

  issueKiosk(userId: string, body: unknown, nowMs: number): S['KioskSessionIssued'] {
    const me = this.require('account', '벽걸이 세션 발급');
    const record = this.find(userId);
    if (record.user.state === 'disabled') throw new HttpProblem(409, 'urn:problem:common.conflict', '비활성 계정이다');
    if (record.user.kind !== 'readonly') {
      throw new HttpProblem(422, 'urn:problem:platform.iam.kiosk-target', '벽걸이 세션은 읽기 관리자만', '설정·내보내기가 없는 계정만 화면을 켜 둔다(AC-D8).');
    }
    const hoursRaw = body === undefined ? undefined : asObject(body)['valid_hours'];
    const hours = typeof hoursRaw === 'number' && Number.isInteger(hoursRaw) && hoursRaw >= 1 && hoursRaw <= 168 ? hoursRaw : 168;
    this.assertAudit();
    record.sessions.unshift(this.newSession(nowMs, '—', '벽걸이(발급 대기)', true));
    this.audit({ action: 'platform:user:manage', actorId: me.id, target: target(record.user), before: null, after: { kiosk_session_hours: hours }, masked: ['kiosk_code'] });
    return { kiosk_code: otp(), code_expires_at: iso(nowMs + 10 * MIN), session_expires_at: iso(nowMs + hours * 3_600_000) };
  }

  // ---------------------------------------------------------------- 보안 정책

  getSettings(): SecuritySettings {
    this.require('account', '보안 정책');
    return { ...structuredClone(this.settings), updated_at: this.settingsUpdatedAt };
  }

  putSettings(body: unknown, nowMs: number): SecuritySettings {
    const me = this.require('account', '보안 정책 바꾸기');
    const next = readSettings(body);
    this.assertAudit();
    const before = structuredClone(this.settings) as unknown as Record<string, unknown>;
    this.settings = next;
    this.settingsUpdatedAt = iso(nowMs);
    this.audit({ action: 'platform:security:write', actorId: me.id, target: { resource_type: 'security', resource_id: 'settings', name: '보안 정책' }, before, after: structuredClone(next) as unknown as Record<string, unknown> });
    return this.getSettings();
  }

  /** 감사가 남지 않으면 바꾸지 않는다(AC-N10). */
  assertAudit(): void {
    if (this.auditDown) {
      throw new HttpProblem(503, 'urn:problem:common.service-unavailable', '저장하지 않았다', '감사 기록을 남길 수 없다(AC-N10). 입력은 그대로 두고 다시 저장한다.');
    }
  }

  /** 감사 목록의 사람 이름(주체 id → 이름). */
  nameOf(userId: string): string | null {
    return this.users.get(userId)?.user.display_name ?? null;
  }

  private find(userId: string): UserRecord {
    const record = this.users.get(userId);
    if (record === undefined) throw notFound(`계정 "${userId.slice(0, 64)}"이 없다.`);
    return record;
  }

  private view(record: UserRecord): User {
    return { ...record.user, permissions: [...record.user.permissions] };
  }
}

function target(user: User): { resource_type: string; resource_id: string; name: string } {
  return { resource_type: 'user', resource_id: user.id, name: user.login_id };
}

function auditView(user: User): Record<string, unknown> {
  return { login_id: user.login_id, display_name: user.display_name, email: user.email ?? null, kind: user.kind, state: user.state };
}

function asObject(body: unknown): Record<string, unknown> {
  if (typeof body !== 'object' || body === null || Array.isArray(body)) throw badRequest('본문은 JSON 객체다.');
  return body as Record<string, unknown>;
}

/** 보안 정책 본문을 읽고 범위를 본다(access.yaml 범위). 어기면 `400`과 칸 위치. */
function readSettings(body: unknown): SecuritySettings {
  const record = asObject(body);
  const group = (name: string): Record<string, unknown> => asObject(record[name]);
  const settings = {
    password: group('password'),
    lockout: group('lockout'),
    session: group('session'),
    audit: group('audit'),
  } as unknown as SecuritySettings;
  const items: { pointer: string; reason: string }[] = [];
  for (const range of RANGES) {
    const value = range.get(settings);
    if (value === null && range.nullable === true) continue;
    if (typeof value !== 'number' || !Number.isInteger(value) || value < range.min || value > range.max) {
      items.push({ pointer: range.pointer, reason: `${range.min}~${range.max}` });
    }
  }
  if (items.length > 0) throw badRequest('보안 정책 값이 범위를 벗어났다.', items);
  return {
    password: {
      min_length: settings.password.min_length,
      min_char_classes: settings.password.min_char_classes,
      history: settings.password.history,
      max_age_days: settings.password.max_age_days,
    },
    lockout: { threshold: settings.lockout.threshold, duration_minutes: settings.lockout.duration_minutes },
    session: { idle_minutes: settings.session.idle_minutes, max_hours: settings.session.max_hours },
    audit: { retention_days: settings.audit.retention_days },
  };
}
