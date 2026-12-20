/**
 * 작업 실행과 원본 내보내기 (spec/openapi/jobs.yaml, data-query.yaml).
 *
 * 타입은 전부 생성물에서 온다. 여기서는 **경로와 호출 모양만** 둔다.
 */
import { getJson, sendJson, type RequestOptions } from './http.js';
import type { components } from './generated/jobs.js';
import type { components as dataQuery } from './generated/data-query.js';

export type Job = components['schemas']['Job'];
export type JobState = components['schemas']['JobState'];
export type JobProgress = components['schemas']['JobProgress'];
export type JobListResponse = components['schemas']['JobListResponse'];
export type ExportJobResult = components['schemas']['ExportJobResult'];
export type LogExportRequest = dataQuery['schemas']['LogExportRequest'];
export type LogExportTarget = dataQuery['schemas']['LogExportTarget'];
export type LogExportFormat = dataQuery['schemas']['LogExportFormat'];

/** 작업 종류. 지금은 내보내기 하나다. */
export const EXPORT_KIND = 'logs.export';

/**
 * 내보내기 작업을 만든다.
 *
 * **언제나 작업이 생긴다**(SS-D17) — 작아도 바로 파일을 돌려주지 않는다.
 *
 * @param idempotencyKey 같은 키로 두 번 보내면 작업이 하나만 생긴다. 화면이 단추 두 번 눌림을 막는 용도다
 */
export function createExport(
  body: LogExportRequest,
  idempotencyKey?: string,
  options?: RequestOptions,
): Promise<Job> {
  const headers = idempotencyKey === undefined ? undefined : { 'Idempotency-Key': idempotencyKey };
  return sendJson('POST', '/api/v1/logs/export', body, { ...options, headers });
}

/** 작업 하나의 상태. 화면이 주기적으로 부른다. */
export function getJob(jobId: string, options?: RequestOptions): Promise<Job> {
  return getJson(`/api/v1/jobs/${encodeURIComponent(jobId)}`, options);
}

/** 작업 목록. 최근 순이다. */
export function listJobs(kind?: string, options?: RequestOptions): Promise<JobListResponse> {
  const suffix = kind === undefined ? '' : `?kind=${encodeURIComponent(kind)}`;
  return getJson(`/api/v1/jobs${suffix}`, options);
}

/**
 * 작업을 취소한다.
 *
 * 돌던 작업은 **바로 끝나지 않는다** — 취소 신호를 보고 핸들러가 멈출 때까지 상태가 `running`일 수 있다.
 */
export function cancelJob(jobId: string, options?: RequestOptions): Promise<Job> {
  return sendJson('DELETE', `/api/v1/jobs/${encodeURIComponent(jobId)}`, undefined, options);
}

/**
 * 결과 파일을 받는 주소.
 *
 * 왜 주소만 돌려주나: 파일을 `fetch`로 받아 메모리에 올리면 1 GiB짜리에서 브라우저가 죽는다.
 * 브라우저가 직접 받게 링크를 준다.
 */
export function exportDownloadUrl(jobId: string): string {
  return `/api/v1/logs/export/${encodeURIComponent(jobId)}/download`;
}

/** 작업 상태의 사람이 읽는 이름. 화면마다 다르게 쓰지 않는다. */
export const JOB_STATE_LABELS: Readonly<Record<JobState, string>> = Object.freeze({
  pending: '기다리는 중',
  running: '만드는 중',
  succeeded: '다 됨',
  partially_succeeded: '일부만 됨',
  failed: '실패',
  cancelled: '취소됨',
});

/**
 * 상태별 색조. 디자인 시스템의 `StatusTone`과 같은 값이다(화면이 다시 매핑하지 않게).
 *
 * `partially_succeeded`를 **성공으로도 실패로도 칠하지 않는다** — 받을 것은 있는데 전부는 아니라는
 * 뜻이다(SS-D16). 초록으로 칠하면 빠진 것이 있는 줄 모르고, 빨강으로 칠하면 받을 수 있는 것을 안 받는다.
 */
export const JOB_STATE_TONES: Readonly<
  Record<JobState, 'neutral' | 'good' | 'warning' | 'serious' | 'critical'>
> = Object.freeze({
  pending: 'neutral',
  running: 'neutral',
  succeeded: 'good',
  partially_succeeded: 'warning',
  failed: 'critical',
  cancelled: 'neutral',
});

/** 결과 파일을 받을 수 있는 상태인가. 끊긴 것도 받을 수 있다 — 1 GiB까지는 제대로 된 파일이다. */
export function downloadable(job: Job): boolean {
  return job.state === 'succeeded' || job.state === 'partially_succeeded';
}

/** 아직 도는 중인가. 화면이 주기 조회를 이어갈지 정한다. */
export function running(job: Job): boolean {
  return job.state === 'pending' || job.state === 'running';
}
