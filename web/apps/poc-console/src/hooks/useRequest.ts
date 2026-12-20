/**
 * 요청 하나의 상태를 들고 있는 훅.
 *
 * 계약:
 * - `run`은 던지지 않는다. 실패는 `error`에 담긴다 — 화면이 `ProblemView`로 그대로 보여준다.
 *   **오류를 삼키지 않는다** (docs/coding-rules.md §2-2): `error`를 안 그리는 화면은 없다.
 * - 같은 훅으로 연달아 `run`하면 **마지막 호출만** 반영된다. 앞선 요청은 중단한다.
 * - 부작용: `AbortController` 하나. 언마운트 시 정리한다.
 */
import { useCallback, useEffect, useRef, useState } from 'react';

export interface RequestState<T> {
  readonly data: T | null;
  readonly error: unknown;
  readonly pending: boolean;
}

export interface RequestHandle<A extends unknown[], T> extends RequestState<T> {
  readonly run: (...args: A) => Promise<void>;
  /** 결과와 오류를 비운다. */
  readonly reset: () => void;
}

export function useRequest<A extends unknown[], T>(
  action: (signal: AbortSignal, ...args: A) => Promise<T>,
): RequestHandle<A, T> {
  const [state, setState] = useState<RequestState<T>>({
    data: null,
    error: null,
    pending: false,
  });
  const inFlight = useRef<AbortController | null>(null);
  const mounted = useRef(true);

  useEffect(() => {
    // 마운트될 때마다 다시 세운다. StrictMode(개발 모드)는 마운트 → 정리 → 마운트를 한 번 더 돌리므로,
    // 정리에서 내린 값을 여기서 되돌리지 않으면 그 뒤의 응답을 모두 버리고 `pending`이 영영 풀리지 않는다.
    mounted.current = true;
    return () => {
      mounted.current = false;
      // 떠날 때 진행 중인 요청을 끊는다. 응답이 와도 쓸 곳이 없다.
      inFlight.current?.abort();
    };
  }, []);

  const run = useCallback(
    async (...args: A): Promise<void> => {
      inFlight.current?.abort();
      const controller = new AbortController();
      inFlight.current = controller;
      setState((current) => ({ ...current, pending: true, error: null }));
      try {
        const data = await action(controller.signal, ...args);
        if (controller.signal.aborted || !mounted.current) return;
        setState({ data, error: null, pending: false });
      } catch (cause) {
        if (controller.signal.aborted || !mounted.current) return;
        setState({ data: null, error: cause, pending: false });
      }
    },
    [action],
  );

  const reset = useCallback(() => {
    inFlight.current?.abort();
    setState({ data: null, error: null, pending: false });
  }, []);

  return { ...state, run, reset };
}
