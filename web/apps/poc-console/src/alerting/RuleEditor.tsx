/**
 * 사용자 룰 만들기·고치기 패널(J41, alerting.md §4.3, AL-R11·R12, AL-D21·D22·D26). 목록 위 **넓은 옆 패널(720px)** 하나에서 끝낸다.
 * 검색 화면의 "이 검색으로 → 알람 룰 만들기"도 이 패널을 그 자리에서 연다(화면을 떠나지 않는다).
 *
 * 위에서 아래로: ① 무엇을 셀지(조건 줄 또는 DSL · 장비 유형) → ② 언제 울릴지(N분 M건 · 묶음 키) → ③ 어떻게 알릴지(심각도 · 대상 · 억제 · 채널) →
 * 이름 → 7일 미리보기 → 바닥 고정 줄(지금 막힌 이유 · 취소 · 저장). 머리 아래 줄은 "저장하면 실시간(5초) / 주기(30초) — 이유"다.
 *
 * 조건의 기준은 DSL 글 하나다. 조건 줄 모드는 그 글을 고친다(AND로 이은 단순 비교만 줄이 된다 — 그 밖은 DSL로만).
 * 저장하는 것은 IR이다. DSL → IR은 server가 한다(`POST /api/v1/query/parse`, FC1 — 검색과 같은 파서·필드 목록). 고치는 동안
 * 잠깐 멈춘 뒤(300ms) 묻고, 답을 기다리는 동안은 저장을 막는다. 필드 목록(`GET /api/v1/logs/fields`)은 이름 고르개에만 쓴다.
 */
import { useEffect, useId, useMemo, useState } from 'react';
import {
  createAlertRule,
  parseQueryDsl,
  listAllLogFields,
  listDeviceTypes,
  listNotificationChannels,
  updateAlertRule,
  type AlertRule,
  type AlertRulePreviewResult,
  type AlertSeverity,
  type DeviceType,
  type FieldDescriptor,
  type NotificationChannel,
} from '@web/api-client';
import { Button, Flyout, ProblemView, SegmentedControl, StatusBadge } from '@web/design-system';
import { FieldError } from '../pages/ListPanel.tsx';
import {
  CHANNEL_KIND_LABEL,
  NEW_EMAIL_CHANNEL_HREF,
  PICKABLE_SEVERITIES,
  ROW_OPS,
  SEVERITY_LABEL,
  SUPPRESS_OPTIONS,
  WINDOW_OPTIONS,
  conditionOfError,
  conditionOfParse,
  durationText,
  estimateKind,
  irToRows,
  kindReasonsText,
  kindText,
  rowsToDsl,
  ruleDraftErrors,
  ruleSpecOf,
  type ConditionCheck,
  type ConditionRow,
  type RuleDraft,
  type RowOp,
} from './model.ts';
import { PreviewBox } from './PreviewBox.tsx';
import './alerting.css';

export interface RuleEditorProps {
  readonly initial: RuleDraft;
  /** 고치는 룰. 없으면 새 룰. */
  readonly rule?: AlertRule;
  /** 어디서 왔나(머리 아래 줄). 예: "검색 조건으로". */
  readonly origin?: string;
  readonly onDirty?: (dirty: boolean) => void;
  readonly onClose: () => void;
  readonly onSaved: (rule: AlertRule) => void;
}

/** 필드 이름 → 타입. 목록을 못 읽으면 `null`(값 타입을 모른 채 글자로 본다 — server가 다시 본다). */
export function useFieldTypes(): { readonly fields: readonly FieldDescriptor[]; readonly failed: boolean } {
  const [state, setState] = useState<{ fields: readonly FieldDescriptor[]; failed: boolean }>({ fields: [], failed: false });
  useEffect(() => {
    const controller = new AbortController();
    listAllLogFields({}, { signal: controller.signal }).then(
      (response) => setState({ fields: response.fields, failed: false }),
      () => {
        if (!controller.signal.aborted) setState({ fields: [], failed: true });
      },
    );
    return () => controller.abort();
  }, []);
  return state;
}

/** 채널·장비 유형 목록(패널을 열 때 한 번). */
export function useRuleRefs(): { readonly channels: readonly NotificationChannel[] | null; readonly types: readonly DeviceType[]; readonly error: unknown } {
  const [state, setState] = useState<{ channels: readonly NotificationChannel[] | null; types: readonly DeviceType[]; error: unknown }>({ channels: null, types: [], error: null });
  useEffect(() => {
    const controller = new AbortController();
    void Promise.allSettled([listNotificationChannels({ signal: controller.signal }), listDeviceTypes({}, { signal: controller.signal })]).then(([channels, types]) => {
      if (controller.signal.aborted) return;
      setState({
        channels: channels.status === 'fulfilled' ? channels.value.channels : [],
        types: types.status === 'fulfilled' ? types.value.device_types.filter((type) => !type.retired) : [],
        error: channels.status === 'rejected' ? channels.reason : null,
      });
    });
    return () => controller.abort();
  }, []);
  return state;
}

function toggle<T>(list: readonly T[], value: T): T[] {
  return list.includes(value) ? list.filter((item) => item !== value) : [...list, value];
}

export function RuleEditor({ initial, rule, origin, onDirty, onClose, onSaved }: RuleEditorProps) {
  const [draft, setDraft] = useState<RuleDraft>(initial);
  // 조건 줄로 보일 수 있는지는 server가 IR로 바꾼 뒤에 안다. 그 전(null)에는 DSL로 보인다. 고치는 룰은 저장된 IR로 바로 정한다.
  const initialRows = rule?.filter == null ? null : irToRows(rule.filter);
  const [mode, setMode] = useState<'rows' | 'dsl' | null>(() => (initial.dsl.trim().length === 0 ? 'rows' : rule === undefined ? null : initialRows === null ? 'dsl' : 'rows'));
  const [groupInput, setGroupInput] = useState('');
  const [touched, setTouched] = useState(false);
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState<unknown>(null);
  const [preview, setPreview] = useState<AlertRulePreviewResult | null>(null);
  const { fields } = useFieldTypes();
  const refs = useRuleRefs();
  const listId = useId();
  const titleId = useId();
  const dslId = useId();
  const editing = rule !== undefined;

  const set = (patch: Partial<RuleDraft>): void => {
    setDraft((current) => ({ ...current, ...patch }));
    setSaveError(null);
  };
  const dirty = JSON.stringify(draft) !== JSON.stringify(initial);
  useEffect(() => onDirty?.(dirty), [dirty, onDirty]);

  const condition = useParsedCondition(draft.dsl);
  const rows = useMemo(() => (condition.kind === 'ok' ? irToRows(condition.filter) : condition.kind === 'empty' ? [] : null), [condition]);
  const shownMode = mode ?? 'dsl';
  const errors = ruleDraftErrors(draft, condition);
  const spec = ruleSpecOf(draft, condition);
  const firstError = Object.values(errors)[0]?.[0] ?? null;
  const estimate = estimateKind(condition.kind === 'ok' ? condition.filter : null, draft.window, draft.groupBy);
  // 미리보기를 받았으면 server 판정을, 아니면 같은 규칙으로 한 안내를 보인다. 초안이 바뀌면 server 판정을 버린다.
  const specKey = JSON.stringify(spec);
  useEffect(() => setPreview(null), [specKey]);
  const shownKind = preview !== null ? { kind: preview.kind, reasons: preview.kind_reasons ?? [] } : estimate;
  const show = (key: string): readonly string[] | undefined => (touched ? errors[key] : undefined);

  const setRows = (next: readonly ConditionRow[]): void => set({ dsl: rowsToDsl(next) });
  const [draftRows, setDraftRows] = useState<readonly ConditionRow[]>(() => initialRows ?? []);
  // 새 룰(검색에서 연 것): 첫 해석 결과로 줄 모드를 고른다. 사용자가 모드를 바꿨으면(null이 아니면) 건드리지 않는다.
  useEffect(() => {
    if (mode !== null || condition.kind === 'checking') return;
    setDraftRows(rows ?? []);
    setMode(rows === null ? 'dsl' : 'rows');
  }, [mode, condition, rows]);
  // 조건 줄은 빈 줄(필드·값을 아직 안 적은 줄)도 화면에 남아야 해서 따로 든다. DSL 글은 채운 줄로만 만든다.
  const editRows = (next: readonly ConditionRow[]): void => {
    setDraftRows(next);
    setRows(next);
  };
  const switchMode = (next: 'rows' | 'dsl'): void => {
    if (next === 'rows') setDraftRows(rows ?? []);
    setMode(next);
  };

  const save = (): void => {
    setTouched(true);
    if (spec === null || firstError !== null || saving) return;
    setSaving(true);
    (rule === undefined ? createAlertRule(spec) : updateAlertRule(rule.id, spec)).then(
      (saved) => {
        setSaving(false);
        onSaved(saved);
      },
      (error: unknown) => {
        setSaving(false);
        setSaveError(error);
      },
    );
  };

  const addGroup = (): void => {
    const name = groupInput.trim();
    if (name.length === 0 || draft.groupBy.includes(name)) return;
    set({ groupBy: [...draft.groupBy, name] });
    setGroupInput('');
  };

  const channels = refs.channels;
  const knownChannelIds = new Set((channels ?? []).map((channel) => channel.id));
  const missingChannels = draft.channels.filter((id) => channels !== null && !knownChannelIds.has(id));

  return (
    <Flyout
      title={editing ? `고치기: ${rule.title}` : '새 알람 룰'}
      label={editing ? `알람 룰 고치기: ${rule.title}` : '새 알람 룰'}
      size="l"
      onClose={onClose}
      subhead={
        <span className="lp-actions" role="status">
          <span className="ds-text-muted">{origin ?? (editing ? rule.id : '사용자 룰')}</span>
          <StatusBadge tone={shownKind.kind === 'realtime' ? 'good' : 'neutral'} label={`저장하면 ${kindText(shownKind.kind, null)}`} />
          {shownKind.kind === 'periodic' && shownKind.reasons.length > 0 && <span className="ds-text-muted">{kindReasonsText(shownKind.reasons)}</span>}
        </span>
      }
      footer={
        <div className="fw-foot">
          <span className="fw-foot__status">{saveError !== null ? null : touched && firstError !== null ? <span className="fw-bad">{firstError}</span> : null}</span>
          <Button variant="secondary" onClick={onClose}>
            취소
          </Button>
          <Button onClick={save} disabled={saving || (touched && firstError !== null)} title={firstError ?? undefined}>
            {saving ? '저장 중…' : editing ? '저장' : '룰 만들기'}
          </Button>
        </div>
      }
    >
      <div className="fw-editor">
        {saveError !== null && <ProblemView error={saveError} />}

        <section className="fw-step" aria-label="무엇을 셀지">
          <h3 className="fw-step__title">
            <span className="fw-step__n" aria-hidden="true">
              1
            </span>
            무엇을 셀지
            <span className="fw-step__hint">검색과 같은 조건이다</span>
            <span className="als-spacer" />
            <SegmentedControl<'rows' | 'dsl'>
              ariaLabel="조건 쓰는 법"
              value={shownMode}
              options={[
                { value: 'rows', label: '조건 줄' },
                { value: 'dsl', label: 'DSL' },
              ]}
              onChange={(next) => {
                if (next === 'rows' && rows === null) return;
                switchMode(next);
              }}
            />
          </h3>
          {shownMode === 'rows' ? (
            <ConditionRows rows={draftRows} listId={listId} onChange={editRows} />
          ) : (
            <label className="fw-field" htmlFor={dslId}>
              <span>조건(DSL)</span>
              <textarea
                id={dslId}
                className="ds-input als-dsl"
                rows={3}
                maxLength={8192}
                spellCheck={false}
                value={draft.dsl}
                aria-invalid={condition.kind === 'error'}
                placeholder='예: action IN ("deny", "drop") AND dst_port = 22'
                onChange={(event) => set({ dsl: event.target.value })}
              />
            </label>
          )}
          {condition.kind === 'error' && (
            <p className="fw-hint fw-bad" role="alert">
              {condition.column === null ? '' : `${condition.column}번째 글자: `}
              {condition.message}
            </p>
          )}
          {shownMode === 'dsl' && rows === null && condition.kind === 'ok' && <p className="fw-hint">OR·NOT·범위가 든 조건이라 조건 줄로는 고치지 못한다 — DSL로 고친다.</p>}
          {condition.kind === 'checking' && <p className="fw-hint">조건을 확인하는 중…</p>}
          <FieldError messages={show('condition')} />
          <div className="fw-field">
            <span>장비 유형</span>
            <div className="fw-chips" role="group" aria-label="장비 유형">
              <button type="button" className="acc-chip" aria-pressed={draft.appliesTo.length === 0} onClick={() => set({ appliesTo: [] })}>
                모든 유형
              </button>
              {refs.types.map((type) => (
                <button key={type.code} type="button" className="acc-chip" aria-pressed={draft.appliesTo.includes(type.name)} onClick={() => set({ appliesTo: toggle(draft.appliesTo, type.name) })}>
                  {type.display_name ?? type.name}
                </button>
              ))}
              {draft.appliesTo
                .filter((name) => !refs.types.some((type) => type.name === name))
                .map((name) => (
                  <button key={name} type="button" className="acc-chip" aria-pressed onClick={() => set({ appliesTo: toggle(draft.appliesTo, name) })}>
                    {name}
                  </button>
                ))}
            </div>
          </div>
          <datalist id={listId}>
            {fields
              .filter((field) => field.searchable !== false)
              .map((field) => (
                <option key={field.name} value={field.name}>
                  {field.description ?? ''}
                </option>
              ))}
          </datalist>
        </section>

        <section className="fw-step" aria-label="언제 울릴지">
          <h3 className="fw-step__title">
            <span className="fw-step__n" aria-hidden="true">
              2
            </span>
            언제 울릴지
            <span className="fw-step__hint">창 15분·묶음 키 2개까지면 실시간(5초 안에)</span>
          </h3>
          <div className="fw-row als-sentence">
            <select className="ds-input als-select" aria-label="창 길이" value={draft.window} onChange={(event) => set({ window: event.target.value })}>
              {WINDOW_OPTIONS.map((value) => (
                <option key={value} value={value}>
                  {durationText(value)}
                </option>
              ))}
            </select>
            <span>동안</span>
            <input className="ds-input als-count" aria-label="건수 임계" inputMode="numeric" maxLength={9} value={draft.countGte} aria-invalid={show('threshold') !== undefined} onChange={(event) => set({ countGte: event.target.value.replace(/[^0-9]/g, '') })} />
            <span>건 이상이면 울린다</span>
          </div>
          <FieldError messages={show('threshold')} />
          <div className="fw-field">
            <span>묶음 키 — 무엇별로 셀지</span>
            <div className="fw-chips" role="group" aria-label="묶음 키">
              {draft.groupBy.map((field) => (
                <button key={field} type="button" className="acc-chip" aria-pressed title="누르면 뺀다" onClick={() => set({ groupBy: draft.groupBy.filter((item) => item !== field) })}>
                  {field} ×
                </button>
              ))}
              {draft.groupBy.length < 4 && (
                <span className="lp-actions">
                  <input
                    className="ds-input als-group-input"
                    list={listId}
                    aria-label="묶음 키 더하기"
                    placeholder="예: src_ip"
                    value={groupInput}
                    maxLength={128}
                    onChange={(event) => setGroupInput(event.target.value)}
                    onKeyDown={(event) => {
                      if (event.key === 'Enter') {
                        event.preventDefault();
                        addGroup();
                      }
                    }}
                  />
                  <Button variant="secondary" icon="plus" disabled={groupInput.trim().length === 0} onClick={addGroup}>
                    더하기
                  </Button>
                </span>
              )}
            </div>
            <span className="fw-hint">{draft.groupBy.length === 0 ? '없으면 조건 전체를 하나로 센다 — 알람도 하나다.' : `알람 하나 = ${draft.groupBy.join(' · ')} 값 하나.`}</span>
          </div>
          <FieldError messages={show('group_by')} />
        </section>

        <section className="fw-step" aria-label="어떻게 알릴지">
          <h3 className="fw-step__title">
            <span className="fw-step__n" aria-hidden="true">
              3
            </span>
            어떻게 알릴지
          </h3>
          <div className="fw-row">
            <div className="fw-field">
              <span>심각도</span>
              <SegmentedControl<AlertSeverity>
                ariaLabel="심각도"
                value={draft.severity}
                options={(PICKABLE_SEVERITIES.includes(draft.severity) ? PICKABLE_SEVERITIES : [...PICKABLE_SEVERITIES, draft.severity]).map((value) => ({ value, label: SEVERITY_LABEL[value] }))}
                onChange={(severity) => set({ severity })}
              />
            </div>
            <div className="fw-field">
              <span>알람 단위</span>
              <SegmentedControl<RuleDraft['scope']>
                ariaLabel="알람 단위"
                value={draft.scope}
                options={[
                  { value: 'device', label: '장비별' },
                  { value: 'site', label: '사이트별' },
                  { value: 'tenant', label: '전체' },
                ]}
                onChange={(scope) => set({ scope })}
              />
            </div>
            <label className="fw-field">
              <span>억제 창</span>
              <select className="ds-input als-select" value={draft.suppress} onChange={(event) => set({ suppress: event.target.value })}>
                {(SUPPRESS_OPTIONS.includes(draft.suppress) ? SUPPRESS_OPTIONS : [...SUPPRESS_OPTIONS, draft.suppress]).map((value) => (
                  <option key={value} value={value}>
                    {durationText(value)}
                  </option>
                ))}
              </select>
            </label>
          </div>
          <span className="fw-hint">한 번 울리면 억제 창 동안 같은 일(같은 묶음 키)로 다시 알리지 않고 건수만 더한다.</span>
          <ChannelPicker channels={channels} selected={draft.channels} missing={missingChannels} onChange={(next) => set({ channels: next })} />
          <FieldError messages={show('channels')} />
        </section>

        <section className="fw-step" aria-label="이름">
          <div className="fw-row">
            <label className="fw-field fw-field--grow" htmlFor={titleId}>
              <span>이름</span>
              <input id={titleId} className="ds-input" value={draft.title} maxLength={64} placeholder="예: SSH 거부 몰림" aria-invalid={show('title') !== undefined} onChange={(event) => set({ title: event.target.value })} />
            </label>
            <label className="fw-field als-check">
              <input type="checkbox" checked={draft.enabled} onChange={(event) => set({ enabled: event.target.checked })} />
              <span>켜기</span>
            </label>
          </div>
          <FieldError messages={show('title')} />
          <label className="fw-field">
            <span>설명(선택)</span>
            <input className="ds-input" value={draft.description} maxLength={2048} placeholder="알람을 받은 사람이 볼 한 줄" onChange={(event) => set({ description: event.target.value })} />
          </label>
        </section>

        <PreviewBox
          spec={spec === null ? null : { ...spec, title: spec.title.length === 0 ? '미리보기' : spec.title }}
          blocked={condition.kind === 'ok' ? (errors['threshold']?.[0] ?? null) : (errors['condition']?.[0] ?? null)}
          onResult={setPreview}
        />
      </div>
    </Flyout>
  );
}

/** 고치다 멈춘 뒤 묻기까지(ms). 글자마다 묻지 않는다. */
const PARSE_DEBOUNCE_MS = 300;

/**
 * DSL 글 → 조건 상태. server(`POST /api/v1/query/parse`)가 IR로 바꾼다. 빈 글(공백만)은 묻지 않고 "조건 없음"이다(server 규칙과 같다).
 * 글이 바뀌면 진행 중 요청을 끊는다 — 늦게 온 옛 답이 새 글의 결과를 덮지 않게.
 */
export function useParsedCondition(dsl: string): ConditionCheck {
  const [result, setResult] = useState<{ readonly dsl: string; readonly check: ConditionCheck } | null>(null);
  const blank = dsl.trim().length === 0;
  useEffect(() => {
    if (blank) return undefined;
    const controller = new AbortController();
    const timer = setTimeout(() => {
      parseQueryDsl(dsl, { signal: controller.signal }).then(
        (response) => setResult({ dsl, check: conditionOfParse(response.filter as Record<string, unknown> | null) }),
        (cause: unknown) => {
          if (!controller.signal.aborted) setResult({ dsl, check: conditionOfError(cause) });
        },
      );
    }, PARSE_DEBOUNCE_MS);
    return () => {
      clearTimeout(timer);
      controller.abort();
    };
  }, [dsl, blank]);
  if (blank) return { kind: 'empty' };
  return result !== null && result.dsl === dsl ? result.check : { kind: 'checking' };
}

function ConditionRows({ rows, listId, onChange }: { readonly rows: readonly ConditionRow[]; readonly listId: string; readonly onChange: (rows: readonly ConditionRow[]) => void }) {
  const update = (at: number, patch: Partial<ConditionRow>): void => onChange(rows.map((row, index) => (index === at ? { ...row, ...patch } : row)));
  return (
    <div className="als-rows">
      {rows.length === 0 && <p className="fw-hint">조건이 없다. 줄을 더하거나 검색 화면에서 찾은 조건으로 연다(이 검색으로 → 알람 룰 만들기).</p>}
      {rows.map((row, at) => (
        // 줄은 순서로 가른다 — 같은 필드·연산이 두 줄일 수 있다.
        <div key={at} className="als-row" role="group" aria-label={`조건 ${at + 1}`}>
          <span className="als-row__join">{at === 0 ? '' : '그리고'}</span>
          <input className="ds-input als-row__field" list={listId} aria-label={`조건 ${at + 1} 필드`} placeholder="필드" value={row.field} maxLength={128} onChange={(event) => update(at, { field: event.target.value })} />
          <select className="ds-input als-row__op" aria-label={`조건 ${at + 1} 연산`} value={row.op} onChange={(event) => update(at, { op: event.target.value as RowOp })}>
            {ROW_OPS.map((op) => (
              <option key={op.value} value={op.value}>
                {op.label}
              </option>
            ))}
          </select>
          {row.op === 'exists' ? (
            <span className="als-row__value ds-text-muted">—</span>
          ) : (
            <input className="ds-input als-row__value" aria-label={`조건 ${at + 1} 값`} placeholder={row.op === 'in' ? '값, 값, …' : '값'} value={row.value} maxLength={1024} onChange={(event) => update(at, { value: event.target.value })} />
          )}
          <Button variant="empty" icon="x" ariaLabel={`조건 ${at + 1} 빼기`} onClick={() => onChange(rows.filter((_, index) => index !== at))}>
            {''}
          </Button>
        </div>
      ))}
      <Button variant="secondary" icon="plus" onClick={() => onChange([...rows, { field: '', op: 'eq', value: '' }])}>
        조건 줄
      </Button>
    </div>
  );
}

export function ChannelPicker({
  channels,
  selected,
  missing,
  onChange,
}: {
  readonly channels: readonly NotificationChannel[] | null;
  readonly selected: readonly string[];
  readonly missing: readonly string[];
  readonly onChange: (next: string[]) => void;
}) {
  return (
    <div className="fw-field">
      <span>채널</span>
      <div className="fw-chips" role="group" aria-label="채널">
        <span className="acc-chip als-chip--fixed" title="권한 있는 사용자의 콘솔 종 아이콘에 늘 뜬다">
          화면 알림(늘)
        </span>
        {(channels ?? []).map((channel) => (
          <button key={channel.id} type="button" className="acc-chip" aria-pressed={selected.includes(channel.id)} onClick={() => onChange(toggle(selected, channel.id))}>
            {channel.name}
            {/* 이름에 종류가 이미 있으면(예: "사내 메일") 종류를 다시 적지 않는다. */}
            {!channel.name.includes(CHANNEL_KIND_LABEL[channel.channel_type] ?? channel.channel_type) && <span className="acc-chip__count">{CHANNEL_KIND_LABEL[channel.channel_type] ?? channel.channel_type}</span>}
            {!channel.enabled && <span className="acc-chip__count">꺼짐</span>}
          </button>
        ))}
        {missing.map((id) => (
          <button key={id} type="button" className="acc-chip" aria-pressed title="지금 없는 채널 — 누르면 뺀다" onClick={() => onChange(selected.filter((item) => item !== id))}>
            {id} (없음) ×
          </button>
        ))}
      </div>
      {channels !== null && channels.length === 0 && (
        <span className="fw-hint">
          메일·Webhook 채널이 없다 — 화면 알림만 간다. <a href={NEW_EMAIL_CHANNEL_HREF}>알림 채널 만들기</a>
        </span>
      )}
    </div>
  );
}
