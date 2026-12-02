/**
 * 파이프라인 지표 구독 훅.
 *
 * 계약:
 * - 반환하는 `snapshot`은 **`live`일 때만 값이 있다.** 스트림이 끊기면 `null`이 된다 —
 *   마지막 값을 계속 그리지 않기 위해서다 (ops-metrics.yaml 스트림 §끊김).
 * - `history`는 클라이언트가 누적한 "최근 5분"이다. **새로고침하면 사라진다**
 *   (미결정 O2: 서버 측 이력 조회가 없다).
 * - `instance`를 주면 추이는 **그 instance의 행으로만** 쌓는다(S4: ingest-go·ingest-java를 합산하지 않는다).
 *   instance가 바뀌면 추이를 비운다 — 두 프로세스의 값을 한 선에 잇지 않기 위해서다. `snapshot`은 거르지 않는다.
 * - 부작용: `EventSource` 하나를 연다. **정리 함수에서 반드시 닫는다** — 안 닫으면 화면을
 *   옮길 때마다 연결이 쌓인다 (docs/coding-rules.md §3: SSE 정리).
 */
import { useEffect, useMemo, useRef, useState } from 'react';
import {
  HISTORY_WINDOW_SECONDS,
  appendGap,
  appendPoint,
  emptyHistory,
  focusInstance,
  getPipelineSnapshot,
  isKnown,
  subscribePipeline,
  type History,
  type PipelineSnapshot,
  type ProcessResources,
  type StreamState,
} from '@web/api-client';

/** 추이 차트에 쌓을 계열. 이름이 곧 차트의 계열 키다. */
export const HISTORY_SERIES = {
  recvEps: 'recv.eps',
  parseEps: 'parse.eps',
  journalEps: 'journal_append.eps',
  storeEps: 'store_insert.eps',
  journalBytesPerSec: 'journal.write_bytes_per_sec',
  storeBytesPerSec: 'store.write_bytes_per_sec',
  storeBatchSize: 'store_insert.batch_size_avg',
  storeLag: 'consumer.store.lag_records',
  archiveLag: 'consumer.archive.lag_records',
  heapUsed: 'server.jvm_heap_used_bytes',
  ingestRss: 'ingest.rss_bytes',
  journalRss: 'journal.rss_bytes',
  storeRss: 'store-clickhouse.rss_bytes',
  gcPauseP99: 'server.jvm_gc_pause_p99_ms',
  journalIops: 'journal.write_iops',
  tmpfsRatio: 'journal.tmpfs_used_ratio',
} as const;

/** 스냅샷에서 추이 한 점을 뽑는다. 모르는 값은 `null`로 남긴다 (0으로 채우지 않는다). */
function toHistoryValues(snapshot: PipelineSnapshot): Record<string, number | null> {
  const stage = (name: string): number | null =>
    snapshot.stages?.find((entry) => entry.stage === name)?.eps ?? null;
  const consumer = (name: string): number | null =>
    snapshot.consumers?.find((entry) => entry.consumer === name)?.lag_records ?? null;
  const resource = (name: string): ProcessResources | undefined =>
    snapshot.resources?.find((entry) => entry.process === name);

  const server = resource('server');
  return {
    [HISTORY_SERIES.recvEps]: stage('recv'),
    [HISTORY_SERIES.parseEps]: stage('parse'),
    [HISTORY_SERIES.journalEps]: stage('journal_append'),
    [HISTORY_SERIES.storeEps]: stage('store_insert'),
    [HISTORY_SERIES.journalBytesPerSec]: snapshot.io?.journal_write_bytes_per_sec ?? null,
    [HISTORY_SERIES.storeBytesPerSec]: snapshot.io?.store_write_bytes_per_sec ?? null,
    [HISTORY_SERIES.storeBatchSize]:
      snapshot.stages?.find((entry) => entry.stage === 'store_insert')?.batch_size_avg ?? null,
    [HISTORY_SERIES.storeLag]: consumer('store'),
    [HISTORY_SERIES.archiveLag]: consumer('archive'),
    [HISTORY_SERIES.heapUsed]: server?.jvm_heap_used_bytes ?? null,
    [HISTORY_SERIES.ingestRss]: resource('ingest')?.rss_bytes ?? null,
    [HISTORY_SERIES.journalRss]: resource('journal')?.rss_bytes ?? null,
    [HISTORY_SERIES.storeRss]: resource('store-clickhouse')?.rss_bytes ?? null,
    [HISTORY_SERIES.gcPauseP99]: server?.jvm_gc_pause_p99_ms ?? null,
    [HISTORY_SERIES.journalIops]: snapshot.io?.journal_write_iops ?? null,
    [HISTORY_SERIES.tmpfsRatio]: snapshot.io?.tmpfs_used_ratio ?? null,
  };
}

export interface PipelineStreamResult {
  /** `live`가 아니면 `null`. 화면은 이것으로 "데이터 없음"을 판단한다. */
  readonly snapshot: PipelineSnapshot | null;
  readonly state: StreamState;
  readonly history: History;
  /** 첫 스냅샷을 받은 시각(ms). 이력이 얼마나 쌓였는지 알려줄 때 쓴다. */
  readonly since: number | null;
  /** 스트림이나 첫 스냅샷 요청에서 난 오류. 삼키지 않고 화면에 올린다. */
  readonly error: unknown;
}

export function usePipelineStream(
  instance: string | null = null,
  windowSeconds = HISTORY_WINDOW_SECONDS,
): PipelineStreamResult {
  const [snapshot, setSnapshot] = useState<PipelineSnapshot | null>(null);
  const [state, setState] = useState<StreamState>('connecting');
  const [history, setHistory] = useState<History>(() => emptyHistory(windowSeconds));
  const [error, setError] = useState<unknown>(null);
  const since = useRef<number | null>(null);
  // 구독을 다시 열지 않고 최신 instance를 읽는다. 바뀌면 추이를 새로 시작한다.
  const instanceRef = useRef(instance);
  useEffect(() => {
    if (instanceRef.current === instance) return;
    instanceRef.current = instance;
    setHistory(emptyHistory(windowSeconds));
  }, [instance, windowSeconds]);

  useEffect(() => {
    const controller = new AbortController();
    let closed = false;

    // 화면을 처음 열 때는 스냅샷 하나를 먼저 받는다 (ops-metrics.yaml getPipelineSnapshot).
    // 이후는 스트림이 이어받는다.
    getPipelineSnapshot({ signal: controller.signal })
      .then((first) => {
        if (closed) return;
        setSnapshot(first);
        since.current ??= Date.now();
      })
      .catch((cause: unknown) => {
        if (closed || controller.signal.aborted) return;
        // 스트림이 살아 있으면 곧 덮인다. 그래도 오류를 감추지 않는다.
        setError(cause);
      });

    const subscription = subscribePipeline(
      {
        onSnapshot: (next) => {
          setError(null);
          setSnapshot(next);
          since.current ??= Date.now();
          const t = Date.parse(next.collected_at) / 1000;
          if (!Number.isFinite(t)) return;
          setHistory((current) => appendPoint(current, {
            t,
            values: toHistoryValues(focusInstance(next, instanceRef.current)),
          }));
        },
        onState: (next) => {
          setState(next);
          if (next === 'live') return;
          // 끊긴 동안은 값을 버린다. 추이에도 구멍을 남겨 선이 이어지지 않게 한다.
          setSnapshot(null);
          setHistory((current) => appendGap(current, Date.now() / 1000));
        },
        onError: (cause) => setError(cause),
      },
      { stallAfterMs: 3000 },
    );

    // SSE와 첫 요청을 모두 정리한다. 이 정리가 없으면 화면을 옮길 때마다 연결이 남는다.
    return () => {
      closed = true;
      controller.abort();
      subscription.close();
    };
  }, []);

  // `stalled`·`disconnected`에서는 스냅샷을 내린다. `connecting`에는 방금 받은 첫 스냅샷이
  // 있을 수 있고, 그것은 유효한 값이다.
  const liveSnapshot = state === 'stalled' || state === 'disconnected' ? null : snapshot;

  return useMemo(
    () => ({
      snapshot: liveSnapshot,
      state,
      history,
      since: since.current,
      error: isKnown(error) ? error : null,
    }),
    [liveSnapshot, state, history, error],
  );
}
