/**
 * J24 Report: 달력 프리셋(어제·지난주·지난달, 브라우저 시간대), 주소의 절대 from·to, 머리(기간·비교·생성), 수동 새로고침, 표 펼침,
 * 인쇄 단추·인쇄 표시, `#/report` → 첫 보고서. fetch 대역(AGENTS.md §6).
 */
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ContentBoard, ContentWidget } from '@web/api-client';
import { BoardPage } from '../content/BoardPage.tsx';
import { ContentEnvContext, EMPTY_ENV } from '../content/environment.tsx';
import { comparisonRange, describeRange, isPreset, isReportBoard, presetRange, reportPreset } from '../content/report.ts';
import { ReportScreen } from '../content/screens.tsx';
import { forgetWidgetData } from '../content/useWidgetData.ts';

const local = (y: number, m: number, d: number, h = 0, min = 0): number => new Date(y, m - 1, d, h, min).getTime();

describe('달력 프리셋 (브라우저 시간대)', () => {
  it('어제 = 어제 0시~오늘 0시, 지난주 = 지난 월~이번 월(일요일·월요일에도), 지난달 = 지난달 1일~이번 달 1일(1월이면 작년 12월)', () => {
    // 2026-12-10(목) 15:30
    const now = local(2026, 12, 10, 15, 30);
    expect(presetRange('yesterday', now)).toEqual({ fromMs: local(2026, 12, 9), toMs: local(2026, 12, 10) });
    expect(presetRange('last_week', now)).toEqual({ fromMs: local(2026, 11, 30), toMs: local(2026, 12, 7) });
    // 일요일(12-13)에는 아직 이번 주 — 지난주는 11-30~12-07.
    expect(presetRange('last_week', local(2026, 12, 13, 23))).toEqual({ fromMs: local(2026, 11, 30), toMs: local(2026, 12, 7) });
    // 월요일(12-14) 0시 = 새 주.
    expect(presetRange('last_week', local(2026, 12, 14, 0))).toEqual({ fromMs: local(2026, 12, 7), toMs: local(2026, 12, 14) });
    expect(presetRange('last_month', now)).toEqual({ fromMs: local(2026, 11, 1), toMs: local(2026, 12, 1) });
    expect(presetRange('last_month', local(2027, 1, 5))).toEqual({ fromMs: local(2026, 12, 1), toMs: local(2027, 1, 1) });
  });

  it('화면 기본 기간 → 프리셋, 보고서 = 메뉴 구역 report, 비교 = 같은 길이 바로 앞, 머리 글자(날 경계면 날짜만)', () => {
    expect(reportPreset({ time: { default_range: '24h', ranges: [], max_range: null } })).toBe('yesterday');
    expect(reportPreset({ time: { default_range: '7d', ranges: [], max_range: null } })).toBe('last_week');
    expect(reportPreset({ time: { default_range: '30d', ranges: [], max_range: null } })).toBe('last_month');
    expect(isReportBoard({ menu: { section: 'report', order: 10, label: 'x' } })).toBe(true);
    expect(isReportBoard({ menu: null })).toBe(false);
    const day = { fromMs: local(2026, 12, 9), toMs: local(2026, 12, 10) };
    expect(describeRange(day)).toBe('2026-12-09');
    expect(describeRange(comparisonRange(day))).toBe('2026-12-08');
    expect(describeRange({ fromMs: local(2026, 11, 30), toMs: local(2026, 12, 7) })).toBe('2026-11-30 ~ 2026-12-06');
    expect(describeRange({ fromMs: local(2026, 12, 9, 10, 5), toMs: local(2026, 12, 9, 11) })).toBe('2026-12-09 10:05 ~ 2026-12-09 11:00');
    expect(isPreset('yesterday', day, local(2026, 12, 10, 9))).toBe(true);
    expect(isPreset('yesterday', day, local(2026, 12, 11, 9))).toBe(false);
  });
});

const META = { engine: 'clickhouse', engine_default_used: true, took_ms: 3, scanned_rows: 1, returned_rows: 1, truncated: false, request_id: 't', from_rollup: true, rollup_interval: '1h' };
const NONE = { defaults: { value: null, bucket: null, tile: null, row: null }, actions: [] };

const COUNT: ContentWidget = {
  id: 'report.blocked_count',
  spec_ref: null,
  title: '차단 건수',
  question: 'q',
  basis: 'rollup',
  availability: { state: 'available', reasons: [] },
  source: { kind: 'stats', request: { version: 'v0', aggregation: { kind: 'count' } }, auto_interval: false, compare: 'previous_period' },
  viz: { kind: 'stat', value: { column: 'count', label: '차단', unit: 'count' } },
  drilldown: null,
  group: 'any',
  interaction: NONE,
};

const TOP: ContentWidget = {
  ...COUNT,
  id: 'report.top_attackers',
  title: '상위 공격자',
  source: { kind: 'stats', request: { version: 'v0', aggregation: { kind: 'group_by', fields: ['src_ip'], metrics: [{ op: 'count' }], limit: 10 } }, auto_interval: false, compare: 'none' },
  viz: { kind: 'top_table', columns: [{ column: 'src_ip', label: '출발지' }, { column: 'count', label: '건수', unit: 'count' }] },
};

const DAILY: ContentBoard = {
  pack_version: 't',
  presentation: 'page',
  id: 'report.daily',
  spec_ref: 'R-D1',
  title: '일일 보안 요약',
  description: null,
  menu: { section: 'report', order: 10, label: '일일 요약' },
  device_types: [],
  enabled: true,
  disabled_reason: null,
  device_selector: false,
  time: { default_range: '24h', ranges: ['24h'], max_range: '7d' },
  refresh_s: 0,
  params: [],
  filter_fields: [],
  layout: {
    columns: 12,
    items: [
      { widget: 'report.blocked_count', x: 0, y: 0, w: 3, h: 2, refresh_s: 0, filter_fields: [] },
      { widget: 'report.top_attackers', x: 0, y: 2, w: 6, h: 5, refresh_s: 0, filter_fields: [] },
    ],
  },
  widgets: { 'report.blocked_count': COUNT, 'report.top_attackers': TOP },
};

function serve(): { body: Record<string, unknown> }[] {
  const calls: { body: Record<string, unknown> }[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
      const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
      const json = (value: unknown, status = 200): Response => new Response(JSON.stringify(value), { status, headers: { 'Content-Type': 'application/json', 'X-Request-Id': 't' } });
      if (url.pathname === '/api/v1/content/boards/report.daily') return json(DAILY);
      if (url.pathname === '/api/v1/dictionaries') return json({ dictionaries: [] });
      if (url.pathname !== '/api/v1/stats/query') return json({ type: 'about:blank', title: 'nope', status: 404 }, 404);
      const body = JSON.parse(String(init?.body)) as Record<string, unknown>;
      calls.push({ body });
      const aggregation = (body['ir'] as { aggregation: { kind: string } }).aggregation;
      if (aggregation.kind === 'count') return json({ meta: META, result: { columns: [{ name: 'count', role: 'metric' }], rows: [[42]] } });
      const rows = Array.from({ length: 8 }, (_, at) => [`10.0.0.${at + 1}`, 100 - at]);
      return json({ meta: META, result: { columns: [{ name: 'src_ip', role: 'dimension' }, { name: 'count', role: 'metric' }], rows } });
    }),
  );
  return calls;
}

const hashQuery = (): URLSearchParams => new URLSearchParams(globalThis.location.hash.split('?')[1] ?? '');

function renderDaily() {
  return render(
    <ContentEnvContext.Provider value={{ ...EMPTY_ENV, listed: true, entitiesReady: true }}>
      <BoardPage boardId="report.daily" />
    </ContentEnvContext.Provider>,
  );
}

beforeEach(() => {
  forgetWidgetData();
  globalThis.location.hash = '#/board/report.daily';
});

afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
  globalThis.location.hash = '';
});

describe('보고서 화면 (J24)', () => {
  it('기간이 없으면 어제(절대 from·to)로 열고 그 기간만 질의, 머리에 기간·비교·생성, 프리셋 단추 눌림, 새로고침은 수동', async () => {
    const calls = serve();
    renderDaily();
    await waitFor(() => expect(hashQuery().get('from')).not.toBeNull());
    const expected = presetRange('yesterday', Date.now());
    expect(Date.parse(hashQuery().get('from') ?? '')).toBe(expected.fromMs);
    expect(Date.parse(hashQuery().get('to') ?? '')).toBe(expected.toMs);
    const head = await screen.findByRole('banner', { name: '보고서 머리' });
    expect(within(head).getByText('일일 보안 요약')).toBeTruthy();
    expect(within(head).getByText(describeRange(expected))).toBeTruthy();
    expect(within(head).getByText(describeRange(comparisonRange(expected)))).toBeTruthy();
    await waitFor(() => expect(within(head).queryByText('읽는 중')).toBeNull());
    await screen.findByText('10.0.0.1');
    // 굴러가는 기본 기간(24h)으로는 한 번도 묻지 않았다 — 처음부터 어제.
    for (const call of calls) {
      const range = (call.body['ir'] as { time_range: { from: string; to: string } }).time_range;
      const from = Date.parse(range.from);
      expect(from === expected.fromMs || from === comparisonRange(expected).fromMs).toBe(true);
    }
    expect(screen.getByRole('button', { name: '어제' }).getAttribute('aria-pressed')).toBe('true');
    expect(screen.getByText('수동')).toBeTruthy();
  });

  it('표는 "더 보기" 없이 상위 전부, "지난 24h"를 고르면 굴러가는 기간, 인쇄 단추 = 브라우저 인쇄, 보고서 표시(data-report)', async () => {
    serve();
    const print = vi.fn();
    vi.stubGlobal('print', print);
    const view = renderDaily();
    await screen.findByText('10.0.0.8');
    expect(screen.queryByRole('button', { name: /더 보기/ })).toBeNull();
    expect(document.documentElement.dataset['report']).toBe('on');
    fireEvent.click(screen.getByRole('button', { name: '인쇄' }));
    expect(print).toHaveBeenCalledTimes(1);
    act(() => {
      screen.getByRole('button', { name: '지난 24h' }).click();
    });
    await waitFor(() => expect(hashQuery().get('range')).toBe('24h'));
    expect(hashQuery().get('from')).toBeNull();
    view.unmount();
    expect(document.documentElement.dataset['report']).toBeUndefined();
  });

  it('인쇄할 때만 라이트 색으로 바꿨다가 되돌린다', async () => {
    serve();
    document.documentElement.dataset['theme'] = 'dark';
    renderDaily();
    await screen.findByText('10.0.0.1');
    act(() => {
      globalThis.dispatchEvent(new Event('beforeprint'));
    });
    expect(document.documentElement.dataset['theme']).toBe('light');
    act(() => {
      globalThis.dispatchEvent(new Event('afterprint'));
    });
    expect(document.documentElement.dataset['theme']).toBe('dark');
    delete document.documentElement.dataset['theme'];
  });

  it('#/report 빈 자리: 보고서 화면이 있으면 첫 보고서로 바꿔 보내고, 없으면 빈 상태', async () => {
    globalThis.location.hash = '#/report';
    const summary = { id: 'report.weekly', title: '주간', description: null, menu: { section: 'report' as const, order: 20, label: '주간 보고' }, enabled: true, disabled_reason: null, presentation: 'page' as const };
    const first = { ...summary, id: 'report.daily', menu: { section: 'report' as const, order: 10, label: '일일 요약' } };
    const { unmount } = render(
      <ContentEnvContext.Provider value={{ ...EMPTY_ENV, listed: true, boards: [summary, first] as never }}>
        <ReportScreen />
      </ContentEnvContext.Provider>,
    );
    // 빈 자리를 기록에 남기지 않는다(location.replace) — 순서가 앞인 일일 요약으로.
    await waitFor(() => expect(globalThis.location.hash).toBe('#/board/report.daily'));
    unmount();
    render(
      <ContentEnvContext.Provider value={{ ...EMPTY_ENV, listed: true }}>
        <ReportScreen />
      </ContentEnvContext.Provider>,
    );
    expect(screen.getByText('보고서는 준비 중이다')).toBeTruthy();
  });
});
