/**
 * `GET /api/v1/logs/device-types` 목 (data-query.yaml `listLogDeviceTypes`, A8·H8) — 기간 안에 로그가 있는 장비 유형.
 *
 * server(H8)는 일 단위 요약 표(`rollup_device_types_1d`)에서 읽는다. 목은 요약 표가 없으므로 같은 규칙으로 목 이벤트를 센다:
 * 범위를 UTC 날짜 경계로 넓히고(`covered`), 건수 1 이상인 유형만, 사전 `sort_order` 순 → 사전에 없는 코드는 코드 오름차순,
 * 0 = `OTHER`, 사전에 없는 0 아닌 코드는 라벨 `null`. 장비 관리가 없으므로 `registry: none`, `registered: null`.
 */
import type { DataQueryComponents } from '@web/api-client';
import { dictionary } from './catalog.ts';
import type { MockEvent } from './log-store.ts';
import { badRequest, invalidTimeRange, timeRangeRequired } from './problems.ts';

type DeviceTypePresenceResponse = DataQueryComponents['schemas']['DeviceTypePresenceResponse'];
type DeviceTypePresence = DataQueryComponents['schemas']['DeviceTypePresence'];

const DAY_MS = 86_400_000;
/** 범위 상한(data-query.yaml: 366일을 넘으면 400). 요약 표도 일수만큼 행을 읽는다. */
const MAX_RANGE_DAYS = 366;

/** 범위를 UTC 날짜 경계로 넓힌다: `from`은 그 날 0시로 내리고, `to`는 0시가 아니면 다음 날 0시로 올린다. */
export function widenToUtcDays(fromMs: number, toMs: number): { readonly fromMs: number; readonly toMs: number } {
  const from = Math.floor(fromMs / DAY_MS) * DAY_MS;
  const to = toMs % DAY_MS === 0 ? toMs : (Math.floor(toMs / DAY_MS) + 1) * DAY_MS;
  return { fromMs: from, toMs: to };
}

/**
 * 질의 인자 `from`·`to`(둘 다 필수, RFC 3339)로 응답을 만든다.
 *
 * @throws HttpProblem 인자가 없으면 `time-range-required`, 순서가 틀리면 `invalid-time-range`, 시각 형식·366일 초과는 `400`.
 */
export function deviceTypePresence(events: readonly MockEvent[], params: URLSearchParams): DeviceTypePresenceResponse {
  const from = params.get('from');
  const to = params.get('to');
  if (from === null || to === null) throw timeRangeRequired();
  const fromMs = Date.parse(from);
  const toMs = Date.parse(to);
  if (Number.isNaN(fromMs) || Number.isNaN(toMs)) throw badRequest('시각은 RFC 3339 UTC여야 한다 (common.yaml §3).');
  if (fromMs >= toMs) throw invalidTimeRange(`from(${from})이 to(${to})보다 늦거나 같다.`);
  if (toMs - fromMs > MAX_RANGE_DAYS * DAY_MS) throw badRequest(`범위는 ${MAX_RANGE_DAYS}일을 넘을 수 없다.`);

  const covered = widenToUtcDays(fromMs, toMs);
  const counts = new Map<number, { events: number; devices: Set<number> }>();
  for (const event of events) {
    const at = Date.parse(String(event['event_time']));
    if (at < covered.fromMs || at >= covered.toMs) continue;
    const code = typeof event['device_type'] === 'number' ? event['device_type'] : 0;
    const entry = counts.get(code) ?? { events: 0, devices: new Set<number>() };
    entry.events += 1;
    entry.devices.add(typeof event['device_id'] === 'number' ? event['device_id'] : 0);
    counts.set(code, entry);
  }

  const entries = dictionary('device_type')?.entries ?? [];
  const order = (code: number): number => {
    const index = entries.findIndex((entry) => Number(entry.code) === code);
    // 사전에 있는 것을 먼저(사전 순), 0(OTHER)·사전에 없는 코드는 그 뒤에 코드 오름차순.
    return index < 0 ? entries.length + code : (entries[index]?.sort_order ?? index);
  };
  const items: DeviceTypePresence[] = [...counts.entries()]
    .sort(([a], [b]) => order(a) - order(b) || a - b)
    .map(([code, entry]) => {
      const known = entries.find((candidate) => Number(candidate.code) === code);
      return {
        device_type: code,
        name: code === 0 ? 'OTHER' : (known?.label ?? null),
        display_name: code === 0 ? null : (known?.display_name ?? null),
        origin: code === 0 || known === undefined ? null : 'builtin',
        event_count: entry.events,
        device_count: entry.devices.size,
        registered: null,
      };
    });

  return {
    covered: { from: new Date(covered.fromMs).toISOString(), to: new Date(covered.toMs).toISOString() },
    registry: 'none',
    items,
  };
}
