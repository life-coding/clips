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

/** 검색기 새로 고침이 이만큼(초) 넘게 멈추면 경고. 주기는 1초라 몇 초 늦는 것은 무거운 부하에서 흔하다. */
export const REFRESH_AGE_WARN_SECONDS = 10;
/** 이만큼(초) 넘게 멈추면 store-lucene이 스스로 조회를 "쓸 수 없음"으로 내린다(G23 기본 한도 1분). */
export const REFRESH_AGE_CRITICAL_SECONDS = 60;

export interface RefreshHealth {
  /** 마지막 성공 뒤 지난 시간. 모르면 null(ClickHouse처럼 새로 고침이 없는 저장소). */
  readonly value: string | null;
  readonly hint: string;
  readonly tone?: 'warning' | 'critical';
  readonly toneLabel?: string;
}

/**
 * 근실시간 저장소(Lucene) 검색기 새로 고침 상태(S18). 새로 고침이 멈추면 새 문서가 검색에 보이지 않는다 — 검색 가능 지연
 * 분위수보다 먼저 드러난다(I4: 35~40분 멈춘 동안 분위수는 작았다). 실패가 한 번이라도 있었으면 경고로 알린다.
 */
export function refreshHealth(snapshot: PipelineSnapshot | null): RefreshHealth {
  const age = snapshot?.io?.store_last_refresh_age_seconds;
  const failures = snapshot?.io?.store_refresh_failures_total;
  const failureText = failures === undefined || failures === null ? '실패 수 모름' : `실패 누적 ${failures}회`;
  const hint = `마지막으로 검색기를 새로 고친 뒤 지난 시간 · ${failureText}. 1초 주기 — 계속 늘면 새 로그가 검색에 보이지 않는다`;
  if (age === undefined || age === null) {
    return { value: null, hint };
  }
  const value = age < 10 ? `${age.toFixed(1)}초 전` : `${Math.round(age)}초 전`;
  if (age > REFRESH_AGE_CRITICAL_SECONDS) {
    return { value, hint, tone: 'critical', toneLabel: '검색 멈춤' };
  }
  if (age > REFRESH_AGE_WARN_SECONDS || (failures ?? 0) > 0) {
    return { value, hint, tone: 'warning', toneLabel: (failures ?? 0) > 0 ? `실패 ${failures}회` : '늦음' };
  }
  return { value, hint };
}
