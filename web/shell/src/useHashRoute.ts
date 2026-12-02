/**
 * 해시 라우팅.
 *
 * 라우터 라이브러리를 넣지 않았다. 화면이 네 개이고 중첩 경로·로더가 없어서 의존성을 하나
 * 더 들일 이유가 없다. 단계 2에서 shell이 커지면 그때 고른다 (J1 "범위 밖": 완성도).
 *
 * 해시를 쓰는 이유: PoC 콘솔은 정적 파일로도 열릴 수 있어야 한다. 서버 rewrite 설정이 없어도
 * 새로고침이 깨지지 않는다.
 */
import { useEffect, useState } from 'react';
import { DEFAULT_PATH, isKnownPath } from './nav.ts';

/**
 * 해시에서 경로만 꺼낸다. `?` 뒤는 화면이 쓰는 상태다(검색 화면의 URL 상태, J2) — 경로 판별에 섞지 않는다.
 */
export function hashPath(hash: string): string {
  const raw = hash.replace(/^#/, '');
  const at = raw.indexOf('?');
  return at < 0 ? raw : raw.slice(0, at);
}

function currentPath(): string {
  const raw = hashPath(globalThis.location?.hash ?? '');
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
    const onChange = (): void => setPath(currentPath());
    window.addEventListener('hashchange', onChange);
    // 첫 진입에 해시가 없으면 기본 경로를 찍어준다.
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
