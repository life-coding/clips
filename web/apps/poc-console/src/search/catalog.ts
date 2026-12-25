/**
 * 사전·필드 목록·프리셋을 화면 모양으로 바꾸는 순수 함수 (docs/ui/search.md §3.2·§3.3·§3.7).
 *
 * 장비별 지식은 여기 없다. 장비 유형·모듈·카테고리·라벨은 전부 서버가 내준 사전
 * (`/api/v1/dictionaries`)과 필드 목록에서 온다 (ADR-0009).
 */
import {
  severityLabel,
  type Dictionary,
  type DictionaryEntry,
  type FieldDescriptor,
  type FieldType,
  type SearchPreset,
} from '@web/api-client';
import type { StatusTone } from '@web/design-system';
import type { SearchScope } from './query.ts';

/** 사전 이름 → 사전. 범위 트리·배지·칩이 함께 쓴다. */
export type DictionaryMap = ReadonlyMap<string, Dictionary>;

/** 범위 트리가 쓰는 사전 이름. 필드 이름과 같다 (data-query.yaml `DictionaryName`). */
export const DEVICE_TYPE_DICTIONARY = 'device_type';
export const MODULE_DICTIONARY = 'module_id';
export const SEVERITY_DICTIONARY = 'severity';

/** 화면용 이름. 사전에 `display_name`이 없으면 `label`을 쓴다 (DictionaryEntry.display_name). */
export function entryName(entry: DictionaryEntry): string {
  return entry.display_name ?? entry.label;
}

/**
 * 코드값의 라벨. 사전이 없거나 사전에 없는 코드면 `null`이다 —
 * 화면은 원래 코드를 그대로 보여준다. **라벨을 지어내지 않는다** (data-query.yaml getDictionary).
 */
export function labelOf(dictionary: Dictionary | undefined, code: unknown): string | null {
  if (dictionary === undefined || code === null || code === undefined) return null;
  const entry = dictionary.entries.find((candidate) => sameCode(candidate.code, code));
  if (entry === undefined) return null;
  // 위험도 사전의 라벨은 OCSF 기계 이름(영문)이다 — 화면 글자는 한 곳의 한국어 표(api-client severity.ts)로(J41).
  return dictionary.name === SEVERITY_DICTIONARY ? (severityLabel(entry.code) ?? entryName(entry)) : entryName(entry);
}

/** 사전의 `key_type`이 int64여도 응답 값이 문자열로 올 수 있어(int64 정밀도) 글자로 비교한다. */
function sameCode(entryCode: string | number, value: unknown): boolean {
  return String(entryCode) === String(value);
}

/** 사전 항목을 화면 순서로. `sort_order`가 있으면 그것, 없으면 `code` 순서다 (Dictionary.entries). */
export function sortedEntries(dictionary: Dictionary | undefined): readonly DictionaryEntry[] {
  if (dictionary === undefined) return [];
  return [...dictionary.entries].sort((a, b) => {
    const left = a.sort_order ?? null;
    const right = b.sort_order ?? null;
    if (left !== null && right !== null && left !== right) return left - right;
    if (left !== null && right === null) return -1;
    if (left === null && right !== null) return 1;
    return Number(a.code) - Number(b.code);
  });
}

// --- 범위 -------------------------------------------------------------------

/** 범위 트리 건수. `stats/query` group_by `[device_type, category, module_id]`의 결과에서 만든다. */
export interface ScopeCounts {
  readonly byDeviceType: ReadonlyMap<number, number>;
  readonly byCategory: ReadonlyMap<string, number>;
  readonly byModule: ReadonlyMap<number, number>;
  /** 장비 유형을 골랐을 때 트리 건수를 그 장비 유형으로 좁히려고 둔다. 키는 `장비유형|카테고리`. */
  readonly byDeviceCategory: ReadonlyMap<string, number>;
  /** 키는 `장비유형|모듈`. */
  readonly byDeviceModule: ReadonlyMap<string, number>;
}

function add<K>(map: Map<K, number>, key: K, value: number): void {
  map.set(key, (map.get(key) ?? 0) + value);
}

function codeOf(value: unknown): number | null {
  if (value === null || value === undefined) return null;
  const code = Number(value);
  return Number.isFinite(code) ? code : null;
}

/**
 * 집계 결과 표를 범위 건수로 바꾼다.
 *
 * 컬럼은 이름으로 찾는다(spec/ir/README.md §5: 차원 컬럼 이름 = 필드 이름, 지표 = `count`).
 * 값이 `null`인 칸(필드가 없는 레코드)은 그 축의 건수에 넣지 않는다.
 */
export function buildScopeCounts(
  columns: readonly string[],
  rows: readonly (readonly unknown[])[],
): ScopeCounts {
  const at = (name: string): number => columns.indexOf(name);
  const deviceAt = at('device_type');
  const categoryAt = at('category');
  const moduleAt = at('module_id');
  const countAt = at('count');
  const counts = {
    byDeviceType: new Map<number, number>(),
    byCategory: new Map<string, number>(),
    byModule: new Map<number, number>(),
    byDeviceCategory: new Map<string, number>(),
    byDeviceModule: new Map<string, number>(),
  };
  for (const row of rows) {
    const count = row[countAt];
    if (typeof count !== 'number' || !Number.isFinite(count)) continue;
    const device = codeOf(row[deviceAt]);
    const category = row[categoryAt];
    const module = codeOf(row[moduleAt]);
    if (device !== null) add(counts.byDeviceType, device, count);
    if (module !== null) {
      add(counts.byModule, module, count);
      if (device !== null) add(counts.byDeviceModule, `${device}|${module}`, count);
    }
    if (typeof category === 'string') {
      add(counts.byCategory, category, count);
      if (device !== null) add(counts.byDeviceCategory, `${device}|${category}`, count);
    }
  }
  return counts;
}

/**
 * 트리 노드 옆 건수. 장비 유형을 골랐으면 그 장비 유형들의 합, 아니면 전체다.
 * 키가 없으면 0이다 — 집계가 끝났는데 행이 없다는 것은 그 기간에 로그가 없다는 뜻이다
 * (비어 있는 그룹은 행으로 오지 않는다).
 */
export function scopeCount(
  counts: ScopeCounts,
  axis: 'category' | 'module',
  deviceTypes: readonly number[],
  key: string | number,
): number {
  if (deviceTypes.length === 0) {
    return axis === 'category'
      ? (counts.byCategory.get(String(key)) ?? 0)
      : (counts.byModule.get(Number(key)) ?? 0);
  }
  const map = axis === 'category' ? counts.byDeviceCategory : counts.byDeviceModule;
  let total = 0;
  for (const device of deviceTypes) total += map.get(`${device}|${key}`) ?? 0;
  return total;
}

/** 범위 트리의 카테고리 노드 하나. `category`가 `null`이면 카테고리가 정해지지 않은 모듈 묶음이다. */
export interface CategoryNode {
  readonly category: string | null;
  readonly modules: readonly DictionaryEntry[];
}

/**
 * 모듈 사전을 카테고리별로 묶는다. 장비 유형을 골랐으면 그 장비 유형이 내는 모듈만 남긴다
 * (`DictionaryEntry.device_types`). `search`는 이름·코드·원래 키에서 찾는다 (§3.2 "트리 안에서 검색").
 */
export function buildScopeTree(
  modules: Dictionary | undefined,
  deviceTypes: readonly number[],
  search: string,
): readonly CategoryNode[] {
  const needle = search.trim().toLowerCase();
  const groups = new Map<string | null, DictionaryEntry[]>();
  for (const entry of sortedEntries(modules)) {
    if (deviceTypes.length > 0) {
      const produced = entry.device_types ?? [];
      if (!produced.some((device) => deviceTypes.includes(device))) continue;
    }
    if (needle.length > 0) {
      const haystack = [entryName(entry), entry.label, String(entry.code), entry.source_key ?? '']
        .join(' ')
        .toLowerCase();
      if (!haystack.includes(needle)) continue;
    }
    const key = entry.category ?? null;
    const list = groups.get(key) ?? [];
    list.push(entry);
    groups.set(key, list);
  }
  // 카테고리가 있는 묶음을 이름 순으로 앞에, 카테고리 없는 묶음을 맨 뒤에 둔다.
  const named = [...groups.keys()]
    .filter((key): key is string => key !== null)
    .sort()
    .map((category) => ({ category, modules: groups.get(category) ?? [] }));
  const unnamed = groups.get(null);
  return unnamed === undefined ? named : [...named, { category: null, modules: unnamed }];
}

/**
 * 범위가 카테고리 **하나**로 좁혀졌는가. 고른 카테고리와 고른 모듈의 카테고리를 합쳐 하나면 그것이다.
 * 필드 패널의 "카테고리" 그룹과 프리셋 요청이 쓴다 (§3.3).
 */
export function singleCategory(scope: SearchScope, modules: Dictionary | undefined): string | null {
  const categories = new Set<string>(scope.categories);
  for (const code of scope.modules) {
    const entry = modules?.entries.find((candidate) => sameCode(candidate.code, code));
    if (entry?.category != null) categories.add(entry.category);
  }
  return categories.size === 1 ? ([...categories][0] as string) : null;
}

/** 범위가 모듈 하나인가 (§3.3 "장비 고유" 그룹의 조건). */
export function singleModule(scope: SearchScope): number | null {
  return scope.modules.length === 1 ? (scope.modules[0] as number) : null;
}

/**
 * 프리셋·필드 목록 요청의 범위 파라미터. 축에서 여러 값을 골랐으면 그 축을 생략한다
 * (data-query.yaml getSearchPreset).
 *
 * 모듈 하나를 골랐으면 `category`를 **보내지 않는다.** 서버가 모듈의 카테고리로 채우고(getSearchPreset),
 * 필드 목록은 축이 둘 이상이면 교집합이라(H2) `category`를 함께 보내면 "공통 + 카테고리" 범위와
 * 겹치는 것만 남아 장비 고유 필드가 빠진다. 실제 server에 붙여 확인한 동작이다(J2 결과 절).
 */
export function scopeParams(
  scope: SearchScope,
  modules: Dictionary | undefined,
): { category?: string; device_type?: number; module_id?: number } {
  const module = singleModule(scope);
  const category = module === null ? singleCategory(scope, modules) : null;
  return {
    ...(category === null ? {} : { category }),
    ...(scope.deviceTypes.length === 1 ? { device_type: scope.deviceTypes[0] as number } : {}),
    ...(module === null ? {} : { module_id: module }),
  };
}

// --- 필드 -------------------------------------------------------------------

/**
 * "메타" 그룹(§3.3: tenant_id, recv_time, raw 등)에 넣는 공통 필드.
 *
 * 로그 내용이 아니라 수집·격리를 위한 값이라 접어 둔다. `tenant_id`는 서버가 내주지 않는다(H2: 실행 계층이 주입).
 * `raw`는 필드가 아니라 `LogRow.raw`이므로 상세 패널의 원본 칸으로 보인다.
 */
export const META_FIELDS: ReadonlySet<string> = new Set(['recv_time', 'site_id']);

export interface FieldGroups {
  /** 결과 표 열(순서 그대로). */
  readonly selected: readonly FieldDescriptor[];
  /** 범위 프리셋의 `popular_fields`. */
  readonly popular: readonly FieldDescriptor[];
  /**
   * 사용 가능한 필드: 받은 결과 페이지에 값이 있는 필드(페이지를 아직 받지 않았으면 범위의 필드 전부).
   * 3계층 순서(공통 → 카테고리 → 장비 고유)로 늘어놓는다. 카테고리는 범위가 카테고리 하나일 때, 장비 고유는 모듈 하나일 때만 넣는다.
   */
  readonly available: readonly FieldDescriptor[];
  /** 빈 필드: 범위의 필드 중 받은 페이지에 값이 하나도 없는 것. 페이지를 받기 전에는 `null`(모른다). */
  readonly empty: readonly FieldDescriptor[] | null;
  readonly meta: readonly FieldDescriptor[];
}

function matches(field: FieldDescriptor, needle: string): boolean {
  if (needle.length === 0) return true;
  if (field.name.toLowerCase().includes(needle)) return true;
  return (field.aliases ?? []).some((alias) => alias.toLowerCase().includes(needle));
}

const TIER_ORDER: Readonly<Record<FieldDescriptor['tier'], number>> = { common: 0, category: 1, device: 2 };

/**
 * 필드 목록 묶음(J8, Discover의 선택됨·사용 가능·빈 필드 + docs/ui/search.md §3.3의 3계층).
 * `scoped`는 범위로 좁힌 필드 목록, `all`은 좁히지 않은 목록이다(선택된 열은 범위 밖 필드일 수도 있어 `all`에서 찾는다).
 *
 * "사용 가능·빈"은 **받은 결과 페이지(최대 100행)**로 가른다. API에 "이 조건에서 값이 있는 필드" 조회가 없어서다
 * (J8 남은 문제). 그래서 빈 필드는 "이 페이지에 값이 없다"이지 "조건 전체에 값이 없다"가 아니다 — 묶음 도움말이 그렇게 적는다.
 */
export function groupFields(input: {
  readonly scoped: readonly FieldDescriptor[];
  readonly all: readonly FieldDescriptor[];
  readonly columns: readonly string[];
  readonly preset: SearchPreset | null;
  readonly category: string | null;
  readonly module: number | null;
  readonly search: string;
  /** 받은 페이지에 값이 있는 필드 이름. `null`이면 페이지를 아직 받지 않았다. */
  readonly present: ReadonlySet<string> | null;
}): FieldGroups {
  const needle = input.search.trim().toLowerCase();
  const byName = new Map<string, FieldDescriptor>();
  for (const field of input.all) byName.set(field.name, field);
  for (const field of input.scoped) byName.set(field.name, field);

  const lookup = (names: readonly string[]): FieldDescriptor[] =>
    names
      .map((name) => byName.get(name))
      .filter((field): field is FieldDescriptor => field !== undefined && matches(field, needle));

  const visible = input.scoped.filter((field) => matches(field, needle));
  const inScope = visible
    .filter((field) => {
      if (field.tier === 'common') return !META_FIELDS.has(field.name);
      if (field.tier === 'category') {
        return input.category !== null && (field.category == null || field.category === input.category);
      }
      return input.module !== null;
    })
    // 계층 순서로 묶고, 같은 계층 안에서는 서버가 준 순서(스키마 순서)를 지킨다(sort는 안정 정렬이다).
    .sort((left, right) => TIER_ORDER[left.tier] - TIER_ORDER[right.tier]);

  const present = input.present;
  return {
    selected: lookup(input.columns),
    popular: lookup(input.preset?.popular_fields ?? []),
    available: present === null ? inScope : inScope.filter((field) => present.has(field.name)),
    empty: present === null ? null : inScope.filter((field) => !present.has(field.name)),
    meta: visible.filter((field) => field.tier === 'common' && META_FIELDS.has(field.name)),
  };
}

/** 행들에 값(`null`이 아닌 값)이 한 번이라도 있는 필드 이름. */
export function presentFields(rows: readonly { readonly fields: Readonly<Record<string, unknown>> }[]): ReadonlySet<string> {
  const names = new Set<string>();
  for (const row of rows) {
    for (const [name, value] of Object.entries(row.fields)) {
      if (value !== null && value !== undefined) names.add(name);
    }
  }
  return names;
}

/** 화면이 받은 행으로 센 값 하나. */
export interface SampledValue {
  readonly value: unknown;
  readonly count: number;
}

/**
 * 받은 행들에서 한 필드의 값을 세어 많은 순으로 `limit`개(J8). 서버 집계(`top_n`)를 쓸 수 없는 필드
 * (aggregatable=false, 엔진 미지원)에 Discover처럼 "받은 문서 표본"으로 보여주는 용도다. 값이 없는 행(`null`)도 센다.
 */
export function sampleTopValues(
  rows: readonly { readonly fields: Readonly<Record<string, unknown>> }[],
  field: string,
  limit: number,
): readonly SampledValue[] {
  const counts = new Map<string, SampledValue>();
  for (const row of rows) {
    const value = row.fields[field] ?? null;
    // 목록·객체 값도 같은 값끼리 묶이게 글자로 키를 만든다.
    const key = JSON.stringify(value);
    const current = counts.get(key);
    counts.set(key, { value, count: (current?.count ?? 0) + 1 });
  }
  return [...counts.values()].sort((left, right) => right.count - left.count).slice(0, limit);
}

/** 타입 아이콘 (§3.3 "IP, 숫자, 코드값, 문자열, 시간"). 색 없이 글자로만 구분한다. */
export function fieldIcon(field: Pick<FieldDescriptor, 'type' | 'label_dictionary'>): {
  readonly glyph: string;
  readonly label: string;
} {
  if (field.label_dictionary != null) return { glyph: '⚑', label: '코드값' };
  const type: FieldType = field.type;
  switch (type) {
    case 'ip':
      return { glyph: 'IP', label: 'IP 주소' };
    case 'int32':
    case 'int64':
    case 'double':
      return { glyph: '#', label: '숫자' };
    case 'timestamp':
      return { glyph: '◷', label: '시간' };
    case 'country':
      return { glyph: 'CC', label: '국가 코드' };
    case 'bool':
      return { glyph: '±', label: '참·거짓' };
    case 'string':
      return { glyph: 'Aa', label: '문자열' };
    case 'string[]':
      return { glyph: '[A]', label: '문자열 목록' };
    case 'int64[]':
      return { glyph: '[#]', label: '숫자 목록' };
    default: {
      // 명세가 FieldType에 값을 더하면(같은 메이저 버전에서 허용) 여기로 온다. 컴파일러가 알려준다.
      const unknownType: never = type;
      return { glyph: '?', label: String(unknownType) };
    }
  }
}

/** 툴팁. 설명·별칭(장비 원래 이름)·타입을 한 번에 보여준다 (§3.3). */
export function fieldTooltip(field: FieldDescriptor): string {
  const lines = [`${field.name} · ${fieldIcon(field).label} (${field.type}) · ${field.tier}`];
  if (field.description != null && field.description.length > 0) lines.push(field.description);
  if ((field.aliases ?? []).length > 0) lines.push(`별칭: ${(field.aliases ?? []).join(', ')}`);
  if (field.aggregatable === false) lines.push('집계 불가 (aggregatable=false)');
  if (field.searchable === false) lines.push('조건 불가 (searchable=false)');
  return lines.join('\n');
}

// --- 배지 -------------------------------------------------------------------

/**
 * `severity` 코드값(0~6, severity 사전의 OCSF 눈금) → 배지 색.
 * 사전의 라벨이 아니라 **눈금의 순서**에 묶는다. 라벨 문구가 바뀌어도 색은 그대로다.
 */
export function severityTone(code: unknown): StatusTone {
  const value = typeof code === 'number' ? code : Number(code);
  if (!Number.isFinite(value) || value <= 2) return 'neutral';
  if (value === 3) return 'warning';
  if (value === 4) return 'serious';
  return 'critical';
}

/**
 * `action` 정규 라벨(공통 모델, schema/dictionaries/action.json의 값 공간) → 배지 색.
 * 모르는 라벨은 중립이다. 장비 코드가 아니라 공통 모델 값이므로 장비 분기가 아니다 (ADR-0009).
 */
const ACTION_TONES: Readonly<Record<string, StatusTone>> = {
  allow: 'good',
  detect: 'warning',
  rate_limit: 'warning',
  deny: 'critical',
  drop: 'critical',
  reset: 'critical',
  quarantine: 'critical',
};

export function actionTone(label: unknown): StatusTone {
  if (typeof label !== 'string') return 'neutral';
  return ACTION_TONES[label.toLowerCase()] ?? 'neutral';
}
