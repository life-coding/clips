/**
 * 필터 알약(J16, spec/content/README.md §4.20·§4.4 `f`, SC2-D19·D20·SC2-N7) — 순수 규칙.
 *
 * - 알약 = 필드 알약 `{필드, = 또는 ≠, 값 1~32개}` 또는 상수 알약 `{상수, 반전}`. 둘 다 📌 고정·끔 표시를 가진다.
 * - 범위: 고정하지 않은 알약은 **지금 보기의 것**이고, 📌이면 화면의 모든 보기에 붙는다.
 * - 조건(§4.2 8번): 켜진 알약 중 그 자리에 붙는 것(`LayoutItem.filter_fields`). `=` 값 하나 `eq`, 여럿 `in` / `≠`는 `not`.
 * - 주소 `f`는 외부 입력이다: 필드는 `Board.filter_fields`에 있는 것만, 상수는 화면 위젯이 쓰는 상수만, 값 256자·알약 20개를 넘으면 그 알약을 버린다.
 *   값은 IR 리터럴로만 쓴다(질의 문자열에 꿰지 않는다).
 *
 * 장비 중립(ADR-0009): 필드 이름·상수 이름을 코드에 적지 않는다. 모두 server가 준 `filter_fields`·`interaction`에서 온다.
 */
import type { ContentBoard, ContentFilterField } from '@web/api-client';
import { toLiteral, type IrNode } from './model.ts';

/** SC2-N7: 알약 값 하나의 글자 상한, 화면 알약 수 상한, 알약 하나의 값 수 상한(§4.20 "값 1~32개"). */
export const MAX_PILL_VALUE_LENGTH = 256;
export const MAX_PILLS = 20;
export const MAX_PILL_VALUES = 32;
/** 되돌리기 깊이(짝 문서 §2.5: 마지막 10개). */
export const MAX_UNDO = 10;

export interface PillFlags {
  /** 📌 모든 보기에 고정. */
  readonly pinned: boolean;
  /** 잠시 끔 — 알약은 남고 조건에서만 빠진다. */
  readonly disabled: boolean;
}

export interface FieldPill extends PillFlags {
  readonly kind: 'field';
  readonly field: string;
  readonly op: 'eq' | 'ne';
  /** 주소에 적는 글자 그대로. 리터럴 타입은 `Board.filter_fields[].type`으로 질의할 때 푼다. */
  readonly values: readonly string[];
}

export interface ConstPill extends PillFlags {
  readonly kind: 'const';
  readonly ref: string;
  readonly negate: boolean;
}

export type Pill = FieldPill | ConstPill;

/** 화면이 쓰는 상수(타일 `filter` 동작의 `conditions` 중 `const_ref`가 있는 것): 이름 → 제목·풀린 IR 노드. */
export interface ConstDef {
  readonly title: string | null;
  readonly filter: IrNode;
}

export type ConstTable = ReadonlyMap<string, ConstDef>;

const FIELD_NAME = /^[a-z_][a-z0-9_]{0,127}$/;
const CONST_NAME = /^[a-z][a-z0-9_]{0,63}$/;

/** 화면의 상수 표 — 모든 위젯 `interaction`의 `conditions`에서 모은다(server가 푼 노드). */
export function constTable(board: Pick<ContentBoard, 'widgets'>): ConstTable {
  const table = new Map<string, ConstDef>();
  for (const widget of Object.values(board.widgets)) {
    for (const action of widget.interaction?.actions ?? []) {
      for (const condition of action.conditions) {
        if (condition.const_ref !== null && !table.has(condition.const_ref)) {
          table.set(condition.const_ref, { title: condition.title, filter: condition.filter });
        }
      }
    }
  }
  return table;
}

/** 필드 이름 → 알약 필드(타입·개체). `filter_fields`가 없는(S11-IA 이전) server면 빈 표 — 알약을 만들지 않는다. */
export function filterFieldTable(board: Pick<ContentBoard, 'filter_fields'>): ReadonlyMap<string, ContentFilterField> {
  return new Map((board.filter_fields ?? []).map((field) => [field.field, field]));
}

// --- 주소 `f` ------------------------------------------------------------------------------------------------

function flagText(pill: PillFlags): string {
  return `${pill.pinned ? 'p' : ''}${pill.disabled ? 'd' : ''}`;
}

/** 알약 하나 → 주소 `f`의 값(README §4.4). 값은 RFC 3986 퍼센트 인코딩(`,` `:` `%`도). */
export function encodePill(pill: Pill): string {
  const flags = flagText(pill);
  const head =
    pill.kind === 'field'
      ? `${pill.field}:${pill.op}:${pill.values.map((value) => encodeURIComponent(value)).join(',')}`
      : `@${pill.ref}:${pill.negate ? 'ne' : 'eq'}`;
  return flags.length === 0 ? head : `${head}:${flags}`;
}

function readFlags(text: string | undefined): PillFlags | null {
  if (text === undefined || text === '') return { pinned: false, disabled: false };
  if (!/^(p|d|pd|dp)$/.test(text)) return null;
  return { pinned: text.includes('p'), disabled: text.includes('d') };
}

/**
 * 주소 `f` 값 하나 → 알약. 맞지 않으면 `null`(그 알약만 버린다): 모르는 필드·상수, 값이 타입에 맞지 않음, 값 256자 초과, 값 수 초과.
 */
export function decodePill(raw: string, fields: ReadonlyMap<string, ContentFilterField>, constants: ConstTable): Pill | null {
  if (raw.length > MAX_PILL_VALUES * (MAX_PILL_VALUE_LENGTH * 3 + 1) + 256) return null;
  const parts = raw.split(':');
  if (raw.startsWith('@')) {
    const [name, op, flagsText, ...rest] = parts;
    const ref = (name ?? '').slice(1);
    if (rest.length > 0 || !CONST_NAME.test(ref) || !constants.has(ref) || (op !== 'eq' && op !== 'ne')) return null;
    const flags = readFlags(flagsText);
    return flags === null ? null : { kind: 'const', ref, negate: op === 'ne', ...flags };
  }
  const [field, op, list, flagsText, ...rest] = parts;
  if (rest.length > 0 || field === undefined || !FIELD_NAME.test(field) || (op !== 'eq' && op !== 'ne') || list === undefined || list === '') return null;
  const definition = fields.get(field);
  if (definition === undefined) return null;
  const encoded = list.split(',');
  if (encoded.length > MAX_PILL_VALUES) return null;
  const values: string[] = [];
  for (const piece of encoded) {
    let value: string;
    try {
      value = decodeURIComponent(piece);
    } catch {
      return null;
    }
    if (value.length === 0 || value.length > MAX_PILL_VALUE_LENGTH || toLiteral(definition.type, value) === null) return null;
    if (!values.includes(value)) values.push(value);
  }
  const flags = readFlags(flagsText);
  return flags === null ? null : { kind: 'field', field, op, values, ...flags };
}

/** 주소의 `f` 값들 → 알약(상한 20개, 같은 알약 두 번은 하나로). */
export function readPills(raws: readonly string[], fields: ReadonlyMap<string, ContentFilterField>, constants: ConstTable): Pill[] {
  const pills: Pill[] = [];
  for (const raw of raws) {
    if (pills.length >= MAX_PILLS) break;
    const pill = decodePill(raw, fields, constants);
    if (pill !== null && !pills.some((existing) => pillKey(existing) === pillKey(pill))) pills.push(pill);
  }
  return pills;
}

/** 같은 대상(필드·연산 또는 상수)의 알약인지 가리는 열쇠. */
export function pillKey(pill: Pill): string {
  return pill.kind === 'field' ? `f:${pill.field}:${pill.op}` : `c:${pill.ref}`;
}

// --- 바꾸기 ---------------------------------------------------------------------------------------------------

/**
 * 필드 알약을 더한다(§4.20): 같은 필드·같은 연산의 알약이 있으면 **값을 더한다**(= 또는). 반대 연산의 같은 값이 있으면 그 값을 뺀다 —
 * "이 값만"과 "이 값 빼기"가 함께 있으면 결과가 늘 비기 때문이다. 상한(알약 20개, 값 32개, 값 256자)을 넘으면 바꾸지 않는다.
 */
export function addFieldValue(pills: readonly Pill[], field: string, op: 'eq' | 'ne', value: string, pinned = false): Pill[] {
  if (value.length === 0 || value.length > MAX_PILL_VALUE_LENGTH) return [...pills];
  const opposite = op === 'eq' ? 'ne' : 'eq';
  let next: Pill[] = pills.flatMap((pill): Pill[] => {
    if (pill.kind !== 'field' || pill.field !== field || pill.op !== opposite || !pill.values.includes(value)) return [pill];
    const values = pill.values.filter((candidate) => candidate !== value);
    return values.length === 0 ? [] : [{ ...pill, values }];
  });
  const at = next.findIndex((pill) => pill.kind === 'field' && pill.field === field && pill.op === op);
  if (at >= 0) {
    const pill = next[at] as FieldPill;
    if (pill.values.includes(value)) {
      // 이미 있는 값이면 켜기만 한다(꺼 둔 알약을 다시 누른 경우).
      next[at] = { ...pill, disabled: false };
      return next;
    }
    if (pill.values.length >= MAX_PILL_VALUES) return [...pills];
    next[at] = { ...pill, values: [...pill.values, value], disabled: false };
    return next;
  }
  if (next.length >= MAX_PILLS) return [...pills];
  next = [...next, { kind: 'field', field, op, values: [value], pinned, disabled: false }];
  return next;
}

/** 상수 알약을 더한다. 같은 상수가 있으면 켜고 반전을 바꾼다. */
export function addConst(pills: readonly Pill[], ref: string, negate: boolean): Pill[] {
  const at = pills.findIndex((pill) => pill.kind === 'const' && pill.ref === ref);
  if (at >= 0) return pills.map((pill, index) => (index === at ? { ...pill, negate, disabled: false } : pill));
  if (pills.length >= MAX_PILLS) return [...pills];
  return [...pills, { kind: 'const', ref, negate, pinned: false, disabled: false }];
}

export function removePill(pills: readonly Pill[], index: number): Pill[] {
  return pills.filter((_pill, at) => at !== index);
}

/** 반전(= ↔ ≠). 반전한 쪽에 같은 필드 알약이 이미 있으면 값을 합친다. */
export function invertPill(pills: readonly Pill[], index: number): Pill[] {
  const pill = pills[index];
  if (pill === undefined) return [...pills];
  if (pill.kind === 'const') return pills.map((candidate, at) => (at === index ? { ...pill, negate: !pill.negate } : candidate));
  const rest = removePill(pills, index);
  let next = rest;
  for (const value of pill.values) next = addFieldValue(next, pill.field, pill.op === 'eq' ? 'ne' : 'eq', value, pill.pinned);
  return next;
}

export function togglePill(pills: readonly Pill[], index: number, flag: keyof PillFlags): Pill[] {
  return pills.map((pill, at) => (at === index ? { ...pill, [flag]: !pill[flag] } : pill));
}

/** 모두 지우기: 고정 알약은 남긴다(짝 문서 §2.5). */
export function clearUnpinned(pills: readonly Pill[]): Pill[] {
  return pills.filter((pill) => pill.pinned);
}

// --- 조건 -----------------------------------------------------------------------------------------------------

/** 상수 노드가 쓰는 필드들(그 자리에 상수 알약이 붙는지 보려고). */
export function nodeFields(node: unknown, into: Set<string> = new Set(), depth = 0): Set<string> {
  if (depth > 32 || typeof node !== 'object' || node === null) return into;
  if (Array.isArray(node)) {
    for (const child of node) nodeFields(child, into, depth + 1);
    return into;
  }
  const record = node as Record<string, unknown>;
  if (typeof record['field'] === 'string') into.add(record['field']);
  if (record['nodes'] !== undefined) nodeFields(record['nodes'], into, depth + 1);
  if (record['node'] !== undefined) nodeFields(record['node'], into, depth + 1);
  return into;
}

/** 알약이 그 자리에 붙는가: 필드 알약은 자리의 `filter_fields`에 필드가 있을 때, 상수 알약은 상수의 필드가 모두 있을 때. */
export function pillApplies(pill: Pill, slotFields: readonly string[] | undefined, constants: ConstTable): boolean {
  if (slotFields === undefined) return false;
  if (pill.kind === 'field') return slotFields.includes(pill.field);
  const definition = constants.get(pill.ref);
  if (definition === undefined) return false;
  const used = nodeFields(definition.filter);
  return used.size > 0 && [...used].every((field) => slotFields.includes(field));
}

/** 알약 하나 → IR 노드(§4.2 8번). 값을 리터럴로 풀 수 없으면 `null`. */
export function pillNode(pill: Pill, fields: ReadonlyMap<string, ContentFilterField>, constants: ConstTable): IrNode | null {
  if (pill.kind === 'const') {
    const definition = constants.get(pill.ref);
    if (definition === undefined) return null;
    return pill.negate ? { op: 'not', node: definition.filter } : definition.filter;
  }
  const definition = fields.get(pill.field);
  if (definition === undefined) return null;
  const literals = pill.values.map((value) => toLiteral(definition.type, value)).filter((literal) => literal !== null);
  if (literals.length === 0) return null;
  const positive: IrNode =
    literals.length === 1
      ? { op: 'eq', field: pill.field, value: literals[0] }
      : { op: 'in', field: pill.field, values: literals };
  return pill.op === 'ne' ? { op: 'not', node: positive } : positive;
}

/** 자리 하나에 붙는 알약 조건들과, 붙지 않는 켜진 알약(카드 머리 "‹라벨›로 거르지 않음"). */
export function slotPills(
  pills: readonly Pill[],
  slotFields: readonly string[] | undefined,
  fields: ReadonlyMap<string, ContentFilterField>,
  constants: ConstTable,
): { readonly nodes: readonly IrNode[]; readonly skipped: readonly Pill[] } {
  const nodes: IrNode[] = [];
  const skipped: Pill[] = [];
  for (const pill of pills) {
    if (pill.disabled) continue;
    if (!pillApplies(pill, slotFields, constants)) {
      skipped.push(pill);
      continue;
    }
    const node = pillNode(pill, fields, constants);
    if (node !== null) nodes.push(node);
  }
  return { nodes, skipped };
}

// --- 보기별 기억 -------------------------------------------------------------------------------------------------

/**
 * 보기를 바꿀 때 알약을 나눈다(SC2-D20): 고정 알약은 그대로 들고 가고, 떠나는 보기의 고정하지 않은 알약은 기억에 넣고,
 * 들어가는 보기의 기억을 꺼낸다.
 */
export function switchViewPills(
  pills: readonly Pill[],
  memory: ReadonlyMap<string, readonly Pill[]>,
  from: string,
  to: string,
): { readonly pills: Pill[]; readonly memory: Map<string, readonly Pill[]> } {
  const next = new Map(memory);
  next.set(from, pills.filter((pill) => !pill.pinned));
  const pinned = pills.filter((pill) => pill.pinned);
  const remembered = (next.get(to) ?? []).filter((pill) => !pinned.some((candidate) => pillKey(candidate) === pillKey(pill)));
  return { pills: [...pinned, ...remembered].slice(0, MAX_PILLS), memory: next };
}

/** 값 글자 → 질의·표시에 쓰는 값. 수 타입이면 수로(사전 이름 찾기가 코드 수로 맞춘다). */
export function typedValue(field: ContentFilterField | undefined, value: string): string | number | boolean {
  if (field === undefined) return value;
  const literal = toLiteral(field.type, value);
  return literal === null ? value : literal.value;
}

/** 결과 칸의 값 → 알약 값 글자. 스칼라가 아니거나 비었으면 `null`(그 값으로는 거를 수 없다). */
export function pillValueOf(value: unknown): string | null {
  if (typeof value === 'string') return value.length === 0 || value.length > MAX_PILL_VALUE_LENGTH ? null : value;
  if (typeof value === 'number' && Number.isFinite(value)) return String(value);
  if (typeof value === 'boolean') return String(value);
  return null;
}
