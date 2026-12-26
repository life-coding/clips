/**
 * 시계열 버킷 시간대(FX12, spec/ir/README.md §3.8 3.8a): `time_zone`이 있으면 버킷이 그 시간대 자정에서 시작한다.
 * 실제 server(`TimeBuckets`)·콘솔(`report.ts bucketList`)과 같은 규칙 — 간격이 하루의 배수면 날짜 번호를 n의 배수로 내린 날의 자정,
 * 아니면 그날 자정 + 간격의 배수(버킷이 날을 넘지 않는다). 없으면 UTC 내림(옛 뜻).
 */
import { badRequest } from './problems.ts';

const DAY_MS = 86_400_000;
const ZONE_NAME = /^[A-Za-z][A-Za-z0-9_+-]*(\/[A-Za-z0-9_+-]+){0,3}$/;
const formatters = new Map<string, Intl.DateTimeFormat>();

/** IR `time_zone` 검사(4.21): 모양·아는 이름·간격이 하루를 나눠떨어뜨리는지. 없으면 `null`. */
export function readBucketZone(spec: Record<string, unknown>, stepMs: number): string | null {
  const zone = spec['time_zone'];
  if (zone === undefined) return null;
  if (typeof zone !== 'string' || zone.length > 64 || !ZONE_NAME.test(zone)) throw badRequest('time_zone은 IANA 시간대 이름이다.');
  try {
    formatter(zone);
  } catch {
    throw badRequest('모르는 시간대다(4.21).');
  }
  if (stepMs % DAY_MS !== 0 && DAY_MS % stepMs !== 0) throw badRequest('시간대가 있으면 간격이 하루를 나눠떨어뜨려야 한다(4.21).');
  return zone;
}

function formatter(zone: string): Intl.DateTimeFormat {
  let found = formatters.get(zone);
  if (found === undefined) {
    found = new Intl.DateTimeFormat('en-US', { timeZone: zone, hourCycle: 'h23', year: 'numeric', month: 'numeric', day: 'numeric', hour: 'numeric', minute: 'numeric', second: 'numeric' });
    formatters.set(zone, found);
  }
  return found;
}

/** 그 시각의 벽시계(년·월·일·시·분·초). */
function wall(ms: number, zone: string): number[] {
  const parts: Record<string, number> = {};
  for (const part of formatter(zone).formatToParts(new Date(ms))) parts[part.type] = Number(part.value);
  return [parts['year'] ?? 1970, parts['month'] ?? 1, parts['day'] ?? 1, parts['hour'] ?? 0, parts['minute'] ?? 0, parts['second'] ?? 0];
}

/** 벽시계 날의 자정 → 시각. 오프셋을 두 번 맞춰 여름 시간 날도 맞춘다. */
function midnight(year: number, month: number, day: number, zone: string): number {
  const target = Date.UTC(year, month - 1, day);
  let guess = target;
  for (let pass = 0; pass < 3; pass += 1) {
    const [y, mo, d, h, mi, s] = wall(guess, zone);
    const seen = Date.UTC(y ?? 1970, (mo ?? 1) - 1, d ?? 1, h ?? 0, mi ?? 0, s ?? 0);
    if (seen === target) break;
    guess += target - seen;
  }
  return guess;
}

/** 행 시각이 든 버킷의 시작(ms). */
export function bucketStartMs(ms: number, stepMs: number, zone: string | null): number {
  if (zone === null) return Math.floor(ms / stepMs) * stepMs;
  const [year, month, day] = wall(ms, zone);
  if (stepMs % DAY_MS === 0) {
    const days = stepMs / DAY_MS;
    const number = Math.round(Date.UTC(year ?? 1970, (month ?? 1) - 1, day ?? 1) / DAY_MS);
    return midnight(1970, 1, 1 + Math.floor(number / days) * days, zone);
  }
  const start = midnight(year ?? 1970, month ?? 1, day ?? 1, zone);
  return start + Math.floor((ms - start) / stepMs) * stepMs;
}
