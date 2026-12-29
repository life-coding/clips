/**
 * Monitor › 장비 상태 한 표의 장비 상태(J43, MO-G1 — docs/spec/monitoring.md §4.1 상태 모델).
 *
 * 세 원천을 합친다. 셋 다 이미 있는 계약이다 — 새 계약을 만들지 않는다.
 *
 * | 원천 | 무엇 | 계약 |
 * |---|---|---|
 * | 수신 | 받는 중·끊김·받은 적 없음·모름, EPS, 마지막 수신 | `GET /api/v1/devices/status` (device-registry.yaml) |
 * | 장비가 로그로 보낸 상태 | 최근 15분 CPU·메모리 최고(metrics 카테고리 공통 필드 `cpu_usage`·`memory_usage`) | `POST /api/v1/stats/query` |
 * | 열린 알람 | 대상이 장비(`scope_type = device`)인 열린 알람의 수·가장 높은 심각도 | `GET /api/v1/alerts` |
 *
 * **판정(가장 나쁜 것 하나):** 장애 > 끊김 > 경고 > 모름 > 받은 적 없음 > 정상. 문제 있는 것이 위로 간다.
 *
 * | 상태 | 조건 |
 * |---|---|
 * | 장애 | 열린 알람 중 심각도 `critical`·`fatal`이 있다, 또는 CPU·메모리 최고가 {@link DOWN_PERCENT}% 이상 |
 * | 끊김 | server 판정 `stale`(받은 적이 있는데 기준 시간 동안 안 들어옴) |
 * | 경고 | 열린 알람이 있다, 또는 CPU·메모리 최고가 {@link WARN_PERCENT}% 이상 |
 * | 모름 | server가 ingest 지표를 못 받는 중(`unknown`) — 끊김으로 그리지 않는다 |
 * | 받은 적 없음 | 등록만 하고 아직 한 줄도 안 왔다 |
 * | 정상 | 받는 중이고 위 문제가 없다 |
 *
 * 장비가 응답하지 않는 것(프로세스·연결 실패)을 직접 알 원천이 아직 없다 — 그래서 "장애"는 장비 쪽 심각 알람과 자원 포화로만 판정한다
 * (작업 문서 J43 결과 "남은 문제"). 80% 경보선은 콘텐츠 `entity.device_health`의 `ref_lines`와 같은 값이다.
 * 장비별 분기는 없다(ADR-0009): 자원 칸은 모든 장비 유형이 같은 이름을 쓴다.
 */
import type { Alert, DeviceReceiveState, DeviceReceiveStatus } from '@web/api-client';
import type { StatusTone } from '@web/design-system';

export type DeviceHealth = 'down' | 'stale' | 'warning' | 'unknown' | 'never' | 'ok';

export const HEALTH_LABELS: Readonly<Record<DeviceHealth, string>> = {
  down: '장애',
  stale: '끊김',
  warning: '경고',
  unknown: '모름',
  never: '받은 적 없음',
  ok: '정상',
};

export const HEALTH_TONES: Readonly<Record<DeviceHealth, StatusTone>> = {
  down: 'critical',
  stale: 'serious',
  warning: 'warning',
  unknown: 'neutral',
  never: 'neutral',
  ok: 'good',
};

/** 표 순서(문제 있는 것이 위로). */
/** 나쁜 순위(0이 가장 나쁘다). 표의 상태 열이 이 값으로 정렬한다 — 오름차순이 "문제 있는 것이 위로"다. */
export const HEALTH_RANK: Readonly<Record<DeviceHealth, number>> = { down: 0, stale: 1, warning: 2, unknown: 3, never: 4, ok: 5 };

/** 자원 경보선(%) — 콘텐츠 `entity.device_health` `ref_lines`와 같다. */
export const WARN_PERCENT = 80;
/** 자원 포화(%) — 장애로 본다. */
export const DOWN_PERCENT = 95;
/** 자원을 보는 최근 구간. 상태 표는 "지금"이라 짧게 본다. */
export const RESOURCE_WINDOW_MS = 15 * 60_000;

const ALERT_RANK: Readonly<Record<Alert['severity'], number>> = { informational: 0, low: 1, medium: 2, high: 3, critical: 4, fatal: 5 };
const OPEN_STATES: ReadonlySet<Alert['handling_state']> = new Set(['new', 'acknowledged', 'assigned']);

export interface DeviceResources {
  readonly cpu: number | null;
  readonly memory: number | null;
}

export interface DeviceAlertSummary {
  readonly open: number;
  readonly worst: Alert['severity'] | null;
}

export interface HealthRow {
  readonly device: DeviceReceiveStatus;
  readonly health: DeviceHealth;
  /** 상태의 이유(사람이 읽는 줄). 정상이면 빈 목록. */
  readonly reasons: readonly string[];
  /** `null` = 자원을 읽지 못함(저장소에 metrics가 없거나 질의 실패) — 0이 아니다. */
  readonly resources: DeviceResources | null;
  readonly alerts: DeviceAlertSummary;
}

/** 열린 장비 알람을 장비 번호별로 센다. 대상이 장비가 아닌 알람·닫힌 알람은 뺀다. */
export function alertsByDevice(alerts: readonly Alert[]): ReadonlyMap<number, DeviceAlertSummary> {
  const out = new Map<number, { open: number; worst: Alert['severity'] | null }>();
  for (const alert of alerts) {
    if (alert.scope_type !== 'device' || !OPEN_STATES.has(alert.handling_state)) continue;
    const id = Number(alert.scope_id);
    if (!Number.isSafeInteger(id)) continue;
    const entry = out.get(id) ?? { open: 0, worst: null };
    entry.open += 1;
    if (entry.worst === null || ALERT_RANK[alert.severity] > ALERT_RANK[entry.worst]) entry.worst = alert.severity;
    out.set(id, entry);
  }
  return out;
}

/** 자원 집계 행(`device_id`, `cpu_max`, `memory_max`) → 장비 번호별 값. */
export function resourcesByDevice(rows: readonly Readonly<Record<string, unknown>>[]): ReadonlyMap<number, DeviceResources> {
  const num = (value: unknown): number | null => (typeof value === 'number' && Number.isFinite(value) ? value : typeof value === 'string' && value.trim() !== '' && Number.isFinite(Number(value)) ? Number(value) : null);
  const out = new Map<number, DeviceResources>();
  for (const row of rows) {
    const id = num(row['device_id']);
    if (id === null) continue;
    out.set(id, { cpu: num(row['cpu_max']), memory: num(row['memory_max']) });
  }
  return out;
}

function worseOf(a: DeviceHealth, b: DeviceHealth): DeviceHealth {
  return HEALTH_RANK[a] <= HEALTH_RANK[b] ? a : b;
}

const RECEIVE_BASE: Readonly<Record<DeviceReceiveState, DeviceHealth>> = { receiving: 'ok', stale: 'stale', never: 'never', unknown: 'unknown' };

const SEVERITY_WORD: Readonly<Record<Alert['severity'], string>> = { informational: '정보', low: '낮음', medium: '중간', high: '높음', critical: '심각', fatal: '치명' };

/**
 * 장비 하나의 상태와 이유.
 *
 * @param resources 그 장비의 자원. 맵에 없으면(최근 15분 metrics 로그가 없음) 자원 조건을 보지 않는다. `null`이면 자원을 읽지 못한 것.
 */
export function deviceHealth(
  device: DeviceReceiveStatus,
  alerts: DeviceAlertSummary | undefined,
  resources: DeviceResources | null | undefined,
  staleAfterSeconds: number,
): Omit<HealthRow, 'device'> {
  // 이유마다 그 이유가 만드는 상태를 붙여 두고, 가장 나쁜 이유가 먼저 오게 한다(표의 "원인" 칸은 첫 줄만 보인다).
  const found: { readonly level: DeviceHealth; readonly text: string }[] = [];
  let health = RECEIVE_BASE[device.state];
  // 끊김 기준은 장비마다다(학습한 평소 간격 — 알람과 같은 문턱, device-registry.yaml). 옛 server는 장비 칸이 없어 응답의 기본 기준.
  const deviceStaleAfter = device.stale_after_seconds ?? staleAfterSeconds;
  if (device.state === 'stale') found.push({ level: 'stale', text: `로그 끊김 — 기준 ${formatSeconds(deviceStaleAfter)} 넘게 안 들어옴` });
  if (device.state === 'unknown') found.push({ level: 'unknown', text: '수신 지표를 못 받는 중(끊김이 아니다)' });
  if (device.state === 'never') found.push({ level: 'never', text: '등록 뒤 아직 한 줄도 안 왔다' });

  const summary = alerts ?? { open: 0, worst: null };
  if (summary.open > 0 && summary.worst !== null) {
    const level: DeviceHealth = summary.worst === 'critical' || summary.worst === 'fatal' ? 'down' : 'warning';
    health = worseOf(health, level);
    found.push({ level, text: `열린 알람 ${summary.open}건 · 최고 심각도 ${SEVERITY_WORD[summary.worst]}` });
  }

  for (const [label, value] of [['CPU', resources?.cpu ?? null], ['메모리', resources?.memory ?? null]] as const) {
    if (value === null) continue;
    if (value >= DOWN_PERCENT) {
      health = worseOf(health, 'down');
      found.push({ level: 'down', text: `${label} 최고 ${value.toFixed(0)}% (포화 ${DOWN_PERCENT}%)` });
    } else if (value >= WARN_PERCENT) {
      health = worseOf(health, 'warning');
      found.push({ level: 'warning', text: `${label} 최고 ${value.toFixed(0)}% (경보 ${WARN_PERCENT}%)` });
    }
  }
  // 안정 정렬: 같은 수준이면 위에서 넣은 순서(수신 → 알람 → 자원).
  const reasons = found.map((entry, at) => ({ ...entry, at })).sort((a, b) => HEALTH_RANK[a.level] - HEALTH_RANK[b.level] || a.at - b.at).map((entry) => entry.text);
  return { health, reasons, resources: resources === undefined ? null : resources, alerts: summary };
}

function formatSeconds(seconds: number): string {
  return seconds % 60 === 0 ? `${seconds / 60}분` : `${seconds}초`;
}

/**
 * 표 행. 순서: 상태가 나쁜 순 → 같은 상태 안에서 열린 알람 많은 순 → EPS 큰 순 → 이름 순.
 *
 * @param resources `null`이면 자원을 못 읽었다(모든 행의 자원 칸이 "—", 자원 조건은 보지 않는다).
 */
export function healthRows(
  devices: readonly DeviceReceiveStatus[],
  alerts: ReadonlyMap<number, DeviceAlertSummary>,
  resources: ReadonlyMap<number, DeviceResources> | null,
  staleAfterSeconds: number,
): readonly HealthRow[] {
  return devices
    .map((device) => ({ device, ...deviceHealth(device, alerts.get(device.device_id), resources === null ? null : (resources.get(device.device_id) ?? null), staleAfterSeconds) }))
    .sort(
      (a, b) =>
        HEALTH_RANK[a.health] - HEALTH_RANK[b.health] ||
        b.alerts.open - a.alerts.open ||
        (b.device.eps ?? -1) - (a.device.eps ?? -1) ||
        a.device.name.localeCompare(b.device.name),
    );
}

export type HealthSummary = Readonly<Record<DeviceHealth, number>> & {
  /**
   * 로그가 끊긴 장비 수(수신 판정 `stale`) — 상태가 장애로 올라간 장비도 센다. 로그 누락은 상태 요약의 최상위 항목이라(MO-R2)
   * 더 나쁜 상태에 가려 "끊김 0"으로 보이면 안 된다.
   */
  readonly disconnected: number;
};

export function summarizeHealth(rows: readonly HealthRow[]): HealthSummary {
  const out: Record<DeviceHealth, number> = { down: 0, stale: 0, warning: 0, unknown: 0, never: 0, ok: 0 };
  let disconnected = 0;
  for (const row of rows) {
    out[row.health] += 1;
    if (row.device.state === 'stale') disconnected += 1;
  }
  return { ...out, disconnected };
}

/** 표 거르기: `stale`은 로그가 끊긴 장비 전부(장애로 올라간 것 포함 — 요약 타일과 같은 수), 그 밖은 상태 그대로. */
export function matchesFilter(row: HealthRow, filter: 'all' | 'problem' | DeviceHealth): boolean {
  if (filter === 'all') return true;
  if (filter === 'problem') return row.health === 'down' || row.health === 'stale' || row.health === 'warning';
  if (filter === 'stale') return row.device.state === 'stale';
  return row.health === filter;
}

/** 주소의 `?device=<번호>`(통합 모니터링·공유 링크로 바로 그 장비의 옆 패널, MO-K3). 모양이 아니면 `null`. */
export function deviceFromHash(hash: string): number | null {
  const query = hash.includes('?') ? hash.slice(hash.indexOf('?') + 1) : '';
  const raw = new URLSearchParams(query).get('device');
  if (raw === null || !/^[0-9]{1,18}$/.test(raw)) return null;
  const id = Number(raw);
  return Number.isSafeInteger(id) ? id : null;
}
