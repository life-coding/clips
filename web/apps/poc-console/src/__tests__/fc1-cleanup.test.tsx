/**
 * FC1 화면 쪽: 유형 탭 알람 위젯이 탭 유형 코드를 `device_type_code`로 보낸다(사용자 룰 알람도 나오게), T7 "로그 없음 — 수신 설정으로" 판정과
 * 안내. fetch 대역 — 네트워크에 기대지 않는다(AGENTS.md §6). 칸 단위 기본값 되돌리기 규칙은 j41-alert-settings.test.tsx가 본다.
 */
import { render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { ContentBoard } from '@web/api-client';
import { ContentCatalog } from '../../../../mock-server/src/content.ts';
import { QueryQueue } from '../content/queue.ts';
import { loadWidgetData } from '../content/useWidgetData.ts';
import { tabTypeCodes } from '../content/views.ts';
import { NoLogsNotice, noLogsYet } from '../content/NoLogsNotice.tsx';

afterEach(() => {
  vi.unstubAllGlobals();
});

function stubFetch(reply: (url: URL) => unknown): URL[] {
  const seen: URL[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string | URL | Request) => {
      const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
      seen.push(url);
      return new Response(JSON.stringify(reply(url)), { status: 200, headers: { 'Content-Type': 'application/json' } });
    }),
  );
  return seen;
}

describe('유형 탭 알람 위젯 (spec/content README §4.35, FC1)', () => {
  const catalog = new ContentCatalog();
  const context = { registeredTypeCodes: new Set(Array.from({ length: 64 }, (_, at) => at)), unavailable: new Set<string>() };

  it('방화벽 탭의 알람 위젯은 룰 없이 탭 유형 코드만 보낸다', async () => {
    const board = catalog.get('monitor.firewall', context) as unknown as ContentBoard;
    const widget = board.widgets['fw.open_alerts'];
    expect(widget).toBeDefined();
    const codes = tabTypeCodes(board);
    expect(codes).not.toBeNull();
    const seen = stubFetch(() => ({ alerts: [], page: { has_more: false, next_cursor: null } }));
    await loadWidgetData(
      {
        widget: widget as NonNullable<typeof widget>,
        board,
        state: { range: { kind: 'relative', text: '24h' }, device: null, params: {} },
        conditions: { device: null, params: new Map() },
        blocked: false,
        refreshSeconds: 0,
        queue: new QueryQueue(),
        reloadToken: 0,
        paramFields: undefined,
        maxBuckets: 360,
        slot: { typeNode: null, typeCodes: codes, inputPills: {}, inputParamFields: {} },
      },
      new AbortController().signal,
    );
    const alerts = seen.filter((url) => url.pathname === '/api/v1/alerts');
    expect(alerts).toHaveLength(1);
    expect(alerts[0]?.searchParams.getAll('device_type_code')).toEqual((codes ?? []).map(String));
    expect(alerts[0]?.searchParams.has('rule_id')).toBe(false);
  });
});

describe('T7 "로그 없음" (docs/ui/type-tabs.md)', () => {
  it('판정: 장비가 있고 모두 never일 때만 — unknown·stale·장비 없음·잘린 목록은 아니다', () => {
    expect(noLogsYet([{ state: 'never' }, { state: 'never' }], false)).toBe(true);
    expect(noLogsYet([{ state: 'never' }, { state: 'stale' }], false)).toBe(false);
    expect(noLogsYet([{ state: 'unknown' }], false)).toBe(false);
    expect(noLogsYet([], false)).toBe(false);
    expect(noLogsYet([{ state: 'never' }], true)).toBe(false);
  });

  it('안내는 수신 설정(Listeners)으로 잇고, 유형 코드를 장비 상태 API에 넣는다', async () => {
    const seen = stubFetch(() => ({
      collected_at: '2026-12-25T00:00:00Z',
      stale_after_seconds: 300,
      devices: [{ device_id: 1, name: 'hq-fw-01', device_type_code: 1, state: 'never', eps: null, last_received_at: null, last_received_date: null }],
      page: { has_more: false, next_cursor: null },
    }));
    render(<NoLogsNotice codes={[1]} label="방화벽" />);
    const link = await screen.findByRole('link', { name: '수신 설정으로' });
    expect(link.getAttribute('href')).toBe('#/system/ingestion/listeners');
    expect(screen.getByRole('status').textContent).toContain('방화벽 장비는 등록됐지만 아직 받은 로그가 없다');
    expect(seen[0]?.pathname).toBe('/api/v1/devices/status');
    expect(seen[0]?.searchParams.getAll('device_type_code')).toEqual(['1']);
  });

  it('받은 장비가 있으면 그리지 않는다', async () => {
    const seen = stubFetch(() => ({
      collected_at: '2026-12-25T00:00:00Z',
      stale_after_seconds: 300,
      devices: [{ device_id: 1, name: 'hq-fw-01', device_type_code: 1, state: 'receiving', eps: 10, last_received_at: '2026-12-25T00:00:00Z', last_received_date: '2026-12-25' }],
      page: { has_more: false, next_cursor: null },
    }));
    const { container } = render(<NoLogsNotice codes={[1]} label="방화벽" />);
    await waitFor(() => expect(seen).toHaveLength(1));
    expect(container.textContent).toBe('');
  });
});
