/**
 * 새 전송·고치기 패널(J34, access-forwarding.md ⑦, AF-D2·D3·D5·D6). 목록 위 **넓은 옆 패널(720px)** 하나에서 끝낸다.
 *
 * 위에서 아래로: 템플릿(syslog TCP 514가 골라진 채) → ① 대상 → ② 무엇을 → ③ 형식 → 미리 보기(칸을 바꿀 때마다 0.5초 모아 자동, AF-D6) →
 * 고급(접힘) → 바닥 고정 줄(테스트 결과 · 테스트 전송 · 저장 · 취소 · 지금 막힌 이유). 테스트 없이도 저장할 수 있다(AF-D5).
 *
 * 미리 보기 메시지는 장비가 보낸 원문(적대적 입력)이다 — 글자로만 그린다(`<pre>` 안 텍스트, sanitizeCell).
 * CA 인증서(PEM)는 파일을 글자로 읽어 본문에 싣는다. 클라이언트 개인 키는 이 화면에서 받지 않는다(mTLS는 남은 일).
 */
import { useEffect, useId, useRef, useState } from 'react';
import {
  ApiError,
  createForwardRule,
  formatNumber,
  previewForwardRule,
  testForwardRule,
  updateForwardRule,
  type Device,
  type DeviceType,
  type ForwardPreviewResult,
  type ForwardRule,
  type ForwardTestResult,
} from '@web/api-client';
import { Button, Flyout, ProblemView, SegmentedControl, sanitizeCell } from '@web/design-system';
import {
  FORMAT_LABELS,
  NOTICE_TEXT,
  TEMPLATES,
  applyTemplate,
  blockReason,
  bytesRate,
  checkHost,
  previewable,
  specOf,
  testText,
  type Draft,
  type FormatKind,
  type Protocol,
  type ScopeKind,
} from './model.ts';

const PREVIEW_DEBOUNCE_MS = 500;
const PEM_MAX_BYTES = 65_536;

export interface RuleEditorProps {
  readonly initial: Draft;
  /** 고치는 규칙. 없으면 새 전송. */
  readonly rule?: ForwardRule;
  readonly types: readonly DeviceType[];
  readonly devices: readonly Device[];
  readonly onDirty: (dirty: boolean) => void;
  readonly onClose: () => void;
  readonly onSaved: (rule: ForwardRule, tested: boolean) => void;
}

type PreviewState =
  | { readonly kind: 'idle' }
  | { readonly kind: 'loading' }
  | { readonly kind: 'ok'; readonly result: ForwardPreviewResult }
  | { readonly kind: 'error'; readonly error: unknown };

function Step({ n, done, title, hint, children }: { readonly n: number; readonly done: boolean; readonly title: string; readonly hint?: string; readonly children: React.ReactNode }) {
  return (
    <section className={done ? 'fw-step fw-step--done' : 'fw-step'} aria-label={title}>
      <h3 className="fw-step__title">
        <span className="fw-step__n" aria-hidden="true">
          {done ? '✓' : n}
        </span>
        {title}
        {hint !== undefined && <span className="fw-step__hint">{hint}</span>}
      </h3>
      {children}
    </section>
  );
}

function forwarderDown(error: unknown): boolean {
  return error instanceof ApiError && error.status === 503 && (error.problem?.type ?? '').endsWith('forwarder-unavailable');
}

export function RuleEditor({ initial, rule, types, devices, onDirty, onClose, onSaved }: RuleEditorProps) {
  const [draft, setDraft] = useState<Draft>(initial);
  const [preview, setPreview] = useState<PreviewState>({ kind: 'idle' });
  const [test, setTest] = useState<{ readonly kind: 'running' } | { readonly kind: 'done'; readonly result: ForwardTestResult } | { readonly kind: 'error'; readonly error: unknown } | null>(null);
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState<unknown>(null);
  const hostId = useId();
  const portId = useId();
  const pemInput = useRef<HTMLInputElement | null>(null);
  const editing = rule !== undefined;

  const set = (patch: Partial<Draft>): void => {
    setDraft((current) => ({ ...current, ...patch }));
    setTest(null);
    setSaveError(null);
  };
  const dirty = JSON.stringify(draft) !== JSON.stringify(initial);
  useEffect(() => onDirty(dirty), [dirty, onDirty]);

  // 미리 보기: 칸을 바꿀 때마다 0.5초 모아 자동(AF-D6). 앞선 요청은 끊는다.
  const specKey = JSON.stringify(specOf(draft));
  const canPreview = previewable(draft);
  useEffect(() => {
    if (!canPreview) {
      setPreview({ kind: 'idle' });
      return undefined;
    }
    const controller = new AbortController();
    setPreview({ kind: 'loading' });
    const timer = setTimeout(() => {
      previewForwardRule({ rule: JSON.parse(specKey) as ReturnType<typeof specOf>, ...(rule === undefined ? {} : { rule_id: rule.rule_id }) }, { signal: controller.signal }).then(
        (result) => setPreview({ kind: 'ok', result }),
        (error: unknown) => {
          if (!controller.signal.aborted) setPreview({ kind: 'error', error });
        },
      );
    }, PREVIEW_DEBOUNCE_MS);
    return () => {
      clearTimeout(timer);
      controller.abort();
    };
  }, [specKey, canPreview, rule]);

  const host = checkHost(draft.host, draft.port);
  const reason = blockReason(draft);
  const name = draft.name.trim() === '' ? `${draft.host.trim() || '대상'} 전송` : draft.name.trim();
  const down = preview.kind === 'error' && forwarderDown(preview.error);

  const runTest = (): void => {
    if (reason !== null) return;
    setTest({ kind: 'running' });
    testForwardRule({ rule: { ...specOf(draft), name }, ...(rule === undefined ? {} : { rule_id: rule.rule_id }) }).then(
      (result) => setTest({ kind: 'done', result }),
      (error: unknown) => setTest({ kind: 'error', error }),
    );
  };

  const save = (enabled: boolean = draft.enabled): void => {
    if (reason !== null || saving) return;
    setSaving(true);
    setSaveError(null);
    const body = { ...specOf({ ...draft, enabled }) };
    (rule === undefined ? createForwardRule(body) : updateForwardRule(rule.rule_id, body)).then(
      (saved) => {
        setSaving(false);
        onSaved(saved, test?.kind === 'done' && test.result.result === 'ok');
      },
      (error: unknown) => {
        setSaving(false);
        setSaveError(error);
      },
    );
  };

  const ruleLimit = saveError instanceof ApiError && (saveError.problem?.type ?? '').endsWith('rule-limit');

  const onPem = (file: File | undefined): void => {
    if (file === undefined) return;
    if (file.size > PEM_MAX_BYTES) {
      set({ caPem: null });
      setSaveError(new Error('CA 인증서는 64 KiB까지다.'));
      return;
    }
    void file.text().then((text) => set({ caPem: text }));
  };

  return (
    <Flyout
      size="l"
      title={editing ? `고치기: ${rule.name ?? destHost(rule)}` : '새 전송'}
      label={editing ? '전송 규칙 고치기' : '새 전송'}
      onClose={onClose}
      subhead={<span className="ds-text-muted">이름은 대상 주소로 자동({name}) — 고급에서 바꾼다{editing ? ' · 고쳐도 보내던 위치는 그대로다' : ''}</span>}
      footer={
        <div className="fw-foot">
          <div className="fw-foot__status" aria-live="polite">
            {test?.kind === 'running' && <span className="ds-text-muted">대상에 연결하는 중…</span>}
            {test?.kind === 'done' && <span className={test.result.result === 'ok' ? 'fw-ok' : 'fw-bad'}>{testText(test.result, name)}</span>}
            {test?.kind === 'error' && (
              <span className="fw-bad">{forwarderDown(test.error) ? '✕ forwarder가 답하지 않아 테스트할 수 없다' : test.error instanceof ApiError && test.error.status === 429 ? '같은 대상에는 5초 뒤 다시 보낸다' : '✕ 테스트 전송을 보내지 못했다'}</span>
            )}
            {test === null && <span className="ds-text-muted">{reason ?? '테스트 없이도 저장할 수 있다'}</span>}
          </div>
          <Button variant="secondary" icon="send" disabled={reason !== null || test?.kind === 'running' || down} onClick={runTest} title="지금 대상에 연결해 미리 보기 3건을 forward test 표시와 함께 보낸다(저장 전)">
            테스트 전송
          </Button>
          <Button variant="secondary" onClick={onClose}>
            취소
          </Button>
          <Button disabled={reason !== null || saving} onClick={() => save()}>
            {saving ? '저장하는 중…' : editing ? '저장' : '저장하고 보내기 시작'}
          </Button>
        </div>
      }
    >
      <div className="fw-editor">
        {!editing && (
          <section aria-label="템플릿">
            <p className="fw-step__hint">템플릿 — 누르면 대상·형식이 채워진다. 기본은 syslog TCP 514</p>
            <div className="fw-templates" role="radiogroup" aria-label="템플릿">
              {TEMPLATES.map((template) => (
                <button
                  key={template.id}
                  type="button"
                  role="radio"
                  aria-checked={draft.template === template.id}
                  className="fw-template"
                  onClick={() => {
                    setDraft((current) => applyTemplate(current, template.id));
                    setTest(null);
                  }}
                >
                  <strong>{template.label}</strong>
                  <span>{template.detail}</span>
                  {template.note !== undefined && <small>{template.note}</small>}
                </button>
              ))}
            </div>
          </section>
        )}

        <Step n={1} done={host.ok} title="대상 — 어디로" hint="주소만 넣으면 된다">
          <div className="fw-row">
            <label className="fw-field fw-field--grow" htmlFor={hostId}>
              <span>주소</span>
              <input
                id={hostId}
                className="ds-input"
                value={draft.host}
                maxLength={253}
                placeholder="예: 10.0.5.20 또는 siem.example.com"
                autoFocus={!editing}
                aria-invalid={draft.host.length > 0 && !host.ok}
                onChange={(event) => set({ host: event.target.value })}
              />
            </label>
            <label className="fw-field fw-field--port" htmlFor={portId}>
              <span>포트</span>
              <input id={portId} className="ds-input" inputMode="numeric" value={draft.port} maxLength={5} onChange={(event) => set({ port: event.target.value })} />
            </label>
            <div className="fw-field">
              <span>프로토콜</span>
              <SegmentedControl<Protocol>
                ariaLabel="프로토콜"
                options={[
                  { value: 'udp', label: 'UDP' },
                  { value: 'tcp', label: 'TCP' },
                  { value: 'tls', label: 'TLS' },
                ]}
                value={draft.protocol}
                onChange={(protocol) => set({ protocol, ...(draft.port === '514' && protocol === 'tls' ? { port: '6514' } : draft.port === '6514' && protocol !== 'tls' ? { port: '514' } : {}) })}
              />
            </div>
          </div>
          {host.message !== '' && <p className={host.ok ? 'fw-hint' : 'fw-hint fw-bad'}>{host.message}</p>}
          {draft.protocol === 'udp' && (
            <p className="acc-banner acc-banner--warn">UDP는 보내기만 하고 도착을 확인할 수 없다 — 대상이 꺼져도 끊김을 모르고, 끊긴 동안의 로그는 이어 보내지 않는다. 확인이 필요하면 TCP를 쓴다.</p>
          )}
          {draft.protocol === 'tls' && (
            <div className="fw-tls">
              <span className="fw-field">
                <span>CA 인증서</span>
                <span className="lp-actions">
                  <input ref={pemInput} type="file" accept=".pem,.crt,.cer" hidden onChange={(event) => onPem(event.target.files?.[0])} aria-label="CA 인증서 파일" />
                  <Button variant="secondary" onClick={() => pemInput.current?.click()}>
                    {draft.caPem === null ? 'PEM 올리기…' : '올림 · 바꾸기'}
                  </Button>
                  {draft.caPem !== null && (
                    <Button variant="empty" onClick={() => set({ caPem: null })}>
                      빼기
                    </Button>
                  )}
                </span>
              </span>
              <p className="fw-hint">대상 인증서를 믿을 근거. 비우면 시스템 CA로 검증한다. 자체 서명이면 그 인증서를 올린다 — 검증을 끄는 선택은 없다.</p>
            </div>
          )}
        </Step>

        <Step n={2} done={host.ok && (draft.scopeKind === 'all' || (draft.scopeKind === 'device_type' ? draft.typeCodes.length > 0 : draft.deviceIds.length > 0))} title="무엇을 — 어떤 로그">
          <SegmentedControl<ScopeKind>
            ariaLabel="범위"
            options={[
              { value: 'all', label: '전체' },
              { value: 'device_type', label: '장비 유형' },
              { value: 'device', label: '장비' },
            ]}
            value={draft.scopeKind}
            onChange={(scopeKind) => set({ scopeKind })}
          />
          {draft.scopeKind === 'all' && <p className="fw-hint">모든 수신 로그 — 미등록 장비·해석 실패 로그도 포함한다.</p>}
          {draft.scopeKind === 'device_type' && (
            <div className="fw-chips" role="group" aria-label="장비 유형">
              {types
                .filter((type) => !type.retired)
                .map((type) => (
                  <button
                    key={type.code}
                    type="button"
                    className="acc-chip"
                    aria-pressed={draft.typeCodes.includes(type.code)}
                    onClick={() => set({ typeCodes: toggle(draft.typeCodes, type.code) })}
                  >
                    {type.name}
                    <span className="acc-chip__count">{type.display_name}</span>
                  </button>
                ))}
              {types.length === 0 && <span className="ds-text-muted">장비 유형 목록을 읽지 못했다.</span>}
            </div>
          )}
          {draft.scopeKind === 'device' && (
            <div className="fw-chips" role="group" aria-label="장비">
              {devices
                .filter((device) => device.deleted_at === null)
                .map((device) => (
                  <button key={device.id} type="button" className="acc-chip" aria-pressed={draft.deviceIds.includes(device.id)} onClick={() => set({ deviceIds: toggle(draft.deviceIds, device.id) })}>
                    {device.name}
                  </button>
                ))}
              {devices.length === 0 && <span className="ds-text-muted">등록 장비가 없다 — System › Devices에서 등록한다.</span>}
            </div>
          )}
          {preview.kind === 'ok' && (
            <p className="fw-estimate" role="status">
              최근 {preview.result.scanned_seconds}초 일치 {formatNumber(preview.result.matched_records)}건 · 예상 약 {formatNumber(preview.result.estimated_eps ?? null)} EPS · {bytesRate(preview.result.estimated_bytes_per_sec) ?? '—'}
            </p>
          )}
        </Step>

        <Step n={3} done={host.ok} title="형식 — 어떤 모양" hint="SIEM이 받을 줄 아는 모양">
          <SegmentedControl<FormatKind>
            ariaLabel="형식"
            options={(['raw', 'syslog', 'json'] as const).map((value) => ({ value, label: FORMAT_LABELS[value] }))}
            value={draft.format}
            onChange={(format) => set({ format })}
          />
          {draft.format === 'syslog' && <p className="fw-hint">원본 앞에 RFC {draft.syslogRfc} 머리(HOSTNAME = 장비 이름, APP-NAME = 장비 유형). 겹친 건은 [fwd@0 off=…]로 가린다.</p>}
          {draft.format === 'json' && <p className="fw-hint">OCSF 경로를 키로 쓰는 JSON 한 줄. metadata.uid로 겹친 건을 가린다.</p>}
        </Step>

        <section className="fw-preview" aria-label="미리 보기">
          <h3 className="fw-step__title">
            미리 보기 — 실제로 나갈 줄 <span className="fw-step__hint">최근 1분에서 3건 · 칸을 바꾸면 다시 만든다</span>
          </h3>
          {preview.kind === 'idle' && <p className="ds-text-muted">주소와 범위를 고르면 나갈 줄이 여기에 나온다.</p>}
          {preview.kind === 'loading' && <p className="ds-text-muted">만드는 중…</p>}
          {preview.kind === 'error' &&
            (down ? (
              <p className="acc-banner acc-banner--bad" role="alert">
                forwarder가 응답하지 않아 미리 보기·테스트를 할 수 없다. 저장은 되지만 돌아올 때까지 보내지 않는다 → <a href="#/monitor/system">Monitor › System</a>
              </p>
            ) : (
              <ProblemView error={preview.error} />
            ))}
          {preview.kind === 'ok' && (
            <>
              {preview.result.samples.length === 0 ? (
                <p className="ds-text-muted">최근 1분에 이 범위의 로그가 없다 — 저장하면 들어오는 대로 보낸다.</p>
              ) : (
                <pre className="fw-samples">
                  {preview.result.samples.map((sample, at) => (
                    <code key={at}>
                      {sanitizeCell(sample.message) ?? ''}
                      {sample.truncated ? ' …(잘려 나간다)' : ''}
                      {'\n'}
                    </code>
                  ))}
                </pre>
              )}
              {preview.result.notices.length > 0 && (
                <ul className="fw-notices">
                  {preview.result.notices.map((notice) => (
                    <li key={notice}>{NOTICE_TEXT[notice] ?? notice}</li>
                  ))}
                </ul>
              )}
            </>
          )}
        </section>

        <details className="fw-advanced">
          <summary>고급 — 기본값이면 손대지 않는다</summary>
          <div className="fw-advanced__grid">
            <label className="fw-field">
              <span>이름</span>
              <input className="ds-input" value={draft.name} maxLength={128} placeholder={`${draft.host.trim() || '대상'} 전송`} onChange={(event) => set({ name: event.target.value })} />
            </label>
            {draft.protocol !== 'udp' && (
              <div className="fw-field">
                <span>메시지 구분</span>
                <SegmentedControl<'auto' | 'lf' | 'octet'>
                  ariaLabel="메시지 구분"
                  options={[
                    { value: 'auto', label: `기본(${draft.protocol === 'tls' ? '길이 접두' : '줄바꿈'})` },
                    { value: 'lf', label: '줄바꿈(LF)' },
                    { value: 'octet', label: '길이 접두' },
                  ]}
                  value={draft.framing}
                  onChange={(framing) => set({ framing })}
                />
              </div>
            )}
            <label className="fw-field">
              <span>메시지 크기 상한 (B)</span>
              <input className="ds-input" inputMode="numeric" value={draft.maxBytes} placeholder={draft.protocol === 'udp' ? '8,192' : '65,536'} onChange={(event) => set({ maxBytes: event.target.value })} />
              <small className="fw-hint">넘으면 잘라 보내고 센다</small>
            </label>
            {draft.format === 'syslog' && (
              <div className="fw-field">
                <span>syslog RFC · facility</span>
                <span className="lp-actions">
                  <SegmentedControl<'5424' | '3164'>
                    ariaLabel="syslog RFC"
                    options={[
                      { value: '5424', label: '5424' },
                      { value: '3164', label: '3164' },
                    ]}
                    value={draft.syslogRfc}
                    onChange={(syslogRfc) => set({ syslogRfc })}
                  />
                  <select className="ds-select" aria-label="facility" value={draft.facility} onChange={(event) => set({ facility: Number(event.target.value) })}>
                    {Array.from({ length: 24 }, (_, at) => (
                      <option key={at} value={at}>
                        {at >= 16 ? `local${at - 16} (${at})` : at}
                      </option>
                    ))}
                  </select>
                </span>
              </div>
            )}
            {draft.format === 'json' && (
              <label className="devices-toggle">
                <input type="checkbox" checked={draft.includeRaw} onChange={(event) => set({ includeRaw: event.target.checked })} />
                원본(raw_data)도 싣는다
              </label>
            )}
            <p className="fw-hint">따라잡기 속도: 자동(평소 전송률의 3배, 최소 1만 EPS). 시작 위치: 저장한 순간부터 — 지난 로그는 검색에서 내보낸다.</p>
          </div>
        </details>

        {saveError !== null &&
          (ruleLimit ? (
            <div className="acc-confirm" role="alert">
              <span>켜진 규칙이 상한(8개)이다. 꺼 둔 채로 저장하거나, 다른 규칙을 끈 뒤 저장한다.</span>
              <span className="acc-confirm__actions">
                <Button variant="secondary" onClick={() => save(false)}>
                  꺼 둔 채로 저장
                </Button>
              </span>
            </div>
          ) : (
            <ProblemView error={saveError} />
          ))}
      </div>
    </Flyout>
  );
}

function toggle(values: readonly number[], value: number): readonly number[] {
  return values.includes(value) ? values.filter((candidate) => candidate !== value) : [...values, value];
}

function destHost(rule: ForwardRule): string {
  return rule.dest.host;
}
