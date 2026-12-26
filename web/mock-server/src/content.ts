/**
 * 콘텐츠 API 목 (spec/openapi/content.yaml — `GET /api/v1/content/boards`, `GET /api/v1/content/boards/{id}`).
 *
 * 원천은 A13의 묶음 생성물 `schema/gen/json/content-pack.json`이다(손으로 쓴 두 번째 화면 목록을 두지 않는다). server(H14)가 할
 * **펼치기**(spec/content/README.md §4.1)를 같은 규칙으로 한다:
 * 1. 장비 유형 이름 → 코드, 모듈 키 → `module_id` 코드(사전).
 * 2. `{"const_ref": …}` → 상수의 IR 노드.
 * 3. §4.2의 정적 부분(화면 `device_types` → 화면 `filter` → 위젯 `scope` → 위젯 `source.filter`)을 이 순서로 `and` 하나로 합친다.
 * 4. 사용 가능 여부: `requires`·질의가 쓰는 IR 지표(`ir.metric.<op>`)가 목 시나리오의 "못 하는 기능"에 있으면 `capability_missing`,
 *    질의·그리는 법이 쓰는 필드가 목의 필드 목록에 없으면 `field_missing`. 화면의 `enabled`는 목 장비 대장(삭제되지 않은 장비의 유형)에서.
 *
 * 펼친 모양은 content.yaml `Board`·`BoardSummary`이고 적합성 테스트가 명세로 검사한다.
 */
import { readFileSync } from 'node:fs';
import { createHash } from 'node:crypto';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import type { ContentComponents } from '@web/api-client';
import { CATALOG_FIELDS, MAPPED_MODULES, dictionary } from './catalog.ts';
import { ATTACK_FIELDS } from './attacks.ts';
import { ENTITY_FIELDS } from './entities.ts';
import { KNOWN_FIELDS } from './log-store.ts';
import { badRequest, notFound } from './problems.ts';
import { boardFilterFields, entityDefs, interactionOf, overlayExamples, type EntityDef } from './content-ia.ts';

type Board = ContentComponents['schemas']['Board'];
type BoardSummary = ContentComponents['schemas']['BoardSummary'];
type BoardListResponse = ContentComponents['schemas']['BoardListResponse'];
type Widget = ContentComponents['schemas']['Widget'];
type WidgetSource = ContentComponents['schemas']['WidgetSource'];
type WidgetDrilldown = ContentComponents['schemas']['WidgetDrilldown'];
type DeviceTypeRef = ContentComponents['schemas']['DeviceTypeRef'];
type MenuSection = ContentComponents['schemas']['MenuSection'];
type DeviceStatusQuery = ContentComponents['schemas']['DeviceStatusWidgetSource']['query'];
type AlertsWidgetSource = ContentComponents['schemas']['AlertsWidgetSource'];

/** IR이 아닌 원천(장비 상태 §4.13, 알람 §4.35, 장비 끊긴 시간 H39, 기간 알람 요약 §4.36) — 화면 조건·인자·알약을 받지 않는다. */
function notIr(kind: unknown): boolean {
  return kind === 'device_status' || kind === 'alerts' || kind === 'device_outages' || kind === 'alert_summary';
}

/** 열린 알람(README §4.35 — `handling_state`를 생략하면). server ContentBoards.alertsSource와 같은 규칙. */
const OPEN_ALERT_STATES: AlertsWidgetSource['queries'][number]['handling_state'] = ['new', 'acknowledged', 'assigned'];

/** 알람 원천을 content.yaml `AlertsWidgetSource`로: 룰마다 요청 하나(없으면 하나), `rule_kind` → API `kind`. */
function alertsSource(source: Json): AlertsWidgetSource {
  const states = Array.isArray(source['handling_state']) ? (source['handling_state'] as typeof OPEN_ALERT_STATES) : OPEN_ALERT_STATES;
  const rules = Array.isArray(source['rule_ids']) ? source['rule_ids'].map(String) : [];
  const base = {
    handling_state: states,
    ...(typeof source['condition_state'] === 'string' ? { condition_state: source['condition_state'] as 'active' | 'cleared' } : {}),
    ...(Array.isArray(source['severity']) ? { severity: source['severity'] as NonNullable<AlertsWidgetSource['queries'][number]['severity']> } : {}),
    ...(Array.isArray(source['rule_kind']) ? { kind: source['rule_kind'] as NonNullable<AlertsWidgetSource['queries'][number]['kind']> } : {}),
  };
  return {
    kind: 'alerts',
    queries: rules.length === 0 ? [base] : rules.map((rule) => ({ ...base, rule_id: rule })),
    sort: source['sort'] === 'last_at' || source['sort'] === 'first_at' ? source['sort'] : 'severity',
    range: source['range'] === 'board' ? 'board' : 'none',
    limit: Number(source['limit']),
  };
}
type AvailabilityReason = ContentComponents['schemas']['WidgetAvailability']['reasons'][number];
type LayoutItem = ContentComponents['schemas']['LayoutItem'];
type BoardView = ContentComponents['schemas']['BoardView'];
type EntityListResponse = ContentComponents['schemas']['EntityListResponse'];
type Presentation = ContentComponents['schemas']['Presentation'];
type WidgetInput = ContentComponents['schemas']['WidgetInput'];
type WidgetDeviceTypes = ContentComponents['schemas']['WidgetDeviceTypes'];

type Json = Record<string, unknown>;
type IrNode = Json;

const here = dirname(fileURLToPath(import.meta.url));
const PACK_PATH = resolve(here, '../../../schema/gen/json/content-pack.json');

/** content.yaml `BoardListResponse` 정렬: 구역 순서. */
const SECTION_ORDER: readonly MenuSection[] = ['dashboard', 'monitor', 'analysis', 'report'];

interface ContentPack {
  readonly pack_version: string;
  readonly constants: Readonly<Record<string, { readonly filter: IrNode; readonly title?: string }>>;
  readonly widgets: Readonly<Record<string, Json>>;
  readonly boards: Readonly<Record<string, Json>>;
  /** 개체 사전(S11-IA, constants.json `entities`). 없으면 빈 사전. */
  readonly entities?: Readonly<Record<string, Json>>;
  /** 위험 점수 모델(S11, constants.json `scores`). */
  readonly scores?: Readonly<Record<string, Json>>;
}

/** 팩 + S11-IA 새 모양 예제(content-ia.ts — A18 전까지 목이 새 모양을 보이려고). */
/** 읽은 팩 기억 — 파일·예제를 상태마다 다시 읽지 않는다(J20). 펼친 팩은 읽기만 한다. */
let packCache: ContentPack | null = null;

function loadPack(): ContentPack {
  packCache ??= readPack();
  return packCache;
}

function readPack(): ContentPack {
  const raw = JSON.parse(readFileSync(PACK_PATH, 'utf8')) as Json;
  const overlaid = overlayExamples({
    constants: (raw['constants'] ?? {}) as ContentPack['constants'],
    widgets: (raw['widgets'] ?? {}) as ContentPack['widgets'],
    boards: (raw['boards'] ?? {}) as ContentPack['boards'],
    ...(isRecord(raw['entities']) ? { entities: raw['entities'] as Record<string, Json> } : {}),
    ...(isRecord(raw['scores']) ? { scores: raw['scores'] as Record<string, Json> } : {}),
  });
  return { pack_version: String(raw['pack_version']), ...overlaid };
}

function isRecord(value: unknown): value is Json {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function list(value: unknown): readonly unknown[] {
  return Array.isArray(value) ? value : [];
}

function str(value: unknown): string | null {
  return typeof value === 'string' ? value : null;
}

/** 장비 유형 이름 → 사전 항목. 모르는 이름은 `null`(생성기 V2가 막으므로 오지 않는다). */
/** content.yaml `ViewBadge`(기본값을 채운 것) — 보기 badge·탭 보드 badge 공통. */
function badgeOut(badge: Json): NonNullable<BoardView['badge']> {
  return {
    widget: String(badge['widget']),
    tone: badge['tone'] as NonNullable<BoardView['badge']>['tone'],
    range: str(badge['range']),
    refresh_s: typeof badge['refresh_s'] === 'number' ? badge['refresh_s'] : 30,
    when: badge['when'] === 'outside_baseline' ? 'outside_baseline' : 'nonzero',
  };
}

function deviceTypeRef(name: string): DeviceTypeRef | null {
  const entry = dictionary('device_type')?.entries.find((candidate) => candidate.label === name);
  if (entry === undefined) return null;
  return { code: Number(entry.code), name: entry.label, display_name: entry.display_name ?? entry.label };
}

function moduleCode(key: string): number | null {
  const entry = dictionary('module_id')?.entries.find((candidate) => candidate.source_key === key || candidate.label === key);
  return entry === undefined ? null : Number(entry.code);
}

/** 위젯 `source.from`(S8). `records`·없음이면 `null`(IR `source`를 생략한다 = records). */
function fromOf(source: Json): string | null {
  const from = str(source['from']);
  return from === null || from === 'records' ? null : from;
}

/**
 * 위젯이 쓸 수 있는 필드(V3, README §4.10): `from: attacks`면 sources.json 목록, 아니면 공통 + `scope.category` 카테고리 필드 + `scope.module` 장비 칸.
 */
function usableFields(widget: Json, query?: Json): ReadonlySet<string> {
  const source = query ?? (isRecord(widget['source']) ? widget['source'] : {});
  if (fromOf(source) === 'attacks') return ATTACK_FIELDS;
  if (fromOf(source) === 'entities') return ENTITY_FIELDS;
  // 보조 질의는 자기 scope(없으면 위젯 scope, README §4.21).
  const scope = query !== undefined && isRecord(query['scope']) ? query['scope'] : isRecord(widget['scope']) ? widget['scope'] : {};
  const category = str(scope['category']);
  const moduleKey = str(scope['module']);
  const moduleLabel = moduleKey === null ? null : (dictionary('module_id')?.entries.find((entry) => entry.source_key === moduleKey || entry.label === moduleKey)?.label ?? null);
  return new Set(
    CATALOG_FIELDS.filter(
      (field) =>
        field.descriptor.tier === 'common' ||
        (field.descriptor.tier === 'category' && category !== null && field.categories.includes(category)) ||
        (field.descriptor.tier === 'device' && moduleLabel !== null && field.modules.includes(moduleLabel)),
    ).map((field) => field.descriptor.name),
  );
}

/** §4.2: 하나도 없으면 `null`, 하나면 그 노드, 여럿이면 `and`. */
export function andOf(nodes: readonly IrNode[]): IrNode | null {
  if (nodes.length === 0) return null;
  if (nodes.length === 1) return nodes[0] ?? null;
  return { op: 'and', nodes: [...nodes] };
}

/** 콘텐츠 조건 목록(상수 참조 섞임) → IR 노드 목록. */
function resolveConditions(items: unknown, pack: ContentPack): IrNode[] {
  return list(items).flatMap((item) => {
    if (!isRecord(item)) return [];
    const ref = str(item['const_ref']);
    if (ref === null) return [item];
    const constant = pack.constants[ref];
    return constant === undefined ? [] : [constant.filter];
  });
}

function scopeConditions(scope: unknown): IrNode[] {
  if (!isRecord(scope)) return [];
  const nodes: IrNode[] = [];
  const category = str(scope['category']);
  if (category !== null) nodes.push({ op: 'eq', field: 'category', value: { type: 'string', value: category } });
  const deviceType = str(scope['device_type']);
  const ref = deviceType === null ? null : deviceTypeRef(deviceType);
  if (ref !== null) nodes.push({ op: 'eq', field: 'device_type', value: { type: 'int64', value: ref.code } });
  const module = str(scope['module']);
  const code = module === null ? null : moduleCode(module);
  if (code !== null) nodes.push({ op: 'eq', field: 'module_id', value: { type: 'int64', value: code } });
  return nodes;
}

/** IR 조각 안의 필드 이름과 지표 연산을 모은다(사용 가능 여부 판단용). */
function collectUses(node: unknown, fields: Set<string>, ops: Set<string>): void {
  if (Array.isArray(node)) {
    for (const child of node) collectUses(child, fields, ops);
    return;
  }
  if (!isRecord(node)) return;
  for (const [key, value] of Object.entries(node)) {
    if (key === 'field' && typeof value === 'string') {
      fields.add(value);
    } else if (key === 'fields' || key === 'group_by') {
      for (const name of list(value)) {
        if (typeof name === 'string') fields.add(name);
      }
    } else if (key === 'op' && typeof value === 'string') {
      if (['min', 'max', 'avg'].includes(value)) ops.add(value);
    } else {
      collectUses(value, fields, ops);
    }
  }
}

export interface ContentContext {
  /** 테넌트에 등록된(삭제되지 않은) 장비의 유형 코드. */
  readonly registeredTypeCodes: ReadonlySet<number>;
  /** 지금 못 하는 기능(`store.category.metrics`, `ir.metric.min` …). */
  readonly unavailable: ReadonlySet<string>;
}

export class ContentCatalog {
  private readonly pack: ContentPack;
  private readonly defs: readonly EntityDef[];

  constructor(pack: ContentPack = loadPack()) {
    this.pack = pack;
    this.defs = entityDefs(pack.entities ?? {});
  }

  /** 개체 사전(content.yaml `EntityListResponse`, README §4.19): `order` → 종류 이름. `page`가 없으면 `drawer`. */
  entities(): EntityListResponse {
    const items = Object.entries(this.pack.entities ?? {})
      .map(([kind, entry]) => ({
        kind,
        title: str(entry['title']) ?? kind,
        type: entry['type'] as EntityListResponse['items'][number]['type'],
        fields: list(entry['fields']).map(String),
        drawer: String(entry['drawer']),
        page: str(entry['page']) ?? String(entry['drawer']),
        order: typeof entry['order'] === 'number' ? entry['order'] : 0,
      }))
      .sort((a, b) => a.order - b.order || a.kind.localeCompare(b.kind));
    return { pack_version: this.pack.pack_version, items: items.slice(0, 16) };
  }

  /**
   * 응답 ETag: 팩 버전 + 등록 장비 유형 집합 + 못 하는 기능(content.yaml "캐시"). 불투명 값이다.
   */
  etag(context: ContentContext): string {
    const parts = [this.pack.pack_version, [...context.registeredTypeCodes].sort((a, b) => a - b).join(','), [...context.unavailable].sort().join(',')];
    return `"${createHash('sha256').update(parts.join('|')).digest('hex').slice(0, 32)}"`;
  }

  list(menu: string | null, context: ContentContext): BoardListResponse {
    if (menu !== null && !SECTION_ORDER.includes(menu as MenuSection)) {
      throw badRequest(`menu는 ${SECTION_ORDER.join('·')} 중 하나다.`, [{ pointer: '/menu', reason: '모르는 값' }]);
    }
    const items = Object.values(this.pack.boards)
      .map((board) => this.summary(board, context))
      .filter((summary) => menu === null || summary.menu?.section === menu)
      .sort(compareSummaries);
    return { pack_version: this.pack.pack_version, items };
  }

  get(id: string, context: ContentContext): Board {
    const board = Object.hasOwn(this.pack.boards, id) ? this.pack.boards[id] : undefined;
    if (board === undefined) throw notFound(`콘텐츠 화면 ${id.slice(0, 128)}`);
    const summary = this.summary(board, context);
    const boardRefresh = typeof board['refresh_s'] === 'number' ? board['refresh_s'] : 0;
    const time = isRecord(board['time']) ? board['time'] : {};
    const widgets: Record<string, Widget> = {};
    const rawUsed = new Map<string, Json>();
    const use = (widgetId: string): Json => {
      const raw = this.pack.widgets[widgetId] ?? {};
      if (widgets[widgetId] === undefined) {
        widgets[widgetId] = this.widget(raw, board, context);
        rawUsed.set(widgetId, raw);
      }
      return raw;
    };
    const expandItems = (layout: unknown, defaultRefresh: number): LayoutItem[] =>
      list(isRecord(layout) ? layout['items'] : []).filter(isRecord).map((item) => {
        const widgetId = String(item['widget']);
        const raw = use(widgetId);
        const refresh =
          typeof item['refresh_s'] === 'number' ? item['refresh_s'] : typeof raw['refresh_s'] === 'number' ? raw['refresh_s'] : defaultRefresh;
        const paramFields = this.paramFields(board, raw, item);
        return {
          widget: widgetId,
          x: Number(item['x']),
          y: Number(item['y']),
          w: Number(item['w']),
          h: Number(item['h']),
          refresh_s: refresh,
          global: item['global'] === true,
          ...(paramFields === null ? {} : { param_fields: paramFields }),
        };
      });

    const presentation = (str(board['presentation']) ?? 'page') as Presentation;
    const rawViews = list(board['views']).filter(isRecord).sort((a, b) => Number(a['order']) - Number(b['order']));
    const views: BoardView[] = rawViews.map((view) => {
      const types = list(view['device_types'])
        .map((name) => (typeof name === 'string' ? deviceTypeRef(name) : null))
        .filter((ref): ref is DeviceTypeRef => ref !== null);
      const integrated = view['group'] === 'integrated';
      // SC2-D16: 유형 보기는 목록 중 하나라도 등록 장비가 있으면 보인다. 통합 보기 = 화면 enabled.
      const enabled = integrated ? summary.enabled : types.some((ref) => context.registeredTypeCodes.has(ref.code));
      const refresh = typeof view['refresh_s'] === 'number' ? view['refresh_s'] : boardRefresh;
      const badge = isRecord(view['badge']) ? view['badge'] : null;
      if (badge !== null) use(String(badge['widget']));
      return {
        id: String(view['id']),
        label: String(view['label']),
        group: integrated ? 'integrated' : 'device_type',
        device_types: integrated ? [] : types,
        order: Number(view['order']),
        enabled,
        disabled_reason: enabled ? null : 'no_registered_device',
        refresh_s: refresh,
        badge: badge === null ? null : badgeOut(badge),
        layout: { columns: 12, items: expandItems(view['layout'], refresh) },
      };
    });
    const items = views.length > 0 ? (views[0]?.layout.items ?? []) : expandItems(board['layout'], boardRefresh);
    // J39 탭 보드의 머리 숫자(README §4.34): 위젯은 배치에 없어도 펼친다(보기 badge와 같다).
    const rawBadge = isRecord(board['badge']) ? board['badge'] : null;
    if (rawBadge !== null) use(String(rawBadge['widget']));

    // 알약 필드(README §4.20): 화면 전체 = 위젯 동작 칸 + 개체 필드, 자리마다 = 그중 위젯 범위에서 쓸 수 있는 것.
    const filterFields = boardFilterFields(
      [...rawUsed.keys()].flatMap((widgetId) => {
        const interaction = widgets[widgetId]?.interaction;
        return interaction === undefined ? [] : [interaction];
      }),
      this.defs,
    );
    const withFields = (item: LayoutItem): LayoutItem => {
      const raw = rawUsed.get(item.widget) ?? {};
      const source = isRecord(raw['source']) ? raw['source'] : {};
      const usable = usableFields(raw);
      const names = filterFields.map((entry) => entry.field);
      // S11 보조 질의마다 알약·인자 필드(README §4.21, content.yaml `LayoutItem.input_fields`): 범위만 그 질의의 scope.
      const inputs = list(source['inputs']).filter(isRecord);
      // `ignore_params`는 모든 질의에 같다(§4.21). 펼친 자리에는 원래 칸이 없어 원천의 빈 param_fields로 읽는다(목 어림).
      const ignored = new Set(Object.entries(item.param_fields ?? {}).filter(([, fields]) => fields.length === 0).map(([name]) => name));
      const inputFields =
        inputs.length === 0
          ? null
          : Object.fromEntries(
              inputs.map((input) => {
                const scoped = usableFields(raw, input);
                const params = Object.fromEntries(
                  list(board['params'])
                    .filter(isRecord)
                    .map((param) => [String(param['name']), ignored.has(String(param['name'])) ? [] : list(param['fields']).map(String).filter((field) => scoped.has(field))]),
                );
                return [String(input['id']), { filter_fields: names.filter((field) => scoped.has(field)), param_fields: params }];
              }),
            );
      return {
        ...item,
        filter_fields: notIr(source['kind']) ? [] : names.filter((field) => usable.has(field)),
        ...(inputFields === null ? {} : { input_fields: inputFields }),
      };
    };
    const viewsOut = views.map((view) => ({ ...view, layout: { columns: 12 as const, items: view.layout.items.map(withFields) } }));

    return {
      pack_version: this.pack.pack_version,
      ...summary,
      presentation,
      ...(viewsOut.length > 0 ? { views: viewsOut } : {}),
      badge: rawBadge === null ? null : badgeOut(rawBadge),
      filter_fields: filterFields,
      spec_ref: str(board['spec_ref']),
      device_selector: board['device_selector'] === true,
      time: {
        default_range: String(time['default_range']),
        ranges: list(time['ranges']).map(String),
        max_range: str(time['max_range']),
      },
      refresh_s: boardRefresh,
      params: list(board['params'])
        .filter(isRecord)
        .map((param) => ({
          name: String(param['name']),
          label: str(param['label']) ?? String(param['name']),
          type: param['type'] as Board['params'][number]['type'],
          fields: list(param['fields']).map(String),
          required: param['required'] === true,
        })),
      layout: { columns: 12, items: (viewsOut[0]?.layout.items ?? items).map(withFields) },
      widgets,
    };
  }

  /**
   * 자리마다 화면 인자를 붙일 필드(S8, README §4.10): 인자 `fields` 중 위젯 범위에서 쓸 수 있는 것(원래 순서), 자리의 `ignore_params`면 빈 목록.
   * 장비 상태 원천이거나 화면에 인자가 없으면 `null`(칸을 뺀다).
   */
  private paramFields(board: Json, widget: Json, item: Json): Record<string, string[]> | null {
    const params = list(board['params']).filter(isRecord);
    const source = isRecord(widget['source']) ? widget['source'] : {};
    if (params.length === 0 || notIr(source['kind'])) return null;
    const ignored = new Set(list(item['ignore_params']).map(String));
    const usable = usableFields(widget);
    const out: Record<string, string[]> = {};
    for (const param of params) {
      const name = String(param['name']);
      out[name] = ignored.has(name) ? [] : list(param['fields']).map(String).filter((field) => usable.has(field));
    }
    return out;
  }

  private summary(board: Json, context: ContentContext): BoardSummary {
    const menu = isRecord(board['menu']) ? board['menu'] : null;
    const deviceTypes = list(board['device_types'])
      .map((name) => (typeof name === 'string' ? deviceTypeRef(name) : null))
      .filter((ref): ref is DeviceTypeRef => ref !== null);
    // SC-D4: 장비 유형이 있는 화면은 그 유형의 등록 장비가 하나라도 있어야 켜진다.
    const enabled = deviceTypes.length === 0 || deviceTypes.some((ref) => context.registeredTypeCodes.has(ref.code));
    return {
      presentation: (str(board['presentation']) ?? 'page') as Presentation,
      id: String(board['id']),
      title: String(board['title']),
      description: str(board['description']),
      menu:
        menu === null
          ? null
          : {
              section: menu['section'] as MenuSection,
              order: Number(menu['order']),
              label: str(menu['label']) ?? String(board['title']),
              // J39 탭 보드(README §4.34). 통합 탭에는 글자가 없다(화면이 "통합").
              tab: str(menu['tab']),
              tab_label: str(menu['tab']) === null || menu['tab'] === 'overview' ? null : str(menu['tab_label']),
            },
      device_types: deviceTypes,
      enabled,
      disabled_reason: enabled ? null : 'no_registered_device',
    };
  }

  /** §4.2 1~4번(화면 유형 → 화면 조건 → 질의 scope → 질의 조건)을 합친 정적 조건. 보조 질의도 같은 규칙(§4.21). */
  private staticFilter(board: Json, scope: unknown, filter: unknown): IrNode | null {
    return andOf([
      ...(list(board['device_types']).length > 0
        ? [
            {
              op: 'in',
              field: 'device_type',
              values: list(board['device_types'])
                .map((name) => (typeof name === 'string' ? deviceTypeRef(name) : null))
                .filter((ref): ref is DeviceTypeRef => ref !== null)
                .map((ref) => ({ type: 'int64', value: ref.code })),
            },
          ]
        : []),
      ...resolveConditions(board['filter'], this.pack),
      ...scopeConditions(scope),
      ...resolveConditions(filter, this.pack),
    ]);
  }

  /** 보조 질의 펼치기(content.yaml `WidgetInput`, README §4.21). */
  private inputs(raw: Json, board: Json): WidgetInput[] {
    const source = isRecord(raw['source']) ? raw['source'] : {};
    return list(source['inputs'])
      .filter(isRecord)
      .map((input) => {
        const scope = isRecord(input['scope']) ? input['scope'] : raw['scope'];
        const filter = this.staticFilter(board, scope, input['filter']);
        const from = fromOf(input);
        const kind = input['kind'] === 'search' ? 'search' : 'stats';
        const request: Json =
          kind === 'search'
            ? {
                version: 'v0',
                ...(from === null ? {} : { source: from }),
                ...(filter === null ? {} : { filter }),
                ...(input['sort'] === undefined ? {} : { sort: input['sort'] }),
                limit: input['limit'],
                ...(input['fields'] === undefined ? {} : { fields: input['fields'] }),
              }
            : { version: 'v0', ...(from === null ? {} : { source: from }), ...(filter === null ? {} : { filter }), aggregation: input['aggregation'] };
        return {
          id: String(input['id']),
          kind,
          request,
          auto_interval: input['auto_interval'] === true,
          then: list(input['then']).filter(isRecord) as WidgetInput['then'],
          bind: list(input['bind']).filter(isRecord).map((bind) => ({ param: String(bind['param']), field: String(bind['field']) })),
          time: isRecord(input['time']) ? (input['time'] as NonNullable<WidgetInput['time']>) : null,
        };
      });
  }

  /**
   * 카드 장비 유형 칩(README §4.27, server H17 `chips`와 같은 규칙): 선언(선언 순서) → 질의(모든 질의의 **펼친 정적 조건** — 화면 `device_types`
   * 포함 — 맨 위 노드와 맨 위 `and` 자식의 `device_type` `eq`·`in`) → 범위(모듈이 있으면 그 모듈의 장비 유형, 없으면 카테고리를 매핑한
   * 장비 유형) → 없음. 질의·범위 단계는 사전 순서. 사전에 없는 코드는 빠지고, 그래서 비면 다음 단계.
   */
  private deviceTypes(raw: Json, board: Json, context: ContentContext): WidgetDeviceTypes {
    const source = isRecord(raw['source']) ? raw['source'] : {};
    const queries: Json[] = [{ ...source, scope: raw['scope'] }, ...list(source['inputs']).filter(isRecord).map((input) => ({ ...input, scope: input['scope'] ?? raw['scope'] }))];
    const entries = dictionary('device_type')?.entries ?? [];
    const item = (code: number): WidgetDeviceTypes['items'][number] | null => {
      const entry = entries.find((candidate) => Number(candidate.code) === code);
      return entry === undefined ? null : { code, name: entry.label, display_name: entry.display_name ?? entry.label, registered: context.registeredTypeCodes.has(code) };
    };
    // 사전 순서로 고른다(server `known`).
    const known = (codes: ReadonlySet<number>): WidgetDeviceTypes['items'] =>
      entries.flatMap((entry) => (codes.has(Number(entry.code)) ? [item(Number(entry.code))].filter((value): value is NonNullable<typeof value> => value !== null) : []));
    const declared = list(raw['device_types']).flatMap((name) => {
      const ref = typeof name === 'string' ? deviceTypeRef(name) : null;
      const chip = ref === null ? null : item(ref.code);
      return chip === null ? [] : [chip];
    });
    if (declared.length > 0) return { source: 'declared', items: declared };
    const queryCodes = new Set<number>();
    const categoryCodes = new Set<number>();
    for (const query of queries) {
      const filter = this.staticFilter(board, query['scope'], query['filter']);
      const nodes = filter === null ? [] : filter['op'] === 'and' ? list(filter['nodes']).filter(isRecord) : [filter];
      for (const node of nodes) {
        if (node['field'] !== 'device_type' || (node['op'] !== 'eq' && node['op'] !== 'in')) continue;
        for (const literal of node['op'] === 'eq' ? [node['value']] : list(node['values'])) {
          const value = isRecord(literal) ? Number(literal['value']) : NaN;
          if (Number.isInteger(value)) queryCodes.add(value);
        }
      }
      if (fromOf(query) !== null) continue;
      const scope = isRecord(query['scope']) ? query['scope'] : {};
      const moduleKey = str(scope['module']);
      const module = moduleKey === null ? undefined : MAPPED_MODULES.find((candidate) => candidate.code === moduleCode(moduleKey));
      const codes = module !== undefined ? module.deviceTypes : typeof scope['category'] === 'string' ? MAPPED_MODULES.filter((candidate) => candidate.category === scope['category']).flatMap((candidate) => candidate.deviceTypes) : [];
      for (const code of codes) categoryCodes.add(code);
    }
    const fromQuery = known(queryCodes);
    if (fromQuery.length > 0) return { source: 'query', items: fromQuery };
    const fromCategory = known(categoryCodes);
    if (fromCategory.length > 0) return { source: 'category', items: fromCategory };
    return { source: 'none', items: [] };
  }

  private widget(raw: Json, board: Json, context: ContentContext): Widget {
    const source = isRecord(raw['source']) ? raw['source'] : {};
    const kind = str(source['kind']);
    const staticFilter = andOf([
      ...(list(board['device_types']).length > 0
        ? [
            {
              op: 'in',
              field: 'device_type',
              values: list(board['device_types'])
                .map((name) => (typeof name === 'string' ? deviceTypeRef(name) : null))
                .filter((ref): ref is DeviceTypeRef => ref !== null)
                .map((ref) => ({ type: 'int64', value: ref.code })),
            },
          ]
        : []),
      ...resolveConditions(board['filter'], this.pack),
      ...scopeConditions(raw['scope']),
      ...resolveConditions(source['filter'], this.pack),
    ]);

    let expanded: WidgetSource;
    if (kind === 'search') {
      expanded = {
        kind: 'search',
        request: {
          version: 'v0',
          ...(fromOf(source) === null ? {} : { source: fromOf(source) }),
          ...(staticFilter === null ? {} : { filter: staticFilter }),
          ...(source['sort'] === undefined ? {} : { sort: source['sort'] }),
          limit: source['limit'],
          ...(source['fields'] === undefined ? {} : { fields: source['fields'] }),
        },
      };
    } else if (kind === 'alerts') {
      expanded = alertsSource(source);
    } else if (kind === 'alert_summary') {
      // FX12(§4.36): 기간 알람 요약 — 화면이 기간·보기의 유형을 더한다(content.yaml AlertSummaryWidgetSource).
      expanded = {
        kind: 'alert_summary',
        query: Array.isArray(source['rule_kind']) ? { kind: source['rule_kind'] as ('realtime' | 'periodic' | 'health')[] } : {},
        compare: source['compare'] === 'previous_period' ? 'previous_period' : 'none',
      };
    } else if (kind === 'device_outages') {
      // H39: 장비 끊긴 시간 — 화면이 기간·보기의 유형을 더한다(content.yaml DeviceOutagesWidgetSource).
      expanded = { kind: 'device_outages', query: { limit: Number(source['limit']) } };
    } else if (kind === 'device_status') {
      expanded = {
        kind: 'device_status',
        query: {
          ...(typeof source['state'] === 'string' ? { state: source['state'] as NonNullable<DeviceStatusQuery['state']> } : {}),
          limit: Number(source['limit']),
        },
      };
    } else {
      expanded = {
        kind: 'stats',
        request: {
          version: 'v0',
          ...(fromOf(source) === null ? {} : { source: fromOf(source) }),
          ...(staticFilter === null ? {} : { filter: staticFilter }),
          aggregation: source['aggregation'],
        },
        auto_interval: source['auto_interval'] === true,
        compare: source['compare'] === 'previous_period' ? 'previous_period' : 'none',
      };
    }
    // S11 보조 질의·then·bind·time(README §4.21) — 있을 때만(옛 위젯 응답을 바꾸지 않는다).
    if (!notIr(expanded.kind)) {
      const extra: Json = {};
      if (Array.isArray(source['then'])) extra['then'] = source['then'];
      if (Array.isArray(source['bind'])) extra['bind'] = source['bind'];
      if (isRecord(source['time'])) extra['time'] = source['time'];
      if (expanded.kind === 'stats' && Array.isArray(source['inputs'])) extra['inputs'] = this.inputs(raw, board);
      expanded = { ...expanded, ...extra } as WidgetSource;
    }

    const drill = isRecord(raw['drilldown']) ? raw['drilldown'] : null;
    const drilldown: WidgetDrilldown | null =
      drill === null
        ? null
        : {
            target: drill['target'] as WidgetDrilldown['target'],
            pass: list(drill['pass']).filter(isRecord).map((pass) => ({ column: String(pass['column']), to: String(pass['to']) })),
            filter: andOf(resolveConditions(drill['filter'], this.pack)),
            time: drill['time'] === 'clicked_bucket' ? 'clicked_bucket' : 'board',
            ...(isRecord(drill['routes']) ? { routes: this.routes(drill['routes']) } : {}),
          };

    return {
      id: String(raw['id']),
      spec_ref: str(raw['spec_ref']),
      title: String(raw['title']),
      question: String(raw['question'] ?? raw['title']),
      basis: notIr(kind) ? null : raw['basis'] === 'raw' ? 'raw' : raw['basis'] === 'rollup' ? 'rollup' : null,
      availability: this.availability(raw, expanded, context),
      source: expanded,
      viz: this.viz(isRecord(raw['viz']) ? raw['viz'] : {}, context),
      drilldown,
      // S11-IA: 갈래(없으면 scope.device_type으로 유도)와 누르기(README §4.17·§4.18).
      group: (str(raw['group']) ?? (isRecord(raw['scope']) && typeof raw['scope']['device_type'] === 'string' ? 'device_type' : 'any')) as NonNullable<Widget['group']>,
      interaction: interactionOf(raw, this.pack.constants, this.defs),
      device_types: this.deviceTypes(raw, board, context),
    };
  }

  /**
   * 값별 대상(S10, README §4.14): `equals`는 한 개짜리 `in`, `column: device_type`이면 값을 이름 → 코드로, 대상 `filter`는 상수를 풀어 `and`.
   */
  private routes(raw: Json): NonNullable<WidgetDrilldown['routes']> {
    const column = String(raw['column']);
    return {
      column,
      cases: list(raw['cases'])
        .filter(isRecord)
        .map((entry) => {
          const values = list(entry['in'] ?? [entry['equals']]).filter((value): value is string | number => typeof value === 'string' || typeof value === 'number');
          return {
            in: column === 'device_type' ? values.map((value) => (typeof value === 'string' ? (deviceTypeRef(value)?.code ?? value) : value)) : values,
            target: entry['target'] as WidgetDrilldown['target'],
            pass: list(entry['pass']).filter(isRecord).map((pass) => ({ column: String(pass['column']), to: String(pass['to']) })),
            filter: andOf(resolveConditions(entry['filter'], this.pack)),
          };
        }),
    };
  }

  /** 그리는 법은 그대로 준다. 하나만 바꾼다: `derive`의 `where` 상수 참조 → `{column, in}`(content.yaml `Widget.viz`, S10). */
  private viz(raw: Json, context: ContentContext): Widget['viz'] {
    const term = (value: unknown): unknown => {
      if (!isRecord(value) || !isRecord(value['where'])) return value;
      const ref = str(value['where']['const_ref']);
      if (ref === null) return value;
      const node = this.pack.constants[ref]?.filter;
      if (node === undefined) return value;
      const literals = node['op'] === 'eq' ? [node['value']] : list(node['values']);
      return { ...value, where: { column: String(node['field']), in: literals.map((literal) => (isRecord(literal) ? literal['value'] : literal)) } };
    };
    let out: Json = raw;
    const derive = raw['derive'];
    if (isRecord(derive)) {
      const columns = list(derive['columns']).filter(isRecord).map((column) => ({ ...column, numerator: term(column['numerator']), denominator: term(column['denominator']) }));
      out = { ...out, derive: { ...derive, columns } };
    }
    // S11 phase_compare.ratios의 where 상수도 같은 모양으로 푼다.
    if (Array.isArray(raw['ratios'])) {
      out = { ...out, ratios: raw['ratios'].filter(isRecord).map((ratio) => ({ ...ratio, numerator: term(ratio['numerator']), denominator: term(ratio['denominator']) })) };
    }
    // S11 점수 모델 풀기(README §4.23): 항목마다 label·tiers 또는 per·max_points·min, score.max. 유형이 하나도 없는 항목은 뺀다.
    if (isRecord(raw['score'])) {
      const score = raw['score'];
      const model = this.pack.scores?.[String(score['model'])];
      const modelFactors = isRecord(model?.['factors']) ? model['factors'] : {};
      const factors = list(score['factors'])
        .filter(isRecord)
        .filter((factor) => {
          const types = list(factor['device_types']);
          return types.length === 0 || types.some((name) => {
            const ref = typeof name === 'string' ? deviceTypeRef(name) : null;
            return ref !== null && context.registeredTypeCodes.has(ref.code);
          });
        })
        .map((factor) => {
          const definition = modelFactors[String(factor['factor'])];
          if (!isRecord(definition)) return factor;
          // server ScoreModels.resolveFactor: label + (tiers | per·max_points·min — min 기본 1).
          return Array.isArray(definition['tiers'])
            ? { ...factor, label: definition['label'], tiers: definition['tiers'] }
            : { ...factor, label: definition['label'], per: definition['per'], max_points: definition['max_points'], min: typeof definition['min'] === 'number' ? definition['min'] : 1 };
        });
      out = { ...out, score: { ...score, factors, max: typeof model?.['max'] === 'number' ? model['max'] : 100 } };
    }
    return out as Widget['viz'];
  }

  private availability(raw: Json, source: WidgetSource, context: ContentContext): Widget['availability'] {
    const reasons: AvailabilityReason[] = [];
    for (const capability of list(raw['requires']).map(String)) {
      if (context.unavailable.has(capability)) {
        reasons.push({ code: 'capability_missing', detail: capabilityDetail(capability) });
      }
    }
    const fields = new Set<string>();
    const ops = new Set<string>();
    if (source.kind !== 'device_status' && source.kind !== 'alerts' && source.kind !== 'device_outages' && source.kind !== 'alert_summary') collectUses(source.request, fields, ops);
    // S11: 보조 질의도 본다(README §4.21 — 하나라도 못 하면 위젯 전체). 원천 attacks 질의는 sources.json 이름.
    if (source.kind === 'stats') {
      for (const input of source.inputs ?? []) {
        const inputFields = new Set<string>();
        collectUses(input.request, inputFields, ops);
        for (const field of inputFields) {
          const known = input.request['source'] === 'attacks' ? ATTACK_FIELDS.has(field) : input.request['source'] === 'entities' ? ENTITY_FIELDS.has(field) : KNOWN_FIELDS.has(field);
          if (!known) reasons.push({ code: 'field_missing', detail: `보조 질의 ${input.id}: 필드 ${field}가 지금 스키마 레지스트리에 없다` });
        }
      }
    }
    for (const op of ops) {
      if (context.unavailable.has(`ir.metric.${op}`)) {
        reasons.push({ code: 'capability_missing', detail: `IR 지표 ${op}를 지금 엔진이 실행하지 못한다` });
      }
    }
    // 레코드 필드만 본다. 집계 정렬 키(`sort[].key`)는 결과 칸 이름이라 모으지 않는다.
    // S12 원천 entities(§4.30): 엔진이 원천을 알리지 않으면 사용 불가 — 목 시나리오 `source.entities`.
    const mainFrom = source.kind === 'device_status' || source.kind === 'alerts' || source.kind === 'device_outages' || source.kind === 'alert_summary' ? null : source.request['source'];
    if (mainFrom === 'entities' && context.unavailable.has('source.entities')) {
      reasons.push({ code: 'capability_missing', detail: '개체 상태 표 없음 (원천 entities, F13)' });
    }
    for (const field of fields) {
      if (mainFrom === 'entities' ? !ENTITY_FIELDS.has(field) : !KNOWN_FIELDS.has(field)) {
        reasons.push({ code: 'field_missing', detail: `필드 ${field}가 지금 스키마 레지스트리에 없다` });
      }
    }
    return { state: reasons.length === 0 ? 'available' : 'unavailable', reasons: reasons.slice(0, 16) };
  }
}

/** README §4.5 `requires` 값의 사람이 읽는 설명. */
function capabilityDetail(capability: string): string {
  if (capability.startsWith('store.category.')) {
    const category = capability.slice('store.category.'.length);
    return category === 'metrics'
      ? '카운터 로그 저장 필요 (metrics 카테고리 원본 테이블이 아직 없다, F11)'
      : `${category} 카테고리 원본 테이블이 아직 없다`;
  }
  return `${capability} 기능을 지금 하지 못한다`;
}

function compareSummaries(left: BoardSummary, right: BoardSummary): number {
  if (left.menu === null || right.menu === null) {
    if (left.menu !== right.menu) return left.menu === null ? 1 : -1;
    return left.id.localeCompare(right.id);
  }
  const section = SECTION_ORDER.indexOf(left.menu.section) - SECTION_ORDER.indexOf(right.menu.section);
  if (section !== 0) return section;
  if (left.menu.order !== right.menu.order) return left.menu.order - right.menu.order;
  return left.id.localeCompare(right.id);
}
