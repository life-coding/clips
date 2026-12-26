/**
 * Report 화면(J24, docs/plan/tasks/A22.md "J가 할 것"): 달력 기간 프리셋·비교 기간·인쇄.
 *
 * - 보고서 = 메뉴 구역 `report`의 콘텐츠 화면. 콘텐츠의 기간 목록(`ranges` — "지난 24시간" 같은 굴러가는 기간)에
 *   **달력 프리셋**을 더한다: 화면 기본 기간이 하루 이하면 어제(0시~24시), 7일 이하면 지난주(월~일), 그보다 길면 지난달(1일~말일).
 *   주의 시작은 월요일(히트맵 `week_start` 기본과 같다).
 * - J38(A25 후속): 보고서는 `report.summary` 한 화면이다. 기간 고르개에 **어제·지난주·지난달·직접 지정**을 늘 모두 보인다.
 *   처음 열 때(주소에 기간이 없을 때)는 주소의 `preset=`(옛 주소 `report.daily|weekly|monthly`가 남긴다), 없으면 화면 기본 기간으로 하나를 고른다.
 *   직접 지정은 날 단위(시작 날 0시 ~ 끝 날 다음 날 0시)이고 화면 `max_range`를 넘지 못한다.
 * - 프리셋은 주소의 절대 `from`·`to`로 남는다(공유한 링크가 같은 기간을 연다).
 * - J40 — **날 경계는 시스템 시간대 하나**(RP-D3, 기본 `Asia/Seoul`)다. 브라우저 시간대가 아니다: 화면의 "지난주"와 예약 메일·서버 파일의
 *   "지난주"가 같아야 같은 숫자다(RP-R12). 보고서 API 응답의 `time_zone`을 받으면 그 값으로 바꾼다(`learnSystemTimeZone`).
 * - J40 — **비교 기간은 달력 단위**(RP-D4, reports.yaml §2): 기간이 시스템 시간대의 하루·월요일 시작 한 주·한 달과 꼭 맞으면 바로 앞 같은
 *   달력 단위(어제↔그제, 지난주↔그 전 주, 지난달↔전전달 — 길이가 달라도), 그 밖은 같은 길이 바로 앞. **보고서 화면만** 이 규칙이다 —
 *   대시보드·관제의 `previous_period`는 굴러가는 기간이라 같은 길이 앞 그대로다(`compareRangeFor`). 서버와 같은 골든(spec/content/report-goldens.json)으로 시험한다.
 */
import type { ContentBoard } from '@web/api-client';
import { bucketStarts, MAX_BUCKETS, previousRange, relativeMs, type ResolvedRange } from './model.ts';

export type ReportPreset = 'yesterday' | 'last_week' | 'last_month';

/** 기간 단추의 차례(늘 모두 보인다). */
export const REPORT_PRESETS: readonly ReportPreset[] = ['yesterday', 'last_week', 'last_month'];

/** 주소 `preset=` 값. 외부 입력이라 아는 값만 받는다. */
export function parsePreset(text: string | null): ReportPreset | null {
  return text !== null && (REPORT_PRESETS as readonly string[]).includes(text) ? (text as ReportPreset) : null;
}

/** 그 기간에 맞는 프리셋. 없으면 `null`(직접 지정한 기간). */
export function matchingPreset(range: ResolvedRange, nowMs: number): ReportPreset | null {
  return REPORT_PRESETS.find((preset) => isPreset(preset, range, nowMs)) ?? null;
}

export const PRESET_LABEL: Readonly<Record<ReportPreset, string>> = {
  yesterday: '어제',
  last_week: '지난주',
  last_month: '지난달',
};

const DAY_MS = 86_400_000;

// ---------------------------------------------------------------- 시스템 시간대 (RP-D3)

/** 설치 기본값(reports.yaml §2, server `platform.time.zone` 기본). 서버가 알려 주기 전까지 쓴다. */
export const DEFAULT_TIME_ZONE = 'Asia/Seoul';

let systemZone = DEFAULT_TIME_ZONE;
const formatters = new Map<string, Intl.DateTimeFormat>();

function formatter(zone: string): Intl.DateTimeFormat {
  let found = formatters.get(zone);
  if (found === undefined) {
    found = new Intl.DateTimeFormat('en-US', {
      timeZone: zone,
      hourCycle: 'h23',
      year: 'numeric',
      month: 'numeric',
      day: 'numeric',
      hour: 'numeric',
      minute: 'numeric',
      second: 'numeric',
      weekday: 'short',
    });
    formatters.set(zone, found);
  }
  return found;
}

/** 지금 쓰는 시스템 시간대(IANA 이름). */
export function systemTimeZone(): string {
  return systemZone;
}

/**
 * 서버가 알려 준 시스템 시간대(보고서 API 응답의 `time_zone`)로 바꾼다. 외부 입력이라 IANA 지역 이름 모양이고 브라우저가 아는 것만 받는다
 * (고정 오프셋 "+09:00"은 일광 절약 시간 규칙이 없어 받지 않는다 — server `ServerConfig`와 같은 규칙). 바뀌었으면 `true`.
 */
export function learnSystemTimeZone(zone: string | null | undefined): boolean {
  if (typeof zone !== 'string' || zone.length > 64 || !/^[A-Za-z_]+(\/[A-Za-z0-9_+-]+)*$/.test(zone) || zone === systemZone) return false;
  try {
    formatter(zone);
  } catch {
    return false;
  }
  systemZone = zone;
  return true;
}

/** 그 시각이 든 날의 0시(시스템 시간대). 알람 "오늘 해결"·기준선의 날 경계도 이것을 쓴다 — 보고서와 같은 날이어야 같은 숫자다. */
export function startOfSystemDay(ms: number): number {
  return startOfDay(ms).ms;
}

/** 테스트용: 기본 시간대로 되돌린다. */
export function resetSystemTimeZone(): void {
  systemZone = DEFAULT_TIME_ZONE;
}

interface Wall {
  readonly year: number;
  readonly month: number;
  readonly day: number;
  readonly hour: number;
  readonly minute: number;
  readonly second: number;
  /** 1 = 월 … 7 = 일(ISO 8601). */
  readonly weekday: number;
}

const WEEKDAYS: Readonly<Record<string, number>> = { Mon: 1, Tue: 2, Wed: 3, Thu: 4, Fri: 5, Sat: 6, Sun: 7 };

/** 그 시각의 시스템 시간대 벽시계 값. */
function wallOf(ms: number, zone = systemZone): Wall {
  const parts: Record<string, string> = {};
  for (const part of formatter(zone).formatToParts(new Date(ms))) parts[part.type] = part.value;
  return {
    year: Number(parts['year']),
    month: Number(parts['month']),
    day: Number(parts['day']),
    hour: Number(parts['hour']),
    minute: Number(parts['minute']),
    second: Number(parts['second']),
    weekday: WEEKDAYS[parts['weekday'] ?? ''] ?? 1,
  };
}

/**
 * 시스템 시간대의 벽시계 시각 → 시각(ms). 날·달이 넘치면 넘겨 센다(`day - 1`, `month + 1`이 그대로 된다 — `Date.UTC`와 같다).
 * 일광 절약 시간 경계에서 없는 시각은 그 뒤, 두 번 있는 시각은 앞의 것이다(reports.yaml `Cadence`와 같은 규칙에 가깝게 — 날 0시에는 드물다).
 */
export function zonedMs(year: number, month: number, day: number, hour = 0, minute = 0, zone = systemZone): number {
  const target = Date.UTC(year, month - 1, day, hour, minute);
  let guess = target;
  for (let pass = 0; pass < 3; pass += 1) {
    const wall = wallOf(guess, zone);
    const seen = Date.UTC(wall.year, wall.month - 1, wall.day, wall.hour, wall.minute, wall.second);
    const next = guess + (target - seen);
    if (next === guess) break;
    guess = next;
  }
  return guess;
}

function isMidnight(wall: Wall): boolean {
  return wall.hour === 0 && wall.minute === 0 && wall.second === 0;
}

/** 그 시각이 든 날의 0시(시스템 시간대). */
function startOfDay(ms: number): { readonly ms: number; readonly wall: Wall } {
  const wall = wallOf(ms);
  const start = zonedMs(wall.year, wall.month, wall.day);
  return { ms: start, wall: wallOf(start) };
}

/** 보고서 화면인가(메뉴 구역 `report`). */
export function isReportBoard(board: Pick<ContentBoard, 'menu'>): boolean {
  return board.menu?.section === 'report';
}

/** 화면 기본 기간 → 달력 프리셋. */
export function reportPreset(board: Pick<ContentBoard, 'time'>): ReportPreset {
  const span = relativeMs(board.time.default_range) ?? DAY_MS;
  if (span <= DAY_MS) return 'yesterday';
  if (span <= 7 * DAY_MS) return 'last_week';
  return 'last_month';
}

/** 프리셋 기간 [from, to) — 시스템 시간대의 날 경계. `nowMs`가 든 날·주·달의 바로 앞. */
export function presetRange(preset: ReportPreset, nowMs: number): ResolvedRange {
  const today = startOfDay(nowMs);
  const { year, month, day, weekday } = today.wall;
  switch (preset) {
    case 'yesterday':
      return { fromMs: zonedMs(year, month, day - 1), toMs: today.ms };
    case 'last_week': {
      const thisMonday = day - (weekday - 1);
      return { fromMs: zonedMs(year, month, thisMonday - 7), toMs: zonedMs(year, month, thisMonday) };
    }
    case 'last_month':
      return { fromMs: zonedMs(year, month - 1, 1), toMs: zonedMs(year, month, 1) };
    default: {
      const exhaustive: never = preset;
      return exhaustive;
    }
  }
}

/** 지금 기간이 그 프리셋인가(주소의 절대 기간이 프리셋과 같으면 단추를 눌린 것으로 그린다). */
export function isPreset(preset: ReportPreset, range: ResolvedRange, nowMs: number): boolean {
  const expected = presetRange(preset, nowMs);
  return expected.fromMs === range.fromMs && expected.toMs === range.toMs;
}

/** 기간이 시스템 시간대의 어느 달력 단위와 꼭 맞나. 아니면 `null`. */
export function calendarUnit(range: ResolvedRange): 'day' | 'week' | 'month' | null {
  const from = wallOf(range.fromMs);
  if (!isMidnight(from) || !isMidnight(wallOf(range.toMs))) return null;
  if (range.toMs === zonedMs(from.year, from.month, from.day + 1)) return 'day';
  if (from.weekday === 1 && range.toMs === zonedMs(from.year, from.month, from.day + 7)) return 'week';
  if (from.day === 1 && range.toMs === zonedMs(from.year, from.month + 1, 1)) return 'month';
  return null;
}

/** 보고서 비교 기간(RP-D4 달력 단위). 달력 단위가 아니면 같은 길이 바로 앞. */
export function comparisonRange(range: ResolvedRange): ResolvedRange {
  const from = wallOf(range.fromMs);
  switch (calendarUnit(range)) {
    case 'day':
      return { fromMs: zonedMs(from.year, from.month, from.day - 1), toMs: range.fromMs };
    case 'week':
      return { fromMs: zonedMs(from.year, from.month, from.day - 7), toMs: range.fromMs };
    case 'month':
      return { fromMs: zonedMs(from.year, from.month - 1, 1), toMs: range.fromMs };
    default:
      return previousRange(range);
  }
}

/**
 * 위젯 `compare: previous_period`의 앞 기간. 보고서 화면은 달력 단위(RP-D4), 그 밖 화면은 같은 길이 바로 앞(README §4.3) —
 * 대시보드·관제는 굴러가는 기간이라 "지난주 대비"가 달력 주가 아니다(J40 확인, 작업 문서 결과 절).
 */
/**
 * 시계열 버킷의 원점 시간대(FX12, spec/content README §4.3 "버킷 시간대"): 보고서 구역 보드는 시스템 시간대, 그 밖은 `null`(UTC 내림 — 옛 뜻).
 * 질의의 `aggregation.time_zone`과 빈 버킷 채우기(`bucketList`)가 같은 값을 써야 막대가 맞는다.
 */
export function bucketZoneFor(board: Pick<ContentBoard, 'menu'>): string | null {
  return isReportBoard(board) ? systemZone : null;
}

/**
 * 버킷 시작 시각 목록. `zone`이 없으면 UTC 내림(`bucketStarts`), 있으면 그 시간대 자정에서 간격씩(spec/ir §3.8a — server `TimeBuckets`와 같은 규칙).
 * 간격이 하루의 배수면 날 단위(그 시간대 날짜 번호를 n의 배수로 내린 날의 자정), 아니면 그날 자정 + 간격의 배수이고 버킷이 날을 넘지 않는다.
 */
export function bucketList(range: ResolvedRange, stepMs: number, zone: string | null): number[] {
  if (zone === null || stepMs <= 0) return bucketStarts(range, stepMs);
  const starts: number[] = [];
  for (let at = zonedBucketStart(range.fromMs, stepMs, zone); at < range.toMs && starts.length <= MAX_BUCKETS * 4; at = nextZonedBucket(at, stepMs, zone)) {
    starts.push(at);
  }
  return starts;
}

/** 그 시각이 든 그 시간대 날: 자정 시각과 1970-01-01부터 센 날짜 번호. */
function zonedDay(ms: number, zone: string): { readonly startMs: number; readonly dayNumber: number; readonly wall: Wall } {
  const wall = wallOf(ms, zone);
  return { startMs: zonedMs(wall.year, wall.month, wall.day, 0, 0, zone), dayNumber: Math.round(Date.UTC(wall.year, wall.month - 1, wall.day) / DAY_MS), wall };
}

function zonedBucketStart(ms: number, stepMs: number, zone: string): number {
  const day = zonedDay(ms, zone);
  if (stepMs % DAY_MS === 0) {
    const days = stepMs / DAY_MS;
    return zonedMs(1970, 1, 1 + Math.floor(day.dayNumber / days) * days, 0, 0, zone);
  }
  return day.startMs + Math.floor((ms - day.startMs) / stepMs) * stepMs;
}

function nextZonedBucket(at: number, stepMs: number, zone: string): number {
  const { wall } = zonedDay(at, zone);
  if (stepMs % DAY_MS === 0) return zonedMs(wall.year, wall.month, wall.day + stepMs / DAY_MS, 0, 0, zone);
  // 버킷은 날을 넘지 않는다 — 여름 시간으로 25시간인 날에 같은 버킷을 되풀이하지 않게 다음 날 자정에서 끊는다.
  return Math.min(at + stepMs, zonedMs(wall.year, wall.month, wall.day + 1, 0, 0, zone));
}

export function compareRangeFor(board: Pick<ContentBoard, 'menu'>, range: ResolvedRange): ResolvedRange {
  return isReportBoard(board) ? comparisonRange(range) : previousRange(range);
}

/** 기간의 날 수(시스템 시간대 날 경계 기준 — 23·25시간 날도 하루). 날 경계가 아니면 시간 길이를 하루로 나눠 반올림. */
export function dayCount(range: ResolvedRange): number {
  const from = wallOf(range.fromMs);
  const to = wallOf(range.toMs);
  if (isMidnight(from) && isMidnight(to)) return Math.round((Date.UTC(to.year, to.month - 1, to.day) - Date.UTC(from.year, from.month - 1, from.day)) / DAY_MS);
  return Math.round((range.toMs - range.fromMs) / DAY_MS);
}

function pad(value: number): string {
  return String(value).padStart(2, '0');
}

function dayText(wall: Pick<Wall, 'year' | 'month' | 'day'>): string {
  return `${wall.year}-${pad(wall.month)}-${pad(wall.day)}`;
}

/** 보고서 머리 글자: 날 경계면 날짜만("2026-12-09 ~ 2026-12-09"), 아니면 분까지. 끝은 포함하지 않는 경계라 날 경계면 하루 앞으로 적는다. */
export function describeRange(range: ResolvedRange): string {
  const from = wallOf(range.fromMs);
  const to = wallOf(range.toMs);
  const minute = (at: Wall): string => `${dayText(at)} ${pad(at.hour)}:${pad(at.minute)}`;
  if (isMidnight(from) && isMidnight(to)) {
    const last = wallOf(zonedMs(to.year, to.month, to.day - 1));
    return dayText(from) === dayText(last) ? dayText(from) : `${dayText(from)} ~ ${dayText(last)}`;
  }
  return `${minute(from)} ~ ${minute(to)}`;
}

/** 시각 하나를 시스템 시간대로(`YYYY-MM-DD HH:mm`). 이력·예약 목록이 쓴다. */
export function describeInstant(ms: number): string {
  const at = wallOf(ms);
  return `${dayText(at)} ${pad(at.hour)}:${pad(at.minute)}`;
}

/** `<input type="date">` 값(`YYYY-MM-DD`, 시스템 시간대). */
export function dayInput(ms: number): string {
  return dayText(wallOf(ms));
}

/** 반열린 기간의 끝(다음 날 0시)을 "끝 날"로. 날 경계가 아니면 그 시각이 든 날. */
export function lastDayInput(range: ResolvedRange): string {
  const to = wallOf(range.toMs);
  return isMidnight(to) ? dayText(wallOf(zonedMs(to.year, to.month, to.day - 1))) : dayText(to);
}

/** `YYYY-MM-DD` → 그날 0시(시스템 시간대). 모양이 틀리거나 없는 날(2월 30일)이면 `null`. */
function parseDay(text: string): { readonly year: number; readonly month: number; readonly day: number } | null {
  const match = /^(\d{4})-(\d{2})-(\d{2})$/.exec(text);
  if (match === null) return null;
  const [year, month, day] = [Number(match[1]), Number(match[2]), Number(match[3])];
  const at = new Date(Date.UTC(year, month - 1, day));
  return at.getUTCFullYear() === year && at.getUTCMonth() === month - 1 && at.getUTCDate() === day ? { year, month, day } : null;
}

/**
 * 직접 지정한 날 범위(시작 날·끝 날 포함) → `[시작 날 0시, 끝 날 다음 날 0시)`(시스템 시간대). 맞지 않으면 이유 글.
 * `maxMs`는 화면 `max_range`(없으면 `null`). 미래는 막지 않는다 — 데이터가 없을 뿐이다.
 */
export function customRange(fromText: string, toText: string, maxMs: number | null): ResolvedRange | { readonly error: string } {
  const from = parseDay(fromText);
  const last = parseDay(toText);
  if (from === null || last === null) return { error: '시작 날과 끝 날을 모두 고른다' };
  const fromMs = zonedMs(from.year, from.month, from.day);
  const toMs = zonedMs(last.year, last.month, last.day + 1);
  if (toMs <= fromMs) return { error: '끝 날이 시작 날보다 앞이다' };
  if (maxMs !== null && toMs - fromMs > maxMs) return { error: `최대 ${Math.round(maxMs / DAY_MS)}일까지 고를 수 있다` };
  return { fromMs, toMs };
}
