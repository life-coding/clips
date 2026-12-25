/**
 * 목의 매핑 검증과 미리보기 실행 (`POST /api/v1/ingest/mapping-preview`).
 *
 * 실제로는 ingest와 **같은 컴파일러**로 돌려야 미리보기와 실제가 어긋나지 않는다(결정 필요 D1).
 * 목은 화면이 볼 결과 모양과 상태(ok·partial·failed·not_identified)를 재현하는 데까지만 한다.
 */
import type {
  FieldMapping,
  LogSample,
  MappingDocument,
  MappingIssue,
  PreviewResponse,
  PreviewRow,
  ScalarValue,
} from '@web/api-client';
import { dictionary } from '../catalog.ts';
import { OCSF_VERSION, ocsfAttribute, ocsfClass } from './ocsf-catalog.ts';
import { parseByFormat, type ParsedFields } from './parse.ts';

/** 목이 아는 시각 형식. 앞 넷은 `schema/model/transforms.json`, 뒤 둘은 새 로그용 제안이다(결정 필요 D12). */
export const TIME_FORMATS = ['epoch_s', 'epoch_ms', 'yyyymmdd_hhmmss', 'basic_iso_ms', 'rfc3339', 'datetime'] as const;

// ---------- 검증 ----------

export function validateMapping(mapping: MappingDocument): MappingIssue[] {
  const issues: MappingIssue[] = [];
  const add = (pointer: string, severity: MappingIssue['severity'], message: string): void => {
    if (issues.length < 512) issues.push({ pointer, severity, message });
  };
  const eventClass = ocsfClass(mapping.event_class.class_uid);
  if (eventClass === undefined) {
    add('/event_class/class_uid', 'error', `지원하지 않는 OCSF class ${mapping.event_class.class_uid}`);
  }
  const activity = mapping.event_class.activity;
  if (activity.mode === 'const') {
    const known = eventClass?.activities.some((candidate) => candidate.id === activity.activity_id) ?? false;
    if (!known) add('/event_class/activity/activity_id', 'error', 'class에 없는 activity_id다');
  } else if (activity.from == null || activity.from.length === 0) {
    add('/event_class/activity/from', 'error', 'activity를 정할 원본 필드가 없다');
  }
  if (mapping.source.vendor_name.trim().length === 0 || mapping.source.vendor_name === '확인 필요') {
    add('/source/vendor_name', 'error', '벤더 이름(metadata.product.vendor_name)을 적는다 — 로그 유형 식별에 쓴다');
  }
  if (mapping.source.product_name.trim().length === 0 || mapping.source.product_name === '확인 필요') {
    add('/source/product_name', 'error', '제품 이름(metadata.product.name)을 적는다 — OCSF 1.10.0은 name·uid 중 하나가 있어야 한다');
  }
  if (mapping.ocsf_version !== OCSF_VERSION) {
    add('/ocsf_version', 'error', `OCSF 버전은 플랫폼 고정값 ${OCSF_VERSION}이어야 한다(ADR-0011 §2)`);
  }
  mapping.identification.conditions.forEach((condition, index) => {
    const needsField = ['header_equals', 'field_equals', 'field_exists'].includes(condition.kind);
    const needsValue = condition.kind !== 'field_exists';
    if (needsField && (condition.field == null || condition.field.length === 0)) {
      add(`/identification/conditions/${index}/field`, 'error', '필드 이름이 없다');
    }
    if (needsValue && (condition.value == null || condition.value.length === 0)) {
      add(`/identification/conditions/${index}/value`, 'error', '값이 없다');
    }
  });

  const flatNames = new Map<string, number>();
  let timeMapped = false;
  mapping.fields.forEach((field, index) => {
    validateField(field, index, mapping.event_class.class_uid, add);
    if (field.disposition === 'promote' || field.disposition === 'path_only') {
      const name = field.flat_name ?? '';
      const first = flatNames.get(name);
      if (name.length > 0 && first !== undefined) {
        add(`/fields/${index}/flat_name`, 'error', `저장 이름 ${name}이 ${first}번 줄과 겹친다`);
      } else if (name.length > 0) {
        flatNames.set(name, index);
      }
    }
    if (field.disposition === 'promote' && field.target_path === 'time') timeMapped = true;
  });
  if (!timeMapped) add('/fields', 'warning', 'OCSF 필수 속성 time이 매핑되지 않았다 — 수신 시각으로 채운다');
  return issues;
}

type AddIssue = (pointer: string, severity: MappingIssue['severity'], message: string) => void;

function validateField(field: FieldMapping, index: number, classUid: number, add: AddIssue): void {
  const at = `/fields/${index}`;
  const arity = field.from.length;
  if (field.transform === 'const' && arity !== 0) add(`${at}/from`, 'error', 'const는 원본 필드를 쓰지 않는다');
  if (field.transform === 'sum' && arity < 2) add(`${at}/from`, 'error', 'sum은 원본 필드가 둘 이상이다');
  if (field.transform !== 'const' && field.transform !== 'sum' && arity !== 1) {
    add(`${at}/from`, 'error', '원본 필드가 하나여야 한다');
  }
  if (field.disposition === 'promote' || field.disposition === 'path_only') {
    if (field.target_path == null || field.target_path.length === 0) {
      add(`${at}/target_path`, 'error', '대상 OCSF 경로를 고른다');
    } else if (field.disposition === 'promote' && ocsfAttribute(classUid, field.target_path) === undefined) {
      // ADR-0011 §9-4: 승격은 기존 공통·카테고리 필드로만. 새 공통 필드는 만들 수 없다.
      add(`${at}/target_path`, 'error', `${field.target_path}는 승격할 수 있는 기존 필드가 아니다`);
    }
    if ((field.flat_name ?? '').length === 0) add(`${at}/flat_name`, 'error', '저장 이름이 없다');
  }
  if (field.disposition === 'promote' && field.target_path != null) {
    const expected = ocsfAttribute(classUid, field.target_path)?.flat_name;
    if (expected !== undefined && field.flat_name !== expected) {
      add(`${at}/flat_name`, 'error', `승격한 필드의 저장 이름은 ${expected}로 정해져 있다`);
    }
  }
  if (field.transform === 'time' && !TIME_FORMATS.includes((field.time_format ?? '') as (typeof TIME_FORMATS)[number])) {
    add(`${at}/time_format`, 'error', '시각 형식을 고른다');
  }
  if (field.transform === 'dict' && field.dict_table == null && (field.dict_values == null || Object.keys(field.dict_values).length === 0)) {
    add(`${at}/dict_values`, 'error', '사전 값이 비었다');
  }
}

// ---------- 실행 ----------

/** 원본이 들어온 리스너를 식별 조건의 `listener` 값 모양(`udp:514`)으로. */
export function listenerKey(sample: LogSample): string {
  return `${sample.listener.protocol}:${sample.listener.port}`;
}

export function runPreview(mapping: MappingDocument, samples: readonly LogSample[], nowMs: number): PreviewResponse {
  const stats = mapping.fields.map((_, index) => ({ index, applied: 0, failed: 0, empty: 0 }));
  const summary = { total: samples.length, ok: 0, partial: 0, failed: 0, not_identified: 0 };
  let sourceFieldsSeen = 0;
  let sourceFieldsStored = 0;
  const rows: PreviewRow[] = [];
  const options = {
    csvDelimiter: mapping.format_options?.csv_delimiter,
    kvPairSeparator: mapping.format_options?.kv_pair_separator,
    kvValueSeparator: mapping.format_options?.kv_value_separator,
  };

  for (const sample of samples) {
    const parsed = parseByFormat(sample.raw, mapping.format, options);
    if (parsed === null) {
      summary.failed += 1;
      rows.push({ sample_id: sample.id, status: 'failed', input: {}, output: {}, unmapped: {}, errors: [{ field: '', reason: `${mapping.format} 형식으로 나눌 수 없다` }] });
      continue;
    }
    const input = Object.fromEntries(parsed);
    const unmatched = firstUnmatched(mapping, parsed, sample);
    if (unmatched !== null) {
      summary.not_identified += 1;
      // 명세 PreviewRow.errors: 미식별 줄도 이유를 한 줄 준다(J44).
      rows.push({ sample_id: sample.id, status: 'not_identified', input, output: {}, unmapped: {}, errors: [{ field: '', reason: unmatched }] });
      continue;
    }
    const outcome = applyFields(mapping, parsed, stats);
    sourceFieldsSeen += parsed.size;
    sourceFieldsStored += outcome.stored.size;
    const status = outcome.errors.length > 0 ? 'partial' : 'ok';
    summary[status] += 1;
    rows.push({
      sample_id: sample.id,
      status,
      input,
      output: { ...constantsFor(mapping, parsed), ...outcome.output },
      unmapped: outcome.unmapped,
      errors: outcome.errors.slice(0, 64),
    });
  }

  const identified = summary.ok + summary.partial;
  return {
    evaluated_at: new Date(nowMs).toISOString(),
    summary: {
      ...summary,
      mapped_field_ratio: identified === 0 || sourceFieldsSeen === 0 ? null : Math.round((sourceFieldsStored / sourceFieldsSeen) * 1000) / 1000,
    },
    field_stats: stats,
    rows,
    issues: validateMapping(mapping),
  };
}

/** 맞지 않는 첫 식별 조건의 설명(server MappingPreview와 같은 문장). 모두 맞으면 `null`. */
function firstUnmatched(mapping: MappingDocument, parsed: ParsedFields, sample: LogSample): string | null {
  const conditions = mapping.identification.conditions;
  for (let index = 0; index < conditions.length; index += 1) {
    const condition = conditions[index];
    if (condition === undefined || matches(condition, parsed, sample)) continue;
    const field = condition.field == null ? '' : ` ${condition.field.slice(0, 32)}`;
    const value = condition.value == null ? '' : ` = ${condition.value.slice(0, 32)}`;
    return `식별 조건 ${index + 1}(${condition.kind}${field}${value})에 맞지 않는다`;
  }
  return null;
}

function matches(condition: MappingDocument['identification']['conditions'][number], parsed: ParsedFields, sample: LogSample): boolean {
  const value = condition.value ?? '';
  switch (condition.kind) {
    case 'listener':
      return value === listenerKey(sample);
    case 'sender_cidr':
      return inCidr(sample.sender_ip, value);
    case 'header_equals':
      return headerValue(parsed, condition.field ?? '') === value;
    case 'field_equals':
      return parsed.get(condition.field ?? '') === value;
    case 'field_exists':
      return parsed.has(condition.field ?? '');
    case 'raw_prefix':
      return sample.raw.startsWith(value);
    default: {
      const unreachable: never = condition.kind;
      throw new Error(`모르는 식별 조건: ${String(unreachable)}`);
    }
  }
}

function headerValue(parsed: ParsedFields, header: string): string | undefined {
  return parsed.get(`cef.${header}`) ?? parsed.get(`leef.${header}`);
}

function inCidr(ip: string, cidr: string): boolean {
  const [base, bitsText] = cidr.split('/');
  const bits = Number(bitsText ?? '32');
  const a = ipv4ToInt(ip);
  const b = ipv4ToInt(base ?? '');
  if (a === null || b === null || !Number.isInteger(bits) || bits < 0 || bits > 32) return false;
  const mask = bits === 0 ? 0 : (~0 << (32 - bits)) >>> 0;
  return (a & mask) >>> 0 === (b & mask) >>> 0;
}

function ipv4ToInt(ip: string): number | null {
  const parts = ip.split('.');
  if (parts.length !== 4) return null;
  let result = 0;
  for (const part of parts) {
    const octet = Number(part);
    if (!/^\d{1,3}$/.test(part) || octet > 255) return null;
    result = result * 256 + octet;
  }
  return result >>> 0;
}

function constantsFor(mapping: MappingDocument, parsed: ParsedFields): Record<string, ScalarValue> {
  const eventClass = ocsfClass(mapping.event_class.class_uid);
  const activity = mapping.event_class.activity;
  let activityId: number;
  if (activity.mode === 'const') {
    activityId = activity.activity_id ?? 0;
  } else {
    const value = parsed.get(activity.from ?? '') ?? '';
    activityId = activity.values?.[value] ?? 99; // 표에 없는 값은 99 Other (ActivitySpec 설명).
  }
  return {
    class_uid: mapping.event_class.class_uid,
    category_uid: eventClass?.category_uid ?? null,
    activity_id: activityId,
    // OCSF: type_uid = class_uid * 100 + activity_id (base_event, ADR-0011 확인 표).
    type_uid: mapping.event_class.class_uid * 100 + activityId,
    vendor_name: mapping.source.vendor_name,
    product_name: mapping.source.product_name,
    log_name: mapping.source.log_name ?? null,
    event_code: mapping.source.event_code_from == null ? null : (parsed.get(mapping.source.event_code_from) ?? null),
  };
}

interface FieldsOutcome {
  readonly output: Record<string, ScalarValue>;
  readonly unmapped: Record<string, string>;
  readonly errors: { field: string; reason: string }[];
  /** 저장 컬럼이 된 원본 필드 이름(매핑률 계산). */
  readonly stored: Set<string>;
}

function applyFields(
  mapping: MappingDocument,
  parsed: ParsedFields,
  stats: { applied: number; failed: number; empty: number }[],
): FieldsOutcome {
  const output: Record<string, ScalarValue> = {};
  const unmapped: Record<string, string> = {};
  const errors: { field: string; reason: string }[] = [];
  const stored = new Set<string>();
  const listed = new Set<string>();

  mapping.fields.forEach((field, index) => {
    field.from.forEach((name) => listed.add(name));
    const stat = stats[index];
    if (stat === undefined) return;
    if (field.disposition === 'drop') return;
    if (field.disposition === 'unmapped') {
      for (const name of field.from) {
        const value = parsed.get(name);
        if (value !== undefined) unmapped[name] = value;
      }
      return;
    }
    const values = field.from.map((name) => parsed.get(name));
    if (field.transform !== 'const' && values.every((value) => value === undefined || value === '')) {
      stat.empty += 1;
      return;
    }
    const flat = field.flat_name ?? '';
    const result = transform(field, values, mapping.event_class.class_uid);
    if (result.ok) {
      stat.applied += 1;
      if (flat.length > 0) output[flat] = result.value;
      field.from.forEach((name) => stored.add(name));
    } else {
      stat.failed += 1;
      errors.push({ field: field.from.join('+') || flat, reason: result.reason });
      // 원래 값은 보존한다(transforms.json copy.on_invalid와 같은 뜻).
      for (const name of field.from) {
        const value = parsed.get(name);
        if (value !== undefined) output[`raw.${name}`] = value;
      }
    }
  });

  if (mapping.unlisted_fields === 'unmapped') {
    for (const [name, value] of parsed) {
      if (!listed.has(name)) unmapped[name] = value;
    }
  }
  return { output, unmapped, errors, stored };
}

type TransformResult = { readonly ok: true; readonly value: ScalarValue } | { readonly ok: false; readonly reason: string };

function transform(field: FieldMapping, values: readonly (string | undefined)[], classUid: number): TransformResult {
  const first = values[0] ?? '';
  switch (field.transform) {
    case 'copy': {
      const type = field.target_path == null ? 'string' : (ocsfAttribute(classUid, field.target_path)?.type ?? 'string');
      return convert(first, type);
    }
    case 'const':
      return { ok: true, value: field.const_value ?? null };
    case 'dict': {
      const table = field.dict_values ?? tableFrom(field.dict_table);
      const mapped = table?.[first];
      if (mapped !== undefined) return { ok: true, value: mapped };
      if (field.on_unknown === 'empty') return { ok: true, value: null };
      return { ok: true, value: first };
    }
    case 'time':
      return parseTime(first, field.time_format ?? '', field.timezone ?? 'UTC');
    case 'sum': {
      let total = 0;
      for (const value of values) {
        const number = Number(value ?? '0');
        if (!Number.isFinite(number)) return { ok: false, reason: `숫자가 아니다: ${String(value).slice(0, 32)}` };
        total += number;
      }
      return { ok: true, value: total };
    }
    default: {
      const unreachable: never = field.transform;
      throw new Error(`모르는 변환: ${String(unreachable)}`);
    }
  }
}

function tableFrom(name: string | null | undefined): Record<string, ScalarValue> | null {
  if (name == null) return null;
  const found = dictionary(name);
  if (found === undefined) return null;
  return Object.fromEntries(found.entries.map((entry) => [String(entry.code), entry.label]));
}

function convert(value: string, type: string): TransformResult {
  switch (type) {
    case 'ip':
      return ipv4ToInt(value) !== null || (value.includes(':') && /^[0-9a-fA-F:]+$/.test(value))
        ? { ok: true, value }
        : { ok: false, reason: `IP가 아니다: ${value.slice(0, 32)}` };
    case 'int32':
    case 'int64': {
      if (!/^-?\d+$/.test(value)) return { ok: false, reason: `정수가 아니다: ${value.slice(0, 32)}` };
      return { ok: true, value: Number(value) };
    }
    default:
      return { ok: true, value };
  }
}

function parseTime(value: string, format: string, timezone: string): TransformResult {
  let ms: number;
  switch (format) {
    case 'epoch_ms':
      ms = /^\d{13}$/.test(value) ? Number(value) : Number.NaN;
      break;
    case 'epoch_s':
      ms = /^\d{10}$/.test(value) ? Number(value) * 1000 : Number.NaN;
      break;
    case 'rfc3339':
      ms = /^\d{4}-\d{2}-\d{2}T/.test(value) ? Date.parse(value) : Number.NaN;
      break;
    case 'datetime':
      // 목은 UTC와 고정 오프셋(+09:00)만 안다. IANA 시간대 해석은 실제 엔진의 몫이다.
      ms = /^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/.test(value)
        ? Date.parse(`${value.replace(' ', 'T')}${timezone === 'UTC' ? 'Z' : /^[+-]\d{2}:\d{2}$/.test(timezone) ? timezone : 'Z'}`)
        : Number.NaN;
      break;
    default:
      return { ok: false, reason: `목이 모르는 시각 형식: ${format}` };
  }
  if (!Number.isFinite(ms)) return { ok: false, reason: `${format} 시각이 아니다: ${value.slice(0, 40)}` };
  return { ok: true, value: new Date(ms).toISOString() };
}
