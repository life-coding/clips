/**
 * J43: 통계 빌더(필드 고르기 → IR, 지난 기간 대비, 값 → 검색)와 Monitor › 장비 상태 한 표(수신 + 장비 상태 로그 + 열린 알람) + 장비 옆 패널.
 * fetch는 대역이다(AGENTS.md §6). 대역은 경로·본문으로 답을 고른다 — 모르는 요청은 실패로 드러낸다.
 */
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { Alert, StatsResponse } from '@web/api-client';
import { alertListQuery } from '@web/api-client';
import { DEVICE_STATUS, DEVICE_TYPES, UNREGISTERED } from './fixtures.ts';
import { StatsPage } from '../pages/StatsPage.tsx';
import { MonitorDevicesPage } from '../pages/MonitorDevicesPage.tsx';
import {
  DEFAULT_BUILDER,
  biggestRise,
  changeText,
  compareRows,
  opUnavailable,
  previousTimeRange,
  recommendChart,
  shapeResult,
  toAggregation,
  type BuilderForm,
} from '../stats/builder.ts';
import { alertsByDevice, deviceFromHash, deviceHealth, healthRows, matchesFilter, resourcesByDevice, summarizeHealth } from '../monitor/device-health.ts';
import { drillAction } from '../content/drilldown.ts';
import { hashQuery, parseState } from '../search/state.ts';

const DAY = { from: '2026-12-20T00:00:00.000Z', to: '2026-12-21T00:00:00.000Z', field: 'event_time' } as const;
const form = (partial: Partial<BuilderForm>): BuilderForm => ({ ...DEFAULT_BUILDER, ...partial });

describe('통계 빌더 규칙(builder.ts)', () => {
  it('칸 → IR: 차원 0 = 숫자 타일(건수는 time_series로 추이까지), 1 = top_n, 2 = group_by, 시간 나눔 = time_series', () => {
    expect(toAggregation(form({ dimensions: [] }), DAY)).toMatchObject({ kind: 'time_series', metrics: [{ op: 'count', alias: 'value' }] });
    expect(toAggregation(form({ op: 'distinct_count', metricField: 'src_ip', dimensions: [] }), DAY)).toEqual({ kind: 'distinct_count', field: 'src_ip', approximate: true });
    expect(toAggregation(form({ dimensions: ['src_ip'], limit: 5 }), DAY)).toEqual({ kind: 'top_n', field: 'src_ip', metric: { op: 'count', alias: 'value' }, order: 'desc', limit: 5 });
    expect(toAggregation(form({ op: 'sum', metricField: 'bytes', dimensions: ['device_id', 'action'] }), DAY)).toMatchObject({ kind: 'group_by', fields: ['device_id', 'action'], metrics: [{ op: 'sum', field: 'bytes', alias: 'value' }], sort: [{ key: 'value', order: 'desc' }] });
    expect(toAggregation(form({ dimensions: ['device_id'], split: 'auto', limit: 8 }), DAY)).toEqual({ kind: 'time_series', interval: '5m', metrics: [{ op: 'count', alias: 'value' }], group_by: ['device_id'], limit: 8 });
    // 빈 칸은 빠진다(기준 1을 비우고 기준 2만 골라도 차원 하나).
    expect(toAggregation(form({ dimensions: ['', 'action'] }), DAY)).toMatchObject({ kind: 'top_n', field: 'action' });
  });

  it('보낼 수 없는 조합은 이유와 함께 막는다', () => {
    expect(() => toAggregation(form({ op: 'max', metricField: '' }), DAY)).toThrow('최대에는 대상 필드가 필요하다.');
    expect(() => toAggregation(form({ dimensions: ['src_ip', 'src_ip'] }), DAY)).toThrow('같은 필드를 두 번');
    expect(opUnavailable('avg', { dimensions: [], split: null })).toMatch(/평균은/);
    expect(opUnavailable('avg', { dimensions: ['device_id'], split: null })).toBeNull();
    expect(() => toAggregation(form({ op: 'avg', metricField: 'cpu_usage', dimensions: [] }), DAY)).toThrow(/평균은/);
  });

  it('차트 추천: 시간 → 선, 범주 1 → 막대, 범주 2 → 교차표, 차원 0 → 숫자 타일', () => {
    expect(recommendChart(form({ dimensions: [] }))).toBe('tile');
    expect(recommendChart(form({ dimensions: ['src_ip'] }))).toBe('bar');
    expect(recommendChart(form({ dimensions: ['src_ip', 'action'] }))).toBe('matrix');
    expect(recommendChart(form({ dimensions: ['src_ip'], split: '1h' }))).toBe('line');
  });

  it('지난 기간: 달력 하루면 앞 하루, 굴러가는 기간이면 같은 길이 바로 앞(대시보드와 같은 규칙)', () => {
    const rolling = { from: '2026-12-20T10:30:00.000Z', to: '2026-12-20T16:30:00.000Z', field: 'event_time' } as const;
    expect(previousTimeRange(rolling)).toEqual({ from: '2026-12-20T04:30:00.000Z', to: '2026-12-20T10:30:00.000Z', field: 'event_time' });
    const prev = previousTimeRange(DAY);
    expect(Date.parse(prev.to)).toBe(Date.parse(DAY.from));
    expect(Date.parse(prev.to) - Date.parse(prev.from)).toBe(86_400_000);
  });

  it('시계열 결과는 빈 버킷을 0으로 채우고(건수), 표는 계열마다 기간 합계', () => {
    const response: StatsResponse = {
      meta: { engine: 'clickhouse', engine_default_used: false, took_ms: 3, scanned_rows: 10, returned_rows: 2, truncated: false, from_rollup: true },
      result: {
        columns: [
          { name: 'bucket_start', role: 'bucket' },
          { name: 'value', role: 'metric' },
        ],
        rows: [
          ['2026-12-20T00:00:00Z', 4],
          ['2026-12-20T02:00:00Z', 6],
        ],
      },
    };
    const shaped = shapeResult(response, form({ dimensions: [], split: '1h' }), DAY);
    expect(shaped.bucketsMs).toHaveLength(24);
    expect(shaped.series[0]?.values.slice(0, 3)).toEqual([4, 0, 6]);
    expect(shaped.total).toBe(10);
  });

  it('지난 기간과 맞추기: 증감·신규, 지난 결과가 상한에 꽉 찼으면 없는 항목은 신규가 아니라 이전 상위 밖', () => {
    const now = [
      { key: 'a', dims: [{ field: 'src_ip', value: 'a' }], value: 120 },
      { key: 'b', dims: [{ field: 'src_ip', value: 'b' }], value: 50 },
    ];
    const before = [{ key: 'a', dims: [{ field: 'src_ip', value: 'a' }], value: 100 }];
    const changes = compareRows(now, before, false);
    expect(changeText(changes.get('a'), String)).toBe('▲ +20 (+20.0%)');
    expect(changeText(changes.get('b'), String)).toBe('신규');
    expect(changeText(compareRows(now, before, true).get('b'), String)).toBe('이전 상위 밖');
    // 지난 기간은 상위 N의 5배를 묻는다(교차표는 1000).
    expect(toAggregation(form({ dimensions: ['src_ip'], limit: 10 }), DAY, { comparison: true })).toMatchObject({ kind: 'top_n', limit: 50 });
    expect(toAggregation(form({ dimensions: ['src_ip', 'action'] }), DAY, { comparison: true })).toMatchObject({ kind: 'group_by', limit: 1000 });
    expect(biggestRise(now, changes)?.row.key).toBe('b');
  });
});

// ------------------------------------------------------------------ 화면

interface Call {
  readonly method: string;
  readonly url: URL;
  readonly body: unknown;
}

function stub(answer: (call: Call) => unknown): Call[] {
  const calls: Call[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
      const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
      const call = { method: init?.method ?? 'GET', url, body: init?.body === undefined ? undefined : JSON.parse(String(init.body)) };
      calls.push(call);
      const payload = answer(call);
      if (payload === undefined) return new Response(JSON.stringify({ type: 'urn:problem:test.unknown', title: 'x', status: 404 }), { status: 404, headers: { 'Content-Type': 'application/problem+json' } });
      return new Response(JSON.stringify(payload), { status: 200, headers: { 'Content-Type': 'application/json', 'X-Request-Id': 't' } });
    }),
  );
  return calls;
}

const META = { engine: 'clickhouse', engine_default_used: false, took_ms: 4, scanned_rows: 100, returned_rows: 2, truncated: false, from_rollup: true, rollup_interval: '1h' } as const;

afterEach(() => {
  vi.unstubAllGlobals();
  globalThis.location.hash = '';
});

describe('Analysis › 통계 빌더 화면', () => {
  beforeEach(() => {
    globalThis.location.hash = '#/analysis/stats';
  });

  it('필드만 골라 교차표를 만들고, 지난 기간 대비 증감을 표에 보이며, 칸을 누르면 두 값의 로그 검색으로 간다', async () => {
    const calls = stub((call) => {
      if (call.url.pathname !== '/api/v1/stats/query') return undefined;
      const body = call.body as { time_range: { from: string } };
      const previous = Date.parse(body.time_range.from) < Date.now() - 1.5 * 86_400_000;
      return {
        meta: META,
        result: {
          columns: [
            { name: 'device_id', role: 'dimension' },
            { name: 'action', role: 'dimension' },
            { name: 'value', role: 'metric' },
          ],
          rows: previous ? [[1, 'deny', 100]] : [[1, 'deny', 150], [1, 'allow', 40]],
        },
      } satisfies StatsResponse;
    });
    render(<StatsPage />);
    fireEvent.change(screen.getByLabelText('기준 1'), { target: { value: 'device_id' } });
    fireEvent.change(screen.getByLabelText('기준 2'), { target: { value: 'action' } });
    expect(screen.getByText('추천 그림: 교차표(히트맵)')).toBeTruthy();
    await act(async () => {
      screen.getByText('집계 실행').click();
    });
    await waitFor(() => expect(screen.getByRole('columnheader', { name: /증감/ })).toBeTruthy());
    const sent = calls.filter((call) => call.url.pathname === '/api/v1/stats/query');
    expect(sent).toHaveLength(2);
    expect((sent[0]?.body as { aggregation: unknown }).aggregation).toMatchObject({ kind: 'group_by', fields: ['device_id', 'action'] });
    expect(screen.getAllByText('▲ +50 (+50.0%)').length).toBeGreaterThan(0);
    expect(screen.getAllByText('신규').length).toBeGreaterThan(0);
    // 교차표 칸(1 × deny)을 누르면 두 조건으로 검색.
    const cell = screen.getAllByRole('button').find((button) => /150/.test(button.textContent ?? '') && button.closest('table') !== null);
    expect(cell).toBeTruthy();
    act(() => cell?.click());
    const state = parseState(hashQuery(globalThis.location.hash));
    expect(state?.chips.map((chip) => [chip.field, chip.value])).toEqual([
      ['device_id', 1],
      ['action', 'deny'],
    ]);
  });

  it('자주 쓰는 통계 "전체 건수"는 숫자 타일 + 지난 기간 타일을 그린다', async () => {
    stub((call) =>
      call.url.pathname === '/api/v1/stats/query'
        ? ({ meta: META, result: { columns: [{ name: 'bucket_start', role: 'bucket' }, { name: 'value', role: 'metric' }], rows: [] } } satisfies StatsResponse)
        : undefined,
    );
    render(<StatsPage />);
    act(() => screen.getByRole('button', { name: '전체 건수' }).click());
    expect(screen.getByText('추천 그림: 숫자 타일')).toBeTruthy();
    await act(async () => {
      screen.getByText('집계 실행').click();
    });
    await waitFor(() => expect(screen.getByRole('heading', { name: '지난 기간' })).toBeTruthy());
    expect(screen.getAllByText('0').length).toBeGreaterThan(0);
  });

  it('지난 기간 대비를 끄면 한 번만 묻는다', async () => {
    const calls = stub((call) => (call.url.pathname === '/api/v1/stats/query' ? ({ meta: META, result: { columns: [{ name: 'src_ip', role: 'dimension' }, { name: 'value', role: 'metric' }], rows: [['203.0.113.45', 3]] } } satisfies StatsResponse) : undefined));
    render(<StatsPage />);
    fireEvent.click(screen.getByLabelText('지난 기간 대비'));
    await act(async () => {
      screen.getByText('집계 실행').click();
    });
    await waitFor(() => expect(screen.getAllByText('203.0.113.45').length).toBeGreaterThan(0));
    expect(calls.filter((call) => call.url.pathname === '/api/v1/stats/query')).toHaveLength(1);
    expect(screen.queryByRole('columnheader', { name: /증감/ })).toBeNull();
  });
});

// ------------------------------------------------------------------ Monitor › 장비 상태

function alert(id: string, partial: Partial<Alert> = {}): Alert {
  return {
    id,
    tenant_id: 0,
    site_id: 0,
    rule_id: 'fw.mass_block_same_src',
    rule_version: 1,
    rule_title: '방화벽: 같은 출발지 대량 차단',
    kind: 'realtime',
    severity: 'high',
    scope_type: 'device',
    scope_id: '1',
    scope_name: 'hq-fw-01',
    group_values: [],
    handling_state: 'new',
    condition_state: 'active',
    assignee: null,
    count: 10,
    fire_count: 1,
    reopen_count: 0,
    first_at: '2026-12-21T10:02:14Z',
    last_at: '2026-12-21T10:07:51Z',
    in_maintenance: false,
    late_evaluated: false,
    resolution: null,
    parent_alert_id: null,
    updated_at: '2026-12-21T10:07:51Z',
    ...partial,
  };
}

describe('장비 상태 판정(device-health.ts)', () => {
  const [fw, never, ddos] = DEVICE_STATUS.devices as [typeof DEVICE_STATUS.devices[number], typeof DEVICE_STATUS.devices[number], typeof DEVICE_STATUS.devices[number]];

  it('장애 > 끊김 > 경고 > 모름 > 받은 적 없음 > 정상, 이유를 함께', () => {
    expect(deviceHealth(fw, undefined, { cpu: 40, memory: 50 }, 300)).toMatchObject({ health: 'ok', reasons: [] });
    expect(deviceHealth(fw, undefined, { cpu: 85, memory: 50 }, 300)).toMatchObject({ health: 'warning', reasons: ['CPU 최고 85% (경보 80%)'] });
    expect(deviceHealth(fw, { open: 1, worst: 'critical' }, null, 300).health).toBe('down');
    expect(deviceHealth(ddos, undefined, undefined, 300)).toMatchObject({ health: 'stale', reasons: ['로그 끊김 — 기준 5분 넘게 안 들어옴'] });
    // 끊긴 장비에 심각 알람까지 있으면 장애가 이긴다.
    expect(deviceHealth(ddos, { open: 2, worst: 'fatal' }, undefined, 300)).toMatchObject({ health: 'down', reasons: ['열린 알람 2건 · 최고 심각도 치명', '로그 끊김 — 기준 5분 넘게 안 들어옴'] });
    expect(deviceHealth(never, undefined, undefined, 300).health).toBe('never');
  });

  it('FX8: 끊김 이유는 그 장비의 기준(평소 간격으로 배운 기준 — 알람과 같다), 칸이 없으면 응답의 기본 기준', () => {
    expect(deviceHealth({ ...ddos, stale_after_seconds: 1200 }, undefined, undefined, 300).reasons).toEqual(['로그 끊김 — 기준 20분 넘게 안 들어옴']);
    expect(deviceHealth(ddos, undefined, undefined, 300).reasons).toEqual(['로그 끊김 — 기준 5분 넘게 안 들어옴']);
  });

  it('열린 장비 알람만 센다(닫힌 것·장비가 아닌 대상은 뺀다), 표는 문제 있는 것이 위로', () => {
    const map = alertsByDevice([
      alert('A-1'),
      alert('A-2', { severity: 'medium' }),
      alert('A-3', { handling_state: 'resolved', severity: 'fatal' }),
      alert('A-4', { scope_type: 'listener', scope_id: '1' }),
    ]);
    expect(map.get(1)).toEqual({ open: 2, worst: 'high' });
    const rows = healthRows(DEVICE_STATUS.devices, map, resourcesByDevice([{ device_id: 1, cpu_max: 30, memory_max: null }]), 300);
    expect(rows.map((row) => [row.device.name, row.health])).toEqual([
      ['dc-ddos-01', 'stale'],
      ['hq-fw-01', 'warning'],
      ['branch-fw-07', 'never'],
    ]);
    expect(summarizeHealth(rows)).toMatchObject({ stale: 1, warning: 1, never: 1, ok: 0, disconnected: 1 });
    // 끊긴 장비가 심각 알람으로 장애가 돼도 끊김 수에 든다(끊김 0으로 가려지지 않게).
    const worse = healthRows(DEVICE_STATUS.devices, alertsByDevice([alert('A-7', { scope_id: '6', severity: 'critical' })]), null, 300);
    expect(summarizeHealth(worse)).toMatchObject({ down: 1, stale: 0, disconnected: 1 });
    expect(worse.filter((row) => matchesFilter(row, 'stale')).map((row) => row.device.name)).toEqual(['dc-ddos-01']);
    // 받은 적 없는 장비에 자원 로그가 있으면 그 값도 본다(장애).
    expect(healthRows(DEVICE_STATUS.devices, new Map(), resourcesByDevice([{ device_id: 4, cpu_max: 99 }]), 300)[0]?.device.name).toBe('branch-fw-07');
  });

  it('주소 ?device= 는 숫자만 읽는다', () => {
    expect(deviceFromHash('#/monitor/devices?device=6')).toBe(6);
    expect(deviceFromHash('#/monitor/devices?device=6;x')).toBeNull();
    expect(deviceFromHash('#/monitor/devices')).toBeNull();
  });

  it('통합 모니터링의 장비 행 → Monitor › 장비 상태의 그 장비 옆 패널(MO-K3), 알람 목록 인자는 scope_type·scope_id', () => {
    const drilldown = { default: 'open', actions: [{ kind: 'open', label: '장비' }], target: { screen: 'monitor.devices' }, pass: [], filter: null, time: 'board' } as never;
    const context = { board: { params: [] }, state: { range: { kind: 'relative', text: '1h' }, device: null, params: {} }, range: { fromMs: 0, toMs: 1 }, conditions: { device: null, params: new Map() } } as never;
    expect(drillAction(drilldown, { device_id: 6, name: 'dc-ddos-01' }, context)).toEqual({ kind: 'href', href: '#/monitor/devices?device=6' });
    expect(drillAction(drilldown, { name: 'x' }, context)).toEqual({ kind: 'href', href: '#/monitor/devices' });
    expect(alertListQuery({ scope: { type: 'device', id: '6' }, limit: 10 })).toBe('?scope_type=device&scope_id=6&limit=10');
  });
});

describe('Monitor › 장비 상태 한 표 + 옆 패널', () => {
  function answer(call: Call): unknown {
    const path = call.url.pathname;
    if (path === '/api/v1/devices/status') return DEVICE_STATUS;
    if (path === '/api/v1/devices/unregistered') return UNREGISTERED;
    if (path === '/api/v1/device-types') return { device_types: DEVICE_TYPES };
    if (path === '/api/v1/alerts') {
      // 패널의 최근 알람은 scope로 거른다. 목록 폴링은 열린 것 전부.
      if (call.url.searchParams.get('scope_type') === 'device') return { alerts: [alert('A-9', { scope_id: call.url.searchParams.get('scope_id') ?? '1', handling_state: 'resolved', rule_title: '장비 로그 끊김' })], page: { next_cursor: null, has_more: false } };
      return { alerts: [alert('A-1', { severity: 'critical' })], page: { next_cursor: null, has_more: false } };
    }
    if (path === '/api/v1/stats/query') {
      const aggregation = (call.body as { ir: { aggregation: { kind: string; field?: string } } }).ir.aggregation;
      if (aggregation.kind === 'group_by') return { meta: META, result: { columns: [{ name: 'device_id', role: 'dimension' }, { name: 'cpu_max', role: 'metric' }, { name: 'memory_max', role: 'metric' }], rows: [[1, 42, 61]] } };
      if (aggregation.kind === 'top_n') return { meta: META, result: { columns: [{ name: aggregation.field ?? 'x', role: 'dimension' }, { name: 'count', role: 'metric' }], rows: [[aggregation.field === 'signature' ? 'SQL Injection' : '198.18.0.45', 12]] } };
      return { meta: META, result: { columns: [{ name: 'bucket_start', role: 'bucket' }, { name: 'category', role: 'dimension' }, { name: 'count', role: 'metric' }], rows: [] } };
    }
    return undefined;
  }

  it('수신·알람·자원을 합친 상태로 그리고, 문제 있는 것이 위로 간다', async () => {
    stub(answer);
    render(<MonitorDevicesPage />);
    await waitFor(() => expect(screen.getAllByText('장애').length).toBeGreaterThan(1));
    const table = screen.getByRole('table', { name: '장비 상태' });
    const names = within(table).getAllByRole('row').slice(1).map((row) => row.querySelectorAll('td')[1]?.textContent);
    expect(names).toEqual(['hq-fw-01', 'dc-ddos-01', 'branch-fw-07']);
    expect(within(table).getByText('42%')).toBeTruthy();
    expect(within(table).getByText('열린 알람 1건 · 최고 심각도 심각')).toBeTruthy();
    // 상태 열은 글자가 아니라 나쁜 순위로 정렬한다(2026-12-29): 오름차순 = 문제 있는 것이 위로, 내림차순 = 거꾸로.
    fireEvent.click(screen.getByRole('button', { name: '상태 열 메뉴' }));
    const menu = within(screen.getByRole('dialog', { name: '상태 열 메뉴' }));
    fireEvent.click(menu.getByRole('button', { name: '내림차순 정렬' }));
    const after = within(table).getAllByRole('row').slice(1).map((row) => row.querySelectorAll('td')[1]?.textContent);
    expect(after).toEqual(['branch-fw-07', 'dc-ddos-01', 'hq-fw-01']);
    // 장비 상태는 상태·유형으로 묶어 본다.
    expect(menu.getByRole('button', { name: '이 열로 묶기' })).toBeTruthy();
  });

  it('FX8: 받은 적 없음은 끊김과 따로 센다(요약 타일 다섯)', async () => {
    stub(answer);
    render(<MonitorDevicesPage />);
    const tiles = await screen.findByRole('region', { name: '장비 상태 요약' });
    await waitFor(() => expect(tiles.querySelectorAll('.ds-tile')).toHaveLength(5));
    const tileOf = (label: string) =>
      [...tiles.querySelectorAll('.ds-tile')].find((tile) => tile.querySelector('.ds-tile__label')?.textContent === label) as HTMLElement;
    await waitFor(() => expect(tileOf('받은 적 없음').textContent).toContain('1'));
    expect(tileOf('끊김').textContent).toContain('1');
    expect(tiles.className).toContain('ds-grid--tiles-5');
  });

  it('행을 누르면 오른쪽 패널에 원인·상위 공격·차단·최근 알람이 열린다(화면을 떠나지 않는다)', async () => {
    const calls = stub(answer);
    render(<MonitorDevicesPage />);
    await waitFor(() => expect(screen.getByText('dc-ddos-01')).toBeTruthy());
    act(() => screen.getByText('dc-ddos-01').click());
    const panel = await screen.findByRole('complementary', { name: '장비 dc-ddos-01 상세' });
    expect(within(panel).getByText('로그 끊김 — 기준 5분 넘게 안 들어옴')).toBeTruthy();
    await waitFor(() => expect(within(panel).getByText('SQL Injection')).toBeTruthy());
    expect(within(panel).getByText('198.18.0.45')).toBeTruthy();
    expect(within(panel).getByText('장비 로그 끊김')).toBeTruthy();
    expect(calls.some((call) => call.url.pathname === '/api/v1/alerts' && call.url.searchParams.get('scope_id') === '6')).toBe(true);
    expect(globalThis.location.hash).toBe('');
  });

  it('갱신이 실패하면 마지막 값을 그대로 두고 "갱신 실패"를 알린다(장애가 정상으로 떨어지지 않는다)', async () => {
    let failing = false;
    stub((call) => (failing && call.url.pathname !== '/api/v1/device-types' ? undefined : answer(call)));
    render(<MonitorDevicesPage />);
    const table = await screen.findByRole('table', { name: '장비 상태' });
    await waitFor(() => expect(within(table).getByText('열린 알람 1건 · 최고 심각도 심각')).toBeTruthy());
    await waitFor(() => expect(within(table).getByText('42%')).toBeTruthy());
    failing = true;
    act(() => screen.getByRole('button', { name: '새로 고침' }).click());
    await screen.findByText(/^수신 갱신 실패 /);
    await screen.findByText(/^알람 갱신 실패 /);
    await screen.findByText(/^자원 갱신 실패 /);
    const after = screen.getByRole('table', { name: '장비 상태' });
    expect(within(after).getByText('hq-fw-01')).toBeTruthy();
    expect(within(after).getByText('열린 알람 1건 · 최고 심각도 심각')).toBeTruthy();
    expect(within(after).getByText('42%')).toBeTruthy();
    failing = false;
    act(() => screen.getByRole('button', { name: '새로 고침' }).click());
    await waitFor(() => expect(screen.queryByText(/갱신 실패 /)).toBeNull());
  });

  it('주소 ?device= 로 들어오면 그 장비의 패널이 바로 열린다', async () => {
    globalThis.location.hash = '#/monitor/devices?device=1';
    stub(answer);
    render(<MonitorDevicesPage />);
    const panel = await screen.findByRole('complementary', { name: '장비 hq-fw-01 상세' });
    expect(within(panel).getByText('열린 알람 1건 · 최고 심각도 심각')).toBeTruthy();
  });
});
