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

/** 필드 타입 → 알약 리터럴 타입(목록은 원소 타입, int32는 int64). 모르는 필드는 `null`. */
export function literalTypeOf(field: string, attacks: boolean): LiteralType | null {
  const raw = attacks ? ATTACK_FIELD_TYPES.get(field) : FIELDS_BY_NAME.get(field)?.descriptor.type;
  if (raw === undefined) return null;
  const base = raw.replace(/\[\]$/, '');
  if (base === 'int32') return 'int64';
  return (['string', 'int64', 'double', 'bool', 'ip', 'country', 'timestamp'] as const).find((type) => type === base) ?? 'string';
}

function isListField(field: string, attacks: boolean): boolean {
  const raw = attacks ? ATTACK_FIELD_TYPES.get(field) : FIELDS_BY_NAME.get(field)?.descriptor.type;
  return raw?.endsWith('[]') === true;
}

/**
 * 위젯의 **필드 칸**(README §4.18): 이름이 필드인 결과 칸 — 집계 차원(`fields`·`group_by`·`field`), 검색 `fields`.
 * 지표·`bucket_start`·계산 칸·장비 상태 원천은 아니다. 목록 필드는 차원이 될 수 없다(IR 4.15) — 검색 `fields`에 있어도 뺀다.
 */
export function fieldColumns(widget: Json): string[] {
  const source = isRecord(widget['source']) ? widget['source'] : {};
  const attacks = source['from'] === 'attacks';
  const names: string[] = [];
  if (source['kind'] === 'search') names.push(...list(source['fields']).map(String));
  else if (source['kind'] !== 'device_status') {
    const aggregation = isRecord(source['aggregation']) ? source['aggregation'] : {};
    names.push(...list(aggregation['fields']).map(String), ...list(aggregation['group_by']).map(String));
    if (typeof aggregation['field'] === 'string') names.push(aggregation['field']);
  }
  return [...new Set(names)].filter((name) => literalTypeOf(name, attacks) !== null && !isListField(name, attacks));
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

/** 상수 참조·`eq`·`in` 노드 → 타일 알약 조건. 그 밖 노드가 섞이면 `null`(타일 거르기를 만들지 않는다). */
function tileConditions(items: readonly unknown[], constants: PackParts['constants']): WidgetAction['conditions'] | null {
  const out: WidgetAction['conditions'] = [];
  for (const item of items) {
    if (!isRecord(item)) return null;
    const ref = str(item['const_ref']);
    if (ref !== null) {
      const constant = constants[ref];
      if (constant === undefined) return null;
      out.push({ const_ref: ref, title: constant.title ?? null, filter: constant.filter });
    } else if (item['op'] === 'eq' || item['op'] === 'in') {
      out.push({ const_ref: null, title: null, filter: item });
    } else {
      return null;
    }
  }
  return out.length === 0 ? null : out;
}

/**
 * 위젯 `interaction`(README §4.18): 명시 동작(`drilldown.actions`) 또는 묵시 동작 + 누르는 곳마다 기본 동작.
 */
export function interactionOf(widget: Json, constants: PackParts['constants'], defs: readonly EntityDef[]): WidgetInteraction {
  const drill = isRecord(widget['drilldown']) ? widget['drilldown'] : null;
  const source = isRecord(widget['source']) ? widget['source'] : {};
  const viz = isRecord(widget['viz']) ? widget['viz'] : {};
  const columns = fieldColumns(widget);
  const timeSeries = isRecord(source['aggregation']) && source['aggregation']['kind'] === 'time_series';
  const searchRows = source['kind'] === 'search';
  const tile = viz['kind'] === 'stat';
  const target = drill !== null && isRecord(drill['target']) ? drill['target'] : null;
  const actions: WidgetAction[] = [];

  const explicit = drill === null ? [] : list(drill['actions']).filter(isRecord);
  if (explicit.length > 0) {
    for (const raw of explicit) {
      const kind = String(raw['kind']) as ActionKind;
      const label = str(raw['label']);
      if (kind === 'filter' || kind === 'exclude') {
        const conditions = list(raw['conditions']).length > 0 ? (tileConditions(list(raw['conditions']), constants) ?? []) : [];
        actions.push(action(kind, { label, columns: list(raw['columns']).length > 0 ? list(raw['columns']).map(String) : columns, conditions }));
      } else if (kind === 'peek') {
        const column = str(raw['column']);
        const entity = str(raw['entity']) ?? (column === null ? null : (entityOf(column, defs)?.kind ?? null));
        actions.push(action(kind, { label, column, entity, drawer: entity === null ? null : (defs.find((def) => def.kind === entity)?.drawer ?? null) }));
      } else if (kind === 'search') {
        actions.push(action(kind, { label, columns }));
      } else {
        actions.push(action(kind, { label }));
      }
    }
  } else {
    // 묵시 동작(옛 콘텐츠): 필드 칸 → filter·exclude, 개체 칸 → peek, 시계열 → time_zoom, 검색 행 → expand, 옛 대상 → search 또는 open.
    const oldFilter = drill === null ? [] : list(drill['filter']);
    const conditions = tile ? tileConditions(oldFilter, constants) : null;
    if (columns.length > 0 || conditions !== null) {
      actions.push(action('filter', { columns: tile ? [] : columns, conditions: conditions ?? [] }));
      if (!tile) actions.push(action('exclude', { columns }));
    }
    const entityColumns = columns.filter((column) => entityOf(column, defs) !== null);
    if (!tile && entityColumns.length > 0) {
      const only = entityColumns.length === 1 ? (entityColumns[0] ?? null) : null;
      const def = only === null ? null : entityOf(only, defs);
      actions.push(action('peek', { column: only, entity: def?.kind ?? null, drawer: def?.drawer ?? null }));
    }
    if (timeSeries) actions.push(action('time_zoom'));
    if (searchRows) actions.push(action('expand'));
    if (target !== null) actions.push(target['screen'] === 'search' ? action('search', { columns }) : action('open'));
  }

  const has = (kind: ActionKind): boolean => actions.some((candidate) => candidate.kind === kind);
  const navigation: ActionKind | null = actions.find((candidate) => candidate.kind === 'open' || candidate.kind === 'search')?.kind ?? null;
  const filterable = actions.some((candidate) => candidate.kind === 'filter' && candidate.columns.length > 0);
  const explicitDefault = drill === null ? null : str(drill['default']);
  const value = (explicitDefault !== null && has(explicitDefault as ActionKind) ? (explicitDefault as ActionKind) : null) ?? (filterable ? 'filter' : navigation);
  const tileFilter = actions.some((candidate) => candidate.kind === 'filter' && candidate.conditions.length > 0);
  return {
    defaults: {
      value,
      bucket: has('time_zoom') ? 'time_zoom' : value,
      tile: tileFilter ? 'filter' : navigation,
      row: has('expand') ? 'expand' : value,
    },
    actions: actions.slice(0, 8),
  };
}

/** 화면 알약 필드(README §4.20): 위젯 `filter`·`exclude` 칸 + `peek` 개체 필드, 이름 순. */
export function boardFilterFields(interactions: readonly { readonly widget: Json; readonly interaction: WidgetInteraction }[], defs: readonly EntityDef[]): FilterField[] {
  const names = new Map<string, boolean>();
  for (const { widget, interaction } of interactions) {
    const attacks = isRecord(widget['source']) && widget['source']['from'] === 'attacks';
    for (const entry of interaction.actions) {
      if (entry.kind === 'filter' || entry.kind === 'exclude') for (const column of entry.columns) names.set(column, names.get(column) ?? attacks);
      if (entry.kind === 'filter') for (const condition of entry.conditions) if (condition.const_ref === null && typeof condition.filter['field'] === 'string') names.set(condition.filter['field'], attacks);
      if (entry.kind === 'peek') {
        const def = entry.entity === null ? null : defs.find((candidate) => candidate.kind === entry.entity);
        for (const field of def?.fields ?? []) if (FIELDS_BY_NAME.has(field)) names.set(field, false);
      }
    }
  }
  return [...names.entries()]
    .flatMap(([field, attacks]): FilterField[] => {
      const type = literalTypeOf(field, attacks) ?? literalTypeOf(field, !attacks);
      return type === null ? [] : [{ field, type, entity: entityOf(field, defs)?.kind ?? null }];
    })
    .sort((a, b) => a.field.localeCompare(b.field))
    .slice(0, 64);
}
