/**
 * J20(S13 화면, spec/ir/README.md §3.2·§3.3, docs/plan/tasks/S13.md "J"): 근사 백분위 칸 이름 " (근사)"·머리 "근사" 칩(말풍선 "근사(±1% 순위)"),
 * 원천 attacks 시계열의 이름 없는 count = "시작한 공격 수". fetch 대역(AGENTS.md §6).
 */
import { render, screen, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ContentBoard, ContentBoardView, ContentWidget, Viz } from '@web/api-client';
import { APPROX_TITLE, ATTACK_STARTS_LABEL, hasApproximate, relabelViz, widgetQueryFacts } from '../content/approx.ts';
import { BoardPage } from '../content/BoardPage.tsx';
import { ContentEnvContext, EMPTY_ENV } from '../content/environment.tsx';
import { forgetBaselineCache } from '../content/execute.ts';
import { forgetWidgetData } from '../content/useWidgetData.ts';

const NONE = { defaults: { value: null, bucket: null, tile: null, row: null }, actions: [] };
const META = { engine: 'clickhouse', engine_default_used: true, took_ms: 3, scanned_rows: 1, returned_rows: 1, truncated: false, request_id: 't', from_rollup: true, rollup_interval: '1m' };

function widget(partial: Partial<ContentWidget> & Pick<ContentWidget, 'id' | 'viz' | 'source'>): ContentWidget {
  return { spec_ref: null, title: partial.id, question: 'q', basis: 'rollup', availability: { state: 'available', reasons: [] }, drilldown: null, interaction: NONE, ...partial };
}

const P95 = widget({
  id: 'w.p95',
  title: '세션 바이트 분포',
  group: 'any',
  source: {
    kind: 'stats',
    request: {
      version: 'v0',
      aggregation: {
        kind: 'group_by',
        fields: ['src_ip'],
        metrics: [{ op: 'count' }, { op: 'percentile', field: 'bytes', p: 95 }, { op: 'percentile', field: 'bytes', p: 50, approximate: false, alias: 'median' }],
        limit: 10,
      },
    },
    auto_interval: false,
    compare: 'none',
  },
  viz: {
    kind: 'top_table',
    columns: [
      { column: 'src_ip', label: '출발지' },
      { column: 'p95_bytes', unit: 'bytes' },
      { column: 'median', label: '중앙값', unit: 'bytes' },
    ],
  },
});

const ATTACKS = widget({
  id: 'w.attacks',
  title: '공격 추이',
  group: 'any',
  source: {
    kind: 'stats',
    request: { version: 'v0', source: 'attacks', aggregation: { kind: 'time_series', interval: '1h', metrics: [{ op: 'count' }] } },
    auto_interval: false,
    compare: 'none',
  },
  viz: { kind: 'line', measures: [{ column: 'count' }] } as never,
});

describe('순수 규칙', () => {
  it('근사 칸: percentile 기본 근사(기본 이름 p<p>_<field>), approximate:false·다른 지표는 그대로', () => {
    const facts = widgetQueryFacts(P95);
    expect([...(facts.get('main')?.approx ?? [])]).toEqual(['p95_bytes']);
    expect(hasApproximate(facts)).toBe(true);
    const viz = relabelViz(P95.viz as unknown as Viz, facts) as unknown as { columns: { column: string; label?: string }[] };
    expect(viz.columns.map((column) => column.label)).toEqual(['출발지', 'p95_bytes (근사)', '중앙값']);
    // 원본 설정은 바꾸지 않는다, 두 번 고쳐도 한 번만 붙는다.
    expect((P95.viz as { columns: { label?: string }[] }).columns[1]?.label).toBeUndefined();
    const twice = relabelViz(viz as unknown as Viz, facts) as unknown as { columns: { label?: string }[] };
    expect(twice.columns[1]?.label).toBe('p95_bytes (근사)');
    expect(APPROX_TITLE).toBe('근사(±1% 순위)');
  });

  it('attacks 시계열: 이름 없는 count = "시작한 공격 수", 이름이 있거나 다른 원천이면 그대로, 보조 질의(input)는 그 질의로', () => {
    const facts = widgetQueryFacts(ATTACKS);
    const viz = relabelViz(ATTACKS.viz as unknown as Viz, facts) as unknown as { measures: { label?: string }[] };
    expect(viz.measures[0]?.label).toBe(ATTACK_STARTS_LABEL);
    const named = { kind: 'line', measures: [{ column: 'count', label: '공격' }] } as unknown as Viz;
    expect(relabelViz(named, facts)).toBe(named);
    const logs = widget({ ...ATTACKS, id: 'w.logs', source: { ...ATTACKS.source, request: { version: 'v0', aggregation: { kind: 'time_series', interval: '1d', metrics: [{ op: 'count' }] } } } as never });
    expect(relabelViz(logs.viz as unknown as Viz, widgetQueryFacts(logs))).toBe(logs.viz);
    const layered = widget({
      id: 'w.layers',
      source: {
        kind: 'stats',
        request: { version: 'v0', aggregation: { kind: 'time_series', interval: '1h', metrics: [{ op: 'count' }] } },
        inputs: [{ id: 'atk', kind: 'stats', request: { version: 'v0', source: 'attacks', aggregation: { kind: 'time_series', interval: '1h', metrics: [{ op: 'count' }] } } }],
        auto_interval: false,
        compare: 'none',
      } as never,
      viz: { kind: 'layers', layers: [{ chart: { kind: 'line', measures: [{ column: 'count' }] } }, { input: 'atk', chart: { kind: 'line', measures: [{ column: 'count' }] } }] } as never,
    });
    const out = relabelViz(layered.viz as unknown as Viz, widgetQueryFacts(layered)) as unknown as { layers: { chart: { measures: { label?: string }[] } }[] };
    expect(out.layers.map((layer) => layer.chart.measures[0]?.label)).toEqual([undefined, ATTACK_STARTS_LABEL]);
  });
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
  const views = [view('overview', 'integrated', [], ['w.p95', 'w.attacks'])];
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
    widgets: { 'w.p95': P95, 'w.attacks': ATTACKS },
  };
}

function serve(): void {
  const target = board();
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
      const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
      const json = (value: unknown, status = 200): Response => new Response(JSON.stringify(value), { status, headers: { 'Content-Type': 'application/json', 'X-Request-Id': 't' } });
      if (url.pathname === `/api/v1/content/boards/${target.id}`) return json(target);
      if (url.pathname === '/api/v1/dictionaries') return json({ dictionaries: [] });
      if (url.pathname !== '/api/v1/stats/query') return json({ type: 'about:blank', title: 'nope', status: 404 }, 404);
      const ir = (JSON.parse(String(init?.body)) as { ir: { aggregation: { kind: string }; time_range: { from: string } } }).ir;
      if (ir.aggregation.kind === 'time_series') {
        const at = new Date((Math.ceil(Date.parse(ir.time_range.from) / 3_600_000) + 2) * 3_600_000).toISOString();
        return json({ meta: META, result: { columns: [{ name: 'bucket_start', role: 'time' }, { name: 'count', role: 'metric' }], rows: [[at, 4]] } });
      }
      return json({
        meta: META,
        result: {
          columns: [
            { name: 'src_ip', role: 'dimension' },
            { name: 'count', role: 'metric' },
            { name: 'p95_bytes', role: 'metric', approximate: true },
            { name: 'median', role: 'metric' },
          ],
          rows: [['10.0.0.1', 5, 9000, 1200]],
        },
      });
    }),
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

describe('S13 화면', () => {
  it('근사 백분위: 표 머리 "p95_bytes (근사)", 카드 머리 "근사" 칩(말풍선 ±1% 순위), 정확한 칸은 그대로', async () => {
    serve();
    render(
      <ContentEnvContext.Provider value={{ ...EMPTY_ENV, listed: true }}>
        <BoardPage boardId="monitor.security" route={{ base: '/monitor/security' }} />
      </ContentEnvContext.Provider>,
    );
    const card = await screen.findByRole('region', { name: '세션 바이트 분포' });
    expect(await within(card).findByText('10.0.0.1')).toBeTruthy();
    expect(within(card).getByText('p95_bytes (근사)')).toBeTruthy();
    expect(within(card).getByText('중앙값')).toBeTruthy();
    expect(within(card).getByText('근사').getAttribute('title')).toContain(APPROX_TITLE);
    const attacks = await screen.findByRole('region', { name: '공격 추이' });
    expect(within(attacks).queryByText('근사')).toBeNull();
    // 계열이 하나면 범례 대신 그림 이름에 계열 이름을 적는다.
    expect(await within(attacks).findByRole('img', { name: /계열 시작한 공격 수/ })).toBeTruthy();
  });
});
