/**
 * 해시 라우팅.
 *
 * 라우터 라이브러리를 넣지 않았다. 화면이 열 개 남짓이고 중첩 경로·로더가 없어서 의존성을 하나
 * 더 들일 이유가 없다. 단계 2에서 shell이 커지면 그때 고른다 (J1 "범위 밖": 완성도).
 *
 * 해시를 쓰는 이유: PoC 콘솔은 정적 파일로도 열릴 수 있어야 한다. 서버 rewrite 설정이 없어도
 * 새로고침이 깨지지 않는다.
 */
import { useEffect, useState } from 'react';
import { DEFAULT_PATH, contentBoardId, isKnownPath, legacyBoardRedirect, legacyRedirect } from './nav.ts';

/**
 * 해시에서 경로만 꺼낸다. `?` 뒤는 화면이 쓰는 상태다(검색 화면의 URL 상태, J2) — 경로 판별에 섞지 않는다.
 */
export function hashPath(hash: string): string {
  const raw = hash.replace(/^#/, '');
  const at = raw.indexOf('?');
  return at < 0 ? raw : raw.slice(0, at);
}

/**
 * 옛 경로(J10 이전)의 해시를 새 경로의 해시로 바꾼다. `?` 뒤(화면 상태)는 그대로 옮긴다. 옛 경로가 아니면 `null`.
 * 예: `#/ingest/onboarding?c=cand-1` → `#/system/ingestion/log-types?c=cand-1`.
 */
export function redirectHash(hash: string): string | null {
  const path = hashPath(hash);
  const boardId = contentBoardId(path);
  if (boardId !== null) {
    const raw = hash.replace(/^#/, '');
    const at = raw.indexOf('?');
    const moved = legacyBoardRedirect(boardId, at < 0 ? '' : raw.slice(at + 1));
    return moved === null ? null : `#${moved}`;
  }
  const next = legacyRedirect(path);
  if (next === null) return null;
  const raw = hash.replace(/^#/, '');
  return `#${next}${raw.slice(path.length)}`;
}

/** 지금 해시가 옛 경로면 새 경로로 바꾼다. 뒤로 가기에 옛 주소가 남아 다시 돌려지는 고리가 없게 `replace`를 쓴다. */
function applyRedirect(): void {
  const next = redirectHash(globalThis.location?.hash ?? '');
  if (next !== null) globalThis.location.replace(next);
}

function currentPath(): string {
  const hash = globalThis.location?.hash ?? '';
  // 리다이렉트가 끝나기 전 첫 그림에서도 새 화면을 그린다(옛 경로 → 기본 화면으로 잠깐 튀지 않게).
  const raw = hashPath(redirectHash(hash) ?? hash);
  return isKnownPath(raw) ? raw : DEFAULT_PATH;
}

export interface HashRoute {
  readonly path: string;
  readonly navigate: (next: string) => void;
}

/**
 * 지금 경로와 이동 함수.
 *
 * 구독한 `hashchange`는 정리 함수에서 반드시 해제한다.
 */
export function useHashRoute(): HashRoute {
  const [path, setPath] = useState(currentPath);

  useEffect(() => {
    const onChange = (): void => {
      applyRedirect();
      setPath(currentPath());
    };
    window.addEventListener('hashchange', onChange);
    applyRedirect();
    // 첫 진입에 해시가 없으면(또는 모르는 경로면) 기본 경로를 찍어준다.
    if (!isKnownPath(hashPath(globalThis.location.hash))) {
      globalThis.location.hash = DEFAULT_PATH;
    }
    return () => window.removeEventListener('hashchange', onChange);
  }, []);

  return {
    path,
    navigate: (next) => {
      globalThis.location.hash = next;
    },
  };
}
