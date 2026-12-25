/**
 * 로그 전송 규칙·미리 보기·테스트 전송·상태 (spec/openapi/forwarding.yaml, S27). System › Forwarding(J34)이 쓴다.
 *
 * 타입은 생성물에서 온다. 여기서는 경로와 호출 모양만 둔다. `/internal/...`은 web이 부르지 않는다(ADR-0008).
 */
import { getJson, sendJson, type RequestOptions } from './http.js';
import type { components } from './generated/forwarding.js';

type Schemas = components['schemas'];

export type ForwardRule = Schemas['ForwardRule'];
export type ForwardRuleSpec = Schemas['ForwardRuleSpec'];
export type ForwardRuleListResponse = Schemas['ForwardRuleListResponse'];
export type ForwardRuleState = Schemas['ForwardRuleState'];
export type ForwardRuleStatus = Schemas['ForwardRuleStatus'];
export type ForwardRuleMetrics = Schemas['ForwardRuleMetrics'];
export type ForwardingStatus = Schemas['ForwardingStatus'];
export type ForwardDestination = Schemas['ForwardDestination'];
export type ForwardFormat = Schemas['ForwardFormat'];
export type ForwardPreviewResult = Schemas['ForwardPreviewResult'];
export type ForwardSample = Schemas['ForwardSample'];
export type ForwardTestResult = Schemas['ForwardTestResult'];
export type ForwardDraftRequest = Schemas['ForwardDraftRequest'];
export type JournalGap = Schemas['JournalGap'];

const rulePath = (ruleId: number, rest = ''): string => `/api/v1/forwarding/rules/${encodeURIComponent(String(ruleId))}${rest}`;

export function listForwardRules(options?: RequestOptions): Promise<ForwardRuleListResponse> {
  return getJson('/api/v1/forwarding/rules', options);
}

/** 만들기. 켜진 규칙이 상한이면 `422 data.forwarding.rule-limit`, 지원 밖 범위 조건이면 `422 data.forwarding.unsupported-filter`. */
export function createForwardRule(body: ForwardRuleSpec, options?: RequestOptions): Promise<ForwardRule> {
  return sendJson('POST', '/api/v1/forwarding/rules', body, options);
}

export function getForwardRule(ruleId: number, options?: RequestOptions): Promise<ForwardRule> {
  return getJson(rulePath(ruleId), options);
}

/** 고치기(전체 바꾸기). 위치(offset)는 그대로다(FW-R14). */
export function updateForwardRule(ruleId: number, body: ForwardRuleSpec, options?: RequestOptions): Promise<ForwardRule> {
  return sendJson('PUT', rulePath(ruleId), body, options);
}

/** 지우기. 보류가 풀리고 위치를 잃는다 — 다시 만들면 지금부터만 보낸다. */
export function deleteForwardRule(ruleId: number, options?: RequestOptions): Promise<void> {
  return sendJson('DELETE', rulePath(ruleId), undefined, options);
}

export function enableForwardRule(ruleId: number, options?: RequestOptions): Promise<ForwardRule> {
  return sendJson('POST', rulePath(ruleId, '/enable'), undefined, options);
}

export function disableForwardRule(ruleId: number, options?: RequestOptions): Promise<ForwardRule> {
  return sendJson('POST', rulePath(ruleId, '/disable'), undefined, options);
}

/** 미리 보기(대상에 연결하지 않는다). forwarder가 없으면 `503 data.forwarding.forwarder-unavailable`. */
export function previewForwardRule(body: ForwardDraftRequest, options?: RequestOptions): Promise<ForwardPreviewResult> {
  return sendJson('POST', '/api/v1/forwarding/preview', body, options);
}

/** 테스트 전송. 성공·실패 모두 `200`이고 `category`가 실패 분류다. 5초에 1번(`429`). */
export function testForwardRule(body: ForwardDraftRequest, options?: RequestOptions): Promise<ForwardTestResult> {
  return sendJson('POST', '/api/v1/forwarding/test', body, options);
}

export function getForwardingStatus(options?: RequestOptions): Promise<ForwardingStatus> {
  return getJson('/api/v1/forwarding/status', options);
}
