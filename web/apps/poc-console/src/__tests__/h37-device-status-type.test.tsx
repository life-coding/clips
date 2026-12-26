/**
 * H37: 장비 상태 원천도 보기의 장비 유형(spec/content/README.md §4.2 7번)을 받는다 — API 인자 `device_type_code`.
 * 방화벽 보기에서 IPS 장비의 끊김이 보이지 않고, `global` 자리·통합 보기는 모든 유형을 묻는다.
 * fetch를 대역으로 둔다(AGENTS.md §6). 대역은 server처럼 `device_type_code`로 거른다.
 */
import { render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ContentBoard, ContentBoardView, ContentWidget } from '@web/api-client';
import { BoardPage } from '../content/BoardPage.tsx';
import { ContentEnvContext, EMPTY_ENV } from '../content/environment.tsx';
import { forgetWidgetData } from '../content/useWidgetData.ts';

const DOWN: ContentWidget = {
  id: 'dashboard.disconnected_devices',
  spec_ref: 'D11',
  title: '수신이 끊긴 장비',
  question: '로그가 안 오는 장비가 있나?',
  basis: null,
  availability: { state: 'available', reasons: [] },
  source: { kind: 'device_status', query: { state: 'stale', limit: 20 } },
  viz: { kind: 'list', columns: [{ column: 'name', label: '장비' }] },
  drilldown: null,
  group: 'any',
  interaction: { defaults: { value: null, bucket: null, tile: null, row: null }, actions: [] },
};

function view(id: string, label: string, group: ContentBoardView['group'], order: number, codes: number[], global: boolean): ContentBoardView {
  return {
    id,
    label,
    group,
    device_types: codes.map((code) => ({ code, name: `T${code}`, display_name: label })),
    order,
    enabled: true,
    disabled_reason: null,
    refresh_s: 0,
    badge: null,
    layout: { columns: 12, items: [{ widget: DOWN.id, x: 8, y: 0, w: 4, h: 1, refresh_s: 0, ...(global ? { global: true } : {}) }] },
  };
}

const BOARD: ContentBoard = {
  pack_version: 'sha256:test',
  presentation: 'selector',
  id: 'dashboard.overview',
  spec_ref: null,
  title: '대시보드',
  description: null,
  menu: { section: 'dashboard', order: 10, label: '대시보드' },
  device_types: [],
  enabled: true,
  disabled_reason: null,
  device_selector: false,
  time: { default_range: '24h', ranges: ['24h'], max_range: '24h' },
  refresh_s: 0,
  params: [],
  views: [
    view('all', '전체', 'integrated', 10, [], true),
    view('firewall', '방화벽', 'device_type', 20, [1], false),
    // global 자리는 유형 보기에서도 모든 유형(§4.16).
    view('ips', 'IPS', 'device_type', 30, [5], true),
  ],
  filter_fields: [],
  layout: { columns: 12, items: [{ widget: DOWN.id, x: 8, y: 0, w: 4, h: 1, refresh_s: 0, global: true }] },
  widgets: { [DOWN.id]: DOWN },
};

const DEVICES = [
  { device_id: 1, name: 'fw-hq', device_type_code: 1, state: 'stale', eps: 0, last_received_at: null, last_received_date: null },
  { device_id: 2, name: 'ips-edge', device_type_code: 5, state: 'stale', eps: 0, last_received_at: null, last_received_date: null },
];

function serve(): URL[] {
  const calls: URL[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string | URL | Request) => {
      const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
      const json = (value: unknown, status = 200): Response =>
        new Response(JSON.stringify(value), { status, headers: { 'Content-Type': 'application/json', 'X-Request-Id': 't' } });
      if (url.pathname === `/api/v1/content/boards/${BOARD.id}`) return json(BOARD);
      if (url.pathname === '/api/v1/devices/status') {
        calls.push(url);
        const codes = url.searchParams.getAll('device_type_code').map(Number);
        const devices = DEVICES.filter((device) => codes.length === 0 || codes.includes(device.device_type_code));
        return json({ collected_at: '2026-12-23T00:00:00Z', stale_after_seconds: 300, history_available: true, devices, page: { has_more: false, next_cursor: null } });
      }
      if (url.pathname === '/api/v1/dictionaries') return json({ dictionaries: [] });
      return json({ type: 'about:blank', title: 'nope', status: 404 }, 404);
    }),
  );
  return calls;
}

function renderBoard() {
  return render(
    <ContentEnvContext.Provider value={{ ...EMPTY_ENV, listed: true, entitiesReady: true }}>
      <BoardPage boardId="dashboard.overview" route={{ base: '/dashboard' }} />
    </ContentEnvContext.Provider>,
  );
}

beforeEach(() => {
  forgetWidgetData();
});

afterEach(() => {
  vi.unstubAllGlobals();
  globalThis.location.hash = '';
});

describe('H37: 유형 보기의 수신 끊긴 장비', () => {
  it('방화벽 보기는 device_type_code=1만 묻고 IPS 장비의 끊김이 보이지 않는다', async () => {
    globalThis.location.hash = '#/dashboard?range=24h&view=firewall';
    const calls = serve();
    renderBoard();
    await screen.findByText('fw-hq');
    expect(screen.queryByText('ips-edge')).toBeNull();
    // 위젯 원천의 요청만(state=stale). 장비 이름 사전(R3-11)은 모든 장비를 한 번 묻는다 — 유형으로 거르지 않는다.
    const widgetCalls = calls.filter((url) => url.searchParams.has('state'));
    expect(widgetCalls.map((url) => url.searchParams.getAll('device_type_code'))).toEqual([['1']]);
  });

  it.each(['all', 'ips'])('%s 보기(통합 또는 global 자리)는 유형 인자 없이 모든 장비', async (id) => {
    globalThis.location.hash = `#/dashboard?range=24h&view=${id}`;
    const calls = serve();
    renderBoard();
    await screen.findByText('fw-hq');
    expect(screen.getByText('ips-edge')).toBeTruthy();
    await waitFor(() => expect(calls.length).toBeGreaterThan(0));
    for (const url of calls) expect(url.searchParams.getAll('device_type_code')).toEqual([]);
  });
});
