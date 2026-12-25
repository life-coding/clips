/**
 * J16 화면: 보안 관제 탭(숨은 유형 "＋", 머리 숫자, 키 1~9), 값 누르기 → 알약(주소 f, 기록에 쌓지 않음) → 되돌리기,
 * 값 메뉴(오른쪽 누르기), 옆 패널(peek 주소, Esc로 닫기), 탭을 바꾸면 고정하지 않은 알약은 빠지고 📌 알약은 남는다, 고르개 화면.
 * fetch를 대역으로 둔다(AGENTS.md §6).
 */
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ContentBoard, ContentBoardView, ContentWidget } from '@web/api-client';
import { BoardPage } from '../content/BoardPage.tsx';
import { ContentEnvContext, EMPTY_ENV } from '../content/environment.tsx';
import { forgetWidgetData } from '../content/useWidgetData.ts';

const action = (kind: 'filter' | 'exclude' | 'peek' | 'search' | 'open' | 'time_zoom' | 'expand', partial: Record<string, unknown> = {}) => ({
  kind,
  label: null,
  columns: [],
  column: null,
  entity: null,
  drawer: null,
  conditions: [],
  ...partial,
});

const TOP: ContentWidget = {
  id: 'w.top',
  spec_ref: null,
  title: '상위 차단 출발지',
  question: '누가 막히나',
  basis: 'rollup',
  availability: { state: 'available', reasons: [] },
  source: { kind: 'stats', request: { version: 'v0', aggregation: { kind: 'group_by', fields: ['src_ip'], metrics: [{ op: 'count' }], limit: 10 } }, auto_interval: false, compare: 'none' },
  viz: { kind: 'top_table', columns: [{ column: 'src_ip', label: '출발지' }, { column: 'count', label: '건수', unit: 'count' }] },
  drilldown: { target: { screen: 'search' }, pass: [{ column: 'src_ip', to: 'src_ip' }], filter: null, time: 'board' },
  group: 'any',
  interaction: {
    defaults: { value: 'filter', bucket: 'filter', tile: 'search', row: 'filter' },
    actions: [action('filter', { columns: ['src_ip'] }), action('exclude', { columns: ['src_ip'] }), action('peek', { column: 'src_ip', entity: 'ip', drawer: 'entity.ip' }), action('search', { columns: ['src_ip'] })],
  },
};

const COUNT: ContentWidget = {
  ...TOP,
  id: 'w.count',
  title: '고위험',
  source: { kind: 'stats', request: { version: 'v0', aggregation: { kind: 'count' } }, auto_interval: false, compare: 'none' },
  viz: { kind: 'stat', value: { column: 'count' } },
  interaction: { defaults: { value: null, bucket: null, tile: null, row: null }, actions: [] },
};

function view(id: string, label: string, group: ContentBoardView['group'], enabled: boolean, order: number, codes: number[], badge: ContentBoardView['badge'] = null): ContentBoardView {
  return {
    id,
    label,
    group,
    device_types: codes.map((code) => ({ code, name: `T${code}`, display_name: label })),
    order,
    enabled,
    disabled_reason: enabled ? null : 'no_registered_device',
    refresh_s: 0,
    badge,
    layout: { columns: 12, items: [{ widget: 'w.top', x: 0, y: 0, w: 12, h: 4, refresh_s: 0, filter_fields: ['src_ip'] }] },
  };
}

const TABS: ContentBoard = {
  pack_version: 'sha256:test',
  presentation: 'tabs',
  id: 'monitor.security',
  spec_ref: null,
  title: '보안 관제',
  description: null,
  menu: { section: 'monitor', order: 15, label: '보안 관제' },
  device_types: [],
  enabled: true,
  disabled_reason: null,
  device_selector: false,
  time: { default_range: '1h', ranges: ['15m', '1h'], max_range: '24h' },
  refresh_s: 0,
  params: [],
  views: [
    view('overview', '통합', 'integrated', true, 10, []),
    view('firewall', '방화벽', 'device_type', true, 20, [1]),
    view('ips', 'IPS', 'device_type', true, 30, [2], { widget: 'w.count', tone: 'warning', range: '15m', refresh_s: 30 }),
    view('ddos', 'DDoS', 'device_type', false, 40, [4]),
  ],
  filter_fields: [{ field: 'src_ip', type: 'ip', entity: 'ip' }],
  layout: { columns: 12, items: [{ widget: 'w.top', x: 0, y: 0, w: 12, h: 4, refresh_s: 0, filter_fields: ['src_ip'] }] },
  widgets: { 'w.top': TOP, 'w.count': COUNT },
};

const DRAWER: ContentBoard = {
  ...TABS,
  presentation: 'drawer',
  id: 'entity.ip',
  title: 'IP 요약',
  menu: null,
  views: undefined as never,
  time: { default_range: '24h', ranges: ['24h', '7d'], max_range: '7d' },
  params: [{ name: 'ip', label: 'IP', type: 'ip', fields: ['src_ip'], required: true }],
  layout: { columns: 12, items: [{ widget: 'w.count', x: 0, y: 0, w: 12, h: 2, refresh_s: 0 }] },
  widgets: { 'w.count': COUNT },
};
delete (DRAWER as { views?: unknown }).views;

const ENV = {
  ...EMPTY_ENV,
  entities: [{ kind: 'ip', title: 'IP', type: 'ip' as const, fields: ['src_ip', 'dst_ip'], drawer: 'entity.ip', page: 'analysis.target', order: 10 }],
  listed: true,
  entitiesReady: true,
};

interface Call {
  readonly path: string;
  readonly body: Record<string, unknown> | null;
}

function serve(boards: readonly ContentBoard[]): Call[] {
  const calls: Call[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
      const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
      const body = typeof init?.body === 'string' ? (JSON.parse(init.body) as Record<string, unknown>) : null;
      calls.push({ path: url.pathname, body });
      const json = (value: unknown, status = 200): Response =>
        new Response(JSON.stringify(value), { status, headers: { 'Content-Type': 'application/json', 'X-Request-Id': 't' } });
      const board = boards.find((candidate) => url.pathname === `/api/v1/content/boards/${candidate.id}`);
      if (board !== undefined) return json(board);
      if (url.pathname === '/api/v1/stats/query' && body !== null) {
        const ir = body['ir'] as Record<string, unknown>;
        const aggregation = ir['aggregation'] as Record<string, unknown>;
        const meta = { engine: 'clickhouse', engine_default_used: true, took_ms: 3, scanned_rows: 1, returned_rows: 1, truncated: false, request_id: 't', from_rollup: true, rollup_interval: '1m' };
        if (aggregation['kind'] === 'count') return json({ meta, result: { columns: [{ name: 'count', role: 'metric' }], rows: [[5]] } });
        return json({
          meta,
          result: {
            columns: [
              { name: 'src_ip', role: 'dimension' },
              { name: 'count', role: 'metric' },
            ],
            rows: [
              ['203.0.113.45', 12],
              ['192.0.2.142', 3],
            ],
          },
        });
      }
      if (url.pathname === '/api/v1/dictionaries') return json({ dictionaries: [] });
      return json({ type: 'about:blank', title: 'nope', status: 404 }, 404);
    }),
  );
  return calls;
}

function renderTabs() {
  return render(
    <ContentEnvContext.Provider value={ENV}>
      <BoardPage boardId="monitor.security" route={{ base: '/monitor/security' }} />
    </ContentEnvContext.Provider>,
  );
}

const hashQuery = (): URLSearchParams => new URLSearchParams(globalThis.location.hash.split('?')[1] ?? '');

beforeEach(() => {
  forgetWidgetData();
  globalThis.location.hash = '#/monitor/security?range=1h';
});

afterEach(() => {
  vi.unstubAllGlobals();
  globalThis.location.hash = '';
});

describe('보안 관제 탭 (SC2-D15·D16)', () => {
  it('통합이 첫 탭, 장비 없는 유형은 탭이 아니라 "＋ 다른 장비 유형", 머리 숫자(▲ 5), 키 2 = 둘째 탭', async () => {
    serve([TABS]);
    renderTabs();
    const tablist = await screen.findByRole('tablist');
    const tabs = within(tablist).getAllByRole('tab');
    expect(tabs.map((tab) => tab.textContent?.replace(/\s+/g, ' ').trim())).toEqual(['1통합', '2방화벽', expect.stringMatching(/^3IPS/)]);
    expect(tabs[0]?.getAttribute('aria-selected')).toBe('true');
    expect(within(tablist).queryByText('DDoS')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: /다른 장비 유형/ }));
    expect(await screen.findByText(/System › Devices/)).toBeTruthy();
    // 머리 숫자: 고위험 5 (▲ 주의).
    await waitFor(() => expect(within(tabs[2] as HTMLElement).getByText(/주의: 고위험 5/)).toBeTruthy());
    act(() => {
      fireEvent.keyDown(document.body, { key: '2' });
    });
    await waitFor(() => expect(hashQuery().get('tab')).toBe('firewall'));
  });

  it('보기의 유형 거르기(§4.2 7번): 방화벽 탭의 질의에 device_type in (1)', async () => {
    globalThis.location.hash = '#/monitor/security?range=1h&tab=firewall';
    const calls = serve([TABS]);
    renderTabs();
    await screen.findByText('203.0.113.45');
    const ir = calls.find((call) => call.path === '/api/v1/stats/query' && JSON.stringify(call.body).includes('group_by'))?.body?.['ir'] as Record<string, unknown>;
    expect(ir['filter']).toEqual({ op: 'in', field: 'device_type', values: [{ type: 'int64', value: 1 }] });
  });
});

describe('제자리 누르기 (SC2-D19·D20)', () => {
  it('값을 누르면 이동하지 않고 알약이 생긴다(기록에 쌓지 않는 replace) → 질의에 조건 → Ctrl+Z로 되돌린다', async () => {
    const calls = serve([TABS]);
    renderTabs();
    const cell = await screen.findByText('203.0.113.45');
    const entries = globalThis.history.length;
    fireEvent.click(cell.closest('td') as HTMLElement);
    await waitFor(() => expect(hashQuery().getAll('f')).toEqual(['src_ip:eq:203.0.113.45']));
    // 알약은 브라우저 기록에 쌓지 않는다(되돌리기가 맡는다, 짝 문서 §2.5).
    expect(globalThis.history.length).toBe(entries);
    expect(globalThis.location.hash.startsWith('#/monitor/security')).toBe(true);
    expect(await screen.findByRole('toolbar', { name: '화면 필터 알약' })).toBeTruthy();
    await waitFor(() => {
      const last = calls.filter((call) => call.path === '/api/v1/stats/query').at(-1)?.body?.['ir'] as Record<string, unknown>;
      expect(last['filter']).toEqual({ op: 'eq', field: 'src_ip', value: { type: 'ip', value: '203.0.113.45' } });
    });
    expect(screen.getByRole('status').textContent).toContain('필터 추가');
    act(() => {
      fireEvent.keyDown(document.body, { key: 'z', ctrlKey: true });
    });
    await waitFor(() => expect(hashQuery().getAll('f')).toEqual([]));
  });

  it('칸 끝 − 아이콘 = 빼기(≠). 오른쪽 누르기 = 메뉴(role=menu): 이 값만·빼기·상세 보기·검색·값 복사', async () => {
    serve([TABS]);
    renderTabs();
    await screen.findByText('203.0.113.45');
    fireEvent.click(screen.getByRole('button', { name: '이 값 빼기: 203.0.113.45' }));
    await waitFor(() => expect(hashQuery().getAll('f')).toEqual(['src_ip:ne:203.0.113.45']));
    fireEvent.contextMenu(screen.getByText('192.0.2.142').closest('td') as HTMLElement, { clientX: 100, clientY: 100 });
    const menu = await screen.findByRole('menu');
    expect(within(menu).getAllByRole('menuitem').map((item) => item.textContent?.replace(/(Enter|-|i|Ctrl\+누르기)$/, ''))).toEqual([
      '이 값만 보기',
      '이 값 빼기',
      '상세 보기 (IP)',
      '검색에서 열기',
      '새 탭에서 열기',
      '값 복사',
    ]);
    expect(document.activeElement).toBe(within(menu).getAllByRole('menuitem')[0]);
    act(() => {
      fireEvent.keyDown(document, { key: 'Escape' });
    });
    await waitFor(() => expect(screen.queryByRole('menu')).toBeNull());
  });

  it('탭을 바꾸면 고정하지 않은 알약은 빠지고(그 탭에 기억), 📌 알약은 따라온다', async () => {
    globalThis.location.hash = '#/monitor/security?range=1h&f=src_ip%3Aeq%3A10.0.0.1&f=src_ip%3Ane%3A10.0.0.2%3Ap';
    serve([TABS]);
    renderTabs();
    await screen.findByRole('tablist');
    fireEvent.click(screen.getByRole('tab', { name: /방화벽/ }));
    await waitFor(() => expect(hashQuery().get('tab')).toBe('firewall'));
    expect(hashQuery().getAll('f')).toEqual(['src_ip:ne:10.0.0.2:p']);
    fireEvent.click(screen.getByRole('tab', { name: /통합/ }));
    await waitFor(() => expect(hashQuery().get('tab')).toBe('overview'));
    expect(hashQuery().getAll('f')).toEqual(['src_ip:ne:10.0.0.2:p', 'src_ip:eq:10.0.0.1']);
  });
});

describe('옆 패널 (SC2-D21)', () => {
  it('ⓘ → 오른쪽 패널(role=complementary)이 개체 화면을 그리고 주소에 peek, 보던 화면은 그대로. Esc로 닫는다', async () => {
    const calls = serve([TABS, DRAWER]);
    renderTabs();
    await screen.findByText('203.0.113.45');
    fireEvent.click(screen.getByRole('button', { name: '상세 보기: 203.0.113.45' }));
    const drawer = await screen.findByRole('complementary', { name: /IP 203.0.113.45/ });
    expect(hashQuery().get('peek')).toBe('ip:203.0.113.45');
    expect(screen.getByText('192.0.2.142')).toBeTruthy();
    expect(within(drawer).getByRole('link', { name: /전체 화면/ }).getAttribute('href')).toContain('#/analysis/investigate?entity=ip&v=203.0.113.45');
    // 패널 화면은 인자 = 누른 값으로 질의한다.
    await waitFor(() =>
      expect(calls.some((call) => call.path === '/api/v1/stats/query' && JSON.stringify(call.body).includes('"src_ip","value":{"type":"ip","value":"203.0.113.45"}'))).toBe(true),
    );
    act(() => {
      fireEvent.keyDown(document.body, { key: 'Escape' });
    });
    await waitFor(() => expect(screen.queryByRole('complementary')).toBeNull());
    expect(hashQuery().get('peek')).toBeNull();
  });
});

describe('J17: 표 ↑ ↓ = 옆 패널 다음 개체, 옛 이동은 interaction이 없을 때만', () => {
  it('옆 패널이 열린 채 표 행에서 ↓ → 다음 행의 개체로 바꾸고(replace, 스택 안 쌓임) 초점은 표에 남는다', async () => {
    serve([TABS, DRAWER]);
    renderTabs();
    const first = await screen.findByText('203.0.113.45');
    fireEvent.click(screen.getByRole('button', { name: '상세 보기: 203.0.113.45' }));
    await screen.findByRole('complementary', { name: /IP 203.0.113.45/ });
    const entries = globalThis.history.length;
    const row = first.closest('tr') as HTMLElement;
    row.focus();
    fireEvent.keyDown(row, { key: 'ArrowDown' });
    await screen.findByRole('complementary', { name: /IP 192.0.2.142/ });
    expect(hashQuery().get('peek')).toBe('ip:192.0.2.142');
    expect(globalThis.history.length).toBe(entries);
    expect(document.activeElement).toBe(screen.getAllByText('192.0.2.142').map((el) => el.closest('tr')).find((tr) => tr !== null));
    expect(screen.queryByRole('button', { name: '앞 개체로 뒤로' })).toBeNull();
    fireEvent.keyDown(document.activeElement as HTMLElement, { key: 'ArrowUp' });
    await screen.findByRole('complementary', { name: /IP 203.0.113.45/ });
  });

  it('옆 패널이 닫혀 있으면 ↓는 행만 옮긴다', async () => {
    serve([TABS]);
    renderTabs();
    const row = (await screen.findByText('203.0.113.45')).closest('tr') as HTMLElement;
    row.focus();
    fireEvent.keyDown(row, { key: 'ArrowDown' });
    expect(document.activeElement).toBe(screen.getByText('192.0.2.142').closest('tr'));
    expect(hashQuery().get('peek')).toBeNull();
  });

  it('server가 interaction을 주면(동작이 비어도) v1 이동을 하지 않는다. interaction이 없을 때만 이동한다', async () => {
    const quiet: ContentWidget = { ...TOP, drilldown: { target: { board: 'analysis.target' }, pass: [{ column: 'src_ip', to: 'ip' }], filter: null, time: 'board' }, interaction: { defaults: { value: null, bucket: null, tile: null, row: null }, actions: [] } };
    const board = { ...TABS, widgets: { 'w.top': quiet, 'w.count': COUNT } };
    serve([board]);
    const { unmount } = renderTabs();
    fireEvent.click((await screen.findByText('203.0.113.45')).closest('td') as HTMLElement);
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(globalThis.location.hash.startsWith('#/monitor/security')).toBe(true);
    expect(hashQuery().getAll('f')).toEqual([]);
    unmount();
    const legacy = { ...quiet } as Partial<ContentWidget>;
    delete legacy.interaction;
    serve([{ ...TABS, widgets: { 'w.top': legacy as ContentWidget, 'w.count': COUNT } }]);
    renderTabs();
    fireEvent.click((await screen.findByText('203.0.113.45')).closest('tr') as HTMLElement);
    // v1 이동(드릴다운 대상 = 개체 전체 화면 → 조사 화면으로 바뀐다).
    await waitFor(() => expect(globalThis.location.hash).toContain('/analysis/investigate?entity=ip'));
  });
});

describe('Dashboard 보기 (SC2-D17 → J39 T1)', () => {
  it('Dashboard도 보안 관제와 같은 탭 줄 — 오른쪽 위 구분 단추가 없고, ?view=로 보기를 바꾼다', async () => {
    const selector: ContentBoard = { ...TABS, id: 'dashboard.overview', presentation: 'selector', title: 'Overview', menu: { section: 'dashboard', order: 10, label: 'Overview' } };
    globalThis.location.hash = '#/dashboard?view=ips';
    serve([selector]);
    render(
      <ContentEnvContext.Provider value={ENV}>
        <BoardPage boardId="dashboard.overview" route={{ base: '/dashboard' }} />
      </ContentEnvContext.Provider>,
    );
    const list = await screen.findByRole('tablist', { name: 'Overview 탭' });
    expect(screen.queryByRole('group', { name: '장비 유형 보기' })).toBeNull();
    expect(within(list).getByRole('tab', { name: /IPS/ }).getAttribute('aria-selected')).toBe('true');
    expect(screen.getByRole('tabpanel')).toBeTruthy();
    fireEvent.click(within(list).getByRole('tab', { name: /방화벽/ }));
    await waitFor(() => expect(hashQuery().get('view')).toBe('firewall'));
  });
});
