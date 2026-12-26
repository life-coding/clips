/**
 * FX11 원본 보관 기간 카드(Monitor › System, spec/openapi/system.yaml §7). 네트워크에 붙지 않는다(AGENTS.md §6).
 *
 * 고정하는 것:
 * - 묶음마다 설정 일수와 실제 보관 일수를 나란히 보이고, 실제가 설정보다 적으면 "설정보다 적음"이다.
 * - 바꾸기는 최상위 관리자에게만 보인다.
 * - 줄이면: 미리 보기(지워질 날·크기) → "지워질 양을 확인했다"를 골라야 적용 → PUT에 confirm_delete: true. 고친 뒤에는 다시 미리 보아야 한다.
 * - 범위 밖 일수는 보내지 않는다.
 */
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { LogRetention, RetentionPreview, RetentionSettings } from '@web/api-client';
import { RetentionCard, draftChanges, previewSummary, retentionState } from '../monitor/RetentionCard.tsx';

interface Reply {
  readonly status: number;
  readonly body?: unknown;
}

function mockFetch(handler: (method: string, path: string, init: RequestInit | undefined) => Reply | undefined): ReturnType<typeof vi.fn> {
  const fn = vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
    const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
    const reply = handler(init?.method ?? 'GET', url.pathname, init);
    if (reply === undefined) throw new Error(`테스트가 모르는 요청이다: ${init?.method ?? 'GET'} ${url.pathname}`);
    return new Response(JSON.stringify(reply.body ?? {}), {
      status: reply.status,
      headers: { 'Content-Type': reply.status >= 400 ? 'application/problem+json' : 'application/json', 'X-Request-Id': 'test-1' },
    });
  });
  vi.stubGlobal('fetch', fn);
  return fn;
}

const row = (group: string, retention: number | null, retained: number | null): LogRetention => ({
  group,
  table: `log_${group}`,
  retention_days: retention,
  default_days: 90,
  oldest_day: retained === null ? null : '2026-11-26',
  retained_days: retained,
  bytes: 1_000_000,
  rows: 10,
});

const SETTINGS: RetentionSettings = {
  measured_at: '2026-12-26T00:00:00Z',
  today: '2026-12-26',
  min_days: 1,
  max_days: 3650,
  logs: [row('threat', 180, 30), row('traffic', 90, 90)],
  rollups: [{ interval: '1m', tables: ['rollup_stats_1m'], retention_days: 30 }],
};

const PREVIEW: RetentionPreview = {
  today: '2026-12-26',
  changes: [{ group: 'traffic', from_days: 90, to_days: 30, keep_from_day: '2026-11-26', delete_days: 60, delete_bytes: 5_000_000, delete_rows: 600 }],
  delete_bytes: 5_000_000,
  delete_rows: 600,
};

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('보관 기간 모델', () => {
  it('실제 < 설정이면 적음, 데이터가 없으면 없음, 설정을 못 읽으면 모름', () => {
    expect(retentionState(row('threat', 180, 30))).toBe('short');
    expect(retentionState(row('traffic', 90, 91))).toBe('ok');
    expect(retentionState(row('raw', 180, null))).toBe('empty');
    expect(retentionState(row('raw', null, 3))).toBe('unknown');
  });

  it('지금과 다른 묶음만 보내고 범위 밖은 오류다', () => {
    expect(draftChanges(SETTINGS, { threat: '180', traffic: '30' })).toEqual({ logs: { traffic: 30 }, errors: [] });
    expect(draftChanges(SETTINGS, { threat: '0', traffic: '3651' }).errors).toEqual(['threat', 'traffic']);
    expect(draftChanges(SETTINGS, { threat: '1.5' }).errors).toEqual(['threat']);
  });

  it('미리 보기 요약은 지울 양을 말한다', () => {
    expect(previewSummary(PREVIEW)).toContain('60일치');
    expect(previewSummary({ ...PREVIEW, changes: [{ ...PREVIEW.changes[0]!, delete_days: 0 }] })).toContain('지워질 날이 없다');
  });
});

describe('보관 기간 카드', () => {
  it('설정과 실제를 보이고, 관리자가 아니면 바꾸기가 없다', async () => {
    mockFetch((method, path) => (method === 'GET' && path === '/api/v1/system/retention' ? { status: 200, body: SETTINGS } : undefined));
    render(<RetentionCard canChange={false} />);
    expect(await screen.findByText('설정보다 적음')).toBeTruthy();
    expect(screen.getByText('180일')).toBeTruthy();
    expect(screen.getByText('30일')).toBeTruthy();
    expect(screen.queryByRole('button', { name: /보관 기간 바꾸기/ })).toBeNull();
  });

  it('줄이기: 미리 보기 → 확인 → confirm_delete로 적용', async () => {
    const puts: unknown[] = [];
    mockFetch((method, path, init) => {
      if (method === 'GET' && path === '/api/v1/system/retention') return { status: 200, body: SETTINGS };
      if (method === 'POST' && path === '/api/v1/system/retention/preview') return { status: 200, body: PREVIEW };
      if (method === 'PUT' && path === '/api/v1/system/retention') {
        puts.push(JSON.parse(String(init?.body)));
        return { status: 200, body: SETTINGS };
      }
      return undefined;
    });
    render(<RetentionCard canChange />);
    fireEvent.click(await screen.findByRole('button', { name: /보관 기간 바꾸기/ }));
    fireEvent.change(screen.getByLabelText('트래픽 새 보관 일수'), { target: { value: '30' } });
    const apply = screen.getByRole('button', { name: '적용' });
    expect((apply as HTMLButtonElement).disabled).toBe(true);
    fireEvent.click(screen.getByRole('button', { name: '미리 보기' }));
    expect(await screen.findByText(/60일치/)).toBeTruthy();
    expect((apply as HTMLButtonElement).disabled).toBe(true);
    fireEvent.click(screen.getByLabelText(/지워질 양을 확인했다/));
    expect((apply as HTMLButtonElement).disabled).toBe(false);
    fireEvent.click(apply);
    await waitFor(() => expect(puts).toEqual([{ logs: { traffic: 30 }, confirm_delete: true }]));
  });

  it('미리 본 뒤 일수를 고치면 다시 미리 보아야 한다', async () => {
    mockFetch((method, path) => {
      if (method === 'GET' && path === '/api/v1/system/retention') return { status: 200, body: SETTINGS };
      if (method === 'POST' && path === '/api/v1/system/retention/preview') return { status: 200, body: PREVIEW };
      return undefined;
    });
    render(<RetentionCard canChange />);
    fireEvent.click(await screen.findByRole('button', { name: /보관 기간 바꾸기/ }));
    fireEvent.change(screen.getByLabelText('트래픽 새 보관 일수'), { target: { value: '30' } });
    fireEvent.click(screen.getByRole('button', { name: '미리 보기' }));
    await screen.findByText(/60일치/);
    fireEvent.change(screen.getByLabelText('트래픽 새 보관 일수'), { target: { value: '20' } });
    expect(screen.queryByText(/60일치/)).toBeNull();
    expect((screen.getByRole('button', { name: '적용' }) as HTMLButtonElement).disabled).toBe(true);
  });
});
