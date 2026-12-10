/**
 * 위험 점수(J15, spec/content/README.md §4.23, RK1·RK2) — 순수 계산. 기계 학습이 아니다: 정해진 사실에 상수에 적힌 점수를 더한다.
 *
 * server가 점수 모델(constants.json `scores`)을 풀어 `score.factors[]`마다 `label`·`tiers` 또는 `per`·`max_points`·`min`, `score.max`를
 * 준다(content.yaml `Widget.viz`). 화면은 상수 파일을 모른다.
 */
import type { VizScore } from '@web/api-client';
import type { ResultRow } from '../model.ts';
import { keyOf, matchesAll, type RangeMs } from './rows.ts';

/** server가 푼 항목(모델 값이 더해진 것). */
export interface ExpandedFactor {
  readonly factor: string;
  readonly column?: string;
  readonly max?: readonly string[];
  readonly ratio?: readonly string[];
  readonly label?: string;
  readonly tiers?: readonly { readonly gte: number; readonly points: number }[];
  readonly per?: number;
  readonly max_points?: number;
  readonly min?: number;
}

export type ExpandedScore = Omit<VizScore, 'factors'> & { readonly factors: readonly ExpandedFactor[]; readonly max?: number };

export interface ScoreReason {
  readonly factor: string;
  readonly label: string;
  readonly value: number;
  readonly points: number;
}

/** 항목 점수: tiers = 값 ≥ gte인 구간 중 가장 높은 points, per = min(값 × per, max_points)(값 < min(기본 1)이면 0). 값 null = 0. */
export function factorPoints(factor: ExpandedFactor, value: number | null): number {
  if (value === null || !Number.isFinite(value)) return 0;
  if (factor.tiers !== undefined) {
    let best = 0;
    for (const tier of factor.tiers) if (value >= tier.gte) best = Math.max(best, tier.points);
    return best;
  }
  if (factor.per !== undefined) {
    if (value < (factor.min ?? 1)) return 0;
    return Math.min(value * factor.per, factor.max_points ?? Number.POSITIVE_INFINITY);
  }
  return 0;
}

/** 0.5 올림 반올림(§4.23 "반올림은 0.5 올림"). */
function roundHalfUp(value: number): number {
  return Math.floor(value + 0.5);
}

/**
 * 원천 행(`main`) + 보조 질의 결과 → 점수 행. 점수 ≥ min_score(기본 1)인 키를 점수 큰 순(같으면 원천 순서) top개.
 * 행 = 원천 행 + 이은 칸 + `name`(점수) + `reasons`(ScoreReason[]).
 * S14: 입력 행의 키는 점수 칸의 `key` 칸(기본 `score.key`)에서 읽는다 — 원천 `entities`의 `entity_ip`를 `src_ip` 키에 잇는다.
 * `where`의 `within_range`는 `range`(화면 기간)로 읽는다. 기간이 없으면 그 조건은 거짓.
 */
export function computeScores(
  score: ExpandedScore,
  main: readonly ResultRow[],
  inputs: ReadonlyMap<string, readonly ResultRow[]>,
  range?: RangeMs,
): ResultRow[] {
  const candidates: { key: string; row: ResultRow; order: number }[] = [];
  const seen = new Set<string>();
  main.forEach((row, order) => {
    const key = keyOf(row[score.key]);
    if (key === null || seen.has(key)) return;
    seen.add(key);
    candidates.push({ key, row, order });
  });
  // (입력, 키 칸)마다 키 → 행들(한 번 묶어 둔다).
  const index = new Map<string, Map<string, ResultRow[]>>();
  const rowsOf = (input: string, keyColumn: string): Map<string, ResultRow[]> => {
    const id = `${input}\u0000${keyColumn}`;
    let byKey = index.get(id);
    if (byKey === undefined) {
      byKey = new Map();
      for (const row of input === 'main' ? main : (inputs.get(input) ?? [])) {
        const key = keyOf(row[keyColumn]);
        if (key === null) continue;
        const list = byKey.get(key);
        if (list === undefined) byKey.set(key, [row]);
        else list.push(row);
      }
      index.set(id, byKey);
    }
    return byKey;
  };
  const scored = candidates.map(({ key, row, order }) => {
    const joined: Record<string, number | null> = {};
    for (const column of score.columns) {
      const matching = (rowsOf(column.input ?? 'main', column.key ?? score.key).get(key) ?? []).filter((candidate) =>
        matchesAll(candidate, column.where, range),
      );
      const values = matching.map((candidate) => candidate[column.column]).filter((value): value is number => typeof value === 'number' && Number.isFinite(value));
      joined[column.name] = (column.agg ?? 'sum') === 'max' ? (values.length === 0 ? null : Math.max(...values)) : values.reduce((sum, value) => sum + value, 0);
    }
    const reasons: (ScoreReason & { readonly at: number })[] = [];
    let total = 0;
    score.factors.forEach((factor, at) => {
      let value: number | null = null;
      if (factor.column !== undefined) value = joined[factor.column] ?? null;
      else if (factor.max !== undefined) {
        const values = factor.max.map((name) => joined[name]).filter((candidate): candidate is number => typeof candidate === 'number');
        value = values.length === 0 ? null : Math.max(...values);
      } else if (factor.ratio !== undefined) {
        const numerator = joined[factor.ratio[0] ?? ''] ?? null;
        const denominator = joined[factor.ratio[1] ?? ''] ?? null;
        value = numerator === null || denominator === null || denominator === 0 ? null : numerator / denominator;
      }
      const points = factorPoints(factor, value);
      total += points;
      if (points > 0 && value !== null) reasons.push({ factor: factor.factor, label: factor.label ?? factor.factor, value, points, at });
    });
    reasons.sort((a, b) => b.points - a.points || a.at - b.at);
    const value = roundHalfUp(Math.min(total, score.max ?? 100));
    return {
      order,
      value,
      row: { ...row, ...joined, [score.name]: value, [score.reasons]: reasons.map(({ at: _at, ...reason }) => (void _at, reason)) } as ResultRow,
    };
  });
  return scored
    .filter((entry) => entry.value >= (score.min_score ?? 1))
    .sort((a, b) => b.value - a.value || a.order - b.order)
    .slice(0, score.top ?? 10)
    .map((entry) => entry.row);
}

/** 이유 칩 글자: "고위험 탐지 3 +30". 비율 값은 %로. */
export function reasonText(reason: ScoreReason): string {
  const value = Number.isInteger(reason.value) ? String(reason.value) : reason.value < 1 ? `${Math.round(reason.value * 100)}%` : reason.value.toFixed(1);
  return `${reason.label} ${value} +${reason.points}`;
}

export function isReasonList(value: unknown): value is readonly ScoreReason[] {
  return Array.isArray(value) && value.every((entry) => typeof entry === 'object' && entry !== null && 'points' in entry && 'label' in entry);
}
