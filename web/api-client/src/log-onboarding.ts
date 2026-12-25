/**
 * 로그 유형 등록 API (spec/openapi/log-onboarding.yaml, **초안**). 화면 설계는 docs/ui/log-onboarding.md.
 *
 * 아직 server 구현이 없다(엔진 결정 D1 대기). 목 서버만 이 경로를 연다. 경로·필드 이름은 이 파일에만 둔다.
 */
import { getJson, query, sendJson, type RequestOptions } from './http.js';
import type { components } from './generated/log-onboarding.js';
import type { QuarantinePage, ReprocessState } from './ingest-config.js';

type Schemas = components['schemas'];

export type LogFormat = Schemas['LogFormat'];
export type ConfidenceLevel = Schemas['ConfidenceLevel'];
export type SuggestionReason = Schemas['SuggestionReason'];
export type ValueShape = Schemas['ValueShape'];
export type ScalarValue = Schemas['ScalarValue'];
export type CandidateStatus = Schemas['CandidateStatus'];
export type Candidate = Schemas['Candidate'];
export type CandidateListResponse = Schemas['CandidateListResponse'];
export type CounterStatus = Schemas['CounterStatus'];
export type LogSample = Schemas['LogSample'];
export type UnmatchedBatch = Schemas['UnmatchedBatch'];
export type SuggestionRequest = Schemas['SuggestionRequest'];
export type SourceField = Schemas['SourceField'];
export type ClassSuggestion = Schemas['ClassSuggestion'];
export type FieldSuggestion = Schemas['FieldSuggestion'];
export type MappingSuggestion = Schemas['MappingSuggestion'];
export type PastedSampleRequest = Schemas['PastedSampleRequest'];
export type PasteSplit = Schemas['PasteSplit'];
export type PastedSuggestion = Schemas['PastedSuggestion'];
export type TransformKind = Schemas['TransformKind'];
export type FieldDisposition = Schemas['FieldDisposition'];
export type FieldMapping = Schemas['FieldMapping'];
export type IdentifyCondition = Schemas['IdentifyCondition'];
export type MappingDocument = Schemas['MappingDocument'];
export type MappingIssue = Schemas['MappingIssue'];
export type LogType = Schemas['LogType'];
export type LogTypeOrigin = Schemas['LogTypeOrigin'];
export type LogTypeListResponse = Schemas['LogTypeListResponse'];
export type LogTypeCreate = Schemas['LogTypeCreate'];
export type LogTypeDetail = Schemas['LogTypeDetail'];
export type MappingVersion = Schemas['MappingVersion'];
export type MappingVersionState = Schemas['MappingVersionState'];
export type DraftSave = Schemas['DraftSave'];
export type VersionListResponse = Schemas['VersionListResponse'];
export type PreviewRequest = Schemas['PreviewRequest'];
export type PreviewResponse = Schemas['PreviewResponse'];
export type PreviewRow = Schemas['PreviewRow'];
export type PreviewRowStatus = Schemas['PreviewRowStatus'];
export type Activation = Schemas['Activation'];
export type ActivationListResponse = Schemas['ActivationListResponse'];
export type OcsfCatalog = Schemas['OcsfCatalog'];
export type OcsfClass = Schemas['OcsfClass'];
export type OcsfAttribute = Schemas['OcsfAttribute'];

/** 변환의 닫힌 목록(`TransformKind`). 화면의 선택지가 명세와 어긋나지 않게 한 곳에 둔다. */
export const TRANSFORM_KINDS: readonly TransformKind[] = ['copy', 'time', 'dict', 'const', 'sum'];

/** 필드 처리의 닫힌 목록(`FieldDisposition`, ADR-0011 §5 + drop). */
export const FIELD_DISPOSITIONS: readonly FieldDisposition[] = ['promote', 'path_only', 'unmapped', 'drop'];

const BASE = '/api/v1/ingest';

const enc = encodeURIComponent;

export interface CandidateFilter {
  readonly status?: CandidateStatus;
  readonly format?: LogFormat;
  readonly cursor?: string;
  readonly limit?: number;
}

export function listCandidates(
  filter: CandidateFilter = {},
  options?: RequestOptions,
): Promise<CandidateListResponse> {
  return getJson(`${BASE}/candidates${query({ ...filter })}`, options);
}

export function getCandidate(candidateId: string, options?: RequestOptions): Promise<Candidate> {
  return getJson(`${BASE}/candidates/${enc(candidateId)}`, options);
}

export function setCandidateStatus(
  candidateId: string,
  status: 'new' | 'ignored',
  options?: RequestOptions,
): Promise<Candidate> {
  return sendJson('PUT', `${BASE}/candidates/${enc(candidateId)}/status`, { status }, options);
}

/** 제안도, 보낸 샘플도 server에 남지 않는다. 같은 요청을 다시 보내도 상태가 바뀌지 않는다. */
export function suggestMapping(body: SuggestionRequest, options?: RequestOptions): Promise<MappingSuggestion> {
  return sendJson('POST', `${BASE}/suggestion`, body, options);
}

/**
 * 붙여넣은 샘플 글 → 줄·칸 분할 + 제안(작업 J44). server가 byte 단위로 줄을 나누고 `samples`(줄마다 하나)를 돌려준다 —
 * 미리보기와 초안 저장에 그대로 보낸다. 글도 제안도 server에 남지 않는다.
 */
export function suggestFromPastedSample(body: PastedSampleRequest, options?: RequestOptions): Promise<PastedSuggestion> {
  return sendJson('POST', `${BASE}/sample-suggestion`, body, options);
}

/** 명세 상한: 붙여넣은 글 UTF-8 256 KiB(넘으면 413), 샘플로 쓰는 줄 200. */
export const PASTE_BYTES_LIMIT = 256 * 1024;
export const PASTE_LINE_LIMIT = 200;

/** 미등록 원본 스트림(SSE) 경로. 원본은 저장되지 않는다 — 구독하는 동안 들어온 것만 온다. */
export function unmatchedStreamPath(candidateId?: string): string {
  return `${BASE}/unmatched/stream${query({ candidate_id: candidateId })}`;
}

export function listOcsfClasses(options?: RequestOptions): Promise<OcsfCatalog> {
  return getJson(`${BASE}/ocsf/classes`, options);
}

export interface LogTypeFilter {
  readonly origin?: LogTypeOrigin;
  readonly q?: string;
  readonly cursor?: string;
  readonly limit?: number;
}

export function listLogTypes(
  filter: LogTypeFilter = {},
  options?: RequestOptions,
): Promise<LogTypeListResponse> {
  return getJson(`${BASE}/log-types${query({ ...filter })}`, options);
}

export function createLogType(body: LogTypeCreate, options?: RequestOptions): Promise<LogTypeDetail> {
  return sendJson('POST', `${BASE}/log-types`, body, options);
}

export function getLogType(logTypeId: string, options?: RequestOptions): Promise<LogTypeDetail> {
  return getJson(`${BASE}/log-types/${enc(logTypeId)}`, options);
}

/** `base_revision`이 지금 초안과 다르면 server가 `409`로 거절한다(다른 관리자가 먼저 고쳤다). */
export function saveDraft(
  logTypeId: string,
  body: DraftSave,
  options?: RequestOptions,
): Promise<MappingVersion> {
  return sendJson('PUT', `${BASE}/log-types/${enc(logTypeId)}/draft`, body, options);
}

/** 멱등이다. 초안이 없어도 성공한다. */
export function discardDraft(logTypeId: string, options?: RequestOptions): Promise<void> {
  return sendJson('DELETE', `${BASE}/log-types/${enc(logTypeId)}/draft`, undefined, options);
}

export function listMappingVersions(
  logTypeId: string,
  options?: RequestOptions,
): Promise<VersionListResponse> {
  return getJson(`${BASE}/log-types/${enc(logTypeId)}/versions`, options);
}

export function getMappingVersion(
  logTypeId: string,
  version: number,
  options?: RequestOptions,
): Promise<MappingVersion> {
  return getJson(`${BASE}/log-types/${enc(logTypeId)}/versions/${version}`, options);
}

export function previewMapping(body: PreviewRequest, options?: RequestOptions): Promise<PreviewResponse> {
  return sendJson('POST', `${BASE}/mapping-preview`, body, options);
}

export function listActivations(
  logTypeId: string,
  options?: RequestOptions,
): Promise<ActivationListResponse> {
  return getJson(`${BASE}/log-types/${enc(logTypeId)}/activations`, options);
}

/** 적용은 비동기다. 돌려받은 행은 `pending`이고, 결과는 `listActivations`로 다시 본다. */
export function activateMappingVersion(
  logTypeId: string,
  version: number,
  comment?: string,
  options?: RequestOptions,
): Promise<Activation> {
  return sendJson(
    'POST',
    `${BASE}/log-types/${enc(logTypeId)}/activations`,
    { version, comment: comment ?? null },
    options,
  );
}

/** 명세 상한: 초안에 저장하는 샘플 20건, 원본 합계 64 KiB (log-onboarding.yaml info §상한). */
export const DRAFT_SAMPLE_LIMIT = 20;
export const DRAFT_SAMPLE_BYTES_LIMIT = 64 * 1024;
/** 명세 상한: 제안 50건, 미리보기 200건. */
export const SUGGESTION_SAMPLE_LIMIT = 50;
export const PREVIEW_SAMPLE_LIMIT = 200;

/** 샘플 묶음의 원본 크기 합계(UTF-8 바이트). 초안 상한 검사에 쓴다(server도 413으로 거절한다). */
export function sampleBytes(samples: readonly LogSample[]): number {
  const encoder = new TextEncoder();
  return samples.reduce((sum, sample) => sum + encoder.encode(sample.raw).length, 0);
}

/** 매핑 문서의 `error` 수준 문제 수. 적용 버튼을 끌지 정한다(server도 `422`로 거절한다). */
export function errorCount(issues: readonly MappingIssue[]): number {
  return issues.filter((issue) => issue.severity === 'error').length;
}

// --- 격리 보관(S5, IC-R9·R18) -------------------------------------------------

/**
 * 후보의 격리 보관 원본(최근 7일, 수신 시각 내림차순). **조회마다 감사 이벤트가 남는다**(IC-N13) — 화면은 사용자가 그 칸을
 * 열 때만 부르고 주기적으로 다시 부르지 않는다. 원본은 적대적 입력이라 글자로만 보인다.
 *
 * @throws ApiError 없는 후보면 `404`, 격리분을 가진 ingest에 하나도 닿지 못하면 `503`. 일부만 닿으면 `200`에 `partial: true`.
 */
export function getCandidateQuarantine(
  candidateId: string,
  page: { readonly cursor?: string; readonly limit?: number } = {},
  options?: RequestOptions,
): Promise<QuarantinePage> {
  return getJson(`${BASE}/candidates/${enc(candidateId)}/quarantine${query({ cursor: page.cursor, limit: page.limit })}`, options);
}

/**
 * 격리분을 지금 적용된 로그 유형으로 다시 읽어 저장한다(후보당 한 번, 수신 시각 유지). `202`와 `ReprocessState`.
 *
 * @throws ApiError 로그 유형을 아직 적용하지 않았으면 `409 data.ingest.reprocess-not-ready`, 도는 중·끝났으면 `reprocess-busy`·`reprocess-done`.
 */
export function reprocessCandidateQuarantine(candidateId: string, options?: RequestOptions): Promise<ReprocessState> {
  return sendJson('POST', `${BASE}/candidates/${enc(candidateId)}/reprocess`, undefined, options);
}
