/**
 * 벽걸이 모드(운영 모니터용 전체 화면, docs/ui/monitoring-analysis.md §2.3).
 *
 * 켜면 `<html data-wall>`을 찍어 shell이 좌측 메뉴를 숨기고 전역 바를 상태만 남게 줄이며 글자를 키운다(J6).
 * 토글은 전역 바에 있어 어느 화면에서든 켤 수 있다. 브라우저 전체 화면은
 * 되면 쓰고, 막혀 있으면(권한·iframe) 레이아웃만 바꾼다 — 전체 화면 실패가 모드 자체를 막지 않게.
 * Esc로 브라우저 전체 화면을 빠져나오면 모드도 끈다.
 *
 * 부작용: `fullscreenchange` 구독 하나. 정리 함수에서 푼다.
 */
import { useCallback, useEffect, useState } from 'react';

function apply(on: boolean): void {
  const root = document.documentElement;
  if (on) root.dataset['wall'] = 'on';
  else delete root.dataset['wall'];
}

export interface WallMode {
  readonly on: boolean;
  readonly toggle: () => void;
}

export function useWallMode(): WallMode {
  const [on, setOn] = useState(() => document.documentElement.dataset['wall'] === 'on');

  useEffect(() => {
    apply(on);
  }, [on]);

  useEffect(() => {
    const onChange = (): void => {
      // 전체 화면에서 빠져나왔으면(Esc) 모드도 끈다. 들어간 것은 toggle이 이미 반영했다.
      if (document.fullscreenElement == null) setOn(false);
    };
    document.addEventListener('fullscreenchange', onChange);
    return () => {
      document.removeEventListener('fullscreenchange', onChange);
      // 화면을 떠나면 모드를 남기지 않는다. 다른 화면은 벽걸이 레이아웃을 전제하지 않는다.
      apply(false);
    };
  }, []);

  const toggle = useCallback(() => {
    setOn((current) => {
      const next = !current;
      const root = document.documentElement;
      if (next && root.requestFullscreen !== undefined && document.fullscreenElement == null) {
        // 막혀 있어도 괜찮다(위 설명). 거절을 삼키는 것이 아니라 레이아웃 모드로 대신한다.
        root.requestFullscreen().catch(() => undefined);
      } else if (!next && document.fullscreenElement != null) {
        document.exitFullscreen().catch(() => undefined);
      }
      return next;
    });
  }, []);

  return { on, toggle };
}
