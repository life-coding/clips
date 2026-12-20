import { describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor, fireEvent } from '@testing-library/react';
import { takeTokenFromLocation, loadToken, saveToken } from '../auth.ts';
import { request, setUnauthorizedHandler, type StoredCountResult } from '../api.ts';
import { App } from '../App.tsx';
import { VerifyResult } from '../screens/HistoryScreen.tsx';

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
}

const info = {
  version: 'test', listen: '127.0.0.1:8090', remote: false, tls: 'none', allow_targets: [], data_dir_writable: true,
  query_configured: false, builtin_schema: { source: 'file', modules: 117 },
  limits: { max_body_bytes: 1048576, max_targets: 16, max_mix: 64, max_steps: 64, max_fields: 256, max_enum_values: 4096, max_eps: 10000000, max_preview_lines: 50 },
};
const catalog = { generators: [{ kind: 'fixed', label: '고정값' }], formats: ['csv'], headers: ['none'], dictionaries: [], device_types: [{ code: 1, name: 'NGFW' }] };

describe('토큰', () => {
  it('주소의 #token=을 저장하고 주소에서 지운다', () => {
    const replace = vi.fn();
    const loc = { hash: '#token=dev-not-a-real-token', pathname: '/', search: '' } as Location;  // gitleaks:allow — 명백한 가짜 값
    const tok = takeTokenFromLocation(loc, { replaceState: replace } as unknown as History);
    expect(tok).toBe('dev-not-a-real-token');
    expect(loadToken()).toBe('dev-not-a-real-token');
    expect(replace).toHaveBeenCalledWith(null, '', '/#/run');
  });

  it('요청마다 Bearer 머리를 싣고 쿠키는 싣지 않는다. 401이면 토큰을 지운다', async () => {
    saveToken('dev-not-a-real-token');
    const fetchMock = vi.spyOn(globalThis, 'fetch').mockResolvedValueOnce(jsonResponse({ ok: 1 }));
    await request('GET', '/info');
    const init = fetchMock.mock.calls[0]?.[1] as RequestInit;
    expect((init.headers as Record<string, string>)['Authorization']).toBe('Bearer dev-not-a-real-token');
    expect(init.credentials).toBe('omit');

    const onUnauth = vi.fn();
    setUnauthorizedHandler(onUnauth);
    fetchMock.mockResolvedValueOnce(jsonResponse({ type: 'urn:problem:common.unauthorized', detail: 'x' }, 401));
    await expect(request('GET', '/info')).rejects.toThrow('x');
    expect(onUnauth).toHaveBeenCalled();
    expect(loadToken()).toBeNull();
  });
});

describe('셸', () => {
  it('토큰이 없으면 입력 화면을 보인다', () => {
    render(<App />);
    expect(screen.getByLabelText('접근 토큰')).toBeTruthy();
  });

  it('토큰이 있으면 정보·목록을 받아 실행 화면을 연다', async () => {
    saveToken('dev-not-a-real-token');
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = String(input);
      if (url.endsWith('/info')) return jsonResponse(info);
      if (url.endsWith('/catalog')) return jsonResponse(catalog);
      if (url.includes('/runs/current')) {
        return jsonResponse({
          state: 'running', seq: 3, run_id: 'run-1', scenario_name: '단계', seed: 7, started_at: '2026-12-06T00:00:00Z',
          elapsed_seconds: 3, planned_seconds: 10, target_eps: 5000, error: null,
          step: { index: 1, count: 3, eps: 5000, label: null, remaining_seconds: 2, warmup: false },
          totals: { eps: 4990, sent_events: 12000, sent_bytes: 6000000, send_errors: 0, failed_events: 0, behind_events: 10 },
          targets: [{ name: 'sink', protocol: 'tcp', address: '127.0.0.1:5515', conn_state: 'connected', connections: 1, eps: 4990, sent_events: 12000 }],
          modules: [{ template: 'builtin:traffic_allow', module_id: 2101, sent_events: 12000, eps: 4990 }],
          samples: [
            { seq: 1, t: '2026-12-06T00:00:01Z', eps: 1000, target_eps: 1000 },
            { seq: 2, t: '2026-12-06T00:00:02Z', eps: 4990, target_eps: 5000 },
          ],
        });
      }
      if (url.endsWith('/scenarios')) return jsonResponse({ items: [{ id: 'steps', name: '단계', rate_mode: 'steps', targets: 1, mix: 1 }] });
      return jsonResponse({ items: [] });
    });
    render(<App />);
    await waitFor(() => expect(screen.getByText('연결됨')).toBeTruthy());
    expect(screen.getByText('단계 2/3')).toBeTruthy();
    expect(screen.getByRole('button', { name: '정지' })).toBeTruthy();
    expect(screen.getByText('builtin:traffic_allow'.replace('builtin:', ''))).toBeTruthy();
  });
});

describe('저장 건수 대조 결과', () => {
  it('장비 미등록은 유실이 아니라 셀 수 없음으로 보이고 등록 단계를 펼친다', () => {
    const res: StoredCountResult = {
      verdict: 'unverifiable', unverifiable_reason: 'sender_unregistered', sent: 1000, stored: null, loss_ratio: null,
      unregistered_in_window: 1000, time_range: { field: 'recv_time', from: '2026-12-06T00:00:00Z', to: '2026-12-06T00:01:00Z' },
      registration: { source_ips: ['127.0.0.2'], device_ids: [9001], steps: ['1. 정한다', '2. 대장에 넣는다'] },
      checked_at: '2026-12-06T00:02:00Z', notes: [],
    };
    render(<VerifyResult res={res} />);
    expect(screen.getByText('셀 수 없음')).toBeTruthy();
    expect(screen.queryByText('유실')).toBeNull();
    expect(screen.getByText(/유실로 보지 않는다/)).toBeTruthy();
    expect(screen.getByText('127.0.0.2')).toBeTruthy();
    expect(screen.getByText('대장에 넣는다')).toBeTruthy();
  });

  it('유실은 유실률과 함께 보인다', () => {
    render(<VerifyResult res={{ verdict: 'loss', sent: 1000, stored: 990, loss_ratio: 0.01, time_range: { from: 'a', to: 'b' }, checked_at: 'c', notes: [] } as StoredCountResult} />);
    expect(screen.getByText('유실')).toBeTruthy();
    expect(screen.getByText(/유실률 1\.000%/)).toBeTruthy();
  });
});

describe('입력 화면', () => {
  it('입력한 토큰을 저장한다', async () => {
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => jsonResponse(String(input).endsWith('/info') ? info : catalog));
    render(<App />);
    fireEvent.change(screen.getByLabelText('접근 토큰'), { target: { value: 'dev-not-a-real-token' } });
    fireEvent.click(screen.getByRole('button', { name: '들어가기' }));
    await waitFor(() => expect(loadToken()).toBe('dev-not-a-real-token'));
  });
});
