/**
 * 감사 조회·CSV·무결성 검사 (spec/openapi/audit.yaml, S28). System › Access › Audit(J34)이 쓴다.
 *
 * 타입은 생성물에서 온다. 여기서는 경로와 호출 모양만 둔다. CSV·무결성 검사는 작업(ADR-0007, jobs.yaml)이라 진행은 `getJob`으로 본다.
 */
import { apiUrl } from './config.js';
import { getJson, query, sendJson, type RequestOptions } from './http.js';
import type { Job } from './jobs.js';
import type { components } from './generated/audit.js';

type Schemas = components['schemas'];

export type AuditEvent = Schemas['AuditEvent'];
export type AuditEventFilter = Schemas['AuditEventFilter'];
export type AuditEventListResponse = Schemas['AuditEventListResponse'];
export type AuditOutcome = Schemas['AuditOutcome'];
export type AuditVerificationResult = Schemas['AuditVerificationResult'];
export type AuditExportJobResult = Schemas['AuditExportJobResult'];

/** 작업 종류(jobs.yaml `JobKind`). */
export const AUDIT_EXPORT_KIND = 'audit.export';
export const AUDIT_VERIFY_KIND = 'audit.verify';

export interface AuditQuery extends AuditEventFilter {
  readonly cursor?: string | null;
  readonly limit?: number;
}

/** 감사 이벤트 조회(최근 순). `actions`는 쉼표로 이어 보낸다(`style: form, explode: false`). */
export function listAuditEvents(params: AuditQuery, options?: RequestOptions): Promise<AuditEventListResponse> {
  return getJson(
    `/api/v1/audit-events${query({
      from: params.from,
      to: params.to,
      actor_id: params.actor_id,
      resource_type: params.resource_type,
      actions: params.actions === undefined || params.actions.length === 0 ? undefined : params.actions.join(','),
      outcome: params.outcome,
      cursor: params.cursor,
      limit: params.limit,
    })}`,
    options,
  );
}

/** 지금 거르기로 CSV 작업을 만든다(일반 관리자 이상, 읽기 관리자는 `403`). */
export function createAuditExport(filter: AuditEventFilter, idempotencyKey?: string, options?: RequestOptions): Promise<Job> {
  const headers = idempotencyKey === undefined ? undefined : { 'Idempotency-Key': idempotencyKey };
  return sendJson('POST', '/api/v1/audit-events/exports', filter, { ...options, headers });
}

/** 끝난 CSV 작업의 파일 주소. 링크로 연다(브라우저가 받는다). */
export function auditExportDownloadUrl(jobId: string): string {
  return apiUrl(`/api/v1/audit-events/exports/${encodeURIComponent(jobId)}/download`);
}

/** 무결성 검사 작업. 결과는 `Job.result`(`AuditVerificationResult`). */
export function createAuditVerification(range: Schemas['AuditVerificationRequest'], options?: RequestOptions): Promise<Job> {
  return sendJson('POST', '/api/v1/audit-events/verifications', range, options);
}
