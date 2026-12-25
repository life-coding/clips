/**
 * System › 알림(J41) 화면의 순수 로직: 라벨, 룰·채널·유지보수 창 초안 ↔ 요청 본문, 칸 검사, 실시간/주기 판정 미리 보기.
 *
 * 화면 코드는 여기 함수를 부르기만 한다 — 테스트가 네트워크·DOM 없이 규칙을 잡는다.
 * 뜻은 server가 정한다(종류 판정 AL-D22, 칸 거절 `422`). 여기 판정은 저장 전 안내용이고, 저장 뒤에는 응답 값을 그대로 보인다.
 */
import { ApiError } from '@web/api-client';
import type {
  AlertRule,
  AlertRuleDefaults,
  AlertRuleKind,
  AlertRuleSpec,
  AlertRuleOverride,
  AlertSeverity,
  AlertScopeType,
  ChannelTestResult,
  MaintenanceWindow,
  MaintenanceWindowSpec,
  NotificationChannel,
  NotificationChannelSpec,
} from '@web/api-client';
import { PATHS } from '@web/shell';
import { irToDsl } from '../content/drilldown.ts';
import { isValidFieldName, quoteDslValue } from '../search/query.ts';
import { SEVERITY_LABEL } from '../alerts/model.ts';

// ---------------------------------------------------------------- 경로

/** 화면 주소. 메뉴(nav.ts PATHS)와 같은 값이다. */
export const ALERTING_PATHS = { rules: PATHS.alertRules, channels: PATHS.alertChannels, maintenance: PATHS.alertMaintenance } as const;

/** 메일 채널 만들기 패널을 바로 여는 주소(J40 보고서 "메일 서버가 없다" 안내가 여기로 잇는다). */
export const NEW_EMAIL_CHANNEL_HREF = `#${PATHS.alertChannels}?new=email`;

// ---------------------------------------------------------------- 라벨

export const SEVERITIES: readonly AlertSeverity[] = ['informational', 'low', 'medium', 'high', 'critical', 'fatal'];
/** 사용자가 고르는 심각도(정보·치명은 기본 룰 눈금에만 쓰여 고르개를 짧게 둔다 — 값은 그대로 보낼 수 있다). */
export const PICKABLE_SEVERITIES: readonly AlertSeverity[] = ['low', 'medium', 'high', 'critical'];
export { SEVERITY_LABEL };

export const KIND_LABEL: Readonly<Record<AlertRuleKind, string>> = { realtime: '실시간', periodic: '주기', health: '장애' };

/** 종류 + 평가 간격 한 마디: "실시간(5초)", "주기(30초)", "장애". */
export function kindText(kind: AlertRuleKind, evaluateEvery: string | null | undefined): string {
  if (kind === 'realtime') return '실시간(5초)';
  if (kind === 'periodic') return `주기(${durationText(evaluateEvery ?? '30s') ?? '30초'})`;
  return '장애';
}

/** server `kind_reasons`(열린 값) → 사람 말. 모르는 값은 그대로 보인다. */
export const KIND_REASON_LABEL: Readonly<Record<string, string>> = {
  regex: '정규식이 있다',
  wildcard_form: '와일드카드가 "앞 고정 + 끝 *" 모양이 아니다',
  window_too_long: '창이 15분보다 길다',
  too_many_group_keys: '묶음 키가 2개보다 많다',
  aggregation: '집계 조건이다',
  unsupported_op: '실시간에서 쓰지 않는 연산이 있다',
};

export function kindReasonsText(reasons: readonly string[]): string {
  return reasons.map((reason) => KIND_REASON_LABEL[reason] ?? reason).join(' · ');
}

export const SCOPE_LABEL: Readonly<Record<AlertScopeType, string>> = {
  tenant: '전체',
  site: '사이트',
  device: '장비',
  listener: '리스너',
  process: '프로세스',
  log_type: '로그 유형',
  channel: '채널',
  report: '보고서',
};

export const STATUS_LABEL: Readonly<Record<AlertRule['status']['state'], string>> = {
  ok: '도는 중',
  key_limit_exceeded: '묶음 키 상한 넘음',
  not_loaded: '싣는 중',
  unavailable: '그 장비 없음',
  error: '싣지 못함',
  disabled: '꺼짐',
};

export const STATUS_TONE: Readonly<Record<AlertRule['status']['state'], 'good' | 'warning' | 'critical' | 'neutral'>> = {
  ok: 'good',
  key_limit_exceeded: 'warning',
  not_loaded: 'neutral',
  unavailable: 'neutral',
  error: 'critical',
  disabled: 'neutral',
};

export const TEST_CATEGORY_LABEL: Readonly<Record<string, string>> = {
  dns: '이름을 풀지 못했다 — 호스트 이름·DNS를 확인한다',
  connect_refused: '연결을 거절당했다 — 포트·방화벽을 확인한다',
  timeout: '3초 안에 답이 없었다 — 주소·경로를 확인한다',
  tls: '인증서 검증에 실패했다 — 받는 쪽 인증서를 확인한다',
  address_blocked: '루프백·링크 로컬 주소라 보내지 않는다',
  http_status: '받는 쪽이 2xx가 아닌 코드로 답했다',
  smtp_rejected: '메일 서버가 거절했다 — 보내는 주소·받는 사람을 확인한다',
  auth_failed: '인증에 실패했다 — 계정·비밀번호를 확인한다',
};

/** 시험 결과 한 줄. */
export function testText(result: ChannelTestResult): string {
  if (result.result === 'delivered') {
    return `보냄${result.status_code == null ? '' : ` · ${result.status_code}`}${result.latency_ms == null ? '' : ` · ${result.latency_ms} ms`}`;
  }
  const category = result.category == null ? null : (TEST_CATEGORY_LABEL[result.category] ?? result.category);
  return `실패 — ${category ?? result.message ?? '이유를 모른다'}${result.status_code == null ? '' : ` (${result.status_code})`}`;
}

// ---------------------------------------------------------------- 시간 칸

const DURATION = /^([1-9][0-9]{0,3})([smhd])$/;
const UNIT_TEXT: Readonly<Record<string, string>> = { s: '초', m: '분', h: '시간', d: '일' };

/** `5m` → "5분". 모양이 틀리면 `null`. */
export function durationText(value: string | null | undefined): string | null {
  const match = DURATION.exec(value ?? '');
  return match === null ? null : `${match[1]}${UNIT_TEXT[match[2] ?? ''] ?? ''}`;
}

export function durationMs(value: string | null | undefined): number | null {
  const match = DURATION.exec(value ?? '');
  if (match === null) return null;
  const n = Number(match[1]);
  return n * ({ s: 1_000, m: 60_000, h: 3_600_000, d: 86_400_000 }[match[2] as 's' | 'm' | 'h' | 'd']);
}

/** 창 고르개 값. realtime은 15분까지다(AL-D22) — 그보다 긴 값은 고르면 주기 룰이 된다. */
export const WINDOW_OPTIONS: readonly string[] = ['1m', '5m', '10m', '15m', '30m', '1h', '24h'];
export const SUPPRESS_OPTIONS: readonly string[] = ['5m', '15m', '30m', '1h', '4h', '24h'];

// ---------------------------------------------------------------- 조건 (DSL ↔ IR ↔ 조건 줄)

export type RowOp = 'eq' | 'ne' | 'in' | 'contains' | 'starts_with' | 'ends_with' | 'exists' | 'gte' | 'lte';

export const ROW_OPS: readonly { readonly value: RowOp; readonly label: string; readonly text: boolean }[] = [
  { value: 'eq', label: '=', text: false },
  { value: 'ne', label: '≠', text: false },
  { value: 'in', label: '다음 중 하나', text: false },
  { value: 'contains', label: '포함', text: true },
  { value: 'starts_with', label: '시작', text: true },
  { value: 'ends_with', label: '끝', text: true },
  { value: 'gte', label: '≥', text: false },
  { value: 'lte', label: '≤', text: false },
  { value: 'exists', label: '값 있음', text: false },
];

/** 조건 줄(빌더) 하나. 값은 글자 그대로 — DSL로 옮길 때 따옴표로 감싼다(값이 구조를 바꾸지 않게). `in`은 쉼표로 나눈다. */
export interface ConditionRow {
  readonly field: string;
  readonly op: RowOp;
  readonly value: string;
}

function literalText(value: unknown): string | null {
  if (typeof value !== 'object' || value === null) return null;
  const inner = (value as Record<string, unknown>)['value'];
  return typeof inner === 'string' || typeof inner === 'number' || typeof inner === 'boolean' ? String(inner) : null;
}

/** IR → 조건 줄. AND로 이은 단순 비교만 줄이 된다 — 아니면 `null`(DSL로만 고친다). */
export function irToRows(node: unknown): ConditionRow[] | null {
  if (node === null || node === undefined) return [];
  if (typeof node !== 'object') return null;
  const record = node as Record<string, unknown>;
  const parts = record['op'] === 'and' && Array.isArray(record['nodes']) ? (record['nodes'] as unknown[]) : [node];
  const rows: ConditionRow[] = [];
  for (const part of parts) {
    if (typeof part !== 'object' || part === null) return null;
    const p = part as Record<string, unknown>;
    const field = p['field'];
    const op = p['op'];
    if (typeof field !== 'string' || typeof op !== 'string') return null;
    if (op === 'exists') rows.push({ field, op, value: '' });
    else if (op === 'in' && Array.isArray(p['values'])) {
      const values = p['values'].map(literalText);
      if (values.some((value) => value === null || value.includes(','))) return null;
      rows.push({ field, op, value: values.join(', ') });
    } else if (op === 'contains' || op === 'starts_with' || op === 'ends_with') {
      if (typeof p['value'] !== 'string' || p['case_sensitive'] === true) return null;
      rows.push({ field, op, value: p['value'] });
    } else if (op === 'eq' || op === 'ne' || op === 'gte' || op === 'lte') {
      const value = literalText(p['value']);
      if (value === null) return null;
      rows.push({ field, op, value });
    } else return null;
  }
  return rows;
}

const ROW_DSL: Readonly<Record<RowOp, string>> = { eq: '=', ne: '!=', in: 'IN', contains: 'contains', starts_with: 'starts_with', ends_with: 'ends_with', exists: ':', gte: '>=', lte: '<=' };

/** 조건 줄 → DSL. 필드나 값이 빈 줄은 건너뛴다. 필드 이름이 규칙 밖이면 그 줄을 쓰지 않는다. */
export function rowsToDsl(rows: readonly ConditionRow[]): string {
  const parts: string[] = [];
  for (const row of rows) {
    const field = row.field.trim();
    if (!isValidFieldName(field)) continue;
    if (row.op === 'exists') {
      parts.push(`_exists_ : ${field}`);
      continue;
    }
    if (row.op === 'in') {
      const values = row.value.split(',').map((value) => value.trim()).filter((value) => value.length > 0);
      if (values.length > 0) parts.push(`${field} IN (${values.map(quoteDslValue).join(', ')})`);
      continue;
    }
    if (row.value.trim().length === 0) continue;
    parts.push(`${field} ${ROW_DSL[row.op]} ${quoteDslValue(row.value.trim())}`);
  }
  return parts.join(' AND ');
}

/**
 * 룰 조건의 상태. DSL → IR은 server가 한다(`POST /api/v1/query/parse`, FC1) — 검색과 같은 파서·필드 목록이라 화면이 문법을
 * 따로 읽지 않는다. `checking`은 server 답을 기다리는 중이다(저장을 막는다).
 */
export type ConditionCheck =
  | { readonly kind: 'empty' }
  | { readonly kind: 'checking' }
  | { readonly kind: 'ok'; readonly filter: Record<string, unknown> }
  | { readonly kind: 'error'; readonly message: string; readonly column: number | null };

/** parse 응답의 `filter` → 조건 상태. `null`이면 조건 없음. */
export function conditionOfParse(filter: Record<string, unknown> | null | undefined): ConditionCheck {
  return filter === null || filter === undefined ? { kind: 'empty' } : { kind: 'ok', filter };
}

/** parse 실패 → 조건 상태. 해석 오류(400)는 server 문장과 열을, 그 밖(닿지 않음·5xx)은 "확인할 수 없다"를 보인다. */
export function conditionOfError(cause: unknown): ConditionCheck {
  if (cause instanceof ApiError && cause.status === 400) {
    const item = cause.items[0];
    const message = item?.reason ?? cause.problem?.detail ?? cause.displayMessage;
    return { kind: 'error', message: message.slice(0, 256), column: item?.column ?? null };
  }
  return { kind: 'error', message: '조건을 확인할 수 없다 — server에 닿지 않는다. 잠시 뒤 다시 고쳐 본다', column: null };
}

// ---------------------------------------------------------------- 실시간/주기 판정 (AL-D22 — 안내용)

function reasonsOf(node: unknown, out: Set<string>, depth = 0): void {
  if (depth > 32 || typeof node !== 'object' || node === null) return;
  const record = node as Record<string, unknown>;
  const op = record['op'];
  if (op === 'and' || op === 'or') for (const child of Array.isArray(record['nodes']) ? record['nodes'] : []) reasonsOf(child, out, depth + 1);
  else if (op === 'not') reasonsOf(record['node'], out, depth + 1);
  else if (op === 'regex') out.add('regex');
  else if (op === 'wildcard' && !/^[^*?]+\*$/.test(typeof record['pattern'] === 'string' ? record['pattern'] : '')) out.add('wildcard_form');
}

/** 저장하면 될 종류(server 규칙을 따라 한 안내). */
export function estimateKind(filter: unknown, window: string, groupBy: readonly string[]): { kind: 'realtime' | 'periodic'; reasons: string[] } {
  const reasons = new Set<string>();
  reasonsOf(filter, reasons);
  if ((durationMs(window) ?? 0) > 15 * 60_000) reasons.add('window_too_long');
  if (groupBy.length > 2) reasons.add('too_many_group_keys');
  const list = [...reasons];
  return { kind: list.length === 0 ? 'realtime' : 'periodic', reasons: list };
}

// ---------------------------------------------------------------- 룰 초안

export interface RuleDraft {
  readonly title: string;
  readonly description: string;
  /** 조건 DSL 글(한 곳의 기준). 조건 줄 모드도 이 글을 고친다. */
  readonly dsl: string;
  /** 빈 배열 = 모든 장비 유형(`"*"`). */
  readonly appliesTo: readonly string[];
  readonly scope: 'tenant' | 'site' | 'device';
  readonly window: string;
  readonly countGte: string;
  readonly groupBy: readonly string[];
  readonly suppress: string;
  readonly severity: AlertSeverity;
  readonly channels: readonly string[];
  readonly enabled: boolean;
}

export function emptyRuleDraft(partial: Partial<RuleDraft> = {}): RuleDraft {
  return {
    title: '',
    description: '',
    dsl: '',
    appliesTo: [],
    scope: 'device',
    window: '5m',
    countGte: '100',
    groupBy: [],
    suppress: '15m',
    severity: 'medium',
    channels: [],
    enabled: true,
    ...partial,
  };
}

/** 저장된 룰 → 초안(고치기). 조건을 DSL로 되돌리지 못하면 `dsl: null`(화면에서 조건을 고칠 수 없다). */
export function ruleDraftOf(rule: AlertRule): { draft: RuleDraft; dslLost: boolean } {
  const dsl = rule.filter === null || rule.filter === undefined ? '' : irToDsl(rule.filter);
  return {
    draft: emptyRuleDraft({
      title: rule.title,
      description: rule.description ?? '',
      dsl: dsl ?? '',
      appliesTo: rule.applies_to === '*' ? [] : [...rule.applies_to],
      scope: rule.scope === 'tenant' || rule.scope === 'site' ? rule.scope : 'device',
      window: rule.threshold?.window ?? '1m',
      countGte: String(rule.threshold?.count_gte ?? 1),
      groupBy: [...(rule.group_by ?? [])],
      suppress: rule.suppress,
      severity: rule.severity,
      channels: [...rule.channels],
      enabled: rule.enabled,
    }),
    dslLost: dsl === null,
  };
}

export type DraftErrors = Readonly<Record<string, readonly string[]>>;

/** 저장 전 칸 검사(사람 말). 비면 저장할 수 있다. server가 다시 본다. */
export function ruleDraftErrors(draft: RuleDraft, condition: ConditionCheck): DraftErrors {
  const errors: Record<string, string[]> = {};
  const add = (key: string, message: string): void => {
    (errors[key] ??= []).push(message);
  };
  if (draft.title.trim().length === 0) add('title', '이름을 적는다');
  if (draft.title.length > 64) add('title', '이름은 64자까지다');
  if (draft.description.length > 2048) add('description', '설명은 2048자까지다');
  if (condition.kind === 'empty') add('condition', '조건을 하나 이상 둔다 — 모든 로그에 울리는 룰은 만들지 않는다');
  if (condition.kind === 'error') add('condition', condition.message);
  if (condition.kind === 'checking') add('condition', '조건을 확인하는 중이다');
  const count = Number(draft.countGte);
  if (!/^[1-9][0-9]{0,8}$/.test(draft.countGte.trim()) || count > 100_000_000) add('threshold', '건수는 1 이상 정수다');
  if (durationMs(draft.window) === null) add('threshold', '창 길이를 고른다');
  if (draft.groupBy.length > 4) add('group_by', '묶음 키는 4개까지다');
  for (const field of draft.groupBy) if (!isValidFieldName(field)) add('group_by', `필드 이름이 아니다: ${field.slice(0, 64)}`);
  if (draft.channels.length > 16) add('channels', '채널은 16개까지다');
  return errors;
}

/** 초안 → 룰 본문. 조건이 IR로 바뀌지 않으면 `null`. */
export function ruleSpecOf(draft: RuleDraft, condition: ConditionCheck): AlertRuleSpec | null {
  if (condition.kind !== 'ok') return null;
  const spec: AlertRuleSpec = {
    title: draft.title.trim(),
    applies_to: draft.appliesTo.length === 0 ? '*' : [...draft.appliesTo],
    scope: draft.scope,
    filter: condition.filter as AlertRuleSpec['filter'],
    threshold: { window: draft.window, count_gte: Number(draft.countGte) },
    group_by: [...draft.groupBy],
    suppress: draft.suppress,
    severity: draft.severity,
    channels: [...draft.channels],
    enabled: draft.enabled,
  };
  if (draft.description.trim().length > 0) spec.description = draft.description.trim();
  return spec;
}

// ---------------------------------------------------------------- 기본 룰 덮어쓰기 초안

export interface OverrideDraft {
  readonly enabled: boolean;
  readonly window: string;
  readonly countGte: string;
  readonly suppress: string;
  readonly channels: readonly string[];
}

export function overrideDraftOf(rule: AlertRule): OverrideDraft {
  return {
    enabled: rule.enabled,
    window: rule.threshold?.window ?? '1m',
    countGte: String(rule.threshold?.count_gte ?? 1),
    suppress: rule.suppress,
    channels: [...rule.channels],
  };
}

/** 칸 단위 되돌리기를 하는 칸(AlertRuleOverride 중 화면이 고치는 것). */
export type OverrideField = 'enabled' | 'threshold' | 'suppress' | 'channels';

const sameChannels = (a: readonly string[], b: readonly string[]): boolean => JSON.stringify([...a].sort()) === JSON.stringify([...b].sort());

/** 콘텐츠 기본값으로 만든 초안(응답 `defaults`, FC1). 옛 server라 `defaults`가 없으면 `null` — 칸 단위 되돌리기를 감춘다. */
export function defaultsDraftOf(rule: AlertRule): OverrideDraft | null {
  const defaults: AlertRuleDefaults | null | undefined = rule.defaults;
  if (defaults === null || defaults === undefined) return null;
  return {
    enabled: defaults.enabled,
    window: defaults.threshold?.window ?? rule.threshold?.window ?? '1m',
    countGte: String(defaults.threshold?.count_gte ?? rule.threshold?.count_gte ?? 1),
    suppress: defaults.suppress,
    channels: [...defaults.channels],
  };
}

/** 칸마다 초안이 기본값과 다른가. 기본값을 모르면 모두 `false`. */
export function differsFromDefaults(draft: OverrideDraft, rule: AlertRule): Readonly<Record<OverrideField, boolean>> {
  const base = defaultsDraftOf(rule);
  if (base === null) return { enabled: false, threshold: false, suppress: false, channels: false };
  return {
    enabled: draft.enabled !== base.enabled,
    threshold: rule.kind !== 'health' && rule.defaults?.threshold != null && (draft.window !== base.window || draft.countGte.trim() !== base.countGte),
    suppress: draft.suppress !== base.suppress,
    channels: !sameChannels(draft.channels, base.channels),
  };
}

/** 초안의 칸 하나를 기본값으로. 기본값을 모르면 그대로. */
export function resetOverrideField(draft: OverrideDraft, rule: AlertRule, field: OverrideField): OverrideDraft {
  const base = defaultsDraftOf(rule);
  if (base === null) return draft;
  switch (field) {
    case 'enabled':
      return { ...draft, enabled: base.enabled };
    case 'threshold':
      return { ...draft, window: base.window, countGte: base.countGte };
    case 'suppress':
      return { ...draft, suppress: base.suppress };
    case 'channels':
      return { ...draft, channels: base.channels };
    default: {
      const exhaustive: never = field;
      return exhaustive;
    }
  }
}

/**
 * 덮어쓰기 본문(전체 바꾸기).
 *
 * - 응답에 `defaults`가 있으면(FC1) **기본값과 다른 칸만** 싣는다 — 칸을 기본값으로 되돌리면 그 칸이 빠진다. 화면이 고치지 않는
 *   장애 판정 값(`health_params`·`health_levels`)은 있던 덮어쓰기를 그대로 다시 보낸다. 빈 본문이면 덮어쓰기를 지운다(호출자).
 * - 옛 server라 `defaults`가 없으면 있던 덮어쓰기 칸을 다시 보내고 지금 적용 값과 달라진 칸을 더한다(칸 단위로 되돌릴 수 없다).
 */
export function overrideSpecOf(draft: OverrideDraft, rule: AlertRule): AlertRuleOverride {
  if (rule.defaults !== null && rule.defaults !== undefined) return overrideAgainstDefaults(draft, rule);
  const out: AlertRuleOverride = { ...(rule.override ?? {}) };
  if (draft.enabled !== rule.enabled) out.enabled = draft.enabled;
  if (rule.kind !== 'health' && rule.threshold !== null && rule.threshold !== undefined) {
    const threshold = { window: draft.window, count_gte: Number(draft.countGte) };
    if (threshold.window !== rule.threshold.window || threshold.count_gte !== rule.threshold.count_gte) out.threshold = threshold;
  }
  if (draft.suppress !== rule.suppress) out.suppress = draft.suppress;
  if (JSON.stringify([...draft.channels].sort()) !== JSON.stringify([...rule.channels].sort())) out.channels = [...draft.channels];
  return out;
}

function overrideAgainstDefaults(draft: OverrideDraft, rule: AlertRule): AlertRuleOverride {
  const out: AlertRuleOverride = {};
  if (rule.override?.health_params !== undefined) out.health_params = rule.override.health_params;
  if (rule.override?.health_levels !== undefined) out.health_levels = rule.override.health_levels;
  const differs = differsFromDefaults(draft, rule);
  if (differs.enabled) out.enabled = draft.enabled;
  if (differs.threshold) out.threshold = { window: draft.window, count_gte: Number(draft.countGte) };
  if (differs.suppress) out.suppress = draft.suppress;
  if (differs.channels) out.channels = [...draft.channels];
  return out;
}

/** 덮어쓰기 본문이 비었나 — 비었으면 PUT 대신 DELETE …/override로 지운다(alerting.yaml AlertRuleDefaults). */
export function isEmptyOverride(override: AlertRuleOverride): boolean {
  return Object.keys(override).length === 0;
}

export function overrideDraftErrors(draft: OverrideDraft, rule: AlertRule): DraftErrors {
  const errors: Record<string, string[]> = {};
  if (rule.kind !== 'health' && (!/^[1-9][0-9]{0,8}$/.test(draft.countGte.trim()) || durationMs(draft.window) === null)) errors['threshold'] = ['창과 1 이상 정수 건수를 둔다'];
  if (draft.channels.length > 16) errors['channels'] = ['채널은 16개까지다'];
  return errors;
}

/** 룰 조건 한 줄(목록·상세). 장애 룰은 판정 이름. */
export function conditionText(rule: AlertRule): string {
  if (rule.kind === 'health') {
    const check = (rule.health as { check?: unknown } | null | undefined)?.check;
    return typeof check === 'string' ? `장애 판정 ${check}` : '장애 판정';
  }
  const dsl = rule.filter === null || rule.filter === undefined ? null : irToDsl(rule.filter);
  return dsl ?? '화면에서 나타낼 수 없는 조건';
}

export function thresholdText(rule: Pick<AlertRule, 'threshold' | 'kind'>): string | null {
  if (rule.kind === 'health' || rule.threshold === null || rule.threshold === undefined) return null;
  return `${durationText(rule.threshold.window) ?? rule.threshold.window} 동안 ${rule.threshold.count_gte.toLocaleString('ko-KR')}건 이상`;
}

export function appliesText(applies: AlertRule['applies_to'], names: ReadonlyMap<string, string>): string {
  if (applies === '*') return '모든 장비 유형';
  return applies.map((name) => names.get(name) ?? name).join(', ');
}

// ---------------------------------------------------------------- 채널 초안

export type ChannelKind = 'email' | 'webhook';

export interface ChannelDraft {
  readonly name: string;
  readonly kind: ChannelKind;
  readonly enabled: boolean;
  readonly smtpHost: string;
  readonly smtpPort: string;
  readonly starttls: boolean;
  readonly username: string;
  /** 새 비밀번호. `null`이면 지금 값을 그대로 둔다(보내지 않는다). 빈 글이면 지운다. */
  readonly password: string | null;
  readonly fromAddress: string;
  /** 받는 사람(줄·쉼표로 나눈다). */
  readonly recipients: string;
  readonly url: string;
  readonly allowHttp: boolean;
  /** 새 추가 헤더(이름 → 값). `null`이면 지금 헤더를 그대로 둔다. */
  readonly headers: readonly { readonly name: string; readonly value: string }[] | null;
  /** 새 서명 키. `null`이면 그대로. */
  readonly secret: string | null;
}

export function emptyChannelDraft(kind: ChannelKind): ChannelDraft {
  return {
    name: '',
    kind,
    enabled: true,
    smtpHost: '',
    smtpPort: '587',
    starttls: true,
    username: '',
    password: '',
    fromAddress: '',
    recipients: '',
    url: 'https://',
    allowHttp: false,
    headers: [],
    secret: '',
  };
}

/** 저장된 채널 → 고치기 초안. 비밀 값은 받지 않았으므로 모두 "그대로"(`null`)다. */
export function channelDraftOf(channel: NotificationChannel): ChannelDraft {
  const kind: ChannelKind = channel.channel_type === 'webhook' ? 'webhook' : 'email';
  return {
    ...emptyChannelDraft(kind),
    name: channel.name,
    enabled: channel.enabled,
    smtpHost: channel.email?.smtp_host ?? '',
    smtpPort: String(channel.email?.smtp_port ?? 587),
    starttls: channel.email?.starttls ?? true,
    username: channel.email?.username ?? '',
    password: null,
    fromAddress: channel.email?.from_address ?? '',
    recipients: (channel.email?.recipients ?? []).join('\n'),
    url: channel.webhook?.url ?? 'https://',
    allowHttp: channel.webhook?.allow_http ?? false,
    headers: null,
    secret: null,
  };
}

const EMAIL = /^[^\s@<>"',;]{1,64}@[^\s@<>"',;]{1,253}\.[^\s@<>"',;.]{1,63}$/;
const HEADER_NAME = /^[A-Za-z0-9-]{1,64}$/;
const FORBIDDEN_HEADERS = new Set(['content-type', 'host', 'content-length']);

export function splitRecipients(text: string): string[] {
  return text
    .split(/[\n,;]/)
    .map((part) => part.trim())
    .filter((part) => part.length > 0);
}

/** 루프백·링크 로컬(글자 그대로의 주소만 — 이름은 server가 보낼 때 다시 본다). 사설망은 허용(AL-N4). */
function blockedHost(hostname: string): boolean {
  const host = hostname.replace(/^\[|\]$/g, '').toLowerCase();
  return host === 'localhost' || /^127\./.test(host) || /^169\.254\./.test(host) || host === '0.0.0.0' || host === '::1' || /^fe[89ab][0-9a-f]?:/.test(host);
}

export function channelDraftErrors(draft: ChannelDraft, creating: boolean): DraftErrors {
  const errors: Record<string, string[]> = {};
  const add = (key: string, message: string): void => {
    (errors[key] ??= []).push(message);
  };
  if (draft.name.trim().length === 0) add('name', '이름을 적는다');
  if (draft.name.length > 64) add('name', '이름은 64자까지다');
  if (draft.kind === 'email') {
    if (draft.smtpHost.trim().length === 0 || /[\s/]/.test(draft.smtpHost.trim())) add('smtp_host', '메일 서버 호스트(IP 또는 이름)를 적는다');
    const port = Number(draft.smtpPort);
    if (!/^[0-9]{1,5}$/.test(draft.smtpPort) || port < 1 || port > 65535) add('smtp_port', '포트는 1~65535다');
    if (!EMAIL.test(draft.fromAddress.trim())) add('from_address', '보내는 주소가 메일 주소 모양이 아니다');
    const recipients = splitRecipients(draft.recipients);
    if (recipients.length === 0) add('recipients', '받는 사람을 한 명 이상 적는다');
    if (recipients.length > 50) add('recipients', '받는 사람은 50명까지다');
    const bad = recipients.filter((address) => !EMAIL.test(address));
    if (bad.length > 0) add('recipients', `메일 주소 모양이 아니다: ${bad.slice(0, 3).join(', ')}`);
    if (new Set(recipients).size !== recipients.length) add('recipients', '같은 주소가 두 번 있다');
    if (draft.password !== null && draft.password.length > 1024) add('password', '비밀번호는 1024자까지다');
  } else {
    let parsed: URL | null = null;
    try {
      parsed = new URL(draft.url.trim());
    } catch {
      parsed = null;
    }
    if (parsed === null || (parsed.protocol !== 'https:' && parsed.protocol !== 'http:') || parsed.hostname.length === 0) add('url', 'https:// 로 시작하는 주소를 적는다');
    else if (parsed.protocol === 'http:' && !draft.allowHttp) add('url', 'http 주소는 "HTTP 허용"을 켜야 쓴다 — 알람 내용이 암호화 없이 나간다');
    else if (blockedHost(parsed.hostname)) add('url', '루프백·링크 로컬 주소로는 보내지 않는다(사설망 주소는 된다)');
    if (draft.url.length > 2048) add('url', '주소는 2048자까지다');
    if (creating && (draft.secret === null || draft.secret.length === 0)) add('secret', '서명 키를 넣는다(받는 쪽이 진짜 알림인지 확인한다)');
    if (draft.secret !== null && draft.secret.length > 0 && (draft.secret.length < 32 || draft.secret.length > 256)) add('secret', '서명 키는 32~256자다');
    if (draft.headers !== null) {
      if (draft.headers.length > 16) add('headers', '추가 헤더는 16개까지다');
      const names = new Set<string>();
      for (const header of draft.headers) {
        const lower = header.name.trim().toLowerCase();
        if (!HEADER_NAME.test(header.name.trim())) add('headers', `헤더 이름은 영문·숫자·-만 쓴다: ${header.name.slice(0, 64) || '(빈 이름)'}`);
        else if (FORBIDDEN_HEADERS.has(lower) || lower.startsWith('x-webhook-')) add('headers', `${header.name}은(는) 둘 수 없다(본문·서명 헤더와 겹친다)`);
        if (names.has(lower)) add('headers', `같은 헤더가 두 번 있다: ${header.name}`);
        names.add(lower);
        if (header.value.length > 1024) add('headers', '헤더 값은 1024자까지다');
      }
    }
  }
  return errors;
}

export function channelSpecOf(draft: ChannelDraft): NotificationChannelSpec {
  if (draft.kind === 'email') {
    const email: NonNullable<NotificationChannelSpec['email']> = {
      smtp_host: draft.smtpHost.trim(),
      smtp_port: Number(draft.smtpPort),
      starttls: draft.starttls,
      username: draft.username.trim().length === 0 ? null : draft.username.trim(),
      from_address: draft.fromAddress.trim(),
      recipients: splitRecipients(draft.recipients),
    };
    // 비밀번호는 바꿀 때만 싣는다 — 생략하면 server가 지금 값을 둔다(쓰기 전용).
    if (draft.password !== null) email.password = draft.password;
    return { name: draft.name.trim(), channel_type: 'email', enabled: draft.enabled, email };
  }
  const webhook: NonNullable<NotificationChannelSpec['webhook']> = { url: draft.url.trim(), allow_http: draft.allowHttp };
  if (draft.headers !== null) webhook.headers = Object.fromEntries(draft.headers.map((header) => [header.name.trim(), header.value]));
  if (draft.secret !== null && draft.secret.length > 0) webhook.signing_secret = draft.secret;
  return { name: draft.name.trim(), channel_type: 'webhook', enabled: draft.enabled, webhook };
}

/** 채널 대상 한 줄(목록). */
export function channelTarget(channel: NotificationChannel): string {
  if (channel.channel_type === 'email') {
    const count = channel.email?.recipients.length ?? 0;
    return `${channel.email?.smtp_host ?? '—'}:${channel.email?.smtp_port ?? '—'} → ${count}명`;
  }
  if (channel.channel_type === 'webhook') {
    try {
      const url = new URL(channel.webhook?.url ?? '');
      return `${url.protocol === 'http:' ? 'http://' : ''}${url.host}${url.pathname === '/' ? '' : url.pathname}`;
    } catch {
      return channel.webhook?.url ?? '—';
    }
  }
  return channel.channel_type;
}

export const CHANNEL_KIND_LABEL: Readonly<Record<string, string>> = { email: '메일', webhook: 'Webhook', console: '화면 알림' };

/** 서명 키 만들기(브라우저 난수 — 48자 base64url). 화면에 한 번 보이고 저장 뒤에는 다시 보이지 않는다. */
export function randomSecret(): string {
  const bytes = new Uint8Array(36);
  globalThis.crypto.getRandomValues(bytes);
  let text = '';
  for (const byte of bytes) text += String.fromCharCode(byte);
  return globalThis.btoa(text).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

// ---------------------------------------------------------------- 유지보수 창 초안

export type WindowScope = 'tenant' | 'device' | 'site' | 'listener' | 'process';

export const WINDOW_SCOPES: readonly { readonly value: WindowScope; readonly label: string }[] = [
  { value: 'tenant', label: '전체' },
  { value: 'device', label: '장비' },
  { value: 'site', label: '사이트' },
  { value: 'listener', label: '리스너' },
  { value: 'process', label: '프로세스' },
];

export interface WindowDraft {
  readonly scope: WindowScope;
  readonly scopeId: string;
  /** `<input type="datetime-local">` 값(브라우저 시간대). */
  readonly startsAt: string;
  readonly endsAt: string;
  readonly reason: string;
}

/** ms → `datetime-local` 값(브라우저 시간대, 분 단위). */
export function localInput(ms: number): string {
  const date = new Date(ms);
  const pad = (n: number): string => String(n).padStart(2, '0');
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`;
}

/** `datetime-local` 값 → ms(브라우저 시간대). 틀리면 `null`. */
export function parseLocalInput(value: string): number | null {
  if (!/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/.test(value)) return null;
  const ms = new Date(value).getTime();
  return Number.isFinite(ms) ? ms : null;
}

export function emptyWindowDraft(nowMs: number): WindowDraft {
  // 다음 정각부터 2시간 — 흔한 작업 창. 사용자가 바로 고친다.
  const start = Math.ceil(nowMs / 3_600_000) * 3_600_000;
  return { scope: 'device', scopeId: '', startsAt: localInput(start), endsAt: localInput(start + 2 * 3_600_000), reason: '' };
}

export function windowDraftOf(window: MaintenanceWindow): WindowDraft {
  const scope = (WINDOW_SCOPES.some((option) => option.value === window.scope_type) ? window.scope_type : 'tenant') as WindowScope;
  return {
    scope: window.scope_type === null ? 'tenant' : scope,
    scopeId: window.scope_id ?? '',
    startsAt: localInput(Date.parse(window.starts_at)),
    endsAt: localInput(Date.parse(window.ends_at)),
    reason: window.reason ?? '',
  };
}

export function windowDraftErrors(draft: WindowDraft): DraftErrors {
  const errors: Record<string, string[]> = {};
  const start = parseLocalInput(draft.startsAt);
  const end = parseLocalInput(draft.endsAt);
  if (start === null) errors['starts_at'] = ['시작 시각을 고른다'];
  if (end === null) errors['ends_at'] = ['끝 시각을 고른다'];
  if (start !== null && end !== null && end <= start) errors['ends_at'] = ['끝은 시작보다 뒤다'];
  if (draft.scope !== 'tenant' && draft.scopeId.trim().length === 0) errors['scope_id'] = ['대상을 고른다'];
  if (draft.scopeId.length > 128) errors['scope_id'] = ['대상 값은 128자까지다'];
  if (draft.reason.length > 512) errors['reason'] = ['사유는 512자까지다'];
  return errors;
}

export function windowSpecOf(draft: WindowDraft): MaintenanceWindowSpec {
  const tenant = draft.scope === 'tenant';
  const reason = draft.reason.trim();
  return {
    scope_type: tenant ? null : draft.scope,
    scope_id: tenant ? null : draft.scopeId.trim(),
    starts_at: new Date(parseLocalInput(draft.startsAt) ?? 0).toISOString(),
    ends_at: new Date(parseLocalInput(draft.endsAt) ?? 0).toISOString(),
    reason: reason.length === 0 ? null : reason,
  };
}

export const WINDOW_STATE_LABEL: Readonly<Record<MaintenanceWindow['state'], string>> = { scheduled: '예정', active: '진행 중', ended: '끝남' };
export const WINDOW_STATE_TONE: Readonly<Record<MaintenanceWindow['state'], 'warning' | 'neutral' | 'good'>> = { scheduled: 'neutral', active: 'warning', ended: 'neutral' };

/** 창 길이 한 마디("2시간", "1일 3시간"). */
export function spanText(fromMs: number, toMs: number): string {
  const minutes = Math.max(0, Math.round((toMs - fromMs) / 60_000));
  const days = Math.floor(minutes / 1440);
  const hours = Math.floor((minutes % 1440) / 60);
  const rest = minutes % 60;
  const parts = [days > 0 ? `${days}일` : '', hours > 0 ? `${hours}시간` : '', rest > 0 ? `${rest}분` : ''].filter((part) => part.length > 0);
  return parts.length === 0 ? '0분' : parts.join(' ');
}

/** 저장된 사용자 룰 → 그대로의 본문(켜기·끄기만 바꿀 때). 조건은 IR 그대로 보낸다 — DSL로 돌렸다 오면 뜻이 바뀔 수 있다. */
export function specFromRule(rule: AlertRule, patch: Partial<AlertRuleSpec> = {}): AlertRuleSpec {
  const spec: AlertRuleSpec = {
    title: rule.title,
    applies_to: rule.applies_to === '*' ? '*' : [...rule.applies_to],
    scope: rule.scope === 'tenant' || rule.scope === 'site' ? rule.scope : 'device',
    filter: (rule.filter ?? {}) as AlertRuleSpec['filter'],
    group_by: [...(rule.group_by ?? [])],
    suppress: rule.suppress,
    severity: rule.severity,
    channels: [...rule.channels],
    enabled: rule.enabled,
  };
  if (rule.threshold !== null && rule.threshold !== undefined) spec.threshold = rule.threshold;
  if (rule.description !== null && rule.description !== undefined && rule.description.length > 0) spec.description = rule.description;
  if (rule.clear_filter !== null && rule.clear_filter !== undefined) spec.clear_filter = rule.clear_filter as AlertRuleSpec['clear_filter'];
  if (rule.aggregation !== null && rule.aggregation !== undefined) spec.aggregation = rule.aggregation as AlertRuleSpec['aggregation'];
  if (rule.condition !== null && rule.condition !== undefined) spec.condition = rule.condition as AlertRuleSpec['condition'];
  if (rule.evaluate_every !== null && rule.evaluate_every !== undefined) spec.evaluate_every = rule.evaluate_every;
  return { ...spec, ...patch };
}

/** 덮어쓴 칸 → 사람 말 목록. */
export function overrideFields(rule: AlertRule): string[] {
  const override = rule.override;
  if (override === null || override === undefined) return [];
  const out: string[] = [];
  if (override.enabled !== undefined) out.push(override.enabled ? '켬' : '끔');
  if (override.threshold !== undefined) out.push(`임계 ${durationText(override.threshold.window) ?? override.threshold.window} ${override.threshold.count_gte.toLocaleString('ko-KR')}건`);
  if (override.suppress !== undefined) out.push(`억제 ${durationText(override.suppress) ?? override.suppress}`);
  if (override.channels !== undefined) out.push(`채널 ${override.channels.length}개`);
  if (override.health_params !== undefined || override.health_levels !== undefined) out.push('판정 임계');
  return out;
}
