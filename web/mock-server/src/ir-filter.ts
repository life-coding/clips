/**
 * IR 필터 평가 (spec/ir/filter.schema.json).
 *
 * 목 서버는 **실행 계층을 흉내 내는 것이 아니라** 화면이 명세대로 질의를 보내는지
 * 확인할 수 있을 만큼만 평가한다. 지원하지 않는 연산은 삼키지 않고
 * `unsupported-capability`로 거절한다 (docs/coding-rules.md §2-2).
 */
import { KNOWN_FIELDS, type FieldValue, type MockEvent } from './log-store.ts';
import { unknownField, unsupportedCapability } from './problems.ts';

/** 필터 노드의 중첩 깊이 상한. 자원 고갈을 막는다 (docs/coding-rules.md §3.1). */
const MAX_FILTER_DEPTH = 16;

type Json = unknown;

function asRecord(value: Json): Record<string, Json> {
  if (typeof value !== 'object' || value === null || Array.isArray(value)) {
    throw unsupportedCapability('필터 노드는 객체여야 한다.');
  }
  return value as Record<string, Json>;
}

function literalValue(node: Json): FieldValue {
  const record = asRecord(node);
  const value = record['value'];
  if (value === null) return null;
  if (typeof value === 'string' || typeof value === 'number' || typeof value === 'boolean') {
    return value;
  }
  throw unsupportedCapability('리터럴 값이 스칼라가 아니다.');
}

function requireField(node: Record<string, Json>): string {
  const field = node['field'];
  if (typeof field !== 'string') throw unsupportedCapability('필터 노드에 field가 없다.');
  if (!KNOWN_FIELDS.has(field)) throw unknownField(field, { reason: '목이 아는 필드가 아니다', field });
  return field;
}

function compare(left: FieldValue, right: FieldValue): number {
  if (typeof left === 'number' && typeof right === 'number') return left - right;
  return String(left).localeCompare(String(right));
}

/**
 * 노드 하나를 평가한다.
 * @throws HttpProblem 모르는 필드·지원하지 않는 연산·깊이 초과일 때.
 */
export function evaluateFilter(node: Json, event: MockEvent, depth = 0): boolean {
  if (depth > MAX_FILTER_DEPTH) {
    throw unsupportedCapability(`필터 깊이가 상한(${MAX_FILTER_DEPTH})을 넘었다.`);
  }
  const record = asRecord(node);
  const op = record['op'];

  switch (op) {
    case 'and':
    case 'or': {
      const nodes = record['nodes'];
      if (!Array.isArray(nodes) || nodes.length === 0) {
        throw unsupportedCapability(`${op}에는 nodes가 하나 이상 필요하다.`);
      }
      return op === 'and'
        ? nodes.every((child) => evaluateFilter(child, event, depth + 1))
        : nodes.some((child) => evaluateFilter(child, event, depth + 1));
    }
    case 'not':
      return !evaluateFilter(record['node'], event, depth + 1);
    case 'eq':
    case 'ne': {
      const field = requireField(record);
      const expected = literalValue(record['value']);
      const actual = event[field] ?? null;
      const equal = String(actual) === String(expected);
      return op === 'eq' ? equal : !equal;
    }
    case 'in': {
      const field = requireField(record);
      const values = record['values'];
      if (!Array.isArray(values)) throw unsupportedCapability('in에는 values 배열이 필요하다.');
      const actual = String(event[field] ?? '');
      return values.some((literal) => String(literalValue(literal)) === actual);
    }
    case 'contains':
    case 'starts_with':
    case 'ends_with': {
      const field = requireField(record);
      const needle = record['value'];
      if (typeof needle !== 'string') {
        throw unsupportedCapability(`${op}의 value는 문자열이어야 한다.`);
      }
      const caseSensitive = record['case_sensitive'] === true;
      const haystackRaw = event[field];
      if (haystackRaw == null) return false;
      const haystack = caseSensitive ? String(haystackRaw) : String(haystackRaw).toLowerCase();
      const probe = caseSensitive ? needle : needle.toLowerCase();
      if (op === 'contains') return haystack.includes(probe);
      if (op === 'starts_with') return haystack.startsWith(probe);
      return haystack.endsWith(probe);
    }
    case 'range': {
      const field = requireField(record);
      const actual = event[field] ?? null;
      if (actual === null) return false;
      const from = record['from'] === undefined ? null : literalValue(record['from']);
      const to = record['to'] === undefined ? null : literalValue(record['to']);
      // 반열린 구간 [from, to) — 시간 범위와 같은 규약이다 (spec/ir/README.md §3.4).
      if (from !== null && compare(actual, from) < 0) return false;
      if (to !== null && compare(actual, to) >= 0) return false;
      return true;
    }
    case 'exists': {
      const field = requireField(record);
      return event[field] != null;
    }
    default:
      throw unsupportedCapability(`목이 지원하지 않는 필터 연산이다: ${String(op)}`);
  }
}
