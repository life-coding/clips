/**
 * Monitor › 알람(J31, docs/ui/core-flow.md 확정 v1)의 순수 로직: 라벨, 정렬, 숫자 타일·탭·거르기, 옆 패널 쌓기, IR 조립, 시각 표기.
 *
 * 화면 코드는 여기 함수를 부르기만 한다 — 테스트(`alerts-model.test.ts`)가 네트워크·DOM 없이 규칙을 잡는다.
 *
 * 값 누르기 규칙(core-flow §4, CF-D3): **개체 값 = 옆 패널, 범주 값 = 거르기.** 개체인지는 개체 사전(`GET /api/v1/content/entities`)이 정한다 —
 * 여기에 필드 이름 목록을 두지 않는다. 다만 장비 이름은 사전에 개체로 있어도 **범주**로 둔다(core-flow §4 마지막 줄, 결정 D3).
 */
import { SEVERITY_KO, type Alert, type AlertSeverity, type ConditionState, type ContentEntity, type HandlingState, type ResolutionReason } from '@web/api-client';
import { startOfSystemDay } from '../content/report.ts';

// ---------------------------------------------------------------- 라벨

/** 심각도 이름(한국어). 표는 한 곳(api-client `severity.ts`, OCSF 눈금)에 있고 여기는 알람 열거 값으로 편 것이다. */
export const SEVERITY_LABEL: Readonly<Record<AlertSeverity, string>> = {
  fatal: SEVERITY_KO[6] ?? 'fatal',
  critical: SEVERITY_KO[5] ?? 'critical',
  high: SEVERITY_KO[4] ?? 'high',
  medium: SEVERITY_KO[3] ?? 'medium',
  low: SEVERITY_KO[2] ?? 'low',
  informational: SEVERITY_KO[1] ?? 'informational',
};

export const SEVERITY_RANK: Readonly<Record<AlertSeverity, number>> = {
  informational: 0,
  low: 1,
  medium: 2,
  high: 3,
  critical: 4,
  fatal: 5,
};

export const HANDLING_LABEL: Readonly<Record<HandlingState, string>> = {
  new: '발생',
  acknowledged: '확인',
  assigned: '담당',
  resolved: '해결',
};

export const CONDITION_LABEL: Readonly<Record<ConditionState, string>> = {
  active: '진행 중',
  cleared: '해소됨',
};

export const REASON_LABEL: Readonly<Record<ResolutionReason, string>> = {
  fixed: '조치함',
  false_positive: '오탐',
  planned: '예정된 작업',
  other: '기타',
  auto: '자동 해결',
};

/** 사람이 고르는 해결 사유의 순서(시안 ⑤). */
export const MANUAL_REASONS = ['fixed', 'false_positive', 'planned', 'other'] as const;

/**
 * 공통 모델 `action`(처분) 값의 화면 글자. 값 공간은 스키마 사전이 정하고, 모르는 값은 그대로 보인다.
 * `group`은 장비별 활동 표의 칸(허용·차단·탐지)이다 — 처분을 셋으로 묶어 장비 유형이 달라도 한 표에서 견준다.
 */
export const ACTION_INFO: Readonly<Record<string, { readonly label: string; readonly group: 'allow' | 'block' | 'detect' }>> = {
  allow: { label: '허용', group: 'allow' },
  accept: { label: '허용', group: 'allow' },
  deny: { label: '차단', group: 'block' },
  drop: { label: '차단', group: 'block' },
  reset: { label: '차단', group: 'block' },
  block: { label: '차단', group: 'block' },
  detect: { label: '탐지', group: 'detect' },
};

export function actionLabel(value: unknown): string {
  const text = typeof value === 'string' ? value : value === null || value === undefined ? '' : String(value);
  return ACTION_INFO[text]?.label ?? text;
}

export function actionGroup(value: unknown): 'allow' | 'block' | 'detect' | null {
  return typeof value === 'string' ? (ACTION_INFO[value]?.group ?? null) : null;
}

/** 공통 필드의 화면 이름(정규화된 칸). 모르는 필드는 이름 그대로. */
export const FIELD_LABEL: Readonly<Record<string, string>> = {
  src_ip: '출발지',
  dst_ip: '목적지',
  src_port: '출발 포트',
  dst_port: '목적 포트',
  nat_src_ip: 'NAT 출발지',
  nat_dst_ip: 'NAT 목적지',
  action: '처분',
  device_id: '장비',
  policy: '정책',
  session_id: '세션',
  bytes: '바이트',
  pkts: '패킷',
  proto: '프로토콜',
  app: '앱',
  src_zone: '출발 존',
  dst_zone: '목적 존',
  duration_s: '지속(초)',
  signature: '공격명',
  severity: '위험도',
  url: 'URL',
  user: '사용자',
  src_country: '출발 국가',
  category: '카테고리',
};

export function fieldLabel(field: string): string {
  return FIELD_LABEL[field] ?? field;
}

// ---------------------------------------------------------------- 시각

const pad = (n: number, width = 2): string => String(n).padStart(width, '0');

/** `HH:MM:SS`(브라우저 시간대). 값이 시각이 아니면 `–`. */
export function clock(value: string | number | null | undefined, millis = false): string {
  if (value === null || value === undefined) return '–';
  const ms = typeof value === 'number' ? value : Date.parse(value);
  if (!Number.isFinite(ms)) return '–';
  const d = new Date(ms);
  const base = `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
  return millis ? `${base}.${pad(d.getMilliseconds(), 3)}` : base;
}

/** 오늘이 아니면 날짜를 붙인다(`12-21 10:02:14`). */
export function clockWithDay(value: string | null | undefined, nowMs: number): string {
  if (value === null || value === undefined) return '–';
  const ms = Date.parse(value);
  if (!Number.isFinite(ms)) return '–';
  const d = new Date(ms);
  const now = new Date(nowMs);
  const sameDay = d.getFullYear() === now.getFullYear() && d.getMonth() === now.getMonth() && d.getDate() === now.getDate();
  return sameDay ? `오늘 ${clock(ms)}` : `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${clock(ms)}`;
}

/** `5분 37초`, `2시간 4분`, `12초`. */
export function elapsed(ms: number): string {
  const seconds = Math.max(0, Math.floor(ms / 1000));
  if (seconds < 60) return `${seconds}초`;
  const minutes = Math.floor(seconds / 60);
  if (minutes < 60) return `${minutes}분 ${seconds % 60}초`;
  const hours = Math.floor(minutes / 60);
  if (hours < 48) return `${hours}시간 ${minutes % 60}분`;
  return `${Math.floor(hours / 24)}일`;
}

export function formatCount(n: number | null | undefined): string {
  return n === null || n === undefined || !Number.isFinite(n) ? '–' : n.toLocaleString('en-US');
}

export function formatBytes(n: unknown): string {
  if (typeof n !== 'number' || !Number.isFinite(n)) return '–';
  if (n < 1024) return `${n} B`;
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`;
  if (n < 1024 * 1024 * 1024) return `${(n / 1024 / 1024).toFixed(1)} MB`;
  return `${(n / 1024 / 1024 / 1024).toFixed(1)} GB`;
}

// ---------------------------------------------------------------- 목록

/** 열린 알람 = 해결 전(발생·확인·담당). */
export function isOpen(alert: Pick<Alert, 'handling_state'>): boolean {
  return alert.handling_state !== 'resolved';
}

/**
 * 목록 정렬(core-flow §2 ① "정렬"): 처리 안 됨(발생) → 심각도 → 마지막 시각. 해결된 것은 맨 아래.
 * 묶인 알람이 건수·마지막 시각만 바뀌어도 행 순서가 흔들리지 않게 **같은 심각도 안에서는 처음 시각**이 아니라 마지막 시각을 쓴다 — 시안 그대로다.
 */
export function compareAlerts(a: Alert, b: Alert): number {
  const stage = (alert: Alert): number => (alert.handling_state === 'new' ? 0 : alert.handling_state === 'resolved' ? 2 : 1);
  return (
    stage(a) - stage(b) ||
    SEVERITY_RANK[b.severity] - SEVERITY_RANK[a.severity] ||
    b.last_at.localeCompare(a.last_at) ||
    a.id.localeCompare(b.id)
  );
}

export type AlertTab = 'open' | 'mine' | 'resolved' | 'all';

export const TAB_LABEL: Readonly<Record<AlertTab, string>> = {
  open: '열린 알람',
  mine: '내 담당',
  resolved: '해결됨',
  all: '전체',
};

export function inTab(alert: Alert, tab: AlertTab, meId: string | null): boolean {
  switch (tab) {
    case 'open':
      return isOpen(alert);
    case 'mine':
      return isOpen(alert) && meId !== null && alert.assignee?.id === meId;
    case 'resolved':
      return !isOpen(alert);
    case 'all':
      return true;
  }
}

/** 범주 값 거르기(알약). 숫자 타일과 표의 점선 값이 만든다. */
export type AlertPill =
  | { readonly kind: 'handling'; readonly value: HandlingState }
  | { readonly kind: 'condition'; readonly value: ConditionState }
  | { readonly kind: 'severity'; readonly value: AlertSeverity }
  | { readonly kind: 'severity_at_least'; readonly value: AlertSeverity }
  | { readonly kind: 'mine' }
  | { readonly kind: 'resolved_today' }
  | { readonly kind: 'device'; readonly value: string; readonly label: string }
  | { readonly kind: 'device_type'; readonly value: string };

export function pillKey(pill: AlertPill): string {
  switch (pill.kind) {
    case 'mine':
    case 'resolved_today':
      return pill.kind;
    default:
      return `${pill.kind}=${pill.value}`;
  }
}

export function pillLabel(pill: AlertPill): string {
  switch (pill.kind) {
    case 'handling':
      return `처리 = ${HANDLING_LABEL[pill.value]}`;
    case 'condition':
      return `조건 = ${CONDITION_LABEL[pill.value]}`;
    case 'severity':
      return `심각도 = ${SEVERITY_LABEL[pill.value]}`;
    case 'severity_at_least':
      return `심각도 ≥ ${SEVERITY_LABEL[pill.value]}`;
    case 'mine':
      return '담당 = 나';
    case 'resolved_today':
      return '오늘 해결';
    case 'device':
      return `장비 = ${pill.label}`;
    case 'device_type':
      return `장비 유형 = ${pill.value}`;
  }
}

/** 하루의 시작(시스템 시간대 — server·보고서와 같은 날). "오늘 해결"의 기준. 브라우저 시간대로 자르면 server와 날이 어긋난다. */
export function startOfDay(nowMs: number): number {
  return startOfSystemDay(nowMs);
}

export interface PillContext {
  readonly meId: string | null;
  readonly nowMs: number;
  /** 장비 id → 장비 유형 이름(장비 대장). 모르면 없다. */
  readonly deviceType: (alert: Alert) => string | null;
}

export function matchesPill(alert: Alert, pill: AlertPill, context: PillContext): boolean {
  switch (pill.kind) {
    case 'handling':
      return alert.handling_state === pill.value;
    case 'condition':
      return alert.condition_state === pill.value && isOpen(alert);
    case 'severity':
      return alert.severity === pill.value;
    case 'severity_at_least':
      return SEVERITY_RANK[alert.severity] >= SEVERITY_RANK[pill.value];
    case 'mine':
      return context.meId !== null && alert.assignee?.id === context.meId;
    case 'resolved_today':
      return alert.resolution !== null && alert.resolution !== undefined && Date.parse(alert.resolution.at) >= startOfDay(context.nowMs);
    case 'device':
      return alert.scope_type === 'device' && alert.scope_id === pill.value;
    case 'device_type':
      return context.deviceType(alert) === pill.value;
  }
}

/** 찾기 칸: 알람 ID·이름·대상(묶음 키 값)·장비 이름. 대소문자를 가리지 않는다. */
export function matchesText(alert: Alert, text: string): boolean {
  const needle = text.trim().toLowerCase();
  if (needle.length === 0) return true;
  const hay = [alert.id, alert.rule_title, alert.rule_id, alert.scope_name ?? '', alert.scope_id, ...alert.group_values.map((group) => group.value)];
  return hay.some((value) => value.toLowerCase().includes(needle));
}

export interface TileCounts {
  readonly unseen: number;
  readonly active: number;
  readonly critical: number;
  readonly mine: number;
  readonly resolvedToday: number;
}

/** 숫자 타일(core-flow §2 ①): 아무도 안 본(발생) · 조건 진행 중 · 심각 · 내 담당 · 오늘 해결. */
export function tileCounts(alerts: readonly Alert[], meId: string | null, nowMs: number): TileCounts {
  const open = alerts.filter(isOpen);
  const today = startOfDay(nowMs);
  return {
    unseen: open.filter((alert) => alert.handling_state === 'new').length,
    active: open.filter((alert) => alert.condition_state === 'active').length,
    critical: open.filter((alert) => SEVERITY_RANK[alert.severity] >= SEVERITY_RANK.critical).length,
    mine: open.filter((alert) => meId !== null && alert.assignee?.id === meId).length,
    resolvedToday: alerts.filter((alert) => alert.resolution !== null && alert.resolution !== undefined && Date.parse(alert.resolution.at) >= today).length,
  };
}

/** 두 번째 목록부터 새로 보인 알람 ID(맨 위 삽입 + 2초 강조, core-flow §2 ① "갱신"). 첫 목록은 모두 "이미 있던 것"이다. */
export function freshIds(previous: ReadonlySet<string> | null, next: readonly Alert[]): ReadonlySet<string> {
  if (previous === null) return new Set();
  return new Set(next.filter((alert) => !previous.has(alert.id)).map((alert) => alert.id));
}

// ---------------------------------------------------------------- 개체

/** 개체 사전에서 그 필드의 개체(장비는 범주로 둔다 — 결정 D3). */
export function entityOfField(field: string, entities: readonly ContentEntity[]): ContentEntity | null {
  if (field === 'device_id') return null;
  return entities.find((entity) => entity.fields.includes(field)) ?? null;
}

/**
 * 로그 검색에 쓸 개체 필드. 원천 `entities`의 칸(`entity_*`, spec/ir README §3.4)은 로그 레코드에 없으므로 뺀다 —
 * 그 칸은 개체 사전이 "개체 행 원천의 칸"으로 함께 적어 둔 것이다.
 */
export function logFieldsOf(entity: Pick<ContentEntity, 'fields'>): readonly string[] {
  return entity.fields.filter((field) => !field.startsWith('entity_'));
}

/** RFC 1918·루프백·링크 로컬·IPv6 ULA·링크 로컬 = 내부. 화면의 "외부/내부" 꼬리표에만 쓴다(판정 근거가 아니다). */
export function isInternalIp(ip: string): boolean {
  const v4 = /^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/.exec(ip);
  if (v4 !== null) {
    const a = Number(v4[1]);
    const b = Number(v4[2]);
    return a === 10 || a === 127 || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168) || (a === 169 && b === 254);
  }
  const lower = ip.toLowerCase();
  return lower === '::1' || lower.startsWith('fc') || lower.startsWith('fd') || lower.startsWith('fe80:');
}

// ---------------------------------------------------------------- IR

export type IrLiteralType = 'string' | 'int64' | 'double' | 'bool' | 'ip' | 'country' | 'timestamp';
export interface IrNode {
  readonly op: string;
  readonly [key: string]: unknown;
}

/** 묶음 키 값(문자열로 정규화돼 온다)을 IR 값으로. 개체 사전의 타입을 먼저 쓰고, 없으면 모양으로 짐작한다. */
export function literalFor(field: string, value: string, entities: readonly ContentEntity[]): { readonly type: IrLiteralType; readonly value: string | number } {
  const entity = entities.find((candidate) => candidate.fields.includes(field));
  const type = (entity?.type as IrLiteralType | undefined) ?? (/^\d{1,3}(\.\d{1,3}){3}$/.test(value) || value.includes(':') ? 'ip' : /^-?\d{1,15}$/.test(value) ? 'int64' : 'string');
  return { type, value: type === 'int64' || type === 'double' ? Number(value) : value };
}

export function eqNode(field: string, literal: { readonly type: IrLiteralType; readonly value: string | number }): IrNode {
  return { op: 'eq', field, value: literal };
}

export function andNode(nodes: readonly (IrNode | null)[]): IrNode | null {
  const kept = nodes.filter((node): node is IrNode => node !== null);
  if (kept.length === 0) return null;
  if (kept.length === 1) return kept[0] ?? null;
  return { op: 'and', nodes: kept };
}

export function orNode(nodes: readonly IrNode[]): IrNode | null {
  if (nodes.length === 0) return null;
  if (nodes.length === 1) return nodes[0] ?? null;
  return { op: 'or', nodes };
}

/** 개체 값 하나에 닿은 로그: 개체 필드 중 하나가 그 값. */
export function entityFilter(entity: Pick<ContentEntity, 'fields' | 'type'>, value: string): IrNode | null {
  const type = entity.type as IrLiteralType;
  const literal = { type, value: type === 'int64' || type === 'double' ? Number(value) : value };
  return orNode(logFieldsOf(entity).map((field) => eqNode(field, literal)));
}

/**
 * 알람 "근거 로그" 칸의 맥락 조건: 대상(장비면 `device_id`) + 묶음 키 값. 룰 조건(`evidence.filter`)은 **넣지 않는다** —
 * 차단 룰의 근거 옆에 같은 출발지의 **허용**이 보여야 판단이 바뀐다(core-flow §1 단계 1). 묶음 키가 없으면 `null`(근거 조건만 쓴다).
 */
export function contextFilter(alert: Pick<Alert, 'scope_type' | 'scope_id' | 'group_values'>, entities: readonly ContentEntity[]): IrNode | null {
  if (alert.group_values.length === 0) return null;
  const device = alert.scope_type === 'device' && /^\d{1,15}$/.test(alert.scope_id) ? eqNode('device_id', { type: 'int64', value: Number(alert.scope_id) }) : null;
  return andNode([device, ...alert.group_values.map((group) => eqNode(group.field, literalFor(group.field, group.value, entities)))]);
}

/** 드문 처분 먼저(core-flow §2 ② "근거 로그 — 허용(드문 것) 먼저"). 건수 오름차순, 같으면 이름순. */
export function rareFirst(counts: ReadonlyMap<string, number>): readonly string[] {
  return [...counts.entries()].sort((a, b) => a[1] - b[1] || a[0].localeCompare(b[0])).map(([value]) => value);
}

/** 시계열 칸 간격: 막대가 `maxBars`개 안으로 들어오는 가장 짧은 간격. */
export const SERIES_INTERVALS: readonly { readonly text: string; readonly ms: number }[] = [
  { text: '1m', ms: 60_000 },
  { text: '5m', ms: 300_000 },
  { text: '15m', ms: 900_000 },
  { text: '1h', ms: 3_600_000 },
  { text: '1d', ms: 86_400_000 },
];

export function chooseInterval(spanMs: number, maxBars: number): { readonly text: string; readonly ms: number } {
  return SERIES_INTERVALS.find((interval) => spanMs / interval.ms <= maxBars) ?? (SERIES_INTERVALS.at(-1) as { text: string; ms: number });
}

/** 비어 있는 시계열 칸을 0으로 채운다(StatsResult는 빈 칸을 보내지 않는다). */
export function fillSeries(points: ReadonlyMap<number, number>, fromMs: number, toMs: number, stepMs: number): readonly { readonly at: number; readonly value: number }[] {
  const start = Math.floor(fromMs / stepMs) * stepMs;
  const out: { at: number; value: number }[] = [];
  for (let at = start; at < toMs; at += stepMs) out.push({ at, value: points.get(at) ?? 0 });
  return out;
}

/** `1m`·`15m`·`1h` → ms. 모양이 아니면 `null`. */
export function durationMs(text: string | null | undefined): number | null {
  const match = /^([1-9][0-9]{0,3})([smhd])$/.exec(text ?? '');
  if (match === null) return null;
  const unit = { s: 1_000, m: 60_000, h: 3_600_000, d: 86_400_000 }[match[2] as 's' | 'm' | 'h' | 'd'];
  return Number(match[1]) * unit;
}

/** `15m` → `15분`. */
export function durationText(text: string | null | undefined): string {
  const match = /^([1-9][0-9]{0,3})([smhd])$/.exec(text ?? '');
  if (match === null) return text ?? '–';
  return `${match[1]}${{ s: '초', m: '분', h: '시간', d: '일' }[match[2] as 's' | 'm' | 'h' | 'd']}`;
}

// ---------------------------------------------------------------- 옆 패널 쌓기

/** 개체 패널의 기간 고르개(CF-D11): 알람 ±1시간(알람에서 열었을 때 기본) · 24시간 · 7일. */
export type EntityRangeChoice = 'alert' | '24h' | '7d';

/** 개체 패널의 기간. 지금 시각은 분 격자로 올린다 — 매초 질의 키가 바뀌지 않게. */
export function entityRange(
  choice: EntityRangeChoice,
  fromAlert: { readonly first_at: string; readonly last_at: string } | null,
  nowMs: number,
): { readonly fromMs: number; readonly toMs: number } {
  const now = Math.ceil(nowMs / 60_000) * 60_000;
  if (choice === 'alert' && fromAlert !== null) {
    return { fromMs: Date.parse(fromAlert.first_at) - 3_600_000, toMs: Math.min(now, Date.parse(fromAlert.last_at) + 3_600_000) };
  }
  return { fromMs: now - (choice === '7d' ? 7 : 1) * 86_400_000, toMs: now };
}

/** 패널 한 단. 알람·개체·로그. 로그 행은 다시 읽지 않도록 받은 행을 그대로 든다. */
export type PanelEntry =
  | { readonly kind: 'alert'; readonly alertId: string; readonly tab: 'summary' | 'evidence' | 'history'; readonly resolving?: boolean }
  | { readonly kind: 'entity'; readonly entity: string; readonly value: string; readonly range?: EntityRangeChoice }
  | { readonly kind: 'log'; readonly row: PanelLogRow };

export interface PanelLogRow {
  readonly fields: Readonly<Record<string, unknown>>;
  readonly raw?: string | null;
}

/** ‹ 뒤로 깊이(CF-D5). 넘으면 가장 오래된 단을 버린다. */
export const MAX_PANEL_STACK = 5;

export function pushPanel(stack: readonly PanelEntry[], entry: PanelEntry): readonly PanelEntry[] {
  const top = stack.at(-1);
  if (top !== undefined && samePanel(top, entry)) return [...stack.slice(0, -1), entry];
  const next = [...stack, entry];
  return next.length > MAX_PANEL_STACK ? next.slice(next.length - MAX_PANEL_STACK) : next;
}

/** 맨 위 단을 바꾼다(앞뒤 로그 행 누르기 — 쌓지 않고 가운데로). */
export function replaceTop(stack: readonly PanelEntry[], entry: PanelEntry): readonly PanelEntry[] {
  return stack.length === 0 ? [entry] : [...stack.slice(0, -1), entry];
}

export function samePanel(a: PanelEntry, b: PanelEntry): boolean {
  if (a.kind === 'alert' && b.kind === 'alert') return a.alertId === b.alertId;
  if (a.kind === 'entity' && b.kind === 'entity') return a.entity === b.entity && a.value === b.value;
  if (a.kind === 'log' && b.kind === 'log') return logKey(a.row) === logKey(b.row);
  return false;
}

export function logKey(row: PanelLogRow): string {
  return `${String(row.fields['event_time'] ?? '')}|${String(row.fields['device_id'] ?? '')}|${String(row.fields['session_id'] ?? '')}|${String(row.fields['src_port'] ?? '')}`;
}

/**
 * 처리 줄(CF-D6)이 붙는 알람: 쌓기의 **가장 아래 단이 알람**이면 그 알람. 알람 없이 연 패널(목록의 IP 값)에는 없다.
 * 쌓기가 5단을 넘어 알람 단이 밀려나도 처리 줄은 남아야 하므로, 화면은 처음 연 알람을 따로 기억한다(`rootAlertId`).
 */
export function rootAlertOf(stack: readonly PanelEntry[]): string | null {
  const first = stack[0];
  return first?.kind === 'alert' ? first.alertId : null;
}

/** 쌓기 머리의 한 단 글자(‹ 알람 A-1042 / IP 203.0.113.45 / 로그 10:04:31 FW-01). */
export function crumbLabel(entry: PanelEntry, entityTitle: (kind: string) => string, deviceName: (id: unknown) => string): string {
  switch (entry.kind) {
    case 'alert':
      return `알람 ${entry.alertId}`;
    case 'entity':
      return `${entityTitle(entry.entity)} ${entry.value}`;
    case 'log':
      return `로그 ${clock(String(entry.row.fields['event_time'] ?? ''))} ${deviceName(entry.row.fields['device_id'])}`;
  }
}

// ---------------------------------------------------------------- 관련 알람

/** 같은 개체 값을 묶음 키로 가진 다른 알람(lead 결정: 목록 API에 그 조건이 없어 화면에서 `group_values`로 거른다). */
export function relatedAlerts(alerts: readonly Alert[], values: ReadonlySet<string>, exceptId: string | null): readonly Alert[] {
  return alerts
    .filter((alert) => alert.id !== exceptId && alert.group_values.some((group) => values.has(group.value)))
    .sort(compareAlerts);
}
