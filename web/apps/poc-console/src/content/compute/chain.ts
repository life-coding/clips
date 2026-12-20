/**
 * 단계 잇기(J15, spec/content/README.md §4.24, CO1·CO2) — 순수 계산. 단계마다 질의 결과의 처음·마지막 시각만으로 **순서 후보**를 본다
 * (사이 사건의 정확한 짝은 찾지 않는다 — 카드 ⓘ에 적는다). 실시간 경보가 아니라 지난 기간을 보는 조사 화면용이다.
 */
import type { ChainViz } from '@web/api-client';
import type { ResultRow } from '../model.ts';
import { keyOf, matchesAll, timeMs } from './rows.ts';

export const DEFAULT_TOLERANCE_S = 60;
export const DEFAULT_CHAIN_ROWS = 5;
/** 키 상한(`then` 상한과 같다). */
export const MAX_CHAIN_KEYS = 1000;

export interface StageValue {
  readonly id: string;
  readonly label: string;
  readonly count: number;
  readonly firstMs: number | null;
  readonly lastMs: number | null;
  /** 순서 판정에 쓴 시각(처음 또는 마지막). 끊겼거나 없으면 `null`. */
  readonly atMs: number | null;
  /** 처음이 아니라 마지막으로 이었다("이후에도 있음"). */
  readonly later: boolean;
  /** 이 단계까지 이어졌다. */
  readonly linked: boolean;
}

export interface ChainRow {
  /** 키 값(`key`가 없으면 `null`). */
  readonly key: string | null;
  readonly keyValue: unknown;
  readonly stages: readonly StageValue[];
  /** 앞에서부터 이어진 단계 수. */
  readonly linked: number;
  readonly verdict: 'complete' | 'partial' | 'none';
}

interface Aggregate {
  count: number;
  first: number | null;
  last: number | null;
}

function add(target: Aggregate, row: ResultRow, stage: ChainViz['stages'][number]): void {
  const count = row[stage.count];
  target.count += typeof count === 'number' && Number.isFinite(count) ? count : 0;
  const first = timeMs(row[stage.first]);
  const last = timeMs(row[stage.last]);
  if (first !== null) target.first = target.first === null ? first : Math.min(target.first, first);
  if (last !== null) target.last = target.last === null ? last : Math.max(target.last, last);
}

/**
 * 결과 행들(질의 id → 행) → 키마다 판정. 키 여럿이면 이어진 단계 수 큰 순(같으면 t₁ 이른 순) `rows`개.
 * `windowMs`가 없으면 화면 기간(`rangeMs`)을 창으로 쓴다.
 */
export function evaluateChain(viz: ChainViz, results: ReadonlyMap<string, readonly ResultRow[]>, rangeMs: number, windowMs: number | null = null): ChainRow[] {
  const toleranceMs = (viz.tolerance_s ?? DEFAULT_TOLERANCE_S) * 1000;
  const window = windowMs ?? rangeMs;
  const perStage = viz.stages.map((stage) => {
    const rows = (results.get(stage.input ?? 'main') ?? []).filter((row) => matchesAll(row, stage.where));
    const shared = viz.key === undefined || stage.per_key === false;
    const byKey = new Map<string, { value: unknown; agg: Aggregate }>();
    const common: Aggregate = { count: 0, first: null, last: null };
    for (const row of rows) {
      if (shared) {
        add(common, row, stage);
        continue;
      }
      const value = row[viz.key as string];
      const key = keyOf(value);
      if (key === null) continue;
      let entry = byKey.get(key);
      if (entry === undefined) {
        if (byKey.size >= MAX_CHAIN_KEYS) continue;
        entry = { value, agg: { count: 0, first: null, last: null } };
        byKey.set(key, entry);
      }
      add(entry.agg, row, stage);
    }
    return { stage, shared, byKey, common };
  });
  // 키 = 키별 단계에 나온 키의 합집합(키가 없으면 하나).
  const keys = new Map<string, unknown>();
  if (viz.key === undefined || perStage.every((entry) => entry.shared)) keys.set('', null);
  for (const entry of perStage) for (const [key, value] of entry.byKey) if (!keys.has(key)) keys.set(key, value.value);

  const rows: ChainRow[] = [...keys].map(([key, keyValue]) => {
    const stages: StageValue[] = [];
    let previous: number | null = null;
    let start: number | null = null;
    let broken = false;
    let linked = 0;
    perStage.forEach(({ stage, shared, byKey, common }, at) => {
      const agg = shared ? common : (byKey.get(key)?.agg ?? { count: 0, first: null, last: null });
      let atMs: number | null = null;
      let later = false;
      if (!broken && agg.count >= 1 && agg.first !== null) {
        if (at === 0) atMs = agg.first;
        else if (previous !== null && agg.first >= previous - toleranceMs) atMs = agg.first;
        else if (previous !== null && agg.last !== null && agg.last >= previous - toleranceMs) {
          atMs = agg.last;
          later = true;
        }
      }
      if (atMs === null) broken = true;
      else {
        if (start === null) start = atMs;
        previous = atMs;
        linked += 1;
      }
      stages.push({ id: stage.id, label: stage.label, count: agg.count, firstMs: agg.first, lastMs: agg.last, atMs, later, linked: atMs !== null });
    });
    const inWindow = start !== null && previous !== null && previous - start <= window;
    const verdict: ChainRow['verdict'] = linked === viz.stages.length && inWindow ? 'complete' : linked >= 1 ? 'partial' : 'none';
    return { key: key === '' && viz.key === undefined ? null : key, keyValue, stages, linked, verdict };
  });
  return rows
    .sort((a, b) => b.linked - a.linked || (a.stages[0]?.atMs ?? Infinity) - (b.stages[0]?.atMs ?? Infinity))
    .slice(0, viz.rows ?? DEFAULT_CHAIN_ROWS);
}

/** 판정 문구: "성립" · "①→② 이어짐, ③ 없음" · "없음". */
export function verdictText(row: ChainRow): string {
  if (row.verdict === 'complete') return '성립';
  if (row.verdict === 'none') return `① ${row.stages[0]?.label ?? ''} 없음 — 이어지지 않음`;
  const circled = ['①', '②', '③', '④'];
  const linked = row.stages.slice(0, row.linked).map((_stage, at) => circled[at]).join('→');
  const missing = row.stages[row.linked];
  return `${linked} 이어짐, ${circled[row.linked] ?? ''} ${missing !== undefined && missing.count === 0 ? '없음' : '순서 아님'}`;
}

/**
 * 근거 행(J23, README §4.24 "근거로 가기"): 단계 하나가 셈에 넣은 행 — 그 단계 질의의 결과 중 `where`에 맞고,
 * 키별 단계면 키가 같은 행. 처음 시각 순. 화면은 판정 옆에 이 행들을 그대로 보여 "왜 이 단계가 있다고 했나"를 확인시킨다.
 */
export function stageEvidence(viz: ChainViz, stageIndex: number, results: ReadonlyMap<string, readonly ResultRow[]>, key: string | null): ResultRow[] {
  const stage = viz.stages[stageIndex];
  if (stage === undefined) return [];
  const shared = viz.key === undefined || stage.per_key === false;
  return (results.get(stage.input ?? 'main') ?? [])
    .filter((row) => matchesAll(row, stage.where))
    .filter((row) => shared || key === null || keyOf(row[viz.key as string]) === key)
    .sort((a, b) => (timeMs(a[stage.first]) ?? Infinity) - (timeMs(b[stage.first]) ?? Infinity));
}
