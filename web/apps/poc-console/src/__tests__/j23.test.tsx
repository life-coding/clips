/**
 * J23 화면: 시계열 끌어 고르기 → 기간 좁히기(되돌리기 Ctrl+Z), 같은 격자 시계열 십자선 맞추기, 단계 잇기 "근거"(행 표 + 검색),
 * 옆 패널 안 표에서 연 개체의 앞뒤 넘기기(‹ › · 제목에서 ↑ ↓), 관제 화면 탭 순환(켬·간격 기억·만지면 멈춤). fetch 대역(AGENTS.md §6).
 */
import { act, fireEvent, render, renderHook, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ContentBoard, ContentBoardView, ContentWidget } from '@web/api-client';
import { BoardPage } from '../content/BoardPage.tsx';
import { ContentEnvContext, EMPTY_ENV } from '../content/environment.tsx';
import { PAUSE_MS, forgetRotateSettings, nextViewId, readRotateSetting, useTabRotation, type RotateSetting } from '../content/rotation.ts';
import { forgetWidgetData } from '../content/useWidgetData.ts';

const H = 3_600_000;

const action = (kind: 'filter' | 'exclude' | 'peek' | 'search' | 'open' | 'time_zoom' | 'expand', partial: Record<string, unknown> = {}) => ({ kind, label: null, columns: [], column: null, entity: null, drawer: null, conditions: [], ...partial });
const META = { engine: 'clickhouse', engine_default_used: true, took_ms: 3, scanned_rows: 1, returned_rows: 1, truncated: false, request_id: 't', from_rollup: true, rollup_interval: '1h' };

function widget(partial: Partial<ContentWidget> & Pick<ContentWidget, 'id' | 'viz' | 'source'>): ContentWidget {
  return {
    spec_ref: null,
    title: partial.id,
    question: 'q',
    basis: 'rollup',
    availability: { state: 'available', reasons: [] },
    drilldown: null,
    group: 'any',
    interaction: { defaults: { value: 'filter', bucket: 'time_zoom', tile: null, row: 'filter' }, actions: [action('filter', { columns: ['src_ip'] }), action('time_zoom')] },
    ...partial,
  };
}

const series = (id: string, title: string) =>
  widget({
    id,
    title,
    source: { kind: 'stats', request: { version: 'v0', aggregation: { kind: 'time_series', interval: '1h', metrics: [{ op: 'count' }] } }, auto_interval: false, compare: 'none' },
    viz: { kind: 'line', measures: [{ column: 'count' }] } as never,
  });

const TOP = widget({
  id: 'w.top',
  title: '상위 출발지',
  source: { kind: 'stats', request: { version: 'v0', aggregation: { kind: 'group_by', fields: ['src_ip'], metrics: [{ op: 'count' }], limit: 10 } }, auto_interval: false, compare: 'none' },
  viz: { kind: 'top_table', columns: [{ column: 'src_ip', label: '출발지' }, { column: 'count', label: '건수', unit: 'count' }] },
  interaction: {
    defaults: { value: 'filter', bucket: null, tile: null, row: 'filter' },
    actions: [action('filter', { columns: ['src_ip'] }), action('peek', { column: 'src_ip', entity: 'ip', drawer: 'entity.ip' })],
  },
});

const PEERS = widget({
  id: 'w.peers',
  title: '상대 IP',
  source: { kind: 'stats', request: { version: 'v0', aggregation: { kind: 'group_by', fields: ['dst_ip'], metrics: [{ op: 'count' }], limit: 10 } }, auto_interval: false, compare: 'none' },
  viz: { kind: 'top_table', columns: [{ column: 'dst_ip', label: '상대' }, { column: 'count', label: '건수', unit: 'count' }] },
  interaction: { defaults: { value: 'peek', bucket: null, tile: null, row: 'peek' }, actions: [action('peek', { column: 'dst_ip', entity: 'ip', drawer: 'entity.ip' })] },
});

const CHAIN = widget({
  id: 'w.chain',
  title: '단계 잇기',
  source: {
    kind: 'stats',
    request: {
      version: 'v0',
      filter: { op: 'eq', field: 'action', value: { type: 'string', value: 'deny' } },
      aggregation: {
        kind: 'group_by',
        fields: ['category'],
        metrics: [{ op: 'min', field: 'event_time', alias: 'first_seen' }, { op: 'max', field: 'event_time', alias: 'last_seen' }, { op: 'count' }],
        limit: 10,
      },
    },
    auto_interval: false,
    compare: 'none',
  },
  viz: {
    kind: 'chain',
    stages: [
      { id: 'recon', label: '정찰', where: [{ column: 'category', equals: 'traffic' }], first: 'first_seen', last: 'last_seen', count: 'count' },
      { id: 'attempt', label: '공격 시도', where: [{ column: 'category', equals: 'threat' }], first: 'first_seen', last: 'last_seen', count: 'count' },
    ],
  } as never,
  interaction: { defaults: { value: null, bucket: null, tile: null, row: null }, actions: [] },
});

function view(id: string, label: string, order: number, items: string[]): ContentBoardView {
  return {
    id,
    label,
    group: id === 'overview' ? 'integrated' : 'device_type',
    device_types: id === 'overview' ? [] : [{ code: order, name: `T${order}`, display_name: label }],
    order,
    enabled: true,
    disabled_reason: null,
    refresh_s: 0,
    badge: null,
    layout: { columns: 12, items: items.map((w, at) => ({ widget: w, x: 0, y: at * 4, w: 12, h: 4, refresh_s: 0, filter_fields: ['src_ip'] })) },
  };
}

const TABS: ContentBoard = {
  pack_version: 't',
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
  time: { default_range: '24h', ranges: ['24h'], max_range: '30d' },
  refresh_s: 0,
  params: [],
  views: [view('overview', '통합', 10, ['w.a', 'w.b', 'w.top']), view('firewall', '방화벽', 20, ['w.top']), view('ips', 'IPS', 30, ['w.top'])],
  filter_fields: [{ field: 'src_ip', type: 'ip', entity: 'ip' }],
  layout: { columns: 12, items: [] },
  widgets: { 'w.a': series('w.a', '차단 추이'), 'w.b': series('w.b', '탐지 추이'), 'w.top': TOP },
};

const DRAWER: ContentBoard = {
  ...TABS,
  presentation: 'drawer',
  id: 'entity.ip',
  title: 'IP 요약',
  menu: null,
  time: { default_range: '24h', ranges: ['24h'], max_range: '7d' },
  params: [{ name: 'ip', label: 'IP', type: 'ip', fields: ['src_ip', 'dst_ip'], required: true }],
  filter_fields: [{ field: 'src_ip', type: 'ip', entity: 'ip' }],
  layout: {
    columns: 12,
    items: [
      { widget: 'w.peers', x: 0, y: 0, w: 12, h: 4, refresh_s: 0, filter_fields: [] },
      { widget: 'w.chain', x: 0, y: 4, w: 12, h: 3, refresh_s: 0, filter_fields: [] },
    ],
  },
  widgets: { 'w.peers': PEERS, 'w.chain': CHAIN },
};
delete (DRAWER as { views?: unknown }).views;

const ENV = {
  ...EMPTY_ENV,
  entities: [{ kind: 'ip', title: 'IP', type: 'ip' as const, fields: ['src_ip', 'dst_ip'], drawer: 'entity.ip', page: 'analysis.target', order: 10 }],
  listed: true,
  entitiesReady: true,
};

function serve(): void {
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
      const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
      const json = (value: unknown, status = 200): Response => new Response(JSON.stringify(value), { status, headers: { 'Content-Type': 'application/json', 'X-Request-Id': 't' } });
      for (const board of [TABS, DRAWER]) if (url.pathname === `/api/v1/content/boards/${board.id}`) return json(board);
      if (url.pathname === '/api/v1/dictionaries') return json({ dictionaries: [] });
      if (url.pathname !== '/api/v1/stats/query') return json({ type: 'about:blank', title: 'nope', status: 404 }, 404);
      const ir = (JSON.parse(String(init?.body)) as { ir: { aggregation: { kind: string; fields?: string[] }; time_range: { from: string } } }).ir;
      if (ir.aggregation.kind === 'time_series') {
        const from = Math.ceil(Date.parse(ir.time_range.from) / H) * H;
        return json({
          meta: META,
          result: { columns: [{ name: 'bucket_start', role: 'time' }, { name: 'count', role: 'metric' }], rows: [0, 1, 2, 3, 4, 5].map((at) => [new Date(from + at * H).toISOString(), at + 1]) },
        });
      }
      const field = ir.aggregation.fields?.[0];
      if (field === 'category') {
        const t = (hours: number) => new Date(Date.parse(ir.time_range.from) + hours * H).toISOString();
        return json({
          meta: META,
          result: {
            columns: [{ name: 'category', role: 'dimension' }, { name: 'first_seen', role: 'metric' }, { name: 'last_seen', role: 'metric' }, { name: 'count', role: 'metric' }],
            rows: [['traffic', t(2), t(3), 40], ['threat', t(4), t(5), 3]],
          },
        });
      }
      const rows = field === 'dst_ip' ? [['10.0.0.1', 9], ['10.0.0.2', 5], ['10.0.0.3', 1]] : [['203.0.113.45', 12], ['192.0.2.142', 3]];
      return json({ meta: META, result: { columns: [{ name: field ?? 'x', role: 'dimension' }, { name: 'count', role: 'metric' }], rows } });
    }),
  );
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
  forgetRotateSettings();
  globalThis.location.hash = '#/monitor/security?range=24h';
});

afterEach(() => {
  vi.useRealTimers();
  vi.unstubAllGlobals();
  globalThis.location.hash = '';
});

async function openDrawer(): Promise<HTMLElement> {
  await screen.findByText('203.0.113.45');
  fireEvent.click(screen.getAllByRole('button', { name: '상세 보기: 203.0.113.45' })[0] as HTMLElement);
  return screen.findByRole('complementary', { name: /IP 203.0.113.45/ });
}

describe('시계열 (J23)', () => {
  it('끌어서 고르면 그 구간으로 기간 좁히기(from·to), Ctrl+Z로 되돌린다', async () => {
    serve();
    renderTabs();
    const card = await screen.findByRole('region', { name: '차단 추이' });
    await waitFor(() => expect(card.querySelectorAll('.ds-viz__hit').length).toBeGreaterThan(5));
    const hits = card.querySelectorAll('.ds-viz__hit');
    fireEvent.mouseDown(hits[2] as Element, { button: 0 });
    fireEvent.mouseMove(hits[4] as Element);
    act(() => {
      fireEvent.mouseUp(hits[4] as Element);
    });
    await waitFor(() => expect(hashQuery().get('from')).not.toBeNull());
    const from = Date.parse(hashQuery().get('from') ?? '');
    const to = Date.parse(hashQuery().get('to') ?? '');
    // 버킷 세 개(2·3·4번째) = 3시간.
    expect(to - from).toBe(3 * H);
    act(() => {
      fireEvent.keyDown(document.body, { key: 'z', ctrlKey: true });
    });
    await waitFor(() => expect(hashQuery().get('from')).toBeNull());
    expect(hashQuery().get('range')).toBe('24h');
  });

  it('한 그림에 올리면 같은 격자의 다른 시계열이 같은 시각에 옅은 선(메아리)을 긋는다', async () => {
    serve();
    renderTabs();
    const a = await screen.findByRole('region', { name: '차단 추이' });
    const b = await screen.findByRole('region', { name: '탐지 추이' });
    await waitFor(() => expect(b.querySelectorAll('.ds-viz__hit').length).toBeGreaterThan(5));
    fireEvent.mouseMove(a.querySelectorAll('.ds-viz__hit')[3] as Element);
    expect(b.querySelector('[data-testid="crosshair-echo"]')).not.toBeNull();
    expect(a.querySelector('[data-testid="crosshair-echo"]')).toBeNull();
  });
});

describe('옆 패널 (J23)', () => {
  it('패널 안 표에서 연 개체: ‹ 1/3 › 와 제목에서 ↓ ↑ 로 그 표의 앞뒤 행 개체로 넘긴다(쌓지 않음)', async () => {
    serve();
    renderTabs();
    const drawer = await openDrawer();
    await within(drawer).findByText('10.0.0.1');
    fireEvent.click(within(drawer).getByRole('button', { name: '상세 보기: 10.0.0.1' }));
    const nested = await screen.findByRole('complementary', { name: /IP 10.0.0.1/ });
    expect(within(nested).getByText('1/3')).toBeTruthy();
    expect((within(nested).getByRole('button', { name: '앞 행 개체 (↑)' }) as HTMLButtonElement).disabled).toBe(true);
    const heading = nested.querySelector('.cb-drawer__title') as HTMLElement;
    fireEvent.keyDown(heading, { key: 'ArrowDown' });
    const second = await screen.findByRole('complementary', { name: /IP 10.0.0.2/ });
    expect(hashQuery().get('peek')).toBe('ip:10.0.0.2');
    expect(within(second).getByText('2/3')).toBeTruthy();
    fireEvent.click(within(second).getByRole('button', { name: '뒤 행 개체 (↓)' }));
    await screen.findByRole('complementary', { name: /IP 10.0.0.3/ });
    fireEvent.keyDown(screen.getByRole('complementary').querySelector('.cb-drawer__title') as HTMLElement, { key: 'ArrowUp' });
    await screen.findByRole('complementary', { name: /IP 10.0.0.2/ });
    // 넘기기는 쌓지 않는다 — ‹ 뒤로는 처음 연 개체(203.0.113.45)로.
    fireEvent.click(screen.getByRole('button', { name: '앞 개체로 뒤로' }));
    await screen.findByRole('complementary', { name: /IP 203.0.113.45/ });
  });

  it('단계 잇기 "근거": 그 단계가 셈에 넣은 행 표와 검색 링크(단계 조건 + 기간 [처음, 마지막])', async () => {
    serve();
    renderTabs();
    const drawer = await openDrawer();
    const chain = await within(drawer).findByRole('region', { name: '단계 잇기' });
    const why = await within(chain).findByRole('button', { name: '② 공격 시도 근거 보기' });
    fireEvent.click(why);
    expect(why.getAttribute('aria-expanded')).toBe('true');
    const evidence = within(chain).getByRole('region', { name: '공격 시도 근거' });
    expect(within(evidence).getByText('threat')).toBeTruthy();
    expect(within(evidence).queryByText('traffic')).toBeNull();
    const link = within(evidence).getByRole('link', { name: /검색에서 원본 보기/ });
    const href = link.getAttribute('href') ?? '';
    expect(href.startsWith('#/search?')).toBe(true);
    const state = JSON.parse(new URLSearchParams(href.split('?')[1]).get('s') ?? '{}') as { q?: string; t?: { from: string; to: string } };
    // 단계 질의의 펼친 조건 + 기간 [처음, 마지막 + 1초).
    expect(state.q).toBe('action = "deny"');
    expect(Date.parse(state.t?.to ?? '') - Date.parse(state.t?.from ?? '')).toBe(H + 1000);
    fireEvent.click(why);
    expect(within(chain).queryByRole('region', { name: '공격 시도 근거' })).toBeNull();
  });
});

describe('관제 화면 탭 순환 (J23, SC2-D12)', () => {
  it('다음 탭은 보이는 순서대로, 끝에서 처음. 탭이 하나면 없음', () => {
    expect(nextViewId(['a', 'b', 'c'], 'c')).toBe('a');
    expect(nextViewId(['a', 'b'], 'a')).toBe('b');
    expect(nextViewId(['a'], 'a')).toBeNull();
  });

  it('켠 간격마다 넘기고, 만지면 1분 멈추고, 패널이 열려 있으면 돌지 않는다', () => {
    vi.useFakeTimers();
    const onRotate = vi.fn();
    const setting: RotateSetting = { on: true, seconds: 30 };
    const { result, rerender } = renderHook((props: { busy: boolean; current: string }) => useTabRotation({ setting, shown: ['a', 'b'], current: props.current, busy: props.busy, onRotate }), {
      initialProps: { busy: false, current: 'a' },
    });
    act(() => {
      vi.advanceTimersByTime(31_000);
    });
    expect(onRotate).toHaveBeenLastCalledWith('b');
    rerender({ busy: false, current: 'b' });
    act(() => {
      globalThis.dispatchEvent(new Event('pointerdown'));
    });
    expect(result.current).not.toBeNull();
    act(() => {
      vi.advanceTimersByTime(PAUSE_MS - 1000);
    });
    expect(onRotate).toHaveBeenCalledTimes(1);
    act(() => {
      vi.advanceTimersByTime(2000);
    });
    expect(result.current).toBeNull();
    rerender({ busy: true, current: 'b' });
    act(() => {
      vi.advanceTimersByTime(60_000);
    });
    expect(onRotate).toHaveBeenCalledTimes(1);
    rerender({ busy: false, current: 'b' });
    act(() => {
      vi.advanceTimersByTime(1000);
    });
    expect(onRotate).toHaveBeenLastCalledWith('a');
  });

  it('탭 화면에 "순환" 단추(aria-pressed) — 켜면 간격 고르개, 이 브라우저에 기억', async () => {
    serve();
    renderTabs();
    const toggle = await screen.findByRole('button', { name: '순환' });
    expect(toggle.getAttribute('aria-pressed')).toBe('false');
    fireEvent.click(toggle);
    expect(toggle.getAttribute('aria-pressed')).toBe('true');
    fireEvent.change(screen.getByRole('combobox', { name: '탭 순환 간격' }), { target: { value: '120' } });
    expect(readRotateSetting('monitor.security')).toEqual({ on: true, seconds: 120 });
  });
});
