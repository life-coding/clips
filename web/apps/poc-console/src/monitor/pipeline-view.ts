/**
 * System › Ingestion › Status의 순수 계산 (J10): 어느 단계의 상세를 보일지, 유실 합계.
 * 테스트: __tests__/menu-ia.test.tsx.
 */
import { STAGE_ORDER, isCollecting, sameProcess, type PipelineSnapshot, type StageName } from '@web/api-client';
import { LAG_WARN_RECORDS, QUEUE_WARN_RATIO } from '@web/design-system';

/** 해시의 `?stage=`(공유 링크용). 모르는 값은 버린다 — 사용자가 고칠 수 있는 값이다. */
export function readStageParam(hash: string): StageName | null {
  const at = hash.indexOf('?');
  const value = new URLSearchParams(at < 0 ? '' : hash.slice(at + 1)).get('stage');
  return STAGE_ORDER.find((stage) => stage === value) ?? null;
}

/** 지금 해시에 `stage`를 바꿔 넣은 해시. 다른 질의 값은 지킨다. */
export function withStageParam(hash: string, stage: StageName): string {
  const raw = hash.replace(/^#/, '');
  const at = raw.indexOf('?');
  const path = at < 0 ? raw : raw.slice(0, at);
  const params = new URLSearchParams(at < 0 ? '' : raw.slice(at + 1));
  params.set('stage', stage);
  return `#${path}?${params.toString()}`;
}

/**
 * 가장 나쁜 단계. 장애가 나면 사용자가 고르기 전에도 그 단계의 상세를 먼저 보인다(monitoring-analysis.md §2.2 "그 자리에서 분석").
 * 순서: 역압 > 저장 소비자 적체 > 큐 경고선. 모두 정상이거나 값을 모르면 `null`.
 * 임계치는 단계도(PipelineFlow)·이상 신호(signals.ts)와 같은 값이다.
 */
export function worstStage(snapshot: PipelineSnapshot | null): StageName | null {
  if (snapshot === null) return null;
  const collecting = (stage: StageName) => {
    const metrics = snapshot.stages?.find((entry) => entry.stage === stage);
    if (metrics === undefined) return null;
    return isCollecting(snapshot.processes.find((entry) => sameProcess(entry, metrics))?.status) ? metrics : null;
  };
  const blocked = STAGE_ORDER.find((stage) => collecting(stage)?.backpressure === true);
  if (blocked !== undefined) return blocked;
  const lag = snapshot.consumers?.find((consumer) => consumer.consumer === 'store')?.lag_records ?? null;
  if (lag !== null && lag > LAG_WARN_RECORDS && collecting('store_insert') !== null) return 'store_insert';
  return (
    STAGE_ORDER.find((stage) => {
      const metrics = collecting(stage);
      const depth = metrics?.queue_depth ?? null;
      const capacity = metrics?.queue_capacity ?? null;
      return depth !== null && capacity !== null && capacity > 0 && depth / capacity > QUEUE_WARN_RATIO;
    }) ?? null
  );
}

export interface LossTotals {
  /** 리스너의 UDP 커널 drop 합. UDP 리스너가 없거나 모두 모르면 `null`(0과 다르다). */
  readonly udpDropped: number | null;
  /** 단계가 버린 건수(`stages[].dropped_total`) 합. 모두 모르면 `null`. */
  readonly stageDropped: number | null;
}

function sumKnown(values: readonly (number | null | undefined)[]): number | null {
  const known = values.filter((value): value is number => typeof value === 'number' && Number.isFinite(value));
  return known.length === 0 ? null : known.reduce((sum, value) => sum + value, 0);
}

export function lossTotals(snapshot: PipelineSnapshot | null): LossTotals {
  return {
    udpDropped: sumKnown((snapshot?.ingest?.listeners ?? []).map((listener) => listener.udp_dropped_total)),
    stageDropped: sumKnown((snapshot?.stages ?? []).map((stage) => stage.dropped_total)),
  };
}
