/**
 * 보고서 목 (spec/openapi/reports.yaml, H38) — 만들기·이력·받기·다시 시도·다시 보내기·예약·보내 보기. J40 Report 화면이 쓴다.
 * 메일 서버를 고르는 통지 채널 목록(alerting.yaml `listNotificationChannels`)도 여기 둔다 — 화면이 쓰는 것은 그것뿐이다.
 *
 * - 시간대는 시스템 시간대 하나(`Asia/Seoul`, RP-D3). 서울은 일광 절약 시간이 없어 +09:00 고정으로 계산한다(목의 단순화).
 * - 비교 기간은 RP-D4 달력 단위(하루·월요일 시작 주·달이면 바로 앞 같은 단위, 그 밖은 같은 길이 앞).
 * - 새 실행은 작업(`job-report-N`)이다. 만든 뒤 0.3초 기다림 → 2.5초까지 만드는 중(진행률이 오른다) → 끝. 목 파일은 **모양만**이다
 *   (PDF는 한 쪽짜리 빈 문서, xlsx는 열리지 않는 자리 바이트) — 진짜 파일은 server(H38)가 만든다.
 * - 씨앗 이력이 상태를 고루 보인다: 예약 성공(메일 넘김) · 일부 성공(항목 실패) · 실패(다시 시도 대상) · 건너뜀 · 수시 성공 · 파일 지움.
 * - 권한(reports.yaml §5): 보기 `view`, 만들기·다시 시도·다시 보내기·예약 쓰기·보내 보기 `change`, 파일 받기 `export`.
 *   예약 쓰기와 다시 보내기는 감사에 남는다(RP-D8).
 * - 값은 전부 가짜다(example.com 주소).
 */
import type { AlertingComponents, Job, ReportsComponents } from '@web/api-client';
import { HttpProblem, badRequest, notFound } from './problems.ts';

type S = ReportsComponents['schemas'];
type ReportRun = S['ReportRun'];
type ReportSchedule = S['ReportSchedule'];
type ReportScheduleSpec = S['ReportScheduleSpec'];
type ReportFormat = S['ReportFormat'];
type Cadence = S['Cadence'];
type NotificationChannel = AlertingComponents['schemas']['NotificationChannel'];

export const REPORT_TIME_ZONE = 'Asia/Seoul';
const ZONE_OFFSET_MS = 9 * 3_600_000;
const MIN = 60_000;
const HOUR = 3_600_000;
const DAY = 86_400_000;
const PENDING_MS = 300;
const DONE_MS = 2_500;
const MAX_RANGE_MS = 90 * DAY;
const MAX_RUNS = 1_000;
const MAX_SCHEDULES = 256;
// 제어 문자를 일부러 막는다(메일 머리 주입 방지).
// eslint-disable-next-line no-control-regex
const EMAIL = /^[^\s@<>()",;:\\[\]\u0000-\u001f\u007f]{1,64}@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$/;
const iso = (ms: number): string => new Date(ms).toISOString();

/** 목이 아는 보고서 템플릿(콘텐츠 `menu.section = report`인 화면 — schema/content/boards/report.*.json과 같은 위젯). */
const TEMPLATES: Readonly<Record<string, { readonly title: string; readonly widgets: readonly string[] }>> = {
  'report.summary': {
    title: '보안 요약',
    widgets: [
      'report.blocked_count', 'report.threat_count', 'report.high_severity_count', 'dashboard.event_trend', 'dashboard.top_attacks',
      'report.top_attackers', 'report.top_countries', 'report.top_targets', 'report.device_daily_logs',
    ],
  },
  'report.ddos': { title: 'DDoS 보고서', widgets: ['ddos.attack_starts_trend', 'report.ddos_zone_stats', 'ddos.attack_history'] },
};

/** 알림 채널(메일·Webhook). 비밀 값은 없다(응답 모양 그대로 — `password_set`만). */
const CHANNELS: readonly NotificationChannel[] = [
  {
    id: 'ch-mail-soc',
    name: '사내 메일',
    channel_type: 'email',
    enabled: true,
    email: { smtp_host: 'smtp.example.com', smtp_port: 587, starttls: true, username: 'clips-relay', password_set: true, from_address: 'noreply@example.com', recipients: ['soc@example.com'] },
    last_test: null,
    created_at: null,
    updated_at: null,
  },
  { id: 'ch-webhook-chat', name: '메신저 Webhook', channel_type: 'webhook', enabled: true, last_test: null, created_at: null, updated_at: null },
];

/** 일·주·달 경계(서울 시각)의 UTC ms. */
function zoned(year: number, month: number, day: number, hour = 0, minute = 0): number {
  return Date.UTC(year, month - 1, day, hour, minute) - ZONE_OFFSET_MS;
}

/** 서울 벽시계 값. `weekday` 1 = 월 … 7 = 일. */
function wall(ms: number): { year: number; month: number; day: number; hour: number; minute: number; weekday: number } {
  const at = new Date(ms + ZONE_OFFSET_MS);
  const dow = at.getUTCDay();
  return { year: at.getUTCFullYear(), month: at.getUTCMonth() + 1, day: at.getUTCDate(), hour: at.getUTCHours(), minute: at.getUTCMinutes(), weekday: dow === 0 ? 7 : dow };
}

const isMidnight = (ms: number): boolean => (ms + ZONE_OFFSET_MS) % DAY === 0;

/** RP-D4 비교 기간. */
export function compareRange(fromMs: number, toMs: number): { fromMs: number; toMs: number } {
  if (isMidnight(fromMs) && isMidnight(toMs)) {
    const span = toMs - fromMs;
    const from = wall(fromMs);
    if (span === DAY) return { fromMs: fromMs - DAY, toMs: fromMs };
    if (span === 7 * DAY && from.weekday === 1) return { fromMs: fromMs - 7 * DAY, toMs: fromMs };
    if (from.day === 1 && toMs === zoned(from.year, from.month + 1, 1)) return { fromMs: zoned(from.year, from.month - 1, 1), toMs: fromMs };
  }
  return { fromMs: fromMs - (toMs - fromMs), toMs: fromMs };
}

/** 예약 주기의 지난 기간(실행 시각 기준 — 어제·지난주·지난달). */
function cadencePeriod(cadence: Cadence, atMs: number): { fromMs: number; toMs: number } {
  const at = wall(atMs);
  const today = zoned(at.year, at.month, at.day);
  if (cadence.kind === 'daily') return { fromMs: today - DAY, toMs: today };
  if (cadence.kind === 'weekly') {
    const monday = today - (at.weekday - 1) * DAY;
    return { fromMs: monday - 7 * DAY, toMs: monday };
  }
  return { fromMs: zoned(at.year, at.month - 1, 1), toMs: zoned(at.year, at.month, 1) };
}

/** 다음 실행 시각(지금 뒤 첫 시각). */
export function nextRun(cadence: Cadence, nowMs: number): number {
  const [hour, minute] = cadence.time.split(':').map(Number) as [number, number];
  const now = wall(nowMs);
  for (let offset = 0; offset <= 62; offset += 1) {
    const day = wall(zoned(now.year, now.month, now.day) + offset * DAY);
    const candidate = zoned(day.year, day.month, day.day, hour, minute);
    if (candidate <= nowMs) continue;
    if (cadence.kind === 'daily') return candidate;
    if (cadence.kind === 'weekly' && day.weekday === cadence.weekday) return candidate;
    if (cadence.kind === 'monthly') {
      const lastDay = wall(zoned(day.year, day.month + 1, 1) - DAY).day;
      if ((cadence.day === 'last' && day.day === lastDay) || cadence.day === day.day) return candidate;
    }
  }
  return nowMs + DAY;
}

interface RunRecord {
  run: ReportRun;
  /** 작업이 끝나는 시각과 끝난 뒤 모습. `null`이면 이미 끝난 씨앗. */
  pending: { readonly jobId: string; readonly kind: 'report.generate' | 'report.deliver'; readonly createdMs: number; readonly createdBy: string; readonly finish: (run: ReportRun, doneMs: number) => ReportRun } | null;
}

export interface ReportStoreDeps {
  readonly currentUser: () => { readonly id: string; readonly display_name: string } | null;
  readonly audit: (entry: { readonly action: string; readonly actorId: string | null; readonly target: { readonly resource_type: string; readonly resource_id: string; readonly name: string }; readonly before?: Record<string, unknown> | null; readonly after?: Record<string, unknown> | null }) => void;
  /** 통지 채널(J41 알람 설정 목). 있으면 그 채널 목록으로 메일 서버를 고르고 본다 — 채널 화면에서 만든 메일 채널이 보고서에도 보이게. */
  readonly channels?: () => readonly NotificationChannel[];
}

function fakeSha(seed: number): string {
  // 목 표시용 64자 16진수(진짜 해시가 아니다). 32비트 곱(Math.imul)으로 돌려 자릿수가 고루 바뀌게 한다.
  let out = '';
  let x = (seed * 2_654_435_761) >>> 0;
  for (let i = 0; i < 64; i += 1) {
    x = (Math.imul(x, 1_103_515_245) + 12_345) >>> 0;
    out += ((x >>> 16) % 16).toString(16);
  }
  return out;
}

function invalid(pointer: string, reason: string, type = 'urn:problem:app.report.schedule-rejected'): HttpProblem {
  return new HttpProblem(422, type, type.endsWith('run-rejected') ? '보고서를 만들 수 없다' : '예약을 저장할 수 없다', reason, [{ pointer, reason }]);
}

function object(body: unknown): Record<string, unknown> {
  if (typeof body !== 'object' || body === null || Array.isArray(body)) throw badRequest('본문은 JSON 객체다.');
  return body as Record<string, unknown>;
}

export class ReportStore {
  private readonly runs: RunRecord[] = [];
  private readonly schedules = new Map<string, ReportSchedule>();
  private nextRunNo = 100;
  private nextJobNo = 1;
  private nextScheduleNo = 10;

  constructor(startMs: number, private readonly deps: ReportStoreDeps) {
    this.seed(startMs);
  }

  channels(): { channels: NotificationChannel[] } {
    return { channels: this.channelList().map((channel) => structuredClone(channel)) };
  }

  private channelList(): readonly NotificationChannel[] {
    return this.deps.channels?.() ?? CHANNELS;
  }

  // ------------------------------------------------------------------ 실행·이력

  list(params: URLSearchParams, nowMs: number): { runs: ReportRun[]; page: { next_cursor: string | null; has_more: boolean } } {
    const scheduleId = params.get('schedule_id');
    const states = params.getAll('state');
    const limit = Math.min(Math.max(Number(params.get('limit') ?? 100) || 100, 1), MAX_RUNS);
    const runs = this.runs
      .map((record) => this.view(record, nowMs))
      .filter((run) => (scheduleId === null || run.trigger.schedule_id === scheduleId) && (states.length === 0 || states.includes(run.state)))
      .sort((a, b) => Date.parse(b.created_at) - Date.parse(a.created_at));
    return { runs: runs.slice(0, limit), page: { next_cursor: null, has_more: runs.length > limit } };
  }

  get(runId: string, nowMs: number): ReportRun {
    return this.view(this.find(runId), nowMs);
  }

  create(body: unknown, userId: string, nowMs: number): { run: ReportRun; job_id: string } {
    const input = object(body);
    const templateId = String(input['template_id'] ?? '');
    const template = TEMPLATES[templateId];
    if (template === undefined) throw invalid('/template_id', `모르는 템플릿 "${templateId.slice(0, 64)}"`, 'urn:problem:app.report.run-rejected');
    const fromMs = Date.parse(String(input['from'] ?? ''));
    const toMs = Date.parse(String(input['to'] ?? ''));
    if (!Number.isFinite(fromMs) || !Number.isFinite(toMs)) throw badRequest('from·to는 RFC 3339 시각이다.');
    if (toMs <= fromMs) throw invalid('/to', '끝이 시작보다 앞이다', 'urn:problem:app.report.run-rejected');
    if (toMs - fromMs > MAX_RANGE_MS) throw invalid('/to', '기간이 템플릿 max_range(90d)를 넘는다', 'urn:problem:app.report.run-rejected');
    const formats = this.formats(input['formats'], '/formats');
    const disabled = this.disabled(input['disabled_items'], template.widgets, 'urn:problem:app.report.run-rejected');
    return this.start({ templateId, fromMs, toMs, formats, disabled, trigger: { kind: 'manual', schedule_id: null, user_id: userId, retry_of: null }, recipients: [], userId, nowMs });
  }

  retry(runId: string, userId: string, nowMs: number): { run: ReportRun; job_id: string } {
    const original = this.view(this.find(runId), nowMs);
    if (original.state !== 'failed' && original.state !== 'skipped') {
      throw new HttpProblem(409, 'urn:problem:app.report.not-retryable', '다시 시도할 수 없다', '실패·건너뜀이 아닌 실행이다.');
    }
    const schedule = original.trigger.schedule_id === null ? undefined : this.schedules.get(original.trigger.schedule_id);
    return this.start({
      templateId: original.template.id,
      fromMs: Date.parse(original.from),
      toMs: Date.parse(original.to),
      formats: [...original.formats],
      disabled: [...original.disabled_items],
      trigger: { kind: 'retry', schedule_id: original.trigger.schedule_id, user_id: userId, retry_of: original.id },
      recipients: schedule?.recipients ?? [],
      userId,
      nowMs,
    });
  }

  deliver(runId: string, body: unknown, userId: string, nowMs: number): { run: ReportRun; job_id: string } {
    const record = this.find(runId);
    const run = this.view(record, nowMs);
    const input = object(body);
    this.channel(input['channel_id'], '/channel_id');
    const recipients = this.recipients(input['recipients']);
    if (run.files.length === 0) throw new HttpProblem(422, 'urn:problem:app.report.schedule-rejected', '보낼 파일이 없다', '이 실행은 파일을 만들지 않았다.');
    if (run.files.every((file) => !file.available)) throw new HttpProblem(410, 'urn:problem:app.report.file-gone', '파일을 지웠다', '보관 기간·영역 상한으로 지웠다 — 같은 조건으로 다시 만들 수 있다.');
    const jobId = `job-report-${this.nextJobNo++}`;
    record.run = { ...run, job_id: jobId };
    record.pending = {
      jobId,
      kind: 'report.deliver',
      createdMs: nowMs,
      createdBy: userId,
      finish: (current, doneMs) => ({ ...current, deliveries: [...current.deliveries, ...recipients.map((recipient) => this.delivered(recipient, doneMs))] }),
    };
    this.deps.audit({ action: 'reports:delivery:send', actorId: userId, target: { resource_type: 'report_run', resource_id: runId, name: run.template.title }, before: null, after: { recipients } });
    return { run: this.view(record, nowMs), job_id: jobId };
  }

  /** 파일 바이트(목 — 모양만). */
  file(runId: string, format: string, nowMs: number): { contentType: string; value: Uint8Array; filename: string; utf8Name: string } {
    const run = this.view(this.find(runId), nowMs);
    if (format !== 'pdf' && format !== 'xlsx') throw badRequest('format은 pdf·xlsx다.');
    const file = run.files.find((candidate) => candidate.format === format);
    if (file === undefined) throw notFound('그 형식을 만들지 않았다.');
    if (!file.available) throw new HttpProblem(410, 'urn:problem:app.report.file-gone', '파일을 지웠다', '보관 기간·영역 상한으로 지웠다 — 같은 조건으로 다시 만들 수 있다.');
    const period = `${run.from.slice(0, 10)}_${run.to.slice(0, 10)}`;
    // 보일 이름에서 경로 구분자·제어 문자를 지운다(RP-N5).
    // eslint-disable-next-line no-control-regex
    const utf8Name = `${run.template.title}_${period}.${format}`.replace(/[/\\\u0000-\u001f\u007f]/g, '');
    if (format === 'pdf') {
      const text = '%PDF-1.4\n1 0 obj<</Type/Catalog/Pages 2 0 R>>endobj\n2 0 obj<</Type/Pages/Kids[3 0 R]/Count 1>>endobj\n3 0 obj<</Type/Page/Parent 2 0 R/MediaBox[0 0 595 842]>>endobj\ntrailer<</Root 1 0 R>>\n%%EOF\n';
      return { contentType: 'application/pdf', value: new TextEncoder().encode(text), filename: 'report.pdf', utf8Name };
    }
    return { contentType: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet', value: new TextEncoder().encode('mock xlsx'), filename: 'report.xlsx', utf8Name };
  }

  /** `GET /api/v1/jobs/{id}` — 보고서 작업만. */
  job(jobId: string, nowMs: number): Job {
    const record = this.runs.find((candidate) => candidate.run.job_id === jobId);
    if (record === undefined) throw notFound(`작업 "${jobId.slice(0, 64)}"이 없다.`);
    const run = this.view(record, nowMs);
    const pending = record.pending;
    const finished = this.finishedJobs.get(jobId);
    const createdMs = pending?.createdMs ?? finished?.createdMs ?? Date.parse(run.created_at);
    const age = nowMs - createdMs;
    const done = pending === null;
    const total = TEMPLATES[run.template.id]?.widgets.length ?? 1;
    const state = !done ? (age < PENDING_MS ? 'pending' : 'running') : run.state === 'failed' ? 'failed' : run.state === 'partially_succeeded' ? 'partially_succeeded' : 'succeeded';
    return {
      id: jobId,
      kind: pending?.kind ?? finished?.kind ?? 'report.generate',
      state,
      created_at: iso(createdMs),
      created_by: pending?.createdBy ?? finished?.createdBy ?? run.trigger.user_id ?? 'system',
      started_at: age < PENDING_MS ? null : iso(createdMs + PENDING_MS),
      finished_at: done ? iso(createdMs + DONE_MS) : null,
      progress: { done: done ? total : Math.min(total - 1, Math.floor((Math.max(age - PENDING_MS, 0) / (DONE_MS - PENDING_MS)) * total)), total, unit: 'targets' },
      result: done ? { run_id: run.id } : null,
      error: state === 'failed' ? { code: 'report.failed', message: run.reason ?? '실패' } : null,
      attempt: 1,
    };
  }

  // ------------------------------------------------------------------ 예약

  listSchedules(): { schedules: ReportSchedule[] } {
    return { schedules: [...this.schedules.values()].map((schedule) => this.withLastRun(schedule)) };
  }

  getSchedule(scheduleId: string): ReportSchedule {
    return this.withLastRun(this.findSchedule(scheduleId));
  }

  createSchedule(body: unknown, user: { readonly id: string; readonly display_name: string }, nowMs: number): ReportSchedule {
    if (this.schedules.size >= MAX_SCHEDULES) throw invalid('', `예약은 ${MAX_SCHEDULES}개까지다`);
    const spec = this.spec(body);
    const id = `sch${this.nextScheduleNo++}`;
    const schedule: ReportSchedule = {
      id,
      ...spec,
      disabled_items: spec.disabled_items ?? [],
      owner: { user_id: user.id, display_name: user.display_name },
      time_zone: REPORT_TIME_ZONE,
      next_run_at: spec.enabled ? iso(nextRun(spec.cadence, nowMs)) : null,
      last_run: null,
      created_at: iso(nowMs),
      updated_at: iso(nowMs),
    };
    this.schedules.set(id, schedule);
    this.deps.audit({ action: 'reports:schedule:write', actorId: user.id, target: { resource_type: 'report_schedule', resource_id: id, name: schedule.name }, before: null, after: this.auditView(schedule) });
    return this.withLastRun(schedule);
  }

  updateSchedule(scheduleId: string, body: unknown, userId: string, nowMs: number): ReportSchedule {
    const before = this.findSchedule(scheduleId);
    const spec = this.spec(body);
    const after: ReportSchedule = {
      ...before,
      ...spec,
      disabled_items: spec.disabled_items ?? [],
      next_run_at: spec.enabled ? iso(nextRun(spec.cadence, nowMs)) : null,
      updated_at: iso(nowMs),
    };
    this.schedules.set(scheduleId, after);
    this.deps.audit({ action: 'reports:schedule:write', actorId: userId, target: { resource_type: 'report_schedule', resource_id: scheduleId, name: after.name }, before: this.auditView(before), after: this.auditView(after) });
    return this.withLastRun(after);
  }

  deleteSchedule(scheduleId: string, userId: string): void {
    const before = this.findSchedule(scheduleId);
    this.schedules.delete(scheduleId);
    this.deps.audit({ action: 'reports:schedule:write', actorId: userId, target: { resource_type: 'report_schedule', resource_id: scheduleId, name: before.name }, before: this.auditView(before), after: null });
  }

  /** 지금 한 번 보내 보기. `scheduleId`가 없으면 본문(저장 전)으로. */
  test(scheduleId: string | null, body: unknown, userId: string, nowMs: number): { run: ReportRun; job_id: string } {
    const spec: ReportScheduleSpec = scheduleId === null ? this.spec(body) : this.findSchedule(scheduleId);
    const period = cadencePeriod(spec.cadence, nowMs);
    return this.start({
      templateId: spec.template_id,
      ...period,
      formats: [...spec.formats],
      disabled: [...(spec.disabled_items ?? [])],
      trigger: { kind: 'test', schedule_id: scheduleId, user_id: userId, retry_of: null },
      recipients: [...spec.recipients],
      userId,
      nowMs,
    });
  }

  // ------------------------------------------------------------------ 안쪽

  private start(input: {
    templateId: string;
    fromMs: number;
    toMs: number;
    formats: ReportFormat[];
    disabled: string[];
    trigger: ReportRun['trigger'];
    recipients: readonly string[];
    userId: string;
    nowMs: number;
  }): { run: ReportRun; job_id: string } {
    const template = TEMPLATES[input.templateId] as { title: string };
    const compare = compareRange(input.fromMs, input.toMs);
    const no = this.nextRunNo++;
    const jobId = `job-report-${this.nextJobNo++}`;
    const run: ReportRun = {
      id: `run${no}`,
      template: { id: input.templateId, title: template.title, version: 'v0' },
      from: iso(input.fromMs),
      to: iso(input.toMs),
      compare_from: iso(compare.fromMs),
      compare_to: iso(compare.toMs),
      time_zone: REPORT_TIME_ZONE,
      disabled_items: input.disabled,
      formats: input.formats,
      trigger: input.trigger,
      job_id: jobId,
      state: 'pending',
      reason: null,
      item_errors: [],
      created_at: iso(input.nowMs),
      started_at: null,
      finished_at: null,
      elapsed_ms: null,
      retry_at: null,
      files: [],
      deliveries: [],
    };
    const days = Math.max(1, Math.round((input.toMs - input.fromMs) / DAY));
    const record: RunRecord = {
      run,
      pending: {
        jobId,
        kind: 'report.generate',
        createdMs: input.nowMs,
        createdBy: input.userId,
        finish: (current, doneMs) => ({
          ...current,
          state: 'succeeded',
          started_at: iso(input.nowMs + PENDING_MS),
          finished_at: iso(doneMs),
          elapsed_ms: DONE_MS - PENDING_MS,
          files: current.formats.map((format) => ({
            format,
            size_bytes: format === 'pdf' ? 380_000 + days * 9_000 : 42_000 + days * 2_500,
            sha256: fakeSha(no * 7 + (format === 'pdf' ? 1 : 2)),
            available: true,
            deleted_at: null,
          })),
          deliveries: input.recipients.map((recipient) => this.delivered(recipient, doneMs)),
        }),
      },
    };
    this.runs.push(record);
    if (this.runs.length > MAX_RUNS) this.runs.shift();
    return { run: this.view(record, input.nowMs), job_id: jobId };
  }

  private delivered(recipient: string, atMs: number): ReportRun['deliveries'][number] {
    // 목 규칙: `*.invalid` 주소는 릴레이가 거절한다(채널 시험 목과 같은 모양).
    const rejected = recipient.endsWith('.invalid');
    return { recipient, result: rejected ? 'rejected' : 'accepted', category: rejected ? 'smtp_rejected' : null, attached: true, attempts: rejected ? 3 : 1, at: iso(atMs) };
  }

  /** 끝날 때가 된 작업을 반영한 모습. */
  private view(record: RunRecord, nowMs: number): ReportRun {
    const pending = record.pending;
    if (pending === null) return record.run;
    const age = nowMs - pending.createdMs;
    if (age >= DONE_MS) {
      record.run = pending.finish(record.run, pending.createdMs + DONE_MS);
      record.pending = null;
      // 끝난 작업 기록도 받을 수 있게 job_id는 남긴다(진행 화면이 마지막 상태를 한 번 더 읽는다).
      this.finishedJobs.set(pending.jobId, { kind: pending.kind, createdMs: pending.createdMs, createdBy: pending.createdBy });
      return record.run;
    }
    if (pending.kind === 'report.deliver') return record.run;
    return { ...record.run, state: age < PENDING_MS ? 'pending' : 'running', started_at: age < PENDING_MS ? null : iso(pending.createdMs + PENDING_MS) };
  }

  private readonly finishedJobs = new Map<string, { kind: string; createdMs: number; createdBy: string }>();

  private find(runId: string): RunRecord {
    if (!/^[a-z0-9]{1,64}$/.test(runId)) throw badRequest('runId 모양이 틀렸다.');
    const record = this.runs.find((candidate) => candidate.run.id === runId);
    if (record === undefined) throw notFound(`실행 "${runId}"이 없다.`);
    return record;
  }

  private findSchedule(scheduleId: string): ReportSchedule {
    if (!/^[a-z0-9]{1,64}$/.test(scheduleId)) throw badRequest('scheduleId 모양이 틀렸다.');
    const schedule = this.schedules.get(scheduleId);
    if (schedule === undefined) throw notFound(`예약 "${scheduleId}"이 없다.`);
    return schedule;
  }

  private withLastRun(schedule: ReportSchedule): ReportSchedule {
    const last = this.runs
      .map((record) => record.run)
      .filter((run) => run.trigger.schedule_id === schedule.id && run.trigger.kind === 'schedule')
      .sort((a, b) => Date.parse(b.created_at) - Date.parse(a.created_at))[0];
    return { ...schedule, last_run: last === undefined ? null : { id: last.id, state: last.state, finished_at: last.finished_at } };
  }

  private auditView(schedule: ReportSchedule): Record<string, unknown> {
    return { name: schedule.name, template_id: schedule.template_id, cadence: schedule.cadence, formats: schedule.formats, channel_id: schedule.channel_id, recipients: schedule.recipients, enabled: schedule.enabled };
  }

  private formats(raw: unknown, pointer: string): ReportFormat[] {
    if (!Array.isArray(raw) || raw.length < 1 || raw.length > 2) throw badRequest('formats는 1~2개다.', [{ pointer, reason: '1~2개' }]);
    const out: ReportFormat[] = [];
    for (const value of raw) {
      if ((value !== 'pdf' && value !== 'xlsx') || out.includes(value)) throw badRequest('formats는 겹치지 않는 pdf·xlsx다.', [{ pointer, reason: 'pdf·xlsx' }]);
      out.push(value);
    }
    return out;
  }

  private disabled(raw: unknown, widgets: readonly string[], type: string): string[] {
    if (raw === undefined) return [];
    if (!Array.isArray(raw) || raw.length > 32) throw badRequest('disabled_items는 32개까지의 위젯 id다.');
    const out: string[] = [];
    for (const value of raw) {
      if (typeof value !== 'string' || !widgets.includes(value)) throw invalid('/disabled_items', `템플릿에 없는 항목 "${String(value).slice(0, 64)}"`, type);
      if (!out.includes(value)) out.push(value);
    }
    return out;
  }

  private channel(raw: unknown, pointer: string): string {
    const id = typeof raw === 'string' ? raw : '';
    const channel = this.channelList().find((candidate) => candidate.id === id);
    if (channel === undefined) throw invalid(pointer, '없는 채널이다');
    if (channel.channel_type !== 'email') throw invalid(pointer, '메일 채널이 아니다');
    return id;
  }

  private recipients(raw: unknown): string[] {
    if (!Array.isArray(raw) || raw.length < 1 || raw.length > 50) throw invalid('/recipients', '받는 사람은 1~50명이다');
    const out: string[] = [];
    raw.forEach((value, index) => {
      if (typeof value !== 'string' || value.length > 254 || !EMAIL.test(value)) throw invalid(`/recipients/${index}`, '메일 주소 모양이 아니다');
      if (out.includes(value)) throw invalid(`/recipients/${index}`, '같은 주소가 두 번 있다');
      out.push(value);
    });
    return out;
  }

  private spec(body: unknown): ReportScheduleSpec {
    const input = object(body);
    const name = typeof input['name'] === 'string' ? input['name'].trim() : '';
    if (name.length < 1 || name.length > 100) throw invalid('/name', '이름은 1~100자다');
    const templateId = String(input['template_id'] ?? '');
    const template = TEMPLATES[templateId];
    if (template === undefined) throw invalid('/template_id', '모르는 템플릿이다');
    const cadence = object(input['cadence']);
    const kind = cadence['kind'];
    const time = typeof cadence['time'] === 'string' ? cadence['time'] : '';
    if (kind !== 'daily' && kind !== 'weekly' && kind !== 'monthly') throw invalid('/cadence/kind', '주기는 daily·weekly·monthly다');
    if (!/^([01][0-9]|2[0-3]):[0-5][0-9]$/.test(time)) throw invalid('/cadence/time', '시각은 HH:mm이다');
    let parsed: Cadence;
    if (kind === 'weekly') {
      const weekday = cadence['weekday'];
      if (typeof weekday !== 'number' || !Number.isInteger(weekday) || weekday < 1 || weekday > 7 || cadence['day'] !== undefined) throw invalid('/cadence/weekday', '매주는 요일(1~7)만 준다');
      parsed = { kind, time, weekday };
    } else if (kind === 'monthly') {
      const day = cadence['day'];
      if (!(day === 'last' || (typeof day === 'number' && Number.isInteger(day) && day >= 1 && day <= 28)) || cadence['weekday'] !== undefined) throw invalid('/cadence/day', '매월은 날(1~28 또는 말일)만 준다');
      parsed = { kind, time, day: day as number | 'last' };
    } else {
      if (cadence['weekday'] !== undefined || cadence['day'] !== undefined) throw invalid('/cadence', '매일에는 요일·날을 주지 않는다');
      parsed = { kind, time };
    }
    if (typeof input['enabled'] !== 'boolean') throw badRequest('enabled는 참·거짓이다.');
    return {
      name,
      template_id: templateId,
      disabled_items: this.disabled(input['disabled_items'], template.widgets, 'urn:problem:app.report.schedule-rejected'),
      cadence: parsed,
      formats: this.formats(input['formats'], '/formats'),
      channel_id: this.channel(input['channel_id'], '/channel_id'),
      recipients: this.recipients(input['recipients']),
      enabled: input['enabled'],
    };
  }

  /** 씨앗: 예약 2개, 이력 6줄(상태를 고루). */
  private seed(nowMs: number): void {
    const weekly: ReportSchedule = {
      id: 'sch1',
      name: '주간 보안 요약',
      template_id: 'report.summary',
      disabled_items: [],
      cadence: { kind: 'weekly', time: '09:00', weekday: 1 },
      formats: ['pdf', 'xlsx'],
      channel_id: 'ch-mail-soc',
      recipients: ['soc-lead@example.com', 'ciso@example.com'],
      enabled: true,
      owner: { user_id: 'u-101', display_name: '김보안' },
      time_zone: REPORT_TIME_ZONE,
      next_run_at: iso(nextRun({ kind: 'weekly', time: '09:00', weekday: 1 }, nowMs)),
      last_run: null,
      created_at: iso(nowMs - 40 * DAY),
      updated_at: iso(nowMs - 12 * DAY),
    };
    const monthly: ReportSchedule = {
      ...weekly,
      id: 'sch2',
      name: '월간 DDoS 보고',
      template_id: 'report.ddos',
      cadence: { kind: 'monthly', time: '08:30', day: 1 },
      formats: ['pdf'],
      recipients: ['noc@example.com'],
      enabled: false,
      next_run_at: null,
      created_at: iso(nowMs - 70 * DAY),
      updated_at: iso(nowMs - 3 * DAY),
    };
    this.schedules.set(weekly.id, weekly);
    this.schedules.set(monthly.id, monthly);

    const lastWeek = cadencePeriod(weekly.cadence, nowMs);
    const weekBefore = { fromMs: lastWeek.fromMs - 7 * DAY, toMs: lastWeek.fromMs };
    const lastMonth = cadencePeriod(monthly.cadence, nowMs);
    const base = (no: number, templateId: string, period: { fromMs: number; toMs: number }, createdMs: number, trigger: ReportRun['trigger'], formats: ReportFormat[]): ReportRun => {
      const compare = compareRange(period.fromMs, period.toMs);
      return {
        id: `run${no}`,
        template: { id: templateId, title: TEMPLATES[templateId]?.title ?? templateId, version: 'v0' },
        from: iso(period.fromMs),
        to: iso(period.toMs),
        compare_from: iso(compare.fromMs),
        compare_to: iso(compare.toMs),
        time_zone: REPORT_TIME_ZONE,
        disabled_items: [],
        formats,
        trigger,
        job_id: null,
        state: 'succeeded',
        reason: null,
        item_errors: [],
        created_at: iso(createdMs),
        started_at: iso(createdMs + 400),
        finished_at: iso(createdMs + 12_400),
        elapsed_ms: 12_000,
        retry_at: null,
        files: formats.map((format, index) => ({ format, size_bytes: format === 'pdf' ? 812_000 : 104_000, sha256: fakeSha(no * 7 + index), available: true, deleted_at: null })),
        deliveries: [],
      };
    };
    const scheduled = { kind: 'schedule' as const, schedule_id: 'sch1', user_id: null, retry_of: null };
    const sent = (atMs: number): ReportRun['deliveries'] => weekly.recipients.map((recipient) => ({ recipient, result: 'accepted' as const, category: null, attached: true, attempts: 1, at: iso(atMs) }));
    const seeds: ReportRun[] = [
      { ...base(1, 'report.summary', lastWeek, lastWeek.toMs + 9 * HOUR, scheduled, ['pdf', 'xlsx']), deliveries: sent(lastWeek.toMs + 9 * HOUR + 13_000) },
      {
        ...base(2, 'report.summary', weekBefore, weekBefore.toMs + 9 * HOUR, scheduled, ['pdf', 'xlsx']),
        state: 'partially_succeeded',
        item_errors: [{ widget_id: 'report.top_attackers', title: '상위 공격자', reason: '질의 시간 초과 — 이 항목을 만들지 못했다' }],
        deliveries: sent(weekBefore.toMs + 9 * HOUR + 31_000),
      },
      {
        ...base(3, 'report.summary', weekBefore, weekBefore.toMs + 9 * HOUR - 5 * MIN, scheduled, ['pdf', 'xlsx']),
        state: 'failed',
        reason: '질의 시간 초과(상위 공격자 항목). 5분 뒤 다시 했다.',
        files: [],
        elapsed_ms: 300_000,
      },
      {
        ...base(4, 'report.ddos', lastMonth, lastMonth.toMs + 8.5 * HOUR, { kind: 'schedule', schedule_id: 'sch2', user_id: null, retry_of: null }, ['pdf']),
        state: 'skipped',
        reason: '건너뜀(서버 정지) — 예약 시각에서 24시간 넘게 늦었다.',
        started_at: null,
        finished_at: null,
        elapsed_ms: null,
        files: [],
      },
      base(5, 'report.summary', { fromMs: lastWeek.toMs - DAY, toMs: lastWeek.toMs }, nowMs - 3 * HOUR, { kind: 'manual', schedule_id: null, user_id: 'u-101', retry_of: null }, ['pdf']),
      {
        ...base(6, 'report.summary', { fromMs: lastMonth.fromMs - 370 * DAY, toMs: lastMonth.toMs - 370 * DAY }, nowMs - 380 * DAY, { kind: 'manual', schedule_id: null, user_id: 'u-101', retry_of: null }, ['pdf', 'xlsx']),
        files: (['pdf', 'xlsx'] as const).map((format, index) => ({ format, size_bytes: 900_000 - index * 800_000, sha256: fakeSha(60 + index), available: false, deleted_at: iso(nowMs - 15 * DAY) })),
      },
    ];
    for (const run of seeds) this.runs.push({ run, pending: null });
  }
}
