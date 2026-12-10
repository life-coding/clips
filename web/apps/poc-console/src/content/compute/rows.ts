/**
 * 받은 행 조건(J15): `RowConditions`(모두 참) — §4.9 비교(`equals`·`in`, 수는 수로·글자는 그대로) + 수 비교(`gt`·`gte`·`lt`·`lte`).
 * 값이 `null`이거나 칸이 없는 행은 맞지 않는다.
 */
import type { VizRowConditions } from '@web/api-client';
import type { ResultRow } from '../model.ts';

type Condition = VizRowConditions[number];

function same(left: unknown, right: string | number): boolean {
  if (typeof right === 'number') return typeof left === 'number' && left === right;
  return typeof left === 'string' && left === right;
}

export function matches(row: ResultRow, condition: Condition): boolean {
  const value = row[condition.column];
  if (value === null || value === undefined) return false;
  if (condition.equals !== undefined && !same(value, condition.equals)) return false;
  if (condition.in !== undefined && !condition.in.some((candidate) => same(value, candidate))) return false;
  const number = typeof value === 'number' ? value : null;
  if (condition.gt !== undefined && !(number !== null && number > condition.gt)) return false;
  if (condition.gte !== undefined && !(number !== null && number >= condition.gte)) return false;
  if (condition.lt !== undefined && !(number !== null && number < condition.lt)) return false;
  if (condition.lte !== undefined && !(number !== null && number <= condition.lte)) return false;
  return true;
}

export function matchesAll(row: ResultRow, conditions: VizRowConditions | undefined): boolean {
  return conditions === undefined || conditions.every((condition) => matches(row, condition));
}

/** 시각 값(RFC 3339 글자 또는 ms 수) → ms. 아니면 `null`. */
export function timeMs(value: unknown): number | null {
  if (typeof value === 'number' && Number.isFinite(value)) return value;
  if (typeof value === 'string') {
    const at = Date.parse(value);
    return Number.isFinite(at) ? at : null;
  }
  return null;
}

/** 칸 값 → 비교 열쇠(키 칸으로 행을 잇는다). 객체·배열은 JSON. */
export function keyOf(value: unknown): string | null {
  if (value === null || value === undefined) return null;
  return typeof value === 'string' ? value : JSON.stringify(value);
}
