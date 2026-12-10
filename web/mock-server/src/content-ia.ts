/**
 * 콘텐츠 목(J16 → J15): 콘텐츠 팩에 S11 새 모양 예제를 얹고, server(H16·H17)가 할 펼치기 규칙을 같은 뜻으로 한다.
 *
 * 원천: 실제 팩(`schema/gen/json/content-pack.json`, A17부터 보기·개체 사전이 든 새 정보 구조) + 명세 예제(`spec/content/examples/`).
 * - 팩이 원본이다. 예제 위젯은 팩에 **없는 것만** 더하고(S11 기준선·점수·잇기·전중후·겹치기·히트맵·행 추이 — A17b 전이라 팩에 없다),
 *   예제 상수의 `scores`(위험 점수 모델)를 더한다. 팩에 탭·고르개 화면이 없으면(옛 팩) 예제 화면을 쓴다.
 * - A17b(#182)부터 팩에 S11 위젯·점수 모델이 있어 팩 배치를 그대로 쓴다. 목 전용 예제는 `mockExamples`(팩에 없는 모양 확인용)뿐이다.
 *
 * 펼치기 규칙(spec/content/README.md §4.16~§4.28, content.yaml): 보기(`enabled`·`refresh_s`·`badge` 기본값·`when`), 자리 `global`·`filter_fields`·
 * `input_fields`, 화면 `filter_fields`, 위젯 `group`·`interaction`·`device_types`·보조 질의(`inputs`)·점수 모델 풀기.
 */
import { readdirSync, readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import type { ContentComponents } from '@web/api-client';
import { FIELDS_BY_NAME } from './catalog.ts';
import { ATTACK_FIELD_TYPES } from './attacks.ts';
import { ENTITY_FIELD_TYPES } from './entities.ts';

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
  /** 위험 점수 모델(constants.json `scores`, §4.23). */
  readonly scores: Readonly<Record<string, Json>>;
}

/**
 * 목 전용 예제(J18): 팩에 아직 없는 모양을 화면에서 확인하려고 더하는 위젯. 실제 콘텐츠가 아니다.
 * - `mock.traffic_inout_baseline`: 기준선이 있는 거울 차트(README §4.22 "mirror_area는 위·아래 띠 하나씩") — 팩 `ddos.traffic_inout`에 `baseline`을 단 것.
 *   보안 관제 DDoS 탭 맨 아래에 놓는다.
 */
/** 화면(보기가 있으면 그 보기) 배치 맨 아래에 자리를 더한다(목 전용). 화면·위젯이 없으면 아무것도 하지 않는다. */
function appendSlot(boards: Record<string, Json>, widgets: Record<string, Json>, boardId: string, viewId: string | null, widget: string, w: number, h: number): void {
  const board = boards[boardId];
  if (board === undefined || widgets[widget] === undefined) return;
  const append = (layout: unknown): unknown => {
    if (!isRecord(layout)) return layout;
    const items = list(layout['items']).filter(isRecord);
    if (items.some((item) => item['widget'] === widget)) return layout;
    const bottom = Math.max(0, ...items.map((item) => Number(item['y']) + Number(item['h'])));
    return { ...layout, items: [...items, { widget, x: 0, y: bottom, w, h }] };
  };
  boards[boardId] =
    viewId === null
      ? { ...board, layout: append(board['layout']) }
      : { ...board, views: list(board['views']).filter(isRecord).map((view) => (view['id'] === viewId ? { ...view, layout: append(view['layout']) } : view)) };
}

/**
 * S12 목 예제(J19): 팩에 아직 없는 S12 모양(A 후속)을 화면에서 보려고 명세 예제를 자리 끝에 놓는다 — 되돌아보기·within_range(처음 나온 공격명),
 * 꼬리표(스캔·훑기 출발지), 사건 띠(IP 옆 패널·조사), 원천 entities(처음 본 출발지 — README §4.30 예, `mock.new_sources`).
 */
function s12Examples(widgets: Record<string, Json>, boards: Record<string, Json>): void {
  widgets['mock.new_sources'] = {
    version: 'v0',
    id: 'mock.new_sources',
    spec_ref: 'NW4',
    title: '처음 본 출발지(목 예제)',
    question: '이 기간에 처음 본 출발지 IP는? (개체 상태 표, 날 단위)',
    group: 'integrated',
    device_types: ['NGFW', 'IPS'],
    source: {
      kind: 'stats',
      from: 'entities',
      filter: [
        { op: 'eq', field: 'entity_kind', value: { type: 'string', value: 'src_ip' } },
        { op: 'eq', field: 'category', value: { type: 'string', value: 'threat' } },
      ],
      aggregation: {
        kind: 'group_by',
        fields: ['entity_ip'],
        metrics: [
          { op: 'min', field: 'entity_first_seen', alias: 'first_seen' },
          { op: 'sum', field: 'entity_events' },
          { op: 'distinct_count', field: 'device_type', alias: 'device_types' },
        ],
        sort: [{ key: 'first_seen', order: 'desc' }],
        limit: 100,
      },
    },
    basis: 'rollup',
    viz: {
      kind: 'top_table',
      columns: [
        { column: 'entity_ip', label: '출발지' },
        { column: 'first_seen', label: '처음 본 시각', unit: 'timestamp' },
        { column: 'sum_entity_events', label: '건수', unit: 'count', bar: true },
        { column: 'device_types', label: '장비 유형 수', unit: 'count' },
      ],
      row_filter: { column: 'first_seen', within_range: true },
    },
    drilldown: { target: { screen: 'search' }, pass: [] },
  };
  appendSlot(boards, widgets, 'dashboard.overview', 'all', 'mock.new_sources', 12, 5);
  appendSlot(boards, widgets, 'dashboard.overview', 'ips', 'ips.first_seen_signatures', 12, 5);
  appendSlot(boards, widgets, 'monitor.security', 'firewall', 'fw.scan_sources', 12, 5);
  appendSlot(boards, widgets, 'entity.ip', null, 'entity.ip_event_strip', 12, 3);
  appendSlot(boards, widgets, 'analysis.target', null, 'entity.ip_event_strip', 12, 3);
}

function mockExamples(widgets: Record<string, Json>, boards: Record<string, Json>): void {
  s12Examples(widgets, boards);
  const base = widgets['ddos.traffic_inout'];
  const board = boards['monitor.security'];
  if (base === undefined || board === undefined) return;
  const id = 'mock.traffic_inout_baseline';
  const viz = isRecord(base['viz']) ? base['viz'] : {};
  widgets[id] = {
    ...base,
    id,
    title: '인/아웃바운드 트래픽 — 평소 범위(목 예제)',
    viz: { ...viz, delta_polarity: 'neutral', baseline: { weeks: 4, k: 3, last_week: true } },
  };
  boards['monitor.security'] = {
    ...board,
    views: list(board['views']).filter(isRecord).map((view) => {
      if (view['id'] !== 'ddos' || !isRecord(view['layout'])) return view;
      const items = list(view['layout']['items']).filter(isRecord);
      const bottom = Math.max(0, ...items.map((item) => Number(item['y']) + Number(item['h'])));
      return { ...view, layout: { ...view['layout'], items: [...items, { widget: id, x: 0, y: bottom, w: 12, h: 5 }] } };
    }),
  };
}

/** 팩 + S11 예제(위 머리말 규칙). */
export function overlayExamples(pack: Omit<PackParts, 'entities' | 'scores'> & { readonly entities?: Readonly<Record<string, Json>>; readonly scores?: Readonly<Record<string, Json>> }): PackParts {
  const widgets: Record<string, Json> = { ...pack.widgets };
  for (const example of readDir('widgets')) {
    const id = String(example['id']);
    if (widgets[id] === undefined) widgets[id] = example;
  }
  const boards: Record<string, Json> = { ...pack.boards };
  for (const example of readDir('boards')) {
    const presentation = str(example['presentation']);
    if (presentation === null || presentation === 'page') continue;
    if (boards[String(example['id'])] === undefined || str(boards[String(example['id'])]?.['presentation']) !== presentation) boards[String(example['id'])] = example;
  }
  mockExamples(widgets, boards);
  const constants = JSON.parse(readFileSync(resolve(EXAMPLES, 'constants.json'), 'utf8')) as Json;
  const entities = pack.entities ?? (isRecord(constants['entities']) ? (constants['entities'] as Record<string, Json>) : {});
  // 점수 모델: 팩(A17b부터 `scores`)이 원본, 없으면(옛 팩) 예제.
  const scores = pack.scores ?? (isRecord(constants['scores']) ? (constants['scores'] as Record<string, Json>) : {});
  return { constants: pack.constants, widgets, boards, entities, scores };
}

// --- 펼치기 ---------------------------------------------------------------------------------------------------
//
// 규칙은 server(H16 `WidgetInteractions`·`ContentBoards`)와 같게 둔다 — 명세상 server가 원본이고 목은 따라간다(J17에서 대조).

/** 필드의 원래 타입: 레코드 레지스트리 → 원천 attacks 순(server `registry.find(name).or(AttackSource)`와 같다). */
function rawTypeOf(field: string): string | null {
  return FIELDS_BY_NAME.get(field)?.descriptor.type ?? ATTACK_FIELD_TYPES.get(field) ?? ENTITY_FIELD_TYPES.get(field) ?? null;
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
function lookupType(field: string, from: unknown): string | null {
  if (from === 'attacks') return ATTACK_FIELD_TYPES.get(field) ?? null;
  if (from === 'entities') return ENTITY_FIELD_TYPES.get(field) ?? null;
  return FIELDS_BY_NAME.get(field)?.descriptor.type ?? null;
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
  const from = source['from'];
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
    const type = lookupType(name, from);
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
