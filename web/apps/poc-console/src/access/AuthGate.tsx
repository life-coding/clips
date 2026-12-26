/**
 * 로그인 문(J34, docs/ui/access-forwarding.md ①②, AF-D7·D10).
 *
 * 화면을 열면 내 세션(`GET /api/v1/session`)을 한 번 읽고 문을 고른다(model.ts `decideGate`):
 *
 * | 결과 | 문 |
 * |---|---|
 * | 세션 있음 | 바로 메인. 목 기본(`MOCK_SESSION=superadmin`)·server 개발 우회가 이렇다 — **개발 중에는 입력 없이 들어간다**(사용자 요청 2026-12-23) |
 * | 세션 있음 + 비밀번호 변경 필요 | 비밀번호 변경 화면만(셸·메뉴 없음, 로그아웃만 — AC-R3) |
 * | `401` | 로그인 화면(`MOCK_SESSION=none`, 개발 우회를 끈 server) |
 * | 그 밖의 실패(세션 API 없음·닿지 않음) | 개발 우회(`VITE_AUTH_BYPASS`, 개발 빌드 기본 켬)면 바로 메인, 아니면 로그인 화면 |
 *
 * 들어간 뒤 어떤 요청이든 `401`을 받으면(세션 만료·다른 곳에서 끊김) 화면을 그대로 두고 그 자리에 로그인 창을 띄운다(AF-D7) —
 * 다시 로그인하면 보던 화면·거르기·옆 패널이 그대로다.
 *
 * 비밀번호 칸의 값은 이 컴포넌트들의 상태에만 있고, 보내고 나면 비운다. 어디에도 저장하지 않는다(AC-N7).
 */
import { createContext, useCallback, useContext, useEffect, useId, useState, type FormEvent, type ReactNode } from 'react';
import {
  ApiError,
  changeMyPassword,
  getSecuritySettings,
  getSession,
  login,
  logout,
  subscribeUnauthorized,
  type SecuritySettings,
  type SessionInfo,
} from '@web/api-client';
import { BrandMark, Button, Modal } from '@web/design-system';
import {
  bundleAuthEnv,
  bypassSession,
  decideGate,
  KIND_CAN,
  KIND_LABELS,
  loginErrorText,
  passwordAcceptable,
  passwordChecks,
  resolveAuthBypass,
  type GateDecision,
} from './model.ts';
import { forgetSearchOwner, setSearchOwner } from '../search/owner.ts';
import './access.css';

/** 들어간 뒤 화면들이 쓰는 내 세션. */
export interface Auth {
  readonly session: SessionInfo;
  /** 개발 우회로 들어왔다(세션 API 없음). 로그아웃이 없다. */
  readonly bypass: boolean;
  readonly logout: () => void;
  readonly changePassword: () => void;
  readonly showPermissions: () => void;
}

const AuthContext = createContext<Auth | null>(null);

/** 내 세션. 문 밖(테스트에서 화면 하나만 그릴 때)이면 `null` — 그때 화면은 권한을 모른다고 보고 server에 맡긴다. */
export function useAuth(): Auth | null {
  return useContext(AuthContext);
}

type GateState =
  | { readonly kind: 'loading' }
  | { readonly kind: Exclude<GateDecision, 'login'>; readonly session: SessionInfo }
  | { readonly kind: 'login'; readonly note: string | null };

export interface AuthGateProps {
  /** 들어간 뒤 그릴 것. `overlay`는 셸 위에 덮을 것(세션 만료 창·내 비밀번호 창)이다. */
  readonly children: (auth: Auth, overlay: ReactNode) => ReactNode;
  /** 개발 우회. 없으면 빌드 설정(`VITE_AUTH_BYPASS`, 개발 빌드 기본 켬). 테스트가 고정한다. */
  readonly devEntry?: boolean;
}

export function AuthGate({ children, devEntry }: AuthGateProps) {
  const [bypass] = useState(() => devEntry ?? resolveAuthBypass(bundleAuthEnv()));
  const [state, setState] = useState<GateState>({ kind: 'loading' });
  const [expired, setExpired] = useState(false);
  const [dialog, setDialog] = useState<'password' | 'permissions' | null>(null);

  // 검색 기록(최근 검색·검색 탭)은 사용자마다 따로 둔다 — 세션을 받으면 그 사용자를 주인으로 정한다(search/owner.ts).
  const session = state.kind === 'main' || state.kind === 'bypass' || state.kind === 'password' ? state.session : null;
  if (session !== null) setSearchOwner(session.user.id);

  useEffect(() => {
    const controller = new AbortController();
    getSession({ signal: controller.signal }).then(
      (session) => setState({ kind: decideGate({ session }, bypass) as 'main' | 'password', session }),
      (error: unknown) => {
        if (controller.signal.aborted) return;
        const decision = decideGate({ error }, bypass);
        setState(decision === 'bypass' ? { kind: 'bypass', session: bypassSession(Date.now()) } : { kind: 'login', note: null });
      },
    );
    return () => controller.abort();
  }, [bypass]);

  const inside = state.kind === 'main' || state.kind === 'bypass';
  useEffect(() => {
    if (!inside) return undefined;
    // 들어간 뒤의 401은 세션이 끝난 것이다. 화면을 넘기지 않고 그 자리에 로그인 창(AF-D7).
    return subscribeUnauthorized(() => setExpired(true));
  }, [inside]);

  const onLoggedIn = useCallback((session: SessionInfo) => {
    setExpired(false);
    setState({ kind: session.must_change_password ? 'password' : 'main', session });
  }, []);

  const doLogout = useCallback(() => {
    // 공용 PC에서 다음 사람에게 조사 대상이 보이지 않게 내 검색 기록을 지운다.
    forgetSearchOwner();
    // 로그아웃이 실패해도(이미 끊긴 세션) 로그인 화면으로 간다 — 화면에 남아 있으면 안 된다.
    void logout().catch(() => undefined).finally(() => setState({ kind: 'login', note: '로그아웃했다.' }));
  }, []);

  if (state.kind === 'loading') {
    return (
      <div className="auth-screen" aria-busy="true">
        <p className="auth-wait">세션을 확인하는 중…</p>
      </div>
    );
  }
  if (state.kind === 'login') return <LoginScreen note={state.note} onLoggedIn={onLoggedIn} />;
  if (state.kind === 'password') {
    return <PasswordScreen session={state.session} onChanged={onLoggedIn} onLogout={doLogout} />;
  }

  const auth: Auth = {
    session: state.session,
    bypass: state.kind === 'bypass',
    logout: doLogout,
    changePassword: () => setDialog('password'),
    showPermissions: () => setDialog('permissions'),
  };
  const overlay = (
    <>
      {expired && <ExpiredDialog loginId={state.session.user.login_id} onLoggedIn={onLoggedIn} />}
      {!expired && dialog === 'password' && (
        <Modal title="내 비밀번호 바꾸기" onClose={() => setDialog(null)}>
          <PasswordForm session={state.session} reason="self" onChanged={(session) => {
            setDialog(null);
            onLoggedIn(session);
          }} />
        </Modal>
      )}
      {!expired && dialog === 'permissions' && <PermissionsDialog session={state.session} bypass={state.kind === 'bypass'} onClose={() => setDialog(null)} />}
    </>
  );
  return <AuthContext.Provider value={auth}>{children(auth, overlay)}</AuthContext.Provider>;
}

// ---------------------------------------------------------------- 로그인 (①)

function LoginForm({ initialId, onLoggedIn, submitLabel = '로그인' }: { readonly initialId: string; readonly onLoggedIn: (session: SessionInfo) => void; readonly submitLabel?: string }) {
  const idField = useId();
  const pwField = useId();
  const [loginId, setLoginId] = useState(initialId);
  const [secretText, setSecretText] = useState('');
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState<ReturnType<typeof loginErrorText> | null>(null);

  const submit = (event: FormEvent): void => {
    event.preventDefault();
    if (busy || loginId.trim().length === 0 || secretText.length === 0) return;
    setBusy(true);
    setMessage(null);
    const pw = secretText;
    const body = { login_id: loginId.trim(), password: pw };
    login(body).then(
      (session) => {
        setSecretText('');
        onLoggedIn(session);
      },
      (error: unknown) => {
        setSecretText('');
        setBusy(false);
        setMessage(loginErrorText(error));
      },
    );
  };

  return (
    <form className="auth-form" onSubmit={submit} aria-label="로그인">
      <label htmlFor={idField}>로그인 ID</label>
      <input id={idField} className="ds-input" maxLength={64} autoComplete="username" value={loginId} onChange={(event) => setLoginId(event.target.value)} />
      <label htmlFor={pwField}>비밀번호</label>
      <input
        id={pwField}
        className="ds-input"
        type="password"
        maxLength={128}
        autoComplete="current-password"
        value={secretText}
        // 처음 칸이 채워져 있으면 비밀번호 칸에서 시작한다(클릭 하나 덜).
        autoFocus={initialId.length > 0}
        onChange={(event) => setSecretText(event.target.value)}
      />
      {message !== null && (
        <p className={`auth-msg auth-msg--${message.tone}`} role="alert">
          {message.text}
        </p>
      )}
      <Button type="submit" disabled={busy || loginId.trim().length === 0 || secretText.length === 0}>
        {busy ? '확인하는 중…' : submitLabel}
      </Button>
    </form>
  );
}

export function LoginScreen({ note, onLoggedIn }: { readonly note: string | null; readonly onLoggedIn: (session: SessionInfo) => void }) {
  return (
    <div className="auth-screen">
      <main className="auth-card" aria-labelledby="auth-title">
        <div className="auth-brand">
          <BrandMark size={28} />
          <h1 id="auth-title">Clips 콘솔 로그인</h1>
        </div>
        {note !== null && <p className="auth-msg auth-msg--info">{note}</p>}
        <LoginForm initialId="admin" onLoggedIn={onLoggedIn} />
        <div className="auth-foot">
          <p>
            비밀번호를 잊었다면: 최상위 관리자는 어플라이언스 root로 <code>&lt;패키지&gt;-admin reset-password</code>, 그 밖의 관리자는 최상위 관리자에게 재설정을 부탁한다.
          </p>
          {globalThis.location?.protocol === 'http:' && <p>⚠ 암호화되지 않은 HTTP 연결이다 — 관리망에서만 연다(HTTPS는 MVP 다음).</p>}
        </div>
      </main>
    </div>
  );
}

/** 세션 만료 창(AF-D7). 뒤 화면은 흐리게 가리고, 다시 로그인하면 같은 화면이다. */
function ExpiredDialog({ loginId, onLoggedIn }: { readonly loginId: string; readonly onLoggedIn: (session: SessionInfo) => void }) {
  return (
    <div className="ds-modal__backdrop auth-expired">
      <div className="ds-modal ds-modal--s" role="dialog" aria-modal="true" aria-labelledby="auth-expired-title">
        <header className="ds-modal__head">
          <h2 className="ds-modal__title" id="auth-expired-title">
            로그인이 끝났다
          </h2>
        </header>
        <div className="ds-modal__body">
          <p className="auth-msg auth-msg--warn">쓰지 않아 로그아웃되었거나 세션이 끊겼다 — 다시 로그인하면 이 화면으로 돌아온다.</p>
          <LoginForm initialId={loginId} onLoggedIn={onLoggedIn} submitLabel="다시 로그인" />
        </div>
      </div>
    </div>
  );
}

// ---------------------------------------------------------------- 비밀번호 변경 강제 (②)

function PasswordForm({ session, reason, onChanged }: { readonly session: SessionInfo; readonly reason: 'first' | 'self'; readonly onChanged: (session: SessionInfo) => void }) {
  const ids = { now: useId(), next: useId(), again: useId() };
  const [pwNow, setPwNow] = useState('');
  const [pwNext, setPwNext] = useState('');
  const [pwAgain, setPwAgain] = useState('');
  const [policy, setPolicy] = useState<SecuritySettings['password'] | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    // 정책은 최상위 관리자만 읽는다(access.yaml). 못 읽으면 명세 기본값으로 안내한다 — 막는 것은 server다.
    if (!session.permissions.includes('account') || session.must_change_password) return undefined;
    const controller = new AbortController();
    getSecuritySettings({ signal: controller.signal }).then(
      (settings) => setPolicy(settings.password),
      () => undefined,
    );
    return () => controller.abort();
  }, [session]);

  const checks = passwordChecks(pwNext, session.user.login_id, policy);
  const same = pwAgain.length > 0 && pwAgain === pwNext;
  const ready = pwNow.length > 0 && pwNext.length > 0 && same && passwordAcceptable(checks) && !busy;

  const submit = (event: FormEvent): void => {
    event.preventDefault();
    if (!ready) return;
    setBusy(true);
    setError(null);
    changeMyPassword({ current_password: pwNow, new_password: pwNext }).then(
      (next) => {
        setPwNow('');
        setPwNext('');
        setPwAgain('');
        onChanged(next);
      },
      (cause: unknown) => {
        setBusy(false);
        if (cause instanceof ApiError && cause.problem?.type.endsWith('current-password-mismatch') === true) setError('지금 비밀번호가 맞지 않다.');
        else if (cause instanceof ApiError && cause.problem?.type.endsWith('password-policy') === true) setError(`정책에 맞지 않다: ${cause.problem.detail ?? ''}`);
        else setError('바꾸지 못했다 — 잠시 뒤 다시 한다.');
      },
    );
  };

  return (
    <form className="auth-form" onSubmit={submit} aria-label="비밀번호 바꾸기">
      <label htmlFor={ids.now}>{reason === 'first' ? '지금 비밀번호 (1회용·임시 비밀번호)' : '지금 비밀번호'}</label>
      <input id={ids.now} className="ds-input" type="password" maxLength={128} autoComplete="current-password" value={pwNow} onChange={(event) => setPwNow(event.target.value)} />
      <label htmlFor={ids.next}>새 비밀번호</label>
      <input id={ids.next} className="ds-input" type="password" maxLength={128} autoComplete="new-password" value={pwNext} onChange={(event) => setPwNext(event.target.value)} />
      <ul className="auth-policy" aria-label="비밀번호 정책">
        {checks.map((check) => (
          <li key={check.id} className={check.ok === null ? 'is-unknown' : check.ok ? 'is-ok' : 'is-bad'}>
            <span aria-hidden="true">{check.ok === null ? '·' : check.ok ? '✓' : '✕'}</span> {check.label}
            <span className="ds-sr-only">{check.ok === null ? ' (저장 때 확인)' : check.ok ? ' (맞음)' : ' (아직)'}</span>
          </li>
        ))}
      </ul>
      <label htmlFor={ids.again}>새 비밀번호 한 번 더</label>
      <input id={ids.again} className="ds-input" type="password" maxLength={128} autoComplete="new-password" value={pwAgain} onChange={(event) => setPwAgain(event.target.value)} />
      {pwAgain.length > 0 && !same && <p className="auth-msg auth-msg--error">두 칸이 다르다.</p>}
      {error !== null && (
        <p className="auth-msg auth-msg--error" role="alert">
          {error}
        </p>
      )}
      <p className="auth-note">바꾸면 이 계정의 다른 세션은 모두 끊긴다.</p>
      <Button type="submit" disabled={!ready}>
        {busy ? '바꾸는 중…' : reason === 'first' ? '바꾸고 시작하기' : '바꾸기'}
      </Button>
    </form>
  );
}

export function PasswordScreen({ session, onChanged, onLogout }: { readonly session: SessionInfo; readonly onChanged: (session: SessionInfo) => void; readonly onLogout: () => void }) {
  return (
    <div className="auth-screen">
      <main className="auth-card auth-card--wide" aria-labelledby="auth-pw-title">
        <div className="auth-brand">
          <BrandMark size={28} />
          <h1 id="auth-pw-title">비밀번호를 바꿔야 시작한다</h1>
        </div>
        <p className="auth-msg auth-msg--info">
          {session.user.kind === 'superadmin'
            ? '설치 때 만든 1회용 비밀번호로 들어왔다. 바꾸면 1회용 비밀번호 파일은 지워진다.'
            : '임시 비밀번호로 들어왔다. 내가 정한 비밀번호로 바꾼 뒤 시작한다.'}
        </p>
        <PasswordForm session={session} reason="first" onChanged={onChanged} />
        <div className="auth-foot">
          <span>
            {session.user.login_id} · {KIND_LABELS[session.user.kind]}
          </span>
          <button type="button" className="auth-link" onClick={onLogout}>
            로그아웃
          </button>
        </div>
      </main>
    </div>
  );
}

function PermissionsDialog({ session, bypass, onClose }: { readonly session: SessionInfo; readonly bypass: boolean; readonly onClose: () => void }) {
  return (
    <Modal title="내 권한" onClose={onClose}>
      <dl className="lp-dl">
        <div className="lp-dl__row">
          <dt>계정</dt>
          <dd>
            {session.user.login_id} · {bypass ? '개발 우회' : KIND_LABELS[session.user.kind]}
          </dd>
        </div>
        <div className="lp-dl__row">
          <dt>할 수 있는 일</dt>
          <dd>{KIND_CAN[session.user.kind]}</dd>
        </div>
        <div className="lp-dl__row">
          <dt>권한 집합</dt>
          <dd>
            <code>{session.permissions.join(' · ')}</code>
          </dd>
        </div>
      </dl>
      {bypass && <p className="ds-card__hint">세션 API가 답하지 않아 개발 우회로 들어왔다(개발 빌드). 실제 권한은 server가 판정한다.</p>}
    </Modal>
  );
}
