/**
 * 전역 바 알림 벨의 목록(J6). 모니터링의 이상 신호(signals.ts)를 그대로 쓴다 — 새 API를 만들지 않는다.
 *
 * 어느 화면에서든 벨이 살아 있어야 해서 앱 수준에서 파이프라인 스트림을 하나 구독한다. 모니터링·수신 화면은
 * 자기 스트림을 따로 연다(추이·instance 선택이 화면마다 다르다). 한 스트림을 나눠 쓰는 것은 J6 남은 문제.
 *
 * - 첫 스냅샷 전(`connecting`)은 "확인 중"이다. 끊김 신호를 바로 띄우면 화면을 열 때마다 벨이 한 번 울린다.
 * - 부작용: `EventSource` 하나. 정리 함수에서 닫는다(docs/coding-rules.md §3: SSE 정리).
 */
import { useEffect, useMemo, useState } from 'react';
import { subscribePipeline, type PipelineSnapshot, type StreamState } from '@web/api-client';
import { collectSignals, type Signal } from './signals.ts';

export interface Alerts {
  readonly items: readonly Signal[];
  /** 아직 판단할 데이터가 없다. */
  readonly pending: boolean;
}

export function useAlerts(): Alerts {
  const [snapshot, setSnapshot] = useState<PipelineSnapshot | null>(null);
  const [state, setState] = useState<StreamState>('connecting');

  useEffect(() => {
    const subscription = subscribePipeline({
      onSnapshot: setSnapshot,
      onState: (next) => {
        setState(next);
        // 끊긴 동안의 값으로 판단하지 않는다(usePipelineStream과 같은 규칙).
        if (next !== 'live') setSnapshot(null);
      },
    });
    return () => subscription.close();
  }, []);

  return useMemo(() => {
    if (state === 'connecting') return { items: [], pending: true };
    return { items: collectSignals(snapshot, state), pending: false };
  }, [snapshot, state]);
}
