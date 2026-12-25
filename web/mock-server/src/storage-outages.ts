/**
 * H39 목: 일별 저장 사용량(ops-metrics.yaml getStorageDailyUsage)과 기간 안 장비 끊긴 시간(device-registry.yaml listDeviceOutages).
 *
 * 값은 결정적이다(날짜로 정한다) — 화면 시험이 같은 숫자를 본다. 끊긴 시간은 장비 상태 목(`stale` 장비)에서 만든다: 마지막 수신부터
 * 지금까지가 열린 끊김 하나다. 기록 시작은 기간 시작으로 둔다(목에는 그보다 앞의 기록이 없다).
 */
import type { DeviceRegistryComponents, OpsMetricsComponents } from '@web/api-client';

type StorageDailyUsage = OpsMetricsComponents['schemas']['StorageDailyUsage'];
type DeviceOutageListResponse = DeviceRegistryComponents['schemas']['DeviceOutageListResponse'];
type DeviceReceiveStatus = DeviceRegistryComponents['schemas']['DeviceReceiveStatus'];

const DAY_MS = 86_400_000;
/** 하루 원본 크기의 바탕(목). 실제 규모와 무관한 보기 좋은 값이다. */
const BASE_BYTES = 6_000_000_000;

export function storageDaily(params: URLSearchParams, nowMs: number): StorageDailyUsage | null {
  const raw = params.get('days');
  const days = raw === null ? 30 : Number(raw);
  if (!Number.isInteger(days) || days < 1 || days > 400) return null;
  const today = Math.floor(nowMs / DAY_MS) * DAY_MS;
  const rows: StorageDailyUsage['days'] = [];
  for (let at = days - 1; at >= 0; at--) {
    const dayMs = today - at * DAY_MS;
    const day = new Date(dayMs).toISOString().slice(0, 10);
    // 주말은 적게, 오늘은 지금까지 쌓인 만큼(하루 중 지난 비율).
    const weekday = new Date(dayMs).getUTCDay();
    const scale = weekday === 0 || weekday === 6 ? 0.6 : 1 + (Number(day.slice(8)) % 5) * 0.08;
    const part = at === 0 ? (nowMs - today) / DAY_MS : 1;
    const bytes = Math.round(BASE_BYTES * scale * part);
    rows.push({ day, bytes, rows: Math.round(bytes / 400) });
  }
  const closed = rows.slice(0, -1);
  const max = closed.reduce<(typeof rows)[number] | null>((best, row) => (best === null || row.bytes > best.bytes ? row : best), null);
  return {
    measured_at: new Date(nowMs).toISOString(),
    days: rows,
    rollup_bytes: 1_200_000_000,
    average_bytes: closed.length === 0 ? null : closed.reduce((sum, row) => sum + row.bytes, 0) / closed.length,
    max_bytes: max === null ? null : max.bytes,
    max_day: max === null ? null : max.day,
  };
}

export function deviceOutages(params: URLSearchParams, devices: readonly DeviceReceiveStatus[], nowMs: number): DeviceOutageListResponse | null {
  const from = Date.parse(params.get('from') ?? '');
  const to = Date.parse(params.get('to') ?? '');
  if (Number.isNaN(from) || Number.isNaN(to) || from > to) return null;
  const limit = Number(params.get('limit') ?? '100');
  const types = params.getAll('device_type_code').map(Number);
  const end = Math.min(nowMs, to);
  const rows = devices
    .filter((device) => device.state === 'stale' && device.last_received_at !== null)
    .filter((device) => types.length === 0 || types.includes(device.device_type_code))
    .map((device) => {
      const start = Math.max(from, Date.parse(device.last_received_at ?? ''));
      return { device, seconds: Math.max(0, Math.floor((end - start) / 1000)) };
    })
    .filter((row) => row.seconds > 0)
    .sort((a, b) => b.seconds - a.seconds || a.device.device_id - b.device.device_id);
  return {
    from: new Date(from).toISOString(),
    to: new Date(to).toISOString(),
    stale_after_seconds: 300,
    recorded_since: new Date(from).toISOString(),
    summary: { devices: rows.length, total_seconds: rows.reduce((sum, row) => sum + row.seconds, 0) },
    devices: rows.slice(0, limit).map((row) => ({
      device_id: row.device.device_id,
      name: row.device.name,
      device_type_code: row.device.device_type_code,
      outage_seconds: row.seconds,
      outages: 1,
      open: true,
    })),
    has_more: rows.length > limit,
  };
}
