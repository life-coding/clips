/**
 * 알람 API (spec/openapi/alerting.yaml, S24 — 목록·상세·처리, 룰 조회).
 *
 * 처리 상태 전이 표(info.description "상태 모델")는 server가 지킨다. 화면은 표에 맞는 단추만 보이고, 그래도 `409`가 오면
 * 그대로 보인다(다른 사람이 먼저 처리했을 수 있다).
 *
 * 주기 조회(목록 폴링)는 `X-Background: 1`을 붙인다 — server가 그 요청으로 세션 유휴 시계를 늘리지 않는다(access.yaml "세션").
 * 사람이 누른 요청(상세 열기·처리)은 붙이지 않는다.
 */
import { getJson, sendJson, type RequestOptions } from './http.js';
import type { components } from './generated/alerting.js';

type Schemas = components['schemas'];

/** 알람 한 건. `fire_count`(묶인 발동 횟수)는 H33 계약(AL-D28)에 들어 있다. */
export type Alert = Schemas['Alert'];
export type AlertDetail = Schemas['AlertDetail'];
export type AlertListResponse = Schemas['AlertListResponse'];
export type AlertActivity = Schemas['AlertActivity'];
export type AlertEvidence = Schemas['AlertEvidence'];
export type AlertActor = Schemas['Actor'];
export type AlertGroupValue = Schemas['GroupValue'];
export type NotificationRecord = Schemas['NotificationRecord'];
export type AlertSeverity = Schemas['Severity'];
export type HandlingState = Schemas['HandlingState'];
export type ConditionState = Schemas['ConditionState'];
export type ResolutionReason = Schemas['ResolutionReason'];
/** 사람이 고를 수 있는 해결 사유(`auto`는 보낼 수 없다 — `AlertResolveRequest`). */
export type ManualResolutionReason = Schemas['AlertResolveRequest']['reason'];
export type AlertRule = Schemas['AlertRule'];
export type AlertRuleKind = Schemas['AlertRuleKind'];
export type AlertScopeType = Schemas['AlertScopeType'];

/** `AlertDetail.activities`·메모 길이 상한(`AlertMemoRequest.text`). */
export const ALERT_MEMO_MAX = 4096;
/** 목록 한 쪽 상한(common.yaml `Limit` 최대). */
export const ALERT_LIST_LIMIT_MAX = 1000;

const BASE = '/api/v1/alerts';

export interface AlertListFilter {
  readonly handlingStates?: readonly HandlingState[];
  readonly conditionState?: ConditionState;
  readonly severities?: readonly AlertSeverity[];
  /** 룰 종류(API `kind`). 위젯 알람 원천(README §4.35)이 쓴다. */
  readonly kinds?: readonly AlertRuleKind[];
  /** 룰 하나로 거른다(API `rule_id`). */
  readonly ruleId?: string;
  /** 담당자 ID. `me`는 요청한 사용자. */
  readonly assignee?: string;
  readonly from?: string;
  readonly to?: string;
  readonly sort?: 'severity' | 'last_at' | 'first_at';
  readonly limit?: number;
  readonly cursor?: string;
}

/** 목록 쿼리 문자열. 배열 칸은 같은 이름을 되풀이한다(`explode: true`). */
export function alertListQuery(filter: AlertListFilter): string {
  const search = new URLSearchParams();
  for (const state of filter.handlingStates ?? []) search.append('handling_state', state);
  for (const severity of filter.severities ?? []) search.append('severity', severity);
  for (const kind of filter.kinds ?? []) search.append('kind', kind);
  if (filter.ruleId !== undefined) search.set('rule_id', filter.ruleId);
  if (filter.conditionState !== undefined) search.set('condition_state', filter.conditionState);
  if (filter.assignee !== undefined) search.set('assignee', filter.assignee);
  if (filter.from !== undefined) search.set('from', filter.from);
  if (filter.to !== undefined) search.set('to', filter.to);
  if (filter.sort !== undefined) search.set('sort', filter.sort);
  if (filter.limit !== undefined) search.set('limit', String(filter.limit));
  if (filter.cursor !== undefined) search.set('cursor', filter.cursor);
  const text = search.toString();
  return text.length > 0 ? `?${text}` : '';
}

/** 주기 조회 표시(access.yaml "자동 갱신 요청"). */
export const BACKGROUND_HEADERS: Readonly<Record<string, string>> = { 'X-Background': '1' };

export function listAlerts(filter: AlertListFilter = {}, options?: RequestOptions): Promise<AlertListResponse> {
  return getJson(`${BASE}${alertListQuery(filter)}`, options);
}

export function getAlert(alertId: string, options?: RequestOptions): Promise<AlertDetail> {
  return getJson(`${BASE}/${encodeURIComponent(alertId)}`, options);
}

/** 확인 (new → acknowledged). 이미 확인·담당이면 바뀌지 않고 `200`. */
export function ackAlert(alertId: string, memo?: string, options?: RequestOptions): Promise<Alert> {
  return sendJson('POST', `${BASE}/${encodeURIComponent(alertId)}/ack`, memo === undefined ? {} : { memo }, options);
}

/** 담당 지정 (→ assigned). `assignee`가 `me`면 요청한 사용자. */
export function assignAlert(alertId: string, assignee: string, memo?: string, options?: RequestOptions): Promise<Alert> {
  return sendJson(
    'POST',
    `${BASE}/${encodeURIComponent(alertId)}/assign`,
    memo === undefined ? { assignee } : { assignee, memo },
    options,
  );
}

export function resolveAlert(
  alertId: string,
  reason: ManualResolutionReason,
  memo?: string,
  options?: RequestOptions,
): Promise<Alert> {
  return sendJson(
    'POST',
    `${BASE}/${encodeURIComponent(alertId)}/resolve`,
    memo === undefined ? { reason } : { reason, memo },
    options,
  );
}

export function reopenAlert(alertId: string, memo?: string, options?: RequestOptions): Promise<Alert> {
  return sendJson('POST', `${BASE}/${encodeURIComponent(alertId)}/reopen`, memo === undefined ? {} : { memo }, options);
}

export function addAlertMemo(alertId: string, text: string, options?: RequestOptions): Promise<AlertActivity> {
  return sendJson('POST', `${BASE}/${encodeURIComponent(alertId)}/memos`, { text }, options);
}

export function getAlertRule(ruleId: string, options?: RequestOptions): Promise<AlertRule> {
  return getJson(`/api/v1/alert-rules/${encodeURIComponent(ruleId)}`, options);
}

export type NotificationChannel = Schemas['NotificationChannel'];
export type NotificationChannelListResponse = Schemas['NotificationChannelListResponse'];

/** 통지 채널 목록(비밀 값 없이). 보고서 예약이 메일 서버로 메일 채널 하나를 고른다(RP-D11, J40). */
export function listNotificationChannels(options?: RequestOptions): Promise<NotificationChannelListResponse> {
  return getJson('/api/v1/notification-channels', options);
}
