/**
 * J40 Report › 받기·예약·이력 + 달력 단위 비교(RP-D4)·시스템 시간대(RP-D3). fetch 대역(AGENTS.md §6).
 *
 * - 비교 기간: 하루·월요일 시작 주·달이면 바로 앞 같은 단위(길이가 달라도), 그 밖은 같은 길이 앞. 보고서 화면만(대시보드는 같은 길이 앞).
 * - 받기: 지금 탭 보드·기간 그대로 `POST /reports/runs` → 작업 진행 → 결과 줄.
 * - 예약: `?new=1&template=&preset=`이면 주기 기본값(지난주 → 매주 월 09:00)·받는 사람 = 내 메일로 채운 새 예약. 저장 본문은 계약 그대로.
 * - 이력: `?run=` = 그 줄의 옆 패널(메일 링크). 다시 시도·받기·같은 조건으로 열기.
 * - 읽기 관리자: 보기·만들어진 파일 받기만(새로 만들기·예약·다시 시도·다시 보내기 숨김 — access.md §4.2).
 */
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ReportRun, ReportSchedule } from '@web/api-client';
import { ContentCatalog } from '../../../../mock-server/src/content.ts';
import { App } from '../App.tsx';
import { compareRangeFor, comparisonRange, describeRange, learnSystemTimeZone, presetRange, resetSystemTimeZone, systemTimeZone, zonedMs } from '../content/report.ts';
import { cadenceText, defaultCadence, idParam, newScheduleRequest, parseRecipients, reopenHref, specOf, newDraft, compareText, triggerText } from '../report/model.ts';
import { ReportActions } from '../report/ReportActions.tsx';
import { ReportHistoryPage } from '../report/ReportHistoryPage.tsx';
import { ReportSchedulesPage } from '../report/ReportSchedulesPage.tsx';

const at = (y: number, m: number, d: number, h = 0): number => zonedMs(y, m, d, h);

afterEach(() => {
  resetSystemTimeZone();
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

describe('달력 단위 비교 기간 (RP-D4, 시스템 시간대)', () => {
  it('하루 → 그 전날, 월요일 주 → 그 전 주, 달 → 전달(길이가 달라도), 그 밖 → 같은 길이 앞', () => {
    expect(systemTimeZone()).toBe('Asia/Seoul');
    const day = { fromMs: at(2026, 12, 9), toMs: at(2026, 12, 10) };
    expect(comparisonRange(day)).toEqual({ fromMs: at(2026, 12, 8), toMs: at(2026, 12, 9) });
    const week = { fromMs: at(2026, 12, 21), toMs: at(2026, 12, 28) };
    expect(comparisonRange(week)).toEqual({ fromMs: at(2026, 12, 14), toMs: at(2026, 12, 21) });
    // 11월(30일) → 10월(31일). 같은 길이 앞이면 10-02 ~ 11-01이었다.
    const november = { fromMs: at(2026, 11, 1), toMs: at(2026, 12, 1) };
    expect(comparisonRange(november)).toEqual({ fromMs: at(2026, 10, 1), toMs: at(2026, 11, 1) });
    // 3월 → 2월(28일).
    expect(comparisonRange({ fromMs: at(2027, 3, 1), toMs: at(2027, 4, 1) })).toEqual({ fromMs: at(2027, 2, 1), toMs: at(2027, 3, 1) });
    // 화요일 시작 7일, 3일 기간 → 같은 길이 앞.
    expect(comparisonRange({ fromMs: at(2026, 12, 22), toMs: at(2026, 12, 29) })).toEqual({ fromMs: at(2026, 12, 15), toMs: at(2026, 12, 22) });
    expect(comparisonRange({ fromMs: at(2026, 12, 1), toMs: at(2026, 12, 4) })).toEqual({ fromMs: at(2026, 11, 28), toMs: at(2026, 12, 1) });
    // 프리셋 "지난달"의 비교 = 전전달.
    const lastMonth = presetRange('last_month', at(2026, 12, 25, 15));
    expect(describeRange(comparisonRange(lastMonth))).toBe('2026-10-01 ~ 2026-10-31');
  });

  it('보고서 화면만 달력 단위 — 대시보드의 previous_period는 같은 길이 바로 앞 그대로', () => {
    const november = { fromMs: at(2026, 11, 1), toMs: at(2026, 12, 1) };
    expect(compareRangeFor({ menu: { section: 'report', order: 10, label: 'x' } }, november).fromMs).toBe(at(2026, 10, 1));
    expect(compareRangeFor({ menu: { section: 'dashboard', order: 10, label: 'x' } }, november).fromMs).toBe(at(2026, 10, 2));
    expect(compareRangeFor({ menu: null }, november).fromMs).toBe(at(2026, 10, 2));
  });

  it('시스템 시간대: server가 준 IANA 이름만 받는다 — 일광 절약 시간 지역도 날 경계로 센다', () => {
    expect(learnSystemTimeZone('+09:00')).toBe(false);
    expect(learnSystemTimeZone('Not/AZone')).toBe(false);
    expect(learnSystemTimeZone('America/New_York')).toBe(true);
    // 2026-11-01은 서머타임이 끝나는 날(25시간). 하루 비교는 그래도 "그 전날 0시~".
    const day = { fromMs: zonedMs(2026, 11, 2), toMs: zonedMs(2026, 11, 3) };
    expect(comparisonRange(day)).toEqual({ fromMs: zonedMs(2026, 11, 1), toMs: zonedMs(2026, 11, 2) });
    expect(zonedMs(2026, 11, 2) - zonedMs(2026, 11, 1)).toBe(25 * 3_600_000);
    expect(compareText({ from: new Date(zonedMs(2026, 11, 1)).toISOString(), to: new Date(zonedMs(2026, 12, 1)).toISOString(), compare_from: new Date(zonedMs(2026, 10, 1)).toISOString(), compare_to: new Date(zonedMs(2026, 11, 1)).toISOString() })).toBe(
      '2026-10-01 ~ 2026-10-31 (31일 — 이번 30일)',
    );
  });
});

describe('예약·이력 규칙', () => {
  it('주기 기본값·글자, 받는 사람 검사, 주소 칸', () => {
    expect(defaultCadence('last_week')).toEqual({ kind: 'weekly', time: '09:00', weekday: 1 });
    expect(defaultCadence('yesterday')).toEqual({ kind: 'daily', time: '09:00' });
    expect(cadenceText({ kind: 'monthly', time: '08:30', day: 'last' })).toBe('매월 말일 08:30');
    expect(cadenceText({ kind: 'weekly', time: '09:00', weekday: 1 })).toBe('매주 월 09:00');
    expect(parseRecipients('a@example.com, B@example.com\nA@example.com').list).toEqual(['a@example.com', 'B@example.com']);
    expect(parseRecipients('bad\r\nx@example.com').errors).toEqual(['메일 주소 모양이 아니다: bad']);
    expect(parseRecipients('  ').errors).toEqual(['받는 사람을 한 명 이상 적는다']);
    expect(parseRecipients(Array.from({ length: 51 }, (_, n) => `u${n}@example.com`).join('\n')).errors[0]).toMatch(/50명까지/);
    expect(idParam('#/report/history?run=run12', 'run')).toBe('run12');
    expect(idParam('#/report/history?run=../x', 'run')).toBeNull();
    expect(newScheduleRequest('#/report/schedules?new=1&template=report.ddos&preset=last_month')).toEqual({ template: 'report.ddos', preset: 'last_month' });
    expect(newScheduleRequest('#/report/schedules?new=1&template=<x>&preset=constructor')).toEqual({ template: null, preset: null });
    expect(reopenHref({ template: { id: 'report.summary', title: 't', version: 'v0' }, from: '2026-11-30T15:00:00Z', to: '2026-12-31T15:00:00Z' })).toBe(
      '#/board/report.summary?from=2026-11-30T15%3A00%3A00Z&to=2026-12-31T15%3A00%3A00Z',
    );
  });

  it('새 예약 초안 → 계약 본문(다른 종류의 주기 칸 없음), 오류는 칸마다', () => {
    const draft = newDraft('report.summary', '보안 요약', 'last_week', 'me@example.com', 'ch-mail-soc');
    expect(draft.name).toBe('주간 보안 요약');
    expect(specOf(draft).spec).toEqual({
      name: '주간 보안 요약',
      template_id: 'report.summary',
      cadence: { kind: 'weekly', time: '09:00', weekday: 1 },
      formats: ['pdf'],
      channel_id: 'ch-mail-soc',
      recipients: ['me@example.com'],
      enabled: true,
    });
    const broken = specOf({ ...draft, name: ' ', formats: [], channelId: '', recipients: '', cadence: { kind: 'daily', time: '25:00', weekday: 3 } });
    expect(broken.spec).toBeNull();
    expect(Object.keys(broken.errors).sort()).toEqual(['channel', 'formats', 'name', 'recipients', 'time']);
    expect(specOf({ ...draft, cadence: { kind: 'daily', time: '07:00', weekday: 3 } }).spec?.cadence).toEqual({ kind: 'daily', time: '07:00' });
  });
});

// ---------------------------------------------------------------- 화면

const iso = (ms: number): string => new Date(ms).toISOString();

function runOf(patch: Partial<ReportRun> & Pick<ReportRun, 'id'>): ReportRun {
  return {
    template: { id: 'report.summary', title: '보안 요약', version: 'v0' },
    from: iso(at(2026, 12, 14)),
    to: iso(at(2026, 12, 21)),
    compare_from: iso(at(2026, 12, 7)),
    compare_to: iso(at(2026, 12, 14)),
    time_zone: 'Asia/Seoul',
    disabled_items: [],
    formats: ['pdf'],
    trigger: { kind: 'manual', schedule_id: null, user_id: 'u-101', retry_of: null },
    job_id: null,
    state: 'succeeded',
    reason: null,
    item_errors: [],
    created_at: iso(at(2026, 12, 21, 9)),
    started_at: iso(at(2026, 12, 21, 9)),
    finished_at: iso(at(2026, 12, 21, 9) + 12_000),
    elapsed_ms: 12_000,
    retry_at: null,
    files: [{ format: 'pdf', size_bytes: 812_000, sha256: 'a'.repeat(64), available: true, deleted_at: null }],
    deliveries: [],
    ...patch,
  };
}

const SCHEDULE: ReportSchedule = {
  id: 'sch1',
  name: '주간 보안 요약',
  template_id: 'report.summary',
  disabled_items: [],
  cadence: { kind: 'weekly', time: '09:00', weekday: 1 },
  formats: ['pdf', 'xlsx'],
  channel_id: 'ch-mail-soc',
  recipients: ['soc-lead@example.com'],
  enabled: true,
  owner: { user_id: 'u-101', display_name: '김보안' },
  time_zone: 'Asia/Seoul',
  next_run_at: iso(at(2026, 12, 28, 9)),
  last_run: { id: 'run1', state: 'failed', finished_at: iso(at(2026, 12, 21, 9)) },
  created_at: iso(at(2026, 11, 1)),
  updated_at: iso(at(2026, 12, 1)),
};

interface Call {
  readonly method: string;
  readonly path: string;
  readonly body: unknown;
}

type Handler = (call: Call) => { readonly status: number; readonly body?: unknown } | null;

function serve(handler: Handler, session: 'admin' | 'readonly' | null = null): Call[] {
  const calls: Call[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
      const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
      const call = { method: init?.method ?? 'GET', path: `${url.pathname}${url.search}`, body: init?.body === undefined ? undefined : JSON.parse(String(init.body)) };
      calls.push(call);
      const json = (status: number, body?: unknown): Response =>
        new Response(body === undefined ? null : JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json', 'X-Request-Id': 't' } });
      if (url.pathname === '/api/v1/session' && session !== null) {
        return json(200, {
          user: { id: 'u-1', login_id: session, display_name: session, email: 'me@example.com', kind: session },
          permissions: session === 'admin' ? ['view', 'change', 'export'] : ['view'],
          must_change_password: false,
          kiosk: false,
          expires_at: '2099-01-01T00:00:00Z',
        });
      }
      const answer = handler(call);
      if (answer !== null) return json(answer.status, answer.body);
      return json(404, { type: 'urn:problem:common.not-found', title: '없음', status: 404 });
    }),
  );
  return calls;
}

const CHANNELS = {
  channels: [
    { id: 'ch-mail-soc', name: '사내 메일', channel_type: 'email', enabled: true, email: { smtp_host: 'smtp.example.com', smtp_port: 587, starttls: true, from_address: 'noreply@example.com', recipients: [] } },
    { id: 'ch-webhook', name: '메신저', channel_type: 'webhook', enabled: true },
  ],
};
const REPORT_BOARDS = {
  pack_version: 't',
  items: [
    { id: 'report.summary', title: '보안 요약', menu: { section: 'report', order: 10, label: '보안 요약', tab: 'overview' } },
    { id: 'report.ddos', title: 'DDoS 보고서', menu: { section: 'report', order: 40, label: 'DDoS', tab: 'ddos', tab_label: 'DDoS' } },
  ],
};

describe('Report 머리 — PDF·Excel 받기', () => {
  beforeEach(() => {
    // 받기가 끝나면 링크를 눌러 내려받는다 — jsdom은 이동을 못 하니 누르기만 막는다.
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => undefined);
  });

  it('지금 탭 보드·기간 그대로 만들고 → 진행 → 결과 줄(다시 받기·이력)', async () => {
    const range = { fromMs: at(2026, 12, 14), toMs: at(2026, 12, 21) };
    let polls = 0;
    const calls = serve((call) => {
      if (call.method === 'POST' && call.path === '/api/v1/reports/runs') return { status: 202, body: { run: runOf({ id: 'run7', state: 'pending', files: [] }), job_id: 'job-report-1' } };
      if (call.path === '/api/v1/jobs/job-report-1') {
        polls += 1;
        return { status: 200, body: { id: 'job-report-1', kind: 'report.generate', state: polls < 2 ? 'running' : 'succeeded', created_at: iso(0), created_by: 'u', progress: { done: polls < 2 ? 3 : 9, total: 9, unit: 'targets' } } };
      }
      if (call.path === '/api/v1/reports/runs/run7') return { status: 200, body: runOf({ id: 'run7', template: { id: 'report.ddos', title: 'DDoS 보고서', version: 'v0' } }) };
      return null;
    });
    render(<ReportActions templateId="report.ddos" range={range} preset="last_week" />);
    fireEvent.click(screen.getByRole('button', { name: 'PDF 받기' }));
    await waitFor(() => expect(screen.getByRole('status').textContent).toMatch(/만드는 중 3\/9|기다리는 중/), { timeout: 3000 });
    await waitFor(() => expect(screen.getByRole('status').textContent).toContain('다 됨'), { timeout: 5000 });
    const post = calls.find((call) => call.method === 'POST');
    expect(post?.body).toEqual({ template_id: 'report.ddos', from: iso(range.fromMs), to: iso(range.toMs), formats: ['pdf'] });
    expect(screen.getByRole('status').textContent).toContain('PDF 793 KB');
    expect(screen.getByRole('link', { name: '다시 받기' }).getAttribute('href')).toBe('/api/v1/reports/runs/run7/files/pdf');
    expect(screen.getByRole('link', { name: '이력' }).getAttribute('href')).toBe('#/report/history?run=run7');
    expect(HTMLAnchorElement.prototype.click).toHaveBeenCalled();
    // 예약 = 이 템플릿·이 기간의 주기로 새 예약.
    expect(screen.getByRole('link', { name: '예약' }).getAttribute('href')).toBe('#/report/schedules?new=1&template=report.ddos&preset=last_week');
  });
});

describe('Report › 이력', () => {
  beforeEach(() => {
    globalThis.location.hash = '#/report/history?run=run3';
  });

  it('?run= = 그 줄의 옆 패널(메일 링크), 실패 줄은 이유·다시 시도, 같은 조건으로 열기, 만든 주체 = 예약 이름', async () => {
    const failed = runOf({ id: 'run3', state: 'failed', reason: '질의 시간 초과(상위 공격자 항목).', files: [], trigger: { kind: 'schedule', schedule_id: 'sch1', user_id: null, retry_of: null } });
    const calls = serve((call) => {
      if (call.path.startsWith('/api/v1/reports/runs?')) return { status: 200, body: { runs: [runOf({ id: 'run4' }), failed], page: { next_cursor: null, has_more: false } } };
      if (call.path === '/api/v1/reports/schedules') return { status: 200, body: { schedules: [SCHEDULE] } };
      if (call.method === 'POST' && call.path === '/api/v1/reports/runs/run3/retry') return { status: 202, body: { run: runOf({ id: 'run9', state: 'pending' }), job_id: 'job-report-9' } };
      if (call.path === '/api/v1/jobs/job-report-9') return { status: 200, body: { id: 'job-report-9', kind: 'report.generate', state: 'succeeded', created_at: iso(0), created_by: 'u' } };
      if (call.path === '/api/v1/reports/runs/run9') return { status: 200, body: runOf({ id: 'run9', trigger: { kind: 'retry', schedule_id: 'sch1', user_id: 'u-1', retry_of: 'run3' } }) };
      return null;
    });
    render(<ReportHistoryPage />);
    const panel = await screen.findByLabelText('보고서 이력: 보안 요약');
    expect(within(panel).getByText(/질의 시간 초과/)).toBeTruthy();
    expect(within(panel).getByText('2026-12-07 ~ 2026-12-13')).toBeTruthy();
    expect(within(panel).getByRole('link', { name: '같은 조건으로 열기' }).getAttribute('href')).toBe(reopenHref(failed));
    // 만든 주체 열은 기본으로 숨긴다(2026-12-29) — 옆 패널 머리에 "run · 예약 이름"으로 있다.
    expect(within(panel).getAllByText(/주간 보안 요약/).length).toBeGreaterThan(0);
    fireEvent.click(within(panel).getByRole('button', { name: '다시 시도' }));
    await waitFor(() => expect(calls.some((call) => call.method === 'POST' && call.path === '/api/v1/reports/runs/run3/retry')).toBe(true));
    await waitFor(() => expect(globalThis.location.hash).toBe('#/report/history?run=run9'), { timeout: 4000 });
    expect(triggerText(runOf({ id: 'x', trigger: { kind: 'test', schedule_id: null, user_id: 'u', retry_of: null } }), new Map())).toBe('보내 보기(저장 전)');
  });
});

describe('Report › 예약', () => {
  it('?new=1&template&preset → 매주 월 09:00·지난주·받는 사람 비어 있음(세션 없음), 저장 본문 = 계약, 지금 보내 보기(저장 전)', async () => {
    globalThis.location.hash = '#/report/schedules?new=1&template=report.ddos&preset=last_week';
    let tested = 0;
    const calls = serve((call) => {
      if (call.path === '/api/v1/reports/schedules' && call.method === 'GET') return { status: 200, body: { schedules: [] } };
      if (call.path.startsWith('/api/v1/content/boards')) return { status: 200, body: REPORT_BOARDS };
      if (call.path === '/api/v1/notification-channels') return { status: 200, body: CHANNELS };
      if (call.path === '/api/v1/reports/schedule-tests') {
        tested += 1;
        return { status: 202, body: { run: runOf({ id: 'run20', state: 'pending' }), job_id: 'job-report-20' } };
      }
      if (call.path === '/api/v1/jobs/job-report-20') return { status: 200, body: { id: 'job-report-20', kind: 'report.generate', state: 'succeeded', created_at: iso(0), created_by: 'u' } };
      if (call.path === '/api/v1/reports/runs/run20')
        return { status: 200, body: runOf({ id: 'run20', trigger: { kind: 'test', schedule_id: null, user_id: 'u', retry_of: null }, deliveries: [{ recipient: 'ciso@example.com', result: 'accepted', category: null, attached: true, attempts: 1, at: iso(0) }] }) };
      if (call.path === '/api/v1/reports/schedules' && call.method === 'POST') return { status: 201, body: { ...SCHEDULE, id: 'sch9', name: (call.body as { name: string }).name, template_id: 'report.ddos', last_run: null } };
      return null;
    });
    render(<ReportSchedulesPage />);
    const panel = await screen.findByLabelText('새 보고서 예약');
    expect((within(panel).getByLabelText('이름') as HTMLInputElement).value).toBe('주간 DDoS 보고서');
    expect((within(panel).getByLabelText('보고서') as HTMLSelectElement).value).toBe('report.ddos');
    expect(within(panel).getByRole('button', { name: '매주' }).getAttribute('aria-pressed')).toBe('true');
    expect((within(panel).getByLabelText('요일') as HTMLSelectElement).value).toBe('1');
    expect(within(panel).getByText(/보낼 기간: 지난주\(월~일\)/)).toBeTruthy();
    // 메일 채널만 고를 수 있다.
    expect(within(within(panel).getByLabelText('메일 서버(알림 통지 채널)')).queryByText('메신저')).toBeNull();
    // 받는 사람이 비면 저장하지 않고 칸 아래 이유.
    fireEvent.click(within(panel).getByRole('button', { name: '저장' }));
    expect(within(panel).getByText('받는 사람을 한 명 이상 적는다')).toBeTruthy();
    fireEvent.change(within(panel).getByLabelText(/받는 사람/), { target: { value: 'ciso@example.com' } });
    fireEvent.click(within(panel).getByRole('checkbox', { name: 'Excel' }));
    fireEvent.click(within(panel).getByRole('button', { name: '지금 한 번 보내 보기' }));
    await waitFor(() => expect(within(panel).getByText(/보내 봄 — 다 됨 · PDF 793 KB · 생성 12초 · 1명 넘김/)).toBeTruthy(), { timeout: 4000 });
    expect(tested).toBe(1);
    fireEvent.click(within(panel).getByRole('button', { name: '저장' }));
    await waitFor(() => expect(calls.some((call) => call.method === 'POST' && call.path === '/api/v1/reports/schedules')).toBe(true));
    expect(calls.find((call) => call.method === 'POST' && call.path === '/api/v1/reports/schedules')?.body).toEqual({
      name: '주간 DDoS 보고서',
      template_id: 'report.ddos',
      cadence: { kind: 'weekly', time: '09:00', weekday: 1 },
      formats: ['pdf', 'xlsx'],
      channel_id: 'ch-mail-soc',
      recipients: ['ciso@example.com'],
      enabled: true,
    });
    await waitFor(() => expect(screen.getByRole('status').textContent).toMatch(/저장했다 — 주간 DDoS 보고서 · 매주 월 09:00/));
  });
});

describe('읽기 관리자 — 보기·받기만 (access.md §4.2)', () => {
  it('이력: 목록·상세·만들어진 파일 받기는 보이고 다시 시도·다시 보내기는 없다. 예약: 새 예약·저장·보내 보기 없음, 폼 잠금', async () => {
    globalThis.location.hash = '#/report/history?run=run4';
    serve((call) => {
      if (call.path.startsWith('/api/v1/reports/runs?')) return { status: 200, body: { runs: [runOf({ id: 'run4', state: 'failed', files: [{ format: 'pdf', size_bytes: 10, sha256: 'b'.repeat(64), available: true, deleted_at: null }] })], page: { next_cursor: null, has_more: false } } };
      if (call.path === '/api/v1/reports/schedules') return { status: 200, body: { schedules: [SCHEDULE] } };
      if (call.path.startsWith('/api/v1/content/boards')) return { status: 200, body: REPORT_BOARDS };
      if (call.path === '/api/v1/notification-channels') return { status: 200, body: CHANNELS };
      return null;
    }, 'readonly');
    render(<App authBypass={false} />);
    const panel = await screen.findByLabelText('보고서 이력: 보안 요약', {}, { timeout: 4000 });
    expect(within(panel).getByRole('link', { name: '같은 조건으로 열기' })).toBeTruthy();
    expect(within(panel).queryByRole('button', { name: '다시 시도' })).toBeNull();
    expect(within(panel).queryByRole('button', { name: '다시 보내기' })).toBeNull();
    expect(within(panel).getByRole('link', { name: '받기' }).getAttribute('href')).toBe('/api/v1/reports/runs/run4/files/pdf');
    expect(within(panel).getByText(/읽기 관리자 — 보기·받기만/)).toBeTruthy();

    await act(async () => {
      globalThis.location.hash = '#/report/schedules?schedule=sch1';
      globalThis.dispatchEvent(new HashChangeEvent('hashchange'));
    });
    const schedulePanel = await screen.findByLabelText('보고서 예약: 주간 보안 요약', {}, { timeout: 4000 });
    expect(within(schedulePanel).queryByRole('button', { name: '지금 한 번 보내 보기' })).toBeNull();
    expect(within(schedulePanel).queryByRole('button', { name: /저장/ })).toBeNull();
    expect(within(schedulePanel).getByLabelText('이름').closest('fieldset')?.disabled).toBe(true);
    expect(screen.queryByRole('button', { name: '새 예약' })).toBeNull();
  });
});

describe('Report 보드 머리 — 역할별', () => {
  const catalog = new ContentCatalog();
  const context = { registeredTypeCodes: new Set(Array.from({ length: 64 }, (_, n) => n)), unavailable: new Set<string>() };
  const content: Handler = (call) => {
    const path = call.path.split('?')[0] ?? '';
    if (path === '/api/v1/content/boards') return { status: 200, body: catalog.list(null, context) };
    if (path.startsWith('/api/v1/content/boards/')) return { status: 200, body: catalog.get(decodeURIComponent(path.slice('/api/v1/content/boards/'.length)), context) };
    if (path === '/api/v1/content/entities') return { status: 200, body: catalog.entities() };
    if (path === '/api/v1/stats/query') return { status: 200, body: { meta: { engine: 'clickhouse', engine_default_used: true, took_ms: 1, scanned_rows: 0, returned_rows: 0, truncated: false, request_id: 't' }, result: { columns: [], rows: [] } } };
    return null;
  };

  for (const [role, visible] of [['admin', true], ['readonly', false]] as const) {
    it(`${role}: 받기·예약 ${visible ? '보임' : '숨김(보기만)'}, 머리에 시간대·비교 기간`, async () => {
      globalThis.location.hash = '#/report';
      serve(content, role);
      render(<App authBypass={false} />);
      const head = await screen.findByLabelText('보고서 머리', {}, { timeout: 5000 });
      expect(within(head).getByText('Asia/Seoul')).toBeTruthy();
      if (visible) {
        expect(await screen.findByRole('button', { name: 'PDF 받기' })).toBeTruthy();
        expect(screen.getByRole('button', { name: 'Excel 받기' })).toBeTruthy();
        expect(screen.getByTitle(/정해진 시각에 만들어 메일로/).getAttribute('href')).toMatch(/^#\/report\/schedules\?new=1&template=report\.summary/);
      } else {
        expect(await screen.findByText('읽기 관리자 — 보기만')).toBeTruthy();
        expect(screen.queryByRole('button', { name: 'PDF 받기' })).toBeNull();
        expect(screen.queryByTitle(/정해진 시각에 만들어 메일로/)).toBeNull();
      }
    });
  }
});
