/**
 * Report 화면(J24, docs/plan/tasks/A22.md "J가 할 것"): 달력 기간 프리셋·비교 기간·인쇄.
 *
 * - 보고서 = 메뉴 구역 `report`의 콘텐츠 화면(A22 `report.daily`·`weekly`·`monthly`). 콘텐츠의 기간 목록(`ranges` — "지난 24시간" 같은 굴러가는 기간)에
 *   **달력 프리셋** 하나를 더한다: 화면 기본 기간이 하루 이하면 어제(0시~24시), 7일 이하면 지난주(월~일), 그보다 길면 지난달(1일~말일).
 *   날 경계는 **브라우저 시간대**다 — 보고서를 읽는 사람의 "어제"다. 주의 시작은 월요일(히트맵 `week_start` 기본과 같다).
 * - J38(A25 후속): 보고서는 `report.summary` 한 화면이다. 기간 고르개에 **어제·지난주·지난달·직접 지정**을 늘 모두 보인다.
 *   처음 열 때(주소에 기간이 없을 때)는 주소의 `preset=`(옛 주소 `report.daily|weekly|monthly`가 남긴다), 없으면 화면 기본 기간으로 하나를 고른다.
 *   직접 지정은 날 단위(시작 날 0시 ~ 끝 날 다음 날 0시)이고 화면 `max_range`를 넘지 못한다.
 * - 프리셋은 주소의 절대 `from`·`to`로 남는다(공유한 링크가 같은 기간을 연다). 비교 기간은 같은 길이의 바로 앞(README §4.3 `previous_period`) —
 *   지난달처럼 길이가 다른 달이면 "바로 앞 같은 길이"라 전달의 일부·전전달이 섞일 수 있다(A22 결정, 머리에 그대로 적는다).
 */
import type { ContentBoard } from '@web/api-client';
import { previousRange, relativeMs, type ResolvedRange } from './model.ts';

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

/** 그 시각이 든 날의 0시(브라우저 시간대). */
function startOfDay(ms: number): Date {
  const at = new Date(ms);
  return new Date(at.getFullYear(), at.getMonth(), at.getDate());
}

/** 프리셋 기간 [from, to) — 브라우저 시간대의 날 경계. `nowMs`가 든 날·주·달의 바로 앞. */
export function presetRange(preset: ReportPreset, nowMs: number): ResolvedRange {
  const today = startOfDay(nowMs);
  switch (preset) {
    case 'yesterday': {
      const from = new Date(today.getFullYear(), today.getMonth(), today.getDate() - 1);
      return { fromMs: from.getTime(), toMs: today.getTime() };
    }
    case 'last_week': {
      // 월요일 시작: getDay() 0 = 일요일 → 6일 전이 월요일.
      const sinceMonday = (today.getDay() + 6) % 7;
      const thisMonday = new Date(today.getFullYear(), today.getMonth(), today.getDate() - sinceMonday);
      const lastMonday = new Date(thisMonday.getFullYear(), thisMonday.getMonth(), thisMonday.getDate() - 7);
      return { fromMs: lastMonday.getTime(), toMs: thisMonday.getTime() };
    }
    case 'last_month': {
      const thisMonth = new Date(today.getFullYear(), today.getMonth(), 1);
      const lastMonth = new Date(today.getFullYear(), today.getMonth() - 1, 1);
      return { fromMs: lastMonth.getTime(), toMs: thisMonth.getTime() };
    }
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

/** 비교 기간(같은 길이 바로 앞). */
export function comparisonRange(range: ResolvedRange): ResolvedRange {
  return previousRange(range);
}

function pad(value: number): string {
  return String(value).padStart(2, '0');
}

/** 보고서 머리 글자: 날 경계면 날짜만("2026-12-09 ~ 2026-12-09"), 아니면 분까지. 끝은 포함하지 않는 경계라 날 경계면 하루 앞으로 적는다. */
export function describeRange(range: ResolvedRange): string {
  const from = new Date(range.fromMs);
  const to = new Date(range.toMs);
  const midnight = (at: Date): boolean => at.getHours() === 0 && at.getMinutes() === 0 && at.getSeconds() === 0 && at.getMilliseconds() === 0;
  const day = (at: Date): string => `${at.getFullYear()}-${pad(at.getMonth() + 1)}-${pad(at.getDate())}`;
  const minute = (at: Date): string => `${day(at)} ${pad(at.getHours())}:${pad(at.getMinutes())}`;
  if (midnight(from) && midnight(to)) {
    const last = new Date(to.getFullYear(), to.getMonth(), to.getDate() - 1);
    return day(from) === day(last) ? day(from) : `${day(from)} ~ ${day(last)}`;
  }
  return `${minute(from)} ~ ${minute(to)}`;
}

/** `<input type="date">` 값(`YYYY-MM-DD`, 브라우저 시간대). */
export function dayInput(ms: number): string {
  const at = new Date(ms);
  return `${at.getFullYear()}-${pad(at.getMonth() + 1)}-${pad(at.getDate())}`;
}

/** 반열린 기간의 끝(다음 날 0시)을 "끝 날"로. 날 경계가 아니면 그 시각이 든 날. */
export function lastDayInput(range: ResolvedRange): string {
  const to = new Date(range.toMs);
  const midnight = to.getHours() === 0 && to.getMinutes() === 0 && to.getSeconds() === 0 && to.getMilliseconds() === 0;
  return dayInput(midnight ? new Date(to.getFullYear(), to.getMonth(), to.getDate() - 1).getTime() : range.toMs);
}

/** `YYYY-MM-DD` → 그날 0시(브라우저 시간대). 모양이 틀리거나 없는 날(2월 30일)이면 `null`. */
function parseDay(text: string): Date | null {
  const match = /^(\d{4})-(\d{2})-(\d{2})$/.exec(text);
  if (match === null) return null;
  const [year, month, day] = [Number(match[1]), Number(match[2]), Number(match[3])];
  const at = new Date(year, month - 1, day);
  return at.getFullYear() === year && at.getMonth() === month - 1 && at.getDate() === day ? at : null;
}

/**
 * 직접 지정한 날 범위(시작 날·끝 날 포함) → `[시작 날 0시, 끝 날 다음 날 0시)`. 맞지 않으면 이유 글.
 * `maxMs`는 화면 `max_range`(없으면 `null`). 미래는 막지 않는다 — 데이터가 없을 뿐이다.
 */
export function customRange(fromText: string, toText: string, maxMs: number | null): ResolvedRange | { readonly error: string } {
  const from = parseDay(fromText);
  const last = parseDay(toText);
  if (from === null || last === null) return { error: '시작 날과 끝 날을 모두 고른다' };
  if (last.getTime() < from.getTime()) return { error: '끝 날이 시작 날보다 앞이다' };
  const to = new Date(last.getFullYear(), last.getMonth(), last.getDate() + 1);
  if (maxMs !== null && to.getTime() - from.getTime() > maxMs) return { error: `최대 ${Math.round(maxMs / DAY_MS)}일까지 고를 수 있다` };
  return { fromMs: from.getTime(), toMs: to.getTime() };
}
