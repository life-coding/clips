/**
 * IR 필터 평가 (spec/ir/filter.schema.json).
 *
 * 목 서버는 **실행 계층을 흉내 내는 것이 아니라** 화면이 명세대로 질의를 보내는지
 * 확인할 수 있을 만큼만 평가한다. 지원하지 않는 연산은 삼키지 않고
 * `unsupported-capability`로 거절한다 (docs/coding-rules.md §2-2).
 */
import { ATTACK_FIELDS } from './attacks.ts';
import { ENTITY_FIELDS } from './entities.ts';
import { FIELDS_BY_NAME, resolveFieldName } from './catalog.ts';
import type { FieldValue, MockEvent } from './log-store.ts';
import { unknownField, unsupportedCapability } from './problems.ts';
import {
  type CompiledPattern,
  compilePattern,
  MAX_PATTERN_NODES,
  type PatternOp,
  queryTooComplex,
} from './text-pattern.ts';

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
  // 별칭으로 써도 원 필드를 본다(FieldDescriptor.aliases).
  // attacks(S8)·entities(S12) 원천의 칸(sources.json)도 받는다 — 목은 원천마다 따로 검사하지 않는다(log-store.ts KNOWN_FIELDS).
  const name = resolveFieldName(field) ?? (ATTACK_FIELDS.has(field) || ENTITY_FIELDS.has(field) ? field : null);
  if (name === null) throw unknownField(field, { reason: '스키마에 없는 필드다', field });
  return name;
}

/**
 * `eq`·`ne`·`in`의 비교 키. 필드 collation이 `ci`면 대소문자를 가리지 않는다(H5). 타입이 달라도
 * 글자로 맞춰 비교한다 — 목은 리터럴 타입 검사를 서버만큼 하지 않는다.
 */
function equalityKey(field: string, value: FieldValue): string {
  const text = String(value);
  return FIELDS_BY_NAME.get(field)?.collation === 'ci' ? text.toLowerCase() : text;
}

function compare(left: FieldValue, right: FieldValue): number {
  if (typeof left === 'number' && typeof right === 'number') return left - right;
  return String(left).localeCompare(String(right));
}

/** 컴파일한 무늬(op·무늬 → 자동자). 목의 질의는 몇 가지뿐이라 상한만 두고 넘으면 비운다. */
const PATTERN_CACHE = new Map<string, CompiledPattern>();
const PATTERN_CACHE_LIMIT = 256;

function pattern(op: PatternOp, text: string, pointer: string): CompiledPattern {
  const key = `${op}:${text}`;
  let compiled = PATTERN_CACHE.get(key);
  if (compiled === undefined) {
    compiled = compilePattern(op, text, pointer);
    if (PATTERN_CACHE.size >= PATTERN_CACHE_LIMIT) PATTERN_CACHE.clear();
    PATTERN_CACHE.set(key, compiled);
  }
  return compiled;
}

/**
 * 레코드를 읽기 전에 필터의 무늬를 모두 검사한다 — 맞는 레코드가 없어도 문법 오류(`invalid-pattern`, 4.18)와
 * 상한(`query-too-complex`, 4.19, 무늬 노드 ≤ 8)을 서버처럼 돌려준다. 깊이 상한은 {@link evaluateFilter}와 같다.
 * @param pointer 필터의 JSON Pointer(예: `/ir/filter`)
 * @throws HttpProblem 무늬 오류일 때
 */
export function checkFilterPatterns(node: Json, pointer: string): void {
  let count = 0;
  const walk = (current: Json, at: string, depth: number): void => {
    if (depth > MAX_FILTER_DEPTH || typeof current !== 'object' || current === null) return;
    const record = current as Record<string, Json>;
    const op = record['op'];
    if (op === 'and' || op === 'or') {
      const nodes = record['nodes'];
      if (Array.isArray(nodes)) nodes.forEach((child, i) => walk(child, `${at}/nodes/${i}`, depth + 1));
    } else if (op === 'not') {
      walk(record['node'], `${at}/node`, depth + 1);
    } else if (op === 'wildcard' || op === 'regex') {
      if (++count > MAX_PATTERN_NODES) {
        throw queryTooComplex(at, `무늬 노드가 ${MAX_PATTERN_NODES}개를 넘는다`);
      }
      if (typeof record['pattern'] === 'string') pattern(op, record['pattern'], at);
    }
  };
  walk(node, pointer, 0);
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
      // 값이 없는 필드에 대한 비교는 모두 거짓이다 — ne도 그렇다(spec/ir/README.md §3.1).
      if (actual === null) return false;
      const equal = equalityKey(field, actual) === equalityKey(field, expected);
      return op === 'eq' ? equal : !equal;
    }
    case 'in': {
      const field = requireField(record);
      const values = record['values'];
      if (!Array.isArray(values)) throw unsupportedCapability('in에는 values 배열이 필요하다.');
      const actual = event[field] ?? null;
      if (actual === null) return false;
      const key = equalityKey(field, actual);
      return values.some((literal) => equalityKey(field, literalValue(literal)) === key);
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
    case 'wildcard':
    case 'regex': {
      // S15 무늬: 값 전체가 맞아야 한다(3.43), 대소문자 무시(기본)는 ASCII만 접는다(3.47).
      const field = requireField(record);
      const text = record['pattern'];
      if (typeof text !== 'string') throw unsupportedCapability(`${op}의 pattern은 문자열이어야 한다.`);
      const actual = event[field];
      if (actual == null) return false;
      return pattern(op, text, '/ir/filter').matches(String(actual), record['case_sensitive'] === true);
    }
    case 'range': {
      const field = requireField(record);
      const actual = event[field] ?? null;
      if (actual === null) return false;
      const from = record['from'] === undefined ? null : literalValue(record['from']);
      const to = record['to'] === undefined ? null : literalValue(record['to']);
      // 기본은 반열린 구간 [from, to) — 시간 범위와 같은 규약이다(spec/ir/README.md §3.4). include_from·include_to로 바꾼다
      // (DSL `[a TO b]`·`{a TO b}`, spec/dsl §1).
      const includeFrom = record['include_from'] !== false;
      const includeTo = record['include_to'] === true;
      if (from !== null && (includeFrom ? compare(actual, from) < 0 : compare(actual, from) <= 0)) return false;
      if (to !== null && (includeTo ? compare(actual, to) > 0 : compare(actual, to) >= 0)) return false;
      return true;
    }
    case 'lt':
    case 'lte':
    case 'gt':
    case 'gte': {
      const field = requireField(record);
      const actual = event[field] ?? null;
      if (actual === null) return false;
      const diff = compare(actual, literalValue(record['value']));
      if (op === 'lt') return diff < 0;
      if (op === 'lte') return diff <= 0;
      if (op === 'gt') return diff > 0;
      return diff >= 0;
    }
    case 'exists': {
      const field = requireField(record);
      return event[field] != null;
    }
    default:
      throw unsupportedCapability(`목이 지원하지 않는 필터 연산이다: ${String(op)}`);
  }
}
