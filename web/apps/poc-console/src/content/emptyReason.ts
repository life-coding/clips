/**
 * 0건 이유(J46, MVP 재점검 P3·DB-K4) — 순수 규칙. 위젯이 0건일 때 "이 기간에 해당 행이 없다" 대신 **왜 0인지** 후보를 한 줄로 고른다.
 *
 * 쓰는 것은 이미 있는 계수뿐이다 — 위젯마다 질의를 늘리지 않는다:
 * - 위젯 장비 유형 칩(`widget.device_types.items[].registered`, §4.27) — 등록 장비가 있는 유형인가(질의 없음).
 * - 장비 수신 상태(`GET /api/v1/devices/status`, 보드 단위로 한 번 — EmptyReason.tsx의 `DeviceStatusProbe`). 마지막 수신 시각으로
 *   "기간 안에 받은 로그가 있나"를 판정한다(FC1 T7 안내와 같은 원천).
 * - 위젯 사용 가능 여부의 `field_missing` 이유(§4.5) — 필드가 매핑되지 않은 것을 server가 알 때만.
 *
 * 모르는 것을 "없다"로 말하지 않는다(NoLogsNotice와 같은 원칙): 수신 상태를 못 읽었거나 마지막 수신이 기간 뒤라 기간 안 수신을 증명할 수
 * 없으면 `unknown`(예전 문구 그대로)이다.
 */
import type { ContentWidget, DeviceReceiveStatus } from '@web/api-client';

export type EmptyCause =
  /** ① 이 유형의 장비가 등록돼 있지 않다 → 장비 등록으로. */
  | { readonly kind: 'no_device'; readonly types: readonly string[] }
  /** ② 장비는 있는데 기간 안에 받은 로그가 없다 → 수신 상태로. `lastMs` = 가장 늦은 마지막 수신(모르면 `null` — 받은 적 없음). */
  | { readonly kind: 'no_receive'; readonly devices: number; readonly lastMs: number | null }
  /** ④ 필드가 매핑되지 않았다(server가 알 때) → 로그 유형으로. */
  | { readonly kind: 'unmapped'; readonly detail: string }
  /** ③ 받은 로그는 있는데 조건에 맞는 것이 없다 → 조건 보기. `rowFiltered` = 받은 행은 있는데 표의 행 조건이 모두 걸렀다. */
  | { readonly kind: 'no_match'; readonly rowFiltered: boolean }
  /** 판정할 수 없다 — 예전 문구. */
  | { readonly kind: 'unknown' };

/** 보드 단위로 한 번 읽은 장비 수신 상태. `null` = 아직 못 읽었거나 실패(판정에 쓰지 않는다). */
export interface DeviceSnapshot {
  readonly devices: readonly Pick<DeviceReceiveStatus, 'device_type_code' | 'state' | 'last_received_at' | 'last_received_date'>[];
  /** 첫 쪽만 읽었다(장비 > 상한) — "없다"는 판정하지 않는다. */
  readonly hasMore: boolean;
}

export interface EmptyInput {
  readonly widget: Pick<ContentWidget, 'device_types' | 'availability'>;
  /** 보기·탭 보드의 장비 유형 코드(§4.2 7번). 없으면 `null` — 위젯 유형(또는 모든 장비)으로 본다. */
  readonly scopeCodes: readonly number[] | null;
  readonly snapshot: DeviceSnapshot | null;
  /** 질의 기간. */
  readonly range: { readonly fromMs: number; readonly toMs: number };
  /** 받은 행 수(행 조건 전). 0보다 크면 수신·조건은 맞았고 표의 행 조건이 걸렀다. */
  readonly rawRows: number;
}

const DAY_MS = 86_400_000;

/** 위젯이 보는 장비 유형 코드: 위젯 유형 ∩ 보기 유형. 위젯 유형을 모르면 보기 유형, 둘 다 없으면 `null`(모든 장비). */
function relevantCodes(input: EmptyInput): readonly number[] | null {
  const widgetTypes = input.widget.device_types;
  const own = widgetTypes === undefined || widgetTypes.source === 'none' ? [] : widgetTypes.items.map((item) => item.code);
  if (own.length === 0) return input.scopeCodes;
  if (input.scopeCodes === null) return own;
  const both = own.filter((code) => input.scopeCodes?.includes(code));
  return both.length > 0 ? both : input.scopeCodes;
}

/** 마지막 수신(ms): 시각이 있으면 시각, 없으면 날짜(UTC)의 끝. 둘 다 없으면 `null`. */
function lastReceived(device: DeviceSnapshot['devices'][number]): { readonly ms: number; readonly exact: boolean } | null {
  if (device.last_received_at !== null) {
    const ms = Date.parse(device.last_received_at);
    if (Number.isFinite(ms)) return { ms, exact: true };
  }
  if (device.last_received_date !== null) {
    const day = Date.parse(`${device.last_received_date}T00:00:00Z`);
    if (Number.isFinite(day)) return { ms: day + DAY_MS, exact: false };
  }
  return null;
}

/**
 * 0건 위젯의 이유 하나. 순서: 표의 행 조건(받은 행이 있음) → ① 장비 없음 → ② 기간 안 수신 없음 → ④ 매핑 안 됨 → ③ 조건에 맞는 로그 없음 → 모름.
 * 앞 이유가 참이면 뒤 이유는 뜻이 없다(장비가 없으면 매핑을 따질 일이 없다).
 */
export function emptyCause(input: EmptyInput): EmptyCause {
  if (input.rawRows > 0) return { kind: 'no_match', rowFiltered: true };
  const codes = relevantCodes(input);
  const items = input.widget.device_types?.items ?? [];
  const relevantItems = codes === null ? items : items.filter((item) => codes.includes(item.code));
  if (relevantItems.length > 0 && relevantItems.every((item) => !item.registered)) {
    return { kind: 'no_device', types: relevantItems.map((item) => item.display_name) };
  }
  const snapshot = input.snapshot;
  const devices = snapshot === null ? null : snapshot.devices.filter((device) => codes === null || codes.includes(device.device_type_code));
  if (snapshot !== null && devices !== null && devices.length === 0 && !snapshot.hasMore) {
    return { kind: 'no_device', types: relevantItems.map((item) => item.display_name) };
  }
  let received = false;
  if (devices !== null && devices.length > 0) {
    const lasts = devices.map((device) => (device.state === 'never' ? null : lastReceived(device)));
    // 기간 안 수신 증명: 정확한 시각이 [from, to] 안. 날짜만 알면 그날 전체가 기간 안일 때만.
    received = lasts.some((last) => last !== null && (last.exact ? last.ms >= input.range.fromMs && last.ms <= input.range.toMs : last.ms - DAY_MS >= input.range.fromMs && last.ms <= input.range.toMs));
    // 기간 안 수신 없음 증명: 모든 장비가 받은 적 없거나 마지막 수신이 기간 시작 전(장비가 상한보다 많으면 판정하지 않는다).
    const before = devices.every((device, at) => {
      if (device.state === 'never') return true;
      const last = lasts[at];
      return last !== null && last !== undefined && last.ms < input.range.fromMs;
    });
    if (!received && before && snapshot?.hasMore !== true) {
      const known = lasts.flatMap((last) => (last === null || last === undefined ? [] : [last.exact ? last.ms : last.ms - DAY_MS]));
      return { kind: 'no_receive', devices: devices.length, lastMs: known.length === 0 ? null : Math.max(...known) };
    }
  }
  const unmapped = input.widget.availability.reasons.find((reason) => reason.code === 'field_missing');
  if (unmapped !== undefined) return { kind: 'unmapped', detail: unmapped.detail };
  return received ? { kind: 'no_match', rowFiltered: false } : { kind: 'unknown' };
}
