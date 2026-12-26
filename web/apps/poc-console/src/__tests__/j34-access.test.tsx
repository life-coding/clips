/**
 * J34 로그인 문·계정·보안 정책·감사(docs/ui/access-forwarding.md 확정 v1). 네트워크에 붙지 않는다(AGENTS.md §6).
 *
 * 고정하는 것:
 * - **개발 중에는 로그인 입력 없이 바로 메인으로 들어간다**(사용자 요청 2026-12-23): 목 기본 세션(superadmin)이면, 또는 개발 우회가 켜졌고
 *   세션 API가 없으면 로그인 화면이 없다. 우회를 끄거나 server가 401(MOCK_SESSION=none)이면 로그인 화면이다.
 * - 첫 로그인 비밀번호 변경 강제(셸 없음), 세션 만료 시 그 자리 로그인 창(AF-D7), 내 계정 메뉴(AF-D10).
 * - 최상위 관리자가 아니면 Users·보안 정책이 메뉴에 없고 주소로 열면 권한 없음.
 *
 * 테스트 값에 비밀번호 모양의 상수를 두지 않는다(gitleaks). 입력 칸에는 그때그때 만든 값을 넣는다.
 */
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { SessionInfo, User } from '@web/api-client';
import { FakeEventSource } from './setup.ts';
import { SNAPSHOT } from './fixtures.ts';
import { StrictMode } from 'react';
import { App } from '../App.tsx';
import { AuditPage } from '../access/AuditPage.tsx';
import { auditActions, auditCategoryOf, auditDiff, decideGate, loginIdProblem, passwordAcceptable, passwordChecks, policyChanges, resolveAuthBypass, DEFAULT_PASSWORD_POLICY } from '../access/model.ts';

interface Reply {
  readonly status: number;
  readonly body?: unknown;
}
type Handler = (url: URL, init: RequestInit | undefined) => Reply | undefined;

/** 경로별 응답. 등록하지 않은 경로는 던진다 — 화면이 모르는 API를 부르면 드러난다. */
function mockFetch(handler: Handler): ReturnType<typeof vi.fn> {
  const fn = vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
    const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
    const reply = handler(url, init);
    if (reply === undefined) throw new Error(`테스트가 모르는 요청이다: ${init?.method ?? 'GET'} ${url.pathname}`);
    if (reply.status === 204) return new Response(null, { status: 204 });
    const problem = reply.status >= 400;
    return new Response(JSON.stringify(reply.body ?? {}), {
      status: reply.status,
      headers: { 'Content-Type': problem ? 'application/problem+json' : 'application/json', 'X-Request-Id': 'test-1' },
    });
  });
  vi.stubGlobal('fetch', fn);
  return fn;
}

const key = (url: URL, init: RequestInit | undefined): string => `${init?.method ?? 'GET'} ${url.pathname}`;

function session(kind: SessionInfo['user']['kind'], extra: Partial<SessionInfo> = {}): SessionInfo {
  const permissions = kind === 'superadmin' ? ['view', 'change', 'export', 'account'] : kind === 'admin' ? ['view', 'change', 'export'] : ['view'];
  const loginId = kind === 'superadmin' ? 'admin' : kind === 'admin' ? 'kim.sec' : 'view.soc';
  return {
    user: { id: `u-${kind}`, login_id: loginId, display_name: loginId, email: null, kind },
    permissions,
    must_change_password: false,
    password_expires_at: null,
    kiosk: false,
    expires_at: '2099-01-01T00:00:00Z',
    idle_timeout_seconds: 1800,
    ...extra,
  };
}

const UNAUTHORIZED: Reply = { status: 401, body: { type: 'urn:problem:common.unauthorized', title: '인증이 필요하다', status: 401 } };

/** 메인 화면이 바로 열렸다(로그인 화면이 없다). Dashboard 머리말이 보인다. */
async function expectMain(): Promise<void> {
  await waitFor(() => expect(screen.getByRole('heading', { level: 1 }).textContent).toBe('Overview'));
  expect(screen.queryByRole('form', { name: '로그인' })).toBeNull();
}

/** 화면에서 쓰는 다른 경로(알람 종·파이프라인)는 비어 있게 답한다. */
function background(url: URL, init: RequestInit | undefined): Reply | undefined {
  const k = key(url, init);
  if (k === 'GET /api/v1/ops/pipeline') return { status: 200, body: SNAPSHOT };
  if (k === 'GET /api/v1/alerts') return { status: 200, body: { alerts: [], page: { has_more: false, next_cursor: null }, summary: null } };
  return undefined;
}

beforeEach(() => {
  FakeEventSource.reset();
  globalThis.location.hash = '#/dashboard';
});
afterEach(() => {
  vi.unstubAllGlobals();
});

describe('로그인 문 — 개발 중에는 입력 없이 바로 들어간다 (사용자 요청 2026-12-23)', () => {
  it('목 기본(superadmin 세션)이면 로그인 화면 없이 바로 메인이고 Users·보안 정책까지 메뉴에 있다 — 우회를 꺼도 같다(이미 로그인한 세션)', async () => {
    mockFetch((url, init) => (key(url, init) === 'GET /api/v1/session' ? { status: 200, body: session('superadmin') } : background(url, init)));
    globalThis.location.hash = '#/system/access/audit';
    render(<App authBypass={false} />);
    await waitFor(() => expect(screen.getByRole('heading', { level: 1 }).textContent).toBe('Audit'));
    expect(screen.queryByRole('form', { name: '로그인' })).toBeNull();
    expect(screen.getByRole('link', { name: 'Users' })).toBeTruthy();
    expect(screen.getByRole('link', { name: '보안 정책' })).toBeTruthy();
    // 내 계정 메뉴(AF-D10): 이름 · 계정 종류.
    expect(screen.getByRole('button', { name: '내 계정: admin · 최상위 관리자' })).toBeTruthy();
  });

  it('MOCK_SESSION=admin(일반 관리자)도 바로 메인이다', async () => {
    mockFetch((url, init) => (key(url, init) === 'GET /api/v1/session' ? { status: 200, body: session('admin') } : background(url, init)));
    render(<App authBypass={false} />);
    await expectMain();
    expect(screen.getByRole('button', { name: '내 계정: kim.sec · 일반 관리자' })).toBeTruthy();
  });

  it('개발 우회가 켜졌고 세션 API가 없으면(404·닿지 않음) 바로 메인이고, 내 계정은 "개발 우회"다', async () => {
    mockFetch((url, init) => (key(url, init) === 'GET /api/v1/session' ? { status: 404, body: { type: 'urn:problem:common.not-found', title: '없다', status: 404 } } : background(url, init)));
    render(<App authBypass />);
    await expectMain();
    expect(screen.getByRole('button', { name: /내 계정: 개발 우회 · 개발 우회/ })).toBeTruthy();
  });

  it('개발 우회를 끄면 세션 API가 없을 때 로그인 화면이다', async () => {
    mockFetch((url, init) => (key(url, init) === 'GET /api/v1/session' ? { status: 404, body: { type: 'urn:problem:common.not-found', title: '없다', status: 404 } } : background(url, init)));
    render(<App authBypass={false} />);
    expect(await screen.findByRole('form', { name: '로그인' })).toBeTruthy();
    expect(screen.queryByRole('navigation', { name: '경로' })).toBeNull();
  });

  it('server가 401이면(MOCK_SESSION=none) 우회가 켜져 있어도 로그인 화면이고, 로그인하면 메인으로 간다', async () => {
    let loggedIn = false;
    const fetchMock = mockFetch((url, init) => {
      const k = key(url, init);
      if (k === 'GET /api/v1/session') return loggedIn ? { status: 200, body: session('admin') } : UNAUTHORIZED;
      if (k === 'POST /api/v1/session') {
        loggedIn = true;
        return { status: 200, body: session('admin') };
      }
      return background(url, init);
    });
    render(<App authBypass />);
    const form = await screen.findByRole('form', { name: '로그인' });
    // ID 칸에 admin이 들어 있다(①).
    expect((within(form).getByLabelText('로그인 ID') as HTMLInputElement).value).toBe('admin');
    fireEvent.change(within(form).getByLabelText('비밀번호'), { target: { value: `t-${Date.now()}` } });
    fireEvent.click(within(form).getByRole('button', { name: '로그인' }));
    await expectMain();
    const loginCall = fetchMock.mock.calls.find(([, init]) => (init as RequestInit | undefined)?.method === 'POST');
    expect(JSON.parse(String((loginCall?.[1] as RequestInit).body)).login_id).toBe('admin');
  });

  it('틀리면 "ID 또는 비밀번호가 틀렸다" 하나만 보이고 비밀번호 칸을 비운다(AC-N6)', async () => {
    mockFetch((url, init) => {
      const k = key(url, init);
      if (k === 'GET /api/v1/session') return UNAUTHORIZED;
      if (k === 'POST /api/v1/session') return { status: 401, body: { type: 'urn:problem:platform.iam.invalid-credentials', title: '틀렸다', status: 401 } };
      return background(url, init);
    });
    render(<App authBypass />);
    const form = await screen.findByRole('form', { name: '로그인' });
    const field = within(form).getByLabelText('비밀번호') as HTMLInputElement;
    fireEvent.change(field, { target: { value: `t-${Date.now()}` } });
    fireEvent.click(within(form).getByRole('button', { name: '로그인' }));
    expect((await within(form).findByRole('alert')).textContent).toBe('ID 또는 비밀번호가 틀렸다');
    expect(field.value).toBe('');
  });

  it('첫 로그인(비밀번호 변경 필요)이면 셸 없이 비밀번호 변경 화면만 열리고, 정책 줄이 입력하면서 바뀐다', async () => {
    let changed = false;
    mockFetch((url, init) => {
      const k = key(url, init);
      if (k === 'GET /api/v1/session') return { status: 200, body: session('superadmin', { must_change_password: changed === false }) };
      if (k === 'PUT /api/v1/session/password') {
        changed = true;
        return { status: 200, body: session('superadmin') };
      }
      if (k === 'GET /api/v1/users') return { status: 200, body: { users: [], page: { has_more: false, next_cursor: null } } };
      return background(url, init);
    });
    render(<App authBypass />);
    expect(await screen.findByRole('heading', { name: '비밀번호를 바꿔야 시작한다' })).toBeTruthy();
    expect(screen.queryByRole('navigation', { name: '경로' })).toBeNull();
    const policy = screen.getByRole('list', { name: '비밀번호 정책' });
    expect(within(policy).getAllByText('✕').length).toBeGreaterThan(0);
    const fresh = `Ab3-${Date.now()}`;
    fireEvent.change(screen.getByLabelText('지금 비밀번호 (1회용·임시 비밀번호)'), { target: { value: `t-${Date.now()}` } });
    fireEvent.change(screen.getByLabelText('새 비밀번호'), { target: { value: fresh } });
    fireEvent.change(screen.getByLabelText('새 비밀번호 한 번 더'), { target: { value: fresh } });
    expect(within(policy).queryAllByText('✕')).toHaveLength(0);
    fireEvent.click(screen.getByRole('button', { name: '바꾸고 시작하기' }));
    await expectMain();
  });

  it('들어간 뒤 401이 오면 화면을 그대로 두고 그 자리에 로그인 창을 띄운다(AF-D7)', async () => {
    let expired = false;
    mockFetch((url, init) => {
      const k = key(url, init);
      if (k === 'GET /api/v1/session') return { status: 200, body: session('admin') };
      if (k === 'GET /api/v1/forwarding/rules' || k === 'GET /api/v1/forwarding/status') return expired ? UNAUTHORIZED : undefined;
      if (k === 'GET /api/v1/device-types' || k === 'GET /api/v1/devices') return { status: 200, body: { device_types: [], devices: [], page: { has_more: false, next_cursor: null } } };
      if (k === 'POST /api/v1/session') {
        expired = false;
        return { status: 200, body: session('admin') };
      }
      return background(url, init);
    });
    render(<App authBypass />);
    await expectMain();
    expired = true;
    act(() => {
      globalThis.location.hash = '#/system/forwarding';
      globalThis.dispatchEvent(new HashChangeEvent('hashchange'));
    });
    const dialog = await screen.findByRole('dialog', { name: '로그인이 끝났다' });
    // 뒤 화면(Forwarding)은 그대로다.
    expect(screen.getByRole('heading', { level: 1 }).textContent).toBe('Forwarding');
    fireEvent.change(within(dialog).getByLabelText('비밀번호'), { target: { value: `t-${Date.now()}` } });
    fireEvent.click(within(dialog).getByRole('button', { name: '다시 로그인' }));
    await waitFor(() => expect(screen.queryByRole('dialog', { name: '로그인이 끝났다' })).toBeNull());
    expect(screen.getByRole('heading', { level: 1 }).textContent).toBe('Forwarding');
  });
});

describe('System › Access — 권한별 메뉴·화면 (§1.2)', () => {
  it('일반 관리자에게는 Users·보안 정책 메뉴가 없고, 주소로 열면 권한 없음이다', async () => {
    mockFetch((url, init) => (key(url, init) === 'GET /api/v1/session' ? { status: 200, body: session('admin') } : background(url, init)));
    globalThis.location.hash = '#/system/access/users';
    render(<App authBypass={false} />);
    expect(await screen.findByRole('status', { name: '권한 없음' })).toBeTruthy();
    expect(screen.getByText(/계정 관리: 최상위 관리자만 한다/)).toBeTruthy();
    expect(screen.queryByRole('link', { name: 'Users' })).toBeNull();
  });

  it('최상위 관리자는 Users 목록을 보고, 계정 추가 패널에서 임시 비밀번호를 한 번 받는다', async () => {
    const users: User[] = [
      {
        id: 'u-100', login_id: 'admin', display_name: 'admin', email: null, kind: 'superadmin', state: 'active', permissions: ['view', 'change', 'export', 'account'],
        must_change_password: false, locked: false, locked_until: null, failed_count: 0, last_login_at: null, last_login_ip: null, password_changed_at: null,
        created_at: '2026-12-01T00:00:00Z', updated_at: null, disabled_at: null,
      },
    ];
    const issued = `x${Math.random().toString(36).slice(2)}`;
    mockFetch((url, init) => {
      const k = key(url, init);
      if (k === 'GET /api/v1/session') return { status: 200, body: session('superadmin') };
      if (k === 'GET /api/v1/users') return { status: 200, body: { users, page: { has_more: false, next_cursor: null } } };
      if (k === 'POST /api/v1/users') {
        const body = JSON.parse(String(init?.body)) as { login_id: string; display_name: string; kind: 'admin' | 'readonly' };
        const user: User = { ...(users[0] as User), id: 'u-200', login_id: body.login_id, display_name: body.display_name, kind: body.kind, must_change_password: true, permissions: ['view', 'change', 'export'] };
        users.push(user);
        return { status: 201, body: { user, temporary_password: issued } };
      }
      return background(url, init);
    });
    globalThis.location.hash = '#/system/access/users';
    render(<App authBypass={false} />);
    // 계정이 최상위 관리자 하나면 다음 할 일을 알린다.
    expect(await screen.findByText(/다음: 관리자 계정을 추가한다/)).toBeTruthy();
    fireEvent.click(screen.getAllByRole('button', { name: '계정 추가' })[0] as HTMLElement);
    const panel = screen.getByRole('complementary', { name: '계정 추가' });
    fireEvent.change(within(panel).getByLabelText('로그인 ID'), { target: { value: 'admin' } });
    expect(within(panel).getByText(/이미 쓴 ID다/)).toBeTruthy();
    fireEvent.change(within(panel).getByLabelText('로그인 ID'), { target: { value: 'park.ops' } });
    fireEvent.change(within(panel).getByLabelText('이름'), { target: { value: 'park.ops' } });
    fireEvent.click(within(panel).getByRole('button', { name: '추가하고 임시 비밀번호 받기' }));
    const secret = await screen.findByRole('complementary', { name: 'park.ops 임시 비밀번호' });
    expect((within(secret).getByLabelText('임시 비밀번호') as HTMLInputElement).value).toBe(issued);
    expect(within(secret).getByText(/닫으면 다시 볼 수 없다/)).toBeTruthy();
  });
});

describe('System › Access › Audit (⑤)', () => {
  const EVENT = {
    id: 'ae-1', seq: 88007, occurred_at: new Date(Date.now() - 3_600_000).toISOString(), action: 'platform:security:write', outcome: 'success',
    actor: { type: 'user', id: 'u-100', source_ip: '10.20.0.15', auth_method: 'session' }, scope: { tenant_id: 0 },
    target: { resource_type: 'security', resource_id: 'settings', name: '보안 정책' },
    change: { before: { session: { idle_minutes: 30 } }, after: { session: { idle_minutes: 20 } }, masked_fields: [] }, request_id: 'r-1',
  };
  const job = (kind: string, state: string, result: unknown) => ({ id: `job-${kind}`, kind, state, created_at: '2026-12-25T00:00:00Z', created_by: 'u-100', result });

  it('분류 칩 건수·전후 패널, 무결성 검사·CSV는 작업을 끝까지 읽는다(개발 모드 StrictMode에서도)', async () => {
    let polls = 0;
    mockFetch((url, init) => {
      const k = key(url, init);
      if (k === 'GET /api/v1/audit-events') return { status: 200, body: { events: [EVENT], page: { has_more: false, next_cursor: null } } };
      if (k === 'POST /api/v1/audit-events/verifications') return { status: 202, body: job('audit.verify', 'running', null) };
      if (k === 'POST /api/v1/audit-events/exports') return { status: 202, body: job('audit.export', 'running', null) };
      if (k === 'GET /api/v1/jobs/job-audit.verify') {
        polls += 1;
        return { status: 200, body: job('audit.verify', 'succeeded', { status: 'intact', checked_events: 13, first_seq: 88004, last_seq: 88016, missing_seqs: [] }) };
      }
      if (k === 'GET /api/v1/jobs/job-audit.export') return { status: 200, body: job('audit.export', 'succeeded', { rows: 1, bytes: 10, truncated: false, download_expires_at: '2027-01-01T00:00:00Z' }) };
      return undefined;
    });
    render(
      <StrictMode>
        <AuditPage />
      </StrictMode>,
    );
    expect(await screen.findByRole('button', { name: /시스템 설정 1/ })).toBeTruthy();
    fireEvent.click(screen.getByText('platform:security:write'));
    const panel = screen.getByRole('complementary', { name: '감사 기록: platform:security:write' });
    expect(within(panel).getByText('session.idle_minutes')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: '무결성 검사' }));
    expect(await screen.findByText(/seq 88,004~88,016 · 13건 · 끊긴 곳·빠진 순번 없음/, undefined, { timeout: 3_000 })).toBeTruthy();
    expect(polls).toBeGreaterThan(0);
    fireEvent.click(screen.getByRole('button', { name: 'CSV 받기' }));
    const ready = await screen.findByRole('link', { name: '준비됨 · 받기' }, { timeout: 3_000 });
    expect(ready.getAttribute('href')).toContain('/api/v1/audit-events/exports/job-audit.export/download');
  });
});

describe('규칙 (access/model.ts)', () => {
  it('개발 우회: 설정값이 앞서고, 없으면 개발 빌드에서만 켠다', () => {
    expect(resolveAuthBypass({ DEV: true })).toBe(true);
    expect(resolveAuthBypass({ DEV: false })).toBe(false);
    expect(resolveAuthBypass({ DEV: true, VITE_AUTH_BYPASS: '0' })).toBe(false);
    // 출시 빌드(DEV 아님)는 켠 값이 남아 있어도 끈다(FX7).
    expect(resolveAuthBypass({ DEV: false, VITE_AUTH_BYPASS: 'true' })).toBe(false);
    expect(resolveAuthBypass({ VITE_AUTH_BYPASS: '1' })).toBe(false);
  });

  it('문 고르기: 세션 → 메인(변경 필요면 비밀번호), 401 → 로그인, 그 밖 → 우회면 메인', () => {
    expect(decideGate({ session: session('admin') }, false)).toBe('main');
    expect(decideGate({ session: session('admin', { must_change_password: true }) }, true)).toBe('password');
    expect(decideGate({ error: new Error('닿지 않음') }, true)).toBe('bypass');
    expect(decideGate({ error: new Error('닿지 않음') }, false)).toBe('login');
  });

  it('비밀번호 정책 줄: 길이·종류·ID·4연속·상한, 재사용은 저장 때', () => {
    const fresh = `Zq7.${'m'.repeat(8)}`;
    expect(passwordAcceptable(passwordChecks(fresh, 'admin', DEFAULT_PASSWORD_POLICY))).toBe(false); // mmmm 4연속
    // 값을 고정한다: 지금 시각을 붙이면 같은 숫자가 4번 이어지는 순간에 정책에 걸려 시험이 흔들린다.
    const ok = passwordChecks(`Zq7.mn58203916`, 'admin', DEFAULT_PASSWORD_POLICY);
    expect(passwordAcceptable(ok)).toBe(true);
    expect(ok.find((check) => check.id === 'history')?.ok).toBeNull();
    expect(passwordChecks(`xadminx58203916`, 'admin', DEFAULT_PASSWORD_POLICY).find((check) => check.id === 'login-id')?.ok).toBe(false);
  });

  it('로그인 ID: 모양·길이·중복(비활성 포함)', () => {
    expect(loginIdProblem('ab', new Set())).toBe('3~64자');
    expect(loginIdProblem('kim sec', new Set())).toMatch(/영문/);
    expect(loginIdProblem('Old.Ops', new Set(['old.ops']))).toMatch(/이미 쓴 ID/);
    expect(loginIdProblem('new.ops', new Set(['old.ops']))).toBeNull();
  });

  it('감사 분류: 로그인·내보내기가 있다(access.md AC-D18) — 로그인은 계정 관리와 따로다', () => {
    expect(auditCategoryOf('platform:session:login')?.label).toBe('로그인');
    expect(auditCategoryOf('logs:event:export')?.label).toBe('내보내기');
    expect(auditCategoryOf('platform:user:manage')?.label).toBe('계정 관리');
    expect(auditActions(new Set(['login', 'export']))).toEqual(['platform:session:*', 'logs:event:export']);
  });

  it('감사 전후: 바뀐 칸 표시, 한 단계 아래는 a.b, 가린 칸은 이름만', () => {
    const rows = auditDiff({ before: { kind: 'admin', session: { idle_minutes: 30 } }, after: { kind: 'readonly', session: { idle_minutes: 30 } }, masked_fields: ['password'] });
    expect(rows.find((row) => row.key === 'kind')?.changed).toBe(true);
    expect(rows.find((row) => row.key === 'session.idle_minutes')?.changed).toBe(false);
    expect(rows.find((row) => row.key === 'password')).toMatchObject({ masked: true, before: null, after: null });
  });

  it('보안 정책: 바뀐 칸만 전 → 후로 센다', () => {
    const saved = { password: { ...DEFAULT_PASSWORD_POLICY }, lockout: { threshold: 5, duration_minutes: 10 }, session: { idle_minutes: 30, max_hours: 12 }, audit: { retention_days: 365 } };
    const draft = { ...saved, lockout: { threshold: 5, duration_minutes: null } };
    expect(policyChanges(saved, draft).map((change) => [change.field.key, change.before, change.after])).toEqual([['lockout.duration_minutes', 10, null]]);
  });
});
