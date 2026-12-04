/**
 * 앱 수준 실시간 구독 하나(J7). 전역 바의 알림 벨과 텔레메트리 줄이 같은 스트림을 나눠 쓴다.
 *
 * v1은 벨용 스트림(useAlerts)을 따로 열었다(J6 남은 문제 1). v2는 v1의 `usePipelineStream`을 앱에서 한 번 열어
 * 이상 신호(`collectSignals`)와 추이를 둘 다 뽑는다. 모니터링·수신 화면은 v1처럼 자기 스트림을 연다.
 *
 * - 스트림이 붙기 전(`connecting`)은 "확인 중"이다. 0건 = 정상으로 보이지 않게(J6 규칙).
 * - 부작용: `usePipelineStream`의 `EventSource` 하나. 그 훅이 정리한다.
 */
import { useMemo } from 'react';
import type { History, PipelineSnapshot, StreamState } from '@web/api-client';
import { collectSignals, usePipelineStream, type Signal } from '../v1.ts';

export interface Live {
  readonly snapshot: PipelineSnapshot | null;
  readonly state: StreamState;
  readonly history: History;
  readonly signals: readonly Signal[];
  /** 아직 판단할 데이터가 없다. */
  readonly pending: boolean;
}

export function useLive(): Live {
  const { snapshot, state, history } = usePipelineStream(null);
  return useMemo(() => {
    // v1 useAlerts와 같은 규칙: 스트림이 붙기 전에는 첫 스냅샷이 있어도 판단하지 않는다.
    const pending = state === 'connecting';
    return {
      snapshot,
      state,
      history,
      pending,
      signals: pending ? [] : collectSignals(snapshot, state),
    };
  }, [snapshot, state, history]);
}
