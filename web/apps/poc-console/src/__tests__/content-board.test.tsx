/**
 * 콘텐츠 화면(J14) 그리기: 위젯이 실행 API를 직접 부르고(SC-D6) 동적 조건을 더하는지, "원본" 표시, 사용 불가 자리, 꺼진 화면,
 * 이전 기간 비교, row_filter, 탭 숨김 멈춤. fetch를 대역으로 둔다(AGENTS.md §6).
 */
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ContentBoard, ContentWidget } from '@web/api-client';
import { NAV_SECTIONS, SideNav, type NavSection } from '@web/shell';
import { BoardPage } from '../content/BoardPage.tsx';

const TRAFFIC = { op: 'eq', field: 'category', value: { type: 'string', value: 'traffic' } };

function widget(partial: Partial<ContentWidget> & Pick<ContentWidget, 'id' | 'viz' | 'source'>): ContentWidget {
  return {
    spec_ref: null,
    title: partial.id,
    question: '질문',
    basis: 'rollup',
    availability: { state: 'available', reasons: [] },
    drilldown: null,
    ...partial,
  };
}

const BOARD: ContentBoard = {
  pack_version: 'sha256:test',
  id: 'monitor.test',
  spec_ref: null,
  title: 'Test',
  description: null,
  menu: { section: 'monitor', order: 50, label: 'Test' },
  device_types: [{ code: 1, name: 'NGFW', display_name: '방화벽' }],
  enabled: true,
  disabled_reason: null,
  device_selector: true,
  time: { default_range: '1h', ranges: ['15m', '1h'], max_range: '24h' },
  refresh_s: 0,
  params: [],
  layout: {
    columns: 12,
    items: [
      { widget: 'w.count', x: 0, y: 0, w: 3, h: 2, refresh_s: 0 },
      { widget: 'w.table', x: 3, y: 0, w: 9, h: 4, refresh_s: 0 },
      { widget: 'w.counter', x: 0, y: 4, w: 12, h: 4, refresh_s: 0 },
    ],
  },
  widgets: {
    'w.count': widget({
      id: 'w.count',
      title: '차단 건수',
      source: { kind: 'stats', request: { version: 'v0', filter: TRAFFIC, aggregation: { kind: 'count' } }, auto_interval: false, compare: 'previous_period' },
      viz: { kind: 'stat', value: { column: 'count', unit: 'count' } },
    }),
    'w.table': widget({
      id: 'w.table',
      title: '진행 중 공격',
      basis: 'raw',
      source: {
        kind: 'stats',
        request: { version: 'v0', aggregation: { kind: 'group_by', fields: ['attack_id'], metrics: [{ op: 'distinct_count', field: 'attack_phase', alias: 'phases' }], limit: 1000 } },
        auto_interval: false,
        compare: 'none',
      },
      viz: { kind: 'top_table', columns: [{ column: 'attack_id', label: '공격 ID' }, { column: 'phases', label: '단계', unit: 'count' }], row_filter: { column: 'phases', equals: 1 } },
    }),
    'w.counter': widget({
      id: 'w.counter',
      title: '카운터',
      availability: { state: 'unavailable', reasons: [{ code: 'capability_missing', detail: '카운터 로그 저장 필요' }] },
      source: { kind: 'stats', request: { version: 'v0', aggregation: { kind: 'count' } }, auto_interval: false, compare: 'none' },
      viz: { kind: 'stat', value: { column: 'count' } },
    }),
  },
};

interface Call {
  readonly path: string;
  readonly body: Record<string, unknown> | null;
}

function serve(board: ContentBoard, stats: (body: Record<string, unknown>) => unknown): Call[] {
  const calls: Call[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
      const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
      const body = typeof init?.body === 'string' ? (JSON.parse(init.body) as Record<string, unknown>) : null;
      calls.push({ path: url.pathname, body });
      const json = (value: unknown, status = 200): Response =>
        new Response(JSON.stringify(value), { status, headers: { 'Content-Type': 'application/json', 'X-Request-Id': 't' } });
      if (url.pathname === `/api/v1/content/boards/${board.id}`) return json(board);
      if (url.pathname === '/api/v1/stats/query' && body !== null) return json(stats(body));
      if (url.pathname === '/api/v1/devices') {
        return json({ devices: [{ id: 3, name: 'hq-fw-01', device_type_code: 1 }], page: { has_more: false, next_cursor: null } });
      }
      if (url.pathname === '/api/v1/dictionaries') return json({ dictionaries: [] });
      if (url.pathname === '/api/v1/devices/status') {
        return json({
          collected_at: '2026-12-09T00:00:00Z',
          stale_after_seconds: 60,
          history_available: true,
          devices: [
            { device_id: 1, name: 'a', device_type_code: 1, state: 'receiving', eps: 1, last_received_at: null, last_received_date: null },
            { device_id: 2, name: 'b', device_type_code: 1, state: 'stale', eps: 0, last_received_at: null, last_received_date: null },
            { device_id: 3, name: 'c', device_type_code: 4, state: 'never', eps: null, last_received_at: null, last_received_date: null },
          ],
          page: { has_more: true, next_cursor: 'x' },
        });
      }
      return json({ type: 'about:blank', title: 'nope', status: 404 }, 404);
    }),
  );
  return calls;
}

const META = { engine: 'clickhouse', engine_default_used: true, took_ms: 3, scanned_rows: 1, returned_rows: 1, truncated: false, request_id: 't', from_rollup: true, rollup_interval: '1m' };

function statsAnswer(body: Record<string, unknown>): unknown {
  const ir = body['ir'] as Record<string, unknown>;
  const aggregation = ir['aggregation'] as Record<string, unknown>;
  if (aggregation['kind'] === 'count') {
    // 지금 기간 120건, 이전 기간 100건.
    const range = ir['time_range'] as { from: string };
    const previous = Date.parse(range.from) < Date.now() - 1.5 * 3_600_000;
    return { meta: META, result: { columns: [{ name: 'count', role: 'metric' }], rows: [[previous ? 100 : 120]] } };
  }
  return {
    meta: META,
    result: {
      columns: [
        { name: 'attack_id', role: 'dimension' },
        { name: 'phases', role: 'metric' },
      ],
      rows: [
        ['atk-open', 1],
        ['atk-closed', 2],
        ['atk-open-2', 1],
      ],
    },
  };
}

beforeEach(() => {
  globalThis.location.hash = '#/board/monitor.test?range=1h&device=3';
});

afterEach(() => {
  globalThis.location.hash = '';
});

describe('콘텐츠 화면 그리기', () => {
  it('위젯이 stats/query를 직접 부르고 time_range·장비 조건을 더한다. 사용 불가 위젯은 질의하지 않는다', async () => {
    const calls = serve(BOARD, statsAnswer);
    render(<BoardPage boardId="monitor.test" />);
    await screen.findByText('atk-open');
    const statsCalls = calls.filter((call) => call.path === '/api/v1/stats/query');
    // count 지금 + 이전 기간 + 표 = 3. 카운터(사용 불가)는 보내지 않는다.
    expect(statsCalls).toHaveLength(3);
    const first = statsCalls[0]?.body?.['ir'] as Record<string, unknown>;
    expect(first['time_range']).toMatchObject({ field: 'event_time' });
    expect(first['filter']).toEqual({ op: 'and', nodes: [TRAFFIC, { op: 'eq', field: 'device_id', value: { type: 'int64', value: 3 } }] });
    expect(screen.getByText(/카운터 로그 저장 필요/)).toBeTruthy();
    expect(screen.getByText('데이터 없음')).toBeTruthy();
  });

  it('row_filter로 진행 중 행만, "원본"은 칩이 아니라 ⓘ 안, 카드마다 시각 없이 화면 위 기준 시각 하나, 이전 기간 대비 변화', async () => {
    serve(BOARD, statsAnswer);
    render(<BoardPage boardId="monitor.test" />);
    await screen.findByText('atk-open');
    expect(screen.getByText('atk-open-2')).toBeTruthy();
    expect(screen.queryByText('atk-closed')).toBeNull();
    expect(screen.queryByText('원본')).toBeNull();
    expect(screen.getAllByText(/원본 로그에서 계산한다/).length).toBeGreaterThan(0);
    await screen.findByText(/^데이터 기준 /);
    expect(screen.getAllByText(/^데이터 기준 /)).toHaveLength(1);
    const change = await screen.findByText(/이전 기간 대비 ▲ \+20 \(\+20\.0%\)/);
    // J38: 숫자 카드의 ⓘ는 카드 머리 하나다 — 자세한 값(단위·기간·증감)도 그 안에 있다.
    const card = change.closest('section') as HTMLElement;
    expect(within(card).getAllByRole('button', { name: /도움말|자세히/ })).toHaveLength(1);
    expect(card.querySelector('.ds-stat')).not.toBeNull();
  });

  it('꺼진 화면(SC-D4)은 장비 등록 안내를 두고 위젯 질의를 보내지 않는다', async () => {
    const calls = serve({ ...BOARD, enabled: false, disabled_reason: 'no_registered_device' }, statsAnswer);
    render(<BoardPage boardId="monitor.test" />);
    await screen.findByText('이 유형의 장비를 등록하면 보입니다');
    expect(screen.getByRole('link', { name: 'System › Devices' }).getAttribute('href')).toBe('#/system/devices');
    await new Promise((resolve) => setTimeout(resolve, 30));
    expect(calls.some((call) => call.path === '/api/v1/stats/query')).toBe(false);
  });

  it('탭이 숨겨져 있으면 질의하지 않고, 다시 보이면 읽는다(SC-N3)', async () => {
    const visibility = vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('hidden');
    const calls = serve(BOARD, statsAnswer);
    render(<BoardPage boardId="monitor.test" />);
    await screen.findByText('차단 건수');
    await new Promise((resolve) => setTimeout(resolve, 30));
    expect(calls.some((call) => call.path === '/api/v1/stats/query')).toBe(false);
    visibility.mockReturnValue('visible');
    document.dispatchEvent(new Event('visibilitychange'));
    await waitFor(() => expect(calls.some((call) => call.path === '/api/v1/stats/query')).toBe(true));
  });

  it('모르는 그리는 법은 자리만 그린다(README §8)', async () => {
    serve(
      {
        ...BOARD,
        layout: { columns: 12, items: [{ widget: 'w.geo', x: 0, y: 0, w: 6, h: 3, refresh_s: 0 }] },
        widgets: {
          'w.geo': widget({ id: 'w.geo', source: { kind: 'stats', request: { version: 'v0', aggregation: { kind: 'count' } }, auto_interval: false, compare: 'none' }, viz: { kind: 'geo' } }),
        },
      },
      statsAnswer,
    );
    render(<BoardPage boardId="monitor.test" />);
    await screen.findByText(/이 콘솔이 그릴 수 없는 위젯이다 \(geo\)/);
  });

  it('필수 인자가 없으면 인자를 묻고 질의하지 않는다', async () => {
    const calls = serve(
      { ...BOARD, params: [{ name: 'ip', label: 'IP', type: 'ip', fields: ['src_ip', 'dst_ip'], required: true }] },
      statsAnswer,
    );
    render(<BoardPage boardId="monitor.test" />);
    await screen.findByText(/를 넣으면 보인다/);
    await new Promise((resolve) => setTimeout(resolve, 30));
    expect(calls.some((call) => call.path === '/api/v1/stats/query')).toBe(false);
  });
});

describe('표 행 수와 장비 상태 타일', () => {
  it('표는 정한 행 수(5)만 보이고 "N개 중 M개 · 더 보기 ›"로 전체를 연다 (J14-6)', async () => {
    const answer = (body: Record<string, unknown>): unknown => {
      void body;
      return {
        meta: META,
        result: { columns: [{ name: 'attack_id', role: 'dimension' }, { name: 'phases', role: 'metric' }], rows: Array.from({ length: 7 }, (_, at) => [`atk-${at}`, 1]) },
      };
    };
    serve({ ...BOARD, layout: { columns: 12, items: [{ widget: 'w.table', x: 0, y: 0, w: 6, h: 5, refresh_s: 0 }] } }, answer);
    render(<BoardPage boardId="monitor.test" />);
    await screen.findByText('atk-0');
    expect(screen.queryByText('atk-5')).toBeNull();
    expect(screen.getByText('7개 중 5개')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: '더 보기 ›' }));
    await screen.findByText('atk-6');
  });

  it('장비 상태 row_count: row_filter로 거른 뒤 센다, 다음 페이지가 있으면 N+ (README §4.13)', async () => {
    serve(
      {
        ...BOARD,
        layout: { columns: 12, items: [{ widget: 'w.down', x: 0, y: 0, w: 3, h: 2, refresh_s: 0 }] },
        widgets: {
          'w.down': widget({
            id: 'w.down',
            title: '끊긴 장비',
            basis: null,
            source: { kind: 'device_status', query: { limit: 1000 } },
            viz: { kind: 'stat', value: { column: 'row_count' }, row_filter: { column: 'state', in: ['stale', 'never'] }, tone: 'warn_when_nonzero' },
          }),
        },
      },
      statsAnswer,
    );
    render(<BoardPage boardId="monitor.test" />);
    await screen.findByText('2+');
    expect(screen.getByText('주의')).toBeTruthy();
  });
});

describe('흐린 메뉴 (SC-D4)', () => {
  it('숨기지 않고 흐리게 두며 이유를 접근성 이름에 담는다', () => {
    const monitor = NAV_SECTIONS.find((section) => section.id === 'monitor') as NavSection;
    const sections: NavSection[] = [
      {
        ...monitor,
        screens: [...monitor.screens, { path: '/board/monitor.ddos', label: 'DDoS', icon: 'activity', dimmed: true, note: '등록된 장비 없음' }],
      },
    ];
    render(
      <SideNav id="side" sections={sections} currentSection={sections[0] ?? null} current="/monitor/devices" onNavigate={() => undefined} collapsed={false} target="" />,
    );
    const link = screen.getByRole('link', { name: /DDoS.*등록된 장비 없음/ });
    expect(link.className).toContain('shell__lnbitem--dimmed');
    expect(link.getAttribute('href')).toBe('#/board/monitor.ddos');
  });
});
