/**
 * 셸: 위 막대(도구 이름·연결·TLS·허용 대상) + 왼쪽 메뉴 + 화면. 화면 전환은 주소의 #/<화면>이다.
 *
 * 토큰이 없으면 입력 화면을 먼저 보인다. 시작할 때 찍힌 주소(#token=…)로 들어오면 바로 들어간다.
 */
import { createContext, useCallback, useContext, useEffect, useState } from 'react';
import { Button, Field, HelpTip } from '@web/design-system';
import { api, setUnauthorizedHandler, type Catalog, type ToolInfo } from './api.ts';
import { clearToken, saveToken, takeTokenFromLocation } from './auth.ts';
import { Badge } from './ui.tsx';
import { RunScreen } from './screens/RunScreen.tsx';
import { ScenarioScreen } from './screens/ScenarioScreen.tsx';
import { TemplatesScreen } from './screens/TemplatesScreen.tsx';
import { TargetsScreen } from './screens/TargetsScreen.tsx';
import { HistoryScreen } from './screens/HistoryScreen.tsx';

export type Route = 'run' | 'scenarios' | 'templates' | 'targets' | 'history';

const ROUTES: readonly { route: Route; label: string; icon: string }[] = [
  { route: 'run', label: '실행', icon: '▶' },
  { route: 'scenarios', label: '시나리오', icon: '☰' },
  { route: 'templates', label: '템플릿', icon: '❏' },
  { route: 'targets', label: '대상', icon: '◎' },
  { route: 'history', label: '이력', icon: '⟲' },
];

function routeFromHash(hash: string): Route {
  const r = hash.replace(/^#\/?/, '').split(/[/?]/)[0] ?? '';
  return (ROUTES.find((x) => x.route === r)?.route ?? 'run') as Route;
}

export interface AppContextValue {
  readonly info: ToolInfo;
  readonly catalog: Catalog;
  readonly navigate: (r: Route) => void;
  /** 실행 중인가(왼쪽 메뉴의 점과 시작 버튼이 쓴다). 실행 화면이 갱신한다. */
  readonly running: boolean;
  readonly setRunning: (v: boolean) => void;
}

const AppContext = createContext<AppContextValue | null>(null);

export function useApp(): AppContextValue {
  const v = useContext(AppContext);
  if (v === null) throw new Error('AppContext 밖에서 썼다');
  return v;
}

export function App() {
  const [token, setToken] = useState<string | null>(() => takeTokenFromLocation());
  const [info, setInfo] = useState<ToolInfo | null>(null);
  const [catalog, setCatalog] = useState<Catalog | null>(null);
  const [loginError, setLoginError] = useState<string | null>(null);
  const [route, setRoute] = useState<Route>(() => routeFromHash(window.location.hash));
  const [running, setRunning] = useState(false);

  useEffect(() => {
    setUnauthorizedHandler(() => {
      setToken(null);
      setInfo(null);
      setLoginError('토큰이 틀렸거나 서버가 다시 시작되어 바뀌었다. 다시 입력한다.');
    });
    const onHash = () => setRoute(routeFromHash(window.location.hash));
    window.addEventListener('hashchange', onHash);
    return () => window.removeEventListener('hashchange', onHash);
  }, []);

  useEffect(() => {
    if (token === null) return;
    let alive = true;
    Promise.all([api.info(token), api.catalog()]).then(
      ([i, c]) => {
        if (!alive) return;
        setInfo(i);
        setCatalog(c);
        setLoginError(null);
      },
      (e: unknown) => {
        if (alive) setLoginError(e instanceof Error ? e.message : String(e));
      },
    );
    return () => {
      alive = false;
    };
  }, [token]);

  const navigate = useCallback((r: Route) => {
    window.location.hash = `#/${r}`;
    setRoute(r);
  }, []);

  if (token === null || info === null || catalog === null) {
    return <Login error={loginError} waiting={token !== null && loginError === null} onSubmit={(t) => { saveToken(t); setToken(t); }} />;
  }

  const ctx: AppContextValue = { info, catalog, navigate, running, setRunning };
  return (
    <AppContext.Provider value={ctx}>
      <div className="lg-shell">
        <header className="lg-topbar">
          <span className="lg-brand">loggen <span className="lg-muted" style={{ fontWeight: 400 }}>부하 생성</span></span>
          <span className="lg-topbar__spacer" />
          <span className="lg-topbar__meta">
            <Badge tone={info.remote ? 'warning' : 'neutral'} label={info.remote ? '원격 허용' : '루프백만'} />
            <Badge tone={info.tls === 'none' && info.remote ? 'critical' : 'neutral'} label={info.tls === 'none' ? 'HTTP' : `TLS (${info.tls === 'self_signed' ? '자체 서명' : '인증서'})`} />
            <span>허용 대상 {info.allow_targets.length === 0 ? '루프백만' : `${info.allow_targets.length}개`}</span>
            <HelpTip label="허용 대상 도움말">
              보낼 수 있는 대상은 도구를 시작할 때(--allow-target) 정한다. 화면에서는 바꿀 수 없다.
              {info.allow_targets.length > 0 && <> 지금 목록: {info.allow_targets.map((r) => r.value).join(', ')}</>}
            </HelpTip>
            <span className="lg-mono">{info.version}</span>
            <button type="button" className="lg-iconbtn" onClick={() => { clearToken(); setToken(null); setInfo(null); }}>
              나가기
            </button>
          </span>
        </header>
        <nav className="lg-nav" aria-label="화면">
          {ROUTES.map((r) => (
            <a key={r.route} className="lg-nav__item" href={`#/${r.route}`} aria-current={route === r.route ? 'page' : undefined}>
              <span aria-hidden="true" style={{ width: 16, textAlign: 'center' }}>{r.icon}</span>
              {r.label}
              {r.route === 'run' && running && <span className="lg-nav__run-dot" title="실행 중" />}
            </a>
          ))}
        </nav>
        {route === 'run' && <RunScreen />}
        {route === 'scenarios' && <ScenarioScreen />}
        {route === 'templates' && <TemplatesScreen />}
        {route === 'targets' && <TargetsScreen />}
        {route === 'history' && <HistoryScreen />}
      </div>
    </AppContext.Provider>
  );
}

function Login({ error, waiting, onSubmit }: { readonly error: string | null; readonly waiting: boolean; readonly onSubmit: (t: string) => void }) {
  const [value, setValue] = useState('');
  return (
    <form
      className="lg-login"
      onSubmit={(e) => {
        e.preventDefault();
        if (value.trim() !== '') onSubmit(value.trim());
      }}
    >
      <h1 style={{ margin: 0, fontSize: 18 }}>loggen 부하 생성</h1>
      <p className="lg-muted" style={{ margin: 0 }}>
        도구를 시작할 때 찍힌 주소(…/#token=…)로 들어오면 토큰을 입력하지 않아도 된다. 토큰을 파일·환경 변수로 줬다면 그 값을 넣는다.
      </p>
      {waiting && <p className="lg-muted">연결하는 중…</p>}
      {error !== null && <div className="ds-problem" role="alert">{error}</div>}
      <Field label="접근 토큰">
        <input className="ds-input" type="password" autoComplete="off" value={value} onChange={(e) => setValue(e.target.value)} />
      </Field>
      <Button type="submit" disabled={value.trim() === ''}>들어가기</Button>
    </form>
  );
}
