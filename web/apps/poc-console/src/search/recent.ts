/**
 * 최근 검색 — 브라우저에만 둔다(J42, SR-K4 "다시 하는 데 클릭 2번"). 서버의 저장된 검색과 달리 이름을 묻지 않고 실행할 때마다 쌓는다.
 *
 * 저장소 글은 외부 입력이다(다른 탭·확장이 고칠 수 있다). 읽을 때 모양·길이·개수를 모두 보고 맞지 않는 항목은 버린다(coding-rules §3.1).
 * 검색 상태는 URL 상태 글(`serializeState`) 그대로 둔다 — 같은 검증(`parseState`)으로 되살린다.
 */
import { RECENT_BASE_KEY, onSearchOwnerChange, ownedKey } from './owner.ts';
import { parseState, serializeState, type SearchState } from './state.ts';

/** 기본 열쇠. 로그인한 뒤에는 사용자마다 다른 열쇠를 쓴다(owner.ts). */
export const RECENT_STORAGE_KEY = RECENT_BASE_KEY;
/** 보여 줄 만큼만 남긴다. 늘리면 목록이 길어 오히려 찾기 어렵다. */
export const MAX_RECENT = 15;
/** 항목 하나의 상태 글 상한(URL 상태와 같은 64 KiB보다 작게 — 저장소 전체가 몇백 KiB를 넘지 않게). */
const MAX_STATE_LENGTH = 16 * 1024;

export interface RecentSearch {
  /** 실행한 시각(ms). */
  readonly at: number;
  /** 사람이 읽는 한 줄(DSL, 없으면 "조건 없음"). */
  readonly label: string;
  /** URL 상태 글. */
  readonly state: string;
}

let memory: string | null = null;
// 사용자가 바뀌면 앞 사용자의 메모리 사본을 버린다.
onSearchOwnerChange(() => {
  memory = null;
});

function storage(): Storage | null {
  try {
    const candidate = globalThis.localStorage;
    // Node 25는 메서드 없는 localStorage 전역을 둔다. 쓸 수 있는 것만 쓴다(tabs.ts와 같다).
    return candidate !== undefined && typeof candidate.getItem === 'function' ? candidate : null;
  } catch {
    return null;
  }
}

/** 상태 → 목록에 보일 한 줄. DSL과 칩 수를 적는다. */
export function recentLabel(state: SearchState): string {
  const dsl = state.dsl.trim();
  const chips = state.chips.filter((chip) => chip.enabled).length;
  const head = dsl.length === 0 ? '조건 없음' : dsl;
  return chips === 0 ? head : `${head} · 조건 칩 ${chips}개`;
}

export function readRecent(): RecentSearch[] {
  let text = memory;
  try {
    text = storage()?.getItem(ownedKey(RECENT_STORAGE_KEY)) ?? memory;
  } catch {
    // 읽을 수 없으면 메모리 값을 쓴다.
  }
  if (text === null || text.length > MAX_RECENT * (MAX_STATE_LENGTH + 512)) return [];
  let parsed: unknown;
  try {
    parsed = JSON.parse(text);
  } catch {
    return [];
  }
  if (!Array.isArray(parsed)) return [];
  const out: RecentSearch[] = [];
  for (const item of parsed.slice(0, MAX_RECENT)) {
    if (typeof item !== 'object' || item === null) continue;
    const { at, label, state } = item as Record<string, unknown>;
    if (typeof at !== 'number' || !Number.isFinite(at) || typeof label !== 'string' || typeof state !== 'string') continue;
    if (state.length > MAX_STATE_LENGTH || label.length > 8192 + 64) continue;
    out.push({ at, label, state });
  }
  return out;
}

/** 실행한 검색을 맨 앞에 넣는다. 같은 상태는 하나만 남긴다. */
export function rememberSearch(state: SearchState, now: number = Date.now()): RecentSearch[] {
  const serialized = serializeState(state);
  if (serialized.length > MAX_STATE_LENGTH) return readRecent();
  const next = [{ at: now, label: recentLabel(state), state: serialized }, ...readRecent().filter((item) => item.state !== serialized)].slice(
    0,
    MAX_RECENT,
  );
  const text = JSON.stringify(next);
  memory = text;
  try {
    storage()?.setItem(ownedKey(RECENT_STORAGE_KEY), text);
  } catch {
    // 저장소가 가득 찼거나 막혔다. 이번 페이지 안에서는 메모리 값으로 이어 간다.
  }
  return next;
}

export function clearRecent(): void {
  memory = null;
  try {
    storage()?.removeItem(ownedKey(RECENT_STORAGE_KEY));
  } catch {
    // 지울 수 없으면 다음 저장 때 덮어쓴다.
  }
}

/** 상태 글(`serializeState`가 만든 질의 문자열) → 검색 상태. 못 읽으면 `null`. */
export function restoreState(serialized: string): SearchState | null {
  return parseState(serialized);
}
