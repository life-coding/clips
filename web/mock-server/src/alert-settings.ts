/**
 * 알람 설정 목 (spec/openapi/alerting.yaml — 룰·덮어쓰기·7일 미리보기 작업, 통지 채널·시험 발송, 유지보수 창). J41.
 *
 * - 기본 룰은 생성물 `schema/gen/json/alert-rules.json`(A24)을 그대로 읽는다 — 손으로 쓴 두 번째 룰 목록을 두지 않는다.
 *   덮어쓰기는 따로 들고(§4.4.2) 응답에서 적용한 값 + `override`로 보인다.
 * - 사용자 룰의 `kind`는 목이 정한다(AL-D22): 필터 IR + 건수 임계 + 창 ≤ 15분 + 묶음 키 ≤ 2 + 정규식 없음 + 와일드카드는 앞 고정·`*` 하나면 `realtime`.
 * - 미리보기는 작업(`job-alertpreview-N`)이다. 1.5초 뒤 끝나고, 목 로그 7일을 고정 버킷(= 창)으로 센 뒤 억제 창을 적용한다(§4.7).
 *   정규식·와일드카드가 든 초안은 "60초를 넘는다"고 보고 24시간 × 7로 환산한다(AL-D26 — 환산 화면을 보이려고 목이 정한 규칙).
 * - 비밀 값(메일 비밀번호·Webhook 서명 키·헤더 값)은 쓰기 전용이다 — 응답·감사에 나오지 않는다(AL-N9). 감사는 `masked`에 이름만.
 * - 바꾸는 요청은 일반 관리자 이상(`change`), 읽기는 로그인만(access.md AC-R11·R12). 바꾼 일은 감사 목에 남는다.
 */
import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import type { AlertingComponents } from '@web/api-client';
import { HttpProblem, badRequest, notFound, type ProblemItem } from './problems.ts';
import { evaluateFilter } from './ir-filter.ts';
import type { MockEvent } from './log-store.ts';
import type { AuditEntry } from './audit.ts';

type S = AlertingComponents['schemas'];
type AlertRule = S['AlertRule'];
type AlertRuleSpec = S['AlertRuleSpec'];
type AlertRuleOverride = S['AlertRuleOverride'];
type NotificationChannel = S['NotificationChannel'];
type ChannelTestResult = S['ChannelTestResult'];
type MaintenanceWindow = S['MaintenanceWindow'];
type PreviewResult = S['AlertRulePreviewResult'];
type Severity = S['Severity'];
type Json = Record<string, unknown>;

export interface SettingsUser {
  readonly id: string;
  readonly display_name: string;
}

export interface AlertSettingsDeps {
  /** 지금 세션. 없으면 `401`. */
  readonly currentUser: () => SettingsUser | null;
  /** 굵은 권한 판정(access.ts `require`) — 없으면 던진다. */
  readonly require: (permission: 'view' | 'change', what: string) => SettingsUser;
  readonly audit: (entry: AuditEntry) => void;
  readonly events: () => readonly MockEvent[];
}

const here = dirname(fileURLToPath(import.meta.url));
const RULES_PATH = resolve(here, '../../../schema/gen/json/alert-rules.json');

const SEVERITIES: readonly Severity[] = ['informational', 'low', 'medium', 'high', 'critical', 'fatal'];
const DURATION = /^[1-9][0-9]{0,3}[smhd]$/;
const FIELD_NAME = /^[a-z_][a-z0-9_]*(\.[a-z0-9_]+)*$/;
const EMAIL = /^[^\s@<>"',;\p{Cc}]{1,64}@[^\s@<>"',;\p{Cc}]{1,253}$/u;
const CHANNEL_NAME_MAX = 64;
/** 미리보기 작업이 끝나는 시간(목). 진행 표시를 보이려고 바로 끝내지 않는다. */
const PREVIEW_DONE_MS = 1_500;
/** 시험 발송 간격(채널당, alerting.yaml testNotificationChannel). */
const TEST_EVERY_MS = 5_000;
const REALTIME_MAX_WINDOW_MS = 15 * 60_000;
const DAY_MS = 86_400_000;
const FORBIDDEN_HEADERS = new Set(['content-type', 'host', 'content-length']);

const iso = (ms: number): string => new Date(ms).toISOString();

/** `5m` → ms. 모양이 틀리면 `null`. */
export function durationMs(text: unknown): number | null {
  if (typeof text !== 'string' || !DURATION.test(text)) return null;
  const n = Number(text.slice(0, -1));
  const unit = text.at(-1);
  return n * (unit === 's' ? 1_000 : unit === 'm' ? 60_000 : unit === 'h' ? 3_600_000 : DAY_MS);
}

function rejected(type: 'rule' | 'channel' | 'maintenance', detail: string, items: readonly ProblemItem[]): HttpProblem {
  const titles = { rule: '룰을 저장할 수 없다', channel: '채널을 저장할 수 없다', maintenance: '유지보수 창을 저장할 수 없다' } as const;
  return new HttpProblem(422, `urn:problem:data.alerting.${type}-rejected`, titles[type], detail, items);
}

function asObject(value: unknown, what: string): Json {
  if (typeof value !== 'object' || value === null || Array.isArray(value)) throw badRequest(`${what}이(가) 객체가 아니다.`);
  return value as Json;
}

// ---------------------------------------------------------------- 룰 종류 판정 (AL-D22)

/** 필터 IR을 훑어 실시간으로 못 쓰는 연산을 찾는다(§4.3.2). 깊이 상한은 적대적 입력에 대비한 것이다. */
function filterReasons(node: unknown, out: Set<string>, depth = 0): void {
  if (depth > 32 || typeof node !== 'object' || node === null) return;
  const record = node as Json;
  const op = record['op'];
  if (op === 'and' || op === 'or') {
    for (const child of Array.isArray(record['nodes']) ? record['nodes'] : []) filterReasons(child, out, depth + 1);
  } else if (op === 'not') {
    filterReasons(record['node'], out, depth + 1);
  } else if (op === 'regex') {
    out.add('regex');
  } else if (op === 'wildcard') {
    const pattern = typeof record['pattern'] === 'string' ? record['pattern'] : '';
    // 앞 고정 + 끝 `*` 하나만 실시간(§4.3.2).
    if (!/^[^*?]+\*$/.test(pattern)) out.add('wildcard_form');
  }
}

/** 룰 초안 → 종류와 실시간이 안 되는 이유. */
export function decideKind(spec: Pick<AlertRuleSpec, 'filter' | 'threshold' | 'group_by' | 'aggregation'>): { kind: 'realtime' | 'periodic'; reasons: string[] } {
  const reasons = new Set<string>();
  filterReasons(spec.filter, reasons);
  if (spec.aggregation !== undefined && spec.aggregation !== null) reasons.add('aggregation');
  const window = durationMs(spec.threshold?.window);
  if (window !== null && window > REALTIME_MAX_WINDOW_MS) reasons.add('window_too_long');
  if ((spec.group_by ?? []).length > 2) reasons.add('too_many_group_keys');
  const list = [...reasons];
  return { kind: list.length === 0 ? 'realtime' : 'periodic', reasons: list };
}

// ---------------------------------------------------------------- 기본 룰

function loadBuiltins(): AlertRule[] {
  const content = JSON.parse(readFileSync(RULES_PATH, 'utf8')) as { rules: Record<string, Json> };
  return Object.values(content.rules).map((raw) => {
    const rule: AlertRule = {
      id: String(raw['id']),
      origin: 'builtin',
      kind: raw['kind'] as AlertRule['kind'],
      kind_reasons: [],
      rule_version: Number(raw['rule_version'] ?? 1),
      title: String(raw['title']),
      help: typeof raw['help'] === 'string' ? raw['help'] : null,
      description: null,
      applies_to: (raw['applies_to'] ?? '*') as AlertRule['applies_to'],
      scope: raw['scope'] as AlertRule['scope'],
      filter: (raw['filter'] ?? null) as AlertRule['filter'],
      threshold: (raw['threshold'] ?? null) as AlertRule['threshold'],
      group_by: (raw['group_by'] ?? []) as string[],
      clear_filter: (raw['clear_filter'] ?? null) as AlertRule['clear_filter'],
      aggregation: (raw['aggregation'] ?? null) as AlertRule['aggregation'],
      condition: (raw['condition'] ?? null) as AlertRule['condition'],
      evaluate_every: (raw['evaluate_every'] ?? null) as AlertRule['evaluate_every'],
      health: (raw['health'] ?? null) as AlertRule['health'],
      suppress: String(raw['suppress'] ?? '15m'),
      severity: raw['severity'] as Severity,
      auto_resolve: raw['auto_resolve'] === true,
      channels: [],
      enabled: raw['default_enabled'] !== false,
      override: null,
      status: { state: 'ok', keys_tracked: raw['kind'] === 'health' ? null : 3, key_limit: raw['kind'] === 'health' ? null : 10_000, message: null, last_fired_at: null },
      created_at: null,
      created_by: null,
      updated_at: null,
      updated_by: null,
    };
    return rule;
  });
}

// ---------------------------------------------------------------- 저장소

interface ChannelRecord {
  channel: NotificationChannel;
  /** 쓰기 전용 비밀 값의 "있다" 표시만 든다 — 값 자체는 목도 들지 않는다(응답·로그에 나갈 길을 없앤다). */
  lastTestMs: number | null;
}

interface PreviewJob {
  readonly id: string;
  readonly createdMs: number;
  readonly createdBy: string;
  readonly result: PreviewResult;
  /** 훑은 로그 건수(진행 표시). */
  readonly scanned: number;
  cancelled: boolean;
}

export class AlertSettingsStore {
  private readonly builtins: AlertRule[];
  private readonly overrides = new Map<string, AlertRuleOverride>();
  private readonly users = new Map<string, AlertRule>();
  private nextUserRule = 1001;
  private readonly channels = new Map<string, ChannelRecord>();
  private nextChannel = 1;
  private readonly windows = new Map<number, MaintenanceWindow>();
  private nextWindow = 1;
  private readonly jobs = new Map<string, PreviewJob>();
  private nextJob = 1;

  constructor(
    startMs: number,
    private readonly deps: AlertSettingsDeps,
  ) {
    this.builtins = loadBuiltins();
    this.seed(startMs);
  }

  private seed(startMs: number): void {
    // 유지보수 창 씨앗은 정각에 맞춘다(사람이 만드는 창 모양).
    const hourMs = Math.ceil(startMs / 3_600_000) * 3_600_000;
    // J40 목과 같은 채널 ID(보고서 예약이 `ch-mail-soc`를 고른다).
    this.channels.set('ch-mail-soc', {
      channel: {
        id: 'ch-mail-soc',
        name: '사내 메일',
        channel_type: 'email',
        enabled: true,
        email: { smtp_host: 'smtp.example.com', smtp_port: 587, starttls: true, username: 'relay-user', password_set: true, from_address: 'noreply@example.com', recipients: ['soc@example.com'] },
        last_test: { result: 'delivered', category: null, status_code: 250, latency_ms: 420, attempted_at: iso(startMs - 2 * DAY_MS), message: '시험 메일을 보냈다' },
        created_at: iso(startMs - 30 * DAY_MS),
        updated_at: iso(startMs - 2 * DAY_MS),
      },
      lastTestMs: null,
    });
    this.channels.set('ch-webhook-chat', {
      channel: {
        id: 'ch-webhook-chat',
        name: '메신저 Webhook',
        channel_type: 'webhook',
        enabled: true,
        webhook: { url: 'https://chat.example.com/hooks/soc', allow_http: false, header_names: ['Authorization'], signing_secret_set: true },
        last_test: { result: 'failed', category: 'timeout', status_code: null, latency_ms: 3000, attempted_at: iso(startMs - 3 * 3_600_000), message: '3초 안에 답이 없었다' },
        created_at: iso(startMs - 20 * DAY_MS),
        updated_at: iso(startMs - 20 * DAY_MS),
      },
      lastTestMs: null,
    });
    // 보안 룰 셋은 두 채널로 보낸다(덮어쓰기 — 기본 룰 자체는 채널이 없다).
    for (const id of ['fw.mass_block_same_src', 'ips.high_severity_attack', 'ddos.attack_start']) {
      if (this.builtins.some((rule) => rule.id === id)) this.overrides.set(id, { channels: ['ch-mail-soc', 'ch-webhook-chat'] });
    }
    if (this.builtins.some((rule) => rule.id === 'fw.mass_block_same_src')) this.overrides.set('fw.mass_block_same_src', { channels: ['ch-mail-soc', 'ch-webhook-chat'], threshold: { window: '1m', count_gte: 500 } });
    // 사용자 룰 하나(검색에서 만든 것 같은 모양).
    const user: AlertRule = {
      ...this.userRuleFrom(
        {
          title: 'SSH 거부 몰림',
          description: '외부에서 22번 포트로 들어오다 막힌 접속이 몰린다.',
          applies_to: ['NGFW'],
          scope: 'device',
          filter: { op: 'and', nodes: [{ op: 'in', field: 'action', values: [{ type: 'string', value: 'deny' }, { type: 'string', value: 'drop' }] }, { op: 'eq', field: 'dst_port', value: { type: 'int64', value: 22 } }] } as AlertRuleSpec['filter'],
          threshold: { window: '5m', count_gte: 50 },
          group_by: ['src_ip'],
          suppress: '30m',
          severity: 'medium',
          channels: ['ch-mail-soc'],
          enabled: true,
        },
        'user.1000',
        { id: 'u-101', display_name: 'kim.sec' },
        startMs - 5 * DAY_MS,
      ),
    };
    this.users.set(user.id, user);
    this.windows.set(this.nextWindow, {
      id: this.nextWindow++,
      scope_type: 'device',
      scope_id: '4',
      starts_at: iso(hourMs + 2 * DAY_MS),
      ends_at: iso(hourMs + 2 * DAY_MS + 2 * 3_600_000),
      reason: '지사 방화벽 펌웨어 올리기',
      state: 'scheduled',
      created_at: iso(startMs - DAY_MS),
      created_by: { kind: 'user', id: 'u-101', display_name: 'kim.sec' },
      updated_at: null,
    });
    this.windows.set(this.nextWindow, {
      id: this.nextWindow++,
      scope_type: null,
      scope_id: null,
      starts_at: iso(hourMs - 8 * DAY_MS),
      ends_at: iso(hourMs - 8 * DAY_MS + 3_600_000),
      reason: '정기 점검',
      state: 'ended',
      created_at: iso(startMs - 9 * DAY_MS),
      created_by: { kind: 'user', id: 'u-100', display_name: 'admin' },
      updated_at: null,
    });
  }

  private session(): SettingsUser {
    const me = this.deps.currentUser();
    if (me === null) throw new HttpProblem(401, 'urn:problem:common.unauthorized', '인증이 필요하다', '로그인 세션이 없다.');
    return me;
  }

  // ---------------------------------------------------------------- 룰

  private applied(rule: AlertRule): AlertRule {
    const override = this.overrides.get(rule.id) ?? null;
    const out = structuredClone(rule);
    if (override !== null) {
      if (override.enabled !== undefined) out.enabled = override.enabled;
      if (override.threshold !== undefined) out.threshold = override.threshold;
      if (override.suppress !== undefined) out.suppress = override.suppress;
      if (override.channels !== undefined) out.channels = [...override.channels];
      out.override = structuredClone(override);
    }
    // FC1: 기본 룰의 콘텐츠 값(덮어쓰기 전) — 화면이 칸 하나만 되돌릴 수 있게. 사용자 룰은 null.
    const health = (rule.health ?? null) as { params?: Record<string, unknown>; levels?: unknown[] } | null;
    out.defaults =
      rule.origin === 'builtin'
        ? { enabled: rule.enabled, threshold: rule.threshold ?? null, suppress: rule.suppress, channels: [...rule.channels], health_params: health?.params ?? null, health_levels: health?.levels ?? null }
        : null;
    // 사용자 룰은 만든 뒤 잠깐 "싣는 중"이다가 평가 엔진이 실으면 "도는 중"이 된다(목: 3초).
    if (out.status.state === 'not_loaded' && out.updated_at != null && Date.now() - Date.parse(out.updated_at) > 3_000) out.status = { ...out.status, state: 'ok', keys_tracked: 0 };
    if (!out.enabled) out.status = { state: 'disabled', keys_tracked: null, key_limit: null, message: null, last_fired_at: out.status.last_fired_at ?? null };
    return out;
  }

  /** 알람 목(J31)이 룰 하나를 볼 때도 이것을 쓴다. */
  findRule(id: string): AlertRule | null {
    const builtin = this.builtins.find((rule) => rule.id === id);
    if (builtin !== undefined) return this.applied(builtin);
    const user = this.users.get(id);
    return user === undefined ? null : this.applied(user);
  }

  listRules(params: URLSearchParams): S['AlertRuleListResponse'] {
    this.session();
    const origin = params.get('origin');
    const kind = params.get('kind');
    const enabled = params.get('enabled');
    if (origin !== null && origin !== 'builtin' && origin !== 'user') throw badRequest('origin은 builtin·user 중 하나다.');
    if (kind !== null && !['realtime', 'periodic', 'health'].includes(kind)) throw badRequest('kind는 realtime·periodic·health 중 하나다.');
    if (enabled !== null && enabled !== 'true' && enabled !== 'false') throw badRequest('enabled는 true·false다.');
    const rules = [...this.builtins.map((rule) => this.applied(rule)), ...[...this.users.values()].map((rule) => this.applied(rule))].filter(
      (rule) => (origin === null || rule.origin === origin) && (kind === null || rule.kind === kind) && (enabled === null || String(rule.enabled) === enabled),
    );
    return { rules, page: { has_more: false, next_cursor: null } };
  }

  rule(id: string): AlertRule {
    this.session();
    const found = this.findRule(id);
    if (found === null) throw notFound(`룰 "${id.slice(0, 128)}"이 없다.`);
    return found;
  }

  /** 본문 → 검증한 사용자 룰 초안. 틀리면 `400`(모양)·`422`(뜻). */
  private readSpec(body: unknown): AlertRuleSpec {
    const input = asObject(body, '본문');
    const allowed = new Set(['title', 'description', 'applies_to', 'scope', 'filter', 'threshold', 'group_by', 'clear_filter', 'aggregation', 'condition', 'evaluate_every', 'suppress', 'severity', 'channels', 'enabled']);
    for (const key of Object.keys(input)) if (!allowed.has(key)) throw badRequest(`모르는 칸이다: ${key.slice(0, 64)}`, [{ pointer: `/${key.slice(0, 64)}`, reason: 'additionalProperties' }]);
    const items: ProblemItem[] = [];
    const title = input['title'];
    if (typeof title !== 'string' || title.trim().length === 0 || title.length > 64) items.push({ pointer: '/title', reason: '이름은 1~64자다' });
    if (input['description'] !== undefined && (typeof input['description'] !== 'string' || input['description'].length > 2048)) items.push({ pointer: '/description', reason: '설명은 2048자까지다' });
    const appliesTo = input['applies_to'];
    if (!(appliesTo === '*' || (Array.isArray(appliesTo) && appliesTo.length >= 1 && appliesTo.length <= 32 && appliesTo.every((name) => typeof name === 'string' && name.length > 0 && name.length <= 32)))) {
      items.push({ pointer: '/applies_to', reason: '"*" 또는 장비 유형 이름 1~32개다' });
    }
    if (!['tenant', 'site', 'device'].includes(String(input['scope']))) items.push({ pointer: '/scope', reason: 'tenant·site·device 중 하나다' });
    if (typeof input['filter'] !== 'object' || input['filter'] === null || Array.isArray(input['filter'])) items.push({ pointer: '/filter', reason: '조건(IR 필터)이 있어야 한다' });
    const threshold = input['threshold'];
    if (threshold !== undefined) {
      const t = typeof threshold === 'object' && threshold !== null ? (threshold as Json) : {};
      if (durationMs(t['window']) === null) items.push({ pointer: '/threshold/window', reason: '창은 1s·5m·1h 모양이다' });
      if (typeof t['count_gte'] !== 'number' || !Number.isInteger(t['count_gte']) || t['count_gte'] < 1 || t['count_gte'] > 100_000_000) items.push({ pointer: '/threshold/count_gte', reason: '건수는 1 이상 정수다' });
    }
    const groupBy = input['group_by'];
    if (groupBy !== undefined) {
      if (!Array.isArray(groupBy) || groupBy.length > 4 || new Set(groupBy).size !== groupBy.length || !groupBy.every((field) => typeof field === 'string' && FIELD_NAME.test(field) && field.length <= 128)) {
        items.push({ pointer: '/group_by', reason: '묶음 키는 필드 이름 0~4개(겹치지 않게)다' });
      }
    }
    if (input['suppress'] !== undefined && durationMs(input['suppress']) === null) items.push({ pointer: '/suppress', reason: '억제 창은 15m 모양이다' });
    if (!SEVERITIES.includes(input['severity'] as Severity)) items.push({ pointer: '/severity', reason: '심각도 값이 아니다' });
    const channels = input['channels'];
    if (channels !== undefined) {
      if (!Array.isArray(channels) || channels.length > 16 || new Set(channels).size !== channels.length) items.push({ pointer: '/channels', reason: '채널은 겹치지 않게 16개까지다' });
      else channels.forEach((id, at) => {
        if (typeof id !== 'string' || !this.channels.has(id)) items.push({ pointer: `/channels/${at}`, reason: '없는 채널이다' });
      });
    }
    if (input['enabled'] !== undefined && typeof input['enabled'] !== 'boolean') items.push({ pointer: '/enabled', reason: 'true·false다' });
    if (input['aggregation'] !== undefined && input['condition'] === undefined) items.push({ pointer: '/condition', reason: '집계 룰에는 비교(condition)가 있어야 한다' });
    if (items.length > 0) throw rejected('rule', '룰 칸이 맞지 않다.', items);
    return input as unknown as AlertRuleSpec;
  }

  private userRuleFrom(spec: AlertRuleSpec, id: string, actor: SettingsUser, nowMs: number, before?: AlertRule): AlertRule {
    const decided = decideKind(spec);
    const changedMeaning = before !== undefined && JSON.stringify([before.filter, before.threshold, before.group_by, before.aggregation]) !== JSON.stringify([spec.filter, spec.threshold ?? null, spec.group_by ?? [], spec.aggregation ?? null]);
    return {
      id,
      origin: 'user',
      kind: decided.kind,
      kind_reasons: decided.reasons,
      rule_version: before === undefined ? 1 : before.rule_version + (changedMeaning ? 1 : 0),
      title: spec.title.trim(),
      help: null,
      description: spec.description ?? null,
      applies_to: spec.applies_to as AlertRule['applies_to'],
      scope: spec.scope,
      filter: spec.filter as AlertRule['filter'],
      threshold: spec.threshold ?? { window: '1m', count_gte: 1 },
      group_by: [...(spec.group_by ?? [])],
      clear_filter: (spec.clear_filter ?? null) as AlertRule['clear_filter'],
      aggregation: (spec.aggregation ?? null) as AlertRule['aggregation'],
      condition: (spec.condition ?? null) as AlertRule['condition'],
      evaluate_every: decided.kind === 'periodic' ? (spec.evaluate_every ?? '30s') : null,
      health: null,
      suppress: spec.suppress ?? '15m',
      severity: spec.severity,
      auto_resolve: false,
      channels: [...(spec.channels ?? [])],
      enabled: spec.enabled !== false,
      override: null,
      status: { state: spec.enabled === false ? 'disabled' : 'not_loaded', keys_tracked: null, key_limit: 10_000, message: null, last_fired_at: before?.status.last_fired_at ?? null },
      created_at: before?.created_at ?? iso(nowMs),
      // 사람이 읽는 이름을 담는다(목 계정 이름은 가짜 값이다).
      created_by: before?.created_by ?? actor.display_name,
      updated_at: iso(nowMs),
      updated_by: actor.display_name,
    };
  }

  createRule(body: unknown, nowMs: number): AlertRule {
    const me = this.deps.require('change', '알람 룰 만들기');
    const spec = this.readSpec(body);
    const rule = this.userRuleFrom(spec, `user.${this.nextUserRule++}`, me, nowMs);
    this.users.set(rule.id, rule);
    this.deps.audit({ action: 'alerts:rule:write', actorId: me.id, target: { resource_type: 'rule', resource_id: rule.id, name: rule.title }, before: null, after: summary(rule) });
    return this.applied(rule);
  }

  private requireUser(id: string): AlertRule {
    if (this.builtins.some((rule) => rule.id === id)) {
      throw new HttpProblem(409, 'urn:problem:data.alerting.builtin-rule', '기본 룰은 고치거나 지울 수 없다', '기본 룰은 덮어쓰기(…/override)로 끄고 바꾼다.');
    }
    const found = this.users.get(id);
    if (found === undefined) throw notFound(`룰 "${id.slice(0, 128)}"이 없다.`);
    return found;
  }

  updateRule(id: string, body: unknown, nowMs: number): AlertRule {
    const me = this.deps.require('change', '알람 룰 고치기');
    const before = this.requireUser(id);
    const spec = this.readSpec(body);
    const rule = this.userRuleFrom(spec, id, me, nowMs, before);
    this.users.set(id, rule);
    this.deps.audit({ action: 'alerts:rule:write', actorId: me.id, target: { resource_type: 'rule', resource_id: id, name: rule.title }, before: summary(before), after: summary(rule) });
    return this.applied(rule);
  }

  deleteRule(id: string): void {
    const me = this.deps.require('change', '알람 룰 지우기');
    const before = this.requireUser(id);
    this.users.delete(id);
    this.deps.audit({ action: 'alerts:rule:write', actorId: me.id, target: { resource_type: 'rule', resource_id: id, name: before.title }, before: summary(before), after: null });
  }

  private requireBuiltin(id: string): AlertRule {
    const builtin = this.builtins.find((rule) => rule.id === id);
    if (builtin !== undefined) return builtin;
    if (this.users.has(id)) throw new HttpProblem(409, 'urn:problem:data.alerting.user-rule', '사용자 룰에는 덮어쓰기가 없다', '사용자 룰은 PUT /api/v1/alert-rules/{ruleId}로 고친다.');
    throw notFound(`룰 "${id.slice(0, 128)}"이 없다.`);
  }

  putOverride(id: string, body: unknown): AlertRule {
    const me = this.deps.require('change', '기본 룰 덮어쓰기');
    const builtin = this.requireBuiltin(id);
    const input = asObject(body, '본문');
    const items: ProblemItem[] = [];
    for (const key of Object.keys(input)) {
      if (!['enabled', 'threshold', 'health_params', 'health_levels', 'suppress', 'channels'].includes(key)) throw badRequest(`모르는 칸이다: ${key.slice(0, 64)}`);
    }
    if (input['enabled'] !== undefined && typeof input['enabled'] !== 'boolean') items.push({ pointer: '/enabled', reason: 'true·false다' });
    if (input['threshold'] !== undefined) {
      if (builtin.kind === 'health') items.push({ pointer: '/threshold', reason: '장애 룰에는 건수 임계가 없다' });
      const t = typeof input['threshold'] === 'object' && input['threshold'] !== null ? (input['threshold'] as Json) : {};
      if (durationMs(t['window']) === null) items.push({ pointer: '/threshold/window', reason: '창은 1s·5m·1h 모양이다' });
      if (typeof t['count_gte'] !== 'number' || !Number.isInteger(t['count_gte']) || t['count_gte'] < 1) items.push({ pointer: '/threshold/count_gte', reason: '건수는 1 이상 정수다' });
    }
    if ((input['health_params'] !== undefined || input['health_levels'] !== undefined) && builtin.kind !== 'health') items.push({ pointer: '/health_params', reason: '장애 룰에만 뜻이 있다' });
    if (input['suppress'] !== undefined && durationMs(input['suppress']) === null) items.push({ pointer: '/suppress', reason: '억제 창은 15m 모양이다' });
    const channels = input['channels'];
    if (channels !== undefined) {
      if (!Array.isArray(channels) || channels.length > 16 || new Set(channels).size !== channels.length) items.push({ pointer: '/channels', reason: '채널은 겹치지 않게 16개까지다' });
      else channels.forEach((cid, at) => {
        if (typeof cid !== 'string' || !this.channels.has(cid)) items.push({ pointer: `/channels/${at}`, reason: '없는 채널이다' });
      });
    }
    if (items.length > 0) throw rejected('rule', '덮어쓰기 칸이 맞지 않다.', items);
    const before = this.applied(builtin);
    const override = structuredClone(input) as AlertRuleOverride;
    if (Object.keys(override).length === 0) this.overrides.delete(id);
    else this.overrides.set(id, override);
    const after = this.applied(builtin);
    this.deps.audit({ action: 'alerts:rule:write', actorId: me.id, target: { resource_type: 'rule', resource_id: id, name: builtin.title }, before: summary(before), after: summary(after) });
    return after;
  }

  deleteOverride(id: string): AlertRule {
    const me = this.deps.require('change', '기본 룰 되돌리기');
    const builtin = this.requireBuiltin(id);
    const before = this.applied(builtin);
    this.overrides.delete(id);
    const after = this.applied(builtin);
    this.deps.audit({ action: 'alerts:rule:write', actorId: me.id, target: { resource_type: 'rule', resource_id: id, name: builtin.title }, before: summary(before), after: summary(after) });
    return after;
  }

  // ---------------------------------------------------------------- 미리보기 (§4.7)

  startPreview(body: unknown, nowMs: number): Json {
    const me = this.deps.require('change', '알람 룰 미리보기');
    const input = asObject(body, '본문');
    if (input['days'] !== undefined && input['days'] !== 7) throw badRequest('days는 7만 받는다.', [{ pointer: '/days', reason: 'enum [7]' }]);
    const spec = this.readSpecAt(input['rule']);
    const result = this.preview(spec, nowMs);
    const job: PreviewJob = { id: `job-alertpreview-${this.nextJob++}`, createdMs: nowMs, createdBy: me.id, result, scanned: this.deps.events().length, cancelled: false };
    this.jobs.set(job.id, job);
    return this.jobView(job, nowMs);
  }

  /** 미리보기 본문의 `rule` — 오류 위치를 `/rule/...`로 옮긴다. */
  private readSpecAt(raw: unknown): AlertRuleSpec {
    try {
      return this.readSpec(raw);
    } catch (cause) {
      if (cause instanceof HttpProblem && cause.items !== undefined) {
        throw new HttpProblem(cause.status, cause.type, cause.problemTitle, cause.detail, cause.items.map((item) => ({ ...item, ...(item.pointer === undefined ? {} : { pointer: `/rule${item.pointer}` }) })));
      }
      throw cause;
    }
  }

  private preview(spec: AlertRuleSpec, nowMs: number): PreviewResult {
    const decided = decideKind(spec);
    const windowMs = durationMs(spec.threshold?.window) ?? 60_000;
    const countGte = spec.threshold?.count_gte ?? 1;
    const suppressMs = durationMs(spec.suppress) ?? 15 * 60_000;
    // 목의 비용 규칙: 정규식·일반 와일드카드는 원본을 훑어야 해서 60초를 넘는다고 본다 → 지난 24시간 × 7(AL-D26).
    const extrapolated = decided.reasons.includes('regex') || decided.reasons.includes('wildcard_form');
    const toMs = Math.floor(nowMs / 60_000) * 60_000;
    const fromMs = toMs - (extrapolated ? DAY_MS : 7 * DAY_MS);
    const groupBy = spec.group_by ?? [];
    const buckets = new Map<string, { at: number; values: (string | number | null)[]; count: number }>();
    for (const event of this.deps.events()) {
      const recv = Date.parse(String(event['recv_time']));
      if (!(recv >= fromMs && recv < toMs) || !evaluateFilter(spec.filter, event)) continue;
      const at = fromMs + Math.floor((recv - fromMs) / windowMs) * windowMs;
      const values = groupBy.map((field) => {
        const value = event[field];
        return value === undefined || value === null || typeof value === 'boolean' ? null : value;
      });
      const key = JSON.stringify([at, values]);
      const hit = buckets.get(key);
      if (hit === undefined) buckets.set(key, { at, values, count: 1 });
      else hit.count += 1;
    }
    const fired = [...buckets.values()].filter((bucket) => bucket.count >= countGte).sort((a, b) => a.at - b.at);
    const lastNotified = new Map<string, number>();
    const notified: typeof fired = [];
    for (const bucket of fired) {
      const key = JSON.stringify(bucket.values);
      const last = lastNotified.get(key);
      // 열린 알람이 억제 창 안에서 다시 발동하면 묶인다 — 새 알림이 아니다(§4.3.3를 고정 버킷으로 근사).
      if (last !== undefined && bucket.at - last < suppressMs) continue;
      lastNotified.set(key, bucket.at);
      notified.push(bucket);
    }
    const scale = extrapolated ? 7 : 1;
    const perDay = new Map<string, number>();
    const days: string[] = [];
    for (let day = 6; day >= 0; day -= 1) days.push(iso(toMs - day * DAY_MS).slice(0, 10));
    if (extrapolated) for (const date of days) perDay.set(date, notified.length);
    else for (const bucket of notified) perDay.set(iso(bucket.at).slice(0, 10), (perDay.get(iso(bucket.at).slice(0, 10)) ?? 0) + 1);
    const byKey = new Map<string, { values: (string | number | null)[]; n: number }>();
    for (const bucket of notified) {
      const key = JSON.stringify(bucket.values);
      const hit = byKey.get(key);
      if (hit === undefined) byKey.set(key, { values: bucket.values, n: 1 });
      else hit.n += 1;
    }
    const groupValues = (values: readonly (string | number | null)[]) => groupBy.map((field, at) => ({ field, value: String(values[at] ?? '') }));
    return {
      notifications_total: notified.length * scale,
      firings_total: fired.length * scale,
      approximate: true,
      extrapolated,
      evaluated_range: { from: iso(fromMs), to: iso(toMs), field: 'recv_time' },
      kind: decided.kind,
      kind_reasons: decided.reasons,
      per_day: days.map((date) => ({ date, notifications: perDay.get(date) ?? 0 })),
      top_keys: [...byKey.values()]
        .sort((a, b) => b.n - a.n)
        .slice(0, 5)
        .map((entry) => ({ group_values: groupValues(entry.values), notifications: entry.n * scale })),
      examples: notified.slice(0, 5).map((bucket) => ({ at: iso(bucket.at), group_values: groupValues(bucket.values), count: bucket.count })),
      from_rollup: false,
      took_ms: extrapolated ? 60_000 + 2_400 : 1_480,
    };
  }

  private jobView(job: PreviewJob, nowMs: number): Json {
    const elapsed = nowMs - job.createdMs;
    const done = !job.cancelled && elapsed >= PREVIEW_DONE_MS;
    const ratio = Math.min(1, elapsed / PREVIEW_DONE_MS);
    return {
      id: job.id,
      kind: 'alerting.preview',
      state: job.cancelled ? 'cancelled' : done ? 'succeeded' : 'running',
      created_at: iso(job.createdMs),
      created_by: job.createdBy,
      started_at: iso(job.createdMs),
      finished_at: done || job.cancelled ? iso(Math.min(nowMs, job.createdMs + PREVIEW_DONE_MS)) : null,
      // 진행 단위는 jobs.yaml `JobProgressUnit`(bytes·rows·targets) 중 rows — 훑은 로그 건수.
      progress: { done: done ? job.scanned : Math.floor(ratio * job.scanned), total: job.scanned, unit: 'rows' },
      result: done ? structuredClone(job.result) : null,
      error: null,
      attempt: 1,
    };
  }

  /** `GET /api/v1/jobs/{id}` — 미리보기 작업만. 만든 사람만 본다(jobs.yaml "권한"). */
  job(jobId: string, nowMs: number): Json {
    const me = this.session();
    const job = this.jobs.get(jobId);
    if (job === undefined || job.createdBy !== me.id) throw notFound(`작업 "${jobId.slice(0, 64)}"이 없다.`);
    return this.jobView(job, nowMs);
  }

  cancelJob(jobId: string, nowMs: number): Json {
    const me = this.session();
    const job = this.jobs.get(jobId);
    if (job === undefined || job.createdBy !== me.id) throw notFound(`작업 "${jobId.slice(0, 64)}"이 없다.`);
    if (nowMs - job.createdMs < PREVIEW_DONE_MS) job.cancelled = true;
    return this.jobView(job, nowMs);
  }

  // ---------------------------------------------------------------- 채널

  listChannels(): S['NotificationChannelListResponse'] {
    this.session();
    return { channels: [...this.channels.values()].map((record) => structuredClone(record.channel)) };
  }

  channel(id: string): NotificationChannel {
    this.session();
    const record = this.channels.get(id);
    if (record === undefined) throw notFound(`채널 "${id.slice(0, 64)}"이 없다.`);
    return structuredClone(record.channel);
  }

  private readChannel(body: unknown, before: NotificationChannel | null): { channel: Omit<NotificationChannel, 'id'>; masked: string[] } {
    const input = asObject(body, '본문');
    for (const key of Object.keys(input)) if (!['name', 'channel_type', 'enabled', 'email', 'webhook'].includes(key)) throw badRequest(`모르는 칸이다: ${key.slice(0, 64)}`);
    const items: ProblemItem[] = [];
    const name = input['name'];
    if (typeof name !== 'string' || name.trim().length === 0 || name.length > CHANNEL_NAME_MAX) items.push({ pointer: '/name', reason: `이름은 1~${CHANNEL_NAME_MAX}자다` });
    const type = input['channel_type'];
    if (type !== 'email' && type !== 'webhook') items.push({ pointer: '/channel_type', reason: 'email·webhook만 만든다(console은 만들지 않는다)' });
    if (before !== null && type !== before.channel_type) items.push({ pointer: '/channel_type', reason: '채널 종류는 바꿀 수 없다' });
    const masked: string[] = [];
    let email: NotificationChannel['email'];
    let webhook: NotificationChannel['webhook'];
    if (type === 'email') {
      const e = typeof input['email'] === 'object' && input['email'] !== null ? (input['email'] as Json) : null;
      if (e === null) items.push({ pointer: '/email', reason: '메일 설정이 있어야 한다' });
      else {
        const host = e['smtp_host'];
        if (typeof host !== 'string' || host.trim().length === 0 || host.length > 253 || /[\s/]/.test(host)) items.push({ pointer: '/email/smtp_host', reason: '호스트(IP 또는 이름)다' });
        const port = e['smtp_port'];
        if (typeof port !== 'number' || !Number.isInteger(port) || port < 1 || port > 65535) items.push({ pointer: '/email/smtp_port', reason: '포트는 1~65535다' });
        if (typeof e['starttls'] !== 'boolean') items.push({ pointer: '/email/starttls', reason: 'true·false다' });
        if (typeof e['from_address'] !== 'string' || !EMAIL.test(e['from_address'])) items.push({ pointer: '/email/from_address', reason: '메일 주소 모양이 아니다' });
        const recipients = e['recipients'];
        if (!Array.isArray(recipients) || recipients.length < 1 || recipients.length > 50) items.push({ pointer: '/email/recipients', reason: '받는 사람 1~50명이다' });
        else recipients.forEach((address, at) => {
          if (typeof address !== 'string' || !EMAIL.test(address)) items.push({ pointer: `/email/recipients/${at}`, reason: '메일 주소 모양이 아니다' });
        });
        const password = e['password'];
        if (password !== undefined && (typeof password !== 'string' || password.length > 1024)) items.push({ pointer: '/email/password', reason: '비밀번호는 1024자까지다' });
        if (password !== undefined) masked.push('email.password');
        const username = e['username'];
        const passwordSet = typeof password === 'string' ? password.length > 0 : (before?.email?.password_set ?? false);
        email = {
          smtp_host: String(host ?? ''),
          smtp_port: Number(port ?? 0),
          starttls: e['starttls'] === true,
          username: typeof username === 'string' && username.length > 0 ? username.slice(0, 256) : null,
          password_set: passwordSet,
          from_address: String(e['from_address'] ?? ''),
          recipients: Array.isArray(recipients) ? recipients.map(String) : [],
        };
      }
    } else if (type === 'webhook') {
      const w = typeof input['webhook'] === 'object' && input['webhook'] !== null ? (input['webhook'] as Json) : null;
      if (w === null) items.push({ pointer: '/webhook', reason: 'Webhook 설정이 있어야 한다' });
      else {
        const url = w['url'];
        const allowHttp = w['allow_http'] === true;
        let parsed: URL | null = null;
        try {
          parsed = typeof url === 'string' && url.length <= 2048 ? new URL(url) : null;
        } catch {
          parsed = null;
        }
        if (parsed === null || (parsed.protocol !== 'https:' && parsed.protocol !== 'http:')) items.push({ pointer: '/webhook/url', reason: 'https:// 주소다' });
        else if (parsed.protocol === 'http:' && !allowHttp) items.push({ pointer: '/webhook/url', reason: 'http는 "HTTP 허용"을 켤 때만 쓴다' });
        else if (blockedHost(parsed.hostname)) items.push({ pointer: '/webhook/url', reason: '루프백·링크 로컬 주소로는 보내지 않는다(사설망은 된다)' });
        const headers = w['headers'];
        let headerNames = before?.webhook?.header_names ?? [];
        if (headers !== undefined) {
          if (typeof headers !== 'object' || headers === null || Array.isArray(headers) || Object.keys(headers).length > 16) items.push({ pointer: '/webhook/headers', reason: '추가 헤더는 16개까지다' });
          else {
            for (const [key, value] of Object.entries(headers)) {
              const lower = key.toLowerCase();
              if (!/^[A-Za-z0-9-]{1,64}$/.test(key) || FORBIDDEN_HEADERS.has(lower) || lower.startsWith('x-webhook-')) items.push({ pointer: `/webhook/headers/${key.slice(0, 64)}`, reason: '쓸 수 없는 헤더 이름이다' });
              if (typeof value !== 'string' || value.length > 1024) items.push({ pointer: `/webhook/headers/${key.slice(0, 64)}`, reason: '값은 1024자까지다' });
            }
            headerNames = Object.keys(headers);
            masked.push('webhook.headers');
          }
        }
        const secret = w['signing_secret'];
        if (secret === undefined && before === null) items.push({ pointer: '/webhook/signing_secret', reason: '만들 때는 서명 키(32자 이상)가 있어야 한다' });
        if (secret !== undefined && (typeof secret !== 'string' || secret.length < 32 || secret.length > 256)) items.push({ pointer: '/webhook/signing_secret', reason: '서명 키는 32~256자다' });
        if (secret !== undefined) masked.push('webhook.signing_secret');
        webhook = {
          url: String(url ?? ''),
          allow_http: allowHttp,
          header_names: headerNames,
          signing_secret_set: secret !== undefined || (before?.webhook?.signing_secret_set ?? false),
        };
      }
    }
    if (items.length > 0) throw rejected('channel', '채널 칸이 맞지 않다.', items);
    const out: Omit<NotificationChannel, 'id'> = {
      name: String(name).trim(),
      channel_type: String(type),
      enabled: input['enabled'] !== false,
      last_test: before?.last_test ?? null,
      created_at: before?.created_at ?? null,
      updated_at: null,
    };
    if (email !== undefined) out.email = email;
    if (webhook !== undefined) out.webhook = webhook;
    return { channel: out, masked };
  }

  private requireUniqueName(name: string, exceptId: string | null): void {
    for (const record of this.channels.values()) {
      if (record.channel.id !== exceptId && record.channel.name === name) throw new HttpProblem(409, 'urn:problem:common.conflict', '같은 이름의 채널이 있다', `"${name.slice(0, 64)}" 이름이 이미 있다.`);
    }
  }

  createChannel(body: unknown, nowMs: number): NotificationChannel {
    const me = this.deps.require('change', '통지 채널 만들기');
    const { channel, masked } = this.readChannel(body, null);
    this.requireUniqueName(channel.name, null);
    const id = `ch-${channel.channel_type}-${this.nextChannel++}`;
    const created: NotificationChannel = { ...channel, id, created_at: iso(nowMs), updated_at: iso(nowMs) };
    this.channels.set(id, { channel: created, lastTestMs: null });
    this.deps.audit({ action: 'alerts:channel:write', actorId: me.id, target: { resource_type: 'channel', resource_id: id, name: created.name }, before: null, after: channelSummary(created), masked });
    return structuredClone(created);
  }

  updateChannel(id: string, body: unknown, nowMs: number): NotificationChannel {
    const me = this.deps.require('change', '통지 채널 고치기');
    const record = this.channels.get(id);
    if (record === undefined) throw notFound(`채널 "${id.slice(0, 64)}"이 없다.`);
    const { channel, masked } = this.readChannel(body, record.channel);
    this.requireUniqueName(channel.name, id);
    const before = record.channel;
    const updated: NotificationChannel = { ...channel, id, created_at: before.created_at ?? null, updated_at: iso(nowMs) };
    record.channel = updated;
    this.deps.audit({ action: 'alerts:channel:write', actorId: me.id, target: { resource_type: 'channel', resource_id: id, name: updated.name }, before: channelSummary(before), after: channelSummary(updated), masked });
    return structuredClone(updated);
  }

  /** 이 채널을 쓰는 룰(사용자 룰·기본 룰 덮어쓰기). */
  rulesUsing(channelId: string): AlertRule[] {
    const all = [...this.builtins.map((rule) => this.applied(rule)), ...[...this.users.values()].map((rule) => this.applied(rule))];
    return all.filter((rule) => rule.channels.includes(channelId));
  }

  deleteChannel(id: string): void {
    const me = this.deps.require('change', '통지 채널 지우기');
    const record = this.channels.get(id);
    if (record === undefined) throw notFound(`채널 "${id.slice(0, 64)}"이 없다.`);
    const using = this.rulesUsing(id);
    if (using.length > 0) {
      throw new HttpProblem(
        409,
        'urn:problem:data.alerting.channel-in-use',
        '룰이 쓰는 채널은 지울 수 없다',
        `${using.length}개 룰이 이 채널로 보낸다. 룰에서 먼저 뺀다.`,
        using.map((rule) => ({ pointer: `/rules/${rule.id}`, reason: rule.title })),
      );
    }
    this.channels.delete(id);
    this.deps.audit({ action: 'alerts:channel:write', actorId: me.id, target: { resource_type: 'channel', resource_id: id, name: record.channel.name }, before: channelSummary(record.channel), after: null });
  }

  testChannel(id: string, nowMs: number): ChannelTestResult {
    const me = this.deps.require('change', '시험 발송');
    const record = this.channels.get(id);
    if (record === undefined) throw notFound(`채널 "${id.slice(0, 64)}"이 없다.`);
    if (record.lastTestMs !== null && nowMs - record.lastTestMs < TEST_EVERY_MS) {
      throw new HttpProblem(429, 'urn:problem:common.rate-limited', '너무 자주 보냈다', '채널당 5초에 한 번 보낸다.');
    }
    record.lastTestMs = nowMs;
    const channel = record.channel;
    const host = channel.channel_type === 'email' ? (channel.email?.smtp_host ?? '') : (() => {
      try {
        return new URL(channel.webhook?.url ?? '').hostname;
      } catch {
        return '';
      }
    })();
    // 목의 결과 규칙: 이름이 `.invalid`로 끝나면 이름 풀이 실패, `timeout`이 들면 3초 초과, 그 밖은 성공.
    const result: ChannelTestResult = host.endsWith('.invalid')
      ? { result: 'failed', category: 'dns', status_code: null, latency_ms: 12, attempted_at: iso(nowMs), message: `${host.slice(0, 64)} 이름을 풀지 못했다` }
      : host.includes('timeout')
        ? { result: 'failed', category: 'timeout', status_code: null, latency_ms: 3000, attempted_at: iso(nowMs), message: '3초 안에 답이 없었다' }
        : channel.channel_type === 'email'
          ? { result: 'delivered', category: null, status_code: 250, latency_ms: 380, attempted_at: iso(nowMs), message: `시험 메일을 ${channel.email?.recipients.length ?? 0}명에게 보냈다` }
          : { result: 'delivered', category: null, status_code: 200, latency_ms: 140, attempted_at: iso(nowMs), message: '받는 쪽이 200으로 답했다' };
    channel.last_test = result;
    this.deps.audit({ action: 'alerts:channel:test', actorId: me.id, target: { resource_type: 'channel', resource_id: id, name: channel.name }, before: null, after: { to: host, result: result.result } });
    return structuredClone(result);
  }

  // ---------------------------------------------------------------- 유지보수 창

  private windowView(window: MaintenanceWindow, nowMs: number): MaintenanceWindow {
    const starts = Date.parse(window.starts_at);
    const ends = Date.parse(window.ends_at);
    return { ...structuredClone(window), state: nowMs < starts ? 'scheduled' : nowMs < ends ? 'active' : 'ended' };
  }

  listWindows(params: URLSearchParams, nowMs: number): S['MaintenanceWindowListResponse'] {
    this.session();
    const raw = params.get('include_ended');
    if (raw !== null && raw !== 'true' && raw !== 'false') throw badRequest('include_ended는 true·false다.');
    const includeEnded = raw === 'true';
    const windows = [...this.windows.values()].map((window) => this.windowView(window, nowMs)).filter((window) => includeEnded || window.state !== 'ended');
    windows.sort((a, b) => (includeEnded ? Date.parse(b.starts_at) - Date.parse(a.starts_at) : Date.parse(a.starts_at) - Date.parse(b.starts_at)));
    return { windows, page: { has_more: false, next_cursor: null } };
  }

  private readWindow(body: unknown): Pick<MaintenanceWindow, 'scope_type' | 'scope_id' | 'starts_at' | 'ends_at' | 'reason'> {
    const input = asObject(body, '본문');
    for (const key of Object.keys(input)) if (!['scope_type', 'scope_id', 'starts_at', 'ends_at', 'reason'].includes(key)) throw badRequest(`모르는 칸이다: ${key.slice(0, 64)}`);
    const items: ProblemItem[] = [];
    const starts = typeof input['starts_at'] === 'string' ? Date.parse(input['starts_at']) : Number.NaN;
    const ends = typeof input['ends_at'] === 'string' ? Date.parse(input['ends_at']) : Number.NaN;
    if (!Number.isFinite(starts)) items.push({ pointer: '/starts_at', reason: '시작 시각(RFC 3339)이다' });
    if (!Number.isFinite(ends)) items.push({ pointer: '/ends_at', reason: '끝 시각(RFC 3339)이다' });
    if (Number.isFinite(starts) && Number.isFinite(ends) && ends <= starts) items.push({ pointer: '/ends_at', reason: '끝은 시작보다 뒤다' });
    const scopeType = input['scope_type'] ?? null;
    const scopeId = input['scope_id'] ?? null;
    if ((scopeType === null) !== (scopeId === null)) items.push({ pointer: '/scope_id', reason: '대상 종류와 값은 함께 주거나 함께 뺀다' });
    if (scopeType !== null && !['tenant', 'site', 'device', 'listener', 'process', 'log_type', 'channel', 'report'].includes(String(scopeType))) items.push({ pointer: '/scope_type', reason: '모르는 대상 종류다' });
    if (scopeId !== null && (typeof scopeId !== 'string' || scopeId.length === 0 || scopeId.length > 128)) items.push({ pointer: '/scope_id', reason: '대상 값은 1~128자다' });
    const reason = input['reason'] ?? null;
    if (reason !== null && (typeof reason !== 'string' || reason.length > 512)) items.push({ pointer: '/reason', reason: '사유는 512자까지다' });
    if (items.length > 0) throw rejected('maintenance', '유지보수 창 칸이 맞지 않다.', items);
    return {
      scope_type: scopeType as MaintenanceWindow['scope_type'],
      scope_id: scopeId as string | null,
      starts_at: iso(starts),
      ends_at: iso(ends),
      reason: typeof reason === 'string' && reason.trim().length > 0 ? reason : null,
    };
  }

  createWindow(body: unknown, nowMs: number): MaintenanceWindow {
    const me = this.deps.require('change', '유지보수 창 만들기');
    const spec = this.readWindow(body);
    const window: MaintenanceWindow = { id: this.nextWindow++, ...spec, state: 'scheduled', created_at: iso(nowMs), created_by: { kind: 'user', id: me.id, display_name: me.display_name }, updated_at: null };
    this.windows.set(window.id, window);
    this.deps.audit({ action: 'alerts:maintenance:write', actorId: me.id, target: { resource_type: 'maintenance_window', resource_id: String(window.id), name: window.reason ?? '유지보수 창' }, before: null, after: { ...spec } });
    return this.windowView(window, nowMs);
  }

  window(id: number, nowMs: number): MaintenanceWindow {
    this.session();
    const window = this.windows.get(id);
    if (window === undefined) throw notFound(`유지보수 창 ${id}이 없다.`);
    return this.windowView(window, nowMs);
  }

  updateWindow(id: number, body: unknown, nowMs: number): MaintenanceWindow {
    const me = this.deps.require('change', '유지보수 창 고치기');
    const before = this.windows.get(id);
    if (before === undefined) throw notFound(`유지보수 창 ${id}이 없다.`);
    const spec = this.readWindow(body);
    const window: MaintenanceWindow = { ...before, ...spec, updated_at: iso(nowMs) };
    this.windows.set(id, window);
    this.deps.audit({ action: 'alerts:maintenance:write', actorId: me.id, target: { resource_type: 'maintenance_window', resource_id: String(id), name: window.reason ?? '유지보수 창' }, before: { starts_at: before.starts_at, ends_at: before.ends_at }, after: { ...spec } });
    return this.windowView(window, nowMs);
  }

  deleteWindow(id: number): void {
    const me = this.deps.require('change', '유지보수 창 지우기');
    const before = this.windows.get(id);
    if (before === undefined) throw notFound(`유지보수 창 ${id}이 없다.`);
    this.windows.delete(id);
    this.deps.audit({ action: 'alerts:maintenance:write', actorId: me.id, target: { resource_type: 'maintenance_window', resource_id: String(id), name: before.reason ?? '유지보수 창' }, before: { starts_at: before.starts_at, ends_at: before.ends_at }, after: null });
  }
}

/** 감사에 남길 룰 요약 — 뜻이 바뀐 칸만 보이면 된다. */
function summary(rule: AlertRule): Record<string, unknown> {
  return { enabled: rule.enabled, threshold: rule.threshold ?? null, suppress: rule.suppress, severity: rule.severity, channels: rule.channels, group_by: rule.group_by ?? [] };
}

/** 감사에 남길 채널 요약 — 비밀 값은 없다(있다/없다도 남기지 않는다 — 바꿨으면 `masked`에 이름이 있다). */
function channelSummary(channel: NotificationChannel): Record<string, unknown> {
  return channel.channel_type === 'email'
    ? { name: channel.name, enabled: channel.enabled, smtp: `${channel.email?.smtp_host ?? ''}:${channel.email?.smtp_port ?? ''}`, recipients: channel.email?.recipients.length ?? 0 }
    : { name: channel.name, enabled: channel.enabled, url: channel.webhook?.url ?? '' };
}

/** 루프백·링크 로컬·미지정 주소(글자 그대로의 IP·localhost만 — 이름 풀이 결과는 보낼 때 server가 다시 본다). */
export function blockedHost(hostname: string): boolean {
  const host = hostname.replace(/^\[|\]$/g, '').toLowerCase();
  if (host === 'localhost' || host.endsWith('.localhost')) return true;
  if (/^127\./.test(host) || /^169\.254\./.test(host) || host === '0.0.0.0') return true;
  if (host === '::1' || host === '::' || /^fe[89ab][0-9a-f]?:/.test(host)) return true;
  return false;
}
