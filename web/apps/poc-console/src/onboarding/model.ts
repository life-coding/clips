/**
 * 로그 유형 등록 화면의 순수 로직: 스트림 버퍼, 샘플 고르기 상한, 매핑 편집, 해시 상태.
 *
 * 화면(React)과 떼어 둔 이유는 테스트다 — 상한과 편집 규칙을 DOM 없이 고정한다.
 * 원본은 **적대적 입력**이다. 여기서는 글자로만 다루고, 화면도 HTML로 해석하지 않는다(docs/coding-rules.md §3.2).
 */
import {
  DRAFT_SAMPLE_BYTES_LIMIT,
  DRAFT_SAMPLE_LIMIT,
  sampleBytes,
  type ConfidenceLevel,
  type FieldDisposition,
  type FieldMapping,
  type LogSample,
  type MappingDocument,
  type MappingIssue,
  type MappingSuggestion,
  type OcsfClass,
  type ScalarValue,
} from '@web/api-client';
import type { StatusTone } from '@web/design-system';
import { PATHS } from '@web/shell';

/** 후보마다 브라우저가 들고 있는 최근 원본 수(docs/ui/log-onboarding.md §2.1). 화면을 떠나면 사라진다. */
export const BUFFER_PER_CANDIDATE = 200;

export type StreamBuffer = ReadonlyMap<string, readonly LogSample[]>;

/** 묶음을 후보별 버퍼에 넣는다. 최근 것이 앞이고, 후보당 `BUFFER_PER_CANDIDATE`건을 넘으면 오래된 것을 버린다. */
export function addToBuffer(buffer: StreamBuffer, events: readonly LogSample[]): StreamBuffer {
  if (events.length === 0) return buffer;
  const next = new Map(buffer);
  for (const event of events) {
    const key = event.candidate_id ?? '';
    const current = next.get(key) ?? [];
    next.set(key, [event, ...current].slice(0, BUFFER_PER_CANDIDATE));
  }
  return next;
}

export type SampleRejection = 'count' | 'bytes';

/**
 * 샘플을 고르거나 뺀다. 초안 상한(20건·64 KiB, log-onboarding.yaml)을 넘으면 고르지 않고 이유를 돌려준다.
 * server도 같은 상한으로 413을 내지만, 저장 버튼을 누르기 전에 알리는 편이 낫다.
 */
export function toggleSample(
  selected: readonly LogSample[],
  sample: LogSample,
): { readonly selected: readonly LogSample[]; readonly rejected: SampleRejection | null } {
  if (selected.some((entry) => entry.id === sample.id)) {
    return { selected: selected.filter((entry) => entry.id !== sample.id), rejected: null };
  }
  if (selected.length >= DRAFT_SAMPLE_LIMIT) return { selected, rejected: 'count' };
  const next = [...selected, sample];
  if (sampleBytes(next) > DRAFT_SAMPLE_BYTES_LIMIT) return { selected, rejected: 'bytes' };
  return { selected: next, rejected: null };
}

/** 미리보기·제안에 보낼 원본: 고른 샘플 먼저, 그다음 버퍼의 최근 원본. 같은 원본을 두 번 넣지 않는다. */
export function previewSet(selected: readonly LogSample[], buffered: readonly LogSample[], limit: number): LogSample[] {
  const seen = new Set<string>();
  const result: LogSample[] = [];
  for (const sample of [...selected, ...buffered]) {
    if (result.length >= limit) break;
    if (seen.has(sample.id)) continue;
    seen.add(sample.id);
    result.push(sample);
  }
  return result;
}

// ---------- 매핑 편집 ----------

/** 필드 한 줄을 고친다. 원본 문서를 바꾸지 않는다. */
export function updateField(mapping: MappingDocument, index: number, patch: Partial<FieldMapping>): MappingDocument {
  return { ...mapping, fields: mapping.fields.map((field, at) => (at === index ? { ...field, ...patch } : field)) };
}

/**
 * 대상 OCSF 경로를 바꾼다.
 * - 승격(`promote`)이면 저장 이름은 카탈로그의 그 필드 이름으로 정해진다(ADR-0011 §9-4: 기존 필드로만 승격).
 * - 경로만 매핑(`path_only`)이면 장비 고유 필드 이름을 그대로 둔다(없으면 원본 필드 이름).
 * - 경로를 비우면 `unmapped`가 된다.
 */
export function setTargetPath(
  mapping: MappingDocument,
  index: number,
  path: string | null,
  eventClass: OcsfClass | undefined,
): MappingDocument {
  const field = mapping.fields[index];
  if (field === undefined) return mapping;
  if (path === null) return updateField(mapping, index, { target_path: null, disposition: 'unmapped', flat_name: null });
  if (field.disposition === 'path_only') {
    return updateField(mapping, index, { target_path: path, flat_name: field.flat_name ?? field.from[0] ?? null });
  }
  const catalogName = eventClass?.attributes.find((attribute) => attribute.path === path)?.flat_name ?? null;
  return updateField(mapping, index, { target_path: path, disposition: 'promote', flat_name: catalogName });
}

/**
 * 처리 방식을 바꾼다. 저장 이름을 그 방식의 규칙으로 맞춘다: 승격은 카탈로그 이름, 경로만 매핑은 원본 필드 이름,
 * 그 밖에는 비운다(저장 컬럼이 아니다).
 */
export function setDisposition(
  mapping: MappingDocument,
  index: number,
  disposition: FieldDisposition,
  eventClass: OcsfClass | undefined,
): MappingDocument {
  const field = mapping.fields[index];
  if (field === undefined) return mapping;
  switch (disposition) {
    case 'promote': {
      const catalogName = eventClass?.attributes.find((attribute) => attribute.path === field.target_path)?.flat_name ?? null;
      return updateField(mapping, index, { disposition, flat_name: catalogName });
    }
    case 'path_only':
      return updateField(mapping, index, { disposition, flat_name: field.from[0] ?? field.flat_name ?? null });
    case 'unmapped':
    case 'drop':
      return updateField(mapping, index, { disposition, flat_name: null });
    default: {
      const unreachable: never = disposition;
      throw new Error(`모르는 처리: ${String(unreachable)}`);
    }
  }
}

/** 상수 필드 한 줄(예: 고정 severity_id)을 끝에 더한다. */
export function addConstantField(mapping: MappingDocument): MappingDocument {
  const constant: FieldMapping = { from: [], disposition: 'promote', transform: 'const', target_path: null, flat_name: null, const_value: '' };
  return { ...mapping, fields: [...mapping.fields, constant] };
}

export function removeField(mapping: MappingDocument, index: number): MappingDocument {
  return { ...mapping, fields: mapping.fields.filter((_, at) => at !== index) };
}

/** `fields[i]`에 걸린 검증 문제. */
export function issuesFor(issues: readonly MappingIssue[], index: number): MappingIssue[] {
  const prefix = `/fields/${index}`;
  return issues.filter((issue) => issue.pointer === prefix || issue.pointer.startsWith(`${prefix}/`));
}

/** 필드 줄이 아닌 문제(머리줄: class·출처·식별 규칙). */
export function headerIssues(issues: readonly MappingIssue[]): MappingIssue[] {
  return issues.filter((issue) => !/^\/fields\/\d+/.test(issue.pointer));
}

/** `a=1, b=2` ↔ 사전 값. 숫자로 읽히면 숫자로 둔다(action_id 같은 정수 대상). */
export function parseDictText(text: string): Record<string, ScalarValue> {
  const result: Record<string, ScalarValue> = {};
  for (const part of text.split(',')) {
    const at = part.indexOf('=');
    if (at <= 0) continue;
    const key = part.slice(0, at).trim();
    const raw = part.slice(at + 1).trim();
    if (key.length === 0) continue;
    result[key] = /^-?\d+$/.test(raw) ? Number(raw) : raw;
  }
  return result;
}

export function formatDictText(values: FieldMapping['dict_values']): string {
  if (values == null) return '';
  return Object.entries(values)
    .map(([key, value]) => `${key}=${String(value)}`)
    .join(', ');
}

/** 확신도 단계 → 상태 색. 높음은 색을 쓰지 않는다(J4: 색은 문제가 있을 때만). */
export function confidenceTone(level: ConfidenceLevel): StatusTone {
  switch (level) {
    case 'high':
      return 'neutral';
    case 'medium':
      return 'warning';
    case 'low':
      return 'serious';
    default: {
      const unreachable: never = level;
      throw new Error(`모르는 확신도: ${String(unreachable)}`);
    }
  }
}

export const CONFIDENCE_LABELS: Record<ConfidenceLevel, string> = { high: '높음', medium: '보통', low: '확인 필요' };

// ---------- 해시 상태 ----------

/** 명세의 ID 모양. 해시에서 온 값은 검증하고 쓴다(사용자가 고칠 수 있다). */
const ID = /^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$/;

export type OnboardingView =
  | { readonly kind: 'list'; readonly tab: 'candidates' | 'registered' }
  /** 새 형식: 샘플 붙여넣기에서 시작한다(J44). */
  | { readonly kind: 'paste' }
  | { readonly kind: 'candidate'; readonly candidateId: string }
  | { readonly kind: 'logType'; readonly logTypeId: string };

/** System › Ingestion › Log types (J10). 옛 `/ingest/onboarding`은 shell이 이 경로로 돌린다. */
export const ONBOARDING_PATH = PATHS.logTypes;

export function readView(hash: string): OnboardingView {
  const at = hash.indexOf('?');
  const params = new URLSearchParams(at < 0 ? '' : hash.slice(at + 1));
  const candidateId = params.get('c');
  const logTypeId = params.get('t');
  if (candidateId !== null && ID.test(candidateId)) return { kind: 'candidate', candidateId };
  if (logTypeId !== null && ID.test(logTypeId)) return { kind: 'logType', logTypeId };
  if (params.get('new') === 'paste') return { kind: 'paste' };
  return { kind: 'list', tab: params.get('tab') === 'registered' ? 'registered' : 'candidates' };
}

export function viewHref(view: OnboardingView): string {
  switch (view.kind) {
    case 'list':
      return `#${ONBOARDING_PATH}${view.tab === 'registered' ? '?tab=registered' : ''}`;
    case 'candidate':
      return `#${ONBOARDING_PATH}?c=${encodeURIComponent(view.candidateId)}`;
    case 'logType':
      return `#${ONBOARDING_PATH}?t=${encodeURIComponent(view.logTypeId)}`;
    case 'paste':
      return `#${ONBOARDING_PATH}?new=paste`;
    default: {
      const unreachable: never = view;
      throw new Error(`모르는 화면: ${JSON.stringify(unreachable)}`);
    }
  }
}

// ---------- 제안 수락률(J44) ----------

/**
 * 제안 수락률: 제안이 OCSF로 보낸 줄(`promote`·`path_only`) 중 관리자가 고치지 않은 줄의 비율.
 * 목표(MG IN-K4 "80% 이상 자동 매핑")를 화면에서 관리자가 직접 본다. 제안이 없거나 보낸 줄이 없으면 `null`.
 */
export function acceptance(
  suggestion: MappingSuggestion | null,
  mapping: MappingDocument,
  edited: ReadonlySet<number>,
): { readonly suggested: number; readonly accepted: number; readonly ratio: number | null } {
  if (suggestion === null) return { suggested: 0, accepted: 0, ratio: null };
  let suggested = 0;
  let accepted = 0;
  mapping.fields.forEach((field, index) => {
    if (field.from.length !== 1) return;
    const entry = suggestion.field_suggestions.find((item) => item.source === field.from[0]);
    if (entry === undefined) return;
    const disposition = entry.disposition ?? (entry.target_path === null ? 'unmapped' : 'promote');
    if (disposition === 'unmapped' || disposition === 'drop') return;
    suggested += 1;
    if (!edited.has(index)) accepted += 1;
  });
  return { suggested, accepted, ratio: suggested === 0 ? null : accepted / suggested };
}

/** 붙여넣은 샘플에서 초안에 함께 저장할 것: 앞에서부터 초안 상한(20건·64 KiB) 안에서. */
export function draftSamplesFrom(samples: readonly LogSample[]): LogSample[] {
  let chosen: readonly LogSample[] = [];
  for (const sample of samples) {
    const result = toggleSample(chosen, sample);
    if (result.rejected !== null) break;
    chosen = result.selected;
  }
  return [...chosen];
}
