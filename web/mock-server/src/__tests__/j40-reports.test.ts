/**
 * 보고서 목(J40)이 reports.yaml을 지키는지 — 응답 모양, 달력 단위 비교(RP-D4), 작업 진행, 권한(읽기 관리자는 보기만), 거절, 감사.
 * 네트워크에 의존하지 않는다(AGENTS.md §6).
 */
import { describe, expect, it } from 'vitest';
import { buildSpecValidators, type SpecFile } from '../spec-schemas.ts';
import { AccessStore, type SessionMode } from '../access.ts';
import { AuditStore } from '../audit.ts';
import { HttpProblem } from '../problems.ts';
import { ReportStore, compareRange, nextRun } from '../reports.ts';
import { routeReports } from '../reports-routes.ts';

const spec = buildSpecValidators();
const NOW_MS = Date.parse('2026-12-25T03:00:00Z'); // 서울 12-25(금) 12:00
const SEOUL = 9 * 3_600_000;
const seoul = (y: number, m: number, d: number, h = 0, min = 0): number => Date.UTC(y, m - 1, d, h, min) - SEOUL;

function check(file: SpecFile, schema: string, value: unknown): void {
  const validate = spec.validator(file, schema);
  expect(validate(value), `${file}#${schema}: ${spec.explain(validate)}`).toBe(true);
}

function setup(mode: SessionMode = 'admin') {
  const audit = new AuditStore(() => NOW_MS, NOW_MS);
  const access = new AccessStore(NOW_MS, mode, (entry) => audit.record(entry));
  const reports = new ReportStore(NOW_MS, { currentUser: () => access.currentUser(), audit: (entry) => audit.record(entry) });
  const call = async (method: string, path: string, body?: unknown, nowMs = NOW_MS): Promise<{ status: number; body?: unknown; problem?: HttpProblem; file?: unknown }> => {
    try {
      const result = await routeReports(reports, access, method, new URL(path, 'http://mock'), async () => body, nowMs);
      if (result === null) throw new Error(`경로가 없다: ${method} ${path}`);
      return { status: result.status, body: result.body, file: result.file };
    } catch (cause) {
      if (cause instanceof HttpProblem) return { status: cause.status, problem: cause };
      throw cause;
    }
  };
  return { audit, call };
}

describe('달력 계산 (시스템 시간대 Asia/Seoul)', () => {
  it('비교 기간: 하루·월요일 주·달이면 바로 앞 같은 단위, 그 밖은 같은 길이 앞', () => {
    expect(compareRange(seoul(2026, 12, 24), seoul(2026, 12, 25))).toEqual({ fromMs: seoul(2026, 12, 23), toMs: seoul(2026, 12, 24) });
    expect(compareRange(seoul(2026, 12, 14), seoul(2026, 12, 21))).toEqual({ fromMs: seoul(2026, 12, 7), toMs: seoul(2026, 12, 14) });
    expect(compareRange(seoul(2026, 11, 1), seoul(2026, 12, 1))).toEqual({ fromMs: seoul(2026, 10, 1), toMs: seoul(2026, 11, 1) });
    expect(compareRange(seoul(2026, 12, 1), seoul(2026, 12, 4))).toEqual({ fromMs: seoul(2026, 11, 28), toMs: seoul(2026, 12, 1) });
  });

  it('다음 실행: 매일·매주 요일·매월 날/말일', () => {
    expect(nextRun({ kind: 'daily', time: '09:00' }, NOW_MS)).toBe(seoul(2026, 12, 26, 9));
    expect(nextRun({ kind: 'weekly', time: '09:00', weekday: 1 }, NOW_MS)).toBe(seoul(2026, 12, 28, 9));
    expect(nextRun({ kind: 'monthly', time: '08:30', day: 'last' }, NOW_MS)).toBe(seoul(2026, 12, 31, 8, 30));
    expect(nextRun({ kind: 'monthly', time: '08:30', day: 1 }, NOW_MS)).toBe(seoul(2027, 1, 1, 8, 30));
  });
});

describe('보고서 목 (reports.yaml)', () => {
  it('씨앗 이력·예약·채널이 계약 모양이고 상태가 고루 있다', async () => {
    const { call } = setup();
    const runs = await call('GET', '/api/v1/reports/runs');
    check('reports.yaml', 'ReportRunListResponse', runs.body);
    const states = new Set((runs.body as { runs: { state: string }[] }).runs.map((run) => run.state));
    expect([...states].sort()).toEqual(['failed', 'partially_succeeded', 'skipped', 'succeeded']);
    check('reports.yaml', 'ReportScheduleListResponse', (await call('GET', '/api/v1/reports/schedules')).body);
    check('alerting.yaml', 'NotificationChannelListResponse', (await call('GET', '/api/v1/notification-channels')).body);
  }, 30_000);

  it('만들기 → 작업 진행 → 끝 → 파일 받기(filename*), 비교 기간은 달력 단위', async () => {
    const { call } = setup();
    const accepted = await call('POST', '/api/v1/reports/runs', { template_id: 'report.summary', from: new Date(seoul(2026, 11, 1)).toISOString(), to: new Date(seoul(2026, 12, 1)).toISOString(), formats: ['pdf', 'xlsx'] });
    expect(accepted.status).toBe(202);
    check('reports.yaml', 'ReportRunAccepted', accepted.body);
    const { run, job_id: jobId } = accepted.body as { run: { id: string; compare_from: string }; job_id: string };
    expect(Date.parse(run.compare_from)).toBe(seoul(2026, 10, 1));
    const running = await call('GET', `/api/v1/jobs/${jobId}`, undefined, NOW_MS + 1_000);
    check('jobs.yaml', 'Job', running.body);
    expect((running.body as { state: string }).state).toBe('running');
    const done = await call('GET', `/api/v1/jobs/${jobId}`, undefined, NOW_MS + 3_000);
    expect((done.body as { state: string }).state).toBe('succeeded');
    const finished = await call('GET', `/api/v1/reports/runs/${run.id}`, undefined, NOW_MS + 3_000);
    check('reports.yaml', 'ReportRun', finished.body);
    expect((finished.body as { files: unknown[] }).files).toHaveLength(2);
    const file = await call('GET', `/api/v1/reports/runs/${run.id}/files/pdf`, undefined, NOW_MS + 3_000);
    expect((file.file as { utf8Name: string }).utf8Name).toBe('보안 요약_2026-10-31_2026-11-30.pdf');
  });

  it('거절: 모르는 템플릿·기간 초과(422 run-rejected), 지운 파일 410, 실패 아닌 줄 다시 시도 409', async () => {
    const { call } = setup();
    expect((await call('POST', '/api/v1/reports/runs', { template_id: 'report.nope', from: '2026-12-01T00:00:00Z', to: '2026-12-02T00:00:00Z', formats: ['pdf'] })).problem?.type).toBe('urn:problem:app.report.run-rejected');
    expect((await call('POST', '/api/v1/reports/runs', { template_id: 'report.summary', from: '2026-01-01T00:00:00Z', to: '2026-12-02T00:00:00Z', formats: ['pdf'] })).problem?.type).toBe('urn:problem:app.report.run-rejected');
    expect((await call('GET', '/api/v1/reports/runs/run6/files/pdf')).problem?.type).toBe('urn:problem:app.report.file-gone');
    expect((await call('POST', '/api/v1/reports/runs/run1/retry')).problem?.type).toBe('urn:problem:app.report.not-retryable');
    const retried = await call('POST', '/api/v1/reports/runs/run3/retry');
    expect(retried.status).toBe(202);
    expect((retried.body as { run: { trigger: { retry_of: string } } }).run.trigger.retry_of).toBe('run3');
  });

  it('예약 만들기·바꾸기·지우기는 감사에 남고, 메일 아닌 채널·주기 칸 짝·받는 사람 모양은 422', async () => {
    const { call, audit } = setup();
    const spec0 = { name: '일간', template_id: 'report.summary', cadence: { kind: 'daily', time: '07:00' }, formats: ['pdf'], channel_id: 'ch-mail-soc', recipients: ['a@example.com'], enabled: true };
    const created = await call('POST', '/api/v1/reports/schedules', spec0);
    expect(created.status).toBe(201);
    check('reports.yaml', 'ReportSchedule', created.body);
    const id = (created.body as { id: string }).id;
    expect((await call('PUT', `/api/v1/reports/schedules/${id}`, { ...spec0, enabled: false })).status).toBe(200);
    expect((await call('DELETE', `/api/v1/reports/schedules/${id}`)).status).toBe(204);
    const writes = audit.list(new URLSearchParams({ limit: '100', from: '2026-01-01T00:00:00Z', to: '2027-01-01T00:00:00Z' })).events.filter((event) => event.action === 'reports:schedule:write');
    expect(writes.length).toBe(3);
    expect((await call('POST', '/api/v1/reports/schedules', { ...spec0, channel_id: 'ch-webhook-chat' })).problem?.items?.[0]?.pointer).toBe('/channel_id');
    expect((await call('POST', '/api/v1/reports/schedules', { ...spec0, cadence: { kind: 'daily', time: '07:00', weekday: 1 } })).problem?.type).toBe('urn:problem:app.report.schedule-rejected');
    expect((await call('POST', '/api/v1/reports/schedules', { ...spec0, recipients: ['x\r\nBcc: y@example.com'] })).problem?.items?.[0]?.pointer).toBe('/recipients/0');
    const test = await call('POST', '/api/v1/reports/schedule-tests', spec0);
    expect(test.status).toBe(202);
    expect((test.body as { run: { trigger: { kind: string; schedule_id: null } } }).run.trigger).toMatchObject({ kind: 'test', schedule_id: null });
  });

  it('읽기 관리자: 이력·예약 보기만 — 만들기·받기·예약 쓰기·다시 보내기는 403', async () => {
    const { call } = setup('readonly');
    expect((await call('GET', '/api/v1/reports/runs')).status).toBe(200);
    expect((await call('GET', '/api/v1/reports/schedules')).status).toBe(200);
    expect((await call('POST', '/api/v1/reports/runs', { template_id: 'report.summary', from: '2026-12-01T00:00:00Z', to: '2026-12-02T00:00:00Z', formats: ['pdf'] })).status).toBe(403);
    expect((await call('GET', '/api/v1/reports/runs/run1/files/pdf')).status).toBe(403);
    expect((await call('POST', '/api/v1/reports/schedules/sch1/test')).status).toBe(403);
    expect((await call('POST', '/api/v1/reports/runs/run1/deliveries', { channel_id: 'ch-mail-soc', recipients: ['a@example.com'] })).status).toBe(403);
  });
});
