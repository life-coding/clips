/**
 * 시계열 십자선 맞추기(J23, 짝 문서 §3 "같은 화면의 시계열은 같은 시각을 가리킨다").
 *
 * 한 그림에 마우스를 올리면 같은 공급자 아래의 다른 시계열이 **같은 시각**에 옅은 세로선을 긋는다 — 위아래로 쌓인 카드에서
 * "차단이 튄 그 시각에 탐지도 튀었나"를 눈으로 맞춘다. 공급자가 없으면 아무것도 하지 않는다(그림 하나만 쓰는 곳).
 * 알리는 것은 시각(ms)과 알린 그림의 ID뿐이다 — 버킷 폭이 다른 그림은 그 시각이 든 자기 버킷에 긋는다.
 */
import { createContext, useCallback, useContext, useMemo, useState, type ReactNode } from 'react';

export interface CrosshairState {
  readonly timeMs: number | null;
  /** 알린 그림(자기 자신의 알림에는 메아리 선을 긋지 않는다). */
  readonly source: string | null;
}

export interface CrosshairApi {
  readonly state: CrosshairState;
  /** 그림 `source`가 시각 `timeMs`를 가리킨다. 같은 값이면 다시 그리지 않는다. */
  readonly point: (timeMs: number, source: string) => void;
  /** 그림 `source`가 떠났다 — 그 그림이 알린 것일 때만 지운다. */
  readonly leave: (source: string) => void;
}

const CrosshairContext = createContext<CrosshairApi | null>(null);

const EMPTY: CrosshairState = { timeMs: null, source: null };

export function CrosshairProvider({ children }: { readonly children: ReactNode }) {
  const [state, setState] = useState<CrosshairState>(EMPTY);
  const point = useCallback((timeMs: number, source: string) => {
    setState((current) => (current.timeMs === timeMs && current.source === source ? current : { timeMs, source }));
  }, []);
  const leave = useCallback((source: string) => {
    setState((current) => (current.source === source ? EMPTY : current));
  }, []);
  const api = useMemo(() => ({ state, point, leave }), [state, point, leave]);
  return <CrosshairContext.Provider value={api}>{children}</CrosshairContext.Provider>;
}

/** 공급자 밖이면 `null`. */
export function useCrosshair(): CrosshairApi | null {
  return useContext(CrosshairContext);
}

/** 시각이 든 버킷(시작 ≤ t < 시작 + 폭). 없으면 -1. */
export function bucketOf(bucketsMs: readonly number[], spanMs: number, timeMs: number): number {
  let low = 0;
  let high = bucketsMs.length - 1;
  while (low <= high) {
    const mid = (low + high) >> 1;
    const start = bucketsMs[mid] ?? 0;
    if (timeMs < start) high = mid - 1;
    else if (timeMs >= start + spanMs) low = mid + 1;
    else return mid;
  }
  return -1;
}
