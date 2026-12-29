/**
 * System › 유지보수(`/system/alerting/maintenance`, J41, alerting.yaml S28, AL-R4·AL-D3·AL-D27). 목록 + 오른쪽 상세.
 *
 * - 유지보수 창 안의 알람은 만들어지지만 "유지보수 중"으로 표시되고 통지하지 않는다(AL-D3). 단발 창만(반복은 MVP 밖 — AL-D27).
 * - 기본은 끝나지 않은 창만 보인다. "지난 창도"를 켜면 끝난 창까지(시작 늦은 순).
 * - 대상: 전체 · 장비(장비 대장에서 고른다) · 사이트 · 리스너 · 프로세스. 시각은 브라우저 시간대로 고르고 UTC로 보낸다.
 * - 주소: `?window=<id>` 그 창의 옆 패널, `?new=1` 새 창. 읽기 관리자는 보기만(AC-R12). 사유는 적대적 입력 — 글자로만 그린다.
 */
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  createMaintenanceWindow,
  deleteMaintenanceWindow,
  formatTimestamp,
  listDevices,
  listMaintenanceWindows,
  updateMaintenanceWindow,
  type Device,
  type MaintenanceWindow,
} from '@web/api-client';
import { PATHS } from '@web/shell';
import { Button, Card, DataTable, EmptyState, Flyout, Page, ProblemView, SegmentedControl, StatusBadge, sanitizeCell, useTableColumns, type TableColumn, type TableRow } from '@web/design-system';
import { useRequest } from '../hooks/useRequest.ts';
import { useAuth } from '../access/AuthGate.tsx';
import { has } from '../access/model.ts';
import { DetailList, FieldError, ListPanelHost, confirmDiscard } from '../pages/ListPanel.tsx';
import {
  SCOPE_LABEL,
  WINDOW_SCOPES,
  WINDOW_STATE_LABEL,
  WINDOW_STATE_TONE,
  emptyWindowDraft,
  parseLocalInput,
  spanText,
  windowDraftErrors,
  windowDraftOf,
  windowSpecOf,
  type WindowDraft,
  type WindowScope,
} from './model.ts';
import './alerting.css';

type PanelState =
  | { readonly kind: 'view'; readonly windowId: number }
  | { readonly kind: 'new' }
  | { readonly kind: 'edit'; readonly windowId: number }
  | { readonly kind: 'delete'; readonly windowId: number };

export function windowPanelFromHash(hash: string): PanelState | null {
  const at = hash.indexOf('?');
  const params = new URLSearchParams(at < 0 ? '' : hash.slice(at + 1));
  if (params.get('new') === '1') return { kind: 'new' };
  const match = /^([1-9][0-9]{0,15})$/.exec(params.get('window') ?? '');
  return match === null ? null : { kind: 'view', windowId: Number(match[1]) };
}

function writeHash(panel: PanelState | null): void {
  const query = panel === null ? '' : panel.kind === 'new' ? '?new=1' : `?window=${panel.windowId}`;
  const next = `#${PATHS.alertMaintenance}${query}`;
  if (globalThis.location !== undefined && globalThis.location.hash !== next) globalThis.history?.replaceState(null, '', next);
}

/** 대상 한 줄. 장비는 대장의 이름으로. */
export function targetText(window: Pick<MaintenanceWindow, 'scope_type' | 'scope_id'>, devices: ReadonlyMap<string, string>): string {
  if (window.scope_type === null || window.scope_type === undefined) return '전체(모든 알람)';
  const id = window.scope_id ?? '';
  const name = window.scope_type === 'device' ? devices.get(id) : undefined;
  return `${SCOPE_LABEL[window.scope_type]} ${name === undefined ? id : `${name} (#${id})`}`;
}

const COLUMNS: readonly TableColumn[] = [
  {
    key: 'state',
    label: '상태',
    render: (value, row) => <StatusBadge tone={WINDOW_STATE_TONE[row.values.state_code as MaintenanceWindow['state']]} label={String(value)} />,
  },
  { key: 'target', label: '대상' },
  { key: 'starts', label: '시작' },
  { key: 'ends', label: '끝' },
  { key: 'span', label: '길이' },
  { key: 'reason', label: '사유' },
  { key: 'by', label: '만든 사람' },
];

export function MaintenancePage() {
  const auth = useAuth();
  const canChange = auth === null || has(auth.session, 'change');
  const [panel, setPanelState] = useState<PanelState | null>(() => {
    const initial = windowPanelFromHash(globalThis.location?.hash ?? '');
    return initial?.kind === 'new' && !canChange ? null : initial;
  });
  const [includeEnded, setIncludeEnded] = useState(false);
  const [saved, setSaved] = useState<string | null>(null);
  const dirty = useRef(false);
  const cols = useTableColumns('maintenance-windows', COLUMNS);
  const windows = useRequest(useCallback((signal: AbortSignal, ended: boolean) => listMaintenanceWindows(ended, { signal }), []));
  const devices = useRequest(useCallback((signal: AbortSignal) => listDevices({ limit: 1000 }, { signal }), []));
  const { run: runWindows } = windows;
  useEffect(() => {
    void runWindows(includeEnded);
  }, [runWindows, includeEnded]);
  useEffect(() => {
    void devices.run();
    // 장비 목록은 화면을 열 때 한 번이면 된다.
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
      const next = windowPanelFromHash(globalThis.location?.hash ?? '');
      if (next !== null && (next.kind !== 'new' || canChange)) setPanel(next);
    };
    globalThis.addEventListener?.('hashchange', onHash);
    return () => globalThis.removeEventListener?.('hashchange', onHash);
  }, [setPanel, canChange]);

  const deviceList = useMemo(() => (devices.data?.devices ?? []).filter((device) => device.deleted_at === null), [devices.data]);
  const deviceNames = useMemo(() => new Map(deviceList.map((device) => [String(device.id), device.name])), [deviceList]);
  const list = windows.data?.windows ?? [];
  const panelWindow = panel === null || panel.kind === 'new' ? null : (list.find((window) => window.id === panel.windowId) ?? null);
  const active = list.filter((window) => window.state === 'active').length;

  const rows: readonly TableRow[] = list.map((window) => ({
    key: String(window.id),
    values: {
      state: WINDOW_STATE_LABEL[window.state],
      state_code: window.state,
      target: targetText(window, deviceNames),
      starts: formatTimestamp(window.starts_at),
      ends: formatTimestamp(window.ends_at),
      span: spanText(Date.parse(window.starts_at), Date.parse(window.ends_at)),
      reason: window.reason ?? null,
      by: window.created_by.display_name ?? window.created_by.id ?? null,
    },
  }));

  const done = (message: string, next: PanelState | null): void => {
    dirty.current = false;
    setSaved(message);
    setPanelState(next);
    writeHash(next);
    void runWindows(includeEnded);
  };

  return (
    <ListPanelHost open={panel !== null}>
      <Page status={windows.error === null ? undefined : <ProblemView error={windows.error} />}>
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
            title="유지보수 창"
            meta={windows.data === null ? undefined : `${list.length}개${active > 0 ? ` · 진행 중 ${active}` : ''}`}
            hint="정해 둔 시간 동안 그 대상의 알람은 만들어지지만 '유지보수 중'으로 표시되고 메일·Webhook으로 알리지 않는다. 반복 창은 아직 없다 — 한 번씩 만든다."
            actions={
              <span className="lp-actions">
                <SegmentedControl<'open' | 'all'>
                  ariaLabel="보일 창"
                  value={includeEnded ? 'all' : 'open'}
                  options={[
                    { value: 'open', label: '예정·진행' },
                    { value: 'all', label: '지난 창도' },
                  ]}
                  onChange={(value) => setIncludeEnded(value === 'all')}
                />
                {cols.settings}
                {canChange ? (
                  <Button icon="plus" onClick={() => setPanel({ kind: 'new' })}>
                    새 창
                  </Button>
                ) : (
                  <span className="acc-readonly">읽기 관리자 — 보기만</span>
                )}
              </span>
            }
          >
            {windows.data !== null && list.length === 0 ? (
              <EmptyState title={includeEnded ? '유지보수 창이 없다' : '예정·진행 중인 창이 없다'} detail="장비 교체·점검 전에 창을 만들어 두면 그동안 알림이 가지 않는다." icon="wrench" />
            ) : (
              <DataTable
                label="유지보수 창"
                columns={cols.columns}
                rows={rows}
                sort={cols.sort}
                onSortChange={cols.onSortChange}
                onReorder={cols.onReorder}
        control={cols.control}
                selectedKey={panel !== null && panel.kind !== 'new' ? String(panel.windowId) : null}
                onRowSelect={(row) => {
                  if (panel?.kind === 'view' && String(panel.windowId) === row.key) return;
                  setPanel({ kind: 'view', windowId: Number(row.key) });
                }}
                empty={windows.pending ? '읽는 중…' : '창이 없다.'}
              />
            )}
          </Card>
        </div>
      </Page>
      {panel?.kind === 'new' && (
        <WindowEditor initial={emptyWindowDraft(Date.now())} devices={deviceList} onDirty={onDirty} onClose={() => setPanel(null)} onSaved={(window) => done(`만들었다 — ${targetText(window, deviceNames)} · ${formatTimestamp(window.starts_at)}부터 ${spanText(Date.parse(window.starts_at), Date.parse(window.ends_at))}`, { kind: 'view', windowId: window.id })} />
      )}
      {panel?.kind === 'edit' && panelWindow !== null && (
        <WindowEditor
          window={panelWindow}
          initial={windowDraftOf(panelWindow)}
          devices={deviceList}
          onDirty={onDirty}
          onClose={() => setPanel({ kind: 'view', windowId: panelWindow.id })}
          onSaved={(window) => done('저장했다 — 이미 만들어진 알람의 "유지보수 중" 표시는 바뀌지 않는다.', { kind: 'view', windowId: window.id })}
        />
      )}
      {(panel?.kind === 'view' || panel?.kind === 'delete') && panelWindow !== null && (
        <WindowPanel
          key={panelWindow.id}
          window={panelWindow}
          target={targetText(panelWindow, deviceNames)}
          canChange={canChange}
          confirmDelete={panel.kind === 'delete'}
          onClose={() => setPanel(null)}
          onEdit={() => setPanel({ kind: 'edit', windowId: panelWindow.id })}
          onAskDelete={(ask) => setPanel(ask ? { kind: 'delete', windowId: panelWindow.id } : { kind: 'view', windowId: panelWindow.id })}
          onDeleted={() => done(panelWindow.state === 'active' ? '지웠다 — 진행 중이던 창이 지금 끝났다. 이제부터 알림이 간다.' : '지웠다.', null)}
        />
      )}
      {panel !== null && panel.kind !== 'new' && panelWindow === null && windows.data !== null && (
        <Flyout title="창을 찾지 못했다" label="유지보수 창 없음" onClose={() => setPanel(null)}>
          <p className="ds-text-muted">유지보수 창 {panel.windowId}이(가) 없다 — 끝난 창이면 "지난 창도"를 켠다.</p>
        </Flyout>
      )}
    </ListPanelHost>
  );
}

function WindowPanel({
  window,
  target,
  canChange,
  confirmDelete,
  onClose,
  onEdit,
  onAskDelete,
  onDeleted,
}: {
  readonly window: MaintenanceWindow;
  readonly target: string;
  readonly canChange: boolean;
  readonly confirmDelete: boolean;
  readonly onClose: () => void;
  readonly onEdit: () => void;
  readonly onAskDelete: (ask: boolean) => void;
  readonly onDeleted: () => void;
}) {
  const [deleting, setDeleting] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const remove = (): void => {
    setDeleting(true);
    deleteMaintenanceWindow(window.id).then(onDeleted, (cause: unknown) => {
      setDeleting(false);
      setError(cause);
    });
  };
  return (
    <Flyout
      title={window.reason ?? `유지보수 창 #${window.id}`}
      label={`유지보수 창 ${window.id}`}
      onClose={onClose}
      subhead={
        <span className="lp-actions">
          <StatusBadge tone={WINDOW_STATE_TONE[window.state]} label={WINDOW_STATE_LABEL[window.state]} />
          <span className="ds-text-muted">#{window.id} · {target}</span>
        </span>
      }
      footer={
        canChange ? (
          <>
            <Button variant="danger" onClick={() => onAskDelete(true)}>
              {window.state === 'active' ? '지금 끝내기…' : '지우기…'}
            </Button>
            <Button icon="pencil" onClick={onEdit}>
              고치기
            </Button>
          </>
        ) : undefined
      }
    >
      {error !== null && <ProblemView error={error} />}
      {confirmDelete && (
        <div className="acc-confirm" role="alert">
          <span>{window.state === 'active' ? '진행 중인 창을 지우면 지금 끝난다 — 바로 알림이 가기 시작한다.' : '지우면 되돌릴 수 없다.'}</span>
          <span className="acc-confirm__actions">
            <Button variant="secondary" onClick={() => onAskDelete(false)}>
              취소
            </Button>
            <Button variant="danger" disabled={deleting} onClick={remove}>
              {window.state === 'active' ? '끝내기' : '지우기'}
            </Button>
          </span>
        </div>
      )}
      {window.state === 'active' && (
        <p className="acc-banner acc-banner--warn" role="status">
          진행 중 — {target}의 알람은 "유지보수 중"으로 쌓이고 메일·Webhook으로 알리지 않는다.
        </p>
      )}
      <div className="lp-section">
        <DetailList
          items={[
            { label: '대상', value: target },
            { label: '시작', value: formatTimestamp(window.starts_at) },
            { label: '끝', value: `${formatTimestamp(window.ends_at)} (이 시각은 들지 않는다)` },
            { label: '길이', value: spanText(Date.parse(window.starts_at), Date.parse(window.ends_at)) },
            { label: '사유', value: window.reason == null ? null : sanitizeCell(window.reason) },
            { label: '만든 때', value: `${formatTimestamp(window.created_at)} · ${window.created_by.display_name ?? window.created_by.id ?? 'system'}` },
            { label: '고친 때', value: window.updated_at == null ? null : formatTimestamp(window.updated_at) },
          ]}
        />
      </div>
      <p className="lp-actions">
        <a href={`#${PATHS.monitorAlerts}`}>알람 보기 — Monitor › 알람</a>
      </p>
      {!canChange && <p className="acc-readonly">읽기 관리자 — 보기만. 만들기·고치기·지우기는 일반 관리자 이상이다.</p>}
    </Flyout>
  );
}

function WindowEditor({
  window,
  initial,
  devices,
  onDirty,
  onClose,
  onSaved,
}: {
  readonly window?: MaintenanceWindow;
  readonly initial: WindowDraft;
  readonly devices: readonly Device[];
  readonly onDirty: (dirty: boolean) => void;
  readonly onClose: () => void;
  readonly onSaved: (window: MaintenanceWindow) => void;
}) {
  const [draft, setDraft] = useState<WindowDraft>(initial);
  const [touched, setTouched] = useState(false);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const dirty = JSON.stringify(draft) !== JSON.stringify(initial);
  useEffect(() => onDirty(dirty), [dirty, onDirty]);
  const errors = windowDraftErrors(draft);
  const first = Object.values(errors)[0]?.[0] ?? null;
  const show = (key: string): readonly string[] | undefined => (touched ? errors[key] : undefined);
  const set = (patch: Partial<WindowDraft>): void => {
    setDraft((current) => ({ ...current, ...patch }));
    setError(null);
  };
  const start = parseLocalInput(draft.startsAt);
  const end = parseLocalInput(draft.endsAt);
  const save = (): void => {
    setTouched(true);
    if (first !== null || saving) return;
    setSaving(true);
    const spec = windowSpecOf(draft);
    (window === undefined ? createMaintenanceWindow(spec) : updateMaintenanceWindow(window.id, spec)).then(onSaved, (cause: unknown) => {
      setSaving(false);
      setError(cause);
    });
  };
  return (
    <Flyout
      title={window === undefined ? '새 유지보수 창' : `고치기: 유지보수 창 #${window.id}`}
      label={window === undefined ? '새 유지보수 창' : '유지보수 창 고치기'}
      onClose={onClose}
      subhead={<span className="ds-text-muted">그 시간 동안 대상의 알람은 만들되 알리지 않는다. 시각은 이 브라우저 시간대다.</span>}
      footer={
        <div className="fw-foot">
          <span className="fw-foot__status">{touched && first !== null && <span className="fw-bad">{first}</span>}</span>
          <Button variant="secondary" onClick={onClose}>
            취소
          </Button>
          <Button onClick={save} disabled={saving || (touched && first !== null)}>
            {saving ? '저장 중…' : window === undefined ? '만들기' : '저장'}
          </Button>
        </div>
      }
    >
      <div className="fw-editor">
        {error !== null && <ProblemView error={error} />}
        <div className="fw-field">
          <span>대상</span>
          <SegmentedControl<WindowScope> ariaLabel="대상 종류" value={draft.scope} options={WINDOW_SCOPES} onChange={(scope) => set({ scope, scopeId: '' })} />
        </div>
        {draft.scope === 'device' ? (
          <label className="fw-field">
            <span>장비</span>
            <select className="ds-input" value={draft.scopeId} aria-invalid={show('scope_id') !== undefined} onChange={(event) => set({ scopeId: event.target.value })}>
              <option value="">장비를 고른다</option>
              {devices.map((device) => (
                <option key={device.id} value={String(device.id)}>
                  {device.name} (#{device.id})
                </option>
              ))}
              {draft.scopeId !== '' && !devices.some((device) => String(device.id) === draft.scopeId) && <option value={draft.scopeId}>#{draft.scopeId}</option>}
            </select>
          </label>
        ) : draft.scope !== 'tenant' ? (
          <label className="fw-field">
            <span>{SCOPE_LABEL[draft.scope]} 값</span>
            <input className="ds-input" value={draft.scopeId} maxLength={128} placeholder={draft.scope === 'site' ? '사이트 번호' : draft.scope === 'listener' ? '예: udp-514' : '예: ingest'} aria-invalid={show('scope_id') !== undefined} onChange={(event) => set({ scopeId: event.target.value })} />
          </label>
        ) : (
          <p className="fw-hint">전체 — 모든 알람의 통지를 멈춘다. 장비 하나만이면 "장비"를 고른다.</p>
        )}
        <FieldError messages={show('scope_id')} />
        <div className="fw-row">
          <label className="fw-field">
            <span>시작</span>
            <input className="ds-input" type="datetime-local" value={draft.startsAt} aria-invalid={show('starts_at') !== undefined} onChange={(event) => set({ startsAt: event.target.value })} />
          </label>
          <label className="fw-field">
            <span>끝</span>
            <input className="ds-input" type="datetime-local" value={draft.endsAt} aria-invalid={show('ends_at') !== undefined} onChange={(event) => set({ endsAt: event.target.value })} />
          </label>
          {start !== null && end !== null && end > start && <span className="fw-hint als-span">{spanText(start, end)}</span>}
        </div>
        <FieldError messages={[...(show('starts_at') ?? []), ...(show('ends_at') ?? [])]} />
        <label className="fw-field">
          <span>사유(선택)</span>
          <input className="ds-input" value={draft.reason} maxLength={512} placeholder="예: 방화벽 교체" onChange={(event) => set({ reason: event.target.value })} />
        </label>
        <FieldError messages={show('reason')} />
      </div>
    </Flyout>
  );
}
