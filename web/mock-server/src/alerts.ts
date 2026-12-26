/**
 * 알람 목 (spec/openapi/alerting.yaml — 목록·상세·처리·룰 조회, access.yaml — 내 세션). J31.
 *
 * - **처리 상태 전이 표를 지킨다**(alerting.yaml info "상태 모델"): 표에 없는 요청은 `409 data.alerting.invalid-transition`,
 *   이미 그 상태면 `200` + 바뀌지 않음(활동 없음). 메모는 고치지 않고 덧붙인다.
 * - 진행 중 사건 알람(incident.ts)의 건수·마지막 시각은 **목 로그에서 센다** — 근거 로그 검색과 숫자가 어긋나지 않게.
 * - `fire_count`(묶인 발동 횟수)는 alerting.yaml AlertFields에 있다(H33, AL-D28).
 * - 주의 문장 `caution`(S30, alerting.yaml AlertCaution)은 **목 로그에서 센다**: 근거 구간 + 대상·묶음 키 값으로, 룰 조건 대신 주의 질문
 *   조건을 건다. 질문은 schema/content/alerts의 방화벽 룰과 같은 뜻이다(목 룰은 다른 위협 룰의 조건이 콘텐츠와 달라 방화벽 하나만 둔다).
 * - 세션 상황(`MOCK_SESSION`): `admin`(기본, 개발 우회처럼 늘 로그인), `readonly`(읽기 관리자 — 처리 요청은 `403`),
 *   `none`(로그인 세션 없음 — 세션·알람 경로가 `401`). 다른 경로는 PoC처럼 인증을 보지 않는다.
 * - 값은 전부 가짜다(사설·문서용·벤치마크 대역, example.com).
 */
import type { AlertingComponents, AccessComponents } from '@web/api-client';
import { HttpProblem, badRequest, notFound } from './problems.ts';
import { evaluateFilter } from './ir-filter.ts';
import { deviceTypeCodeOf } from './catalog.ts';
import { INCIDENT, INCIDENT_START_MS } from './incident.ts';
import type { MockEvent } from './log-store.ts';

type S = AlertingComponents['schemas'];
type Alert = S['Alert'];
type AlertDetail = S['AlertDetail'] & { fire_count: number };
type AlertActivity = S['AlertActivity'];
type AlertRule = S['AlertRule'];
type NotificationRecord = S['NotificationRecord'];
type Actor = S['Actor'];
type Severity = S['Severity'];
type HandlingState = S['HandlingState'];
type SessionInfo = AccessComponents['schemas']['SessionInfo'];

// 세션 상황은 계정 목(access.ts, J34)이 갖는다. 알람 목만 따로 쓸 때(단위 테스트)는 이 세 값으로 충분하다.
export { SESSION_MODES, type SessionMode } from './access.ts';
type AlertSessionMode = 'admin' | 'readonly' | 'none';

interface MockUser {
  readonly id: string;
  readonly login_id: string;
  readonly display_name: string;
  readonly kind: 'superadmin' | 'admin' | 'readonly';
}

/** 목 계정. 이름은 사람 이름이 아닌 가짜 값이다(docs/coding-rules.md §3.5). */
const USERS: readonly MockUser[] = [
  { id: 'u-100', login_id: 'admin', display_name: 'admin', kind: 'superadmin' },
  { id: 'u-101', login_id: 'kim.sec', display_name: 'kim.sec', kind: 'admin' },
  { id: 'u-102', login_id: 'lee.soc', display_name: 'lee.soc', kind: 'admin' },
  { id: 'u-103', login_id: 'view.soc', display_name: 'view.soc', kind: 'readonly' },
];
const user = (id: string): MockUser => USERS.find((candidate) => candidate.id === id) as MockUser;
const actorOf = (u: MockUser): Actor => ({ kind: 'user', id: u.id, display_name: u.display_name });
const SYSTEM: Actor = { kind: 'system', id: null, display_name: null };

const PERMISSIONS: Readonly<Record<MockUser['kind'], readonly string[]>> = {
  superadmin: ['view', 'change', 'export', 'account'],
  admin: ['view', 'change', 'export'],
  readonly: ['view'],
};

const SEVERITY_RANK: Readonly<Record<Severity, number>> = { informational: 0, low: 1, medium: 2, high: 3, critical: 4, fatal: 5 };
const HANDLING_STATES: readonly HandlingState[] = ['new', 'acknowledged', 'assigned', 'resolved'];
const RESOLVE_REASONS = ['fixed', 'false_positive', 'planned', 'other'] as const;

/** 발동 간격(목): 실시간 룰이 미끄럼 창을 다시 넘을 때마다 한 번. 같은 일로 다시 발동한 횟수(묶인 건수)가 오르는 빠르기다. */
const FIRE_EVERY_MS = 10_000;
/** 마지막 근거 로그가 이보다 오래되면 조건이 해소된 것으로 본다(연속 2번 평가 — AL-D7의 목 흉내. 목에서는 넉넉히 3분). */
const CLEAR_AFTER_MS = 3 * 60_000;

const iso = (ms: number): string => new Date(ms).toISOString();

function ipEq(field: string, value: string): unknown {
  return { op: 'eq', field, value: { type: 'ip', value } };
}
function intEq(field: string, value: number): unknown {
  return { op: 'eq', field, value: { type: 'int64', value } };
}
function strIn(field: string, values: readonly string[]): unknown {
  return { op: 'in', field, values: values.map((value) => ({ type: 'string', value })) };
}
function strEq(field: string, value: string): unknown {
  return { op: 'eq', field, value: { type: 'string', value } };
}

// ---------------------------------------------------------------- 룰

/** 주의 질문(alert-rule.schema.json Caution). 키 = 룰 id. */
const CAUTIONS: Readonly<Record<string, { readonly filter: unknown; readonly text: string; readonly countGte: number }>> = {
  'fw.mass_block_same_src': { filter: strEq('action', 'allow'), text: '차단 알람인데 같은 출발지에서 허용된 로그 {count}건이 섞여 있다', countGte: 1 },
};
/** 세는 기간 상한(alerting.yaml AlertCaution #2). */
const CAUTION_MAX_RANGE_MS = 7 * 24 * 3_600_000;

function rule(partial: Partial<AlertRule> & Pick<AlertRule, 'id' | 'kind' | 'title' | 'scope' | 'severity'>): AlertRule {
  return {
    origin: 'builtin',
    kind_reasons: [],
    rule_version: 1,
    help: null,
    description: null,
    applies_to: '*',
    filter: null,
    threshold: null,
    group_by: [],
    clear_filter: null,
    aggregation: null,
    condition: null,
    evaluate_every: null,
    health: null,
    suppress: '15m',
    auto_resolve: false,
    channels: ['ch-mail-soc', 'ch-webhook-chat'],
    enabled: true,
    override: null,
    status: { state: 'ok', keys_tracked: 3, key_limit: 10_000, message: null, last_fired_at: null },
    created_at: null,
    created_by: null,
    updated_at: null,
    updated_by: null,
    ...partial,
  } as AlertRule;
}

const RULES: readonly AlertRule[] = [
  rule({
    id: 'fw.mass_block_same_src',
    kind: 'realtime',
    title: '방화벽: 같은 출발지 대량 차단',
    applies_to: ['NGFW'],
    scope: 'device',
    severity: 'high',
    filter: strIn('action', ['deny', 'drop']) as AlertRule['filter'],
    threshold: { window: '1m', count_gte: 100 },
    group_by: ['src_ip'],
  }),
  rule({
    id: 'ips.high_severity_attack',
    kind: 'realtime',
    title: 'IPS: 높은 심각도 공격 탐지',
    applies_to: ['IPS'],
    scope: 'device',
    severity: 'high',
    filter: strEq('action', 'detect') as AlertRule['filter'],
    threshold: { window: '1m', count_gte: 1 },
    group_by: ['src_ip', 'dst_ip'],
  }),
  rule({
    id: 'ddos.attack_start',
    kind: 'realtime',
    title: 'DDoS: 공격 시작',
    applies_to: ['DDOS'],
    scope: 'device',
    severity: 'critical',
    filter: strEq('attack_phase', 'start') as AlertRule['filter'],
    threshold: { window: '1m', count_gte: 1 },
    group_by: ['dst_ip'],
  }),
  rule({ id: 'sys.device_log_gap', kind: 'health', title: '장비 로그 끊김', scope: 'device', severity: 'high', auto_resolve: true, health: { check: 'device_log_gap' } as AlertRule['health'] }),
  rule({ id: 'sys.disk_low', kind: 'health', title: '디스크 부족', scope: 'process', severity: 'medium', auto_resolve: true, health: { check: 'disk_usage' } as AlertRule['health'] }),
  rule({ id: 'sys.ingest_backlog', kind: 'health', title: '수신 지연 — ingest 큐', scope: 'process', severity: 'medium', auto_resolve: true, health: { check: 'ingest_queue' } as AlertRule['health'] }),
];

// ---------------------------------------------------------------- 알람 씨앗

interface AlertRecord {
  alert: Alert;
  readonly evidenceFilter: unknown;
  activities: AlertActivity[];
  readonly notifications: NotificationRecord[];
  /** 근거 로그에서 건수·마지막 시각을 센다(진행 중 사건). 없으면 고정 값. */
  readonly live: boolean;
  /** 목록에 나타나는 시각(새 알람이 들어오는 것을 보이려고 목이 뜬 뒤 조금 있다 나타나는 알람). */
  readonly visibleFromMs: number;
}

interface SeedSpec {
  readonly id: string;
  readonly ruleId: string;
  readonly severity: Severity;
  readonly scope: { readonly type: Alert['scope_type']; readonly id: string; readonly name: string | null; readonly siteId: number | null };
  readonly groups: readonly (readonly [string, string])[];
  readonly firstMs: number;
  readonly lastMs: number;
  readonly count: number;
  readonly fireCount: number;
  readonly handling: HandlingState;
  readonly condition: Alert['condition_state'];
  readonly assignee: string | null;
  readonly filter: unknown;
  readonly live?: boolean;
  readonly visibleFromMs?: number;
  readonly reason?: (typeof RESOLVE_REASONS)[number];
  readonly history?: readonly AlertActivity[];
  readonly notifications?: readonly NotificationRecord[];
}

function notification(channel: string, type: string, atMs: number, result: NotificationRecord['result'], latencyMs: number | null, attempt = 1, status: number | null = null, error: string | null = null): NotificationRecord {
  return { channel_id: channel, channel_type: type, event: 'alert.opened', at: iso(atMs), attempt, result, latency_ms: latencyMs, error_code: error, status_code: status };
}

export class AlertStore {
  private readonly records = new Map<string, AlertRecord>();
  private nextActivity = 1;
  private readonly events: () => readonly MockEvent[];
  mode: AlertSessionMode;
  /** 지금 세션의 계정(J34 — 계정 목이 로그인·로그아웃을 안다). 주면 `mode`보다 앞선다. `null`이면 세션 없음. */
  private readonly who: (() => MockUser | null) | undefined;
  /** 룰 설정 목(J41). 있으면 룰 하나를 그 저장소에서 본다(덮어쓰기가 적용된 값·사용자 룰). */
  private readonly ruleLookup: ((id: string) => AlertRule | null) | undefined;

  /**
   * @param startMs 목이 뜬 시각. 고정 알람의 시각은 여기서 잰다.
   * @param events 지금 목 로그(진행 중 사건 알람의 건수를 센다).
   */
  constructor(startMs: number, events: () => readonly MockEvent[], mode: AlertSessionMode = 'admin', who?: () => MockUser | null, ruleLookup?: (id: string) => AlertRule | null) {
    this.events = events;
    this.mode = mode;
    this.who = who;
    this.ruleLookup = ruleLookup;
    const min = 60_000;
    const kim = user('u-101');
    const lee = user('u-102');
    const root = user('u-100');
    const fw = { type: 'device' as const, id: String(INCIDENT.fwDeviceId), name: 'hq-fw-01', siteId: 0 };
    const ips = { type: 'device' as const, id: String(INCIDENT.ipsDeviceId), name: 'hq-ips-01', siteId: 0 };
    const act = (atMs: number, actor: Actor, kind: AlertActivity['kind'], from: string | null, to: string | null, memo: string | null = null): AlertActivity => ({
      id: `act-${this.nextActivity++}`,
      at: iso(atMs),
      actor,
      kind,
      from,
      to,
      memo,
    });
    const fwStart = INCIDENT_START_MS + 300;
    const seeds: SeedSpec[] = [
      {
        id: 'A-1044', ruleId: 'sys.ingest_backlog', severity: 'medium',
        scope: { type: 'process', id: 'ingest', name: 'ingest', siteId: null }, groups: [],
        firstMs: startMs + 20_000, lastMs: startMs + 20_000, count: 1, fireCount: 1, handling: 'new', condition: 'active', assignee: null, filter: null,
        visibleFromMs: startMs + 20_000,
        notifications: [notification('console', 'console', startMs + 20_400, 'delivered', 400)],
      },
      {
        id: 'A-1043', ruleId: 'ips.high_severity_attack', severity: 'high', scope: ips,
        groups: [['src_ip', INCIDENT.srcIp], ['dst_ip', INCIDENT.web]],
        firstMs: INCIDENT_START_MS + 90_400, lastMs: INCIDENT_START_MS + 90_400, count: 0, fireCount: 1, handling: 'new', condition: 'active', assignee: null,
        filter: { op: 'and', nodes: [intEq('device_id', INCIDENT.ipsDeviceId), strEq('action', 'detect'), ipEq('src_ip', INCIDENT.srcIp), ipEq('dst_ip', INCIDENT.web)] },
        live: true,
        notifications: [
          notification('console', 'console', INCIDENT_START_MS + 91_100, 'delivered', 700),
          notification('ch-webhook-chat', 'webhook', INCIDENT_START_MS + 93_400, 'failed', null, 1, null, 'timeout'),
          notification('ch-webhook-chat', 'webhook', INCIDENT_START_MS + 99_400, 'failed', null, 2, null, 'timeout'),
          notification('ch-webhook-chat', 'webhook', INCIDENT_START_MS + 130_400, 'failed', null, 3, null, 'timeout'),
        ],
      },
      {
        id: 'A-1042', ruleId: 'fw.mass_block_same_src', severity: 'high', scope: fw, groups: [['src_ip', INCIDENT.srcIp]],
        firstMs: fwStart, lastMs: fwStart, count: 0, fireCount: 1, handling: 'new', condition: 'active', assignee: null,
        filter: { op: 'and', nodes: [intEq('device_id', INCIDENT.fwDeviceId), strIn('action', ['deny', 'drop']), ipEq('src_ip', INCIDENT.srcIp)] },
        live: true,
        notifications: [
          notification('console', 'console', fwStart + 2_600, 'delivered', 600),
          notification('ch-mail-soc', 'email', fwStart + 3_800, 'delivered', 1_800, 1, 250),
          notification('ch-webhook-chat', 'webhook', fwStart + 4_100, 'delivered', 2_100, 1, 200),
        ],
      },
      {
        id: 'A-1041', ruleId: 'ddos.attack_start', severity: 'critical',
        scope: { type: 'device', id: '3', name: 'dc-ddos-01', siteId: 1 }, groups: [['dst_ip', '10.10.0.20']],
        firstMs: startMs - 17 * min, lastMs: startMs - 17 * min, count: 1, fireCount: 1, handling: 'assigned', condition: 'active', assignee: lee.id,
        filter: { op: 'and', nodes: [intEq('device_id', 3), strEq('attack_phase', 'start'), ipEq('dst_ip', '10.10.0.20')] },
        history: [act(startMs - 15 * min, actorOf(lee), 'state', 'new', 'acknowledged'), act(startMs - 15 * min + 500, actorOf(lee), 'assign', null, lee.id)],
        notifications: [notification('console', 'console', startMs - 17 * min + 900, 'delivered', 900), notification('ch-mail-soc', 'email', startMs - 17 * min + 2_000, 'delivered', 2_000, 1, 250)],
      },
      {
        id: 'A-1039', ruleId: 'ips.high_severity_attack', severity: 'high', scope: ips,
        groups: [['src_ip', '198.51.100.23'], ['dst_ip', '10.10.20.31']],
        firstMs: startMs - 56 * min, lastMs: startMs - 28 * min, count: 4, fireCount: 4, handling: 'acknowledged', condition: 'cleared', assignee: null,
        filter: { op: 'and', nodes: [intEq('device_id', 2), strEq('action', 'detect'), ipEq('src_ip', '198.51.100.23'), ipEq('dst_ip', '10.10.20.31')] },
        history: [act(startMs - 50 * min, actorOf(kim), 'state', 'new', 'acknowledged'), act(startMs - 26 * min, SYSTEM, 'condition', 'active', 'cleared')],
      },
      {
        id: 'A-1038', ruleId: 'sys.disk_low', severity: 'medium', scope: { type: 'process', id: 'server', name: 'server · /data', siteId: null }, groups: [],
        firstMs: startMs - 73 * min, lastMs: startMs - 60_000, count: 1, fireCount: 1, handling: 'acknowledged', condition: 'active', assignee: null, filter: null,
        history: [act(startMs - 70 * min, actorOf(root), 'state', 'new', 'acknowledged', '/data 87% — 다음 정기 점검 때 정리 예정')],
      },
      {
        id: 'A-1037', ruleId: 'sys.device_log_gap', severity: 'high', scope: { type: 'device', id: '3', name: 'dc-ddos-01', siteId: 1 }, groups: [],
        firstMs: startMs - 81 * min, lastMs: startMs - 81 * min, count: 1, fireCount: 1, handling: 'new', condition: 'active', assignee: null, filter: null,
      },
      {
        id: 'A-1036', ruleId: 'fw.mass_block_same_src', severity: 'high', scope: fw, groups: [['src_ip', '192.0.2.77']],
        firstMs: startMs - 88 * min, lastMs: startMs - 76 * min, count: 1_706, fireCount: 71, handling: 'resolved', condition: 'cleared', assignee: kim.id, reason: 'fixed',
        filter: { op: 'and', nodes: [intEq('device_id', 1), strIn('action', ['deny', 'drop']), ipEq('src_ip', '192.0.2.77')] },
        history: [
          act(startMs - 86 * min, actorOf(kim), 'assign', null, kim.id),
          act(startMs - 70 * min, actorOf(kim), 'state', 'assigned', 'resolved', '출발지 차단 정책 추가'),
        ],
      },
      {
        id: 'A-1035', ruleId: 'ips.high_severity_attack', severity: 'high', scope: ips, groups: [['src_ip', '198.51.100.61'], ['dst_ip', '10.10.20.15']],
        firstMs: startMs - 130 * min, lastMs: startMs - 130 * min + 3_000, count: 2, fireCount: 2, handling: 'resolved', condition: 'cleared', assignee: lee.id, reason: 'false_positive',
        filter: { op: 'and', nodes: [intEq('device_id', 2), strEq('action', 'detect'), ipEq('src_ip', '198.51.100.61'), ipEq('dst_ip', '10.10.20.15')] },
        history: [act(startMs - 120 * min, actorOf(lee), 'assign', null, lee.id), act(startMs - 110 * min, actorOf(lee), 'state', 'assigned', 'resolved', '취약점 점검 도구의 정상 점검')],
      },
    ];
    for (const seed of seeds) {
      const rule = RULES.find((candidate) => candidate.id === seed.ruleId) as AlertRule;
      const history = [...(seed.history ?? [])];
      const resolvedAt = history.find((entry) => entry.to === 'resolved');
      this.records.set(seed.id, {
        alert: {
          id: seed.id,
          tenant_id: 0,
          site_id: seed.scope.siteId,
          rule_id: rule.id,
          rule_version: rule.rule_version,
          rule_title: seed.ruleId.startsWith('ips.') ? `${rule.title} — ${seed.id === 'A-1035' ? 'Log4Shell 시도' : seed.id === 'A-1039' ? 'Apache Struts RCE 시도' : 'SQL Injection 시도'}` : rule.title,
          kind: rule.kind,
          severity: seed.severity,
          scope_type: seed.scope.type,
          scope_id: seed.scope.id,
          scope_name: seed.scope.name,
          group_values: seed.groups.map(([field, value]) => ({ field, value })),
          handling_state: seed.handling,
          condition_state: seed.condition,
          assignee: seed.assignee === null ? null : actorOf(user(seed.assignee)),
          count: seed.count,
          fire_count: seed.fireCount,
          reopen_count: 0,
          first_at: iso(seed.firstMs),
          last_at: iso(seed.lastMs),
          in_maintenance: false,
          late_evaluated: false,
          resolution:
            seed.reason === undefined || resolvedAt === undefined
              ? null
              : { reason: seed.reason, at: resolvedAt.at, by: resolvedAt.actor },
          parent_alert_id: null,
          updated_at: iso(seed.lastMs),
        },
        evidenceFilter: seed.filter,
        activities: history.reverse(),
        notifications: [...(seed.notifications ?? [])].reverse(),
        live: seed.live === true,
        visibleFromMs: seed.visibleFromMs ?? 0,
      });
    }
  }

  // ---------------------------------------------------------------- 세션

  private currentUser(): MockUser | null {
    if (this.who !== undefined) return this.who();
    if (this.mode === 'none') return null;
    return this.mode === 'readonly' ? user('u-103') : user('u-101');
  }

  /** 세션·알람 경로의 인증. 세션이 없으면 `401`. */
  requireSession(): MockUser {
    const me = this.currentUser();
    if (me === null) {
      throw new HttpProblem(401, 'urn:problem:common.unauthorized', '인증이 필요하다', '로그인 세션이 없다(목 MOCK_SESSION=none).');
    }
    return me;
  }

  private requireManage(): MockUser {
    const me = this.requireSession();
    if (!PERMISSIONS[me.kind].includes('change')) {
      throw new HttpProblem(403, 'urn:problem:common.forbidden', '권한이 없다', '알람 처리는 일반 관리자 이상이다(change — AC-R11).');
    }
    return me;
  }

  session(nowMs: number): SessionInfo {
    const me = this.requireSession();
    return {
      user: { id: me.id, login_id: me.login_id, display_name: me.display_name, email: `${me.login_id}@example.com`, kind: me.kind },
      permissions: [...PERMISSIONS[me.kind]],
      must_change_password: false,
      password_expires_at: null,
      kiosk: false,
      expires_at: iso(nowMs + 12 * 3_600_000),
      idle_timeout_seconds: 1_800,
    } as SessionInfo;
  }

  // ---------------------------------------------------------------- 조회

  /** 진행 중 사건 알람의 건수·마지막 시각·발동 횟수·조건을 목 로그에서 다시 센다. */
  private refresh(record: AlertRecord, nowMs: number): Alert {
    if (!record.live || record.evidenceFilter === null) return record.alert;
    const firstMs = Date.parse(record.alert.first_at);
    let count = 0;
    let lastMs = firstMs;
    for (const event of this.events()) {
      const recv = Date.parse(String(event['recv_time']));
      if (recv < firstMs || recv > nowMs) continue;
      if (!evaluateFilter(record.evidenceFilter, event)) continue;
      count += 1;
      if (recv > lastMs) lastMs = recv;
    }
    const alert = record.alert;
    alert.count = count;
    alert.last_at = iso(lastMs);
    alert.fire_count = 1 + Math.floor((lastMs - firstMs) / FIRE_EVERY_MS);
    const cleared = nowMs - lastMs > CLEAR_AFTER_MS;
    if (cleared && alert.condition_state === 'active') {
      alert.condition_state = 'cleared';
      record.activities.unshift({ id: `act-${this.nextActivity++}`, at: iso(lastMs + CLEAR_AFTER_MS), actor: SYSTEM, kind: 'condition', from: 'active', to: 'cleared', memo: null });
    }
    alert.updated_at = alert.updated_at > alert.last_at ? alert.updated_at : alert.last_at;
    return alert;
  }

  private record(id: string, nowMs: number): AlertRecord {
    if (!/^[A-Za-z0-9_-]{1,64}$/.test(id)) throw badRequest('alertId 모양이 아니다.', [{ pointer: '/alertId', reason: 'AlertId 규칙' }]);
    const found = this.records.get(id);
    if (found === undefined || found.visibleFromMs > nowMs) throw notFound(`알람 "${id}"가 없다.`);
    return found;
  }

  list(params: URLSearchParams, nowMs: number): { alerts: Alert[]; page: { has_more: boolean; next_cursor: string | null } } {
    const me = this.requireSession();
    const states = params.getAll('handling_state');
    for (const state of states) if (!HANDLING_STATES.includes(state as HandlingState)) throw badRequest(`handling_state 값이 아니다: ${state.slice(0, 32)}`);
    const severities = params.getAll('severity');
    for (const severity of severities) if (!(severity in SEVERITY_RANK)) throw badRequest(`severity 값이 아니다: ${severity.slice(0, 32)}`);
    // 룰 종류(`kind`)·룰(`rule_id`) — 위젯 알람 원천(spec/content README §4.35)이 유형 탭에서 룰로 고른다.
    const kinds = params.getAll('kind');
    for (const kind of kinds) if (!['realtime', 'periodic', 'health'].includes(kind)) throw badRequest(`kind 값이 아니다: ${kind.slice(0, 32)}`);
    const ruleId = params.get('rule_id');
    // FC1: 장비 유형 코드 — 룰 `applies_to`를 코드로 풀어 겹치는 룰의 알람만. `"*"` 룰·풀 수 없는 룰은 들지 않는다(alerting.yaml).
    const rawTypes = params.getAll('device_type_code');
    const types = new Set(rawTypes.map(Number));
    if (rawTypes.length > 16 || [...types].some((code) => !Number.isInteger(code) || code < 1 || code > 4_294_967_295)) {
      throw badRequest('device_type_code는 1 이상의 정수, 16개까지다.');
    }
    const ruleMatchesTypes = (id: string): boolean => {
      const applies = (this.ruleLookup?.(id) ?? RULES.find((candidate) => candidate.id === id))?.applies_to;
      if (applies === undefined || applies === '*') return false;
      const codes = applies.map(deviceTypeCodeOf);
      return codes.every((code) => code !== null) && codes.some((code) => code !== null && types.has(code));
    };
    const condition = params.get('condition_state');
    if (condition !== null && condition !== 'active' && condition !== 'cleared') throw badRequest('condition_state는 active·cleared 중 하나다.');
    const sort = params.get('sort') ?? 'severity';
    if (!['severity', 'last_at', 'first_at'].includes(sort)) throw badRequest('sort는 severity·last_at·first_at 중 하나다.');
    const limitRaw = params.get('limit');
    const limit = limitRaw === null ? 100 : Number(limitRaw);
    if (!Number.isInteger(limit) || limit < 1 || limit > 1000) throw badRequest('limit은 1~1000의 정수다.');
    const cursor = params.get('cursor');
    const offset = cursor === null ? 0 : Number(Buffer.from(cursor, 'base64url').toString('utf8'));
    if (!Number.isInteger(offset) || offset < 0) throw new HttpProblem(400, 'urn:problem:common.bad-request', '잘못된 요청', '커서가 손상됐다.');
    const assigneeRaw = params.get('assignee');
    const assignee = assigneeRaw === 'me' ? me.id : assigneeRaw;
    const from = params.get('from');
    const to = params.get('to');
    // 대상(alerting.yaml `scope_type`·`scope_id` — 함께만 뜻이 있다). 장비 상세의 "최근 알람"이 쓴다(J43).
    const scopeType = params.get('scope_type');
    const scopeId = params.get('scope_id');
    if (scopeType !== null && !['tenant', 'site', 'device', 'listener', 'process', 'log_type', 'channel', 'report'].includes(scopeType)) throw badRequest(`scope_type 값이 아니다: ${scopeType.slice(0, 32)}`);
    if (scopeId !== null && scopeId.length > 128) throw badRequest('scope_id는 128자까지다.');

    const rows = [...this.records.values()]
      .filter((record) => record.visibleFromMs <= nowMs)
      .map((record) => this.refresh(record, nowMs))
      .filter((alert) => states.length === 0 || states.includes(alert.handling_state))
      .filter((alert) => severities.length === 0 || severities.includes(alert.severity))
      .filter((alert) => condition === null || alert.condition_state === condition)
      .filter((alert) => kinds.length === 0 || kinds.includes(alert.kind))
      .filter((alert) => ruleId === null || alert.rule_id === ruleId)
      .filter((alert) => types.size === 0 || ruleMatchesTypes(alert.rule_id))
      .filter((alert) => assignee === null || alert.assignee?.id === assignee)
      .filter((alert) => scopeType === null || (alert.scope_type === scopeType && (scopeId === null || alert.scope_id === scopeId)))
      .filter((alert) => from === null || alert.last_at >= from)
      .filter((alert) => to === null || alert.last_at < to)
      .sort((a, b) =>
        sort === 'severity'
          ? SEVERITY_RANK[b.severity] - SEVERITY_RANK[a.severity] || b.last_at.localeCompare(a.last_at)
          : sort === 'first_at'
            ? b.first_at.localeCompare(a.first_at)
            : b.last_at.localeCompare(a.last_at),
      );
    const page = rows.slice(offset, offset + limit);
    const hasMore = offset + page.length < rows.length;
    return {
      alerts: page.map((alert) => structuredClone(alert)),
      page: { has_more: hasMore, next_cursor: hasMore ? Buffer.from(String(offset + page.length)).toString('base64url') : null },
    };
  }

  /**
   * 기간 알람 요약(FX12, alerting.yaml `summarizeAlerts`): `[from, to)`에 생긴(first_at)·해결한(resolution.at)·기간 끝에 남은 알람과
   * 해결한 알람의 평균 처리 시간(초, 없으면 null). 실제 server와 같은 뜻 — 알람의 지금 값으로 센다. 인자 검사도 같다.
   */
  summary(params: URLSearchParams, nowMs: number): { from: string; to: string; raised: number; resolved: number; open_at_end: number; mean_resolve_seconds: number | null } {
    this.requireSession();
    const fromText = params.get('from');
    const toText = params.get('to');
    if (fromText === null || toText === null) throw badRequest('from·to가 필요하다(기간 요약은 기간이 필수다).');
    const fromMs = Date.parse(fromText);
    const toMs = Date.parse(toText);
    if (!Number.isFinite(fromMs) || !Number.isFinite(toMs)) throw badRequest('from·to는 RFC 3339 시각이다.');
    if (toMs <= fromMs) throw badRequest('to는 from보다 뒤다.');
    if (toMs - fromMs > 400 * 86_400_000) throw badRequest('기간은 400일 이하다.');
    const kinds = params.getAll('kind');
    for (const kind of kinds) if (!['realtime', 'periodic', 'health'].includes(kind)) throw badRequest(`kind 값이 아니다: ${kind.slice(0, 32)}`);
    // 장비 유형은 목록과 같은 규칙(FC1) — 목록 함수의 거르기를 그대로 쓰려고 그 인자만 넘겨 모든 알람을 받는다.
    const scoped = new URLSearchParams();
    for (const code of params.getAll('device_type_code')) scoped.append('device_type_code', code);
    for (const kind of kinds) scoped.append('kind', kind);
    scoped.set('limit', '1000');
    const alerts = this.list(scoped, nowMs).alerts;
    let raised = 0;
    let resolved = 0;
    let open = 0;
    let handled = 0;
    for (const alert of alerts) {
      const firstMs = Date.parse(alert.first_at);
      const resolvedMs = alert.resolution === null || alert.resolution === undefined ? null : Date.parse(alert.resolution.at);
      if (firstMs >= fromMs && firstMs < toMs) raised += 1;
      if (resolvedMs !== null && resolvedMs >= fromMs && resolvedMs < toMs) {
        resolved += 1;
        handled += Math.max(0, resolvedMs - firstMs) / 1000;
      }
      if (firstMs < toMs && (resolvedMs === null || resolvedMs >= toMs)) open += 1;
    }
    return { from: new Date(fromMs).toISOString(), to: new Date(toMs).toISOString(), raised, resolved, open_at_end: open, mean_resolve_seconds: resolved === 0 ? null : handled / resolved };
  }

  detail(id: string, nowMs: number): AlertDetail {
    this.requireSession();
    const record = this.record(id, nowMs);
    const alert = this.refresh(record, nowMs);
    const firstMs = Date.parse(alert.first_at);
    const lastMs = Date.parse(alert.last_at);
    return structuredClone({
      ...alert,
      evidence: {
        time_range: { from: iso(firstMs), to: iso(lastMs + 1000), field: 'recv_time' },
        filter: record.evidenceFilter as AlertDetail['evidence']['filter'],
      },
      activities: record.activities.slice(0, 200),
      activities_total: record.activities.length,
      notifications: record.notifications.slice(0, 50),
      caution: this.caution(alert, firstMs, lastMs + 1000),
    });
  }

  /** alerting.yaml AlertCaution: 근거 범위(기간·대상·묶음 키)에서 주의 질문 조건으로 센다. 보일 조건 미만이면 `null`. */
  private caution(alert: Alert, fromMs: number, toMs: number): AlertDetail['caution'] {
    const question = CAUTIONS[alert.rule_id];
    if (question === undefined) return null;
    const from = Math.max(fromMs, toMs - CAUTION_MAX_RANGE_MS);
    const nodes: unknown[] = [question.filter];
    if (alert.scope_type === 'device') nodes.push(intEq('device_id', Number(alert.scope_id)));
    for (const group of alert.group_values) nodes.push(group.field.endsWith('_ip') ? ipEq(group.field, group.value) : strEq(group.field, group.value));
    const filter = { op: 'and', nodes };
    let count = 0;
    for (const event of this.events()) {
      const recv = Date.parse(String(event['recv_time']));
      if (recv >= from && recv < toMs && evaluateFilter(filter, event)) count += 1;
    }
    if (count < question.countGte) return null;
    return {
      text: question.text.replace('{count}', count.toLocaleString('en-US')),
      count,
      time_range: { from: iso(from), to: iso(toMs), field: 'recv_time' },
      filter: filter as NonNullable<AlertDetail['caution']>['filter'],
    };
  }

  rule(id: string): AlertRule {
    this.requireSession();
    const found = this.ruleLookup?.(id) ?? RULES.find((candidate) => candidate.id === id);
    if (found === undefined) throw notFound(`룰 "${id.slice(0, 128)}"이 없다.`);
    return structuredClone(found);
  }

  // ---------------------------------------------------------------- 처리

  private activity(record: AlertRecord, nowMs: number, actor: Actor, kind: AlertActivity['kind'], from: string | null, to: string | null, memo: string | null): AlertActivity {
    const entry: AlertActivity = { id: `act-${this.nextActivity++}`, at: iso(nowMs), actor, kind, from, to, memo };
    record.activities.unshift(entry);
    record.alert.updated_at = iso(nowMs);
    return entry;
  }

  private invalid(alert: Alert, action: string): HttpProblem {
    return new HttpProblem(409, 'urn:problem:data.alerting.invalid-transition', '할 수 없는 전이다', `처리 상태 ${alert.handling_state}에서 ${action}을 할 수 없다.`);
  }

  transition(id: string, action: string, body: unknown, nowMs: number): { status: number; body: unknown } {
    const me = this.requireManage();
    const record = this.record(id, nowMs);
    const alert = this.refresh(record, nowMs);
    const input = (body ?? {}) as Record<string, unknown>;
    if (typeof input !== 'object' || Array.isArray(input)) throw badRequest('본문이 객체가 아니다.');
    const memo = readMemo(input['memo'], '/memo');
    const actor = actorOf(me);
    switch (action) {
      case 'ack': {
        if (alert.handling_state === 'resolved') throw this.invalid(alert, 'ack');
        if (alert.handling_state === 'new') {
          alert.handling_state = 'acknowledged';
          this.activity(record, nowMs, actor, 'state', 'new', 'acknowledged', memo);
        }
        return { status: 200, body: structuredClone(alert) };
      }
      case 'assign': {
        const raw = input['assignee'];
        if (typeof raw !== 'string' || raw.length === 0 || raw.length > 128) throw badRequest('assignee는 1~128자 문자열이다.', [{ pointer: '/assignee', reason: '필수' }]);
        const target = raw === 'me' ? me : USERS.find((candidate) => candidate.id === raw);
        if (target === undefined || !PERMISSIONS[target.kind].includes('change')) {
          throw new HttpProblem(422, 'urn:problem:data.alerting.invalid-assignee', '담당자로 지정할 수 없다', '없는 사용자이거나 알람을 처리할 권한이 없다.');
        }
        if (alert.handling_state === 'resolved') throw this.invalid(alert, 'assign');
        if (alert.handling_state === 'assigned' && alert.assignee?.id === target.id) return { status: 200, body: structuredClone(alert) };
        const before = alert.assignee?.id ?? null;
        alert.handling_state = 'assigned';
        alert.assignee = actorOf(target);
        this.activity(record, nowMs, actor, 'assign', before, target.id, memo);
        return { status: 200, body: structuredClone(alert) };
      }
      case 'resolve': {
        const reason = input['reason'];
        if (typeof reason !== 'string' || !(RESOLVE_REASONS as readonly string[]).includes(reason)) {
          throw badRequest('reason은 fixed·false_positive·planned·other 중 하나다(auto는 보낼 수 없다).', [{ pointer: '/reason', reason: '열거 값' }]);
        }
        if (alert.handling_state === 'resolved') throw this.invalid(alert, 'resolve');
        const before = alert.handling_state;
        alert.handling_state = 'resolved';
        alert.resolution = { reason: reason as (typeof RESOLVE_REASONS)[number], at: iso(nowMs), by: actor };
        this.activity(record, nowMs, actor, 'state', before, 'resolved', memo);
        return { status: 200, body: structuredClone(alert) };
      }
      case 'reopen': {
        if (alert.handling_state !== 'resolved') throw this.invalid(alert, 'reopen');
        alert.handling_state = 'new';
        alert.reopen_count += 1;
        alert.resolution = null;
        this.activity(record, nowMs, actor, 'state', 'resolved', 'new', memo);
        return { status: 200, body: structuredClone(alert) };
      }
      case 'memos': {
        const text = readMemo(input['text'], '/text');
        if (text === null) throw badRequest('text는 1~4096자 문자열이다.', [{ pointer: '/text', reason: '필수' }]);
        return { status: 201, body: structuredClone(this.activity(record, nowMs, actor, 'memo', null, null, text)) };
      }
      default:
        throw notFound(`알람 처리 "${action.slice(0, 32)}"는 없다.`);
    }
  }
}

function readMemo(value: unknown, pointer: string): string | null {
  if (value === undefined) return null;
  if (typeof value !== 'string' || value.length === 0) throw badRequest('메모는 1자 이상 문자열이다.', [{ pointer, reason: 'minLength 1' }]);
  if (value.length > 4096) {
    throw new HttpProblem(413, 'urn:problem:common.payload-too-large', '본문이 너무 크다', '메모 상한은 4096자다.');
  }
  return value;
}
