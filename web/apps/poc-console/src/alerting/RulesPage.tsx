/**
 * System › 알람 룰(`/system/alerting/rules`, J41, alerting.md §4.3·§4.4·§4.10). 목록 + 오른쪽 상세(J36 틀).
 *
 * - 목록: 기본 룰(콘텐츠, 지울 수 없다 — 덮어쓰기로 켜기·끄기·임계·억제·채널만) + 사용자 룰. 출처로 거른다.
 * - 행을 누르면 오른쪽에 룰 상세. 사용자 룰 "고치기"·"＋ 새 룰"은 넓은 옆 패널(RuleEditor), 기본 룰 "고치기"는 덮어쓰기 패널이다.
 * - 주소: `?rule=<id>` 그 룰의 옆 패널, `?new=1` 새 룰. 모르는 값은 무시한다(주소는 외부 입력).
 * - 읽기 관리자는 보기만(AC-R12) — 새 룰·켜기·끄기·고치기·지우기를 숨긴다. 막는 것은 server다. 바꾼 일은 server가 감사에 남긴다.
 */
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  deleteAlertRule,
  deleteAlertRuleOverride,
  formatTimestamp,
  listAlertRules,
  listDeviceTypes,
  listNotificationChannels,
  putAlertRuleOverride,
  updateAlertRule,
  type AlertRule,
  type AlertRuleOrigin,
  type NotificationChannel,
} from '@web/api-client';
import { PATHS } from '@web/shell';
import { Button, Card, DataTable, EmptyState, Flyout, Page, ProblemView, SegmentedControl, StatusBadge, sanitizeCell, useTableColumns, type TableColumn, type TableRow } from '@web/design-system';
import { useRequest } from '../hooks/useRequest.ts';
import { useAuth } from '../access/AuthGate.tsx';
import { has } from '../access/model.ts';
import { DetailList, FieldError, ListPanelHost, confirmDiscard } from '../pages/ListPanel.tsx';
import { Severity } from '../alerts/parts.tsx';
import { ChannelPicker, RuleEditor } from './RuleEditor.tsx';
import {
  KIND_LABEL,
  SCOPE_LABEL,
  STATUS_LABEL,
  STATUS_TONE,
  SUPPRESS_OPTIONS,
  WINDOW_OPTIONS,
  appliesText,
  conditionText,
  durationText,
  emptyRuleDraft,
  kindReasonsText,
  kindText,
  defaultsDraftOf,
  differsFromDefaults,
  isEmptyOverride,
  overrideDraftErrors,
  overrideDraftOf,
  overrideFields,
  overrideSpecOf,
  resetOverrideField,
  ruleDraftOf,
  specFromRule,
  thresholdText,
  type OverrideDraft,
  type OverrideField,
} from './model.ts';
import './alerting.css';

type PanelState =
  | { readonly kind: 'view'; readonly ruleId: string }
  | { readonly kind: 'new' }
  | { readonly kind: 'edit'; readonly ruleId: string }
  | { readonly kind: 'delete'; readonly ruleId: string };

const RULE_ID = /^[a-z][a-z0-9_]{0,31}(\.[a-z0-9][a-z0-9_]{0,47}){1,3}$/;

/** 주소의 `?new=1`·`?rule=<id>` → 처음 패널. */
export function rulePanelFromHash(hash: string): PanelState | null {
  const at = hash.indexOf('?');
  const params = new URLSearchParams(at < 0 ? '' : hash.slice(at + 1));
  if (params.get('new') === '1') return { kind: 'new' };
  const id = params.get('rule') ?? '';
  return id.length <= 128 && RULE_ID.test(id) ? { kind: 'view', ruleId: id } : null;
}

function writeHash(panel: PanelState | null): void {
  const query = panel === null ? '' : panel.kind === 'new' ? '?new=1' : `?rule=${encodeURIComponent(panel.ruleId)}`;
  const next = `#${PATHS.alertRules}${query}`;
  if (globalThis.location !== undefined && globalThis.location.hash !== next) globalThis.history?.replaceState(null, '', next);
}

const COLUMNS: readonly TableColumn[] = [
  {
    key: 'state',
    label: '상태',
    render: (value, row) => <StatusBadge tone={STATUS_TONE[row.values.state_code as AlertRule['status']['state']]} label={String(value)} />,
  },
  { key: 'title', label: '이름' },
  { key: 'kind', label: '종류', title: '실시간 = 5초 안에 판정, 주기 = 정해진 간격마다 질의, 장애 = 시스템 상태 판정' },
  // 장비 유형·채널은 옆 패널에서 본다 — 기본으로 숨긴다(일곱 열). 출처(기본 · 덮어씀)는 표에만 있어 남긴다.
  { key: 'origin', label: '출처', title: '기본 = 제품 콘텐츠(지울 수 없다, 덮어쓰기만), 사용자 = 여기서 만든 룰' },
  { key: 'applies', label: '장비 유형', defaultHidden: true },
  { key: 'threshold', label: '임계' },
  {
    key: 'severity',
    label: '심각도',
    render: (_value, row) => <Severity value={row.values.severity_code as AlertRule['severity']} />,
  },
  { key: 'channels', label: '채널', defaultHidden: true, title: '화면 알림에 더해 보내는 채널' },
  { key: 'last_fired', label: '마지막 발동' },
];

export function RulesPage() {
  const auth = useAuth();
  const canChange = auth === null || has(auth.session, 'change');
  const [panel, setPanelState] = useState<PanelState | null>(() => {
    const initial = rulePanelFromHash(globalThis.location?.hash ?? '');
    return initial?.kind === 'new' && !canChange ? null : initial;
  });
  const [origin, setOrigin] = useState<'all' | AlertRuleOrigin>('all');
  const [saved, setSaved] = useState<string | null>(null);
  const dirty = useRef(false);
  // 저장 열쇠 v2: 기본 열을 일곱으로 줄였다(2026-12-29). 옛 저장값이 새 기본을 덮지 않게.
  const cols = useTableColumns('alert-rules.v2', COLUMNS);

  const rules = useRequest(useCallback((signal: AbortSignal) => listAlertRules({ limit: 1000 }, { signal }), []));
  const channels = useRequest(useCallback((signal: AbortSignal) => listNotificationChannels({ signal }), []));
  const types = useRequest(useCallback((signal: AbortSignal) => listDeviceTypes({}, { signal }), []));
  const { run: runRules } = rules;
  useEffect(() => {
    void runRules();
    void channels.run();
    void types.run();
    // 참조 목록은 화면을 열 때 한 번이면 된다.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const setPanel = useCallback((next: PanelState | null): void => {
    if (!confirmDiscard(dirty.current)) return;
    dirty.current = false;
    setPanelState(next);
    writeHash(next);
  }, []);
  const onDirty = useCallback((value: boolean) => {
    dirty.current = value;
  }, []);
  // 같은 화면에서 주소만 바뀌면(다른 화면의 링크·뒤로 가기) 그 패널을 연다. 화면이 패널을 바꿀 때는 replaceState라 이 이벤트가 없다.
  useEffect(() => {
    const onHash = (): void => {
      const next = rulePanelFromHash(globalThis.location?.hash ?? '');
      if (next !== null && (next.kind !== 'new' || canChange)) setPanel(next);
    };
    globalThis.addEventListener?.('hashchange', onHash);
    return () => globalThis.removeEventListener?.('hashchange', onHash);
  }, [setPanel, canChange]);

  const typeNames = useMemo(() => new Map((types.data?.device_types ?? []).map((type) => [type.name, type.display_name ?? type.name])), [types.data]);
  const channelList = channels.data?.channels ?? null;
  const channelNames = useMemo(() => new Map((channelList ?? []).map((channel) => [channel.id, channel.name])), [channelList]);
  const all = rules.data?.rules ?? [];
  const shown = all.filter((rule) => origin === 'all' || rule.origin === origin);
  const panelRule = panel === null || panel.kind === 'new' ? null : (all.find((rule) => rule.id === panel.ruleId) ?? null);

  const rows: readonly TableRow[] = shown.map((rule) => ({
    key: rule.id,
    values: {
      state: rule.enabled ? STATUS_LABEL[rule.status.state] : '꺼짐',
      state_code: rule.enabled ? rule.status.state : 'disabled',
      title: rule.title,
      kind: kindText(rule.kind, rule.evaluate_every),
      origin: rule.origin === 'builtin' ? (rule.override === null || rule.override === undefined ? '기본' : '기본 · 덮어씀') : '사용자',
      applies: appliesText(rule.applies_to, typeNames),
      threshold: thresholdText(rule) ?? '판정 기준',
      severity: rule.severity,
      severity_code: rule.severity,
      channels: rule.channels.length === 0 ? '화면만' : rule.channels.map((id) => channelNames.get(id) ?? id).join(', '),
      last_fired: rule.status.last_fired_at == null ? null : formatTimestamp(rule.status.last_fired_at),
    },
  }));

  const enabledCount = all.filter((rule) => rule.enabled).length;
  const userCount = all.filter((rule) => rule.origin === 'user').length;
  const done = (message: string, next: PanelState | null): void => {
    dirty.current = false;
    setSaved(message);
    setPanelState(next);
    writeHash(next);
    void runRules();
  };

  return (
    <ListPanelHost open={panel !== null} wide={panel?.kind === 'new' || (panel?.kind === 'edit' && panelRule?.origin === 'user')}>
      <Page status={rules.error === null ? undefined : <ProblemView error={rules.error} />}>
        {saved !== null && (
          <p className="acc-banner acc-banner--good" role="status">
            {saved}
            <Button variant="empty" onClick={() => setSaved(null)}>
              닫기
            </Button>
          </p>
        )}
        <div className="ds-g12">
          <Card
            list
            span={12}
            title="알람 룰"
            meta={rules.data === null ? undefined : `켜짐 ${enabledCount} / ${all.length} · 사용자 ${userCount}`}
            hint="무엇을 셀지(검색과 같은 조건)·몇 분 동안 몇 건이면 울릴지·누구에게 알릴지를 정한다. 기본 룰은 지울 수 없고 켜기·끄기·임계·억제·채널만 바꾼다. 검색 화면에서 찾은 조건으로 바로 만들 수도 있다(이 검색으로 → 알람 룰 만들기)."
            actions={
              <span className="lp-actions">
                <SegmentedControl<'all' | AlertRuleOrigin>
                  ariaLabel="출처"
                  value={origin}
                  options={[
                    { value: 'all', label: '전체' },
                    { value: 'builtin', label: '기본' },
                    { value: 'user', label: '사용자' },
                  ]}
                  onChange={setOrigin}
                />
                {cols.settings}
                {canChange ? (
                  <Button icon="plus" onClick={() => setPanel({ kind: 'new' })}>
                    새 룰
                  </Button>
                ) : (
                  <span className="acc-readonly">읽기 관리자 — 보기만</span>
                )}
              </span>
            }
          >
            {rules.data !== null && shown.length === 0 ? (
              <EmptyState title={origin === 'user' ? '아직 만든 룰이 없다' : '룰이 없다'} detail="검색에서 찾은 조건으로 만들거나 ＋ 새 룰로 만든다." icon="bell" />
            ) : (
              <DataTable
                label="알람 룰"
                columns={cols.columns}
                rows={rows}
                sort={cols.sort}
                onSortChange={cols.onSortChange}
                onReorder={cols.onReorder}
        control={cols.control}
                selectedKey={panel !== null && panel.kind !== 'new' ? panel.ruleId : null}
                onRowSelect={(row) => {
                  if (panel?.kind === 'view' && panel.ruleId === row.key) return;
                  setPanel({ kind: 'view', ruleId: row.key });
                }}
                empty={rules.pending ? '읽는 중…' : '룰이 없다.'}
              />
            )}
          </Card>
        </div>
      </Page>
      {panel?.kind === 'new' && (
        <RuleEditor
          initial={emptyRuleDraft()}
          onDirty={onDirty}
          onClose={() => setPanel(null)}
          onSaved={(rule) => done(`만들었다 — ${rule.title} · ${kindText(rule.kind, rule.evaluate_every)}${rule.enabled ? '' : ' · 꺼 둔 채로'}`, { kind: 'view', ruleId: rule.id })}
        />
      )}
      {panel?.kind === 'edit' && panelRule !== null && panelRule.origin === 'user' && (
        <UserRuleEdit rule={panelRule} onDirty={onDirty} onClose={() => setPanel({ kind: 'view', ruleId: panelRule.id })} onSaved={(rule) => done(`저장했다 — ${rule.title} (판 ${rule.rule_version})`, { kind: 'view', ruleId: rule.id })} />
      )}
      {panel?.kind === 'edit' && panelRule !== null && panelRule.origin === 'builtin' && (
        <OverrideEditor
          rule={panelRule}
          channels={channelList}
          onDirty={onDirty}
          onClose={() => setPanel({ kind: 'view', ruleId: panelRule.id })}
          onSaved={(rule) => done(`덮어썼다 — ${rule.title}. 기본 룰이 업그레이드돼도 바꾼 값은 남는다.`, { kind: 'view', ruleId: rule.id })}
        />
      )}
      {(panel?.kind === 'view' || panel?.kind === 'delete') && panelRule !== null && (
        <RulePanel
          key={panelRule.id}
          rule={panelRule}
          typeNames={typeNames}
          channelNames={channelNames}
          canChange={canChange}
          confirmDelete={panel.kind === 'delete'}
          onClose={() => setPanel(null)}
          onEdit={() => setPanel({ kind: 'edit', ruleId: panelRule.id })}
          onAskDelete={(ask) => setPanel(ask ? { kind: 'delete', ruleId: panelRule.id } : { kind: 'view', ruleId: panelRule.id })}
          onChanged={(message, gone) => done(message, gone ? null : { kind: 'view', ruleId: panelRule.id })}
        />
      )}
      {panel !== null && panel.kind !== 'new' && panelRule === null && rules.data !== null && (
        <Flyout title="룰을 찾지 못했다" label="룰 없음" onClose={() => setPanel(null)}>
          <p className="ds-text-muted">룰 {sanitizeCell(panel.ruleId)}이(가) 없다 — 지워졌을 수 있다.</p>
        </Flyout>
      )}
    </ListPanelHost>
  );
}

function UserRuleEdit({ rule, onDirty, onClose, onSaved }: { readonly rule: AlertRule; readonly onDirty: (dirty: boolean) => void; readonly onClose: () => void; readonly onSaved: (rule: AlertRule) => void }) {
  const { draft, dslLost } = ruleDraftOf(rule);
  if (dslLost) {
    return (
      <Flyout title={`고치기: ${rule.title}`} label="알람 룰 고치기" onClose={onClose}>
        <p className="acc-banner acc-banner--warn">이 룰의 조건은 화면에서 나타낼 수 없는 모양이다 — 화면에서 고치면 조건이 바뀌므로 고치지 않는다. 켜기·끄기는 상세에서 한다.</p>
      </Flyout>
    );
  }
  return <RuleEditor key={`edit-${rule.id}`} initial={draft} rule={rule} onDirty={onDirty} onClose={onClose} onSaved={onSaved} />;
}

function RulePanel({
  rule,
  typeNames,
  channelNames,
  canChange,
  confirmDelete,
  onClose,
  onEdit,
  onAskDelete,
  onChanged,
}: {
  readonly rule: AlertRule;
  readonly typeNames: ReadonlyMap<string, string>;
  readonly channelNames: ReadonlyMap<string, string>;
  readonly canChange: boolean;
  readonly confirmDelete: boolean;
  readonly onClose: () => void;
  readonly onEdit: () => void;
  readonly onAskDelete: (ask: boolean) => void;
  readonly onChanged: (message: string, gone: boolean) => void;
}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const builtin = rule.origin === 'builtin';
  const overridden = overrideFields(rule);
  const act = (work: Promise<unknown>, message: string, gone = false): void => {
    setBusy(true);
    setError(null);
    work.then(
      () => {
        setBusy(false);
        onChanged(message, gone);
      },
      (cause: unknown) => {
        setBusy(false);
        setError(cause);
      },
    );
  };
  const toggle = (): void => {
    const enabled = !rule.enabled;
    const message = `${enabled ? '켰다' : '껐다'} — ${rule.title}`;
    if (builtin) act(putAlertRuleOverride(rule.id, { ...(rule.override ?? {}), enabled }), message);
    else act(updateAlertRule(rule.id, specFromRule(rule, { enabled })), message);
  };

  return (
    <Flyout
      title={rule.title}
      label={`알람 룰: ${rule.title}`}
      onClose={onClose}
      subhead={
        <span className="lp-actions">
          <StatusBadge tone={STATUS_TONE[rule.enabled ? rule.status.state : 'disabled']} label={rule.enabled ? STATUS_LABEL[rule.status.state] : '꺼짐'} />
          <span className="ds-text-muted">
            {kindText(rule.kind, rule.evaluate_every)} · {builtin ? '기본 룰' : '사용자 룰'} · {rule.id} · 판 {rule.rule_version}
          </span>
        </span>
      }
      footer={
        canChange ? (
          <>
            {builtin ? (
              overridden.length > 0 && (
                <Button variant="secondary" disabled={busy} onClick={() => act(deleteAlertRuleOverride(rule.id), `기본값으로 되돌렸다 — ${rule.title}`)}>
                  기본값으로 되돌리기
                </Button>
              )
            ) : (
              <Button variant="danger" disabled={busy} onClick={() => onAskDelete(true)}>
                지우기…
              </Button>
            )}
            <Button variant="secondary" disabled={busy} onClick={toggle}>
              {rule.enabled ? '끄기' : '켜기'}
            </Button>
            <Button icon="pencil" disabled={busy} onClick={onEdit}>
              고치기
            </Button>
          </>
        ) : undefined
      }
    >
      {error !== null && <ProblemView error={error} />}
      {confirmDelete && (
        <div className="acc-confirm" role="alert">
          <span>지우면 새 알람이 생기지 않는다. 이미 열린 알람은 남고 사람이 닫는다.</span>
          <span className="acc-confirm__actions">
            <Button variant="secondary" onClick={() => onAskDelete(false)}>
              취소
            </Button>
            <Button variant="danger" disabled={busy} onClick={() => act(deleteAlertRule(rule.id), `지웠다 — ${rule.title}`, true)}>
              지우기
            </Button>
          </span>
        </div>
      )}
      {rule.help != null && rule.help.length > 0 && <p className="als-help">{rule.help}</p>}
      {rule.description != null && rule.description.length > 0 && <p className="als-help">{rule.description}</p>}
      {rule.kind === 'periodic' && rule.kind_reasons.length > 0 && <p className="fw-hint">주기 룰인 이유: {kindReasonsText(rule.kind_reasons)}</p>}
      <div className="lp-section">
        <h3 className="ds-section-title">무엇을 · 언제</h3>
        <DetailList
          items={[
            { label: '조건', value: <code className="als-mono">{sanitizeCell(conditionText(rule))}</code> },
            { label: '장비 유형', value: appliesText(rule.applies_to, typeNames) },
            { label: '임계', value: thresholdText(rule) },
            { label: '묶음 키', value: (rule.group_by ?? []).length === 0 ? '없음(조건 전체가 알람 하나)' : (rule.group_by ?? []).join(' · ') },
            ...(rule.clear_filter == null ? [] : [{ label: '해소 조건', value: <code className="als-mono">{sanitizeCell(conditionText({ ...rule, kind: 'realtime', filter: rule.clear_filter }))}</code> }]),
          ]}
        />
      </div>
      <div className="lp-section">
        <h3 className="ds-section-title">알림</h3>
        <DetailList
          items={[
            { label: '심각도', value: <Severity value={rule.severity} /> },
            { label: '알람 단위', value: SCOPE_LABEL[rule.scope] },
            { label: '억제 창', value: `${durationText(rule.suppress) ?? rule.suppress} — 그동안 같은 일로 다시 알리지 않는다` },
            { label: '채널', value: rule.channels.length === 0 ? '화면 알림만' : `화면 알림 + ${rule.channels.map((id) => channelNames.get(id) ?? `${id}(없음)`).join(', ')}` },
            { label: '자동 해결', value: rule.auto_resolve ? '조건이 사라지면 저절로 해결' : '사람이 닫는다' },
          ]}
        />
      </div>
      <div className="lp-section">
        <h3 className="ds-section-title">지금</h3>
        <DetailList
          items={[
            { label: '적재', value: rule.status.message == null ? STATUS_LABEL[rule.enabled ? rule.status.state : 'disabled'] : `${STATUS_LABEL[rule.status.state]} — ${rule.status.message}` },
            // 값이 없는 줄은 빼고 그린다(빈 칸 "—"를 늘어놓지 않는다). 발동이 없으면 그렇다고 적는다.
            ...(rule.status.keys_tracked == null ? [] : [{ label: '세는 묶음 키', value: `${rule.status.keys_tracked.toLocaleString('ko-KR')} / ${rule.status.key_limit?.toLocaleString('ko-KR') ?? '—'}` }]),
            { label: '마지막 발동', value: rule.status.last_fired_at == null ? '아직 없음' : formatTimestamp(rule.status.last_fired_at) },
            { label: builtin ? '덮어쓴 칸' : '만든 때', value: builtin ? (overridden.length === 0 ? '없음 — 기본값 그대로' : overridden.join(' · ')) : rule.created_at == null ? null : `${formatTimestamp(rule.created_at)}${rule.created_by == null ? '' : ` · ${rule.created_by}`}` },
            ...(builtin || rule.updated_at == null || rule.updated_at === rule.created_at ? [] : [{ label: '고친 때', value: `${formatTimestamp(rule.updated_at)}${rule.updated_by == null ? '' : ` · ${rule.updated_by}`}` }]),
          ]}
        />
      </div>
      <p className="lp-actions">
        <a href={`#${PATHS.monitorAlerts}`}>알람 보기 — Monitor › 알람</a>
        <a href={`#${PATHS.accessAudit}`}>바꾼 기록 — System › 감사 기록</a>
      </p>
      {!canChange && <p className="acc-readonly">읽기 관리자 — 보기만. 켜기·끄기·고치기는 일반 관리자 이상이다.</p>}
    </Flyout>
  );
}

/** 기본 룰 덮어쓰기(§4.4.2 "사용자 조정"): 켜기·끄기, 임계, 억제 창, 채널. 조건은 바꿀 수 없다. */
function OverrideEditor({
  rule,
  channels,
  onDirty,
  onClose,
  onSaved,
}: {
  readonly rule: AlertRule;
  readonly channels: readonly NotificationChannel[] | null;
  readonly onDirty: (dirty: boolean) => void;
  readonly onClose: () => void;
  readonly onSaved: (rule: AlertRule) => void;
}) {
  const initial = useMemo(() => overrideDraftOf(rule), [rule]);
  const [draft, setDraft] = useState<OverrideDraft>(initial);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const dirty = JSON.stringify(draft) !== JSON.stringify(initial);
  useEffect(() => onDirty(dirty), [dirty, onDirty]);
  const errors = overrideDraftErrors(draft, rule);
  const first = Object.values(errors)[0]?.[0] ?? null;
  const set = (patch: Partial<OverrideDraft>): void => setDraft((current) => ({ ...current, ...patch }));
  const known = new Set((channels ?? []).map((channel) => channel.id));
  // 칸 단위 되돌리기(FC1): 응답 `defaults`가 있을 때만. 기본값과 다른 칸 옆에 "기본값: … · 기본값으로"를 둔다.
  const base = defaultsDraftOf(rule);
  const differs = differsFromDefaults(draft, rule);
  const channelName = (id: string): string => (channels ?? []).find((channel) => channel.id === id)?.name ?? id;
  const revert = (field: OverrideField, shown: string) =>
    base !== null && differs[field] ? <DefaultHint value={shown} onReset={() => setDraft((current) => resetOverrideField(current, rule, field))} /> : null;
  const save = (): void => {
    if (first !== null || saving) return;
    setSaving(true);
    const body = overrideSpecOf(draft, rule);
    // 모든 칸이 기본값이면 덮어쓰기가 남을 것이 없다 — 빈 본문 PUT 대신 지운다(alerting.yaml AlertRuleDefaults).
    (base !== null && isEmptyOverride(body) ? deleteAlertRuleOverride(rule.id) : putAlertRuleOverride(rule.id, body)).then(onSaved, (cause: unknown) => {
      setSaving(false);
      setError(cause);
    });
  };
  return (
    <Flyout
      title={`덮어쓰기: ${rule.title}`}
      label={`기본 룰 덮어쓰기: ${rule.title}`}
      onClose={onClose}
      subhead={<span className="ds-text-muted">기본 룰은 조건을 바꾸지 않는다 — 켜기·끄기·임계·억제·채널만. 바꾼 값은 따로 저장돼 업그레이드 뒤에도 남는다.</span>}
      footer={
        <div className="fw-foot">
          <span className="fw-foot__status">{first !== null && <span className="fw-bad">{first}</span>}</span>
          <Button variant="secondary" onClick={onClose}>
            취소
          </Button>
          <Button onClick={save} disabled={saving || first !== null || !dirty}>
            {saving ? '저장 중…' : '저장'}
          </Button>
        </div>
      }
    >
      <div className="fw-editor">
        {error !== null && <ProblemView error={error} />}
        <DetailList items={[{ label: '조건', value: <code className="als-mono">{sanitizeCell(conditionText(rule))}</code> }, { label: '종류', value: `${KIND_LABEL[rule.kind]} · ${kindText(rule.kind, rule.evaluate_every)}` }]} />
        <label className="fw-field als-check">
          <input type="checkbox" checked={draft.enabled} onChange={(event) => set({ enabled: event.target.checked })} />
          <span>켜기</span>
          {revert('enabled', base?.enabled === true ? '켜짐' : '꺼짐')}
        </label>
        {rule.kind !== 'health' && rule.threshold != null && (
          <div className="fw-field">
            <span>임계</span>
            <div className="fw-row als-sentence">
              <select className="ds-input als-select" aria-label="창 길이" value={draft.window} onChange={(event) => set({ window: event.target.value })}>
                {(WINDOW_OPTIONS.includes(draft.window) ? WINDOW_OPTIONS : [draft.window, ...WINDOW_OPTIONS]).map((value) => (
                  <option key={value} value={value}>
                    {durationText(value)}
                  </option>
                ))}
              </select>
              <span>동안</span>
              <input className="ds-input als-count" aria-label="건수 임계" inputMode="numeric" maxLength={9} value={draft.countGte} onChange={(event) => set({ countGte: event.target.value.replace(/[^0-9]/g, '') })} />
              <span>건 이상</span>
            </div>
            {revert('threshold', base === null ? '' : `${durationText(base.window) ?? base.window} 동안 ${Number(base.countGte).toLocaleString('ko-KR')}건 이상`)}
            <FieldError messages={errors['threshold']} />
          </div>
        )}
        {rule.kind === 'health' && <p className="fw-hint">장애 룰의 판정 기준(예: 몇 분 끊기면)은 이 화면에서 바꾸지 않는다.</p>}
        <label className="fw-field">
          <span>억제 창</span>
          <select className="ds-input als-select" value={draft.suppress} onChange={(event) => set({ suppress: event.target.value })}>
            {(SUPPRESS_OPTIONS.includes(draft.suppress) ? SUPPRESS_OPTIONS : [draft.suppress, ...SUPPRESS_OPTIONS]).map((value) => (
              <option key={value} value={value}>
                {durationText(value)}
              </option>
            ))}
          </select>
          {revert('suppress', base === null ? '' : (durationText(base.suppress) ?? base.suppress))}
        </label>
        <ChannelPicker channels={channels} selected={draft.channels} missing={draft.channels.filter((id) => channels !== null && !known.has(id))} onChange={(next) => set({ channels: next })} />
        {revert('channels', base === null ? '' : base.channels.length === 0 ? '화면 알림만' : base.channels.map(channelName).join(', '))}
        {(channels ?? []).some((channel) => draft.channels.includes(channel.id) && !channel.enabled) && <p className="fw-hint">꺼 둔 채널은 골라도 보내지 않는다 — 채널 화면에서 켠다.</p>}
      </div>
    </Flyout>
  );
}

/** 기본값과 다른 칸의 한 줄: "기본값: 15분 · 기본값으로". 누르면 그 칸만 기본값으로(저장 전까지는 초안만 바뀐다). */
function DefaultHint({ value, onReset }: { readonly value: string; readonly onReset: () => void }) {
  return (
    <span className="fw-hint als-default">
      기본값: {value}{' '}
      <button type="button" className="als-default__reset" onClick={onReset}>
        기본값으로
      </button>
    </span>
  );
}
