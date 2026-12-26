/**
 * 원본 보관 기간 목 (spec/openapi/system.yaml §7, 작업 FX11). 개발 콘솔의 Monitor › System 보관 기간 카드가 그릴 만큼만.
 *
 * 묶음·기본 일수는 schema/ddl/clickhouse/storage.properties와 같다. 데이터는 "45일 전부터 쌓였다"로 두고, 위협은 디스크 상한이 일찍 지워
 * 30일치만 남은 것으로 둔다 — 화면이 "실제 < 설정"을 그리는지 보려는 것이다. 바꾸기는 목 안에서만 기억한다(재기동하면 기본값).
 */
import type { SystemComponents } from '@web/api-client';
import { HttpProblem, badRequest } from './problems.ts';

type Schemas = SystemComponents['schemas'];
type RetentionSettings = Schemas['RetentionSettings'];
type RetentionPreview = Schemas['RetentionPreview'];
type RetentionChange = Schemas['RetentionChange'];

const DAY_MS = 86_400_000;
const MIN_DAYS = 1;
const MAX_DAYS = 3650;

/** 묶음 → 기본 일수(storage.properties retention_days.*). */
const DEFAULTS: Readonly<Record<string, number>> = {
  auth_vpn: 180,
  ddos: 180,
  file_malware: 180,
  metrics: 30,
  raw: 180,
  system: 180,
  threat: 180,
  traffic: 90,
};

/** 묶음 → 데이터가 있는 날 수(목 상황). 없는 묶음은 45일. */
const HISTORY_DAYS: Readonly<Record<string, number>> = { threat: 30, metrics: 30 };
/** 묶음 → 하루 크기(바이트). */
const DAILY_BYTES: Readonly<Record<string, number>> = { traffic: 9_000_000_000, threat: 600_000_000, metrics: 2_000_000_000 };

function isoDay(ms: number): string {
  return new Date(ms).toISOString().slice(0, 10);
}

export class RetentionStore {
  private readonly days = new Map<string, number>(Object.entries(DEFAULTS));

  settings(nowMs: number): RetentionSettings {
    const today = Math.floor(nowMs / DAY_MS) * DAY_MS;
    const logs = [...this.days.keys()].sort().map((group) => {
      const retention = this.days.get(group) ?? DEFAULTS[group] ?? 1;
      const kept = Math.min(retention, HISTORY_DAYS[group] ?? 45);
      const empty = group === 'raw';
      const daily = DAILY_BYTES[group] ?? 50_000_000;
      return {
        group,
        table: `log_${group}`,
        retention_days: retention,
        default_days: DEFAULTS[group] ?? retention,
        oldest_day: empty ? null : isoDay(today - kept * DAY_MS),
        retained_days: empty ? null : kept,
        bytes: empty ? 0 : daily * (kept + 1),
        rows: empty ? 0 : Math.round((daily * (kept + 1)) / 400),
      };
    });
    return {
      measured_at: new Date(nowMs).toISOString(),
      today: isoDay(today),
      min_days: MIN_DAYS,
      max_days: MAX_DAYS,
      logs,
      rollups: [
        { interval: '1m', tables: ['rollup_stats_1m', 'rollup_threat_1m', 'rollup_counter_1m'], retention_days: 30 },
        { interval: '1h', tables: ['rollup_stats_1h', 'rollup_threat_1h', 'rollup_counter_1h'], retention_days: 400 },
        { interval: '1d', tables: ['rollup_stats_1d', 'rollup_threat_1d', 'rollup_device_types_1d', 'rollup_counter_1d'], retention_days: 1830 },
      ],
    };
  }

  preview(body: unknown, nowMs: number): RetentionPreview {
    return this.plan(parseLogs(body), nowMs);
  }

  update(body: unknown, nowMs: number): RetentionSettings {
    const logs = parseLogs(body);
    const confirm = typeof body === 'object' && body !== null && (body as { confirm_delete?: unknown }).confirm_delete === true;
    const plan = this.plan(logs, nowMs);
    const deleteDays = plan.changes.reduce((sum, change) => sum + change.delete_days, 0);
    if (deleteDays > 0 && !confirm) {
      throw new HttpProblem(
        409,
        'urn:problem:data.retention.confirm-required',
        '지울 날이 있어 확인이 필요하다',
        `줄이면 ${String(deleteDays)}일치(${String(plan.delete_bytes)}바이트)를 지운다. 확인하고 confirm_delete를 참으로 다시 보낸다`,
      );
    }
    for (const [group, days] of Object.entries(logs)) this.days.set(group, days);
    return this.settings(nowMs);
  }

  private plan(logs: Readonly<Record<string, number>>, nowMs: number): RetentionPreview {
    const today = Math.floor(nowMs / DAY_MS) * DAY_MS;
    const current = this.settings(nowMs);
    const changes: RetentionChange[] = Object.keys(logs)
      .sort()
      .map((group) => {
        const to = logs[group] ?? 1;
        const row = current.logs.find((item) => item.group === group);
        const kept = row?.retained_days ?? 0;
        const deleteDays = Math.max(0, kept - to);
        const daily = DAILY_BYTES[group] ?? 50_000_000;
        return {
          group,
          from_days: row?.retention_days ?? null,
          to_days: to,
          keep_from_day: isoDay(today - to * DAY_MS),
          delete_days: deleteDays,
          delete_bytes: deleteDays * daily,
          delete_rows: Math.round((deleteDays * daily) / 400),
        };
      });
    return {
      today: isoDay(today),
      changes,
      delete_bytes: changes.reduce((sum, change) => sum + change.delete_bytes, 0),
      delete_rows: changes.reduce((sum, change) => sum + change.delete_rows, 0),
    };
  }
}

/** 본문의 logs(묶음 → 일수). 모양은 400, 모르는 묶음·범위 밖은 422(server와 같다). */
function parseLogs(body: unknown): Record<string, number> {
  if (typeof body !== 'object' || body === null) throw badRequest('본문은 JSON 객체다.');
  const logs = (body as { logs?: unknown }).logs;
  if (typeof logs !== 'object' || logs === null || Array.isArray(logs)) throw badRequest('logs는 객체이고 빠질 수 없다.');
  const out: Record<string, number> = {};
  const items: { field: string; reason: string }[] = [];
  for (const [group, value] of Object.entries(logs as Record<string, unknown>)) {
    if (typeof value !== 'number' || !Number.isInteger(value)) throw badRequest(`logs.${group}는 정수다.`);
    if (!(group in DEFAULTS)) items.push({ field: `logs.${group}`, reason: '모르는 묶음이다' });
    else if (value < MIN_DAYS || value > MAX_DAYS) items.push({ field: `logs.${group}`, reason: `보관 일수는 ${String(MIN_DAYS)}~${String(MAX_DAYS)}일이다` });
    out[group] = value;
  }
  if (Object.keys(out).length === 0) items.push({ field: 'logs', reason: '바꿀 묶음이 없다' });
  if (items.length > 0) {
    throw new HttpProblem(422, 'urn:problem:data.retention.rejected', '보관 기간을 바꿀 수 없다', '모르는 묶음이거나 범위 밖이다', items);
  }
  return out;
}
