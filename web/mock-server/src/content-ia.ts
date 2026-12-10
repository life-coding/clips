/**
 * S11-IA 목(J16): 콘텐츠 팩에 **새 모양**(보기·누르기·개체 사전)을 얹고, server(H16)가 할 펼치기 규칙을 같은 뜻으로 한다.
 *
 * 원천: 실제 팩(`schema/gen/json/content-pack.json`, A18 전이라 옛 모양) + 명세 예제(`spec/content/examples/` — S11-IA 새 모양).
 * - 예제 위젯: 팩에 같은 ID가 있으면 `group`과 `drilldown.default`·`actions`만 얹는다(질의·그리는 법은 팩 것 — 실제 데이터와 맞게). 없으면 통째로 더한다.
 * - 예제 화면 `dashboard.overview`(selector)·`entity.ip`(drawer)는 그대로 쓴다.
 * - 예제 화면 `monitor.security`(tabs)는 **A18 옮기기 미리보기**로 넓힌다: 통합 보기는 예제 것, 장비 유형 보기는 팩의 구역 monitor 화면마다 하나
 *   (보기 ID = 화면 ID 끝 마디, 배치·장비 유형 = 그 화면, 이름·머리 숫자는 예제 보기에 있으면 그것). 예제에 없는 DDoS 보기의 머리 숫자는
 *   팩의 "진행 중 DDoS" 숫자 위젯(`dashboard.ddos_open_count`)이 있으면 그것(critical). 목 전용 — 실제 화면은 A18이 만든다.
 * - 개체 사전: 예제 `constants.json`의 `entities`.
 *
 * 펼치기 규칙(spec/content/README.md §4.16~§4.20, content.yaml): 보기(`enabled`·`refresh_s`·`badge` 기본값), 자리 `global`·`filter_fields`,
 * 화면 `filter_fields`, 위젯 `group`·`interaction`(명시 동작 또는 묵시 동작, 누르는 곳마다 기본 동작).
 */
import { readdirSync, readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import type { ContentComponents } from '@web/api-client';
import { FIELDS_BY_NAME } from './catalog.ts';
import { ATTACK_FIELD_TYPES } from './attacks.ts';

type Json = Record<string, unknown>;
type IrNode = Json;
type WidgetInteraction = ContentComponents['schemas']['WidgetInteraction'];
type WidgetAction = ContentComponents['schemas']['WidgetAction'];
type ActionKind = WidgetAction['kind'];
type FilterField = ContentComponents['schemas']['FilterField'];
type LiteralType = FilterField['type'];

const here = dirname(fileURLToPath(import.meta.url));
const EXAMPLES = resolve(here, '../../../spec/content/examples');

function isRecord(value: unknown): value is Json {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function list(value: unknown): readonly unknown[] {
  return Array.isArray(value) ? value : [];
}

function str(value: unknown): string | null {
  return typeof value === 'string' ? value : null;
}

function readDir(dir: string): Json[] {
  return readdirSync(resolve(EXAMPLES, dir))
    .filter((name) => name.endsWith('.json'))
    .sort()
    .map((name) => JSON.parse(readFileSync(resolve(EXAMPLES, dir, name), 'utf8')) as Json);
}

export interface PackParts {
  readonly constants: Readonly<Record<string, { readonly filter: IrNode; readonly title?: string }>>;
  readonly widgets: Readonly<Record<string, Json>>;
  readonly boards: Readonly<Record<string, Json>>;
  readonly entities: Readonly<Record<string, Json>>;
}

/** 팩 + S11-IA 예제(위 머리말 규칙). */
export function overlayExamples(pack: Omit<PackParts, 'entities'>): PackParts {
  const widgets: Record<string, Json> = { ...pack.widgets };
  for (const example of readDir('widgets')) {
    const id = String(example['id']);
    const base = widgets[id];
    if (base === undefined) {
      widgets[id] = example;
      continue;
    }
    const drill = isRecord(example['drilldown']) ? example['drilldown'] : null;
    const baseDrill = isRecord(base['drilldown']) ? base['drilldown'] : null;
    widgets[id] = {
      ...base,
      ...(example['group'] === undefined ? {} : { group: example['group'] }),
      ...(drill !== null && baseDrill !== null && (drill['actions'] !== undefined || drill['default'] !== undefined)
        ? { drilldown: { ...baseDrill, ...(drill['default'] === undefined ? {} : { default: drill['default'] }), ...(drill['actions'] === undefined ? {} : { actions: drill['actions'] }) } }
        : {}),
    };
  }
  const boards: Record<string, Json> = { ...pack.boards };
  for (const example of readDir('boards')) {
    const presentation = str(example['presentation']);
    if (presentation === null || presentation === 'page') continue;
    boards[String(example['id'])] = presentation === 'tabs' ? widenTabs(example, pack.boards, widgets) : example;
  }
  const constants = JSON.parse(readFileSync(resolve(EXAMPLES, 'constants.json'), 'utf8')) as Json;
  const entities = isRecord(constants['entities']) ? (constants['entities'] as Record<string, Json>) : {};
  return { constants: pack.constants, widgets, boards, entities };
}

/** 예제 탭 화면을 팩의 구역 monitor 화면들로 넓힌다(A18 옮기기 미리보기 — 목 전용). */
function widenTabs(example: Json, packBoards: Readonly<Record<string, Json>>, widgets: Readonly<Record<string, Json>>): Json {
  const exampleViews = list(example['views']).filter(isRecord);
  const integrated = exampleViews.filter((view) => view['group'] === 'integrated');
  const monitor = Object.values(packBoards)
    .filter((board) => isRecord(board['menu']) && board['menu']['section'] === 'monitor' && str(board['presentation']) !== 'tabs')
    .sort((a, b) => Number((a['menu'] as Json)['order']) - Number((b['menu'] as Json)['order']));
  const typeViews = monitor.map((board) => {
    const id = String(board['id']);
    const viewId = id.slice(id.lastIndexOf('.') + 1);
    const known = exampleViews.find((view) => view['id'] === viewId);
    const badge = isRecord(known?.['badge'])
      ? known['badge']
      : viewId === 'ddos' && widgets['dashboard.ddos_open_count'] !== undefined
        ? { widget: 'dashboard.ddos_open_count', tone: 'critical' }
        : undefined;
    return {
      id: viewId,
      label: str(known?.['label']) ?? String(board['title']),
      group: 'device_type',
      device_types: list(board['device_types']),
      order: Number((board['menu'] as Json)['order']),
      ...(typeof board['refresh_s'] === 'number' ? { refresh_s: board['refresh_s'] } : {}),
      ...(badge === undefined ? {} : { badge }),
      layout: board['layout'],
    };
  });
  const deviceTypes = [...new Set(monitor.flatMap((board) => list(board['device_types']).map(String)))];
  return { ...example, device_types: deviceTypes, views: [...integrated, ...typeViews] };
}

// --- 펼치기 ---------------------------------------------------------------------------------------------------
//
// 규칙은 server(H16 `WidgetInteractions`·`ContentBoards`)와 같게 둔다 — 명세상 server가 원본이고 목은 따라간다(J17에서 대조).

/** 필드의 원래 타입: 레코드 레지스트리 → 원천 attacks 순(server `registry.find(name).or(AttackSource)`와 같다). */
function rawTypeOf(field: string): string | null {
  return FIELDS_BY_NAME.get(field)?.descriptor.type ?? ATTACK_FIELD_TYPES.get(field) ?? null;
}

/** 필드 타입 → 알약 리터럴 타입(목록은 원소 타입, int32는 int64). 모르는 필드는 `null`. */
export function literalTypeOf(field: string): LiteralType | null {
  const raw = rawTypeOf(field);
  if (raw === null) return null;
  const base = raw.replace(/\[\]$/, '');
  if (base === 'int32') return 'int64';
  return (['string', 'int64', 'double', 'bool', 'ip', 'country', 'timestamp'] as const).find((type) => type === base) ?? 'string';
}

/** 위젯 원천의 이름 공간: `from: attacks`면 원천 attacks만, 아니면 레코드 레지스트리만. */
function lookupType(field: string, attacks: boolean): string | null {
  return attacks ? (ATTACK_FIELD_TYPES.get(field) ?? null) : (FIELDS_BY_NAME.get(field)?.descriptor.type ?? null);
}

/** content.yaml `WidgetAction.columns.maxItems`. */
const MAX_COLUMNS = 8;

/**
 * 위젯의 **필드 칸**(README §4.18, server `fieldColumns`): 집계 `field`·`fields`·`group_by`(그리는 법에 `derive`가 있으면 `per` 중 차원만),
 * 검색 `fields`(없으면 `viz.columns`). 숫자 타일은 없음. 빼는 것: `bucket_start`, 원천 이름 공간에 없는 이름, 목록 필드, 시각 필드
 * (시각은 기간으로 좁힌다). 앞의 8개.
 */
export function fieldColumns(widget: Json): string[] {
  const source = isRecord(widget['source']) ? widget['source'] : {};
  const viz = isRecord(widget['viz']) ? widget['viz'] : {};
  if (viz['kind'] === 'stat') return [];
  const attacks = source['from'] === 'attacks';
  let names: string[] = [];
  if (source['kind'] === 'stats') {
    const aggregation = isRecord(source['aggregation']) ? source['aggregation'] : {};
    if (typeof aggregation['field'] === 'string') names.push(aggregation['field']);
    names.push(...list(aggregation['fields']).map(String), ...list(aggregation['group_by']).map(String));
    if (isRecord(viz['derive'])) {
      const per = list(viz['derive']['per']).map(String);
      names = names.filter((name) => per.includes(name));
    }
  } else if (source['kind'] === 'search') {
    if (source['fields'] !== undefined) names.push(...list(source['fields']).map(String));
    else names.push(...list(viz['columns']).filter(isRecord).map((column) => String(column['column'])));
  }
  const out: string[] = [];
  for (const name of names) {
    if (name === 'bucket_start' || out.includes(name)) continue;
    const type = lookupType(name, attacks);
    if (type === null || type.endsWith('[]') || type === 'timestamp') continue;
    out.push(name);
  }
  return out.slice(0, MAX_COLUMNS);
}

export interface EntityDef {
  readonly kind: string;
  readonly fields: readonly string[];
  readonly drawer: string;
}

export function entityDefs(entities: Readonly<Record<string, Json>>): EntityDef[] {
  return Object.entries(entities).map(([kind, entry]) => ({ kind, fields: list(entry['fields']).map(String), drawer: String(entry['drawer']) }));
}

function entityOf(field: string, defs: readonly EntityDef[]): EntityDef | null {
  return defs.find((def) => def.fields.includes(field)) ?? null;
}

function action(kind: ActionKind, partial: Partial<WidgetAction> = {}): WidgetAction {
  return { kind, label: null, columns: [], column: null, entity: null, drawer: null, conditions: [], ...partial };
}

/** 타일 `conditions`(server `conditions`): 상수는 `const_ref`·`title`·풀린 노드, IR 노드는 그대로. 없는 상수는 뺀다(server는 기동 실패). */
function resolveConditions(items: readonly unknown[], constants: PackParts['constants']): WidgetAction['conditions'] {
  return items.filter(isRecord).flatMap((item): WidgetAction['conditions'] => {
    const ref = str(item['const_ref']);
    if (ref === null) return [{ const_ref: null, title: null, filter: item }];
    const constant = constants[ref];
    return constant === undefined ? [] : [{ const_ref: ref, title: constant.title ?? null, filter: constant.filter }];
  });
}

/** 옛 드릴다운 조건 중 알약이 될 수 있는 것: 상수 참조, `eq`·`in` 노드(README §4.18). */
function pillCondition(item: unknown): boolean {
  return isRecord(item) && (item['const_ref'] !== undefined || item['op'] === 'eq' || item['op'] === 'in');
}

function peekAction(column: string | null, entityName: string | null, label: string | null, defs: readonly EntityDef[]): WidgetAction {
  const def = entityName !== null ? (defs.find((candidate) => candidate.kind === entityName) ?? null) : column !== null ? entityOf(column, defs) : null;
  return action('peek', { label, column, entity: def?.kind ?? null, drawer: def?.drawer ?? null });
}

/** `interaction`의 동작이 알약으로 만들 수 있는 필드(README §4.20, server `pillFields`). */
const PILL_FIELDS = new WeakMap<WidgetInteraction, readonly string[]>();

/**
 * 위젯 `interaction`(README §4.18, server `WidgetInteractions.of`): 명시 동작(`drilldown.actions`) 또는 묵시 동작 + 누르는 곳마다 기본 동작.
 */
export function interactionOf(widget: Json, constants: PackParts['constants'], defs: readonly EntityDef[]): WidgetInteraction {
  const drill = isRecord(widget['drilldown']) ? widget['drilldown'] : null;
  const source = isRecord(widget['source']) ? widget['source'] : {};
  const viz = isRecord(widget['viz']) ? widget['viz'] : {};
  const columns = fieldColumns(widget);
  const stat = viz['kind'] === 'stat';
  const timeSeries = source['kind'] === 'stats' && isRecord(source['aggregation']) && source['aggregation']['kind'] === 'time_series';
  const recordSearch = source['kind'] === 'search' && source['from'] === undefined;
  const target = drill !== null && isRecord(drill['target']) ? drill['target'] : null;
  const targetIsSearch = target?.['screen'] === 'search';
  const searchColumns = targetIsSearch ? [] : columns;
  const actions: WidgetAction[] = [];

  if (drill !== null && Array.isArray(drill['actions'])) {
    for (const raw of drill['actions'].filter(isRecord)) {
      const kind = String(raw['kind']) as ActionKind;
      const label = str(raw['label']);
      if (kind === 'filter' || kind === 'exclude') {
        actions.push(
          action(kind, {
            label,
            columns: raw['columns'] !== undefined ? list(raw['columns']).map(String) : columns,
            conditions: raw['conditions'] !== undefined ? resolveConditions(list(raw['conditions']), constants) : [],
          }),
        );
      } else if (kind === 'peek') {
        actions.push(peekAction(str(raw['column']), str(raw['entity']), label, defs));
      } else if (kind === 'search') {
        actions.push(action(kind, { label, columns: searchColumns }));
      } else {
        actions.push(action(kind, { label }));
      }
    }
  } else {
    // 묵시 동작(옛 콘텐츠): filter·exclude(필드 칸) → peek(그 칸 중 개체가 있으면, 칸·종류는 누를 때) / 숫자 타일은 옛 조건 →
    // time_zoom(시계열) → expand(레코드 검색) → search 또는 open(옛 대상).
    if (columns.length > 0) {
      actions.push(action('filter', { columns }), action('exclude', { columns }));
      if (columns.some((column) => entityOf(column, defs) !== null)) actions.push(peekAction(null, null, null, defs));
    } else if (stat) {
      const old = drill === null ? [] : list(drill['filter']);
      if (old.length > 0 && old.every(pillCondition)) actions.push(action('filter', { conditions: resolveConditions(old, constants) }));
    }
    if (timeSeries) actions.push(action('time_zoom'));
    if (recordSearch) actions.push(action('expand'));
    if (drill !== null) actions.push(targetIsSearch ? action('search', { columns: searchColumns }) : action('open'));
  }

  const has = (kind: ActionKind): boolean => actions.some((candidate) => candidate.kind === kind);
  const firstMove: ActionKind | null = actions.find((candidate) => candidate.kind === 'open' || candidate.kind === 'search')?.kind ?? null;
  const columnFilter = actions.some((candidate) => candidate.kind === 'filter' && candidate.columns.length > 0);
  const tileFilter = actions.some((candidate) => candidate.kind === 'filter' && candidate.conditions.length > 0);
  const explicitDefault = drill === null ? null : (str(drill['default']) as ActionKind | null);
  const value = explicitDefault !== null && has(explicitDefault) ? explicitDefault : columnFilter ? 'filter' : firstMove;
  const interaction: WidgetInteraction = {
    defaults: { value, bucket: has('time_zoom') ? 'time_zoom' : value, tile: tileFilter ? 'filter' : firstMove, row: has('expand') ? 'expand' : value },
    actions: actions.slice(0, 8),
  };

  const pill = new Set<string>();
  for (const entry of interaction.actions) {
    if (entry.kind === 'filter' || entry.kind === 'exclude') {
      for (const column of entry.columns) pill.add(column);
      for (const condition of entry.conditions) collectFields(condition.filter, pill);
    } else if (entry.kind === 'peek') {
      const def = entry.entity === null ? null : defs.find((candidate) => candidate.kind === entry.entity);
      if (def !== null && def !== undefined) for (const field of def.fields) pill.add(field);
      else for (const column of columns) for (const field of entityOf(column, defs)?.fields ?? []) pill.add(field);
    }
  }
  PILL_FIELDS.set(interaction, [...pill]);
  return interaction;
}

function collectFields(node: unknown, into: Set<string>, depth = 0): void {
  if (depth > 32 || !isRecord(node)) return;
  if (typeof node['field'] === 'string') into.add(node['field']);
  for (const child of list(node['nodes'])) collectFields(child, into, depth + 1);
  if (node['node'] !== undefined) collectFields(node['node'], into, depth + 1);
}

/** 화면 알약 필드(README §4.20, server `filterFields`): 위젯 알약 필드의 합집합, 이름 순. 레지스트리·attacks에 없는 이름은 뺀다. */
export function boardFilterFields(interactions: readonly WidgetInteraction[], defs: readonly EntityDef[]): FilterField[] {
  const names = new Set<string>();
  for (const interaction of interactions) for (const name of PILL_FIELDS.get(interaction) ?? []) names.add(name);
  return [...names]
    .sort()
    .flatMap((field): FilterField[] => {
      const type = literalTypeOf(field);
      return type === null ? [] : [{ field, type, entity: entityOf(field, defs)?.kind ?? null }];
    })
    .slice(0, 64);
}
