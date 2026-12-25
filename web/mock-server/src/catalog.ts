/**
 * 목의 스키마 콘텐츠 — 필드 목록·코드값 사전·검색 프리셋 (data-query.yaml `logs/fields`, `dictionaries`, `logs/presets`).
 *
 * 손으로 쓴 두 번째 목록을 두지 않고 **스키마 생성물을 그대로 읽는다**(H2가 `StaticFieldRegistry`를 지운 것과 같은 이유:
 * 손으로 쓴 목록은 실제 스키마와 어긋나도 테스트가 통과한다).
 *
 * | 파일 | 쓰는 곳 |
 * |---|---|
 * | `schema/model/field-index.json` | 필드 목록, DSL 타입 해석, 범위별 필드 좁히기 |
 * | `schema/gen/json/dictionaries.json` | `GET /api/v1/dictionaries{,/{name}}`, 목 데이터의 장비 유형·모듈 |
 * | `schema/gen/json/search-presets.json` | `GET /api/v1/logs/presets` |
 *
 * 범위 해석은 서버(H2·H3)와 같은 규칙을 따른다(services/server/data-query/README.md §6, H2 결과 "필터 해석").
 */
import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import type { DataQueryComponents } from '@web/api-client';
import { badRequest, unsupportedCapability } from './problems.ts';

type FieldDescriptor = DataQueryComponents['schemas']['FieldDescriptor'];
type FieldType = DataQueryComponents['schemas']['FieldType'];
type Dictionary = DataQueryComponents['schemas']['Dictionary'];
type SearchPreset = DataQueryComponents['schemas']['SearchPreset'];
type PresetLevel = DataQueryComponents['schemas']['PresetLevel'];

const here = dirname(fileURLToPath(import.meta.url));
const SCHEMA_DIR = resolve(here, '../../../schema');

/** 문자열 비교 규칙 (H5). 목의 `eq`·`in`이 따른다. */
export type Collation = 'ci' | 'cs' | 'n/a';

export interface CatalogField {
  readonly descriptor: FieldDescriptor;
  /** 타입 후보. 장비 고유 칸은 모듈마다 타입이 달라 둘 이상일 수 있다(H2). */
  readonly types: readonly FieldType[];
  readonly collation: Collation;
  /** 공통·카테고리 필드의 카테고리들. */
  readonly categories: readonly string[];
  /** 장비 고유 필드가 있는 모듈의 label(`module_id` 사전의 `label`). */
  readonly modules: readonly string[];
}

interface IndexEntry {
  readonly name: string;
  readonly kind: 'common' | 'category' | 'alias' | 'device';
  readonly types: readonly FieldType[];
  readonly categories?: readonly string[];
  readonly modules?: readonly string[];
  readonly alias_of?: string;
  readonly description?: string;
  readonly label_dictionary?: string;
  readonly collation?: Collation;
}

interface PresetItems {
  readonly default_columns?: readonly string[];
  readonly popular_fields?: readonly string[];
  readonly histogram_split?: string | null;
}

interface PresetContent {
  readonly schema_version?: number;
  readonly common: Required<PresetItems>;
  readonly categories: Readonly<Record<string, PresetItems>>;
  readonly device_types: Readonly<Record<string, PresetItems>>;
  readonly modules: Readonly<Record<string, PresetItems>>;
}

function readJson(relative: string): unknown {
  return JSON.parse(readFileSync(resolve(SCHEMA_DIR, relative), 'utf8'));
}

/**
 * 실행 계층이 주입하는 값이라 목록·질의에서 숨기는 이름 (H2 "`tenant_id`는 내놓지 않는다", ADR-0002).
 */
const HIDDEN_FIELDS: ReadonlySet<string> = new Set(['tenant_id']);

function loadFields(): { fields: readonly CatalogField[]; schemaVersion: number | null } {
  const index = readJson('model/field-index.json') as {
    schema_version?: number;
    names: readonly IndexEntry[];
  };
  const aliases = new Map<string, string[]>();
  for (const entry of index.names) {
    if (entry.kind !== 'alias' || entry.alias_of === undefined) continue;
    const list = aliases.get(entry.alias_of) ?? [];
    list.push(entry.name);
    aliases.set(entry.alias_of, list);
  }
  const fields = index.names
    .filter((entry) => entry.kind !== 'alias' && !HIDDEN_FIELDS.has(entry.name))
    .map((entry): CatalogField => {
      const tier = entry.kind === 'common' ? 'common' : entry.kind === 'category' ? 'category' : 'device';
      return {
        descriptor: {
          name: entry.name,
          type: entry.types[0] ?? 'string',
          tier,
          category: tier === 'category' ? (entry.categories?.[0] ?? null) : null,
          field_id: null,
          aliases: aliases.get(entry.name) ?? [],
          searchable: true,
          aggregatable: true,
          description: entry.description ?? null,
          label_dictionary: entry.label_dictionary ?? null,
        },
        types: entry.types,
        collation: entry.collation ?? 'n/a',
        categories: entry.categories ?? [],
        modules: entry.modules ?? [],
      };
    });
  return { fields, schemaVersion: index.schema_version ?? null };
}

function loadDictionaries(): readonly Dictionary[] {
  const content = readJson('gen/json/dictionaries.json') as { dictionaries: readonly Dictionary[] };
  return content.dictionaries.map((dictionary) => ({
    name: dictionary.name,
    version: dictionary.version,
    key_type: dictionary.key_type,
    description: dictionary.description ?? null,
    entries: dictionary.entries,
  }));
}

const loadedFields = loadFields();
export const SCHEMA_VERSION = loadedFields.schemaVersion;
export const CATALOG_FIELDS: readonly CatalogField[] = loadedFields.fields;
export const FIELDS_BY_NAME: ReadonlyMap<string, CatalogField> = new Map(
  CATALOG_FIELDS.map((field) => [field.descriptor.name, field]),
);
/** 별칭 → 원 이름. 질의에 별칭을 써도 된다(FieldDescriptor.aliases). */
export const ALIASES: ReadonlyMap<string, string> = new Map(
  CATALOG_FIELDS.flatMap((field) =>
    (field.descriptor.aliases ?? []).map((alias) => [alias, field.descriptor.name] as const),
  ),
);

/** 질의에 쓴 이름을 원 이름으로. 모르는 이름이면 `null`. */
export function resolveFieldName(name: string): string | null {
  if (FIELDS_BY_NAME.has(name)) return name;
  return ALIASES.get(name) ?? null;
}

export const DICTIONARIES: readonly Dictionary[] = loadDictionaries();
const PRESETS = readJson('gen/json/search-presets.json') as PresetContent;

export function dictionary(name: string): Dictionary | undefined {
  return DICTIONARIES.find((candidate) => candidate.name === name);
}

export interface ModuleInfo {
  readonly code: number;
  readonly label: string;
  readonly category: string | null;
  readonly deviceTypes: readonly number[];
}

/** `module_id` 사전 항목 전체. */
export const MODULES: readonly ModuleInfo[] = (dictionary('module_id')?.entries ?? []).map((entry) => ({
  code: Number(entry.code),
  label: entry.label,
  category: entry.category ?? null,
  deviceTypes: entry.device_types ?? [],
}));

/**
 * 필드 매핑이 있는 모듈. 서버에서는 스키마 생성물의 `Modules.MODULES`(PoC 10개)이고, 그 모듈들만 카테고리가 정해져 있다.
 * 목은 같은 집합을 "카테고리가 있는 모듈"로 얻는다.
 */
export const MAPPED_MODULES: readonly ModuleInfo[] = MODULES.filter((module) => module.category !== null);

export const DEVICE_TYPE_CODES: readonly number[] = (dictionary('device_type')?.entries ?? []).map((entry) =>
  Number(entry.code),
);

/** 장비 유형 이름(사전 `label`, 대문자) → 코드. 룰 `applies_to`를 코드로 풀 때 쓴다(알람 목록 `device_type_code`, FC1). */
export function deviceTypeCodeOf(name: string): number | null {
  const entry = (dictionary('device_type')?.entries ?? []).find((candidate) => String(candidate.label).toUpperCase() === name.toUpperCase());
  return entry === undefined ? null : Number(entry.code);
}

/** 스키마에 있는 카테고리 (H3: `module_id` 사전의 `category` ∪ 프리셋의 카테고리 키). */
export const CATEGORIES: ReadonlySet<string> = new Set([
  ...MAPPED_MODULES.map((module) => module.category as string),
  ...Object.keys(PRESETS.categories),
]);

// --- 범위 해석 -----------------------------------------------------------------

export interface ScopeQuery {
  readonly category: string | null;
  readonly deviceType: number | null;
  readonly moduleId: number | null;
}

function readPositiveInt(raw: string | null, name: string): number | null {
  if (raw === null) return null;
  if (!/^\d{1,9}$/.test(raw)) throw badRequest(`${name}는 0 이상의 정수다.`);
  return Number(raw);
}

/**
 * 쿼리 파라미터에서 범위를 읽고 사전으로 검증한다.
 * 사전에 없는 값은 400이다 — 오타가 조용히 넓은 범위로 바뀌지 않게 한다(getSearchPreset "값 검증").
 */
export function readScope(params: URLSearchParams): ScopeQuery {
  const category = params.get('category');
  const deviceType = readPositiveInt(params.get('device_type'), 'device_type');
  const moduleId = readPositiveInt(params.get('module_id'), 'module_id');
  if (category !== null && !CATEGORIES.has(category)) {
    throw badRequest(`사전에 없는 category다: ${category.slice(0, 64)}`);
  }
  if (deviceType !== null && !DEVICE_TYPE_CODES.includes(deviceType)) {
    throw badRequest(`사전에 없는 device_type이다: ${deviceType}`);
  }
  if (moduleId !== null && !MODULES.some((module) => module.code === moduleId)) {
    throw badRequest(`사전에 없는 module_id다: ${moduleId}`);
  }
  return { category, deviceType, moduleId };
}

function fieldsOfCategory(category: string): Set<string> {
  return new Set(
    CATALOG_FIELDS.filter(
      (field) =>
        field.descriptor.tier === 'common' ||
        (field.descriptor.tier === 'category' && field.categories.includes(category)),
    ).map((field) => field.descriptor.name),
  );
}

function fieldsOfModule(module: ModuleInfo): Set<string> {
  if (module.category === null) {
    // 사전에는 있지만 필드 매핑이 없는 모듈 (H2 "400과 422의 구분").
    throw unsupportedCapability(`매핑되지 않은 모듈이다: module_id ${module.code}`);
  }
  const names = fieldsOfCategory(module.category);
  for (const field of CATALOG_FIELDS) {
    if (field.descriptor.tier === 'device' && field.modules.includes(module.label)) {
      names.add(field.descriptor.name);
    }
  }
  return names;
}

function intersect(left: Set<string> | null, right: Set<string>): Set<string> {
  if (left === null) return right;
  return new Set([...left].filter((name) => right.has(name)));
}

/**
 * 범위 안의 필드 이름. 범위가 없으면 `null`(전체). 축이 둘 이상이면 교집합이다(H2).
 * @throws HttpProblem 매핑되지 않은 모듈(422)
 */
export function fieldsInScope(scope: ScopeQuery): ReadonlySet<string> | null {
  let names: Set<string> | null = null;
  if (scope.category !== null) names = intersect(names, fieldsOfCategory(scope.category));
  if (scope.moduleId !== null) {
    const module = MODULES.find((candidate) => candidate.code === scope.moduleId) as ModuleInfo;
    names = intersect(names, fieldsOfModule(module));
  }
  if (scope.deviceType !== null) {
    const modules = MAPPED_MODULES.filter((module) => module.deviceTypes.includes(scope.deviceType as number));
    if (modules.length === 0) {
      throw unsupportedCapability(`매핑된 모듈이 없는 장비 유형이다: device_type ${scope.deviceType}`);
    }
    const union = new Set<string>();
    for (const module of modules) for (const name of fieldsOfModule(module)) union.add(name);
    names = intersect(names, union);
  }
  return names;
}

// --- 프리셋 --------------------------------------------------------------------

/**
 * 프리셋 고르기 (data-query.yaml getSearchPreset "고르는 규칙"): 모듈 → 카테고리 → 장비 유형 → 공통,
 * 항목마다 따로. `module_id`만 주면 카테고리는 모듈의 카테고리로 채운다.
 */
export function selectPreset(scope: ScopeQuery): SearchPreset {
  const module = scope.moduleId === null ? undefined : MODULES.find((m) => m.code === scope.moduleId);
  const category = scope.category ?? module?.category ?? null;
  const candidates: { level: PresetLevel; items: PresetItems | undefined }[] = [
    { level: 'module_id', items: scope.moduleId === null ? undefined : PRESETS.modules[String(scope.moduleId)] },
    { level: 'category', items: category === null ? undefined : PRESETS.categories[category] },
    {
      level: 'device_type',
      items: scope.deviceType === null ? undefined : PRESETS.device_types[String(scope.deviceType)],
    },
    { level: 'common', items: PRESETS.common },
  ];
  const pick = <K extends keyof PresetItems>(key: K): { value: PresetItems[K]; level: PresetLevel } => {
    for (const candidate of candidates) {
      if (candidate.items !== undefined && key in candidate.items) {
        return { value: candidate.items[key], level: candidate.level };
      }
    }
    return { value: PRESETS.common[key], level: 'common' };
  };
  const columns = pick('default_columns');
  const popular = pick('popular_fields');
  const split = pick('histogram_split');
  return {
    schema_version: PRESETS.schema_version ?? null,
    scope: { category, device_type: scope.deviceType, module_id: scope.moduleId },
    default_columns: [...(columns.value ?? [])],
    popular_fields: [...(popular.value ?? [])],
    histogram_split: split.value ?? null,
    sources: { default_columns: columns.level, popular_fields: popular.level, histogram_split: split.level },
  };
}
