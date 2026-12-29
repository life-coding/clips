/**
 * System › 사용자 (`/system/access/users`, J34, access-forwarding.md ③ AF-D1·D8). 최상위 관리자만 메뉴에 있다.
 *
 * 목록 + 오른쪽 상세(J36 틀 — ListPanel.tsx). 행을 한 번 누르면 옆 패널에 계정 상세가 열리고, 그 안에서 이름·메일 고치기, 종류 바꾸기(세션이
 * 끊긴다는 확인 줄), 잠금 해제, 세션 모두 끊기, 임시 비밀번호 재발급(한 번 보임), 벽걸이 세션 발급(읽기 관리자만), 비활성화(삭제)를 한다.
 * "＋ 계정 추가"도 같은 패널이다. 최상위 관리자 행은 종류·비활성화 대신 "하나뿐 — root 복구로 되찾는다"(AC-R10).
 *
 * 임시 비밀번호·벽걸이 코드는 응답에서 받은 그 패널 단의 상태에만 있고, 단을 떠나면 버린다(AC-R7 — 다시 볼 수 없다).
 */
import { useCallback, useEffect, useId, useMemo, useState } from 'react';
import {
  createUser,
  formatNumber,
  formatTimestamp,
  getUser,
  issueKioskSession,
  listUsers,
  resetUserPassword,
  revokeUserSessions,
  unlockUser,
  updateUser,
  type ManagedAccountKind,
  type User,
  type UserDetail,
} from '@web/api-client';
import { Button, Card, DataTable, Flyout, ListToolbar, Page, ProblemView, StatTile, StatusBadge, matchesFilter, useTableColumns, type StatusTone, type TableColumn, type TableRow } from '@web/design-system';
import { useRequest } from '../hooks/useRequest.ts';
import { DetailList, ListPanelHost, PanelCrumbs, confirmDiscard } from '../pages/ListPanel.tsx';
import { useAuth } from './AuthGate.tsx';
import { Denied, isForbidden } from './Denied.tsx';
import { KIND_CAN, KIND_LABELS, has, loginIdProblem } from './model.ts';

type PanelState =
  | { readonly kind: 'view'; readonly userId: string }
  | { readonly kind: 'new' }
  | { readonly kind: 'secret'; readonly userId: string; readonly what: 'created' | 'reset' | 'kiosk'; readonly value: string; readonly expiresAt?: string };

type UserState = 'active' | 'locked' | 'pending' | 'disabled';

const STATE_LABELS: Readonly<Record<UserState, string>> = { active: '활성', locked: '잠김', pending: '비밀번호 변경 대기', disabled: '비활성' };
const STATE_TONES: Readonly<Record<UserState, StatusTone>> = { active: 'good', locked: 'critical', pending: 'warning', disabled: 'neutral' };

export function userState(user: User, nowMs: number = Date.now()): UserState {
  if (user.state === 'disabled') return 'disabled';
  if (user.locked && (user.locked_until == null || Date.parse(user.locked_until) > nowMs)) return 'locked';
  if (user.must_change_password) return 'pending';
  return 'active';
}

function lockText(user: User, nowMs: number = Date.now()): string {
  if (user.locked_until == null) return '잠김 · 최상위 관리자가 풀어야 한다';
  const minutes = Math.max(1, Math.ceil((Date.parse(user.locked_until) - nowMs) / 60_000));
  return `잠김 · ${minutes}분 뒤 자동 해제`;
}

const COLUMNS: readonly TableColumn[] = [
  { key: 'state', label: '상태', render: (value, row) => <StatusBadge tone={STATE_TONES[row.values.state_code as UserState]} label={String(value)} /> },
  { key: 'login_id', label: '로그인 ID' },
  { key: 'name', label: '이름' },
  { key: 'kind', label: '종류' },
  { key: 'last', label: '마지막 로그인' },
  { key: 'ip', label: '출발지' },
  { key: 'email', label: '메일' },
];

export function UsersPage() {
  const auth = useAuth();
  const [includeDisabled, setIncludeDisabled] = useState(false);
  const [panel, setPanel] = useState<PanelState | null>(null);
  const [filter, setFilter] = useState('');
  const [dirty, setDirty] = useState(false);
  const cols = useTableColumns('access-users', COLUMNS);
  const users = useRequest(useCallback((signal: AbortSignal, all: boolean) => listUsers({ includeDisabled: all, limit: 500 }, { signal }), []));
  const { run } = users;
  const allowed = auth === null || has(auth.session, 'account');

  useEffect(() => {
    if (allowed) void run(includeDisabled);
  }, [run, includeDisabled, allowed]);

  const change = useCallback(
    (next: PanelState | null) => {
      if (!confirmDiscard(dirty)) return;
      setDirty(false);
      setPanel(next);
    },
    [dirty],
  );

  if (!allowed || isForbidden(users.error)) {
    return <Denied what="계정 관리" need="최상위 관리자" kind={auth?.session.user.kind ?? null} />;
  }

  const list = users.data?.users ?? [];
  const now = Date.now();
  const byId = new Map(list.map((user) => [user.id, user]));
  const rows: readonly TableRow[] = list.map((user) => {
    const state = userState(user, now);
    return {
      key: user.id,
      values: {
        state: state === 'locked' ? lockText(user, now) : STATE_LABELS[state],
        state_code: state,
        login_id: user.login_id,
        name: user.display_name,
        kind: KIND_LABELS[user.kind],
        last: user.last_login_at == null ? '없음' : formatTimestamp(user.last_login_at),
        ip: user.last_login_ip ?? null,
        email: user.email ?? null,
      },
    };
  });
  const shown = rows.filter((row) => matchesFilter([row.values.login_id as string, row.values.name as string, row.values.email as string | null ?? ''], filter));
  const active = list.filter((user) => user.state === 'active');
  const locked = list.filter((user) => userState(user, now) === 'locked').length;
  const pending = list.filter((user) => userState(user, now) === 'pending').length;
  const panelUserId = panel === null || panel.kind === 'new' ? null : panel.userId;
  const onlyMe = users.data !== null && active.length === 1 && active[0]?.kind === 'superadmin';

  return (
    <ListPanelHost open={panel !== null}>
      <Page status={users.error === null ? undefined : <ProblemView error={users.error} />}>
        {onlyMe && (
          <p className="acc-banner acc-banner--good" role="status">
            1회용 비밀번호 파일은 지워졌다. 다음: 관리자 계정을 추가한다.
            <Button icon="plus" onClick={() => change({ kind: 'new' })}>
              계정 추가
            </Button>
          </p>
        )}
        <section className="ds-grid ds-grid--tiles-4" aria-label="계정 요약">
          <StatTile label="활성 계정" value={users.data === null ? null : formatNumber(active.length)} />
          <StatTile label="잠김" value={users.data === null ? null : formatNumber(locked)} tone={locked > 0 ? 'warning' : 'neutral'} toneLabel={locked > 0 ? '확인' : undefined} />
          <StatTile label="비밀번호 변경 대기" value={users.data === null ? null : formatNumber(pending)} />
          <StatTile label="최상위 관리자" value={users.data === null ? null : '1'} hint="하나뿐 — 잃으면 root 복구 명령" />
        </section>
        <div className="ds-g12">
          <Card
            span={12}
            title="관리자 계정"
            meta={filter === '' ? `${formatNumber(rows.length)}개` : `${formatNumber(rows.length)}개 중 ${formatNumber(shown.length)}개`}
            hint="종류를 바꾸거나 비활성화하면 그 계정의 세션이 바로 끊긴다. 삭제는 비활성화다 — 기록이 남고 로그인 ID는 다시 쓰지 않는다(AC-R9)."
            actions={
              <ListToolbar
                search={{ value: filter, onChange: setFilter, fields: '로그인 ID · 이름 · 메일', total: rows.length, shown: shown.length }}
                actions={
                  <>
                    <label className="devices-toggle">
                      <input type="checkbox" checked={includeDisabled} onChange={(event) => setIncludeDisabled(event.target.checked)} />
                      비활성 계정 포함
                    </label>
                    {cols.settings}
                  </>
                }
                primary={
                  <Button icon="plus" onClick={() => change({ kind: 'new' })}>
                    계정 추가
                  </Button>
                }
              />
            }
          >
            <DataTable
              label="관리자 계정"
              columns={cols.columns}
              rows={shown}
              sort={cols.sort}
              onSortChange={cols.onSortChange}
              onReorder={cols.onReorder}
        control={cols.control}
              selectedKey={panelUserId}
              onRowSelect={(row) => {
                if (panelUserId === row.key && panel?.kind === 'view') return;
                change({ kind: 'view', userId: row.key });
              }}
              empty={users.pending ? '읽는 중…' : '계정이 없다.'}
            />
          </Card>
        </div>
      </Page>
      {panel !== null && panel.kind === 'new' && (
        <NewUserPanel
          taken={new Set(list.map((user) => user.login_id))}
          onDirty={setDirty}
          onClose={() => change(null)}
          onCreated={(user, value) => {
            setDirty(false);
            void run(includeDisabled);
            setPanel({ kind: 'secret', userId: user.id, what: 'created', value });
          }}
        />
      )}
      {panel !== null && panel.kind === 'secret' && (
        <SecretPanel panel={panel} user={byId.get(panel.userId) ?? null} onBack={() => setPanel({ kind: 'view', userId: panel.userId })} onClose={() => setPanel(null)} />
      )}
      {panel !== null && panel.kind === 'view' && (
        <UserPanel
          key={panel.userId}
          userId={panel.userId}
          meId={auth?.session.user.id ?? null}
          onDirty={setDirty}
          onClose={() => change(null)}
          onChanged={() => void run(includeDisabled)}
          onSecret={(what, value, expiresAt) => {
            setDirty(false);
            setPanel({ kind: 'secret', userId: panel.userId, what, value, ...(expiresAt === undefined ? {} : { expiresAt }) });
          }}
        />
      )}
    </ListPanelHost>
  );
}

// ---------------------------------------------------------------- 계정 추가

function KindPicker({ value, onChange }: { readonly value: ManagedAccountKind; readonly onChange: (kind: ManagedAccountKind) => void }) {
  return (
    <div className="acc-kinds" role="group" aria-label="계정 종류">
      {(['admin', 'readonly'] as const).map((kind) => (
        <button key={kind} type="button" className="acc-kind" aria-pressed={value === kind} onClick={() => onChange(kind)}>
          {KIND_LABELS[kind]}
          <small>{KIND_CAN[kind]}</small>
        </button>
      ))}
    </div>
  );
}

function NewUserPanel({
  taken,
  onDirty,
  onClose,
  onCreated,
}: {
  readonly taken: ReadonlySet<string>;
  readonly onDirty: (dirty: boolean) => void;
  readonly onClose: () => void;
  readonly onCreated: (user: User, value: string) => void;
}) {
  const [loginId, setLoginId] = useState('');
  const [name, setName] = useState('');
  const [email, setEmail] = useState('');
  const [kind, setKind] = useState<ManagedAccountKind>('admin');
  const formId = useId();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const idProblem = loginId.length === 0 ? null : loginIdProblem(loginId, taken);
  const ready = loginId.length > 0 && idProblem === null && name.trim().length > 0 && !busy;

  useEffect(() => onDirty(loginId.length > 0 || name.length > 0 || email.length > 0), [loginId, name, email, onDirty]);

  const submit = (): void => {
    if (!ready) return;
    setBusy(true);
    setError(null);
    createUser({ login_id: loginId.trim(), display_name: name.trim(), email: email.trim().length === 0 ? null : email.trim(), kind }).then(
      (created) => onCreated(created.user, created.temporary_password),
      (cause: unknown) => {
        setBusy(false);
        setError(cause);
      },
    );
  };

  return (
    <Flyout
      title="계정 추가"
      label="계정 추가"
      onClose={onClose}
      footer={
        <>
          <Button variant="secondary" onClick={onClose}>
            취소
          </Button>
          <Button icon="plus" disabled={!ready} onClick={submit}>
            {busy ? '추가하는 중…' : '추가하고 임시 비밀번호 받기'}
          </Button>
        </>
      }
    >
      <form
        className="acc-form"
        onSubmit={(event) => {
          event.preventDefault();
          submit();
        }}
      >
        <div>
          <label htmlFor={`${formId}-login`}>로그인 ID</label>
          <input id={`${formId}-login`} className="ds-input" value={loginId} maxLength={64} autoComplete="off" onChange={(event) => setLoginId(event.target.value)} aria-invalid={idProblem !== null} />
          {idProblem !== null ? (
            <p className="acc-field-msg acc-field-msg--bad">{idProblem}</p>
          ) : loginId.length > 0 ? (
            <p className="acc-field-msg acc-field-msg--ok">쓸 수 있다 · 저장은 소문자로</p>
          ) : (
            <p className="acc-field-msg ds-text-muted">3~64자 영문·숫자·. _ - · 비활성 계정의 ID도 다시 쓰지 않는다</p>
          )}
        </div>
        <div>
          <label htmlFor={`${formId}-name`}>이름</label>
          <input id={`${formId}-name`} className="ds-input" value={name} maxLength={128} onChange={(event) => setName(event.target.value)} />
        </div>
        <div>
          <label htmlFor={`${formId}-email`}>메일 (선택 — 알람 메일을 받는다)</label>
          <input id={`${formId}-email`} className="ds-input" type="email" value={email} maxLength={254} onChange={(event) => setEmail(event.target.value)} />
        </div>
        <div>
          <span className="ds-section-title">종류</span>
          <KindPicker value={kind} onChange={setKind} />
        </div>
        <p className="ds-card__hint">최상위 관리자는 만들 수 없다(하나뿐). 새 계정은 첫 로그인 때 비밀번호를 바꿔야 한다.</p>
        {error !== null && <ProblemView error={error} />}
      </form>
    </Flyout>
  );
}

// ---------------------------------------------------------------- 1회용 값 (한 번만)

function SecretPanel({ panel, user, onBack, onClose }: { readonly panel: Extract<PanelState, { kind: 'secret' }>; readonly user: User | null; readonly onBack: () => void; readonly onClose: () => void }) {
  const [copied, setCopied] = useState(false);
  const title = panel.what === 'kiosk' ? '벽걸이 세션 코드' : '임시 비밀번호';
  const who = user?.login_id ?? panel.userId;
  return (
    <Flyout
      title={title}
      label={`${who} ${title}`}
      onClose={onClose}
      subhead={<PanelCrumbs back={{ label: who, onBack }} here={title} />}
      footer={<Button onClick={onClose}>닫기</Button>}
    >
      <div className="acc-secret" role="status">
        <strong>{panel.what === 'created' ? `${who} 계정을 만들었다.` : panel.what === 'reset' ? `${who}의 임시 비밀번호를 다시 만들었다 — 세션은 모두 끊겼다.` : `${who}의 벽걸이 세션 코드다.`}</strong>
        <div className="acc-secret__row">
          <input className="ds-input" readOnly value={panel.value} aria-label={title} onFocus={(event) => event.target.select()} />
          <Button
            variant="secondary"
            icon="copy"
            onClick={() => {
              void globalThis.navigator?.clipboard?.writeText(panel.value).then(() => setCopied(true), () => setCopied(false));
            }}
          >
            {copied ? '복사했다' : '복사'}
          </Button>
        </div>
        <p className="ds-card__hint">
          {panel.what === 'kiosk'
            ? `벽걸이 브라우저의 로그인 화면에 넣는다. 1회용이고 ${panel.expiresAt === undefined ? '10분' : formatTimestamp(panel.expiresAt)}까지 쓸 수 있다.`
            : '닫으면 다시 볼 수 없다. 메신저·메일 말고 직접 전한다. 첫 로그인 때 새 비밀번호로 바꾼다.'}
        </p>
      </div>
    </Flyout>
  );
}

// ---------------------------------------------------------------- 계정 상세

function UserPanel({
  userId,
  meId,
  onDirty,
  onClose,
  onChanged,
  onSecret,
}: {
  readonly userId: string;
  readonly meId: string | null;
  readonly onDirty: (dirty: boolean) => void;
  readonly onClose: () => void;
  readonly onChanged: () => void;
  readonly onSecret: (what: 'reset' | 'kiosk', value: string, expiresAt?: string) => void;
}) {
  const detail = useRequest(useCallback((signal: AbortSignal) => getUser(userId, { signal }), [userId]));
  const { run } = detail;
  const [name, setName] = useState<string | null>(null);
  const [email, setEmail] = useState<string | null>(null);
  const [confirm, setConfirm] = useState<'kind' | 'disable' | 'reset' | 'revoke' | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [done, setDone] = useState<string | null>(null);

  useEffect(() => {
    void run();
  }, [run]);

  const data: UserDetail | null = detail.data;
  const user = data?.user ?? null;
  const editedName = name ?? user?.display_name ?? '';
  const editedEmail = email ?? user?.email ?? '';
  const infoDirty = user !== null && (editedName !== user.display_name || editedEmail !== (user.email ?? ''));
  useEffect(() => onDirty(infoDirty), [infoDirty, onDirty]);

  const act = useMemo(
    () =>
      (label: string, call: () => Promise<unknown>, after?: (value: unknown) => void): void => {
        setBusy(true);
        setError(null);
        setDone(null);
        call().then(
          (value) => {
            setBusy(false);
            setConfirm(null);
            setDone(label);
            onChanged();
            if (after === undefined) void run();
            else after(value);
          },
          (cause: unknown) => {
            setBusy(false);
            setError(cause);
          },
        );
      },
    [onChanged, run],
  );

  if (user === null) {
    return (
      <Flyout title="계정" label="계정 상세" onClose={onClose}>
        {detail.error !== null ? <ProblemView error={detail.error} /> : <p className="ds-text-muted">읽는 중…</p>}
      </Flyout>
    );
  }

  const state = userState(user);
  const superadmin = user.kind === 'superadmin';
  const disabled = user.state === 'disabled';
  const otherKind: ManagedAccountKind = user.kind === 'admin' ? 'readonly' : 'admin';
  const sessions = data?.sessions ?? [];

  return (
    <Flyout
      title={user.login_id}
      label={`계정 상세: ${user.login_id}`}
      onClose={onClose}
      subhead={
        <span className="lp-actions">
          <StatusBadge tone={STATE_TONES[state]} label={state === 'locked' ? lockText(user) : STATE_LABELS[state]} />
          <span className="ds-text-muted">{KIND_LABELS[user.kind]}</span>
          {user.id === meId && <span className="ds-text-muted">· 나</span>}
        </span>
      }
      footer={
        superadmin || disabled ? undefined : (
          <Button variant="danger" onClick={() => setConfirm('disable')}>
            비활성화(삭제)…
          </Button>
        )
      }
    >
      {done !== null && (
        <p className="acc-banner acc-banner--good" role="status">
          {done}
        </p>
      )}
      {error !== null && <ProblemView error={error} />}

      <div className="lp-section">
        <h3 className="ds-section-title">정보</h3>
        <form
          className="acc-form"
          onSubmit={(event) => {
            event.preventDefault();
            if (!infoDirty || busy) return;
            act('정보를 저장했다.', () => updateUser(user.id, { display_name: editedName.trim(), email: editedEmail.trim().length === 0 ? null : editedEmail.trim() }), () => {
              setName(null);
              setEmail(null);
              void run();
            });
          }}
        >
          <label>
            <span>이름</span>
            <input className="ds-input" value={editedName} maxLength={128} disabled={disabled} onChange={(event) => setName(event.target.value)} />
          </label>
          <label>
            <span>메일</span>
            <input className="ds-input" type="email" value={editedEmail} maxLength={254} disabled={disabled} onChange={(event) => setEmail(event.target.value)} />
          </label>
          {infoDirty && (
            <span className="lp-actions">
              <Button type="submit" disabled={busy || editedName.trim().length === 0}>
                저장
              </Button>
              <Button
                variant="secondary"
                onClick={() => {
                  setName(null);
                  setEmail(null);
                }}
              >
                되돌리기
              </Button>
            </span>
          )}
        </form>
      </div>

      <div className="lp-section">
        <h3 className="ds-section-title">종류</h3>
        {superadmin ? (
          <p className="ds-card__hint">최상위 관리자는 하나뿐이다 — 종류를 바꾸거나 비활성화할 수 없다. 잃으면 root 복구 명령으로 되찾는다.</p>
        ) : disabled ? (
          <p className="ds-card__hint">비활성 계정이다({formatTimestamp(user.disabled_at ?? null)}). 기록은 남고 로그인 ID는 다시 쓰지 않는다.</p>
        ) : confirm === 'kind' ? (
          <div className="acc-confirm" role="alert">
            <span>
              {KIND_LABELS[user.kind]} → <strong>{KIND_LABELS[otherKind]}</strong>. 세션 {sessions.length}개가 바로 끊기고 다음 요청부터 {otherKind === 'readonly' ? '보기만 한다' : '설정을 바꿀 수 있다'}.
            </span>
            <span className="acc-confirm__actions">
              <Button variant="secondary" onClick={() => setConfirm(null)}>
                취소
              </Button>
              <Button disabled={busy} onClick={() => act(`${KIND_LABELS[otherKind]}로 바꿨다 — 세션이 끊겼다.`, () => updateUser(user.id, { kind: otherKind }))}>
                바꾸기
              </Button>
            </span>
          </div>
        ) : (
          <>
            <DetailList items={[{ label: '지금', value: `${KIND_LABELS[user.kind]} — ${KIND_CAN[user.kind]}` }]} />
            <Button variant="secondary" onClick={() => setConfirm('kind')}>
              {KIND_LABELS[otherKind]}로 바꾸기…
            </Button>
          </>
        )}
      </div>

      <div className="lp-section">
        <h3 className="ds-section-title">로그인 · 잠금</h3>
        <DetailList
          items={[
            { label: '마지막 로그인', value: user.last_login_at == null ? '없음' : `${formatTimestamp(user.last_login_at)} · ${user.last_login_ip ?? '—'}` },
            { label: '연속 실패', value: `${user.failed_count}번` },
            { label: '비밀번호 바꾼 때', value: user.password_changed_at == null ? (user.must_change_password ? '아직 — 첫 로그인 때 바꾼다' : null) : formatTimestamp(user.password_changed_at) },
          ]}
        />
        {state === 'locked' && (
          <Button disabled={busy} onClick={() => act('잠금을 풀었다.', () => unlockUser(user.id))}>
            지금 잠금 해제
          </Button>
        )}
      </div>

      <div className="lp-section">
        <h3 className="ds-section-title">세션 {sessions.length}개</h3>
        {sessions.length === 0 ? (
          <p className="ds-text-muted">열린 세션이 없다.</p>
        ) : (
          <table className="acc-diff">
            <thead>
              <tr>
                <th>시작</th>
                <th>마지막 요청</th>
                <th>출발지 · 브라우저</th>
              </tr>
            </thead>
            <tbody>
              {sessions.map((session) => (
                <tr key={session.id}>
                  <td>{formatTimestamp(session.created_at)}</td>
                  <td>{formatTimestamp(session.last_seen_at)}</td>
                  <td>
                    {session.source_ip ?? '—'} · {session.user_agent ?? '—'}
                    {session.kiosk && ' · 벽걸이'}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
        {sessions.length > 0 &&
          (confirm === 'revoke' ? (
            <div className="acc-confirm" role="alert">
              <span>세션 {sessions.length}개를 모두 끊는다{user.id === meId ? ' — 내 세션이라 이 화면도 로그아웃된다' : ''}.</span>
              <span className="acc-confirm__actions">
                <Button variant="secondary" onClick={() => setConfirm(null)}>
                  취소
                </Button>
                <Button variant="danger" disabled={busy} onClick={() => act('세션을 모두 끊었다.', () => revokeUserSessions(user.id))}>
                  모두 끊기
                </Button>
              </span>
            </div>
          ) : (
            <Button variant="secondary" onClick={() => setConfirm('revoke')}>
              모두 끊기…
            </Button>
          ))}
        {user.kind === 'readonly' && !disabled && (
          <p className="lp-actions">
            <Button
              variant="secondary"
              disabled={busy}
              title="관제 화면을 켜 둘 1회용 연결 코드(유휴 만료 없음, 최대 7일)"
              onClick={() => act('벽걸이 세션 코드를 만들었다.', () => issueKioskSession(user.id, {}), (value) => {
                const issued = value as { kiosk_code: string; code_expires_at: string };
                onSecret('kiosk', issued.kiosk_code, issued.code_expires_at);
              })}
            >
              벽걸이 세션 발급
            </Button>
          </p>
        )}
      </div>

      {!superadmin && !disabled && (
        <div className="lp-section">
          <h3 className="ds-section-title">임시 비밀번호</h3>
          {confirm === 'reset' ? (
            <div className="acc-confirm" role="alert">
              <span>새 임시 비밀번호를 만든다. 지금 세션은 모두 끊기고 잠금도 풀린다. 새 값은 한 번만 보인다.</span>
              <span className="acc-confirm__actions">
                <Button variant="secondary" onClick={() => setConfirm(null)}>
                  취소
                </Button>
                <Button disabled={busy} onClick={() => act('임시 비밀번호를 다시 만들었다.', () => resetUserPassword(user.id), (value) => onSecret('reset', (value as { temporary_password: string }).temporary_password))}>
                  재발급
                </Button>
              </span>
            </div>
          ) : (
            <Button variant="secondary" onClick={() => setConfirm('reset')}>
              임시 비밀번호 재발급…
            </Button>
          )}
        </div>
      )}

      {confirm === 'disable' && (
        <div className="acc-confirm" role="alert">
          <span>
            <strong>{user.login_id}</strong>를 비활성화한다. 세션이 바로 끊기고 다시 로그인할 수 없다. 기록은 남고 이 로그인 ID는 다시 쓰지 않는다.
          </span>
          <span className="acc-confirm__actions">
            <Button variant="secondary" onClick={() => setConfirm(null)}>
              취소
            </Button>
            <Button variant="danger" disabled={busy} onClick={() => act('비활성화했다.', () => updateUser(user.id, { state: 'disabled' }))}>
              비활성화
            </Button>
          </span>
        </div>
      )}
    </Flyout>
  );
}

