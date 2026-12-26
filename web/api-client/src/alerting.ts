/**
 * 알람 API (spec/openapi/alerting.yaml, S24 — 목록·상세·처리, 룰 조회 · J41 — 룰 만들기·덮어쓰기·미리보기, 통지 채널, 유지보수 창).
 *
 * 처리 상태 전이 표(info.description "상태 모델")는 server가 지킨다. 화면은 표에 맞는 단추만 보이고, 그래도 `409`가 오면
 * 그대로 보인다(다른 사람이 먼저 처리했을 수 있다).
 *
 * 주기 조회(목록 폴링)는 `X-Background: 1`을 붙인다 — server가 그 요청으로 세션 유휴 시계를 늘리지 않는다(access.yaml "세션").
 * 사람이 누른 요청(상세 열기·처리)은 붙이지 않는다.
 */
import { getJson, sendJson, type RequestOptions } from './http.js';
import type { components } from './generated/alerting.js';
import type { Job } from './jobs.js';

type Schemas = components['schemas'];

/** 알람 한 건. `fire_count`(묶인 발동 횟수)는 H33 계약(AL-D28)에 들어 있다. */
export type Alert = Schemas['Alert'];
export type AlertDetail = Schemas['AlertDetail'];
export type AlertListResponse = Schemas['AlertListResponse'];
/** 기간 알람 요약(FX12, alerting.yaml `summarizeAlerts`). */
export type AlertPeriodSummary = Schemas['AlertPeriodSummary'];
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
  /** 이 장비 유형 코드에 룰(`applies_to`)이 걸린 알람만(API `device_type_code`, FC1). 유형 탭의 알람 위젯이 쓴다. */
  readonly deviceTypeCodes?: readonly number[];
  /** 대상 하나로 거른다(API `scope_type`·`scope_id` — 함께만 뜻이 있다). 장비 상세의 "최근 알람"이 쓴다(J43). */
  readonly scope?: { readonly type: Alert['scope_type']; readonly id: string };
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
  for (const code of filter.deviceTypeCodes ?? []) search.append('device_type_code', String(code));
  if (filter.scope !== undefined) {
    search.set('scope_type', filter.scope.type);
    search.set('scope_id', filter.scope.id);
  }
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

/**
 * 기간 알람 요약(FX12): `[from, to)`에 생긴·해결한·기간 끝에 남은 알람 수와 평균 처리 시간. 보고서 타일(콘텐츠 원천 `alert_summary`)이 쓰고,
 * server 보고서(PDF·Excel)와 같은 계산이다. `kinds`는 룰 종류, `deviceTypeCodes`는 목록과 같은 뜻(룰 `applies_to`로 고른다).
 */
export function summarizeAlerts(
  filter: { readonly from: string; readonly to: string; readonly kinds?: readonly AlertRuleKind[]; readonly deviceTypeCodes?: readonly number[] },
  options?: RequestOptions,
): Promise<AlertPeriodSummary> {
  const search = new URLSearchParams();
  search.set('from', filter.from);
  search.set('to', filter.to);
  for (const kind of filter.kinds ?? []) search.append('kind', kind);
  for (const code of filter.deviceTypeCodes ?? []) search.append('device_type_code', String(code));
  return getJson(`${BASE}/summary?${search.toString()}`, options);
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

// ---------------------------------------------------------------- 룰 설정 (J41)

export type AlertRuleSpec = Schemas['AlertRuleSpec'];
export type AlertRuleOverride = Schemas['AlertRuleOverride'];
export type AlertRuleDefaults = Schemas['AlertRuleDefaults'];
export type AlertRuleOrigin = Schemas['AlertRuleOrigin'];
export type AlertRuleListResponse = Schemas['AlertRuleListResponse'];
export type AlertRuleStatus = Schemas['AlertRuleStatus'];
export type AlertRulePreviewRequest = Schemas['AlertRulePreviewRequest'];
export type AlertRulePreviewResult = Schemas['AlertRulePreviewResult'];
export type AlertThreshold = Schemas['Threshold'];

/** 미리보기 작업 종류(`Job.kind`, `AlertRulePreviewResult` 제목). */
export const ALERT_PREVIEW_KIND = 'alerting.preview';

const RULES = '/api/v1/alert-rules';

export interface AlertRuleListFilter {
  readonly origin?: AlertRuleOrigin;
  readonly kind?: AlertRuleKind;
  readonly enabled?: boolean;
  readonly limit?: number;
  readonly cursor?: string;
}

/** 룰 목록 — 기본 룰(덮어쓰기 적용) + 사용자 룰. */
export function listAlertRules(filter: AlertRuleListFilter = {}, options?: RequestOptions): Promise<AlertRuleListResponse> {
  const search = new URLSearchParams();
  if (filter.origin !== undefined) search.set('origin', filter.origin);
  if (filter.kind !== undefined) search.set('kind', filter.kind);
  if (filter.enabled !== undefined) search.set('enabled', String(filter.enabled));
  if (filter.limit !== undefined) search.set('limit', String(filter.limit));
  if (filter.cursor !== undefined) search.set('cursor', filter.cursor);
  const text = search.toString();
  return getJson(`${RULES}${text.length > 0 ? `?${text}` : ''}`, options);
}

/** 사용자 룰 만들기. `kind`는 server가 정한다(AL-D22) — 응답의 `kind`·`kind_reasons`를 본다. */
export function createAlertRule(spec: AlertRuleSpec, options?: RequestOptions): Promise<AlertRule> {
  return sendJson('POST', RULES, spec, options);
}

/** 사용자 룰 고치기(전체 바꾸기). 기본 룰은 `409` — `putAlertRuleOverride`를 쓴다. */
export function updateAlertRule(ruleId: string, spec: AlertRuleSpec, options?: RequestOptions): Promise<AlertRule> {
  return sendJson('PUT', `${RULES}/${encodeURIComponent(ruleId)}`, spec, options);
}

/** 사용자 룰 지우기. 기본 룰은 `409`(끄기만). */
export function deleteAlertRule(ruleId: string, options?: RequestOptions): Promise<void> {
  return sendJson('DELETE', `${RULES}/${encodeURIComponent(ruleId)}`, undefined, options);
}

/** 기본 룰 덮어쓰기(전체 바꾸기 — 보낸 것이 새 덮어쓰기다). */
export function putAlertRuleOverride(ruleId: string, override: AlertRuleOverride, options?: RequestOptions): Promise<AlertRule> {
  return sendJson('PUT', `${RULES}/${encodeURIComponent(ruleId)}/override`, override, options);
}

/** 기본 룰 덮어쓰기 지우기(기본값으로 되돌리기). */
export function deleteAlertRuleOverride(ruleId: string, options?: RequestOptions): Promise<AlertRule> {
  return sendJson('DELETE', `${RULES}/${encodeURIComponent(ruleId)}/override`, undefined, options);
}

/**
 * "지난 7일이었다면 몇 번" 미리보기 작업을 시작한다(AL-R12). 결과는 `GET /api/v1/jobs/{id}`의 `result`(`AlertRulePreviewResult`)다.
 * 시간 상한 60초를 넘으면 server가 24시간 × 7로 환산한다(AL-D26) — 화면은 `extrapolated`를 본다.
 */
export function previewAlertRule(request: AlertRulePreviewRequest, options?: RequestOptions): Promise<Job> {
  return sendJson('POST', `${RULES}/preview`, request, options);
}

// ---------------------------------------------------------------- 통지 채널 (J41)

export type NotificationChannel = Schemas['NotificationChannel'];
export type NotificationChannelListResponse = Schemas['NotificationChannelListResponse'];
export type NotificationChannelSpec = Schemas['NotificationChannelSpec'];
export type EmailChannelConfig = Schemas['EmailChannelConfig'];
export type WebhookChannelConfig = Schemas['WebhookChannelConfig'];
export type ChannelTestResult = Schemas['ChannelTestResult'];

const CHANNELS = '/api/v1/notification-channels';

/** 통지 채널 목록(비밀 값 없이). 보고서 예약이 메일 서버로 메일 채널 하나를 고른다(RP-D11, J40). */
export function listNotificationChannels(options?: RequestOptions): Promise<NotificationChannelListResponse> {
  return getJson(CHANNELS, options);
}

export function createNotificationChannel(spec: NotificationChannelSpec, options?: RequestOptions): Promise<NotificationChannel> {
  return sendJson('POST', CHANNELS, spec, options);
}

/** 채널 고치기. 비밀 값(`email.password`·`webhook.signing_secret`·`webhook.headers`)은 **생략하면 그대로**다. */
export function updateNotificationChannel(channelId: string, spec: NotificationChannelSpec, options?: RequestOptions): Promise<NotificationChannel> {
  return sendJson('PUT', `${CHANNELS}/${encodeURIComponent(channelId)}`, spec, options);
}

/** 채널 지우기. 룰이 쓰고 있으면 `409 data.alerting.channel-in-use`(`errors[]`에 쓰는 룰). */
export function deleteNotificationChannel(channelId: string, options?: RequestOptions): Promise<void> {
  return sendJson('DELETE', `${CHANNELS}/${encodeURIComponent(channelId)}`, undefined, options);
}

/** 저장한 채널로 지금 한 번 보낸다(재시도 없음, 3초 상한). 채널당 5초에 한 번(`429`). */
export function testNotificationChannel(channelId: string, options?: RequestOptions): Promise<ChannelTestResult> {
  return sendJson('POST', `${CHANNELS}/${encodeURIComponent(channelId)}/test`, undefined, options);
}

// ---------------------------------------------------------------- 유지보수 창 (J41)

export type MaintenanceWindow = Schemas['MaintenanceWindow'];
export type MaintenanceWindowSpec = Schemas['MaintenanceWindowSpec'];
export type MaintenanceWindowListResponse = Schemas['MaintenanceWindowListResponse'];

const WINDOWS = '/api/v1/maintenance-windows';

/** 유지보수 창 목록. 기본은 끝나지 않은 창만, `includeEnded`면 지난 창도(시작 늦은 순). */
export function listMaintenanceWindows(includeEnded = false, options?: RequestOptions): Promise<MaintenanceWindowListResponse> {
  return getJson(`${WINDOWS}${includeEnded ? '?include_ended=true' : ''}`, options);
}

export function createMaintenanceWindow(spec: MaintenanceWindowSpec, options?: RequestOptions): Promise<MaintenanceWindow> {
  return sendJson('POST', WINDOWS, spec, options);
}

export function updateMaintenanceWindow(windowId: number, spec: MaintenanceWindowSpec, options?: RequestOptions): Promise<MaintenanceWindow> {
  return sendJson('PUT', `${WINDOWS}/${windowId}`, spec, options);
}

/** 지우기 — 진행 중이면 지금 끝난다. */
export function deleteMaintenanceWindow(windowId: number, options?: RequestOptions): Promise<void> {
  return sendJson('DELETE', `${WINDOWS}/${windowId}`, undefined, options);
}
