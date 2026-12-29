/**
 * System › 알림 채널(`/system/alerting/channels`, J41, alerting.md §4.6, AL-G4). 메일(SMTP 릴레이)·Webhook 목록 + 오른쪽 상세.
 *
 * - 행을 누르면 오른쪽 상세: 대상·받는 사람·마지막 시험·이 채널을 쓰는 룰. **시험 발송**은 저장한 채널로 지금 한 번(재시도 없음, 3초).
 * - 비밀 값(메일 비밀번호, Webhook 서명 키·추가 헤더 값)은 **다시 보이지 않는다** — 응답에 없고 "저장됨"만 안다. 고칠 때는 "바꾸기"를 눌러
 *   새 값을 넣는다. 누르지 않으면 보내지 않아 지금 값이 남는다(alerting.yaml updateNotificationChannel).
 * - 주소: `?channel=<id>` 그 채널의 옆 패널, `?new=email|webhook` 새 채널(J40 보고서의 "메일 서버가 없다" 안내가 `?new=email`로 온다).
 * - 읽기 관리자는 보기만(AC-R12). 지우기는 룰이 쓰고 있으면 server가 거절하고(`409 channel-in-use`) 쓰는 룰을 보인다.
 */
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  ApiError,
  createNotificationChannel,
  deleteNotificationChannel,
  formatTimestamp,
  listAlertRules,
  listNotificationChannels,
  testNotificationChannel,
  updateNotificationChannel,
  type AlertRule,
  type ChannelTestResult,
  type NotificationChannel,
} from '@web/api-client';
import { PATHS } from '@web/shell';
import { Button, Card, DataTable, EmptyState, Flyout, Page, ProblemView, SegmentedControl, StatusBadge, sanitizeCell, useTableColumns, type TableColumn, type TableRow } from '@web/design-system';
import { useRequest } from '../hooks/useRequest.ts';
import { useAuth } from '../access/AuthGate.tsx';
import { has } from '../access/model.ts';
import { DetailList, FieldError, ListPanelHost, confirmDiscard } from '../pages/ListPanel.tsx';
import {
  CHANNEL_KIND_LABEL,
  channelDraftErrors,
  channelDraftOf,
  channelSpecOf,
  channelTarget,
  emptyChannelDraft,
  randomSecret,
  testText,
  type ChannelDraft,
  type ChannelKind,
} from './model.ts';
import './alerting.css';

type PanelState =
  | { readonly kind: 'view'; readonly channelId: string }
  | { readonly kind: 'new'; readonly type: ChannelKind }
  | { readonly kind: 'edit'; readonly channelId: string }
  | { readonly kind: 'delete'; readonly channelId: string };

const CHANNEL_ID = /^[a-z0-9][a-z0-9_-]{0,63}$/;

export function channelPanelFromHash(hash: string): PanelState | null {
  const at = hash.indexOf('?');
  const params = new URLSearchParams(at < 0 ? '' : hash.slice(at + 1));
  const fresh = params.get('new');
  if (fresh === 'email' || fresh === 'webhook') return { kind: 'new', type: fresh };
  if (fresh === '1') return { kind: 'new', type: 'email' };
  const id = params.get('channel') ?? '';
  return CHANNEL_ID.test(id) ? { kind: 'view', channelId: id } : null;
}

function writeHash(panel: PanelState | null): void {
  const query = panel === null ? '' : panel.kind === 'new' ? `?new=${panel.type}` : `?channel=${encodeURIComponent(panel.channelId)}`;
  const next = `#${PATHS.alertChannels}${query}`;
  if (globalThis.location !== undefined && globalThis.location.hash !== next) globalThis.history?.replaceState(null, '', next);
}

function testTone(result: ChannelTestResult | null | undefined): 'good' | 'critical' | 'neutral' {
  if (result == null) return 'neutral';
  return result.result === 'delivered' ? 'good' : 'critical';
}

const COLUMNS: readonly TableColumn[] = [
  {
    key: 'enabled',
    label: '상태',
    render: (value) => <StatusBadge tone={value === '켜짐' ? 'good' : 'neutral'} label={String(value)} />,
  },
  { key: 'name', label: '이름' },
  { key: 'type', label: '종류' },
  { key: 'target', label: '대상' },
  {
    key: 'last_test',
    label: '마지막 시험',
    render: (value, row) => (value === null ? <span className="ds-nodata">시험 안 함</span> : <StatusBadge tone={row.values.test_tone as 'good' | 'critical'} label={String(value)} />),
  },
  { key: 'rules', label: '쓰는 룰', numeric: true },
];

export function ChannelsPage() {
  const auth = useAuth();
  const canChange = auth === null || has(auth.session, 'change');
  const [panel, setPanelState] = useState<PanelState | null>(() => {
    const initial = channelPanelFromHash(globalThis.location?.hash ?? '');
    return initial?.kind === 'new' && !canChange ? null : initial;
  });
  const [saved, setSaved] = useState<string | null>(null);
  const dirty = useRef(false);
  const cols = useTableColumns('alert-channels', COLUMNS);
  const channels = useRequest(useCallback((signal: AbortSignal) => listNotificationChannels({ signal }), []));
  const rules = useRequest(useCallback((signal: AbortSignal) => listAlertRules({ limit: 1000 }, { signal }), []));
  const { run: runChannels } = channels;
  const { run: runRules } = rules;
  useEffect(() => {
    void runChannels();
    void runRules();
  }, [runChannels, runRules]);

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
      const next = channelPanelFromHash(globalThis.location?.hash ?? '');
      if (next !== null && (next.kind !== 'new' || canChange)) setPanel(next);
    };
    globalThis.addEventListener?.('hashchange', onHash);
    return () => globalThis.removeEventListener?.('hashchange', onHash);
  }, [setPanel, canChange]);

  const list = channels.data?.channels ?? [];
  const usage = useMemo(() => {
    const map = new Map<string, AlertRule[]>();
    for (const rule of rules.data?.rules ?? []) for (const id of rule.channels) map.set(id, [...(map.get(id) ?? []), rule]);
    return map;
  }, [rules.data]);
  const panelChannel = panel === null || panel.kind === 'new' ? null : (list.find((channel) => channel.id === panel.channelId) ?? null);
  const hasEmail = list.some((channel) => channel.channel_type === 'email');

  const rows: readonly TableRow[] = list.map((channel) => ({
    key: channel.id,
    values: {
      enabled: channel.enabled ? '켜짐' : '꺼짐',
      name: channel.name,
      type: CHANNEL_KIND_LABEL[channel.channel_type] ?? channel.channel_type,
      target: channelTarget(channel),
      last_test: channel.last_test == null ? null : `${channel.last_test.result === 'delivered' ? '보냄' : '실패'} · ${formatTimestamp(channel.last_test.attempted_at)}`,
      test_tone: testTone(channel.last_test),
      rules: rules.data === null ? null : (usage.get(channel.id)?.length ?? 0),
    },
  }));

  const done = (message: string, next: PanelState | null): void => {
    dirty.current = false;
    setSaved(message);
    setPanelState(next);
    writeHash(next);
    void runChannels();
    void runRules();
  };

  return (
    <ListPanelHost open={panel !== null}>
      <Page status={channels.error === null ? undefined : <ProblemView error={channels.error} />}>
        {saved !== null && (
          <p className="acc-banner acc-banner--good" role="status">
            {saved}
            <Button variant="empty" onClick={() => setSaved(null)}>
              닫기
            </Button>
          </p>
        )}
        {channels.data !== null && !hasEmail && (
          <p className="acc-banner acc-banner--warn" role="status">
            메일 채널이 없다 — 알람 메일과 보고서 메일이 이 채널의 메일 서버(사내 SMTP 릴레이)로 나간다.
            {canChange && (
              <Button variant="secondary" icon="plus" onClick={() => setPanel({ kind: 'new', type: 'email' })}>
                메일 채널 만들기
              </Button>
            )}
          </p>
        )}
        <div className="ds-g12">
          <Card
            list
            span={12}
            title="알림 채널"
            meta={channels.data === null ? undefined : `${list.length}개`}
            hint="알람을 화면 알림에 더해 어디로 보낼지. 메일은 사내 SMTP 릴레이로, Webhook은 사내 메신저·티켓 시스템으로 POST JSON을 보낸다(서명 헤더 포함). 보낼 때 실패하면 1·5·30초 뒤 세 번 다시 보내고, 끝내 실패하면 '통지 실패' 알람이 뜬다."
            actions={
              <span className="lp-actions">
                {cols.settings}
                {canChange ? (
                  <>
                    <Button variant="secondary" icon="plus" onClick={() => setPanel({ kind: 'new', type: 'webhook' })}>
                      Webhook
                    </Button>
                    <Button icon="plus" onClick={() => setPanel({ kind: 'new', type: 'email' })}>
                      메일
                    </Button>
                  </>
                ) : (
                  <span className="acc-readonly">읽기 관리자 — 보기만</span>
                )}
              </span>
            }
          >
            {channels.data !== null && list.length === 0 ? (
              <EmptyState title="채널이 없다 — 알람은 화면 알림으로만 간다" detail={canChange ? '메일 또는 Webhook 채널을 만든다.' : '채널은 일반 관리자가 만든다.'} icon="send" />
            ) : (
              <DataTable
                label="알림 채널"
                columns={cols.columns}
                rows={rows}
                sort={cols.sort}
                onSortChange={cols.onSortChange}
                onReorder={cols.onReorder}
        control={cols.control}
                selectedKey={panel !== null && panel.kind !== 'new' ? panel.channelId : null}
                onRowSelect={(row) => {
                  if (panel?.kind === 'view' && panel.channelId === row.key) return;
                  setPanel({ kind: 'view', channelId: row.key });
                }}
                empty={channels.pending ? '읽는 중…' : '채널이 없다.'}
              />
            )}
          </Card>
        </div>
      </Page>
      {panel?.kind === 'new' && (
        <ChannelEditor
          key={`new-${panel.type}`}
          initial={emptyChannelDraft(panel.type)}
          onDirty={onDirty}
          onClose={() => setPanel(null)}
          onSaved={(channel) => done(`만들었다 — ${channel.name}. 상세에서 시험 발송으로 실제로 가는지 확인한다.`, { kind: 'view', channelId: channel.id })}
        />
      )}
      {panel?.kind === 'edit' && panelChannel !== null && (
        <ChannelEditor
          key={`edit-${panelChannel.id}`}
          channel={panelChannel}
          initial={channelDraftOf(panelChannel)}
          onDirty={onDirty}
          onClose={() => setPanel({ kind: 'view', channelId: panelChannel.id })}
          onSaved={(channel) => done(`저장했다 — ${channel.name}`, { kind: 'view', channelId: channel.id })}
        />
      )}
      {(panel?.kind === 'view' || panel?.kind === 'delete') && panelChannel !== null && (
        <ChannelPanel
          key={panelChannel.id}
          channel={panelChannel}
          rules={usage.get(panelChannel.id) ?? []}
          canChange={canChange}
          confirmDelete={panel.kind === 'delete'}
          onClose={() => setPanel(null)}
          onEdit={() => setPanel({ kind: 'edit', channelId: panelChannel.id })}
          onAskDelete={(ask) => setPanel(ask ? { kind: 'delete', channelId: panelChannel.id } : { kind: 'view', channelId: panelChannel.id })}
          onTested={() => void runChannels()}
          onDeleted={() => done(`지웠다 — ${panelChannel.name}`, null)}
        />
      )}
      {panel !== null && panel.kind !== 'new' && panelChannel === null && channels.data !== null && (
        <Flyout title="채널을 찾지 못했다" label="채널 없음" onClose={() => setPanel(null)}>
          <p className="ds-text-muted">채널 {sanitizeCell(panel.channelId)}이(가) 없다 — 지워졌을 수 있다.</p>
        </Flyout>
      )}
    </ListPanelHost>
  );
}

function ChannelPanel({
  channel,
  rules,
  canChange,
  confirmDelete,
  onClose,
  onEdit,
  onAskDelete,
  onTested,
  onDeleted,
}: {
  readonly channel: NotificationChannel;
  readonly rules: readonly AlertRule[];
  readonly canChange: boolean;
  readonly confirmDelete: boolean;
  readonly onClose: () => void;
  readonly onEdit: () => void;
  readonly onAskDelete: (ask: boolean) => void;
  readonly onTested: () => void;
  readonly onDeleted: () => void;
}) {
  const [test, setTest] = useState<{ readonly kind: 'running' } | { readonly kind: 'done'; readonly result: ChannelTestResult } | { readonly kind: 'error'; readonly error: unknown } | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [deleting, setDeleting] = useState(false);
  const runTest = (): void => {
    setTest({ kind: 'running' });
    testNotificationChannel(channel.id).then(
      (result) => {
        setTest({ kind: 'done', result });
        onTested();
      },
      (cause: unknown) => setTest({ kind: 'error', error: cause }),
    );
  };
  const remove = (): void => {
    setDeleting(true);
    deleteNotificationChannel(channel.id).then(onDeleted, (cause: unknown) => {
      setDeleting(false);
      setError(cause);
    });
  };
  const inUse = error instanceof ApiError && (error.problem?.type ?? '').endsWith('channel-in-use');
  const last = test?.kind === 'done' ? test.result : (channel.last_test ?? null);
  const email = channel.email;
  const webhook = channel.webhook;
  return (
    <Flyout
      title={channel.name}
      label={`알림 채널: ${channel.name}`}
      onClose={onClose}
      subhead={
        <span className="lp-actions">
          <StatusBadge tone={channel.enabled ? 'good' : 'neutral'} label={channel.enabled ? '켜짐' : '꺼짐'} />
          <span className="ds-text-muted">
            {CHANNEL_KIND_LABEL[channel.channel_type] ?? channel.channel_type} · {channel.id}
          </span>
        </span>
      }
      footer={
        canChange ? (
          <>
            <Button variant="danger" onClick={() => onAskDelete(true)}>
              지우기…
            </Button>
            <Button variant="secondary" icon="send" disabled={test?.kind === 'running'} onClick={runTest}>
              {test?.kind === 'running' ? '보내는 중…' : '시험 발송'}
            </Button>
            <Button icon="pencil" onClick={onEdit}>
              고치기
            </Button>
          </>
        ) : undefined
      }
    >
      {error !== null && !inUse && <ProblemView error={error} />}
      {inUse && (
        <p className="acc-banner acc-banner--warn" role="alert">
          룰이 이 채널로 보내고 있어 지우지 않았다 — 조용히 빼면 모르는 사이 통지가 끊긴다. 아래 룰에서 먼저 뺀다.
        </p>
      )}
      {confirmDelete && !inUse && (
        <div className="acc-confirm" role="alert">
          <span>{rules.length > 0 ? `${rules.length}개 룰이 쓰고 있다 — 룰에서 먼저 빼야 지울 수 있다.` : '지우면 되돌릴 수 없다.'}</span>
          <span className="acc-confirm__actions">
            <Button variant="secondary" onClick={() => onAskDelete(false)}>
              취소
            </Button>
            <Button variant="danger" disabled={deleting} onClick={remove}>
              지우기
            </Button>
          </span>
        </div>
      )}
      <div className="lp-section">
        <h3 className="ds-section-title">시험 발송</h3>
        {test?.kind === 'error' ? (
          <ProblemView error={test.error} />
        ) : last === null ? (
          <p className="ds-text-muted">아직 보내 보지 않았다 — 실제로 가는지 시험 발송으로 확인한다.</p>
        ) : (
          <p className={last.result === 'delivered' ? 'als-test als-test--ok' : 'als-test als-test--bad'} role="status">
            <StatusBadge tone={testTone(last)} label={last.result === 'delivered' ? '보냄' : '실패'} />
            <span>{testText(last)}</span>
            <span className="ds-text-muted">{formatTimestamp(last.attempted_at)}</span>
          </p>
        )}
        <p className="fw-hint">저장한 설정으로 지금 한 번 보낸다(재시도 없음, 3초 상한, 채널당 5초에 한 번). 받는 쪽 응답 본문은 보이지 않는다.</p>
      </div>
      <div className="lp-section">
        <h3 className="ds-section-title">설정</h3>
        {email !== undefined && (
          <DetailList
            items={[
              { label: '메일 서버', value: `${email.smtp_host}:${email.smtp_port}${email.starttls ? ' · STARTTLS' : ' · 암호화 없음'}` },
              { label: '계정', value: email.username ?? '없음(인증 없이 릴레이)' },
              { label: '비밀번호', value: email.password_set === true ? '저장됨(다시 보이지 않는다)' : '없음' },
              { label: '보내는 주소', value: email.from_address },
              { label: '받는 사람', value: `${email.recipients.length}명 — ${email.recipients.slice(0, 5).join(', ')}${email.recipients.length > 5 ? ' …' : ''}` },
            ]}
          />
        )}
        {webhook !== undefined && (
          <DetailList
            items={[
              { label: '주소', value: <span className="als-mono">{sanitizeCell(webhook.url)}</span> },
              { label: 'HTTP', value: webhook.allow_http === true ? '허용(암호화 없이 나간다)' : 'HTTPS만' },
              { label: '서명 키', value: webhook.signing_secret_set === true ? '저장됨(다시 보이지 않는다)' : '없음' },
              { label: '추가 헤더', value: (webhook.header_names ?? []).length === 0 ? '없음' : `${(webhook.header_names ?? []).join(', ')} — 값은 다시 보이지 않는다` },
            ]}
          />
        )}
      </div>
      <div className="lp-section">
        <h3 className="ds-section-title">쓰는 룰 {rules.length > 0 ? `${rules.length}개` : ''}</h3>
        {rules.length === 0 ? (
          <p className="ds-text-muted">없음 — 어느 룰도 이 채널로 보내지 않는다.</p>
        ) : (
          <ul className="als-links">
            {rules.map((rule) => (
              <li key={rule.id}>
                <a href={`#${PATHS.alertRules}?rule=${encodeURIComponent(rule.id)}`}>{rule.title}</a>
                {!rule.enabled && <span className="ds-text-muted"> · 꺼짐</span>}
              </li>
            ))}
          </ul>
        )}
      </div>
      {!canChange && <p className="acc-readonly">읽기 관리자 — 보기만. 시험 발송·고치기·지우기는 일반 관리자 이상이다.</p>}
    </Flyout>
  );
}

function SecretField({
  label,
  value,
  stored,
  creating,
  generate,
  hint,
  onChange,
}: {
  readonly label: string;
  /** `null` = 그대로 둔다. */
  readonly value: string | null;
  readonly stored: boolean;
  readonly creating: boolean;
  readonly generate?: boolean;
  readonly hint?: string;
  readonly onChange: (value: string | null) => void;
}) {
  if (value === null) {
    return (
      <div className="fw-field">
        <span>{label}</span>
        <span className="lp-actions">
          <span className="ds-text-muted">{stored ? '저장됨 — 다시 보이지 않는다' : '없음'}</span>
          <Button variant="secondary" onClick={() => onChange('')}>
            {stored ? '바꾸기' : '넣기'}
          </Button>
        </span>
      </div>
    );
  }
  return (
    <label className="fw-field">
      <span>{label}</span>
      <span className="lp-actions">
        <input className="ds-input fw-field--grow" type="password" autoComplete="new-password" value={value} maxLength={1024} onChange={(event) => onChange(event.target.value)} />
        {generate === true && (
          <Button variant="secondary" onClick={() => onChange(randomSecret())}>
            만들기
          </Button>
        )}
        {!creating && (
          <Button variant="empty" onClick={() => onChange(null)}>
            그대로 두기
          </Button>
        )}
      </span>
      {hint !== undefined && <span className="fw-hint">{hint}</span>}
    </label>
  );
}

function ChannelEditor({
  channel,
  initial,
  onDirty,
  onClose,
  onSaved,
}: {
  readonly channel?: NotificationChannel;
  readonly initial: ChannelDraft;
  readonly onDirty: (dirty: boolean) => void;
  readonly onClose: () => void;
  readonly onSaved: (channel: NotificationChannel) => void;
}) {
  const [draft, setDraft] = useState<ChannelDraft>(initial);
  const [touched, setTouched] = useState(false);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const creating = channel === undefined;
  const dirty = JSON.stringify(draft) !== JSON.stringify(initial);
  useEffect(() => onDirty(dirty), [dirty, onDirty]);
  const errors = channelDraftErrors(draft, creating);
  const first = Object.values(errors)[0]?.[0] ?? null;
  const show = (key: string): readonly string[] | undefined => (touched ? errors[key] : undefined);
  const set = (patch: Partial<ChannelDraft>): void => {
    setDraft((current) => ({ ...current, ...patch }));
    setError(null);
  };
  const save = (): void => {
    setTouched(true);
    if (first !== null || saving) return;
    setSaving(true);
    const spec = channelSpecOf(draft);
    (channel === undefined ? createNotificationChannel(spec) : updateNotificationChannel(channel.id, spec)).then(onSaved, (cause: unknown) => {
      setSaving(false);
      setError(cause);
    });
  };
  const kindLabel = CHANNEL_KIND_LABEL[draft.kind] ?? draft.kind;
  return (
    <Flyout
      title={creating ? `새 ${kindLabel} 채널` : `고치기: ${channel.name}`}
      label={creating ? `새 ${kindLabel} 채널` : `알림 채널 고치기: ${channel.name}`}
      onClose={onClose}
      subhead={
        creating ? (
          <SegmentedControl<ChannelKind>
            ariaLabel="채널 종류"
            value={draft.kind}
            options={[
              { value: 'email', label: '메일' },
              { value: 'webhook', label: 'Webhook' },
            ]}
            onChange={(kind) => setDraft({ ...emptyChannelDraft(kind), name: draft.name })}
          />
        ) : (
          <span className="ds-text-muted">{kindLabel} · 종류는 바꿀 수 없다 · 비밀 값은 "바꾸기"를 누를 때만 보낸다</span>
        )
      }
      footer={
        <div className="fw-foot">
          <span className="fw-foot__status">{touched && first !== null && <span className="fw-bad">{first}</span>}</span>
          <Button variant="secondary" onClick={onClose}>
            취소
          </Button>
          <Button onClick={save} disabled={saving || (touched && first !== null)}>
            {saving ? '저장 중…' : creating ? '만들기' : '저장'}
          </Button>
        </div>
      }
    >
      <div className="fw-editor">
        {error !== null && <ProblemView error={error} />}
        <div className="fw-row">
          <label className="fw-field fw-field--grow">
            <span>이름</span>
            <input className="ds-input" value={draft.name} maxLength={64} placeholder={draft.kind === 'email' ? '예: 보안팀 메일' : '예: 사내 메신저'} aria-invalid={show('name') !== undefined} onChange={(event) => set({ name: event.target.value })} />
          </label>
          <label className="fw-field als-check">
            <input type="checkbox" checked={draft.enabled} onChange={(event) => set({ enabled: event.target.checked })} />
            <span>켜기</span>
          </label>
        </div>
        <FieldError messages={show('name')} />
        {draft.kind === 'email' ? (
          <>
            <div className="fw-row">
              <label className="fw-field fw-field--grow">
                <span>메일 서버(SMTP 릴레이)</span>
                <input className="ds-input" value={draft.smtpHost} maxLength={253} placeholder="예: 10.0.1.25 또는 smtp.example.com" aria-invalid={show('smtp_host') !== undefined} onChange={(event) => set({ smtpHost: event.target.value })} />
              </label>
              <label className="fw-field fw-field--port">
                <span>포트</span>
                <input className="ds-input" inputMode="numeric" value={draft.smtpPort} maxLength={5} aria-invalid={show('smtp_port') !== undefined} onChange={(event) => set({ smtpPort: event.target.value.replace(/[^0-9]/g, '') })} />
              </label>
              <label className="fw-field als-check">
                <input type="checkbox" checked={draft.starttls} onChange={(event) => set({ starttls: event.target.checked })} />
                <span>STARTTLS</span>
              </label>
            </div>
            <FieldError messages={[...(show('smtp_host') ?? []), ...(show('smtp_port') ?? [])]} />
            {!draft.starttls && <p className="fw-hint">STARTTLS를 끄면 계정·알람 내용이 암호화 없이 나간다 — 사내망 릴레이일 때만.</p>}
            <div className="fw-row">
              <label className="fw-field fw-field--grow">
                <span>계정(선택)</span>
                <input className="ds-input" value={draft.username} maxLength={256} autoComplete="off" onChange={(event) => set({ username: event.target.value })} />
              </label>
            </div>
            <SecretField label="비밀번호(선택)" value={draft.password} stored={channel?.email?.password_set === true} creating={creating} hint={creating ? undefined : '빈 칸으로 저장하면 비밀번호를 지운다.'} onChange={(password) => set({ password })} />
            <FieldError messages={show('password')} />
            <label className="fw-field">
              <span>보내는 주소</span>
              <input className="ds-input" value={draft.fromAddress} maxLength={254} placeholder="예: alerts@example.com" aria-invalid={show('from_address') !== undefined} onChange={(event) => set({ fromAddress: event.target.value })} />
            </label>
            <FieldError messages={show('from_address')} />
            <label className="fw-field">
              <span>받는 사람(줄 또는 쉼표로 나눈다, 50명까지)</span>
              <textarea className="ds-input als-dsl" rows={3} value={draft.recipients} placeholder="soc@example.com" aria-invalid={show('recipients') !== undefined} onChange={(event) => set({ recipients: event.target.value })} />
            </label>
            <FieldError messages={show('recipients')} />
          </>
        ) : (
          <>
            <label className="fw-field">
              <span>주소</span>
              <input className="ds-input als-mono" value={draft.url} maxLength={2048} placeholder="https://chat.example.com/hooks/…" aria-invalid={show('url') !== undefined} onChange={(event) => set({ url: event.target.value })} />
            </label>
            <FieldError messages={show('url')} />
            <label className="fw-field als-check">
              <input type="checkbox" checked={draft.allowHttp} onChange={(event) => set({ allowHttp: event.target.checked })} />
              <span>HTTP 허용(암호화 없이 보낸다 — 권하지 않는다)</span>
            </label>
            <p className="fw-hint">사내망 주소(10.x 등)는 된다. 루프백·링크 로컬 주소는 거절하고, 리다이렉트는 따라가지 않는다. 시간 상한 3초.</p>
            <SecretField label="서명 키(HMAC-SHA256)" value={draft.secret} stored={channel?.webhook?.signing_secret_set === true} creating={creating} generate hint="받는 쪽이 이 키로 본문 서명을 확인한다 — 32자 이상. 저장하면 다시 보이지 않으니 받는 쪽에 먼저 넣어 둔다." onChange={(secret) => set({ secret })} />
            <FieldError messages={show('secret')} />
            <HeadersField headers={draft.headers} stored={channel?.webhook?.header_names ?? []} creating={creating} onChange={(headers) => set({ headers })} />
            <FieldError messages={show('headers')} />
          </>
        )}
      </div>
    </Flyout>
  );
}

function HeadersField({
  headers,
  stored,
  creating,
  onChange,
}: {
  readonly headers: ChannelDraft['headers'];
  readonly stored: readonly string[];
  readonly creating: boolean;
  readonly onChange: (headers: ChannelDraft['headers']) => void;
}) {
  if (headers === null) {
    return (
      <div className="fw-field">
        <span>추가 헤더</span>
        <span className="lp-actions">
          <span className="ds-text-muted">{stored.length === 0 ? '없음' : `${stored.join(', ')} — 값은 다시 보이지 않는다`}</span>
          <Button variant="secondary" onClick={() => onChange(stored.map((name) => ({ name, value: '' })))}>
            바꾸기
          </Button>
        </span>
      </div>
    );
  }
  const update = (at: number, patch: Partial<{ name: string; value: string }>): void => onChange(headers.map((header, index) => (index === at ? { ...header, ...patch } : header)));
  return (
    <div className="fw-field">
      <span>추가 헤더{creating ? '(선택)' : ' — 저장하면 아래 목록으로 모두 바꾼다'}</span>
      {headers.map((header, at) => (
        <div key={at} className="lp-actions als-header-row">
          <input className="ds-input" aria-label={`헤더 ${at + 1} 이름`} placeholder="Authorization" value={header.name} maxLength={64} onChange={(event) => update(at, { name: event.target.value })} />
          <input className="ds-input fw-field--grow" type="password" autoComplete="new-password" aria-label={`헤더 ${at + 1} 값`} value={header.value} maxLength={1024} onChange={(event) => update(at, { value: event.target.value })} />
          <Button variant="empty" icon="x" ariaLabel={`헤더 ${at + 1} 빼기`} onClick={() => onChange(headers.filter((_, index) => index !== at))}>
            {''}
          </Button>
        </div>
      ))}
      <span className="lp-actions">
        <Button variant="secondary" icon="plus" disabled={headers.length >= 16} onClick={() => onChange([...headers, { name: '', value: '' }])}>
          헤더
        </Button>
        {!creating && (
          <Button variant="empty" onClick={() => onChange(null)}>
            그대로 두기
          </Button>
        )}
      </span>
      <span className="fw-hint">토큰을 넣는 경우가 많아 값은 저장 뒤 다시 보이지 않는다. Content-Type·Host·X-Webhook-*는 둘 수 없다.</span>
    </div>
  );
}
