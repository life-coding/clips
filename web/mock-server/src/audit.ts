/**
 * 감사 목 (spec/openapi/audit.yaml, S28) — 조회·CSV 작업·무결성 검사 작업. J34.
 *
 * - 바꾸는 요청(계정·보안 정책·전송 규칙)이 `record`로 남기고, 화면을 처음 열어도 표가 비지 않게 최근 3일치 기록을 씨앗으로 둔다.
 * - CSV·무결성 검사는 작업(jobs.yaml `Job`)이다. 목은 만든 뒤 1.5초가 지나면 끝난 것으로 답한다(`GET /api/v1/jobs/{id}`).
 * - CSV는 **수식 주입을 막는다**(audit.yaml): `=`·`+`·`-`·`@`·탭·CR로 시작하는 칸은 앞에 `'`를 붙인다.
 * - `MOCK_AUDIT_BROKEN=1`이면 무결성 검사가 끊김을 알린다(화면 상태 ⑧).
 * - 값은 전부 가짜다.
 */
import type { AuditComponents, Job } from '@web/api-client';
import { HttpProblem, badRequest, notFound } from './problems.ts';

type S = AuditComponents['schemas'];
type AuditEvent = S['AuditEvent'];

const iso = (ms: number): string => new Date(ms).toISOString();
const MIN = 60_000;
const JOB_DONE_MS = 1_500;
const MAX_LIMIT = 1_000;
const DEFAULT_LIMIT = 200;

export interface AuditEntry {
  readonly action: string;
  readonly actorId: string | null;
  readonly target: { readonly resource_type: string; readonly resource_id: string; readonly name: string };
  readonly before?: Record<string, unknown> | null;
  readonly after?: Record<string, unknown> | null;
  readonly masked?: readonly string[];
  readonly outcome?: 'success' | 'failure' | 'denied';
  readonly reason?: string | null;
}

interface MockJob {
  readonly id: string;
  readonly kind: 'audit.export' | 'audit.verify';
  readonly createdMs: number;
  readonly createdBy: string;
  readonly rows: readonly AuditEvent[];
  readonly result: Record<string, unknown>;
}

export class AuditStore {
  private readonly events: AuditEvent[] = [];
  private seq = 88_000;
  private nextId = 1;
  private readonly jobs = new Map<string, MockJob>();

  constructor(
    private readonly nowMs: () => number,
    seedMs: number,
    private readonly broken = false,
  ) {
    this.seed(seedMs);
  }

  record(entry: AuditEntry, atMs: number = this.nowMs()): AuditEvent {
    const event: AuditEvent = {
      id: `ae-${String(this.nextId++).padStart(6, '0')}`,
      seq: this.seq++,
      occurred_at: iso(atMs),
      actor:
        entry.actorId === null
          ? { type: 'system', id: 'system', source_ip: null, auth_method: null }
          : { type: 'user', id: entry.actorId, source_ip: '10.20.0.15', auth_method: 'session' },
      action: entry.action,
      outcome: entry.outcome ?? 'success',
      reason: entry.reason ?? null,
      scope: { tenant_id: 0, site_id: null, org_path: null },
      target: { ...entry.target },
      change:
        entry.before === undefined && entry.after === undefined && entry.masked === undefined
          ? null
          : { before: entry.before ?? null, after: entry.after ?? null, masked_fields: [...(entry.masked ?? [])] },
      request_id: `01JF${String(this.nextId).padStart(22, '0')}`,
      job_id: null,
    };
    this.events.unshift(event);
    return event;
  }

  list(params: URLSearchParams): S['AuditEventListResponse'] {
    const filter = readFilter({
      from: params.get('from'),
      to: params.get('to'),
      actor_id: params.get('actor_id'),
      resource_type: params.get('resource_type'),
      action: params.get('action'),
      actions: params.get('actions')?.split(',').filter((value) => value.length > 0) ?? null,
      outcome: params.get('outcome'),
    });
    const limitRaw = params.get('limit');
    const limit = limitRaw === null ? DEFAULT_LIMIT : Number(limitRaw);
    if (!Number.isInteger(limit) || limit < 1 || limit > MAX_LIMIT) throw badRequest(`limit은 1~${MAX_LIMIT}이다.`);
    const cursorRaw = params.get('cursor');
    const offset = cursorRaw === null ? 0 : Number.parseInt(cursorRaw, 10);
    if (!Number.isInteger(offset) || offset < 0) throw badRequest('커서가 이 목의 것이 아니다.');
    const all = this.events.filter((event) => matches(event, filter));
    const events = all.slice(offset, offset + limit);
    const more = offset + limit < all.length;
    return { events, page: { has_more: more, next_cursor: more ? String(offset + limit) : null } };
  }

  createExport(body: unknown, actorId: string, nowMs: number): Job {
    const record = asObject(body);
    const filter = readFilter({
      from: record['from'],
      to: record['to'],
      actor_id: record['actor_id'],
      resource_type: record['resource_type'],
      action: null,
      actions: record['actions'],
      outcome: record['outcome'],
    });
    const rows = this.events.filter((event) => matches(event, filter));
    const csv = toCsv(rows);
    const job: MockJob = {
      id: `job-audit-${this.nextId++}`,
      kind: 'audit.export',
      createdMs: nowMs,
      createdBy: actorId,
      rows,
      result: { rows: rows.length, bytes: Buffer.byteLength(csv), truncated: false, download_expires_at: iso(nowMs + 7 * 86_400_000) },
    };
    this.jobs.set(job.id, job);
    return this.jobView(job, nowMs);
  }

  createVerification(body: unknown, actorId: string, nowMs: number): Job {
    const record = asObject(body);
    const from = readTime(record['from'], '/from');
    const to = readTime(record['to'], '/to');
    if (from >= to) throw badRequest('from은 to보다 앞이다.', [{ pointer: '/from', reason: 'from < to' }]);
    const inRange = this.events.filter((event) => {
      const at = Date.parse(event.occurred_at);
      return at >= from && at < to;
    });
    const seqs = inRange.map((event) => event.seq ?? 0);
    const first = seqs.length === 0 ? null : Math.min(...seqs);
    const last = seqs.length === 0 ? null : Math.max(...seqs);
    const result = this.broken
      ? { status: 'broken', checked_events: inRange.length, first_seq: first, last_seq: last, first_mismatch_seq: first === null ? null : first + 2, missing_seqs: first === null ? [] : [first + 5, first + 6], retention_cut_seq: null }
      : { status: 'intact', checked_events: inRange.length, first_seq: first, last_seq: last, first_mismatch_seq: null, missing_seqs: [], retention_cut_seq: null };
    const job: MockJob = { id: `job-audit-${this.nextId++}`, kind: 'audit.verify', createdMs: nowMs, createdBy: actorId, rows: [], result };
    this.jobs.set(job.id, job);
    return this.jobView(job, nowMs);
  }

  /** `GET /api/v1/jobs/{id}` — 감사 작업만 안다. 만든 사람만 본다(jobs.yaml "권한"). */
  job(jobId: string, actorId: string, nowMs: number): Job {
    const job = this.jobs.get(jobId);
    if (job === undefined || job.createdBy !== actorId) throw notFound(`작업 "${jobId.slice(0, 64)}"이 없다.`);
    return this.jobView(job, nowMs);
  }

  download(jobId: string, actorId: string, nowMs: number): string {
    const job = this.jobs.get(jobId);
    if (job === undefined || job.kind !== 'audit.export' || job.createdBy !== actorId) throw notFound(`작업 "${jobId.slice(0, 64)}"이 없다.`);
    if (nowMs - job.createdMs < JOB_DONE_MS) throw new HttpProblem(409, 'urn:problem:common.conflict', '아직 끝나지 않았다');
    return toCsv(job.rows);
  }

  private jobView(job: MockJob, nowMs: number): Job {
    const done = nowMs - job.createdMs >= JOB_DONE_MS;
    return {
      id: job.id,
      kind: job.kind,
      state: done ? 'succeeded' : 'running',
      created_at: iso(job.createdMs),
      created_by: job.createdBy,
      started_at: iso(job.createdMs),
      finished_at: done ? iso(job.createdMs + JOB_DONE_MS) : null,
      progress: { done: done ? job.rows.length : 0, total: job.rows.length, unit: 'rows' },
      result: done ? { ...job.result } : null,
      error: null,
      attempt: 1,
    };
  }

  /** 씨앗 기록: 최근 3일, 분류 9개(로그인·내보내기 포함)가 고루 섞이게. 실패·거부도 하나씩. */
  private seed(nowMs: number): void {
    const rows: readonly (AuditEntry & { readonly agoMin: number })[] = [
      { agoMin: 4_200, action: 'ingest:config:write', actorId: 'u-101', target: { resource_type: 'listener', resource_id: 'udp-514', name: 'syslog UDP 514' }, before: null, after: { protocol: 'udp', port: 514, enabled: true } },
      { agoMin: 3_900, action: 'devices:device:write', actorId: 'u-101', target: { resource_type: 'device', resource_id: '1', name: 'hq-fw-01' }, before: { timezone: null }, after: { timezone: 'Asia/Seoul' } },
      { agoMin: 3_100, action: 'platform:user:manage', actorId: 'u-100', target: { resource_type: 'user', resource_id: 'u-104', name: 'new.ops' }, before: null, after: { login_id: 'new.ops', kind: 'readonly', state: 'active' }, masked: ['password'] },
      { agoMin: 2_400, action: 'alerts:rule:write', actorId: 'u-102', target: { resource_type: 'rule', resource_id: 'fw.mass_block_same_src', name: '같은 출발지 대량 차단' }, before: { threshold: 500 }, after: { threshold: 1000 } },
      { agoMin: 1_800, action: 'alerts:channel:write', actorId: 'u-101', target: { resource_type: 'channel', resource_id: 'webhook-soc', name: 'SOC Webhook' }, before: { url: 'https://hooks.example.com/a' }, after: { url: 'https://hooks.example.com/b' }, masked: ['secret'] },
      { agoMin: 1_200, action: 'forwarding:rule:write', actorId: 'u-101', target: { resource_type: 'rule', resource_id: '3', name: 'SIEM 전체 전송' }, before: null, after: { dest: '10.0.5.20:514/tcp', format: 'raw', scope: '전체' } },
      { agoMin: 900, action: 'forwarding:rule:write', actorId: 'u-102', target: { resource_type: 'rule', resource_id: '9', name: '정규식 범위' }, outcome: 'failure', reason: 'data.forwarding.unsupported-filter — 정규식 범위 조건은 쓸 수 없다' },
      { agoMin: 600, action: 'platform:security:write', actorId: 'u-100', target: { resource_type: 'security', resource_id: 'settings', name: '보안 정책' }, before: { session: { idle_minutes: 30 } }, after: { session: { idle_minutes: 20 } } },
      { agoMin: 420, action: 'devices:device:write', actorId: 'u-103', target: { resource_type: 'device', resource_id: '2', name: 'hq-ips-01' }, outcome: 'denied', reason: 'common.forbidden — 읽기 관리자' },
      { agoMin: 300, action: 'forwarding:rule:test', actorId: 'u-101', target: { resource_type: 'rule', resource_id: '7', name: 'DDoS → SOC syslog TLS' }, before: null, after: { dest: 'soc.example.com:6514/tls', result: 'ok' } },
      { agoMin: 180, action: 'platform:settings:write', actorId: 'u-100', target: { resource_type: 'settings', resource_id: 'ntp', name: '시각 동기' }, before: { servers: ['192.0.2.10'] }, after: { servers: ['192.0.2.10', '192.0.2.11'] } },
      { agoMin: 60, action: 'ingest:config:write', actorId: 'u-102', target: { resource_type: 'log_type', resource_id: 'custom.waf', name: '사용자 WAF' }, before: { fields: 11 }, after: { fields: 12 } },
      // 로그인 성공·실패와 원본 내보내기 요청(audit.yaml AC-D18, FX4). 실패는 주체 anonymous(server IamService와 같다 — 사용자 종류, ID anonymous) — 있는 계정이면 대상은 그 계정, 없는 ID면 대상 없음(목은 있는 계정만 보인다).
      { agoMin: 50, action: 'platform:session:login', actorId: 'u-101', target: { resource_type: 'session', resource_id: 'u-101', name: 'kim.ops' }, before: null, after: null },
      { agoMin: 45, action: 'platform:session:login', actorId: 'anonymous', target: { resource_type: 'user', resource_id: 'u-102', name: 'lee.soc' }, outcome: 'failure', reason: 'access.auth.invalid-credentials' },
      { agoMin: 40, action: 'logs:event:export', actorId: 'u-101', target: { resource_type: 'job', resource_id: 'job-export-1', name: '원본 내보내기' }, before: null, after: { target: 'search', format: 'raw', dsl: 'action:deny' } },
      { agoMin: 25, action: 'platform:user:manage', actorId: 'u-100', target: { resource_type: 'user', resource_id: 'u-102', name: 'lee.soc' }, before: { kind: 'admin' }, after: { kind: 'admin', sessions: 0 } },
      { agoMin: 8, action: 'forwarding:rule:write', actorId: 'u-101', target: { resource_type: 'rule', resource_id: '8', name: '백업 수집 UDP' }, before: { enabled: true }, after: { enabled: false } },
    ];
    for (const row of rows) this.record(row, nowMs - row.agoMin * MIN);
    // 위 순서는 오래된 것부터 넣었다. 목록은 최근 순이다(unshift).
  }
}

interface Filter {
  readonly fromMs: number;
  readonly toMs: number;
  readonly actorId: string | null;
  readonly resourceType: string | null;
  readonly action: string | null;
  readonly actions: readonly string[] | null;
  readonly outcome: string | null;
}

function readTime(value: unknown, pointer: string): number {
  if (typeof value !== 'string') throw badRequest(`${pointer}가 필요하다(RFC 3339).`, [{ pointer, reason: '필요' }]);
  const ms = Date.parse(value);
  if (Number.isNaN(ms)) throw badRequest(`${pointer}가 RFC 3339 시각이 아니다.`, [{ pointer, reason: 'RFC 3339' }]);
  return ms;
}

function readFilter(raw: { from: unknown; to: unknown; actor_id: unknown; resource_type: unknown; action: unknown; actions: unknown; outcome: unknown }): Filter {
  const fromMs = readTime(raw.from, '/from');
  const toMs = readTime(raw.to, '/to');
  if (fromMs >= toMs) throw badRequest('from은 to보다 앞이다.');
  const outcome = typeof raw.outcome === 'string' ? raw.outcome : null;
  if (outcome !== null && outcome !== 'success' && outcome !== 'failure' && outcome !== 'denied') throw badRequest('outcome은 success·failure·denied 중 하나다.');
  const actions = Array.isArray(raw.actions) ? raw.actions.filter((value): value is string => typeof value === 'string') : null;
  if (actions !== null && actions.length > 32) throw badRequest('actions는 32개까지다.');
  return {
    fromMs,
    toMs,
    actorId: typeof raw.actor_id === 'string' && raw.actor_id.length > 0 ? raw.actor_id : null,
    resourceType: typeof raw.resource_type === 'string' && raw.resource_type.length > 0 ? raw.resource_type : null,
    action: typeof raw.action === 'string' && raw.action.length > 0 ? raw.action : null,
    actions: actions === null || actions.length === 0 ? null : actions,
    outcome,
  };
}

/** 동작 무늬 하나(끝 `*`는 접두어). */
function actionMatches(action: string, pattern: string): boolean {
  return pattern.endsWith('*') ? action.startsWith(pattern.slice(0, -1)) : action === pattern;
}

function matches(event: AuditEvent, filter: Filter): boolean {
  const at = Date.parse(event.occurred_at);
  if (at < filter.fromMs || at >= filter.toMs) return false;
  if (filter.actorId !== null && event.actor.id !== filter.actorId) return false;
  // 대상 종류(P4): 정확히 같은 것만, 대상이 없는 이벤트는 빠진다(audit.yaml).
  if (filter.resourceType !== null && event.target?.resource_type !== filter.resourceType) return false;
  if (filter.action !== null && !actionMatches(event.action, filter.action)) return false;
  if (filter.actions !== null && !filter.actions.some((pattern) => actionMatches(event.action, pattern))) return false;
  if (filter.outcome !== null && event.outcome !== filter.outcome) return false;
  return true;
}

function asObject(body: unknown): Record<string, unknown> {
  if (typeof body !== 'object' || body === null || Array.isArray(body)) throw badRequest('본문은 JSON 객체다.');
  return body as Record<string, unknown>;
}

/** CSV 칸 하나. 수식으로 읽힐 첫 글자는 `'`로 막고(audit.yaml), 쉼표·따옴표·줄바꿈이 있으면 감싼다(RFC 4180). */
export function csvCell(value: unknown): string {
  let text = value === null || value === undefined ? '' : typeof value === 'string' ? value : JSON.stringify(value);
  if (/^[=+\-@\t\r]/.test(text)) text = `'${text}`;
  return /[",\r\n]/.test(text) ? `"${text.replaceAll('"', '""')}"` : text;
}

function toCsv(rows: readonly AuditEvent[]): string {
  const head = ['occurred_at', 'seq', 'actor_type', 'actor_id', 'source_ip', 'action', 'outcome', 'reason', 'target_type', 'target_id', 'target_name', 'before', 'after', 'masked_fields', 'request_id'];
  const lines = [head.join(',')];
  for (const event of rows) {
    lines.push(
      [
        event.occurred_at,
        event.seq ?? null,
        event.actor.type,
        event.actor.id,
        event.actor.source_ip ?? null,
        event.action,
        event.outcome,
        event.reason ?? null,
        event.target?.resource_type ?? null,
        event.target?.resource_id ?? null,
        event.target?.name ?? null,
        event.change?.before ?? null,
        event.change?.after ?? null,
        (event.change?.masked_fields ?? []).join(' '),
        event.request_id ?? null,
      ]
        .map(csvCell)
        .join(','),
    );
  }
  return `${lines.join('\r\n')}\r\n`;
}
