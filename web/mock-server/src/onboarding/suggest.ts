/**
 * 목의 규칙 기반 매핑 제안 (docs/ui/log-onboarding.md §8, 결정 필요 D3).
 *
 * 규칙은 **장비 이름을 보지 않는다**(ADR-0009). 필드 이름의 별칭과 값 모양만 본다. 별칭 표는 흔한 로그
 * 형식(CEF 확장 키, 클라우드 감사 JSON, syslog kv)의 일반 이름이다.
 */
import type {
  ClassSuggestion,
  ConfidenceLevel,
  FieldMapping,
  FieldSuggestion,
  LogFormat,
  MappingDocument,
  MappingSuggestion,
  ScalarValue,
  SourceField,
  SuggestionReason,
  TransformKind,
  ValueShape,
} from '@web/api-client';
import { OCSF_VERSION, ocsfAttribute, ocsfClass } from './ocsf-catalog.ts';
import type { ParsedFields } from './parse.ts';

/** 명세 `ConfidenceLevel`의 v0 권장 문턱. */
export function levelOf(confidence: number): ConfidenceLevel {
  if (confidence >= 0.8) return 'high';
  if (confidence >= 0.5) return 'medium';
  return 'low';
}

const round2 = (value: number): number => Math.round(value * 100) / 100;

// ---------- 값 모양 ----------

const IPV4 = /^(25[0-5]|2[0-4]\d|1?\d?\d)(\.(25[0-5]|2[0-4]\d|1?\d?\d)){3}$/;
const IPV6 = /^[0-9a-fA-F:]{2,39}$/;
const MAC = /^([0-9a-fA-F]{2}[:-]){5}[0-9a-fA-F]{2}$/;
const RFC3339 = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d+)?(Z|[+-]\d{2}:\d{2})$/;
const DATETIME = /^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/;
const EPOCH_MS = /^1\d{12}$/;
const EPOCH_S = /^1\d{9}$/;

function shapeOf(name: string, values: readonly string[]): ValueShape {
  const present = values.filter((value) => value.length > 0);
  if (present.length === 0) return 'empty';
  const all = (test: (value: string) => boolean): boolean => present.every(test);
  if (all((v) => IPV4.test(v))) return 'ipv4';
  if (all((v) => v.includes(':') && IPV6.test(v) && !MAC.test(v))) return 'ipv6';
  if (all((v) => MAC.test(v))) return 'mac';
  if (all((v) => RFC3339.test(v) || DATETIME.test(v) || EPOCH_MS.test(v))) return 'timestamp';
  if (all((v) => /^\d+$/.test(v))) {
    const lower = name.toLowerCase();
    if ((lower.includes('port') || lower === 'spt' || lower === 'dpt') && all((v) => Number(v) <= 65535)) return 'port';
    return 'integer';
  }
  if (all((v) => /^-?\d+(\.\d+)?$/.test(v))) return 'number';
  if (all((v) => /^https?:\/\//.test(v))) return 'url';
  if (new Set(present).size <= 4 && present.length >= 4) return 'enum_like';
  return 'text';
}

function timeFormatOf(values: readonly string[]): string {
  const sample = values.find((value) => value.length > 0) ?? '';
  if (EPOCH_MS.test(sample)) return 'epoch_ms';
  if (EPOCH_S.test(sample)) return 'epoch_s';
  if (DATETIME.test(sample)) return 'datetime';
  return 'rfc3339';
}

// ---------- 별칭 ----------

interface Alias {
  readonly path: string;
  readonly transform: TransformKind;
  /** 값 → 결과(dict). 샘플에 나온 값만 남긴다. */
  readonly dict?: Readonly<Record<string, ScalarValue>>;
}

/** 소문자 이름 → OCSF 경로. 확인 필요인 경로는 카탈로그 설명에 표시되어 있다. */
const ALIASES: Readonly<Record<string, Alias>> = {
  src: { path: 'src_endpoint.ip', transform: 'copy' },
  srcip: { path: 'src_endpoint.ip', transform: 'copy' },
  sourceipaddress: { path: 'src_endpoint.ip', transform: 'copy' },
  sourceaddress: { path: 'src_endpoint.ip', transform: 'copy' },
  client_ip: { path: 'src_endpoint.ip', transform: 'copy' },
  dst: { path: 'dst_endpoint.ip', transform: 'copy' },
  dstip: { path: 'dst_endpoint.ip', transform: 'copy' },
  destinationaddress: { path: 'dst_endpoint.ip', transform: 'copy' },
  spt: { path: 'src_endpoint.port', transform: 'copy' },
  srcport: { path: 'src_endpoint.port', transform: 'copy' },
  sourceport: { path: 'src_endpoint.port', transform: 'copy' },
  dpt: { path: 'dst_endpoint.port', transform: 'copy' },
  dstport: { path: 'dst_endpoint.port', transform: 'copy' },
  destinationport: { path: 'dst_endpoint.port', transform: 'copy' },
  shost: { path: 'src_endpoint.hostname', transform: 'copy' },
  dhost: { path: 'dst_endpoint.hostname', transform: 'copy' },
  proto: { path: 'connection_info.protocol_name', transform: 'copy' },
  protocol: { path: 'connection_info.protocol_name', transform: 'copy' },
  in: { path: 'traffic.bytes_in', transform: 'copy' },
  bytesin: { path: 'traffic.bytes_in', transform: 'copy' },
  out: { path: 'traffic.bytes_out', transform: 'copy' },
  bytesout: { path: 'traffic.bytes_out', transform: 'copy' },
  act: { path: 'action_id', transform: 'dict', dict: { allow: 1, accept: 1, permit: 1, deny: 2, drop: 2, block: 2, reject: 2 } },
  action_id: { path: 'action_id', transform: 'copy' },
  devicedirection: { path: 'connection_info.direction_id', transform: 'dict', dict: { '0': 1, '1': 2 } },
  rt: { path: 'time', transform: 'time' },
  time: { path: 'time', transform: 'time' },
  timestamp: { path: 'time', transform: 'time' },
  eventtime: { path: 'time', transform: 'time' },
  msg: { path: 'message', transform: 'copy' },
  message: { path: 'message', transform: 'copy' },
  'cef.name': { path: 'message', transform: 'copy' },
  requestid: { path: 'metadata.uid', transform: 'copy' },
  event_id: { path: 'metadata.uid', transform: 'copy' },
  user: { path: 'user.name', transform: 'copy' },
  username: { path: 'user.name', transform: 'copy' },
  suser: { path: 'user.name', transform: 'copy' },
  'useridentity.username': { path: 'actor.user.name', transform: 'copy' },
  eventname: { path: 'api.operation', transform: 'copy' },
  operation: { path: 'api.operation', transform: 'copy' },
  region: { path: 'cloud.region', transform: 'copy' },
  status: { path: 'status_id', transform: 'dict', dict: { success: 1, succeeded: 1, ok: 1, failure: 2, failed: 2, fail: 2 } },
};

/** class를 가리키는 이름 단서. 장비 이름이 아니라 일반 단어다. */
const CLASS_HINTS: readonly { readonly words: readonly string[]; readonly classUid: number }[] = [
  { words: ['login', 'logon', 'logout', 'auth'], classUid: 3002 },
  { words: ['eventname', 'operation', 'api'], classUid: 6003 },
  { words: ['signature', 'alert', 'attack', 'threat'], classUid: 2004 },
  { words: ['act', 'dpt', 'spt', 'proto'], classUid: 4001 },
];

const SUGGESTABLE_CLASSES = [4001, 2004, 3002, 6003];

// ---------- 필드 ----------

/** 샘플들에서 필드별 값을 모은다(서로 다른 값 최대 5개, 각 256자). */
export function collectSourceFields(parsed: readonly ParsedFields[]): SourceField[] {
  const order: string[] = [];
  const values = new Map<string, string[]>();
  const present = new Map<string, number>();
  for (const fields of parsed) {
    for (const [name, value] of fields) {
      if (!values.has(name)) {
        if (order.length >= 512) continue;
        order.push(name);
        values.set(name, []);
      }
      present.set(name, (present.get(name) ?? 0) + 1);
      const seen = values.get(name);
      if (seen !== undefined && seen.length < 5 && !seen.includes(value.slice(0, 256))) seen.push(value.slice(0, 256));
    }
  }
  const total = Math.max(1, parsed.length);
  return order.map((name) => {
    const all = parsed.map((fields) => fields.get(name) ?? '').filter((value) => value.length > 0);
    return {
      name,
      shape: shapeOf(name.split('.').at(-1) ?? name, all),
      sample_values: values.get(name) ?? [],
      present_ratio: round2((present.get(name) ?? 0) / total),
    };
  });
}

interface Proposal {
  readonly suggestion: FieldSuggestion;
  readonly dict?: Readonly<Record<string, ScalarValue>>;
  readonly timeFormat?: string;
}

function proposeByName(field: SourceField): Proposal | null {
  const lower = field.name.toLowerCase();
  const leaf = lower.split('.').at(-1) ?? lower;
  const exact = ALIASES[lower];
  const alias = exact ?? ALIASES[leaf];
  if (alias === undefined) return null;
  const reasons: SuggestionReason[] = [
    exact !== undefined && lower === alias.path
      ? { kind: 'name_match', detail: `이름이 OCSF 속성 ${alias.path}와 같다` }
      : { kind: 'name_alias', detail: `'${field.name}'는 ${alias.path}의 알려진 별칭이다` },
  ];
  let confidence = exact !== undefined ? 0.85 : 0.7;
  const shapeFits = shapeAgrees(alias.path, field.shape);
  if (shapeFits === true) {
    confidence += 0.1;
    reasons.push({ kind: 'value_shape', detail: `값 모양(${field.shape})이 대상과 맞다` });
  } else if (shapeFits === false) {
    confidence -= 0.35;
    reasons.push({ kind: 'value_shape', detail: `값 모양(${field.shape})이 대상 타입과 다르다` });
  }
  let dict: Record<string, ScalarValue> | undefined;
  if (alias.dict !== undefined) {
    dict = {};
    for (const value of field.sample_values) {
      const mapped = alias.dict[value.toLowerCase()];
      if (mapped !== undefined) dict[value] = mapped;
    }
    const unknown = field.sample_values.filter((value) => alias.dict?.[value.toLowerCase()] === undefined);
    if (unknown.length > 0) {
      confidence -= 0.2;
      reasons.push({ kind: 'value_shape', detail: `사전에 없는 값이 있다: ${unknown.slice(0, 3).join(', ')}` });
    }
  }
  const timeFormat = alias.transform === 'time' ? timeFormatOf(field.sample_values) : undefined;
  const capped = round2(Math.min(0.97, Math.max(0.05, confidence)));
  return {
    suggestion: {
      source: field.name,
      target_path: alias.path,
      flat_name: null,
      transform: alias.transform,
      confidence: capped,
      level: levelOf(capped),
      reasons,
    },
    dict,
    timeFormat,
  };
}

/** `true` 맞음, `false` 어긋남, `null` 판단 못 함. */
function shapeAgrees(path: string, shape: ValueShape): boolean | null {
  if (path.endsWith('.ip')) return shape === 'ipv4' || shape === 'ipv6';
  if (path.endsWith('.port')) return shape === 'port' || shape === 'integer';
  if (path === 'time') return shape === 'timestamp';
  if (path.startsWith('traffic.')) return shape === 'integer';
  return null;
}

/** 이름으로 못 정한 필드를 값 모양으로 추정한다(낮은 확신도). */
function proposeByShape(field: SourceField, taken: ReadonlySet<string>): Proposal | null {
  const byShape = (path: string, confidence: number, detail: string, transform: TransformKind = 'copy'): Proposal => ({
    suggestion: {
      source: field.name,
      target_path: path,
      flat_name: null,
      transform,
      confidence,
      level: levelOf(confidence),
      reasons: [{ kind: 'value_shape', detail }],
    },
    timeFormat: transform === 'time' ? timeFormatOf(field.sample_values) : undefined,
  });
  if (field.shape === 'timestamp' && !taken.has('time')) {
    return byShape('time', 0.6, '값이 시각 모양이고 시각 매핑이 아직 없다', 'time');
  }
  if (field.shape === 'ipv4' || field.shape === 'ipv6') {
    if (!taken.has('src_endpoint.ip')) return byShape('src_endpoint.ip', 0.45, '이름 단서 없이 IP 모양만 맞다(첫 번째 IP)');
    if (!taken.has('dst_endpoint.ip')) return byShape('dst_endpoint.ip', 0.4, '이름 단서 없이 IP 모양만 맞다(두 번째 IP)');
  }
  return null;
}

function unmappedSuggestion(field: SourceField): FieldSuggestion {
  return {
    source: field.name,
    target_path: null,
    flat_name: null,
    transform: 'copy',
    confidence: 0.3,
    level: 'low',
    reasons: [{ kind: 'value_shape', detail: '맞는 OCSF 속성을 찾지 못했다 — unmapped로 둔다' }],
  };
}

// ---------- class ----------

function scoreClasses(proposals: readonly Proposal[], fields: readonly SourceField[], format: LogFormat): ClassSuggestion[] {
  const names = fields.map((field) => field.name.toLowerCase());
  const ranked = SUGGESTABLE_CLASSES.map((classUid) => {
    const definition = ocsfClass(classUid);
    let score = 0;
    let matched = 0;
    for (const proposal of proposals) {
      const path = proposal.suggestion.target_path;
      if (path === null || ocsfAttribute(classUid, path) === undefined) continue;
      // base 속성(시각·메시지)은 모든 class에 있어 구분에 쓰지 않는다.
      if (ocsfAttribute(0, path) !== undefined) continue;
      matched += 1;
      score += proposal.suggestion.confidence;
    }
    const reasons: SuggestionReason[] = [];
    if (matched > 0) reasons.push({ kind: 'name_alias', detail: `제안한 속성 ${matched}개가 이 class에 있다` });
    const hint = CLASS_HINTS.find((candidate) => candidate.classUid === classUid);
    const hinted = (hint?.words ?? []).filter((word) =>
      names.some((name) => name === word || name.endsWith(`.${word}`)) ||
      fields.some((field) => field.sample_values.some((value) => value.toLowerCase() === word)),
    );
    if (hinted.length > 0) {
      score += 0.8 * hinted.length;
      reasons.push({ kind: 'name_alias', detail: `단서 단어: ${hinted.join(', ')}` });
    }
    if (format === 'cef' && classUid === 4001 && names.includes('act')) {
      reasons.push({ kind: 'header_pattern', detail: 'CEF 확장에 act(허용·차단)가 있다' });
    }
    return { classUid, name: definition?.name ?? String(classUid), score, reasons };
  }).sort((a, b) => b.score - a.score);

  const top = ranked[0]?.score ?? 0;
  const second = ranked[1]?.score ?? 0;
  return ranked
    .filter((entry) => entry.score > 0)
    .map((entry, index) => {
      // 1등과 2등의 차이가 클수록 확신한다. 단서가 거의 없으면 낮게 둔다.
      const margin = top > 0 ? (entry.score - (index === 0 ? second : top)) / top : 0;
      const base = index === 0 ? 0.45 + Math.min(0.5, margin * 0.6 + Math.min(entry.score, 4) * 0.05) : 0.2 * (entry.score / Math.max(top, 1));
      const confidence = round2(Math.min(0.95, Math.max(0.05, base)));
      return {
        class_uid: entry.classUid,
        class_name: entry.name,
        activity_id: defaultActivity(entry.classUid),
        confidence,
        level: levelOf(confidence),
        reasons: entry.reasons,
      };
    });
}

function defaultActivity(classUid: number): number | null {
  switch (classUid) {
    case 4001:
      return 6; // Traffic: 방화벽 세션 로그는 대부분 트래픽 기록이다.
    case 2004:
      return 1; // Create: 새 탐지.
    default:
      return null; // 이벤트마다 다르다 — 필드에서 온다.
  }
}

/** activity를 필드에서 정해야 하는 class의 대상 필드와 값 표. */
function activityFromField(classUid: number, fields: readonly SourceField[]): MappingDocument['event_class']['activity'] {
  const find = (name: string): SourceField | undefined => fields.find((field) => field.name.toLowerCase() === name);
  if (classUid === 3002) {
    const action = find('action');
    if (action !== undefined) {
      const values: Record<string, number> = {};
      for (const value of action.sample_values) {
        const lower = value.toLowerCase();
        if (lower.includes('logout') || lower.includes('logoff')) values[value] = 2;
        else if (lower.includes('login') || lower.includes('logon')) values[value] = 1;
      }
      return { mode: 'field', from: action.name, values, activity_id: null };
    }
  }
  if (classUid === 6003) {
    const operation = find('eventname') ?? find('operation');
    if (operation !== undefined) {
      const values: Record<string, number> = {};
      for (const value of operation.sample_values) {
        if (/^(Create|Put|Add)/.test(value)) values[value] = 1;
        else if (/^(Get|List|Describe|Read)/.test(value)) values[value] = 2;
        else if (/^(Update|Modify|Set)/.test(value)) values[value] = 3;
        else if (/^(Delete|Remove)/.test(value)) values[value] = 4;
      }
      return { mode: 'field', from: operation.name, values, activity_id: null };
    }
  }
  return { mode: 'const', activity_id: defaultActivity(classUid) ?? 0, from: null, values: null };
}

// ---------- 전체 ----------

export interface SuggestInput {
  readonly candidateId: string | null;
  readonly format: LogFormat;
  readonly formatConfidence: number;
  readonly parsed: readonly ParsedFields[];
  readonly sampleIds: readonly string[];
  readonly listener: string;
  readonly signature: string;
  readonly suggestedName: string | null;
  /** 관리자가 먼저 고른 class. 없으면 점수로 고른다. */
  readonly classUid?: number;
  /** 붙여넣은 CSV의 칸 이름 줄(J44): `col_N` → 이름. 이름으로 별칭을 찾고 `from`은 칸 번호로 둔다. */
  readonly labels?: ReadonlyMap<string, string>;
  /** CSV 구분자(붙여넣기에서 고른 것). 없으면 쉼표. */
  readonly csvDelimiter?: string;
  /** 관리자가 붙인 로그 이름. */
  readonly logName?: string | null;
}

export function suggest(input: SuggestInput): MappingSuggestion {
  const sourceFields = collectSourceFields(input.parsed);
  const proposals: Proposal[] = [];
  const taken = new Set<string>();
  const byName = new Map<string, Proposal>();
  for (const field of sourceFields) {
    const label = input.labels?.get(field.name);
    const named = label === undefined ? proposeByName(field) : proposeByName({ ...field, name: label });
    const proposal = named === null ? null : { ...named, suggestion: { ...named.suggestion, source: field.name } };
    if (proposal === null || proposal.suggestion.target_path === null) continue;
    if (taken.has(proposal.suggestion.target_path)) continue; // 먼저 온 것이 이긴다. 둘째는 unmapped로.
    taken.add(proposal.suggestion.target_path);
    byName.set(field.name, proposal);
  }
  for (const field of sourceFields) {
    const proposal = byName.get(field.name) ?? proposeByShape(field, taken);
    if (proposal?.suggestion.target_path != null) taken.add(proposal.suggestion.target_path);
    proposals.push(proposal ?? { suggestion: unmappedSuggestion(field) });
  }

  const classes = scoreClasses(proposals, sourceFields, input.format);
  const chosenUid = input.classUid ?? classes[0]?.class_uid ?? 0;

  const fieldMappings: FieldMapping[] = [];
  const fieldSuggestions: FieldSuggestion[] = [];
  for (const proposal of proposals) {
    const path = proposal.suggestion.target_path;
    const attribute = path === null ? undefined : ocsfAttribute(chosenUid, path);
    // 고른 class에 없는 속성은 제안하지 않는다(unmapped로 낮춘다).
    const suggestion: FieldSuggestion =
      path !== null && attribute === undefined
        ? {
            ...proposal.suggestion,
            target_path: null,
            confidence: 0.3,
            level: 'low',
            reasons: [...proposal.suggestion.reasons, { kind: 'name_alias', detail: `${path}는 고른 class에 없다` }],
          }
        : { ...proposal.suggestion, flat_name: attribute?.flat_name ?? null };
    suggestion.disposition = suggestion.target_path === null ? 'unmapped' : 'promote';
    suggestion.source_label = input.labels?.get(suggestion.source) ?? null;
    fieldSuggestions.push(suggestion);
    fieldMappings.push(toFieldMapping(suggestion, proposal));
  }

  const eventCodeField = sourceFields.find((field) =>
    ['cef.signature_id', 'leef.event_id', 'eventname', 'event_code'].includes(field.name.toLowerCase()),
  );
  const vendorField = sourceFields.find((field) => field.name === 'cef.device_vendor' || field.name === 'leef.vendor');
  const productField = sourceFields.find((field) => field.name === 'cef.device_product' || field.name === 'leef.product');

  const mapping: MappingDocument = {
    ocsf_version: OCSF_VERSION,
    format: input.format,
    identification: { conditions: identificationFor(input, vendorField, productField), priority: 100 },
    source: {
      vendor_name: vendorField?.sample_values[0] ?? '확인 필요',
      product_name: productField?.sample_values[0] ?? input.suggestedName ?? '확인 필요',
      log_name: input.logName ?? null,
      event_code_from: eventCodeField?.name ?? null,
    },
    event_class: { class_uid: chosenUid, activity: activityFromField(chosenUid, sourceFields) },
    fields: fieldMappings,
    unlisted_fields: 'unmapped',
  };
  if (input.format === 'csv') mapping.format_options = { csv_delimiter: input.csvDelimiter ?? ',', csv_has_header: false };

  return {
    candidate_id: input.candidateId,
    method: 'rules',
    ocsf_version: OCSF_VERSION,
    detected_format: input.format,
    format_confidence: input.formatConfidence,
    source_fields: sourceFields,
    class_candidates: classes,
    field_suggestions: fieldSuggestions,
    mapping,
    sample_ids: [...input.sampleIds],
  };
}

function toFieldMapping(suggestion: FieldSuggestion, proposal: Proposal): FieldMapping {
  if (suggestion.target_path === null) {
    return { from: [suggestion.source], disposition: 'unmapped', transform: 'copy', target_path: null, flat_name: null };
  }
  const mapping: FieldMapping = {
    from: [suggestion.source],
    disposition: 'promote',
    target_path: suggestion.target_path,
    flat_name: suggestion.flat_name,
    transform: suggestion.transform,
  };
  if (suggestion.transform === 'time') {
    mapping.time_format = proposal.timeFormat ?? 'rfc3339';
    mapping.timezone = 'UTC';
  }
  if (suggestion.transform === 'dict') {
    mapping.dict_values = { ...(proposal.dict ?? {}) };
    mapping.on_unknown = 'keep_raw';
  }
  return mapping;
}

function identificationFor(
  input: SuggestInput,
  vendor: SourceField | undefined,
  product: SourceField | undefined,
): MappingDocument['identification']['conditions'] {
  const conditions: MappingDocument['identification']['conditions'] = [
    { kind: 'listener', field: null, value: input.listener },
  ];
  if (vendor?.sample_values[0] !== undefined) {
    conditions.push({ kind: 'header_equals', field: 'device_vendor', value: vendor.sample_values[0] });
  }
  if (product?.sample_values[0] !== undefined) {
    conditions.push({ kind: 'header_equals', field: 'device_product', value: product.sample_values[0] });
  }
  return conditions;
}
