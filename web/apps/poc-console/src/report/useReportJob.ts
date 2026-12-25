/**
 * 보고서 작업 하나를 시작하고 끝날 때까지 지켜본다(작업 → 진행 → 결과, RP-R3·R6).
 *
 * - `start(action)`: `action`이 `202 ReportRunAccepted`를 주면 `GET /api/v1/jobs/{job_id}`를 1초마다 읽어 진행률을 보이고, 작업이 끝나면
 *   그 실행(`GET /api/v1/reports/runs/{id}`)을 한 번 읽어 결과로 둔다. 같은 단추를 두 번 눌러도 도는 동안은 다시 시작하지 않는다.
 * - 주기 조회는 `X-Background: 1`을 붙인다 — 사람이 누른 요청이 아니라 세션 유휴 시계를 늘리지 않는다(access.yaml "세션").
 * - 상한: 6분(작업 하나의 강제 상한 5분 — RP-N1 — 보다 조금 길게). 넘으면 "이력에서 확인" 오류로 멈춘다(조용히 계속 돌지 않게).
 * - 정리: 화면을 떠나면 타이머와 요청을 끊는다.
 */
import { useCallback, useEffect, useRef, useState } from 'react';
import { BACKGROUND_HEADERS, getJob, getReportRun, type Job, type ReportRun, type ReportRunAccepted } from '@web/api-client';

const POLL_MS = 1_000;
const GIVE_UP_MS = 6 * 60_000;

export type ReportJobState =
  | { readonly phase: 'idle' }
  | { readonly phase: 'running'; readonly run: ReportRun; readonly job: Job | null }
  | { readonly phase: 'done'; readonly run: ReportRun }
  | { readonly phase: 'error'; readonly error: unknown; readonly run: ReportRun | null };

export interface ReportJob {
  readonly state: ReportJobState;
  readonly start: (action: (signal: AbortSignal) => Promise<ReportRunAccepted>) => void;
  readonly reset: () => void;
}

function finished(job: Job): boolean {
  return job.state !== 'pending' && job.state !== 'running';
}

export function useReportJob(onDone?: (run: ReportRun) => void): ReportJob {
  const [state, setState] = useState<ReportJobState>({ phase: 'idle' });
  const controller = useRef<AbortController | null>(null);
  const timer = useRef<ReturnType<typeof setTimeout> | null>(null);
  const done = useRef(onDone);
  done.current = onDone;

  const stop = useCallback((): void => {
    controller.current?.abort();
    controller.current = null;
    if (timer.current !== null) clearTimeout(timer.current);
    timer.current = null;
  }, []);

  useEffect(() => stop, [stop]);

  const start = useCallback(
    (action: (signal: AbortSignal) => Promise<ReportRunAccepted>): void => {
      if (controller.current !== null) return;
      const abort = new AbortController();
      controller.current = abort;
      const startedMs = Date.now();
      const fail = (error: unknown, run: ReportRun | null): void => {
        if (abort.signal.aborted) return;
        controller.current = null;
        setState({ phase: 'error', error, run });
      };
      action(abort.signal).then(
        (accepted) => {
          if (abort.signal.aborted) return;
          setState({ phase: 'running', run: accepted.run, job: null });
          const poll = (): void => {
            getJob(accepted.job_id, { signal: abort.signal, headers: BACKGROUND_HEADERS }).then(
              (job) => {
                if (abort.signal.aborted) return;
                if (!finished(job)) {
                  if (Date.now() - startedMs > GIVE_UP_MS) {
                    fail(new Error('작업이 6분 넘게 끝나지 않는다 — Report › 이력에서 상태를 본다'), accepted.run);
                    return;
                  }
                  setState({ phase: 'running', run: accepted.run, job });
                  timer.current = setTimeout(poll, POLL_MS);
                  return;
                }
                getReportRun(accepted.run.id, { signal: abort.signal }).then(
                  (run) => {
                    if (abort.signal.aborted) return;
                    controller.current = null;
                    setState({ phase: 'done', run });
                    done.current?.(run);
                  },
                  (error: unknown) => fail(error, accepted.run),
                );
              },
              (error: unknown) => fail(error, accepted.run),
            );
          };
          timer.current = setTimeout(poll, POLL_MS / 2);
        },
        (error: unknown) => fail(error, null),
      );
    },
    [],
  );

  const reset = useCallback((): void => {
    stop();
    setState({ phase: 'idle' });
  }, [stop]);

  return { state, start, reset };
}

/** 진행 글자: "만드는 중 3/9", 아직 모르면 "기다리는 중". */
export function progressText(state: ReportJobState): string | null {
  if (state.phase !== 'running') return null;
  const progress = state.job?.progress;
  if (state.job === null || state.job.state === 'pending') return '기다리는 중';
  return progress == null || progress.total == null ? '만드는 중' : `만드는 중 ${progress.done}/${progress.total}`;
}
