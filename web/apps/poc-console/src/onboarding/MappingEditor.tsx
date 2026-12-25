/**
 * 매핑 편집기 (docs/ui/log-onboarding.md §3.3). 머리줄(class·출처·식별 규칙) + 3단(원본 필드 | 매핑 | 결과).
 *
 * - 확신도가 낮은 제안 줄은 왼쪽 막대 + "확인 필요" 배지로 강조한다(색만으로 알리지 않는다).
 * - 관리자가 고친 줄은 "수정됨"이 되고 제안 확신도를 지운다 — 판단 주체가 바뀌었다.
 * - 값은 모두 글자로만 그린다. 원본 값은 적대적 입력이다(docs/coding-rules.md §3.2).
 */
import {
  FIELD_DISPOSITIONS,
  TRANSFORM_KINDS,
  type FieldDisposition,
  type FieldMapping,
  type FieldSuggestion,
  type IdentifyCondition,
  type MappingDocument,
  type MappingIssue,
  type MappingSuggestion,
  type OcsfCatalog,
  type PreviewRow,
  type TransformKind,
} from '@web/api-client';
import { Button, Card, Icon, StatusBadge, sanitizeCell } from '@web/design-system';
import { HelpIcon } from './HelpIcon.tsx';
import {
  CONFIDENCE_LABELS,
  addConstantField,
  confidenceTone,
  formatDictText,
  headerIssues,
  issuesFor,
  parseDictText,
  removeField,
  setDisposition,
  setTargetPath,
  updateField,
} from './model.ts';

/** ADR-0011 §5의 세 처리 + 버림. */
const DISPOSITION_LABELS: Record<FieldDisposition, string> = { promote: '승격', path_only: '경로만', unmapped: 'unmapped', drop: '버림' };
const TRANSFORM_LABELS: Record<TransformKind, string> = { copy: '복사', time: '시각', dict: '사전', const: '상수', sum: '합계' };
const TIME_FORMATS = ['rfc3339', 'datetime', 'epoch_ms', 'epoch_s', 'yyyymmdd_hhmmss', 'basic_iso_ms'];
const CONDITION_KINDS: readonly IdentifyCondition['kind'][] = ['listener', 'sender_cidr', 'header_equals', 'field_equals', 'field_exists', 'raw_prefix'];

export interface MappingEditorProps {
  readonly mapping: MappingDocument;
  /** `editedIndex`는 관리자가 고친 줄, `removedIndex`는 지운 줄(뒤 줄의 수정 표시를 당긴다). */
  readonly onChange: (next: MappingDocument, editedIndex?: number, removedIndex?: number) => void;
  readonly catalog: OcsfCatalog | null;
  readonly suggestion: MappingSuggestion | null;
  /** 관리자가 고친 필드 줄 위치. */
  readonly edited: ReadonlySet<number>;
  readonly issues: readonly MappingIssue[];
  /** 오른쪽 단에 보일 결과 한 건(미리보기 첫 행). */
  readonly sampleRow: PreviewRow | null;
}

export function MappingEditor({ mapping, onChange, catalog, suggestion, edited, issues, sampleRow }: MappingEditorProps) {
  const eventClass = catalog?.classes.find((entry) => entry.class_uid === mapping.event_class.class_uid);
  const lowCount = mapping.fields.filter((_, index) => !edited.has(index) && suggestionFor(suggestion, mapping.fields[index])?.level === 'low').length;
  const errors = issues.filter((issue) => issue.severity === 'error').length;
  const warnings = issues.length - errors;

  return (
    <>
      <Card
        title="매핑"
        span={12}
        meta={`필드 ${mapping.fields.length} · 확인 필요 ${lowCount} · 오류 ${errors} · 경고 ${warnings}`}
      >
        <HeaderEditor mapping={mapping} onChange={onChange} catalog={catalog} suggestion={suggestion} issues={headerIssues(issues)} />
      </Card>

      <Card title="원본 필드" span={3} spanMd={4}>
        <SourceFields suggestion={suggestion} sampleRow={sampleRow} />
      </Card>

      <Card
        title="필드 매핑"
        span={5}
        spanMd={8}
        meta={
          <span className="ob-inline">
            처리 <HelpIcon topic="disposition" /> 확신도 <HelpIcon topic="confidence" />
          </span>
        }
        actions={
          <Button variant="secondary" onClick={() => onChange(addConstantField(mapping), mapping.fields.length)}>
            <Icon name="plus" size="sm" /> 상수 필드
          </Button>
        }
      >
        <div className="ob-fields" role="list" aria-label="필드 매핑">
          {mapping.fields.map((field, index) => (
            <FieldRow
              // 줄 순서가 바뀌지 않으므로 위치가 곧 정체성이다(삭제는 뒤 줄의 수정 표시를 다시 매긴다).
              key={index}
              index={index}
              field={field}
              mapping={mapping}
              onChange={onChange}
              catalogClass={eventClass}
              suggestion={edited.has(index) ? undefined : suggestionFor(suggestion, field)}
              label={suggestionFor(suggestion, field)?.source_label ?? null}
              edited={edited.has(index)}
              issues={issuesFor(issues, index)}
            />
          ))}
        </div>
      </Card>

      <Card title="결과" span={4} spanMd={12}>
        <ResultColumn row={sampleRow} />
      </Card>
    </>
  );
}

function suggestionFor(suggestion: MappingSuggestion | null, field: FieldMapping | undefined): FieldSuggestion | undefined {
  if (suggestion === null || field === undefined || field.from.length !== 1) return undefined;
  return suggestion.field_suggestions.find((entry) => entry.source === field.from[0]);
}

// ---------- 머리줄 ----------

function HeaderEditor({
  mapping,
  onChange,
  catalog,
  suggestion,
  issues,
}: {
  readonly mapping: MappingDocument;
  readonly onChange: (next: MappingDocument) => void;
  readonly catalog: OcsfCatalog | null;
  readonly suggestion: MappingSuggestion | null;
  readonly issues: readonly MappingIssue[];
}) {
  const eventClass = catalog?.classes.find((entry) => entry.class_uid === mapping.event_class.class_uid);
  const activity = mapping.event_class.activity;
  const setSource = (patch: Partial<MappingDocument['source']>): void => onChange({ ...mapping, source: { ...mapping.source, ...patch } });
  const issueAt = (pointer: string): MappingIssue | undefined => issues.find((issue) => issue.pointer.startsWith(pointer));
  const conditions = mapping.identification.conditions;
  const setConditions = (next: IdentifyCondition[]): void =>
    onChange({ ...mapping, identification: { ...mapping.identification, conditions: next } });

  return (
    <div className="ob-header">
      <fieldset className="ob-group">
        <legend>
          OCSF class <HelpIcon topic="eventClass" />
        </legend>
        <select
          className="ds-select"
          aria-label="OCSF class"
          value={mapping.event_class.class_uid}
          onChange={(event) =>
            onChange({ ...mapping, event_class: { class_uid: Number(event.target.value), activity: { mode: 'const', activity_id: 0, from: null, values: null } } })
          }
        >
          {(catalog?.classes ?? []).map((entry) => {
            const candidate = suggestion?.class_candidates.find((option) => option.class_uid === entry.class_uid);
            return (
              <option key={entry.class_uid} value={entry.class_uid}>
                {entry.name} ({entry.class_uid}){candidate === undefined ? '' : ` · 제안 ${CONFIDENCE_LABELS[candidate.level]} ${Math.round(candidate.confidence * 100)}%`}
              </option>
            );
          })}
        </select>
        {activity.mode === 'const' ? (
          <select
            className="ds-select"
            aria-label="activity"
            value={activity.activity_id ?? 0}
            onChange={(event) => onChange({ ...mapping, event_class: { ...mapping.event_class, activity: { ...activity, activity_id: Number(event.target.value) } } })}
          >
            {(eventClass?.activities ?? []).map((entry) => (
              <option key={entry.id} value={entry.id}>
                {entry.id} {entry.name}
              </option>
            ))}
          </select>
        ) : (
          <span className="ob-chip" title={formatDictText(activity.values)}>
            activity ← {activity.from}
          </span>
        )}
        <span className="ds-text-muted ob-meta">
          type_uid {mapping.event_class.class_uid * 100 + (activity.mode === 'const' ? (activity.activity_id ?? 0) : 0)}
          {activity.mode === 'field' ? '+' : ''}
        </span>
      </fieldset>

      <fieldset className="ob-group">
        <legend>
          출처 <HelpIcon topic="source" />
        </legend>
        <TextInput label="벤더" value={mapping.source.vendor_name} onChange={(vendor_name) => setSource({ vendor_name })} issue={issueAt('/source/vendor_name')} />
        <TextInput label="제품" value={mapping.source.product_name} onChange={(product_name) => setSource({ product_name })} issue={issueAt('/source/product_name')} />
        <TextInput label="로그 이름" value={mapping.source.log_name ?? ''} onChange={(log_name) => setSource({ log_name: log_name === '' ? null : log_name })} />
        <TextInput
          label="이벤트 코드 필드"
          value={mapping.source.event_code_from ?? ''}
          onChange={(event_code_from) => setSource({ event_code_from: event_code_from === '' ? null : event_code_from })}
        />
      </fieldset>

      <fieldset className="ob-group ob-group--wide">
        <legend>
          식별 규칙 <HelpIcon topic="identification" />
        </legend>
        {conditions.map((condition, index) => (
          <span key={index} className="ob-condition">
            <select
              className="ds-select"
              aria-label={`조건 ${index + 1} 종류`}
              value={condition.kind}
              onChange={(event) => setConditions(conditions.map((entry, at) => (at === index ? { ...entry, kind: event.target.value as IdentifyCondition['kind'] } : entry)))}
            >
              {CONDITION_KINDS.map((kind) => (
                <option key={kind} value={kind}>
                  {kind}
                </option>
              ))}
            </select>
            {['header_equals', 'field_equals', 'field_exists'].includes(condition.kind) && (
              <input
                className="ds-input ob-input--sm"
                aria-label={`조건 ${index + 1} 필드`}
                value={condition.field ?? ''}
                onChange={(event) => setConditions(conditions.map((entry, at) => (at === index ? { ...entry, field: event.target.value } : entry)))}
              />
            )}
            {condition.kind !== 'field_exists' && (
              <input
                className="ds-input ob-input--sm"
                aria-label={`조건 ${index + 1} 값`}
                value={condition.value ?? ''}
                onChange={(event) => setConditions(conditions.map((entry, at) => (at === index ? { ...entry, value: event.target.value } : entry)))}
              />
            )}
            {conditions.length > 1 && (
              <button type="button" className="ob-icon-button" aria-label={`조건 ${index + 1} 지우기`} onClick={() => setConditions(conditions.filter((_, at) => at !== index))}>
                <Icon name="x" size="sm" />
              </button>
            )}
          </span>
        ))}
        {conditions.length < 16 && (
          <Button variant="secondary" onClick={() => setConditions([...conditions, { kind: 'field_exists', field: '', value: null }])}>
            <Icon name="plus" size="sm" /> 조건
          </Button>
        )}
        <label className="ob-inline">
          나머지 필드
          <select
            className="ds-select"
            value={mapping.unlisted_fields}
            onChange={(event) => onChange({ ...mapping, unlisted_fields: event.target.value === 'drop' ? 'drop' : 'unmapped' })}
          >
            <option value="unmapped">unmapped</option>
            <option value="drop">버림</option>
          </select>
        </label>
      </fieldset>

      {issues.length > 0 && (
        <ul className="ob-issues" aria-label="머리줄 문제">
          {issues.map((issue) => (
            <li key={`${issue.pointer}-${issue.message}`} className={issue.severity === 'error' ? 'ds-text-critical' : 'ds-text-muted'}>
              {issue.pointer} · {issue.message}
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}

function TextInput({ label, value, onChange, issue }: { readonly label: string; readonly value: string; readonly onChange: (value: string) => void; readonly issue?: MappingIssue }) {
  return (
    <label className="ob-inline">
      {label}
      <input
        className={`ds-input ob-input--md${issue?.severity === 'error' ? ' ob-input--error' : ''}`}
        value={value}
        maxLength={128}
        aria-invalid={issue?.severity === 'error' ? true : undefined}
        title={issue?.message}
        onChange={(event) => onChange(event.target.value)}
      />
    </label>
  );
}

// ---------- 필드 줄 ----------

function FieldRow({
  index,
  field,
  mapping,
  onChange,
  catalogClass,
  suggestion,
  label,
  edited,
  issues,
}: {
  readonly index: number;
  readonly field: FieldMapping;
  readonly mapping: MappingDocument;
  readonly onChange: (next: MappingDocument, editedIndex?: number, removedIndex?: number) => void;
  readonly catalogClass: OcsfCatalogClass;
  readonly suggestion: FieldSuggestion | undefined;
  /** 붙여넣은 CSV의 칸 이름 줄에서 읽은 이름(J44). `col_N`만으로는 무슨 칸인지 모른다. */
  readonly label: string | null;
  readonly edited: boolean;
  readonly issues: readonly MappingIssue[];
}) {
  const patch = (next: Partial<FieldMapping>): void => onChange(updateField(mapping, index, next), index);
  const low = suggestion?.level === 'low';
  const hasError = issues.some((issue) => issue.severity === 'error');
  const name = field.from.length === 0 ? '(상수)' : field.from.join(' + ');
  const classes = ['ob-field'];
  if (low) classes.push('ob-field--low');
  if (hasError) classes.push('ob-field--error');
  const attributes = catalogClass?.attributes ?? [];
  const knownTarget = field.target_path == null || attributes.some((attribute) => attribute.path === field.target_path);

  return (
    <div className={classes.join(' ')} role="listitem" aria-label={`필드 ${name}`}>
      <div className="ob-field__head">
        <span className="ob-mono ob-field__name" title={label === null ? name : `${name} · ${label}`}>
          {name}
          {label !== null && <span className="ds-text-muted"> · {label}</span>}
        </span>
        {suggestion !== undefined && (
          <span title={suggestion.reasons.map((reason) => reason.detail).join('\n')}>
            <StatusBadge tone={confidenceTone(suggestion.level)} label={`${CONFIDENCE_LABELS[suggestion.level]} ${Math.round(suggestion.confidence * 100)}%`} />
          </span>
        )}
        {edited && <span className="ob-chip">수정됨</span>}
        <button type="button" className="ob-icon-button" aria-label={`${name} 줄 지우기`} onClick={() => onChange(removeField(mapping, index), undefined, index)}>
          <Icon name="x" size="sm" />
        </button>
      </div>
      {suggestion !== undefined && suggestion.reasons[0] !== undefined && (
        // 근거 첫 줄을 늘 보인다(J44): 왜 이 필드로 제안했는지 보고 고칠지 정한다. 나머지는 확신도에 마우스를 올리면 보인다.
        <p className={low ? 'ob-field__why ob-field__why--low' : 'ob-field__why'}>{suggestion.reasons[0].detail}</p>
      )}
      <div className="ob-field__controls">
        <select
          className="ds-select"
          aria-label={`${name} 처리`}
          value={field.disposition}
          onChange={(event) => onChange(setDisposition(mapping, index, event.target.value as FieldDisposition, catalogClass), index)}
        >
          {FIELD_DISPOSITIONS.map((disposition) => (
            <option key={disposition} value={disposition}>
              {DISPOSITION_LABELS[disposition]}
            </option>
          ))}
        </select>
        {(field.disposition === 'promote' || field.disposition === 'path_only') && (
          <select
            className="ds-select ob-input--md"
            aria-label={`${name} 대상 OCSF 경로`}
            value={field.target_path ?? ''}
            onChange={(event) => onChange(setTargetPath(mapping, index, event.target.value === '' ? null : event.target.value, catalogClass), index)}
          >
            <option value="">(대상 없음)</option>
            {!knownTarget && <option value={field.target_path ?? ''}>{field.target_path} (class에 없음)</option>}
            {attributes.map((attribute) => (
              <option key={attribute.path} value={attribute.path}>
                {attribute.path}
                {attribute.requirement === 'required' ? ' *' : ''}
              </option>
            ))}
          </select>
        )}
        {field.disposition === 'promote' && (
          // 승격한 필드의 저장 이름은 기존 필드 이름으로 정해진다(ADR-0011 §9-4). 고칠 수 없다.
          <span className="ob-chip ob-mono" aria-label={`${name} 저장 이름`}>
            {field.flat_name ?? '—'}
          </span>
        )}
        {field.disposition === 'path_only' && (
          <input
            className="ds-input ob-input--sm ob-mono"
            aria-label={`${name} 저장 이름`}
            placeholder="원래 이름 또는 dev.이름"
            value={field.flat_name ?? ''}
            onChange={(event) => patch({ flat_name: event.target.value === '' ? null : event.target.value })}
          />
        )}
        {(field.disposition === 'promote' || field.disposition === 'path_only') && (
          <select
            className="ds-select"
            aria-label={`${name} 변환`}
            value={field.transform}
            onChange={(event) => patch({ transform: event.target.value as TransformKind })}
          >
            {TRANSFORM_KINDS.map((kind) => (
              <option key={kind} value={kind}>
                {TRANSFORM_LABELS[kind]}
              </option>
            ))}
          </select>
        )}
        <TransformArgs field={field} name={name} onPatch={patch} />
      </div>
      {issues.length > 0 && (
        <ul className="ob-issues">
          {issues.map((issue) => (
            <li key={`${issue.pointer}-${issue.message}`} className={issue.severity === 'error' ? 'ds-text-critical' : 'ds-text-muted'}>
              {issue.message}
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}

type OcsfCatalogClass = OcsfCatalog['classes'][number] | undefined;

function TransformArgs({ field, name, onPatch }: { readonly field: FieldMapping; readonly name: string; readonly onPatch: (patch: Partial<FieldMapping>) => void }) {
  if (field.disposition !== 'promote' && field.disposition !== 'path_only') return null;
  switch (field.transform) {
    case 'time':
      return (
        <>
          <select className="ds-select" aria-label={`${name} 시각 형식`} value={field.time_format ?? ''} onChange={(event) => onPatch({ time_format: event.target.value })}>
            <option value="">형식</option>
            {TIME_FORMATS.map((format) => (
              <option key={format} value={format}>
                {format}
              </option>
            ))}
          </select>
          <input className="ds-input ob-input--sm" aria-label={`${name} 시간대`} value={field.timezone ?? ''} onChange={(event) => onPatch({ timezone: event.target.value })} />
        </>
      );
    case 'dict':
      return (
        <DictInput
          // 바깥에서 사전 값이 바뀌면(다시 제안) 입력을 새로 시작한다.
          key={formatDictText(field.dict_values)}
          name={name}
          initial={formatDictText(field.dict_values)}
          onCommit={(values) => onPatch({ dict_values: values })}
        />
      );
    case 'const':
      return (
        <input
          className="ds-input ob-input--sm"
          aria-label={`${name} 상수 값`}
          value={field.const_value == null ? '' : String(field.const_value)}
          onChange={(event) => onPatch({ const_value: /^-?\d+$/.test(event.target.value) ? Number(event.target.value) : event.target.value })}
        />
      );
    case 'copy':
    case 'sum':
      return null;
    default: {
      const unreachable: never = field.transform;
      throw new Error(`모르는 변환: ${String(unreachable)}`);
    }
  }
}

/** 사전 값 입력. 타이핑 중에는 글자 그대로 두고, 칸을 떠날 때 값 표로 바꾼다(쉼표를 치는 도중에 지워지지 않게). */
function DictInput({ name, initial, onCommit }: { readonly name: string; readonly initial: string; readonly onCommit: (values: Record<string, string | number | boolean | null>) => void }) {
  return (
    <input
      className="ds-input ob-input--md ob-mono"
      aria-label={`${name} 사전 값`}
      placeholder="allow=1, deny=2"
      defaultValue={initial}
      onBlur={(event) => onCommit(parseDictText(event.target.value))}
    />
  );
}

// ---------- 왼쪽·오른쪽 단 ----------

function SourceFields({ suggestion, sampleRow }: { readonly suggestion: MappingSuggestion | null; readonly sampleRow: PreviewRow | null }) {
  if (suggestion === null) {
    const input = sampleRow?.input ?? {};
    const names = Object.keys(input);
    if (names.length === 0) return <p className="ds-text-muted">미리보기를 실행하면 원본 필드가 보인다.</p>;
    return (
      <dl className="ob-kv">
        {names.map((fieldName) => (
          <div key={fieldName}>
            <dt className="ob-mono">{fieldName}</dt>
            <dd className="ob-mono">{sanitizeCell(input[fieldName]) ?? '—'}</dd>
          </div>
        ))}
      </dl>
    );
  }
  return (
    <dl className="ob-kv">
      {suggestion.source_fields.map((field) => (
        <div key={field.name}>
          <dt className="ob-mono" title={`${field.shape} · ${Math.round(field.present_ratio * 100)}%`}>
            {field.name} <span className="ds-text-muted">{field.shape}</span>
          </dt>
          <dd className="ob-mono" title={field.sample_values.join('\n')}>
            {sanitizeCell(field.sample_values[0] ?? '') ?? '—'}
          </dd>
        </div>
      ))}
    </dl>
  );
}

function ResultColumn({ row }: { readonly row: PreviewRow | null }) {
  if (row === null) return <p className="ds-text-muted">미리보기 전</p>;
  const output = Object.entries(row.output);
  return (
    <>
      {row.errors.length > 0 && (
        <ul className="ob-issues">
          {row.errors.map((error) => (
            <li key={`${error.field}-${error.reason}`} className="ds-text-critical">
              {error.field}: {error.reason}
            </li>
          ))}
        </ul>
      )}
      <dl className="ob-kv">
        {output.map(([fieldName, value]) => (
          <div key={fieldName}>
            <dt className="ob-mono">{fieldName}</dt>
            <dd className="ob-mono">{sanitizeCell(value) ?? '—'}</dd>
          </div>
        ))}
      </dl>
    </>
  );
}
