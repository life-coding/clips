/**
 * 보고서 만들기·이력·받기·다시 보내기·예약 (spec/openapi/reports.yaml, H38). Report 화면(J40)이 쓴다.
 *
 * 타입은 생성물에서 온다. 여기서는 경로와 호출 모양만 둔다. 진행률은 작업 경로(`getJob`, jobs.ts)로 본다.
 * 권한(reports.yaml §5): 만들기·다시 시도는 `change`, 파일 받기는 `export`, 다시 보내기·예약 쓰기·보내 보기는 `change` —
 * 읽기 관리자는 이력·예약 **보기**만 된다. 화면이 단추를 숨기는 것은 편의이고 막는 것은 server다.
 */
import { getJson, query, sendJson, type RequestOptions } from './http.js';
import type { components } from './generated/reports.js';

type Schemas = components['schemas'];

export type ReportRun = Schemas['ReportRun'];
export type ReportRunState = Schemas['RunState'];
export type ReportRunRequest = Schemas['ReportRunRequest'];
export type ReportRunAccepted = Schemas['ReportRunAccepted'];
export type ReportRunListResponse = Schemas['ReportRunListResponse'];
export type ReportFormat = Schemas['ReportFormat'];
export type ReportFile = Schemas['ReportFile'];
export type ReportDelivery = Schemas['ReportDelivery'];
export type ReportDeliveryRequest = Schemas['DeliveryRequest'];
export type ReportCadence = Schemas['Cadence'];
export type ReportSchedule = Schemas['ReportSchedule'];
export type ReportScheduleSpec = Schemas['ReportScheduleSpec'];
export type ReportScheduleListResponse = Schemas['ReportScheduleListResponse'];

/** 작업 종류(reports.yaml §1). 진행률 화면이 종류 이름을 흩어 쓰지 않게. */
export const REPORT_GENERATE_KIND = 'report.generate';
export const REPORT_DELIVER_KIND = 'report.deliver';

const runPath = (runId: string, rest = ''): string => `/api/v1/reports/runs/${encodeURIComponent(runId)}${rest}`;
const schedulePath = (scheduleId: string, rest = ''): string => `/api/v1/reports/schedules/${encodeURIComponent(scheduleId)}${rest}`;

export interface ReportRunFilter {
  readonly scheduleId?: string;
  readonly states?: readonly ReportRunState[];
  readonly cursor?: string;
  readonly limit?: number;
}

/** 이력(최근 것부터). 상태는 여러 번 줄 수 있다(`state=a&state=b`). */
export function listReportRuns(filter: ReportRunFilter = {}, options?: RequestOptions): Promise<ReportRunListResponse> {
  const base = query({ schedule_id: filter.scheduleId, cursor: filter.cursor, limit: filter.limit });
  const states = (filter.states ?? []).map((state) => `state=${encodeURIComponent(state)}`).join('&');
  const suffix = states.length === 0 ? base : base.length === 0 ? `?${states}` : `${base}&${states}`;
  return getJson(`/api/v1/reports/runs${suffix}`, options);
}

/** 수시 만들기(화면의 "PDF 받기·Excel 받기"). 곧바로 202 — 진행률은 `job_id`. 메일은 보내지 않는다. */
export function createReportRun(body: ReportRunRequest, options?: RequestOptions): Promise<ReportRunAccepted> {
  return sendJson('POST', '/api/v1/reports/runs', body, options);
}

export function getReportRun(runId: string, options?: RequestOptions): Promise<ReportRun> {
  return getJson(runPath(runId), options);
}

/**
 * 파일을 받는 주소. 브라우저가 직접 받게 링크만 준다(jobs.ts `exportDownloadUrl`과 같은 이유 — 메모리에 올리지 않는다).
 * 지운 파일이면 server가 `410 app.report.file-gone`.
 */
export function reportFileUrl(runId: string, format: ReportFormat): string {
  return runPath(runId, `/files/${encodeURIComponent(format)}`);
}

/** 실패·건너뜀을 같은 조건으로 다시(새 실행). 그 밖은 `409 app.report.not-retryable`. */
export function retryReportRun(runId: string, options?: RequestOptions): Promise<ReportRunAccepted> {
  return sendJson('POST', runPath(runId, '/retry'), undefined, options);
}

/** 다시 보내기 — 이미 만든 파일을 이번만 쓸 받는 사람에게. 감사에 받는 사람이 남는다. */
export function deliverReportRun(runId: string, body: ReportDeliveryRequest, options?: RequestOptions): Promise<ReportRunAccepted> {
  return sendJson('POST', runPath(runId, '/deliveries'), body, options);
}

export function listReportSchedules(options?: RequestOptions): Promise<ReportScheduleListResponse> {
  return getJson('/api/v1/reports/schedules', options);
}

export function getReportSchedule(scheduleId: string, options?: RequestOptions): Promise<ReportSchedule> {
  return getJson(schedulePath(scheduleId), options);
}

/** 예약 만들기(감사). 만든 사람이 소유자다. 거절은 `422 app.report.schedule-rejected`(`errors[].pointer`). */
export function createReportSchedule(body: ReportScheduleSpec, options?: RequestOptions): Promise<ReportSchedule> {
  return sendJson('POST', '/api/v1/reports/schedules', body, options);
}

export function updateReportSchedule(scheduleId: string, body: ReportScheduleSpec, options?: RequestOptions): Promise<ReportSchedule> {
  return sendJson('PUT', schedulePath(scheduleId), body, options);
}

export function deleteReportSchedule(scheduleId: string, options?: RequestOptions): Promise<void> {
  return sendJson('DELETE', schedulePath(scheduleId), undefined, options);
}

/** 지금 한 번 보내 보기 — 저장한 예약, 주기에 맞는 지난 기간. */
export function testReportSchedule(scheduleId: string, options?: RequestOptions): Promise<ReportRunAccepted> {
  return sendJson('POST', schedulePath(scheduleId, '/test'), undefined, options);
}

/** 저장 전 시험 — 본문의 예약 내용으로. 예약은 저장하지 않는다. */
export function testUnsavedReportSchedule(body: ReportScheduleSpec, options?: RequestOptions): Promise<ReportRunAccepted> {
  return sendJson('POST', '/api/v1/reports/schedule-tests', body, options);
}

/** 상태의 사람이 읽는 이름. 화면마다 다르게 쓰지 않는다. */
export const REPORT_RUN_STATE_LABELS: Readonly<Record<ReportRunState, string>> = Object.freeze({
  pending: '기다리는 중',
  running: '만드는 중',
  succeeded: '성공',
  partially_succeeded: '일부 성공',
  failed: '실패',
  skipped: '건너뜀',
});

/** 상태별 색조(design-system `StatusTone`). 일부 성공은 성공·실패 어느 쪽으로도 칠하지 않는다(jobs.ts와 같은 이유). */
export const REPORT_RUN_STATE_TONES: Readonly<Record<ReportRunState, 'neutral' | 'good' | 'warning' | 'serious' | 'critical'>> = Object.freeze({
  pending: 'neutral',
  running: 'neutral',
  succeeded: 'good',
  partially_succeeded: 'warning',
  failed: 'critical',
  skipped: 'serious',
});

/** 아직 도는 중인가. */
export function reportRunActive(run: Pick<ReportRun, 'state'>): boolean {
  return run.state === 'pending' || run.state === 'running';
}

/** 다시 시도할 수 있는 상태인가(reports.yaml `retryReportRun` 409 규칙). */
export function reportRunRetryable(run: Pick<ReportRun, 'state'>): boolean {
  return run.state === 'failed' || run.state === 'skipped';
}

/** 받을 수 있는 파일(지우지 않은 것). */
export function availableReportFiles(run: Pick<ReportRun, 'files'>): readonly ReportFile[] {
  return run.files.filter((file) => file.available);
}
