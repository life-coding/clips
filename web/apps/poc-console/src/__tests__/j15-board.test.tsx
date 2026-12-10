/**
 * J15 화면: 보조 질의(then 빈 값이면 보내지 않음, 실패면 카드 오류), 위험 점수 이유 칩, 기준선(쌓는 중·평소 범위·지난주 배지),
 * 탭 머리 "!"(badge.when outside_baseline), 카드 장비 유형 칩. fetch 대역(AGENTS.md §6).
 */
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ContentBoard, ContentWidget } from '@web/api-client';
import { BoardPage } from '../content/BoardPage.tsx';
import { ContentEnvContext, EMPTY_ENV } from '../content/environment.tsx';
import { forgetBaselineCache } from '../content/execute.ts';
import { forgetWidgetData } from '../content/useWidgetData.ts';

const META = { engine: 'clickhouse', engine_default_used: true, took_ms: 3, scanned_rows: 1, returned_rows: 1, truncated: false, request_id: 't', from_rollup: true, rollup_interval: '1m' };
const NONE = { defaults: { value: null, bucket: null, tile: null, row: null }, actions: [] };

const RISK: ContentWidget = {
  id: 'w.risk',
  spec_ref: null,
  title: '먼저 볼 출발지',
  question: 'q',
  basis: 'raw',
  availability: { state: 'available', reasons: [] },
  group: 'integrated',
  device_types: {
    source: 'declared',
    items: [
      { code: 1, name: 'NGFW', display_name: '방화벽', registered: true },
      { code: 4, name: 'DDOS', display_name: 'DDoS 방어', registered: false },
    ],
  },
  interaction: NONE,
  drilldown: null,
  source: {
    kind: 'stats',
    request: { version: 'v0', aggregation: { kind: 'group_by', fields: ['src_ip'], metrics: [{ op: 'count' }, { op: 'distinct_count', field: 'device_type' }], limit: 1000 } },
    auto_interval: false,
    compare: 'none',
    inputs: [
      {
        id: 'high',
        kind: 'stats',
        request: { version: 'v0', aggregation: { kind: 'group_by', fields: ['src_ip'], metrics: [{ op: 'count' }], limit: 1000 } },
        auto_interval: false,
        then: [{ input: 'main', column: 'src_ip', field: 'src_ip', type: 'ip' }],
        bind: [],
        time: null,
      },
    ],
  },
  viz: {
    kind: 'top_table',
    columns: [
      { column: 'src_ip', label: '출발지' },
      { column: 'risk_score', label: '점수' },
      { column: 'risk_reasons', label: '이유' },
    ],
    score: {
      model: 'm',
      key: 'src_ip',
      name: 'risk_score',
      reasons: 'risk_reasons',
      max: 100,
      columns: [
        { name: 'kinds', column: 'distinct_device_type' },
        { name: 'high', input: 'high', column: 'count' },
      ],
      factors: [
        { factor: 'high_severity', column: 'high', label: '고위험 탐지', per: 10, max_points: 30 },
        { factor: 'multi_device', column: 'kinds', label: '여러 장비', tiers: [{ gte: 2, points: 15 }] },
      ],
    },
  },
};

const TILE: ContentWidget = {
  id: 'w.deny',
  spec_ref: null,
  title: '차단 건수',
  question: 'q',
  basis: 'rollup',
  availability: { state: 'available', reasons: [] },
  group: 'any',
  interaction: NONE,
  drilldown: null,
  source: { kind: 'stats', request: { version: 'v0', aggregation: { kind: 'time_series', interval: '5m', metrics: [{ op: 'count' }] } }, auto_interval: true, compare: 'none' },
  viz: { kind: 'stat', value: { column: 'count', unit: 'count' }, reduce: 'sum', spark: true, delta_polarity: 'up_bad', baseline: { weeks: 4, k: 3 } },
};

function board(widgets: ContentWidget[], badgeWidget: string | null): ContentBoard {
  const items = widgets.map((widget, at) => ({ widget: widget.id, x: 0, y: at * 4, w: 12, h: 4, refresh_s: 0, filter_fields: [], ...(widget.source.kind === 'stats' && (widget.source.inputs?.length ?? 0) > 0 ? { input_fields: { high: { filter_fields: [], param_fields: {} } } } : {}) }));
  const layout = { columns: 12 as const, items };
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
    time: { default_range: '1h', ranges: ['1h'], max_range: '24h' },
    refresh_s: 0,
    params: [],
    views: [
      {
        id: 'overview',
        label: '통합',
        group: 'integrated',
        device_types: [],
        order: 10,
        enabled: true,
        disabled_reason: null,
        refresh_s: 0,
        badge: badgeWidget === null ? null : { widget: badgeWidget, tone: 'warning', range: null, refresh_s: 30, when: 'outside_baseline' },
        layout,
      },
    ],
    filter_fields: [],
    layout,
    widgets: Object.fromEntries(widgets.map((widget) => [widget.id, widget])),
  };
}

interface Options {
  readonly main?: unknown[][];
  readonly highFails?: boolean;
  /** 데이터 시작(일 전). */
  readonly startDaysAgo?: number;
  /** 지금 버킷 값·과거(기준선) 시간당 값. */
  readonly now?: number;
  readonly past?: number;
}

function serve(target: ContentBoard, options: Options): { body: Record<string, unknown> }[] {
  const calls: { body: Record<string, unknown> }[] = [];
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
        const step = aggregation['interval'] === '1d' ? 86_400_000 : aggregation['interval'] === '1h' ? 3_600_000 : 300_000;
        const from = Math.floor(Date.parse(range.from) / step) * step;
        const rows: unknown[][] = [];
        const start = Date.now() - (options.startDaysAgo ?? 60) * 86_400_000;
        for (let at = from; at < Date.parse(range.to); at += step) {
          if (aggregation['interval'] === '1d') rows.push([new Date(at).toISOString(), at >= start ? 10 : 0]);
          else if (aggregation['interval'] === '1h') rows.push([new Date(at).toISOString(), options.past ?? 10]);
          else rows.push([new Date(at).toISOString(), options.now ?? 1]);
        }
        return json({ meta: META, result: { columns: [{ name: 'bucket_start', role: 'time' }, { name: 'count', role: 'metric' }], rows } });
      }
      const filter = JSON.stringify(ir['filter'] ?? null);
      if (filter.includes('"op":"in"')) {
        if (options.highFails === true) return json({ type: 'about:blank', title: 'boom', status: 500 }, 500);
        return json({ meta: META, result: { columns: [{ name: 'src_ip', role: 'dimension' }, { name: 'count', role: 'metric' }], rows: [['10.0.0.1', 2]] } });
      }
      return json({
        meta: META,
        result: { columns: [{ name: 'src_ip', role: 'dimension' }, { name: 'count', role: 'metric' }, { name: 'distinct_device_type', role: 'metric' }], rows: options.main ?? [['10.0.0.1', 9, 2], ['10.0.0.2', 1, 1]] },
      });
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
  globalThis.location.hash = '#/monitor/security?range=1h';
});

afterEach(() => {
  vi.unstubAllGlobals();
  globalThis.location.hash = '';
});

describe('위험 점수·보조 질의 (§4.21·§4.23·§4.28)', () => {
  it('점수 큰 순·이유 칩, 통합 카드에 등록된 유형 칩만', async () => {
    serve(board([RISK], null), {});
    renderBoard();
    expect(await screen.findByText('고위험 탐지 2 +20')).toBeTruthy();
    expect(screen.getByText('여러 장비 2 +15')).toBeTruthy();
    expect(screen.getByText('35')).toBeTruthy();
    // 0점인 10.0.0.2는 빠진다.
    expect(screen.queryByText('10.0.0.2')).toBeNull();
    const card = screen.getByRole('region', { name: '먼저 볼 출발지' });
    expect(within(card).getByText('방화벽')).toBeTruthy();
    expect(within(card).queryByText('DDoS 방어')).toBeNull();
  });

  it('보조 질의가 실패하면 점수를 그리지 않고 카드 오류 — 어느 질의가 왜(J26), "다시 시도"는 그 카드만 다시 읽는다', async () => {
    const calls = serve(board([RISK], null), { highFails: true });
    renderBoard();
    const alert = await screen.findByRole('alert');
    expect(within(alert).getByText('일부 질의 실패')).toBeTruthy();
    expect(within(alert).getByText('high')).toBeTruthy();
    expect(alert.textContent).toContain('HTTP 500 boom');
    const before = calls.length;
    fireEvent.click(within(alert).getByRole('button', { name: '다시 시도' }));
    await waitFor(() => expect(calls.length).toBeGreaterThan(before));
  });

  it('then 값이 0개면 그 질의를 보내지 않는다(빈 결과 — 점수 항목 0)', async () => {
    const calls = serve(board([RISK], null), { main: [] });
    renderBoard();
    await screen.findByText(/행이 없다|해당 행이 없다/);
    expect(calls.some((call) => JSON.stringify(call.body).includes('"op":"in"'))).toBe(false);
  });
});

describe('기준선·탭 머리 "!" (§4.22)', () => {
  it('데이터가 1주가 안 되면 "기준선 쌓는 중(N일)", 띠·"!" 없음', async () => {
    serve(board([TILE], 'w.deny'), { startDaysAgo: 3, now: 50, past: 1 });
    renderBoard();
    expect(await screen.findByText(/기준선 쌓는 중\([23]일\)/)).toBeTruthy();
    expect(screen.queryByText('!')).toBeNull();
  });

  it('평소 범위·벗어남(나쁜 쪽), 지난주 대비 배지, 탭 머리 "!"', async () => {
    serve(board([TILE], 'w.deny'), { startDaysAgo: 60, now: 50, past: 1 });
    renderBoard();
    expect(await screen.findByText(/평소 0~/)).toBeTruthy();
    expect(screen.getByText(/평소의 ×/)).toBeTruthy();
    // 보이는 배지 + 화면 읽기 문구 둘.
    expect(screen.getAllByText(/지난주 같은 시각 대비/).length).toBeGreaterThan(0);
    const tab = screen.getByRole('tab', { name: /통합/ });
    await waitFor(() => expect(within(tab).getByText('!')).toBeTruthy());
    expect(within(tab).getByText(/평소 범위 벗어남/)).toBeTruthy();
  });

  it('지금이 평소 안이면 "!" 없음', async () => {
    serve(board([TILE], 'w.deny'), { startDaysAgo: 60, now: 10 / 12, past: 10 });
    renderBoard();
    expect(await screen.findByText(/평소 /)).toBeTruthy();
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(within(screen.getByRole('tab', { name: /통합/ })).queryByText('!')).toBeNull();
  });
});
