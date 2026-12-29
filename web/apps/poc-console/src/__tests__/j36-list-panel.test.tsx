/**
 * J36: System 목록 화면(Devices·Listeners·Log types)의 "목록 + 오른쪽 상세". 행을 누르면 옆 패널, 그 안에서 수정·저장·취소,
 * 저장하지 않고 닫으면 확인, 검증·저장 오류는 그 칸 아래, 읽기 관리자는 바꾸는 단추가 없다, Log types 상태 타일 제거.
 * 가짜 API를 fetch 자리에 꽂는다 — 네트워크에 붙지 않는다(AGENTS.md §6).
 */
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { Device, DeviceSpec, Listener } from '@web/api-client';
import { DEVICES, DEVICE_STATUS, DEVICE_TYPES, LISTENERS, SNAPSHOT, UNREGISTERED } from './fixtures.ts';
import { DevicesPage } from '../pages/DevicesPage.tsx';
import { ListenersPage } from '../pages/ListenersPage.tsx';
import { OnboardingPage } from '../pages/OnboardingPage.tsx';

type SessionKind = 'admin' | 'readonly';

interface Fake {
  readonly calls: { readonly method: string; readonly path: string; readonly body: unknown }[];
  devices: Device[];
  listeners: Listener[];
  /** 다음 리스너 저장에 줄 거절(한 번). */
  nextListenerProblem: { status: number; body: unknown } | null;
}

const CANDIDATE = {
  id: 'cand-1',
  status: 'new',
  listener: { protocol: 'udp', port: 514 },
  format: 'cef',
  format_confidence: 0.98,
  signature: 'CEF:0|Examplenet|EdgeWall|7.2',
  senders: ['198.51.100.10'],
  sender_count: 1,
  event_count: 182340,
  first_seen: '2026-12-02T08:00:00Z',
  last_seen: '2026-12-03T10:00:00Z',
  suggested_name: null,
  log_type_id: null,
};

/** 표(이름 = aria-label)에서 그 글자가 든 행. J38부터 행 자체가 누르는 자리다(DataTable `onRowSelect`). */
async function rowOf(table: string, text: string | RegExp): Promise<HTMLElement> {
  const grid = await screen.findByRole('table', { name: table });
  return (await within(grid).findByText(text)).closest('tr') as HTMLElement;
}

const LOG_TYPE = {
  id: 'custom-edgewall',
  display_name: 'EdgeWall 트래픽',
  origin: 'user',
  format: 'cef',
  class_uid: 4001,
  class_name: 'Network Activity',
  module_id: null,
  active_version: 1,
  draft_version: 2,
  source: { vendor_name: 'Examplenet', product_name: 'EdgeWall', log_name: null, event_code_from: null },
  updated_at: '2026-12-03T10:00:00Z',
};

function installFake(session: SessionKind, options: { drafts?: boolean } = {}): Fake {
  const fake: Fake = {
    calls: [],
    devices: DEVICES.map((entry) => ({ ...entry })),
    listeners: LISTENERS.listeners.map((entry) => ({ ...entry })),
    nextListenerProblem: null,
  };
  const json = (status: number, body: unknown) =>
    new Response(status === 204 ? null : JSON.stringify(body), { status, headers: { 'Content-Type': status >= 400 ? 'application/problem+json' : 'application/json', 'X-Request-Id': 'test-1' } });
  const logType = options.drafts === false ? { ...LOG_TYPE, draft_version: null } : LOG_TYPE;
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
      const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
      const method = init?.method ?? 'GET';
      const body = init?.body === undefined || init.body === null ? undefined : JSON.parse(String(init.body));
      fake.calls.push({ method, path: url.pathname, body });
      const path = url.pathname;
      if (path === '/api/v1/session') {
        return json(200, {
          user: { id: 'u-1', login_id: session, display_name: session, kind: session },
          permissions: session === 'readonly' ? ['view'] : ['view', 'change', 'export'],
          must_change_password: false,
          kiosk: false,
          expires_at: '2026-12-23T22:00:00Z',
        });
      }
      // 장비 대장
      if (method === 'GET' && path === '/api/v1/devices') return json(200, { devices: fake.devices.filter((entry) => entry.deleted_at === null), page: { next_cursor: null, has_more: false }, revision: 5 });
      const deviceMatch = /^\/api\/v1\/devices\/(\d+)$/.exec(path);
      if (method === 'PUT' && deviceMatch !== null) {
        const target = fake.devices.find((entry) => entry.id === Number(deviceMatch[1]));
        const spec = body as DeviceSpec;
        if (target !== undefined) Object.assign(target, { name: spec.name, match: spec.match ?? {} });
        return json(200, target);
      }
      if (method === 'GET' && path === '/api/v1/devices/unregistered') return json(200, UNREGISTERED);
      if (method === 'GET' && path === '/api/v1/devices/status') return json(200, DEVICE_STATUS);
      if (method === 'GET' && path === '/api/v1/device-types') return json(200, { device_types: DEVICE_TYPES });
      // 리스너
      if (method === 'GET' && path === '/api/v1/ops/listeners') return json(200, { ...LISTENERS, listeners: fake.listeners });
      if (method === 'GET' && path === '/api/v1/ops/pipeline') return json(200, SNAPSHOT);
      const listenerMatch = /^\/api\/v1\/ops\/listeners\/([\w-]+)$/.exec(path);
      if (method === 'PUT' && listenerMatch !== null) {
        if (fake.nextListenerProblem !== null) {
          const problem = fake.nextListenerProblem;
          fake.nextListenerProblem = null;
          return json(problem.status, problem.body);
        }
        const target = fake.listeners.find((entry) => entry.id === listenerMatch[1]);
        if (target !== undefined) Object.assign(target, body as object);
        return json(200, target);
      }
      // 로그 유형
      if (method === 'GET' && path === '/api/v1/ingest/candidates') {
        return json(200, { candidates: [CANDIDATE], page: { next_cursor: null, has_more: false }, counters: { since: '2026-12-03T09:00:00Z', candidate_limit: 1000, candidates_evicted: 0 } });
      }
      if (method === 'GET' && path === '/api/v1/ingest/log-types') return json(200, { log_types: [logType], page: { next_cursor: null, has_more: false } });
      if (method === 'GET' && path === `/api/v1/ingest/log-types/${LOG_TYPE.id}`) return json(200, { log_type: logType, active: null, draft: null });
      if (method === 'GET' && path === `/api/v1/ingest/log-types/${LOG_TYPE.id}/versions`) {
        return json(200, { log_type_id: LOG_TYPE.id, versions: [{ version: 1, state: 'active', created_at: '2026-12-03T10:00:00Z', created_by: 'admin.test', comment: '첫 판', issue_count: 0 }] });
      }
      if (method === 'GET' && path === `/api/v1/ingest/log-types/${LOG_TYPE.id}/activations`) return json(200, { log_type_id: LOG_TYPE.id, activations: [] });
      if (method === 'GET' && path === '/api/v1/ingest/log-types') return json(200, { log_types: [], page: { next_cursor: null, has_more: false } });
      return json(404, { type: 'urn:problem:common.not-found', title: '없다', status: 404 });
    }),
  );
  return fake;
}

let confirmSpy: ReturnType<typeof vi.fn>;

beforeEach(() => {
  confirmSpy = vi.fn(() => true);
  vi.stubGlobal('confirm', confirmSpy);
});

afterEach(() => {
  vi.unstubAllGlobals();
  globalThis.location.hash = '';
});

describe('J36 — System › 장비 옆 패널', () => {
  it('행을 누르면 오른쪽 패널에 상세, 수정·저장하면 PUT 후 같은 패널이 상세로 돌아온다', async () => {
    const fake = installFake('admin');
    globalThis.location.hash = '#/system/devices';
    render(<DevicesPage />);
    const opener = await rowOf('등록 장비', 'hq-fw-01');
    await act(async () => {
      fireEvent.click(opener);
    });
    let panel = screen.getByRole('complementary', { name: '장비 상세: hq-fw-01' });
    expect(within(panel).getByText('출발지 IP')).toBeTruthy();
    // 고른 행 표시(색만이 아니라 aria-current도).
    expect(opener.getAttribute('aria-current')).toBe('true');

    await act(async () => {
      within(panel).getByRole('button', { name: '수정' }).click();
    });
    panel = screen.getByRole('complementary', { name: '장비 수정' });
    fireEvent.change(within(panel).getByLabelText('이름'), { target: { value: 'hq-fw-01b' } });
    await act(async () => {
      within(panel).getByRole('button', { name: '저장' }).click();
    });
    await waitFor(() => expect(fake.calls.some((call) => call.method === 'PUT' && call.path === '/api/v1/devices/1')).toBe(true));
    expect(await screen.findByRole('complementary', { name: '장비 상세: hq-fw-01b' })).toBeTruthy();
    // 저장했으니 묻지 않는다.
    expect(confirmSpy).not.toHaveBeenCalled();
  });

  it('저장하지 않고 닫으면 묻고, 거절하면 패널이 남는다', async () => {
    installFake('admin');
    render(<DevicesPage />);
    const opener = await rowOf('등록 장비', 'hq-fw-01');
    await act(async () => {
      fireEvent.click(opener);
    });
    await act(async () => {
      within(screen.getByRole('complementary', { name: '장비 상세: hq-fw-01' })).getByRole('button', { name: '수정' }).click();
    });
    const panel = screen.getByRole('complementary', { name: '장비 수정' });
    fireEvent.change(within(panel).getByLabelText('이름'), { target: { value: 'changed' } });

    confirmSpy.mockReturnValueOnce(false);
    await act(async () => {
      within(panel).getByRole('button', { name: '닫기' }).click();
    });
    expect(confirmSpy).toHaveBeenCalledTimes(1);
    expect(screen.getByRole('complementary', { name: '장비 수정' })).toBeTruthy();

    // Esc도 같은 길이다. 이번에는 버린다.
    await act(async () => {
      fireEvent.keyDown(window, { key: 'Escape' });
    });
    expect(confirmSpy).toHaveBeenCalledTimes(2);
    expect(screen.queryByRole('complementary', { name: '장비 수정' })).toBeNull();
  });

  it('검증 오류는 그 칸 바로 아래에 보이고 보내지 않는다', async () => {
    const fake = installFake('admin');
    render(<DevicesPage />);
    const add = (await screen.findAllByRole('button', { name: '장비 등록' }))[0]!;
    await act(async () => {
      add.click();
    });
    const panel = screen.getByRole('complementary', { name: '장비 등록' });
    fireEvent.change(within(panel).getByLabelText('이름'), { target: { value: 'new-fw' } });
    fireEvent.change(within(panel).getByLabelText('출발지 IP'), { target: { value: 'not-an-ip' } });
    await act(async () => {
      within(panel).getByRole('button', { name: '등록' }).click();
    });
    const error = within(panel).getByRole('alert');
    expect(error.textContent).toMatch(/IP 주소가 아니다: not-an-ip/);
    // 오류 줄은 출발지 IP 칸의 바로 다음 형제다(폼 끝 목록이 아니다).
    const field = within(panel).getByLabelText('출발지 IP').closest('.ds-field');
    expect(field?.nextElementSibling).toBe(error);
    expect(fake.calls.some((call) => call.method === 'POST' && call.path.startsWith('/api/v1/devices'))).toBe(false);
  });

  it('읽기 관리자는 등록·수정·⋯·이 장비 등록이 없고, 패널은 보기만 한다', async () => {
    installFake('readonly');
    render(<DevicesPage />);
    const opener = await rowOf('등록 장비', 'hq-fw-01');
    // 세션을 읽은 뒤 판정한다.
    await waitFor(() => expect(screen.getByText('10.10.0.31')).toBeTruthy());
    await waitFor(() => expect(screen.queryByRole('button', { name: '장비 등록' })).toBeNull());
    expect(screen.queryByRole('button', { name: 'hq-fw-01 동작' })).toBeNull();
    expect(screen.queryByRole('button', { name: '10.10.0.31 장비 등록' })).toBeNull();
    await act(async () => {
      fireEvent.click(opener);
    });
    const panel = screen.getByRole('complementary', { name: '장비 상세: hq-fw-01' });
    expect(within(panel).queryByRole('button', { name: '수정' })).toBeNull();
    expect(within(panel).queryByRole('button', { name: '삭제' })).toBeNull();
    expect(within(panel).getByText(/읽기 관리자는 장비 설정을 볼 수만 있다/)).toBeTruthy();
  });
});

describe('J36 — System › 리스너 옆 패널', () => {
  it('행의 빈 곳을 눌러도 상세가 열리고, 포트 충돌(409)은 포트 칸 아래에 보인다', async () => {
    const fake = installFake('admin');
    fake.nextListenerProblem = {
      status: 409,
      body: { type: 'urn:problem:data.ops.listener-port-in-use', title: '그 포트에 이미 리스너가 있다', status: 409, detail: 'udp/515는 udp-515가 쓰고 있다.' },
    };
    render(<ListenersPage />);
    const opener = await rowOf('수신 리스너', 'udp-514');
    // 행의 다른 칸(포트)을 눌러도 같은 행이 열린다.
    await act(async () => {
      fireEvent.click(opener.querySelector('td.td--numeric')!);
    });
    let panel = screen.getByRole('complementary', { name: '리스너 상세: udp-514' });
    expect(within(panel).getAllByText('udp/514').length).toBeGreaterThan(0);
    await act(async () => {
      within(panel).getByRole('button', { name: '수정' }).click();
    });
    panel = screen.getByRole('complementary', { name: '리스너 수정' });
    fireEvent.change(within(panel).getByLabelText('포트'), { target: { value: '515' } });
    await act(async () => {
      within(panel).getByRole('button', { name: '저장' }).click();
    });
    const error = await within(panel).findByRole('alert');
    expect(error.textContent).toMatch(/udp-515가 쓰고 있다/);
    expect(within(panel).getByLabelText('포트').closest('.ds-field')?.nextElementSibling).toBe(error);
    // 취소는 상세로 돌아간다(변경이 있으니 묻는다).
    await act(async () => {
      within(panel).getByRole('button', { name: '취소' }).click();
    });
    expect(confirmSpy).toHaveBeenCalledTimes(1);
    expect(screen.getByRole('complementary', { name: '리스너 상세: udp-514' })).toBeTruthy();
  });

  it('읽기 관리자는 리스너 추가·고르기·⋯가 없고, 패널에 바꾸는 단추가 없다', async () => {
    installFake('readonly');
    render(<ListenersPage />);
    const opener = await rowOf('수신 리스너', 'udp-514');
    await waitFor(() => expect(screen.queryByRole('button', { name: '리스너 추가' })).toBeNull());
    expect(screen.queryByRole('checkbox', { name: /고르기/ })).toBeNull();
    expect(screen.queryByRole('button', { name: 'udp/514 동작' })).toBeNull();
    await act(async () => {
      fireEvent.click(opener);
    });
    const panel = screen.getByRole('complementary', { name: '리스너 상세: udp-514' });
    for (const name of ['수정', '중지', '삭제', '테스트 로그']) expect(within(panel).queryByRole('button', { name })).toBeNull();
  });
});

describe('J36 — System › 로그 유형', () => {
  it('상태 타일이 없고(미등록 건수 없음), 초안은 있을 때만 작게, 행을 누르면 옆 패널', async () => {
    installFake('admin');
    globalThis.location.hash = '#/system/ingestion/log-types';
    render(<OnboardingPage />);
    await waitFor(() => expect(screen.getByRole('tab', { name: /미등록 후보 1/ })).toBeTruthy());
    expect(screen.queryByText('미등록 건수')).toBeNull();
    expect(document.querySelector('.ds-stat')).toBeNull();
    expect(await screen.findByText('초안 1')).toBeTruthy();

    await act(async () => {
      fireEvent.click(await rowOf('미등록 후보', 'CEF:0|Examplenet|EdgeWall|7.2'));
    });
    const candidate = screen.getByRole('complementary', { name: '미등록 후보 상세: cand-1' });
    expect(within(candidate).getByRole('link', { name: '매핑 만들기' }).getAttribute('href')).toBe('#/system/ingestion/log-types?c=cand-1');
    expect(within(candidate).getByRole('button', { name: '무시' })).toBeTruthy();

    // 탭을 바꾸면 그 패널은 닫고, 등록된 유형 행을 누르면 그 유형의 상세.
    await act(async () => {
      screen.getByRole('tab', { name: /등록됨/ }).click();
    });
    globalThis.dispatchEvent(new HashChangeEvent('hashchange'));
    const opener = await rowOf('등록된 로그 유형', 'EdgeWall 트래픽');
    expect(screen.queryByRole('complementary', { name: /미등록 후보 상세/ })).toBeNull();
    await act(async () => {
      fireEvent.click(opener);
    });
    const panel = screen.getByRole('complementary', { name: '로그 유형 상세: EdgeWall 트래픽' });
    expect(await within(panel).findByText('첫 판', { exact: false })).toBeTruthy();
    expect(within(panel).getByRole('link', { name: '초안 이어서 편집' }).getAttribute('href')).toBe('#/system/ingestion/log-types?t=custom-edgewall');
  });

  it('초안이 없으면 초안 표시가 없다', async () => {
    installFake('admin', { drafts: false });
    globalThis.location.hash = '#/system/ingestion/log-types';
    render(<OnboardingPage />);
    await waitFor(() => expect(screen.getByRole('tab', { name: /등록됨 1/ })).toBeTruthy());
    expect(screen.queryByText(/^초안 \d/)).toBeNull();
  });

  it('읽기 관리자는 무시·매핑 만들기가 없다', async () => {
    installFake('readonly');
    globalThis.location.hash = '#/system/ingestion/log-types';
    render(<OnboardingPage />);
    const opener = await rowOf('미등록 후보', 'CEF:0|Examplenet|EdgeWall|7.2');
    await waitFor(() => expect(screen.queryByRole('link', { name: '매핑 만들기' })).toBeNull());
    expect(screen.queryByRole('button', { name: '무시' })).toBeNull();
    await act(async () => {
      fireEvent.click(opener);
    });
    const panel = screen.getByRole('complementary', { name: '미등록 후보 상세: cand-1' });
    expect(within(panel).queryByRole('link', { name: '매핑 만들기' })).toBeNull();
    expect(within(panel).queryByRole('button', { name: '무시' })).toBeNull();
  });
});
