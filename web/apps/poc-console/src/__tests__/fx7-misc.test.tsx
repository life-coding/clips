/**
 * FX7 기타 동작: 보고서 직접 지정 입력이 렌더마다 지워지지 않고, 원본 내보내기는 엔진까지 멱등 키에 넣고 없어진 작업은 더 묻지 않는다.
 * fetch는 대역이다(AGENTS.md §6).
 */
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ReportRange } from '../content/ReportRange.tsx';
import { App } from '../App.tsx';
import { startOfDay as alertStartOfDay } from '../alerts/model.ts';
import { startOfDay as baselineStartOfDay } from '../content/compute/baseline.ts';
import { learnSystemTimeZone, resetSystemTimeZone, systemTimeZone } from '../content/report.ts';
import { ExportButton } from '../search/ExportButton.tsx';
import { AuthGate } from '../access/AuthGate.tsx';
import { setSearchOwner } from '../search/owner.ts';
import { RECENT_STORAGE_KEY, readRecent, rememberSearch } from '../search/recent.ts';
import { defaultState } from '../search/state.ts';
import { createTab, loadTabs, saveTabs, singleTabModel } from '../search/tabs.ts';

afterEach(() => {
  vi.useRealTimers();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

describe('보고서 직접 지정', () => {
  it('상대 기간에서 직접 지정 칸에 치는 중 화면이 다시 그려져도(시간이 흘러도) 친 값이 남는다', () => {
    const onChange = vi.fn();
    const range = { kind: 'relative', text: '7d' } as const;
    const { rerender } = render(<ReportRange range={range} fallback="last_week" maxRange="90d" onChange={onChange} />);
    fireEvent.click(screen.getByRole('button', { name: '직접 지정' }));
    const from = screen.getByLabelText('시작 날') as HTMLInputElement;
    fireEvent.change(from, { target: { value: '2026-12-01' } });
    const later = Date.now() + 5_000;
    vi.spyOn(Date, 'now').mockReturnValue(later);
    rerender(<ReportRange range={range} fallback="last_week" maxRange="90d" onChange={onChange} />);
    expect((screen.getByLabelText('시작 날') as HTMLInputElement).value).toBe('2026-12-01');
  });
});

interface ExportCalls {
  readonly keys: (string | null)[];
  gets: number;
}

function serveExport(jobState: 'succeeded' | 'running', getStatus = 200): ExportCalls {
  const calls: ExportCalls = { keys: [], gets: 0 };
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
      const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
      const json = (value: unknown, status = 200): Response =>
        new Response(JSON.stringify(value), { status, headers: { 'Content-Type': status >= 400 ? 'application/problem+json' : 'application/json' } });
      // 끝나지 않은 작업은 result가 null이다(jobs.yaml).
      const job = { id: 'job-1', kind: 'logs.export', state: jobState, created_at: '2026-12-26T00:00:00Z', created_by: 'u-1', progress: { done: 0, unit: 'bytes' }, result: null };
      if (url.pathname === '/api/v1/logs/export' && init?.method === 'POST') {
        calls.keys.push(new Headers(init.headers).get('Idempotency-Key'));
        return json(job, 202);
      }
      if (url.pathname === '/api/v1/jobs/job-1') {
        calls.gets += 1;
        return getStatus === 200 ? json(job) : json({ type: 'urn:problem:common.not-found', title: '없음', status: getStatus }, getStatus);
      }
      if (url.pathname === '/api/v1/logs/export/estimate') return json({ bytes: null, rows: null, over_limit: false, reason: 'unknown' });
      return json({ type: 'about:blank', title: 'nope', status: 404 }, 404);
    }),
  );
  return calls;
}

const RANGE = { from: '2026-12-20T00:00:00Z', to: '2026-12-21T00:00:00Z' } as const;

describe('원본 내보내기', () => {
  it('엔진만 바꿔 다시 내보내면 새 멱등 키를 쓴다(앞 작업이 돌아오지 않게)', async () => {
    const calls = serveExport('succeeded');
    const { rerender } = render(<ExportButton dsl="action = drop" timeRange={RANGE} engine="clickhouse" />);
    fireEvent.click(screen.getByRole('button', { name: /내보내기/ }));
    fireEvent.click(await screen.findByRole('button', { name: '내보내기 시작' }));
    await waitFor(() => expect(calls.keys).toHaveLength(1));
    fireEvent.click(await screen.findByRole('button', { name: '새로 내보내기' }));
    rerender(<ExportButton dsl="action = drop" timeRange={RANGE} engine="lucene" />);
    fireEvent.click(await screen.findByRole('button', { name: '내보내기 시작' }));
    await waitFor(() => expect(calls.keys).toHaveLength(2));
    expect(calls.keys[0]).not.toBeNull();
    expect(calls.keys[1]).not.toBe(calls.keys[0]);
  });

  it('작업이 없어지면(404) 상태를 더 묻지 않는다', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const calls = serveExport('running', 404);
    render(<ExportButton dsl="" timeRange={RANGE} />);
    fireEvent.click(screen.getByRole('button', { name: /내보내기/ }));
    fireEvent.click(await screen.findByRole('button', { name: '내보내기 시작' }));
    await screen.findByText('취소');
    await act(async () => {
      await vi.advanceTimersByTimeAsync(1_100);
    });
    await waitFor(() => expect(calls.gets).toBe(1));
    await act(async () => {
      await vi.advanceTimersByTimeAsync(5_000);
    });
    expect(calls.gets).toBe(1);
  });
});

describe('검색 기록은 사용자마다', () => {
  afterEach(() => {
    setSearchOwner(null);
    globalThis.localStorage.clear();
  });

  it('주인이 바뀌면 앞 사용자의 최근 검색·탭이 보이지 않고, 사용자 구분 없는 옛 기록은 지운다', () => {
    globalThis.localStorage.setItem(RECENT_STORAGE_KEY, JSON.stringify([{ at: 1, label: '옛 기록', state: 'q=x' }]));
    setSearchOwner('u-101');
    expect(globalThis.localStorage.getItem(RECENT_STORAGE_KEY)).toBeNull();
    rememberSearch({ ...defaultState({ from: '2026-12-01T00:00:00.000Z', to: '2026-12-01T01:00:00.000Z' }), dsl: 'src_ip = "198.51.100.7"' });
    saveTabs(singleTabModel(createTab({ ...defaultState({ from: '2026-12-01T00:00:00.000Z', to: '2026-12-01T01:00:00.000Z' }), dsl: 'user = "kim"' })));
    expect(readRecent()).toHaveLength(1);
    setSearchOwner('u-102');
    expect(readRecent()).toEqual([]);
    expect(loadTabs()).toBeNull();
    setSearchOwner('u-101');
    expect(readRecent()[0]?.label).toContain('198.51.100.7');
    expect(loadTabs()?.tabs[0]?.state.dsl).toBe('user = "kim"');
  });

  it('로그아웃하면 그 사용자의 검색 기록을 지운다', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: string | URL | Request) => {
        const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
        if (url.pathname === '/api/v1/session') {
          return new Response(
            JSON.stringify({
              user: { id: 'u-101', login_id: 'kim', display_name: 'kim', email: null, kind: 'admin' },
              permissions: ['view', 'change', 'export'],
              must_change_password: false,
              password_expires_at: null,
              kiosk: false,
              expires_at: '2026-12-31T00:00:00Z',
              idle_timeout_seconds: null,
            }),
            { status: 200, headers: { 'Content-Type': 'application/json' } },
          );
        }
        if (url.pathname === '/api/v1/session/logout' || url.pathname === '/api/v1/auth/logout') return new Response(null, { status: 204 });
        return new Response(JSON.stringify({ type: 'about:blank', title: 'x', status: 404 }), { status: 404, headers: { 'Content-Type': 'application/problem+json' } });
      }),
    );
    render(<AuthGate>{(auth) => <button type="button" onClick={auth.logout}>나가기</button>}</AuthGate>);
    const out = await screen.findByRole('button', { name: '나가기' });
    rememberSearch({ ...defaultState({ from: '2026-12-01T00:00:00.000Z', to: '2026-12-01T01:00:00.000Z' }), dsl: 'src_ip = "198.51.100.7"' });
    const keys = (): string[] => Object.keys(globalThis.localStorage).filter((key) => key.startsWith(RECENT_STORAGE_KEY));
    expect(keys()).toEqual([`${RECENT_STORAGE_KEY}:u:u-101`]);
    fireEvent.click(out);
    expect(keys()).toEqual([]);
    expect(readRecent()).toEqual([]);
  });
});

describe('시스템 시간대', () => {
  afterEach(() => resetSystemTimeZone());

  it('알람 "오늘"의 날 경계는 브라우저가 아니라 시스템 시간대다', () => {
    learnSystemTimeZone('Pacific/Kiritimati'); // UTC+14 — 테스트 기계의 시간대와 겹치지 않는다
    const noonUtc = Date.parse('2026-12-21T12:00:00Z'); // 그곳은 12-22 02:00
    expect(new Date(alertStartOfDay(noonUtc)).toISOString()).toBe('2026-12-21T10:00:00.000Z');
    expect(new Date(baselineStartOfDay(noonUtc)).toISOString()).toBe('2026-12-21T10:00:00.000Z');
  });

  it('앱을 열면 /system/info로 시스템 시간대를 한 번 받는다(보고서 화면을 들르지 않아도)', async () => {
    const calls: string[] = [];
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: string | URL | Request) => {
        const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
        calls.push(url.pathname);
        if (url.pathname === '/api/v1/system/info') {
          return new Response(JSON.stringify({ time_zone: { id: 'Pacific/Kiritimati', utc_offset: '+14:00' } }), { status: 200, headers: { 'Content-Type': 'application/json' } });
        }
        throw new Error('네트워크 없음');
      }),
    );
    globalThis.location.hash = '#/monitor/devices';
    render(<App authBypass />);
    await waitFor(() => expect(systemTimeZone()).toBe('Pacific/Kiritimati'));
    expect(calls.filter((path) => path === '/api/v1/system/info')).toHaveLength(1);
    globalThis.location.hash = '';
  });
});
