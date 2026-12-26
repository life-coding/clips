/**
 * 로그인·계정·보안 정책·감사 화면의 규칙(J34, docs/ui/access-forwarding.md 확정 v1). 순수 함수만 둔다 — 테스트 `j34-access.test.tsx`.
 *
 * 화면의 검사(비밀번호 정책 ✓/✕, 로그인 ID 모양, 정책 범위)는 **안내**다. 막는 것은 server다(AC-R2·R3, docs/coding-rules.md §3.3).
 */
import { ApiError, type AccountKind, type AuditEvent, type SecuritySettings, type SessionInfo } from '@web/api-client';

// ---------------------------------------------------------------- 개발 우회 (사용자 요청 2026-12-23)

export interface AuthEnv {
  readonly DEV?: boolean;
  /** 개발 빌드에서만 읽는다: `1`·`true`면 켠다, `0`·`false`면 끈다, 비우면 켠다. 출시 빌드는 이 값과 상관없이 끈다. */
  readonly VITE_AUTH_BYPASS?: string;
}

/**
 * 개발 우회가 켜졌나. 켜져 있으면 세션 API가 없거나 답하지 않을 때(로그인이 없는 PoC server·목 없이 띄운 화면) 로그인 화면 없이 바로 들어간다.
 * server가 `401`로 "로그인이 필요하다"고 분명히 답하면(목 `MOCK_SESSION=none`, 개발 우회를 끈 server) 우회와 상관없이 로그인 화면이다 —
 * 그래야 로그인 흐름을 개발 중에도 볼 수 있다. 목 기본(`MOCK_SESSION=superadmin`)·server 개발 우회(`platform.iam.development_bypass`)는 세션을
 * 돌려주므로 그대로 들어간다. 제품 빌드의 기본은 꺼짐이다.
 */
export function resolveAuthBypass(env: AuthEnv): boolean {
  // 출시 빌드에서는 늘 끈다 — `.env.local`에 켠 값이 남은 채 빌드해도 server가 잠깐 답하지 않을 때 로그인 없이 들어가지 않게.
  if (env.DEV !== true) return false;
  const raw = env.VITE_AUTH_BYPASS?.trim().toLowerCase() ?? '';
  if (raw === '1' || raw === 'true') return true;
  if (raw === '0' || raw === 'false') return false;
  return true;
}

/** 이 번들의 설정(Vite가 빌드 때 채운다 — tools.ts와 같은 이유로 글자 그대로 읽는다). */
export function bundleAuthEnv(): AuthEnv {
  return (import.meta as ImportMeta & { env?: AuthEnv }).env ?? {};
}

/** 세션 API가 없을 때 개발 우회가 쓰는 세션. 권한은 다 연다 — 막는 것은 어차피 server다. */
export function bypassSession(nowMs: number): SessionInfo {
  return {
    user: { id: 'dev-bypass', login_id: 'dev', display_name: '개발 우회', email: null, kind: 'superadmin' },
    permissions: ['view', 'change', 'export', 'account'],
    must_change_password: false,
    password_expires_at: null,
    kiosk: false,
    expires_at: new Date(nowMs + 12 * 3_600_000).toISOString(),
    idle_timeout_seconds: null,
  };
}

/** 세션을 읽은 결과로 어느 문을 여나. */
export type GateDecision = 'main' | 'password' | 'login' | 'bypass';

export function decideGate(result: { readonly session: SessionInfo } | { readonly error: unknown }, bypass: boolean): GateDecision {
  if ('session' in result) return result.session.must_change_password ? 'password' : 'main';
  if (result.error instanceof ApiError && result.error.status === 401) return 'login';
  return bypass ? 'bypass' : 'login';
}

// ---------------------------------------------------------------- 계정 종류

export const KIND_LABELS: Readonly<Record<AccountKind, string>> = {
  superadmin: '최상위 관리자',
  admin: '일반 관리자',
  readonly: '읽기 관리자',
};

/** 종류를 고르면 보이는 "할 수 있는 일" 한 줄(access.md §4.2). */
export const KIND_CAN: Readonly<Record<AccountKind, string>> = {
  superadmin: '다 한다 — 계정 관리·보안 정책·감사 보관 기간',
  admin: '계정 관리 말고 다 한다 — 설정 변경·내보내기·알람 처리',
  readonly: '원본 로그를 포함해 보기만 한다 — 내보내기·설정 변경·알람 처리 못 함',
};

export function has(session: Pick<SessionInfo, 'permissions'> | null, permission: 'view' | 'change' | 'export' | 'account'): boolean {
  return session !== null && session.permissions.includes(permission);
}

// ---------------------------------------------------------------- 비밀번호 정책 (안내)

export interface PolicyCheck {
  readonly id: string;
  readonly label: string;
  /** `null`이면 화면이 알 수 없다(직전 재사용 — 저장 때 server가 본다). */
  readonly ok: boolean | null;
}

/** 명세 기본 비밀번호 정책(access.yaml `PasswordPolicy`). 정책을 읽지 못하는 계정(최상위 관리자가 아님)의 안내에 쓴다. */
export const DEFAULT_PASSWORD_POLICY: SecuritySettings['password'] = { min_length: 10, min_char_classes: 2, history: 2, max_age_days: 90 };

/** 비밀번호 변경 화면의 정책 줄(AF ② — 입력하면서 ✓/✕). 정책을 못 읽었으면 명세 기본값으로 안내한다. */
export function passwordChecks(candidate: string, loginId: string, policy: SecuritySettings['password'] | null): readonly PolicyCheck[] {
  const p = policy ?? DEFAULT_PASSWORD_POLICY;
  const classes = [/[a-z]/, /[A-Z]/, /[0-9]/, /[^A-Za-z0-9]/].filter((re) => re.test(candidate)).length;
  const empty = candidate.length === 0;
  return [
    { id: 'length', label: `${p.min_length}자 이상`, ok: empty ? false : candidate.length >= p.min_length },
    { id: 'classes', label: `영문 대·소문자·숫자·특수 중 ${p.min_char_classes}종 이상`, ok: empty ? false : classes >= p.min_char_classes },
    { id: 'login-id', label: '로그인 ID를 넣지 않는다', ok: empty ? false : loginId.length === 0 || !candidate.toLowerCase().includes(loginId.toLowerCase()) },
    { id: 'repeat', label: '같은 문자 4번 연속 금지', ok: empty ? false : !/(.)\1{3}/.test(candidate) },
    { id: 'max', label: '128자 이하', ok: candidate.length <= 128 },
    { id: 'history', label: `직전 ${p.history}개 재사용 금지 (저장 때 확인)`, ok: null },
  ];
}

export function passwordAcceptable(checks: readonly PolicyCheck[]): boolean {
  return checks.every((check) => check.ok !== false);
}

// ---------------------------------------------------------------- 로그인 ID (계정 추가)

/** 로그인 ID 모양·중복 검사(access.yaml `LoginId`, AC-R9 — 비활성 ID도 다시 못 쓴다). 문제가 없으면 `null`. */
export function loginIdProblem(raw: string, taken: ReadonlySet<string>): string | null {
  const value = raw.trim();
  if (value.length === 0) return '로그인 ID를 넣는다';
  if (value.length < 3 || value.length > 64) return '3~64자';
  if (!/^[A-Za-z0-9._-]+$/.test(value)) return '영문·숫자·. _ - 만 쓴다';
  if (taken.has(value.toLowerCase())) return '이미 쓴 ID다 — 비활성 계정의 ID도 다시 쓰지 않는다';
  return null;
}

// ---------------------------------------------------------------- 로그인 오류 문구 (AC-N6)

/** 로그인 실패 문구. 없는 ID·틀린 비밀번호·비활성을 가르지 않는다 — server가 같은 응답을 준다. */
export function loginErrorText(error: unknown): { readonly tone: 'error' | 'locked'; readonly text: string } {
  if (error instanceof ApiError) {
    const type = error.problem?.type ?? '';
    if (error.status === 403 && type.endsWith('account-locked')) {
      const detail = error.problem?.detail ?? '';
      const at = /(\d{4}-\d{2}-\d{2}T[0-9:.]+Z)/.exec(detail)?.[1];
      const minutes = at === undefined ? null : Math.max(1, Math.ceil((Date.parse(at) - Date.now()) / 60_000));
      return {
        tone: 'locked',
        text: minutes === null ? '잠겨 있다 · 최상위 관리자가 풀어야 한다' : `잠겨 있다 · ${minutes}분 뒤 자동 해제 · 바로 풀려면 최상위 관리자에게`,
      };
    }
    if (error.status === 429) return { tone: 'error', text: '시도가 너무 많다 — 1분 뒤 다시 한다' };
    if (error.status === 401) return { tone: 'error', text: 'ID 또는 비밀번호가 틀렸다' };
  }
  return { tone: 'error', text: '로그인하지 못했다 — server에 닿지 않는다' };
}

// ---------------------------------------------------------------- 보안 정책

export interface PolicyField {
  readonly key: string;
  readonly group: 'password' | 'lockout' | 'session' | 'audit';
  readonly label: string;
  readonly unit: string;
  readonly min: number;
  readonly max: number;
  readonly def: number;
  /** `null`을 고를 수 있다(끔·무기한). 그 선택지의 이름. */
  readonly nullLabel?: string;
  readonly get: (s: SecuritySettings) => number | null;
  readonly set: (s: SecuritySettings, value: number | null) => SecuritySettings;
}

/** 정책 칸(access.yaml 범위·기본값 그대로). */
export const POLICY_FIELDS: readonly PolicyField[] = [
  { key: 'password.min_length', group: 'password', label: '최소 길이', unit: '자', min: 8, max: 64, def: 10, get: (s) => s.password.min_length, set: (s, v) => ({ ...s, password: { ...s.password, min_length: v ?? 10 } }) },
  { key: 'password.min_char_classes', group: 'password', label: '문자 종류', unit: '종 이상', min: 1, max: 4, def: 2, get: (s) => s.password.min_char_classes, set: (s, v) => ({ ...s, password: { ...s.password, min_char_classes: v ?? 2 } }) },
  { key: 'password.history', group: 'password', label: '직전 재사용 금지', unit: '개', min: 0, max: 10, def: 2, get: (s) => s.password.history, set: (s, v) => ({ ...s, password: { ...s.password, history: v ?? 2 } }) },
  { key: 'password.max_age_days', group: 'password', label: '변경 주기', unit: '일', min: 1, max: 365, def: 90, nullLabel: '끔', get: (s) => s.password.max_age_days, set: (s, v) => ({ ...s, password: { ...s.password, max_age_days: v } }) },
  { key: 'lockout.threshold', group: 'lockout', label: '연속 실패', unit: '번에 잠금', min: 3, max: 10, def: 5, get: (s) => s.lockout.threshold, set: (s, v) => ({ ...s, lockout: { ...s.lockout, threshold: v ?? 5 } }) },
  { key: 'lockout.duration_minutes', group: 'lockout', label: '잠금 시간', unit: '분', min: 1, max: 10_080, def: 10, nullLabel: '무기한', get: (s) => s.lockout.duration_minutes, set: (s, v) => ({ ...s, lockout: { ...s.lockout, duration_minutes: v } }) },
  { key: 'session.idle_minutes', group: 'session', label: '유휴 만료', unit: '분', min: 10, max: 120, def: 30, get: (s) => s.session.idle_minutes, set: (s, v) => ({ ...s, session: { ...s.session, idle_minutes: v ?? 30 } }) },
  { key: 'session.max_hours', group: 'session', label: '최대 세션', unit: '시간', min: 1, max: 24, def: 12, get: (s) => s.session.max_hours, set: (s, v) => ({ ...s, session: { ...s.session, max_hours: v ?? 12 } }) },
  { key: 'audit.retention_days', group: 'audit', label: '감사 보관', unit: '일', min: 183, max: 3650, def: 365, get: (s) => s.audit.retention_days, set: (s, v) => ({ ...s, audit: { ...s.audit, retention_days: v ?? 365 } }) },
];

/** 바꿀 수 없는 값(회색 고정, access.md §4.3). */
export const POLICY_FIXED: Readonly<Record<PolicyField['group'], readonly string[]>> = {
  password: ['최대 128자', '로그인 ID 포함 금지', '같은 문자 4번 연속 금지'],
  lockout: ['출발지 IP당 1분 20회'],
  session: ['계정당 동시 세션 5개', '벽걸이 세션 최대 7일'],
  audit: [],
};

/** 칸 값이 범위 안인가. `null`은 고를 수 있는 칸에서만 된다. */
export function policyValueOk(field: PolicyField, value: number | null): boolean {
  if (value === null) return field.nullLabel !== undefined;
  return Number.isInteger(value) && value >= field.min && value <= field.max;
}

export interface PolicyChange {
  readonly field: PolicyField;
  readonly before: number | null;
  readonly after: number | null;
}

export function policyChanges(saved: SecuritySettings, draft: SecuritySettings): readonly PolicyChange[] {
  return POLICY_FIELDS.filter((field) => field.get(saved) !== field.get(draft)).map((field) => ({ field, before: field.get(saved), after: field.get(draft) }));
}

export function policyValueText(field: PolicyField, value: number | null): string {
  return value === null ? (field.nullLabel ?? '—') : `${value.toLocaleString('ko-KR')}${field.unit.startsWith('번') || field.unit.startsWith('종') ? ' ' : ''}${field.unit}`;
}

// ---------------------------------------------------------------- 감사

/** 화면의 분류 9개 → 동작 목록(audit.yaml `actions`, access.md §4.4.5 — 로그인·내보내기는 AC-D18). */
export const AUDIT_CATEGORIES: readonly { readonly id: string; readonly label: string; readonly actions: readonly string[] }[] = [
  { id: 'ingest', label: '수신 설정', actions: ['ingest:*'] },
  { id: 'devices', label: '장비', actions: ['devices:*'] },
  { id: 'forwarding', label: '전송 규칙', actions: ['forwarding:*'] },
  { id: 'alert-rules', label: '알람 룰', actions: ['alerts:rule:*'] },
  { id: 'channels', label: '알림 채널', actions: ['alerts:channel:*'] },
  { id: 'accounts', label: '계정 관리', actions: ['platform:user:*'] },
  { id: 'system', label: '시스템 설정', actions: ['platform:security:*', 'platform:settings:*'] },
  { id: 'login', label: '로그인', actions: ['platform:session:*'] },
  { id: 'export', label: '내보내기', actions: ['logs:event:export'] },
];

function actionMatches(action: string, pattern: string): boolean {
  return pattern.endsWith('*') ? action.startsWith(pattern.slice(0, -1)) : action === pattern;
}

/** 동작이 어느 분류인가. 모르면 `null`. */
export function auditCategoryOf(action: string): (typeof AUDIT_CATEGORIES)[number] | null {
  return AUDIT_CATEGORIES.find((category) => category.actions.some((pattern) => actionMatches(action, pattern))) ?? null;
}

export function auditActions(categoryIds: ReadonlySet<string>): readonly string[] {
  return AUDIT_CATEGORIES.filter((category) => categoryIds.has(category.id)).flatMap((category) => category.actions);
}

export const OUTCOME_LABELS: Readonly<Record<AuditEvent['outcome'], string>> = { success: '성공', failure: '실패', denied: '거부' };

export interface DiffRow {
  readonly key: string;
  readonly before: string | null;
  readonly after: string | null;
  readonly changed: boolean;
  /** 가린 칸(값 없이 "가림"). */
  readonly masked: boolean;
}

function show(value: unknown): string | null {
  if (value === undefined || value === null) return null;
  return typeof value === 'string' ? value : JSON.stringify(value);
}

/** 변경 전후를 칸마다 한 줄로(바뀐 칸 표시, 가린 칸은 이름만). 한 단계 아래 객체는 `a.b`로 편다. */
export function auditDiff(change: AuditEvent['change']): readonly DiffRow[] {
  if (change === null || change === undefined) return [];
  const flat = (value: Record<string, unknown> | null | undefined): Map<string, unknown> => {
    const out = new Map<string, unknown>();
    for (const [key, inner] of Object.entries(value ?? {})) {
      if (typeof inner === 'object' && inner !== null && !Array.isArray(inner)) {
        for (const [sub, leaf] of Object.entries(inner as Record<string, unknown>)) out.set(`${key}.${sub}`, leaf);
      } else {
        out.set(key, inner);
      }
    }
    return out;
  };
  const before = flat(change.before);
  const after = flat(change.after);
  const keys = [...new Set([...before.keys(), ...after.keys()])];
  const rows: DiffRow[] = keys.map((key) => {
    const b = show(before.get(key));
    const a = show(after.get(key));
    return { key, before: b, after: a, changed: b !== a, masked: false };
  });
  for (const key of change.masked_fields ?? []) rows.push({ key, before: null, after: null, changed: true, masked: true });
  return rows;
}

/** 기본 기간: 최근 24시간(§1.5). */
export function lastHours(nowMs: number, hours: number): { readonly from: string; readonly to: string } {
  return { from: new Date(nowMs - hours * 3_600_000).toISOString(), to: new Date(nowMs + 60_000).toISOString() };
}
