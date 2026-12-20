/**
 * J19(S12 화면, spec/content/README.md §4.29~§4.32 + lead 칩 결정): 되돌아보기 질의 기간·범위 칩·`within_range`, 행 꼬리표(칩·꼬리표 → 행 조건 순서),
 * 사건 띠(점 크기 3단계·묶음·구간 막대·누르기), 카드 장비 유형 칩(지금 보기 유형과 같으면 숨김). fetch 대역(AGENTS.md §6).
 */
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ContentBoard, ContentBoardView, ContentWidget } from '@web/api-client';
import { clusterDots, sizeSteps } from '@web/design-system';
import { BoardPage } from '../content/BoardPage.tsx';
import { ContentEnvContext, EMPTY_ENV } from '../content/environment.tsx';
import { applyTags, tagLabels } from '../content/compute/tags.ts';
import { forgetBaselineCache, lookbackOf } from '../content/execute.ts';
import { applyRowFilter } from '../content/model.ts';
import { forgetWidgetData } from '../content/useWidgetData.ts';
import { sameTypes } from '../content/WidgetView.tsx';

const H = 3_600_000;
const D = 86_400_000;

describe('순수 규칙', () => {
  it('within_range는 화면 기간 [from, to) 안의 시각만, 수 비교는 수만', () => {
    const rows = [{ t: '2026-12-10T00:30:00Z' }, { t: '2026-12-09T00:00:00Z' }, { t: null }, { t: 'x' }];
    const range = { fromMs: Date.parse('2026-12-10T00:00:00Z'), toMs: Date.parse('2026-12-10T01:00:00Z') };
    expect(applyRowFilter(rows, { column: 't', within_range: true }, range)).toEqual([rows[0]]);
    expect(applyRowFilter([{ n: 25 }, { n: 3 }, { n: '30' }], { column: 'n', gte: 20 } as never)).toEqual([{ n: 25 }]);
    expect(lookbackOf({ lookback: '30d' })).toBe(30 * D);
    expect(lookbackOf({ lookback: '2h' })).toBeNull();
  });

  it('꼬리표: 첫 규칙의 값, 없으면 null, 같은 값 = 또는', () => {
    const tags = {
      name: 'kind',
      rules: [
        { value: 'port_scan', label: '포트 스캔', tone: 'warning' as const, when: [{ column: 'ports', gte: 20 }, { column: 'hosts', lte: 3 }] },
        { value: 'wide', label: '넓게', when: [{ column: 'ports', gte: 20 }] },
        { value: 'wide', label: '넓게', when: [{ column: 'hosts', gte: 20 }] },
      ],
    };
    const rows = applyTags([{ ports: 30, hosts: 1 }, { ports: 30, hosts: 9 }, { ports: 1, hosts: 25 }, { ports: 1, hosts: 1 }], tags);
    expect(rows.map((row) => row['kind'])).toEqual(['port_scan', 'wide', 'wide', null]);
    expect(tagLabels(tags).get('wide')).toEqual({ label: '넓게', tone: 'neutral' });
  });

  it('카드 칩: 등록된 칩 유형 = 지금 보기 유형이면 숨김(같음), 통합 보기(유형 없음)는 그린다', () => {
    const chips = [
      { code: 1, registered: true },
      { code: 4, registered: false },
    ];
    expect(sameTypes(chips, [1])).toBe(true);
    expect(sameTypes(chips, [1, 5])).toBe(false);
    expect(sameTypes(chips, undefined)).toBe(false);
  });

  it('점 크기 3단계(⅓·⅔ 분위)와 가까운 점 묶기', () => {
    const size = sizeSteps([1, 2, 3, 4, 5, 6]);
    expect([1, 3, 6].map(size)).toEqual([0, 1, 2]);
    const dots = clusterDots([1, 2, null, 0, 5], (index) => index * 5, () => 0, 14);
    // 0·1번(5px 간격)은 묶이고, 4번은 1번에서 15px라 따로.
    expect(dots.map((dot) => [dot.first, dot.last, dot.total, dot.count])).toEqual([[0, 1, 3, 2], [4, 4, 5, 1]]);
    expect(clusterDots([1, null, 2], (index) => index * 30, () => 0, 14)).toHaveLength(2);
  });
});

const NONE = { defaults: { value: null, bucket: null, tile: null, row: null }, actions: [] };
const META = { engine: 'clickhouse', engine_default_used: true, took_ms: 3, scanned_rows: 1, returned_rows: 1, truncated: false, request_id: 't', from_rollup: true, rollup_interval: '1m' };

function widget(partial: Partial<ContentWidget> & Pick<ContentWidget, 'id' | 'viz' | 'source'>): ContentWidget {
  return { spec_ref: null, title: partial.id, question: 'q', basis: 'rollup', availability: { state: 'available', reasons: [] }, drilldown: null, interaction: NONE, ...partial };
}

const FIRST_SEEN = widget({
  id: 'w.first',
  title: '처음 나온 공격명',
  group: 'any',
  source: {
    kind: 'stats',
    request: { version: 'v0', aggregation: { kind: 'group_by', fields: ['signature'], metrics: [{ op: 'min', field: 'event_time', alias: 'first_seen' }], limit: 50 } },
    auto_interval: false,
    compare: 'none',
    time: { lookback: '30d' } as never,
  },
  viz: { kind: 'top_table', columns: [{ column: 'signature', label: '공격명' }, { column: 'first_seen', label: '처음', unit: 'timestamp' }], row_filter: { column: 'first_seen', within_range: true } },
});

const SCAN = widget({
  id: 'w.scan',
  title: '스캔·훑기',
  group: 'integrated',
  device_types: { source: 'query', items: [{ code: 1, name: 'NGFW', display_name: '방화벽', registered: true }] },
  source: { kind: 'stats', request: { version: 'v0', aggregation: { kind: 'group_by', fields: ['src_ip'], metrics: [{ op: 'count' }], limit: 10 } }, auto_interval: false, compare: 'none' },
  viz: {
    kind: 'top_table',
    columns: [
      { column: 'src_ip', label: '출발지' },
      { column: 'kind', label: '유형' },
    ],
    tags: { name: 'kind', label: '유형', rules: [{ value: 'scan', label: '포트 스캔', tone: 'warning', when: [{ column: 'count', gte: 20 }] }] },
    row_filter: { column: 'kind', in: ['scan'] },
  },
});

const STRIP = widget({
  id: 'w.strip',
  title: '사건 띠',
  group: 'integrated',
  source: { kind: 'stats', request: { version: 'v0', aggregation: { kind: 'time_series', interval: '1h', metrics: [{ op: 'count' }], group_by: ['device_type'], limit: 8 } }, auto_interval: false, compare: 'none' },
  viz: { kind: 'event_strip', lane: 'device_type', value: { column: 'count', unit: 'count' } } as never,
  interaction: { defaults: { value: 'filter', bucket: 'time_zoom', tile: null, row: 'filter' }, actions: [{ kind: 'time_zoom', label: null, columns: [], column: null, entity: null, drawer: null, conditions: [] }] },
});

function view(id: string, group: ContentBoardView['group'], codes: number[], items: string[]): ContentBoardView {
  return {
    id,
    label: id,
    group,
    device_types: codes.map((code) => ({ code, name: `T${code}`, display_name: `유형${code}` })),
    order: id === 'overview' ? 10 : 20,
    enabled: true,
    disabled_reason: null,
    refresh_s: 0,
    badge: null,
    layout: { columns: 12, items: items.map((widgetId, at) => ({ widget: widgetId, x: 0, y: at * 4, w: 12, h: 4, refresh_s: 0, filter_fields: [] })) },
  };
}

function board(): ContentBoard {
  const views = [view('overview', 'integrated', [], ['w.first', 'w.scan', 'w.strip']), view('firewall', 'device_type', [1], ['w.scan'])];
  return {
    pack_version: 't',
    presentation: 'tabs',
    id: 'monitor.security',
    spec_ref: null,
    title: '보안 관제',
    description: null,
    menu: { section: 'monitor', order: 5, label: '보안 관제' },
    device_types: [],
    enabled: true,
    disabled_reason: null,
    device_selector: false,
    time: { default_range: '24h', ranges: ['24h'], max_range: '30d' },
    refresh_s: 0,
    params: [],
    views,
    filter_fields: [],
    layout: views[0]!.layout,
    widgets: { 'w.first': FIRST_SEEN, 'w.scan': SCAN, 'w.strip': STRIP },
  };
}

function serve(): { body: Record<string, unknown> }[] {
  const calls: { body: Record<string, unknown> }[] = [];
  const target = board();
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
      const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
      const json = (value: unknown, status = 200): Response => new Response(JSON.stringify(value), { status, headers: { 'Content-Type': 'application/json', 'X-Request-Id': 't' } });
      if (url.pathname === `/api/v1/content/boards/${target.id}`) return json(target);
      if (url.pathname === '/api/v1/dictionaries') return json({ dictionaries: [] });
      if (url.pathname !== '/api/v1/stats/query') return json({ type: 'about:blank', title: 'nope', status: 404 }, 404);
      const body = JSON.parse(String(init?.body)) as Record<string, unknown>;
      calls.push({ body });
      const ir = body['ir'] as Record<string, unknown>;
      const aggregation = ir['aggregation'] as Record<string, unknown>;
      const range = ir['time_range'] as { from: string; to: string };
      if (aggregation['kind'] === 'time_series') {
        const from = Math.ceil(Date.parse(range.from) / H) * H;
        return json({
          meta: META,
          result: {
            columns: [{ name: 'bucket_start', role: 'time' }, { name: 'device_type', role: 'dimension' }, { name: 'count', role: 'metric' }],
            rows: [
              [new Date(from + 2 * H).toISOString(), 1, 3],
              [new Date(from + 2 * H).toISOString(), 4, 30],
              [new Date(from + 10 * H).toISOString(), 1, 12],
            ],
          },
        });
      }
      const fields = aggregation['fields'] as string[];
      if (fields[0] === 'signature') {
        return json({
          meta: META,
          result: {
            columns: [{ name: 'signature', role: 'dimension' }, { name: 'first_seen', role: 'metric' }],
            rows: [
              ['NEW-SIG', new Date(Date.now() - 2 * H).toISOString()],
              ['OLD-SIG', new Date(Date.now() - 20 * D).toISOString()],
            ],
          },
        });
      }
      return json({ meta: META, result: { columns: [{ name: 'src_ip', role: 'dimension' }, { name: 'count', role: 'metric' }], rows: [['10.0.0.1', 25], ['10.0.0.2', 3]] } });
    }),
  );
  return calls;
}

function renderBoard() {
  return render(
    <ContentEnvContext.Provider value={{ ...EMPTY_ENV, listed: true, entitiesReady: true }}>
      <BoardPage boardId="monitor.security" route={{ base: '/monitor/security' }} />
    </ContentEnvContext.Provider>,
  );
}

beforeEach(() => {
  forgetWidgetData();
  forgetBaselineCache();
  globalThis.location.hash = '#/monitor/security?range=24h';
});

afterEach(() => {
  vi.unstubAllGlobals();
  globalThis.location.hash = '';
});

describe('S12 화면', () => {
  it('되돌아보기: 질의 기간 30일, 범위 칩 "지난 30일 중 처음", 처음 본 시각이 화면 기간 안인 행만', async () => {
    const calls = serve();
    renderBoard();
    expect(await screen.findByText('NEW-SIG')).toBeTruthy();
    expect(screen.queryByText('OLD-SIG')).toBeNull();
    expect(screen.getByText('지난 30일 중 처음')).toBeTruthy();
    const first = calls.find((call) => JSON.stringify(call.body).includes('"signature"'))?.body['ir'] as { time_range: { from: string; to: string } };
    expect(Date.parse(first.time_range.to) - Date.parse(first.time_range.from)).toBe(30 * D);
  });

  it('꼬리표 칩(색 + 글자), 꼬리표 → 행 조건 순서, 통합 보기의 카드 칩', async () => {
    serve();
    renderBoard();
    const card = await screen.findByRole('region', { name: '스캔·훑기' });
    expect(await within(card).findByText('포트 스캔')).toBeTruthy();
    expect(within(card).queryByText('10.0.0.2')).toBeNull();
    expect(within(card).getByText('방화벽')).toBeTruthy();
  });

  it('유형 탭에서 카드 칩이 보기 유형과 같으면 숨긴다', async () => {
    globalThis.location.hash = '#/monitor/security?range=24h&tab=firewall';
    serve();
    renderBoard();
    const card = await screen.findByRole('region', { name: '스캔·훑기' });
    await within(card).findByText('포트 스캔');
    expect(within(card).queryByText('방화벽')).toBeNull();
  });

  it('사건 띠: 줄마다 점, 크기·값을 이름에, 점을 누르면 그 버킷으로 기간 좁히기', async () => {
    serve();
    renderBoard();
    const card = await screen.findByRole('region', { name: '사건 띠' });
    const dots = await within(card).findAllByRole('button', { name: /· \d+건?$|· \d+$/ });
    expect(dots.length).toBe(3);
    fireEvent.click(dots[0] as HTMLElement);
    await waitFor(() => expect(new URLSearchParams(globalThis.location.hash.split('?')[1]).get('from')).not.toBeNull());
  });
});
