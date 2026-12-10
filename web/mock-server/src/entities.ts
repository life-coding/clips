/**
 * IR 원천 `entities` 목(J19, spec/ir/README.md §3.4, spec/content/README.md §4.30) — 개체 하나 = 행 하나. server(H)가 실행하기 전까지 목이 명세대로 흉내 낸다.
 *
 * - 행 = 장비 하나 안의 (카테고리, 개체 종류, 값). 필드 목록은 spec/ir/sources.json `entities`를 그대로 읽는다(손으로 쓴 두 번째 목록을 두지 않는다).
 * - 무엇을 모으나: 저장소 기본 `entity.kinds`(schema/ddl/clickhouse/columns.json `entity_seen.kinds` — server 기준 구현 `EntitySource.DEFAULT_KINDS`와
 *   같은 원본)를 읽는다(J21). (카테고리, 필드, 조치 목록) — 카테고리·조치는 대소문자를 가리지 않고 견주고, 조치 목록이 있으면 그 조치의 레코드만 모은다.
 * - 시간 = **UTC 날 단위**: [⌊from⌋날, ⌈to⌉날)과 겹친 날에 레코드가 있는 개체. `entity_events`·`entity_days`·`entity_last_seen`은 그 날들로,
 *   `entity_first_seen`만 `to` 이전의 보관된 모든 날로 계산한다(기간 시작으로 자르지 않는다).
 * - 빈 값·`0.0.0.0`·`::`은 모으지 않는다(포트 0은 모은다).
 */
import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import type { FieldValue, MockEvent } from './log-store.ts';

const here = dirname(fileURLToPath(import.meta.url));
const SOURCES_PATH = resolve(here, '../../../spec/ir/sources.json');
const COLUMNS_PATH = resolve(here, '../../../schema/ddl/clickhouse/columns.json');

interface SourcesFile {
  readonly sources: { readonly entities: { readonly fields: readonly { readonly name: string; readonly type?: string }[] } };
}

const sources = JSON.parse(readFileSync(SOURCES_PATH, 'utf8')) as SourcesFile;

/** `entities` 원천에서 쓸 수 있는 필드(sources.json). */
export const ENTITY_FIELDS: ReadonlySet<string> = new Set(sources.sources.entities.fields.map((field) => field.name));
export const ENTITY_FIELD_TYPES: ReadonlyMap<string, string> = new Map(sources.sources.entities.fields.map((field) => [field.name, field.type ?? 'string']));

interface KindSpec {
  readonly category: string;
  readonly entity_kind: string;
  readonly shape: 'ip' | 'port' | 'text';
  readonly actions: readonly string[];
}

/** 저장소 기본 `entity.kinds`(columns.json). 카테고리·조치는 소문자로 견준다(비교 키 — server `MemoryEntities`). */
const KINDS: readonly { readonly category: string; readonly field: string; readonly shape: KindSpec['shape']; readonly actions: ReadonlySet<string> }[] = (
  JSON.parse(readFileSync(COLUMNS_PATH, 'utf8')) as { readonly entity_seen: { readonly kinds: readonly KindSpec[] } }
).entity_seen.kinds.map((kind) => ({
  category: kind.category.toLowerCase(),
  field: kind.entity_kind,
  shape: kind.shape,
  actions: new Set(kind.actions.map((action) => action.toLowerCase())),
}));

/** 모으는 (카테고리, 필드) 목록 — 시험이 본다. */
export const ENTITY_KINDS: readonly { readonly category: string; readonly field: string; readonly actions: readonly string[] }[] = KINDS.map((kind) => ({
  category: kind.category,
  field: kind.field,
  actions: [...kind.actions],
}));

const DAY_MS = 86_400_000;

interface DayState {
  events: number;
  first: number;
  last: number;
}

interface EntityState {
  readonly key: Readonly<Record<string, FieldValue>>;
  /** UTC 날 시작(ms) → 그날 상태. */
  readonly days: Map<number, DayState>;
}

const cache = new WeakMap<readonly MockEvent[], readonly EntityState[]>();

function canonical(value: FieldValue | undefined): string | null {
  if (value === null || value === undefined || value === '' || value === '0.0.0.0' || value === '::') return null;
  if (typeof value === 'string') return value;
  if (typeof value === 'number' && Number.isFinite(value)) return String(value);
  return null;
}

/** 레코드 → 날별 개체 상태(저장소의 `entity_seen_daily`에 해당). 같은 레코드 배열이면 한 번만 만든다. */
function states(events: readonly MockEvent[]): readonly EntityState[] {
  const cached = cache.get(events);
  if (cached !== undefined) return cached;
  const byKey = new Map<string, EntityState>();
  for (const event of events) {
    const at = Date.parse(String(event['event_time']));
    if (!Number.isFinite(at)) continue;
    const category = typeof event['category'] === 'string' ? event['category'] : null;
    const categoryKey = category?.toLowerCase() ?? null;
    const actionKey = typeof event['action'] === 'string' ? event['action'].toLowerCase() : null;
    for (const kind of KINDS) {
      if (kind.category !== categoryKey) continue;
      if (kind.actions.size > 0 && (actionKey === null || !kind.actions.has(actionKey))) continue;
      const value = canonical(event[kind.field]);
      if (value === null) continue;
      const id = `${String(event['device_type'])}|${String(event['device_id'])}|${kind.category}|${kind.field}|${value}`;
      let state = byKey.get(id);
      if (state === undefined) {
        state = {
          key: {
            device_type: event['device_type'] ?? null,
            device_id: event['device_id'] ?? null,
            category: kind.category,
            entity_kind: kind.field,
            entity_value: value,
            entity_ip: kind.shape === 'ip' ? value : null,
            entity_port: kind.shape === 'port' ? Number(value) : null,
          },
          days: new Map(),
        };
        byKey.set(id, state);
      }
      const day = Math.floor(at / DAY_MS) * DAY_MS;
      const current = state.days.get(day);
      if (current === undefined) state.days.set(day, { events: 1, first: at, last: at });
      else {
        current.events += 1;
        current.first = Math.min(current.first, at);
        current.last = Math.max(current.last, at);
      }
    }
  }
  const out = [...byKey.values()];
  cache.set(events, out);
  return out;
}

/** 기간 → 개체 행(IR §3.4 날 단위). 기간과 겹친 날에 레코드가 없는 개체는 행이 없다. */
export function entityRows(events: readonly MockEvent[], range: { readonly from: string; readonly to: string }): MockEvent[] {
  const fromDay = Math.floor(Date.parse(range.from) / DAY_MS) * DAY_MS;
  const toMs = Date.parse(range.to);
  const toDay = Math.ceil(toMs / DAY_MS) * DAY_MS;
  const rows: MockEvent[] = [];
  for (const state of states(events)) {
    let events_ = 0;
    let days = 0;
    let last = -Infinity;
    let first = Infinity;
    for (const [day, value] of state.days) {
      if (day < toDay) first = Math.min(first, value.first);
      if (day >= fromDay && day < toDay) {
        events_ += value.events;
        days += 1;
        last = Math.max(last, value.last);
      }
    }
    if (days === 0) continue;
    rows.push({
      ...state.key,
      entity_first_seen: new Date(first).toISOString(),
      entity_last_seen: new Date(last).toISOString(),
      entity_events: events_,
      entity_days: days,
      // 질의 기간 조건(inRange)이 보는 시각 — 날 단위로 이미 골랐으므로 기간 안 값으로 둔다.
      event_time: new Date(Math.min(Math.max(last, Date.parse(range.from)), toMs - 1)).toISOString(),
    });
  }
  return rows;
}
