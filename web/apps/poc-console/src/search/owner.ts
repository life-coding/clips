/**
 * 검색 기록(최근 검색·검색 탭)의 주인. 기록에는 조사 대상(IP·사용자명)이 들어 있다 — 관제실 공용 PC에서 다음 관리자에게
 * 앞 사람의 기록이 보이지 않게 **사용자마다 다른 저장 열쇠**를 쓰고, 로그아웃하면 그 사용자의 기록을 지운다.
 *
 * - 주인은 문(AuthGate)이 세션을 받을 때 정한다. 주인이 없으면(문 밖에서 화면 하나만 그릴 때·테스트) 사용자 구분 없는 열쇠를 쓴다.
 * - 주인을 처음 정할 때 사용자 구분 없는 옛 열쇠(이 변경 전에 쌓인 기록)는 누구 것인지 모르므로 지운다.
 * - 각 저장 모듈(recent.ts·tabs.ts)은 주인이 바뀌면 메모리 사본(저장소를 못 쓸 때의 자리)을 비워 앞 사용자의 것을 쓰지 않는다.
 */

/** 이 열쇠들을 쓰는 모듈이 주인 바뀜을 듣는다(메모리 사본 비우기). */
type Listener = () => void;

/** 최근 검색(recent.ts)·검색 탭(tabs.ts)의 기본 열쇠. 모듈을 아직 읽지 않았어도 로그아웃 때 지울 수 있게 여기 둔다. */
export const RECENT_BASE_KEY = 'console.search.recent.v1';
export const TABS_BASE_KEY = 'console.search.tabs';
const bases: readonly string[] = [RECENT_BASE_KEY, TABS_BASE_KEY];

let owner: string | null = null;
const listeners = new Set<Listener>();

/** 사용자 id는 server가 준 불투명 글이다. 열쇠에 넣기 전에 모양을 줄인다(저장소 열쇠를 엉뚱하게 만들지 않게). */
function safeId(id: string): string {
  return id.replace(/[^A-Za-z0-9_.@-]/g, '_').slice(0, 128);
}

/** 저장 모듈이 주인 바뀜을 듣는다(메모리 사본을 비운다). */
export function onSearchOwnerChange(listener: Listener): void {
  listeners.add(listener);
}

/** 지금 주인의 저장 열쇠. 주인이 없으면 기본 열쇠 그대로. */
export function ownedKey(base: string): string {
  return owner === null ? base : `${base}:u:${safeId(owner)}`;
}

function storage(): Storage | null {
  try {
    const candidate = globalThis.localStorage;
    return candidate !== undefined && typeof candidate.getItem === 'function' ? candidate : null;
  } catch {
    return null;
  }
}

function remove(key: string): void {
  try {
    storage()?.removeItem(key);
  } catch {
    // 지울 수 없으면 그대로 둔다(사생활 모드 등).
  }
}

/** 세션을 받으면 부른다. 같은 사용자면 아무 일도 없다. */
export function setSearchOwner(userId: string | null): void {
  if (userId === owner) return;
  if (userId !== null) for (const base of bases) remove(base);
  owner = userId;
  for (const listener of listeners) listener();
}

/** 로그아웃: 지금 주인의 검색 기록을 지우고 주인을 비운다. */
export function forgetSearchOwner(): void {
  for (const base of bases) remove(ownedKey(base));
  setSearchOwner(null);
}
