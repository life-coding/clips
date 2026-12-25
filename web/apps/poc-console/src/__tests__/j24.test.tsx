/**
 * J24 Report: 달력 프리셋(어제·지난주·지난달, 시스템 시간대 — J40 RP-D3), 주소의 절대 from·to, 머리(기간·비교·생성), 수동 새로고침, 표 펼침,
 * 인쇄 단추·인쇄 표시, `#/report` → 첫 보고서. fetch 대역(AGENTS.md §6).
 */
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ContentBoard, ContentWidget } from '@web/api-client';
import { BoardPage } from '../content/BoardPage.tsx';
import { ContentEnvContext, EMPTY_ENV } from '../content/environment.tsx';
import { comparisonRange, customRange, describeRange, isPreset, isReportBoard, lastDayInput, matchingPreset, parsePreset, presetRange, reportPreset, zonedMs } from '../content/report.ts';
import { ReportScreen } from '../content/screens.tsx';
import { forgetWidgetData } from '../content/useWidgetData.ts';

/** 시스템 시간대(기본 Asia/Seoul)의 벽시계 시각 — 브라우저(테스트 기계) 시간대와 상관없다(J40 RP-D3). */
const local = (y: number, m: number, d: number, h = 0, min = 0): number => zonedMs(y, m, d, h, min);

describe('달력 프리셋 (시스템 시간대)', () => {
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

  it('화면 기본 기간 → 프리셋, 보고서 = 메뉴 구역 report, 비교 = 달력 단위(하루면 그 전날, J40), 머리 글자(날 경계면 날짜만)', () => {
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

  it('J38: preset= 값은 아는 것만, 기간 → 맞는 프리셋, 직접 지정 날 범위(끝 날 포함·없는 날·최대 기간)', () => {
    expect(parsePreset('last_month')).toBe('last_month');
    expect(parsePreset('constructor')).toBeNull();
    expect(parsePreset(null)).toBeNull();
    const now = local(2026, 12, 10, 15, 30);
    expect(matchingPreset(presetRange('last_week', now), now)).toBe('last_week');
    expect(matchingPreset({ fromMs: local(2026, 12, 1), toMs: local(2026, 12, 4) }, now)).toBeNull();
    expect(customRange('2026-12-01', '2026-12-03', null)).toEqual({ fromMs: local(2026, 12, 1), toMs: local(2026, 12, 4) });
    expect(customRange('2026-12-03', '2026-12-03', null)).toEqual({ fromMs: local(2026, 12, 3), toMs: local(2026, 12, 4) });
    expect(customRange('2026-02-30', '2026-03-01', null)).toEqual({ error: '시작 날과 끝 날을 모두 고른다' });
    expect(customRange('', '2026-03-01', null)).toEqual({ error: '시작 날과 끝 날을 모두 고른다' });
    expect(customRange('2026-12-05', '2026-12-01', null)).toEqual({ error: '끝 날이 시작 날보다 앞이다' });
    expect(customRange('2026-09-01', '2026-12-31', 90 * 86_400_000)).toEqual({ error: '최대 90일까지 고를 수 있다' });
    expect('error' in customRange('2026-10-02', '2026-12-30', 90 * 86_400_000)).toBe(false);
    expect(lastDayInput({ fromMs: local(2026, 12, 1), toMs: local(2026, 12, 4) })).toBe('2026-12-03');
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

  it('표는 "더 보기" 없이 상위 전부, 기간 단추는 어제·지난주·지난달·직접 지정 모두, 인쇄 단추 = 브라우저 인쇄, 보고서 표시(data-report)', async () => {
    serve();
    const print = vi.fn();
    vi.stubGlobal('print', print);
    const view = renderDaily();
    await screen.findByText('10.0.0.8');
    expect(screen.queryByRole('button', { name: /더 보기/ })).toBeNull();
    expect(document.documentElement.dataset['report']).toBe('on');
    fireEvent.click(screen.getByRole('button', { name: '인쇄' }));
    expect(print).toHaveBeenCalledTimes(1);
    // J38: 프리셋 셋과 직접 지정이 늘 함께 보인다(굴러가는 기간 단추는 없다).
    const group = screen.getByRole('group', { name: '보고 기간' });
    expect(within(group).getAllByRole('button').map((button) => button.textContent)).toEqual(['어제', '지난주', '지난달', '직접 지정']);
    act(() => {
      within(group).getByRole('button', { name: '지난주' }).click();
    });
    const week = presetRange('last_week', Date.now());
    await waitFor(() => expect(Date.parse(hashQuery().get('from') ?? '')).toBe(week.fromMs));
    expect(Date.parse(hashQuery().get('to') ?? '')).toBe(week.toMs);
    expect(hashQuery().get('range')).toBeNull();
    await waitFor(() => expect(within(group).getByRole('button', { name: '지난주' }).getAttribute('aria-pressed')).toBe('true'));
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

  it('직접 지정(J38): 날 두 칸 + 적용, 끝 날 포함, 화면 최대 기간을 넘으면 이유를 적고 적용하지 않는다', async () => {
    serve();
    renderDaily();
    await screen.findByText('10.0.0.1');
    act(() => {
      screen.getByRole('button', { name: '직접 지정' }).click();
    });
    const form = screen.getByRole('form', { name: '직접 지정 기간' });
    const apply = within(form).getByRole('button', { name: '적용' });
    // 프리셋과 같은 기간으로 채워져 있고, 바꾸기 전에는 적용할 것이 없다.
    expect((apply as HTMLButtonElement).disabled).toBe(true);
    fireEvent.change(within(form).getByLabelText('시작 날'), { target: { value: '2026-12-01' } });
    fireEvent.change(within(form).getByLabelText('끝 날(포함)'), { target: { value: '2026-12-03' } });
    act(() => {
      apply.click();
    });
    await waitFor(() => expect(Date.parse(hashQuery().get('from') ?? '')).toBe(local(2026, 12, 1)));
    expect(Date.parse(hashQuery().get('to') ?? '')).toBe(local(2026, 12, 4));
    expect(screen.getByRole('button', { name: '직접 지정' }).getAttribute('aria-pressed')).toBe('true');
    // 이 화면의 max_range는 7d — 10일은 막는다.
    const again = screen.getByRole('form', { name: '직접 지정 기간' });
    fireEvent.change(within(again).getByLabelText('끝 날(포함)'), { target: { value: '2026-12-10' } });
    expect(within(again).getByRole('alert').textContent).toMatch(/최대 7일/);
    expect((within(again).getByRole('button', { name: '적용' }) as HTMLButtonElement).disabled).toBe(true);
    fireEvent.change(within(again).getByLabelText('끝 날(포함)'), { target: { value: '2026-11-20' } });
    expect(within(again).getByRole('alert').textContent).toMatch(/끝 날이 시작 날보다 앞/);
  });

  it('옛 주소가 남긴 preset=(J38)은 그 프리셋으로 열고, 굴러가는 기간(range=)은 칩으로 남긴다', async () => {
    serve();
    globalThis.location.hash = '#/board/report.daily?preset=last_week';
    const view = renderDaily();
    const week = presetRange('last_week', Date.now());
    await waitFor(() => expect(Date.parse(hashQuery().get('from') ?? '')).toBe(week.fromMs));
    expect(hashQuery().get('preset')).toBeNull();
    view.unmount();

    forgetWidgetData();
    globalThis.location.hash = '#/board/report.daily?range=24h';
    renderDaily();
    await screen.findByText('10.0.0.1');
    expect(screen.getByText('지난 24h')).toBeTruthy();
    for (const name of ['어제', '지난주', '지난달', '직접 지정']) expect(screen.getByRole('button', { name }).getAttribute('aria-pressed')).toBe('false');
    act(() => {
      screen.getByRole('button', { name: '기간 해제' }).click();
    });
    await waitFor(() => expect(Date.parse(hashQuery().get('from') ?? '')).toBe(presetRange('yesterday', Date.now()).fromMs));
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
