/**
 * 미등록 원본 스트림 구독 훅 (`GET /api/v1/ingest/unmatched/stream`).
 *
 * 계약:
 * - 원본은 **브라우저 버퍼에만** 쌓는다(후보당 200건). server는 저장하지 않으므로 화면을 떠나면 사라진다.
 * - `paused`면 받은 묶음을 버퍼에 넣지 않는다(읽는 중에 표가 밀리지 않게). 카운터는 server가 계속 센다.
 * - 부작용: `EventSource` 하나. **정리 함수에서 반드시 닫는다.**
 */
import { useEffect, useRef, useState } from 'react';
import { subscribeUnmatched, type StreamState } from '@web/api-client';
import { addToBuffer, type StreamBuffer } from './model.ts';

export interface UnmatchedStream {
  readonly buffer: StreamBuffer;
  readonly state: Exclude<StreamState, 'stalled'>;
  /** 이 화면이 연 뒤 송출 상한 때문에 건너뛴 원본 수(합계). */
  readonly suppressed: number;
}

/** `enabled`가 거짓이면 구독하지 않는다(로그 유형 화면: 식별되는 로그는 미등록으로 오지 않는다). */
export function useUnmatchedStream(candidateId: string | undefined, paused: boolean, enabled = true): UnmatchedStream {
  const [buffer, setBuffer] = useState<StreamBuffer>(() => new Map());
  const [state, setState] = useState<UnmatchedStream['state']>('connecting');
  const [suppressed, setSuppressed] = useState(0);
  const pausedRef = useRef(paused);
  useEffect(() => {
    pausedRef.current = paused;
  }, [paused]);

  useEffect(() => {
    if (!enabled) return undefined;
    const subscription = subscribeUnmatched(
      {
        onBatch: (batch) => {
          setSuppressed((total) => total + batch.suppressed);
          if (pausedRef.current) return;
          setBuffer((current) => addToBuffer(current, batch.events));
        },
        onState: setState,
      },
      { candidateId },
    );
    return () => subscription.close();
  }, [candidateId, enabled]);

  return { buffer, state, suppressed };
}
