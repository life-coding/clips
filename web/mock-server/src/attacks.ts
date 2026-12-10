/**
 * IR 원천 `attacks` 목(S8, spec/ir/README.md §3.3) — 공격 하나 = 행 하나.
 *
 * 필드 목록은 spec/ir/sources.json을 그대로 읽는다(손으로 쓴 두 번째 목록을 두지 않는다). 행은 목 로그의 ddos 레코드에서
 * (`device_type`, `device_id`, `attack_id`)로 묶어 만든다. 기간 뜻은 "기간과 겹치는 공격"(`attack_started_at < to AND attack_last_seen >= from`)이다.
 * `attack_peak_rate`는 S9대로 연결된 탐지 레코드(같은 장비, `threat_attack_id` = `attack_id`)의 `threat_rate`까지 본다. 연결된 레코드는 행을 만들지 않는다.
 */
import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import type { FieldValue, MockEvent } from './log-store.ts';

const here = dirname(fileURLToPath(import.meta.url));
const SOURCES_PATH = resolve(here, '../../../spec/ir/sources.json');

interface SourcesFile {
  readonly sources: { readonly attacks: { readonly fields: readonly { readonly name: string; readonly type?: string }[] } };
}

const sources = JSON.parse(readFileSync(SOURCES_PATH, 'utf8')) as SourcesFile;

/** `attacks` 원천에서 쓸 수 있는 필드(sources.json). */
export const ATTACK_FIELDS: ReadonlySet<string> = new Set(sources.sources.attacks.fields.map((field) => field.name));

/** `attacks` 원천 필드 → 타입(sources.json, `string[]` 같은 목록 타입 포함). 알약 필드 타입(S11-IA `FilterField.type`)에 쓴다. */
export const ATTACK_FIELD_TYPES: ReadonlyMap<string, string> = new Map(sources.sources.attacks.fields.map((field) => [field.name, field.type ?? 'string']));

/** sources.json `attack_phases` enum 순서. */
const PHASE_ORDER = ['start', 'continue', 'end', 'unknown'] as const;

/** ddos 레코드 → 공격 행. 키가 빈 레코드(`attack_id` 없음)는 행을 만들지 않는다. */
export function attackRows(events: readonly MockEvent[]): MockEvent[] {
  const groups = new Map<string, MockEvent[]>();
  const linkedRates = new Map<string, number>();
  for (const event of events) {
    if (event['category'] === 'threat' && typeof event['threat_attack_id'] === 'string' && typeof event['threat_rate'] === 'number') {
      const key = `${String(event['device_type'])}${String(event['device_id'])}${event['threat_attack_id']}`;
      linkedRates.set(key, Math.max(linkedRates.get(key) ?? 0, event['threat_rate']));
    }
    if (event['category'] !== 'ddos' || typeof event['attack_id'] !== 'string' || event['attack_id'].length === 0) continue;
    const key = `${String(event['device_type'])}\u001f${String(event['device_id'])}\u001f${event['attack_id']}`;
    const group = groups.get(key);
    if (group === undefined) groups.set(key, [event]);
    else group.push(event);
  }
  return [...groups.entries()].map(([key, records]) => {
    const first = records[0] as MockEvent;
    const linked = linkedRates.get(key);
    const times = records.map((record) => String(record['event_time'])).sort();
    const phases = PHASE_ORDER.filter((phase) => records.some((record) => record['attack_phase'] === phase));
    const zones = records.map((record) => record['zone']).filter((zone): zone is string => typeof zone === 'string').sort();
    const rates = records.map((record) => record['rate']).filter((rate): rate is number => typeof rate === 'number');
    const row: Record<string, FieldValue | readonly string[]> = {
      device_type: first['device_type'] ?? null,
      device_id: first['device_id'] ?? null,
      attack_id: first['attack_id'] ?? null,
      zone: zones.at(-1) ?? null,
      attack_started_at: times[0] ?? null,
      attack_last_seen: times.at(-1) ?? null,
      attack_peak_rate: rates.length === 0 && linked === undefined ? null : Math.max(...rates, linked ?? Number.NEGATIVE_INFINITY),
      attack_phases: phases,
      attack_phase_count: phases.length,
      attack_state: phases.includes('end') ? 'closed' : 'open',
      attack_events: records.length,
    };
    return row as MockEvent;
  });
}

/** 공격 행이 `[from, to)`와 겹치는가(README §3.3 시간 뜻). */
export function attackOverlaps(row: MockEvent, range: { readonly from: string; readonly to: string }): boolean {
  const started = Date.parse(String(row['attack_started_at']));
  const last = Date.parse(String(row['attack_last_seen']));
  return started < Date.parse(range.to) && last >= Date.parse(range.from);
}
