/**
 * J39 탭 보드(docs/ui/type-tabs.md T1~T7, spec/content/README.md §4.34): 구역의 탭 보드(`menu.tab`)가 같은 탭 줄이 되고,
 * 장비 없는 유형 탭은 숨어 "＋ 다른 장비 유형"에 모이며(T7), 탭을 바꿔도 기간·알약이 이어지고(T6), 옛 `?view=`가 탭으로 읽히며,
 * 장비 유형 탭의 장비 상태 위젯은 보드 유형을 `device_type_code`로 묻는다(§4.2). 탭 보드는 메뉴 줄이 되지 않는다.
 * fetch를 대역으로 둔다(AGENTS.md §6).
 */
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ContentBoard, ContentBoardSummary, ContentWidget } from '@web/api-client';
import { NAV_SECTIONS } from '@web/shell';
import { ContentEnvContext, EMPTY_ENV, type ContentEnv } from '../content/environment.tsx';
import { mergeContentMenu } from '../content/menu.ts';
import { rewriteBoardHref, tabBoardHref, tabGroups } from '../content/routes.ts';
import { DashboardScreen, InvestigateScreen } from '../content/screens.tsx';
import { forgetWidgetData } from '../content/useWidgetData.ts';
import { tabTypeCodes } from '../content/views.ts';

const NO_INTERACTION = { defaults: { value: null, bucket: null, tile: null, row: null }, actions: [] };

const COUNT: ContentWidget = {
  id: 'w.count',
  spec_ref: null,
  title: '진행 중 공격',
  question: '지금 맞고 있나',
  basis: 'raw',
  availability: { state: 'available', reasons: [] },
  source: { kind: 'stats', request: { version: 'v0', aggregation: { kind: 'count' } }, auto_interval: false, compare: 'none' },
  viz: { kind: 'stat', value: { column: 'count' } },
  drilldown: null,
  group: 'any',
  interaction: NO_INTERACTION,
};

const DOWN: ContentWidget = {
  ...COUNT,
  id: 'w.down',
  title: '수신이 끊긴 장비',
  source: { kind: 'device_status', query: { state: 'stale', limit: 20 } },
  viz: { kind: 'list', columns: [{ column: 'name', label: '장비' }] },
};

type Tab = { readonly tab: string; readonly label?: string };

function board(id: string, order: number, { tab, label }: Tab, codes: number[], enabled = true, extra: Partial<ContentBoard> = {}): ContentBoard {
  return {
    pack_version: 'sha256:test',
    presentation: 'page',
    id,
    spec_ref: null,
    title: id,
    description: null,
    menu: { section: id.startsWith('analysis') ? 'analysis' : 'dashboard', order, label: label ?? '통합', tab, tab_label: label ?? null },
    device_types: codes.map((code) => ({ code, name: `T${code}`, display_name: `유형${code}` })),
    enabled,
    disabled_reason: enabled ? null : 'no_registered_device',
    device_selector: false,
    time: { default_range: '24h', ranges: ['1h', '24h'], max_range: '7d' },
    refresh_s: 0,
    params: [],
    filter_fields: [],
    layout: { columns: 12, items: [{ widget: DOWN.id, x: 0, y: 0, w: 12, h: 2, refresh_s: 0 }] },
    widgets: { [DOWN.id]: DOWN },
    ...extra,
  };
}

const OVERVIEW = board('dashboard.overview', 10, { tab: 'overview' }, []);
const FIREWALL = board('dashboard.firewall', 20, { tab: 'firewall', label: '방화벽' }, [1]);
const IPS = board('dashboard.ips', 30, { tab: 'ips', label: 'IPS' }, [5], false);
const DDOS = board('dashboard.ddos', 40, { tab: 'ddos', label: 'DDoS' }, [4], true, {
  badge: { widget: COUNT.id, tone: 'critical', range: null, refresh_s: 30, when: 'nonzero' },
  widgets: { [DOWN.id]: DOWN, [COUNT.id]: COUNT },
});
const DDOS_HISTORY = board('analysis.ddos_history', 20, { tab: 'ddos', label: 'DDoS' }, [4]);
const BOARDS = [OVERVIEW, FIREWALL, IPS, DDOS, DDOS_HISTORY];

function summary(full: ContentBoard): ContentBoardSummary {
  const { id, title, description, menu, device_types, enabled, disabled_reason, presentation } = full;
  return { id, title, description, menu, device_types, enabled, disabled_reason, presentation };
}
const SUMMARIES = BOARDS.map(summary);

const ENV: ContentEnv = {
  ...EMPTY_ENV,
  boards: SUMMARIES,
  entities: [{ kind: 'ip', title: 'IP', type: 'ip', fields: ['src_ip'], drawer: 'entity.ip', page: 'analysis.target', order: 10 }],
  pageParams: new Map([['analysis.target', 'ip']]),
  listed: true,
  entitiesReady: true,
};

function serve(): URL[] {
  const status: URL[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string | URL | Request) => {
      const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
      const json = (value: unknown, code = 200): Response =>
        new Response(JSON.stringify(value), { status: code, headers: { 'Content-Type': 'application/json', 'X-Request-Id': 't' } });
      const found = BOARDS.find((candidate) => url.pathname === `/api/v1/content/boards/${candidate.id}`);
      if (found !== undefined) return json(found);
      if (url.pathname === '/api/v1/devices/status') {
        status.push(url);
        return json({ collected_at: '2026-12-25T00:00:00Z', stale_after_seconds: 300, history_available: true, devices: [], page: { has_more: false, next_cursor: null } });
      }
      if (url.pathname === '/api/v1/stats/query') {
        const meta = { engine: 'clickhouse', engine_default_used: true, took_ms: 1, scanned_rows: 1, returned_rows: 1, truncated: false, request_id: 't', from_rollup: true, rollup_interval: '1m' };
        return json({ meta, result: { columns: [{ name: 'count', role: 'metric' }], rows: [[2]] } });
      }
      if (url.pathname === '/api/v1/dictionaries') return json({ dictionaries: [] });
      return json({ type: 'about:blank', title: 'nope', status: 404 }, 404);
    }),
  );
  return status;
}

const tabList = (name = '대시보드 탭'): HTMLElement => screen.getByRole('tablist', { name });

const hashQuery = (): URLSearchParams => new URLSearchParams(globalThis.location.hash.split('?')[1] ?? '');

function renderDashboard() {
  return render(
    <ContentEnvContext.Provider value={ENV}>
      <DashboardScreen />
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

describe('탭 묶기·주소 (README §4.34)', () => {
  it('통합 탭이 먼저, 장비 유형 탭은 order 순, 글자는 tab_label, 꺼진 보드만 있는 탭은 enabled false', () => {
    expect(tabGroups(SUMMARIES, 'dashboard').map((group) => [group.tab, group.label, group.enabled])).toEqual([
      ['overview', '통합', true],
      ['firewall', '방화벽', true],
      ['ips', 'IPS', false],
      ['ddos', 'DDoS', true],
    ]);
    // 통합 탭 보드가 없는 구역(Analysis)은 내장 통합 화면 자리를 맨 앞에 둔다(T5).
    expect(tabGroups(SUMMARIES, 'analysis', true).map((group) => [group.tab, group.boards.length])).toEqual([
      ['overview', 0],
      ['ddos', 1],
    ]);
    expect(tabGroups(SUMMARIES, 'monitor')).toEqual([]);
  });

  it('탭 보드 옛 주소 → 구역 탭 화면(통합 탭은 tab 칸 없이, 유형 탭이면 옛 view 칸은 버린다)', () => {
    const search = new URLSearchParams('range=7d&view=all');
    expect(tabBoardHref(summary(DDOS_HISTORY), SUMMARIES, search)).toBe('#/analysis/investigate?tab=ddos&range=7d');
    expect(tabBoardHref(summary(OVERVIEW), SUMMARIES, search)).toBe('#/dashboard?range=7d&view=all');
    expect(rewriteBoardHref('#/board/dashboard.firewall?range=1h', SUMMARIES, [])).toBe('#/dashboard?tab=firewall&range=1h');
  });

  it('장비 유형 탭 보드만 device_type_code를 준다(§4.2)', () => {
    expect(tabTypeCodes(FIREWALL)).toEqual([1]);
    expect(tabTypeCodes(OVERVIEW)).toBeNull();
    expect(tabTypeCodes({ ...FIREWALL, menu: { section: 'dashboard', order: 20, label: '방화벽' } })).toBeNull();
  });

  it('탭 보드는 메뉴 줄이 되지 않는다 — Analysis는 조사·Statistics만', () => {
    const analysis = mergeContentMenu(NAV_SECTIONS, SUMMARIES).find((section) => section.id === 'analysis');
    expect(analysis?.screens.map((screen) => screen.label)).toEqual(['조사', 'Statistics']);
  });
});

describe('탭 화면 (T1·T6·T7)', () => {
  it('Dashboard: 같은 탭 줄, 숨은 유형은 "＋", DDoS 탭 머리 숫자, 오른쪽 위 구분 단추 없음', async () => {
    globalThis.location.hash = '#/dashboard?range=24h';
    serve();
    renderDashboard();
    const list = await screen.findByRole('tablist', { name: '대시보드 탭' });
    expect(within(list).getAllByRole('tab').map((tab) => tab.textContent?.replace(/^\d/, ''))).toEqual(['통합', '방화벽', expect.stringMatching(/^DDoS/)]);
    expect(within(list).getByRole('tab', { name: /통합/ }).getAttribute('aria-selected')).toBe('true');
    expect(screen.getByRole('button', { name: /다른 장비 유형/ })).toBeTruthy();
    expect(screen.queryByRole('group', { name: '장비 유형 보기' })).toBeNull();
    // 화면 정의를 받으면 탭 줄이 보드 머리로 다시 그려진다 — 다시 찾는다.
    await waitFor(() => expect(within(tabList()).getByRole('tab', { name: /DDoS/ }).textContent).toContain('2'));
  });

  it('탭을 바꾸면 tab=이 남고 기간·알약은 이어지며, 장비 유형 탭의 끊긴 장비는 그 유형만 묻는다', async () => {
    globalThis.location.hash = '#/dashboard?range=1h&f=src_ip%3Aeq%3A10.0.0.1&device=7';
    const status = serve();
    renderDashboard();
    await screen.findByRole('tablist', { name: '대시보드 탭' });
    await waitFor(() => expect(status.length).toBeGreaterThan(0));
    expect(status.every((url) => url.searchParams.getAll('device_type_code').length === 0)).toBe(true);
    fireEvent.click(within(tabList()).getByRole('tab', { name: /DDoS/ }));
    await waitFor(() => expect(hashQuery().get('tab')).toBe('ddos'));
    expect(hashQuery().get('range')).toBe('1h');
    expect(hashQuery().getAll('f')).toEqual(['src_ip:eq:10.0.0.1']);
    expect(hashQuery().get('device')).toBeNull();
    await waitFor(() => expect(status.some((url) => url.searchParams.getAll('device_type_code').join(',') === '4')).toBe(true));
  });

  it('옛 ?view=<보기 id>는 탭 키로 읽고, 숨은 유형을 가리키면 통합 탭 + "＋" 목록을 연다', async () => {
    globalThis.location.hash = '#/dashboard?view=firewall';
    serve();
    const { unmount } = renderDashboard();
    const list = await screen.findByRole('tablist', { name: '대시보드 탭' });
    expect(within(list).getByRole('tab', { name: /방화벽/ }).getAttribute('aria-selected')).toBe('true');
    unmount();
    globalThis.location.hash = '#/dashboard?tab=ips';
    renderDashboard();
    const again = await screen.findByRole('tablist', { name: '대시보드 탭' });
    expect(within(again).getByRole('tab', { name: /통합/ }).getAttribute('aria-selected')).toBe('true');
    expect(await screen.findByText('등록된 장비가 없어 숨긴 유형')).toBeTruthy();
    expect(screen.getByText('IPS')).toBeTruthy();
  });

  it('Analysis: 통합 탭 = 조사 화면(T5), DDoS 탭 = 그 탭 보드', async () => {
    globalThis.location.hash = '#/analysis/investigate';
    serve();
    render(
      <ContentEnvContext.Provider value={ENV}>
        <InvestigateScreen />
      </ContentEnvContext.Provider>,
    );
    const list = await screen.findByRole('tablist', { name: '분석 탭' });
    expect(within(list).getAllByRole('tab').map((tab) => tab.textContent?.replace(/^\d/, ''))).toEqual(['통합', 'DDoS']);
    expect(await screen.findByRole('search', { name: '조사 대상' })).toBeTruthy();
    fireEvent.click(within(tabList('분석 탭')).getByRole('tab', { name: /DDoS/ }));
    await waitFor(() => expect(hashQuery().get('tab')).toBe('ddos'));
  });
});
