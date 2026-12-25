/**
 * 로그 전송 목 (spec/openapi/forwarding.yaml, S27) — 규칙 관리·미리 보기·테스트 전송·상태. J34.
 *
 * - 씨앗 규칙 4개가 상태를 고루 보인다: 전송 중 · 따라잡는 중 · 다시 연결 중(잃은 구간 1개) · 꺼 둠(보류가 오른다, FW-R13).
 * - 상한·거절은 명세대로: 켜진 규칙 8개(`422 data.forwarding.rule-limit`), 범위 조건 연산 FW-D8 밖(`422 data.forwarding.unsupported-filter`),
 *   테스트 전송 사용자 × 대상 5초에 1번(`429`).
 * - 미리 보기는 목 로그에서 범위에 맞는 최근 레코드로 메시지 3건을 **형식대로** 만든다. 목 로그는 표본이라 건수·EPS는 어플라이언스 1대의
 *   전형적인 수신량(12,000 EPS)에 맞춘 비율로 늘린다 — 화면의 숫자 모양을 보려는 값이지 측정값이 아니다.
 * - 테스트 전송은 실제로 연결하지 않는다. 주소 모양으로 실패를 재현한다: `*.invalid` 이름 풀이 실패, 포트 1 거부, `192.0.2.2` 시간 초과,
 *   TLS인데 이름에 `selfsigned`가 있고 CA가 없으면 인증서 검증 실패.
 * - 시나리오(`MOCK_FORWARDING`): `empty`(규칙 없음), `down`(forwarder 응답 없음 — 미리 보기·테스트 `503`, 상태 지표 `null`).
 * - 값은 전부 가짜다(사설·문서용 대역, example.com).
 */
import type { ForwardingComponents } from '@web/api-client';
import { HttpProblem, badRequest, notFound } from './problems.ts';
import type { MockEvent } from './log-store.ts';
import { evaluateFilter } from './ir-filter.ts';
import { DEVICE_TYPES } from './registry.ts';

type S = ForwardingComponents['schemas'];
type ForwardRule = S['ForwardRule'];
type ForwardRuleMetrics = S['ForwardRuleMetrics'];

export type ForwardingMode = 'normal' | 'empty' | 'down';
export const FORWARDING_MODES: readonly ForwardingMode[] = ['normal', 'empty', 'down'];

const MAX_ENABLED = 8;
const APPLIANCE_EPS = 12_000;
const SCAN_SECONDS = 60;
const MIN = 60_000;
const iso = (ms: number): string => new Date(ms).toISOString();

/** FW-D8: 범위 조건에서 쓸 수 있는 연산. 문자열 무늬(정규식·와일드카드·contains)는 없다. */
const ALLOWED_OPS: ReadonlySet<string> = new Set(['and', 'or', 'not', 'eq', 'ne', 'in', 'lt', 'lte', 'gt', 'gte', 'range', 'exists']);
const MAX_SCOPE_NODES = 64;

/** 규칙마다 상태를 꾸미는 씨앗(목 전용). */
interface Behaviour {
  readonly kind: 'sending' | 'catching_up' | 'reconnecting' | 'paused';
  readonly baseEps: number;
  readonly sinceMs?: number;
  readonly holdRatio?: number;
  readonly gapRecords?: number;
}

interface RuleRecord {
  rule: ForwardRule;
  behaviour: Behaviour;
}

const DEFAULT_PORT: Readonly<Record<'udp' | 'tcp' | 'tls', number>> = { udp: 514, tcp: 514, tls: 6514 };

function deviceTypeIn(codes: readonly number[]): Record<string, unknown> {
  return { op: 'in', field: 'device_type', values: codes.map((value) => ({ type: 'int32', value })) };
}

export class ForwardingStore {
  private readonly rules = new Map<number, RuleRecord>();
  private nextId = 10;
  private revision = 41;
  private readonly lastTest = new Map<string, number>();

  constructor(
    startMs: number,
    readonly mode: ForwardingMode,
    private readonly events: () => readonly MockEvent[],
  ) {
    if (mode === 'empty') return;
    const seed = (rule: Omit<ForwardRule, 'tenant_id' | 'consumer' | 'created_at' | 'created_by' | 'updated_at' | 'updated_by'>, behaviour: Behaviour, agoDays: number): void => {
      const created = iso(startMs - agoDays * 86_400_000);
      this.rules.set(rule.rule_id, {
        rule: { ...rule, tenant_id: 0, consumer: `forward-${rule.rule_id}`, created_at: created, created_by: 'u-101', updated_at: created, updated_by: 'u-101' },
        behaviour,
      });
    };
    const fwCode = DEVICE_TYPES.find((type) => type.name === 'NGFW')?.code ?? 1;
    const ipsCode = DEVICE_TYPES.find((type) => type.name === 'IPS')?.code ?? 5;
    const ddosCode = DEVICE_TYPES.find((type) => type.name === 'DDOS')?.code ?? 4;
    seed(
      { rule_id: 3, name: 'SIEM 전체 전송', enabled: true, stream: 'received', dest: { host: '10.0.5.20', port: 514, protocol: 'tcp' }, scope: null, format: { kind: 'raw' }, advanced: { framing: 'lf', max_message_bytes: 65_536, catchup_max_eps: 0 } },
      { kind: 'sending', baseEps: 9_120 },
      12,
    );
    seed(
      { rule_id: 5, name: 'IPS → 보안관제 JSON', enabled: true, stream: 'received', dest: { host: '10.0.6.30', port: 5514, protocol: 'tcp' }, scope: deviceTypeIn([ipsCode]), format: { kind: 'json', json: { include_raw: false } }, advanced: { framing: 'lf', max_message_bytes: 65_536, catchup_max_eps: 0 } },
      { kind: 'catching_up', baseEps: 1_420, holdRatio: 0.06 },
      6,
    );
    seed(
      { rule_id: 7, name: 'DDoS → SOC syslog TLS', enabled: true, stream: 'received', dest: { host: 'soc.example.com', port: 6514, protocol: 'tls', tls: { server_name: null, ca_pem: null, client_key_set: false } }, scope: deviceTypeIn([ddosCode, fwCode]), format: { kind: 'syslog', syslog: { rfc: '5424', facility: 16 } }, advanced: { framing: 'octet', max_message_bytes: 65_536, catchup_max_eps: 0 } },
      { kind: 'reconnecting', baseEps: 3_180, sinceMs: startMs - 4 * MIN, holdRatio: 0.02, gapRecords: 11_400_000 },
      3,
    );
    seed(
      { rule_id: 8, name: '백업 수집 UDP', enabled: false, stream: 'received', dest: { host: '192.168.50.10', port: 514, protocol: 'udp' }, scope: null, format: { kind: 'raw' }, advanced: { max_message_bytes: 8_192, catchup_max_eps: 0 } },
      { kind: 'paused', baseEps: 0, sinceMs: startMs - 8 * MIN, holdRatio: 0.12 },
      20,
    );
  }

  // ---------------------------------------------------------------- 규칙

  list(): S['ForwardRuleListResponse'] {
    return { max_enabled_rules: MAX_ENABLED, rules: [...this.rules.values()].map((record) => structuredClone(record.rule)).sort((a, b) => a.rule_id - b.rule_id) };
  }

  get(ruleId: number): ForwardRule {
    return structuredClone(this.find(ruleId).rule);
  }

  create(body: unknown, actorId: string, nowMs: number): ForwardRule {
    const spec = readSpec(body);
    if (spec.enabled && this.enabledCount() >= MAX_ENABLED) throw ruleLimit();
    const id = this.nextId++;
    const rule: ForwardRule = { ...spec, rule_id: id, tenant_id: 0, consumer: `forward-${id}`, created_at: iso(nowMs), created_by: actorId, updated_at: iso(nowMs), updated_by: actorId };
    const eps = Math.round(this.estimate(spec.scope).eps);
    this.rules.set(id, { rule, behaviour: spec.enabled ? { kind: 'sending', baseEps: eps } : { kind: 'paused', baseEps: 0, sinceMs: nowMs, holdRatio: 0 } });
    this.revision += 1;
    return structuredClone(rule);
  }

  update(ruleId: number, body: unknown, actorId: string, nowMs: number): ForwardRule {
    const record = this.find(ruleId);
    const spec = readSpec(body);
    if (spec.enabled && !record.rule.enabled && this.enabledCount() >= MAX_ENABLED) throw ruleLimit();
    record.rule = { ...record.rule, ...spec, updated_at: iso(nowMs), updated_by: actorId };
    if (!spec.enabled) record.behaviour = { kind: 'paused', baseEps: 0, sinceMs: nowMs, holdRatio: record.behaviour.holdRatio ?? 0 };
    else if (record.behaviour.kind === 'paused') record.behaviour = { kind: 'catching_up', baseEps: Math.round(this.estimate(spec.scope).eps), holdRatio: record.behaviour.holdRatio ?? 0 };
    this.revision += 1;
    return structuredClone(record.rule);
  }

  remove(ruleId: number): void {
    this.find(ruleId);
    this.rules.delete(ruleId);
    this.revision += 1;
  }

  setEnabled(ruleId: number, enabled: boolean, actorId: string, nowMs: number): ForwardRule {
    const record = this.find(ruleId);
    if (record.rule.enabled === enabled) return structuredClone(record.rule);
    if (enabled && this.enabledCount() >= MAX_ENABLED) throw ruleLimit();
    record.rule = { ...record.rule, enabled, updated_at: iso(nowMs), updated_by: actorId };
    record.behaviour = enabled
      ? { kind: 'catching_up', baseEps: Math.round(this.estimate(record.rule.scope ?? null).eps) || 500, holdRatio: record.behaviour.holdRatio ?? 0 }
      : { kind: 'paused', baseEps: 0, sinceMs: nowMs, holdRatio: record.behaviour.holdRatio ?? 0 };
    this.revision += 1;
    return structuredClone(record.rule);
  }

  // ---------------------------------------------------------------- 상태

  status(nowMs: number): S['ForwardingStatus'] {
    const down = this.mode === 'down';
    return {
      server_revision: this.revision,
      forwarders: [
        {
          process: 'forwarder',
          applied_revision: down ? null : this.revision,
          state: down ? 'unknown' : 'in_sync',
          last_poll_at: down ? null : iso(nowMs - 2_000),
          last_report_at: down ? null : iso(nowMs - 2_000),
          last_error: null,
        },
      ],
      orphan_consumers: [],
      rules: [...this.rules.values()]
        .sort((a, b) => a.rule.rule_id - b.rule.rule_id)
        .map((record) => ({
          rule_id: record.rule.rule_id,
          enabled: record.rule.enabled ?? true,
          collect_status: down ? 'unreachable' : 'ok',
          apply_error: null,
          metrics: down ? null : metricsOf(record, nowMs),
        })),
    };
  }

  // ---------------------------------------------------------------- 미리 보기·테스트

  preview(body: unknown): S['ForwardPreviewResult'] {
    this.requireForwarder();
    const spec = readSpec(asObject(body)['rule']);
    const estimate = this.estimate(spec.scope);
    const protocol = spec.dest.protocol ?? 'tcp';
    const framing = protocol === 'udp' ? null : (spec.advanced?.framing ?? (protocol === 'tls' ? 'octet' : 'lf'));
    const limit = spec.advanced?.max_message_bytes ?? (protocol === 'udp' ? 8_192 : 65_536);
    const samples = estimate.samples.map((event, at) => {
      const message = formatMessage(event, spec.format ?? { kind: 'raw' }, 880_210 + at);
      const size = Buffer.byteLength(message);
      return { message, size_bytes: Math.min(size, limit), truncated: size > limit, sanitized: false, received_at: typeof event['recv_time'] === 'string' ? event['recv_time'] : undefined };
    });
    const notices: string[] = [];
    if ((spec.format?.kind ?? 'raw') === 'raw') notices.push('source_is_appliance');
    if (protocol === 'udp') notices.push('udp_best_effort');
    if (framing === 'lf') notices.push('lf_sanitizes');
    const avg = samples.length === 0 ? 0 : samples.reduce((sum, sample) => sum + sample.size_bytes, 0) / samples.length;
    return {
      scanned_seconds: SCAN_SECONDS,
      scanned_records: APPLIANCE_EPS * SCAN_SECONDS,
      matched_records: Math.round(estimate.eps * SCAN_SECONDS),
      estimated_eps: Math.round(estimate.eps),
      estimated_bytes_per_sec: Math.round(estimate.eps * avg),
      samples: samples.map((sample) => (sample.received_at === undefined ? { message: sample.message, size_bytes: sample.size_bytes, truncated: sample.truncated, sanitized: sample.sanitized } : sample)),
      notices,
    };
  }

  test(body: unknown, actorId: string, nowMs: number): S['ForwardTestResult'] {
    this.requireForwarder();
    const spec = readSpec(asObject(body)['rule']);
    const protocol = spec.dest.protocol ?? 'tcp';
    const port = spec.dest.port ?? DEFAULT_PORT[protocol];
    const key = `${actorId}|${spec.dest.host}:${port}`;
    const last = this.lastTest.get(key);
    if (last !== undefined && nowMs - last < 5_000) {
      throw new HttpProblem(429, 'urn:problem:common.rate-limited', '테스트 전송은 5초에 한 번이다', '같은 대상에는 5초 뒤 다시 보낸다.');
    }
    this.lastTest.set(key, nowMs);
    const fail = (category: string, message: string, latency: number): S['ForwardTestResult'] => ({ attempted_at: iso(nowMs), result: 'failed', category, message, latency_ms: latency, messages_sent: 0 });
    const host = spec.dest.host.toLowerCase();
    if (host.endsWith('.invalid')) return fail('dns', `이름을 풀 수 없다: ${spec.dest.host}`, 40);
    if (port === 1) return fail('connect_refused', `${spec.dest.host}:${port}이(가) 연결을 거부했다 — 그 포트에서 듣고 있지 않다`, 3);
    if (host === '192.0.2.2') return fail('timeout', `${spec.dest.host}:${port}에 5초 안에 연결하지 못했다 — 사이 방화벽·경로를 본다`, 5_000);
    if (protocol === 'tls' && host.includes('selfsigned') && (spec.dest.tls?.ca_pem ?? null) === null) {
      return fail('tls', '인증서 발급자를 모른다 — 자체 서명이면 CA를 올린다 (받은 인증서: CN=selfsigned.example.com, 발급자 같음)', 30);
    }
    return {
      attempted_at: iso(nowMs),
      result: 'ok',
      category: null,
      message: protocol === 'udp' ? 'UDP로 보냈다 — 도착은 확인할 수 없다' : null,
      latency_ms: protocol === 'tls' ? 38 : 12,
      messages_sent: 4,
    };
  }

  private requireForwarder(): void {
    if (this.mode === 'down') {
      throw new HttpProblem(503, 'urn:problem:data.forwarding.forwarder-unavailable', 'forwarder가 응답하지 않는다', '미리 보기·테스트를 할 수 없다. 저장은 되지만 forwarder가 돌아올 때까지 보내지 않는다.');
    }
  }

  private enabledCount(): number {
    return [...this.rules.values()].filter((record) => record.rule.enabled !== false).length;
  }

  private find(ruleId: number): RuleRecord {
    const record = this.rules.get(ruleId);
    if (record === undefined) throw notFound(`전송 규칙 ${ruleId}이 없다.`);
    return record;
  }

  /** 범위에 맞는 비율 → 예상 EPS와 미리 보기 표본(최근 순 3건). */
  private estimate(scope: Record<string, unknown> | null): { readonly eps: number; readonly samples: readonly MockEvent[] } {
    const recent = [...this.events()].sort((a, b) => String(b['recv_time'] ?? '').localeCompare(String(a['recv_time'] ?? ''))).slice(0, 2_000);
    if (recent.length === 0) return { eps: 0, samples: [] };
    const matched = scope === null ? recent : recent.filter((event) => evaluateFilter(scope as never, event));
    return { eps: (APPLIANCE_EPS * matched.length) / recent.length, samples: matched.slice(0, 3) };
  }
}

function ruleLimit(): HttpProblem {
  return new HttpProblem(422, 'urn:problem:data.forwarding.rule-limit', `켜진 규칙은 ${MAX_ENABLED}개까지다`, '다른 규칙을 끄거나 꺼 둔 채로 저장한다(FW-D4).');
}

function metricsOf(record: RuleRecord, nowMs: number): ForwardRuleMetrics {
  const b = record.behaviour;
  const wobble = 1 + 0.04 * Math.sin(nowMs / 7_000 + record.rule.rule_id);
  const base: ForwardRuleMetrics = {
    rule_id: record.rule.rule_id,
    state: b.kind,
    eps: 0,
    bytes_per_sec: 0,
    e2e_latency_p95_ms: null,
    lag_records: 0,
    lag_seconds: 0,
    hold_ratio: b.holdRatio ?? 0,
    sent_records_total: Math.round(b.baseEps * 86_400 * 3),
    sent_bytes_total: Math.round(b.baseEps * 86_400 * 3 * 410),
    send_errors_total: 0,
    filtered_records_total: Math.round(APPLIANCE_EPS * 86_400 * 3 - b.baseEps * 86_400 * 3),
    truncated_records_total: 0,
    sanitized_records_total: 0,
    gaps_total: 0,
    gaps: [],
    disconnected_since: null,
    last_error: null,
    last_error_at: null,
  };
  if (b.kind === 'sending') {
    return { ...base, eps: Math.round(b.baseEps * wobble), bytes_per_sec: Math.round(b.baseEps * wobble * 410), e2e_latency_p95_ms: 820 };
  }
  if (b.kind === 'catching_up') {
    return { ...base, eps: Math.round(b.baseEps * 3 * wobble), bytes_per_sec: Math.round(b.baseEps * 3 * 410), e2e_latency_p95_ms: 95_000, lag_records: 512_000, lag_seconds: 360 };
  }
  if (b.kind === 'paused') {
    const since = b.sinceMs ?? nowMs;
    return { ...base, state: 'paused', lag_seconds: Math.round((nowMs - since) / 1000), lag_records: Math.round(((nowMs - since) / 1000) * 400) };
  }
  // reconnecting: 끊긴 시각부터 적체가 쌓인다. 잃은 구간 하나(한도를 넘었던 예전 끊김).
  const since = b.sinceMs ?? nowMs;
  const lagSeconds = Math.round((nowMs - since) / 1000);
  const gapFrom = nowMs - 30 * 3_600_000;
  const gaps =
    b.gapRecords === undefined
      ? []
      : [{ from_offset: 41_200_000, to_offset: 41_200_000 + b.gapRecords, records: b.gapRecords, from_time: iso(gapFrom), to_time: iso(gapFrom + 58 * MIN + 38_000), detected_at: iso(gapFrom + 5 * 3_600_000), generation: '0f3c9a1e5b7d4c2a8e6f1b3d5c7a9e0b' }];
  return {
    ...base,
    state: 'reconnecting',
    disconnected_since: iso(since),
    lag_seconds: lagSeconds,
    lag_records: lagSeconds * b.baseEps,
    hold_ratio: Math.min(1, (b.holdRatio ?? 0) + lagSeconds / (4 * 3_600)),
    send_errors_total: Math.round(lagSeconds / 5),
    last_error: 'connect_refused: 연결할 수 없다',
    last_error_at: iso(nowMs - 3_000),
    gaps,
    gaps_total: gaps.length,
  };
}

function asObject(body: unknown): Record<string, unknown> {
  if (typeof body !== 'object' || body === null || Array.isArray(body)) throw badRequest('본문은 JSON 객체다.');
  return body as Record<string, unknown>;
}

/** 범위 조건의 연산을 FW-D8로 거른다. 정규식·와일드카드·contains 등은 `422`. */
function checkScope(node: unknown, pointer: string, counter: { n: number }): void {
  const record = asObject(node);
  counter.n += 1;
  if (counter.n > MAX_SCOPE_NODES) throw unsupportedFilter(pointer, `범위 조건 노드는 ${MAX_SCOPE_NODES}개까지다`);
  const op = record['op'];
  if (typeof op !== 'string' || !ALLOWED_OPS.has(op)) {
    throw unsupportedFilter(pointer, `범위 조건에서 쓸 수 없는 연산이다: ${String(op).slice(0, 32)} — 쓸 수 있는 연산: ${[...ALLOWED_OPS].join(' ')}`);
  }
  const nodes = record['nodes'];
  if (Array.isArray(nodes)) nodes.forEach((child, at) => checkScope(child, `${pointer}/nodes/${at}`, counter));
  if (record['node'] !== undefined) checkScope(record['node'], `${pointer}/node`, counter);
  const values = record['values'];
  if (Array.isArray(values) && values.length > 1_000) throw unsupportedFilter(pointer, 'in 값은 1,000개까지다');
}

function unsupportedFilter(pointer: string, reason: string): HttpProblem {
  return new HttpProblem(422, 'urn:problem:data.forwarding.unsupported-filter', '범위 조건을 쓸 수 없다', reason, [{ pointer, reason }]);
}

const HOST = /^[A-Za-z0-9.:_-]{1,253}$/;

/** 만들기·고치기·미리 보기 본문을 읽고 기본값을 채운다(forwarding.md §4.2). */
function readSpec(body: unknown): S['ForwardRuleSpec'] & { enabled: boolean; scope: Record<string, unknown> | null; dest: S['ForwardDestination'] & { protocol: 'udp' | 'tcp' | 'tls'; port: number } } {
  const record = asObject(body);
  const dest = asObject(record['dest']);
  const items: { pointer: string; reason: string }[] = [];
  const host = dest['host'];
  if (typeof host !== 'string' || !HOST.test(host)) items.push({ pointer: '/dest/host', reason: 'IP 또는 이름(공백·/ 없이 253자까지)' });
  const protocol = dest['protocol'] ?? 'tcp';
  if (protocol !== 'udp' && protocol !== 'tcp' && protocol !== 'tls') items.push({ pointer: '/dest/protocol', reason: 'udp·tcp·tls' });
  const portRaw = dest['port'];
  if (portRaw !== undefined && (typeof portRaw !== 'number' || !Number.isInteger(portRaw) || portRaw < 1 || portRaw > 65_535)) items.push({ pointer: '/dest/port', reason: '1~65535' });
  const format = record['format'] === undefined ? { kind: 'raw' } : asObject(record['format']);
  if (format['kind'] !== 'raw' && format['kind'] !== 'json' && format['kind'] !== 'syslog') items.push({ pointer: '/format/kind', reason: 'raw·json·syslog' });
  const name = record['name'];
  if (name !== undefined && (typeof name !== 'string' || name.length === 0 || name.length > 128)) items.push({ pointer: '/name', reason: '1~128자' });
  if (items.length > 0) throw badRequest('전송 규칙 칸이 명세와 다르다.', items);
  const scope = record['scope'] === undefined || record['scope'] === null ? null : asObject(record['scope']);
  if (scope !== null) checkScope(scope, '/scope', { n: 0 });
  const proto = protocol as 'udp' | 'tcp' | 'tls';
  const tls = proto === 'tls' && dest['tls'] !== undefined ? (asObject(dest['tls']) as S['ForwardTls']) : undefined;
  // 클라이언트 키는 쓰기 전용이다(FW-N9) — 응답에는 있는지만 싣는다.
  const tlsView = tls === undefined ? undefined : { server_name: tls.server_name ?? null, ca_pem: tls.ca_pem ?? null, client_cert_pem: tls.client_cert_pem ?? null, client_key_set: typeof tls.client_key_pem === 'string' };
  const advanced = record['advanced'] === undefined ? {} : (asObject(record['advanced']) as S['ForwardAdvanced']);
  return {
    name: typeof name === 'string' ? name : `${host as string} 전송`,
    enabled: record['enabled'] !== false,
    stream: 'received',
    dest: { host: host as string, port: typeof portRaw === 'number' ? portRaw : DEFAULT_PORT[proto], protocol: proto, ...(tlsView === undefined ? {} : { tls: tlsView }) },
    scope,
    format: format as S['ForwardFormat'],
    advanced: {
      ...(proto === 'udp' ? {} : { framing: advanced.framing ?? (proto === 'tls' ? 'octet' : 'lf') }),
      max_message_bytes: advanced.max_message_bytes ?? (proto === 'udp' ? 8_192 : 65_536),
      catchup_max_eps: advanced.catchup_max_eps ?? 0,
    },
  };
}

/** 장비 유형 코드 → 이름(syslog APP-NAME). */
function typeName(code: unknown): string {
  return DEVICE_TYPES.find((type) => type.code === code)?.name ?? 'unknown';
}

/** 나갈 메시지 한 건(형식을 입힌 것). 목 로그에는 원문이 없어 원문 모양의 줄을 만든다. */
function formatMessage(event: MockEvent, format: S['ForwardFormat'], offset: number): string {
  const time = String(event['event_time'] ?? '');
  const raw = `${time} dev${String(event['device_id'] ?? 0)} ${typeName(event['device_type'])}: action=${String(event['action'] ?? '-')} src=${String(event['src_ip'] ?? '-')}:${String(event['src_port'] ?? '-')} dst=${String(event['dst_ip'] ?? '-')}:${String(event['dst_port'] ?? '-')} proto=${String(event['proto'] ?? '-')}`;
  if (format.kind === 'json') {
    return JSON.stringify({
      metadata: { uid: `received:${offset}`, product: { name: typeName(event['device_type']) } },
      time,
      category_name: event['category'] ?? null,
      src_endpoint: { ip: event['src_ip'] ?? null, port: event['src_port'] ?? null },
      dst_endpoint: { ip: event['dst_ip'] ?? null, port: event['dst_port'] ?? null },
      action: event['action'] ?? null,
      ...(format.json?.include_raw === true ? { raw_data: raw } : {}),
    });
  }
  if (format.kind === 'syslog') {
    const pri = (format.syslog?.facility ?? 16) * 8 + 6;
    if (format.syslog?.rfc === '3164') return `<${pri}>${time} dev${String(event['device_id'] ?? 0)} ${typeName(event['device_type'])}: ${raw}`;
    return `<${pri}>1 ${time} dev${String(event['device_id'] ?? 0)} ${typeName(event['device_type'])} - - [fwd@0 off="${offset}"] ${raw}`;
  }
  return raw;
}
