/**
 * FX7 보드 상태: 조건이 바뀌면 앞 조건의 값을 흐리게(stale) 그리고, 한 보드의 위젯·탭 머리 숫자는 같은 "지금"과 같은 질의 줄을 써
 * 같은 질의를 한 번만 보내며, 입력이 같은 카드는 다시 그리지 않는다. fetch는 대역이다(AGENTS.md §6).
 */
import { render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ContentBoard, ContentBoardSummary, ContentWidget } from '@web/api-client';
import { ContentEnvContext, EMPTY_ENV, type ContentEnv } from '../content/environment.tsx';
import { DashboardScreen } from '../content/screens.tsx';
import { forgetWidgetData, sharedNow, SHARED_NOW_MS } from '../content/useWidgetData.ts';
import { sameWidgetProps, type WidgetViewProps } from '../content/WidgetView.tsx';

const COUNT: ContentWidget = {
  id: 'w.count',
  spec_ref: null,
  title: '이벤트 수',
  question: '얼마나',
  basis: 'raw',
  availability: { state: 'available', reasons: [] },
  source: { kind: 'stats', request: { version: 'v0', aggregation: { kind: 'count' } }, auto_interval: false, compare: 'none' },
  viz: { kind: 'stat', value: { column: 'count' } },
  drilldown: null,
  group: 'any',
  interaction: { defaults: { value: null, bucket: null, tile: null, row: null }, actions: [] },
};

function board(id: string, order: number, tab: string, label: string, codes: number[], extra: Partial<ContentBoard> = {}): ContentBoard {
  return {
    pack_version: 'sha256:test',
    presentation: 'page',
    id,
    spec_ref: null,
    title: id,
    description: null,
    menu: { section: 'dashboard', order, label, tab, tab_label: label },
    device_types: codes.map((code) => ({ code, name: `T${code}`, display_name: `유형${code}` })),
    enabled: true,
    disabled_reason: null,
    device_selector: false,
    time: { default_range: '1h', ranges: ['1h', '24h'], max_range: '7d' },
    refresh_s: 0,
    params: [],
    filter_fields: [],
    layout: { columns: 12, items: [{ widget: COUNT.id, x: 0, y: 0, w: 6, h: 2, refresh_s: 0 }] },
    widgets: { [COUNT.id]: COUNT },
    ...extra,
  };
}

const summary = ({ id, title, description, menu, device_types, enabled, disabled_reason, presentation }: ContentBoard): ContentBoardSummary => ({
  id,
  title,
  description,
  menu,
  device_types,
  enabled,
  disabled_reason,
  presentation,
});

interface Served {
  readonly stats: { readonly fromMs: number; readonly toMs: number }[];
}

function serve(boards: readonly ContentBoard[], hold: (spanMs: number) => boolean = () => false): Served {
  const served: Served = { stats: [] };
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
      const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
      const json = (value: unknown, code = 200): Response => new Response(JSON.stringify(value), { status: code, headers: { 'Content-Type': 'application/json', 'X-Request-Id': 't' } });
      const found = boards.find((candidate) => url.pathname === `/api/v1/content/boards/${candidate.id}`);
      if (found !== undefined) return json(found);
      if (url.pathname === '/api/v1/stats/query') {
        const body = JSON.parse(String(init?.body)) as { ir: { time_range: { from: string; to: string } } };
        const fromMs = Date.parse(body.ir.time_range.from);
        const toMs = Date.parse(body.ir.time_range.to);
        served.stats.push({ fromMs, toMs });
        if (hold(toMs - fromMs)) return new Promise<Response>(() => {});
        const meta = { engine: 'clickhouse', engine_default_used: true, took_ms: 1, scanned_rows: 1, returned_rows: 1, truncated: false, request_id: 't', from_rollup: true, rollup_interval: '1m' };
        return json({ meta, result: { columns: [{ name: 'count', role: 'metric' }], rows: [[1234]] } });
      }
      if (url.pathname === '/api/v1/devices/status') return json({ collected_at: '2026-12-25T00:00:00Z', stale_after_seconds: 300, history_available: true, devices: [], page: { has_more: false, next_cursor: null } });
      if (url.pathname === '/api/v1/dictionaries') return json({ dictionaries: [] });
      return json({ type: 'about:blank', title: 'nope', status: 404 }, 404);
    }),
  );
  return served;
}

function renderDashboard(boards: readonly ContentBoard[]) {
  const env: ContentEnv = { ...EMPTY_ENV, boards: boards.map(summary), listed: true, entitiesReady: true };
  return render(
    <ContentEnvContext.Provider value={env}>
      <DashboardScreen />
    </ContentEnvContext.Provider>,
  );
}

beforeEach(() => forgetWidgetData());
afterEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  globalThis.location.hash = '';
});

describe('보드: 조건이 바뀐 뒤 앞 값', () => {
  it('기간을 바꾸면 새 결과가 올 때까지 앞 기간의 값을 흐리게(aria-busy) 그린다', async () => {
    const boards = [board('dashboard.overview', 10, 'overview', '통합', [])];
    serve(boards, (span) => span > 2 * 3_600_000);
    globalThis.location.hash = '#/dashboard?range=1h';
    const { container } = renderDashboard(boards);
    await screen.findByText('1,234');
    expect(container.querySelector('.cb-widget__body--stale')).toBeNull();
    globalThis.location.hash = '#/dashboard?range=24h';
    await waitFor(() => expect(container.querySelector('.cb-widget__body--stale')).not.toBeNull());
    const body = container.querySelector('.cb-widget__body--stale') as HTMLElement;
    expect(body.getAttribute('aria-busy')).toBe('true');
    expect(body.textContent).toContain('1,234');
  });
});

describe('보드: 같은 질의 한 번', () => {
  it('"지금"은 짧은 동안 함께 쓴다(시계가 뒤로 가면 새로 잡는다)', () => {
    const now = vi.spyOn(Date, 'now');
    now.mockReturnValue(10_000);
    const first = sharedNow();
    now.mockReturnValue(10_000 + SHARED_NOW_MS - 1);
    expect(sharedNow()).toBe(first);
    now.mockReturnValue(10_000 + SHARED_NOW_MS);
    expect(sharedNow()).toBe(10_000 + SHARED_NOW_MS);
    now.mockReturnValue(5_000);
    expect(sharedNow()).toBe(5_000);
  });

  it('같은 위젯 두 자리 + 탭 머리 숫자가 같은 질의면 한 번만 보낸다(위젯마다 시각이 달라도)', async () => {
    const ddos = board('dashboard.ddos', 40, 'ddos', 'DDoS', [4], {
      badge: { widget: COUNT.id, tone: 'critical', range: null, refresh_s: 0, when: 'nonzero' },
      layout: {
        columns: 12,
        items: [
          { widget: COUNT.id, x: 0, y: 0, w: 6, h: 2, refresh_s: 0 },
          { widget: COUNT.id, x: 6, y: 0, w: 6, h: 2, refresh_s: 0 },
        ],
      },
    });
    const boards = [board('dashboard.overview', 10, 'overview', '통합', []), ddos];
    const served = serve(boards);
    // 위젯마다 다른 ms에 읽기를 시작하는 실제 화면을 흉내 낸다.
    const real = Date.now.bind(Date);
    let tick = 0;
    vi.spyOn(Date, 'now').mockImplementation(() => real() + (tick += 7));
    globalThis.location.hash = '#/dashboard?tab=ddos&range=1h';
    renderDashboard(boards);
    // 카드 둘 + 탭 머리 숫자 하나.
    await waitFor(() => expect(screen.getAllByText('1,234').length).toBe(3));
    await new Promise((resolve) => setTimeout(resolve, 30));
    const spans = served.stats.filter((call) => call.toMs - call.fromMs === 3_600_000);
    expect(spans).toHaveLength(1);
  });
});

describe('보드: 입력이 같은 카드는 다시 그리지 않는다', () => {
  it('격자가 새로 만든 배열·객체라도 내용이 같으면 같은 입력이다', () => {
    const base = { widget: COUNT, extra: [{ op: 'eq', field: 'a', value: { type: 'string', value: 'x' } }], scopeNotes: ['전체'], slot: { typeNode: null, typeCodes: [4], inputPills: {}, inputParamFields: {} } } as unknown as WidgetViewProps;
    const same = { ...base, extra: JSON.parse(JSON.stringify(base.extra)), scopeNotes: ['전체'], slot: { ...base.slot } } as WidgetViewProps;
    expect(sameWidgetProps(base, same)).toBe(true);
    expect(sameWidgetProps(base, { ...same, scopeNotes: ['IPS으로 거름'] })).toBe(false);
    expect(sameWidgetProps(base, { ...same, widget: { ...COUNT } })).toBe(false);
  });
});
