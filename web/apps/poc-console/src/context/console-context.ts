/**
 * 화면 사이에 공유하는 컨텍스트(P1, docs/ui/monitoring-analysis.md §1)와 드릴다운(P2) 링크.
 *
 * PoC는 탭·저장 검색이 없으므로 **기간과 범위**만 공유한다. 저장 모양은 검색 화면의 URL 상태
 * (search/state.ts)를 그대로 쓴다 — 검증 규칙을 한 벌만 두기 위해서다. 저장소는 `sessionStorage`라서
 * 브라우저 탭을 닫으면 사라지고, 탭끼리 섞이지 않는다.
 *
 * 저장된 값도 외부 입력처럼 다룬다(개발자 도구로 고칠 수 있다). 읽을 때 `parseState`가 검사하고,
 * 깨졌으면 없는 것으로 본다.
 *
 * 스레드 안전성: 브라우저 단일 스레드에서만 쓴다.
 */
import type { TimeRange } from '@web/api-client';
import { EMPTY_SCOPE, type ChipValue, type SearchScope } from '../search/query.ts';
import { defaultState, newChipId, parseState, serializeState } from '../search/state.ts';

export interface ConsoleContext {
  readonly timeRange: TimeRange;
  readonly scope: SearchScope;
}

/** sessionStorage 키. ThemeToggle의 `console.theme`과 같은 접두사를 쓴다. */
const STORAGE_KEY = 'console.context';

let cached: { raw: string | null; value: ConsoleContext | null } = { raw: null, value: null };
const listeners = new Set<() => void>();

function storage(): Storage | null {
  try {
    const candidate = globalThis.sessionStorage;
    // 전역이 있어도 메서드가 없을 수 있다(Node 25의 실험 기능 등). 쓸 수 있을 때만 쓴다.
    return typeof candidate?.getItem === 'function' ? candidate : null;
  } catch {
    // 저장소를 막은 브라우저(개인정보 보호 모드 등)에서는 공유 없이 동작한다. 화면 기능은 그대로다.
    return null;
  }
}

/**
 * 공유 컨텍스트를 읽는다. 없거나 깨졌으면 `null`(호출자가 자기 기본값을 쓴다).
 * 값이 바뀌지 않았으면 같은 객체를 돌려준다(`useSyncExternalStore`의 getSnapshot으로 쓸 수 있게).
 */
export function readContext(): ConsoleContext | null {
  const raw = storage()?.getItem(STORAGE_KEY) ?? null;
  if (raw === cached.raw) return cached.value;
  const parsed = raw === null ? null : parseState(raw);
  const value = parsed === null ? null : { timeRange: parsed.timeRange, scope: parsed.scope };
  cached = { raw, value };
  return value;
}

/** 공유 컨텍스트를 바꾼다. 같은 값이면 아무것도 하지 않는다. */
export function writeContext(context: ConsoleContext): void {
  const raw = serializeState({ ...defaultState(context.timeRange), scope: context.scope });
  const store = storage();
  if (store === null || store.getItem(STORAGE_KEY) === raw) return;
  store.setItem(STORAGE_KEY, raw);
  for (const listener of listeners) listener();
}

/** 컨텍스트가 바뀔 때 부른다. 돌려준 함수로 구독을 푼다. */
export function subscribeContext(listener: () => void): () => void {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

/** 테스트 전용. */
export function clearContext(): void {
  storage()?.removeItem(STORAGE_KEY);
  for (const listener of listeners) listener();
}

/** 지금부터 거슬러 `seconds`초. 드릴다운의 "최근 N분"에 쓴다. */
export function recentRange(seconds: number, now: number = Date.now()): TimeRange {
  return {
    from: new Date(now - seconds * 1000).toISOString(),
    to: new Date(now).toISOString(),
    field: 'event_time',
  };
}

export interface DrilldownCondition {
  readonly field: string;
  readonly value: ChipValue;
}

export interface Drilldown {
  readonly timeRange: TimeRange;
  readonly scope?: SearchScope;
  /** 같은 조건을 칩으로 싣는다. 사용자가 검색 화면에서 끄거나 지울 수 있다. */
  readonly conditions?: readonly DrilldownCondition[];
  /** 원래 화면이 쓰던 DSL(통계의 조건 DSL 등). */
  readonly dsl?: string;
}

/**
 * 검색 화면으로 내려가는 해시(`#/search?s=...`)를 만든다(P2).
 * 링크로 쓰므로 키보드·새 탭 열기가 그대로 된다. 값은 search/state.ts가 직렬화한다(검증은 읽는 쪽이 한다).
 */
export function drilldownHash(target: Drilldown): string {
  const state = {
    ...defaultState(target.timeRange),
    scope: target.scope ?? EMPTY_SCOPE,
    dsl: target.dsl ?? '',
    chips: (target.conditions ?? []).map((condition) => ({
      id: newChipId(),
      field: condition.field,
      value: condition.value,
      exclude: false,
      enabled: true,
    })),
  };
  return `#/search?${serializeState(state)}`;
}

const TIME_FORMAT = new Intl.DateTimeFormat('ko-KR', {
  month: '2-digit',
  day: '2-digit',
  hour: '2-digit',
  minute: '2-digit',
  hour12: false,
});

/** 머리말에 보여줄 한 줄 요약. 예: `12. 03. 14:55 → 12. 03. 15:55 · 장비 2 · 모듈 1`. */
export function describeContext(context: ConsoleContext | null): string {
  if (context === null) return '공유 기간 없음';
  const { from, to } = context.timeRange;
  const parts = [`${TIME_FORMAT.format(new Date(from))} → ${TIME_FORMAT.format(new Date(to))}`];
  const { deviceTypes, categories, modules } = context.scope;
  if (deviceTypes.length + categories.length + modules.length === 0) parts.push('범위 전체');
  if (deviceTypes.length > 0) parts.push(`장비 ${deviceTypes.length}`);
  if (categories.length > 0) parts.push(`카테고리 ${categories.length}`);
  if (modules.length > 0) parts.push(`모듈 ${modules.length}`);
  return parts.join(' · ');
}
