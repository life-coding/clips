/**
 * 수신 설정 리비전과 격리 보관 (spec/openapi/ingest-config.yaml, S5).
 *
 * 화면이 부르는 것은 `GET /api/v1/ingest/config/revision` 하나다. `/internal/...`(스냅샷·적용 보고·격리 내부 경로)는
 * server와 ingest 사이의 경로라 web이 부르지 않는다(ADR-0008). 격리분 조회·재처리는 log-onboarding.ts의 후보 경로다 —
 * 그 응답 모양(`QuarantinePage`·`ReprocessState`)이 이 명세에 있어서 타입만 여기서 꺼낸다.
 */
import { getJson, type RequestOptions } from './http.js';
import type { components } from './generated/ingest-config.js';

type Schemas = components['schemas'];

export type ConfigRevisionStatus = Schemas['ConfigRevisionStatus'];
export type IngestConfigState = Schemas['IngestConfigState'];
export type QuarantineEntry = Schemas['QuarantineEntry'];
export type QuarantineSummary = Schemas['QuarantineSummary'];
export type QuarantinePage = Schemas['QuarantinePage'];
export type ReprocessState = Schemas['ReprocessState'];

/** server 리비전과 ingest마다 적용한 리비전·실패 이유(IC-R15). */
export function getConfigRevision(options?: RequestOptions): Promise<ConfigRevisionStatus> {
  return getJson('/api/v1/ingest/config/revision', options);
}
