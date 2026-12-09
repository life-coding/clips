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
import { dictionary } from './catalog.ts';
import { KNOWN_FIELDS } from './log-store.ts';
import { badRequest, notFound } from './problems.ts';

type Board = ContentComponents['schemas']['Board'];
type BoardSummary = ContentComponents['schemas']['BoardSummary'];
type BoardListResponse = ContentComponents['schemas']['BoardListResponse'];
type Widget = ContentComponents['schemas']['Widget'];
type WidgetSource = ContentComponents['schemas']['WidgetSource'];
type WidgetDrilldown = ContentComponents['schemas']['WidgetDrilldown'];
type DeviceTypeRef = ContentComponents['schemas']['DeviceTypeRef'];
type MenuSection = ContentComponents['schemas']['MenuSection'];
type AvailabilityReason = ContentComponents['schemas']['WidgetAvailability']['reasons'][number];

type Json = Record<string, unknown>;
type IrNode = Json;

const here = dirname(fileURLToPath(import.meta.url));
const PACK_PATH = resolve(here, '../../../schema/gen/json/content-pack.json');

/** content.yaml `BoardListResponse` 정렬: 구역 순서. */
const SECTION_ORDER: readonly MenuSection[] = ['dashboard', 'monitor', 'analysis', 'report'];

interface ContentPack {
  readonly pack_version: string;
  readonly constants: Readonly<Record<string, { readonly filter: IrNode }>>;
  readonly widgets: Readonly<Record<string, Json>>;
  readonly boards: Readonly<Record<string, Json>>;
}

function loadPack(): ContentPack {
  const raw = JSON.parse(readFileSync(PACK_PATH, 'utf8')) as Json;
  return {
    pack_version: String(raw['pack_version']),
    constants: (raw['constants'] ?? {}) as ContentPack['constants'],
    widgets: (raw['widgets'] ?? {}) as ContentPack['widgets'],
    boards: (raw['boards'] ?? {}) as ContentPack['boards'],
  };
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
function deviceTypeRef(name: string): DeviceTypeRef | null {
  const entry = dictionary('device_type')?.entries.find((candidate) => candidate.label === name);
  if (entry === undefined) return null;
  return { code: Number(entry.code), name: entry.label, display_name: entry.display_name ?? entry.label };
}

function moduleCode(key: string): number | null {
  const entry = dictionary('module_id')?.entries.find((candidate) => candidate.source_key === key || candidate.label === key);
  return entry === undefined ? null : Number(entry.code);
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

  constructor(pack: ContentPack = loadPack()) {
    this.pack = pack;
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
    const layout = isRecord(board['layout']) ? board['layout'] : {};
    const widgets: Record<string, Widget> = {};
    const items = list(layout['items']).filter(isRecord).map((item) => {
      const widgetId = String(item['widget']);
      const raw = this.pack.widgets[widgetId] ?? {};
      if (widgets[widgetId] === undefined) widgets[widgetId] = this.widget(raw, board, context);
      const refresh =
        typeof item['refresh_s'] === 'number' ? item['refresh_s'] : typeof raw['refresh_s'] === 'number' ? raw['refresh_s'] : boardRefresh;
      return { widget: widgetId, x: Number(item['x']), y: Number(item['y']), w: Number(item['w']), h: Number(item['h']), refresh_s: refresh };
    });
    return {
      pack_version: this.pack.pack_version,
      ...summary,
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
      layout: { columns: 12, items },
      widgets,
    };
  }

  private summary(board: Json, context: ContentContext): BoardSummary {
    const menu = isRecord(board['menu']) ? board['menu'] : null;
    const deviceTypes = list(board['device_types'])
      .map((name) => (typeof name === 'string' ? deviceTypeRef(name) : null))
      .filter((ref): ref is DeviceTypeRef => ref !== null);
    // SC-D4: 장비 유형이 있는 화면은 그 유형의 등록 장비가 하나라도 있어야 켜진다.
    const enabled = deviceTypes.length === 0 || deviceTypes.some((ref) => context.registeredTypeCodes.has(ref.code));
    return {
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
            },
      device_types: deviceTypes,
      enabled,
      disabled_reason: enabled ? null : 'no_registered_device',
    };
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
          ...(staticFilter === null ? {} : { filter: staticFilter }),
          ...(source['sort'] === undefined ? {} : { sort: source['sort'] }),
          limit: source['limit'],
          ...(source['fields'] === undefined ? {} : { fields: source['fields'] }),
        },
      };
    } else if (kind === 'device_status') {
      expanded = {
        kind: 'device_status',
        query: { ...(typeof source['state'] === 'string' ? { state: source['state'] as 'stale' } : {}), limit: Number(source['limit']) },
      };
    } else {
      expanded = {
        kind: 'stats',
        request: { version: 'v0', ...(staticFilter === null ? {} : { filter: staticFilter }), aggregation: source['aggregation'] },
        auto_interval: source['auto_interval'] === true,
        compare: source['compare'] === 'previous_period' ? 'previous_period' : 'none',
      };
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
          };

    return {
      id: String(raw['id']),
      spec_ref: str(raw['spec_ref']),
      title: String(raw['title']),
      question: String(raw['question'] ?? raw['title']),
      basis: kind === 'device_status' ? null : raw['basis'] === 'raw' ? 'raw' : raw['basis'] === 'rollup' ? 'rollup' : null,
      availability: this.availability(raw, expanded, context),
      source: expanded,
      viz: (isRecord(raw['viz']) ? raw['viz'] : {}) as Widget['viz'],
      drilldown,
    };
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
    if (source.kind !== 'device_status') collectUses(source.request, fields, ops);
    for (const op of ops) {
      if (context.unavailable.has(`ir.metric.${op}`)) {
        reasons.push({ code: 'capability_missing', detail: `IR 지표 ${op}를 지금 엔진이 실행하지 못한다` });
      }
    }
    // 레코드 필드만 본다. 집계 정렬 키(`sort[].key`)는 결과 칸 이름이라 모으지 않는다.
    for (const field of fields) {
      if (!KNOWN_FIELDS.has(field)) {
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
