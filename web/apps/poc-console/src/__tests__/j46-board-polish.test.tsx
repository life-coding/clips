/**
 * J46 보드 다듬기: 0건 이유 4종(+ 모름·행 조건), 보드 단위 한 번 읽기, 개체 칸 = 옆 패널·범주 칸 = 거르기(README §4.18 G7),
 * 제목 아래 한 줄(G8), 엔진 고르기 숨김(SS-D24), Journal 모드 유실 범위 줄(ST-K3·ST-K7). fetch 대역 — 네트워크에 기대지 않는다(AGENTS.md §6).
 */
import { render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { ContentEntity, ContentFilterField, ContentWidget, DeviceReceiveStatus } from '@web/api-client';
import { firstLine } from '../content/BoardPage.tsx';
import { DeviceProbeContext, DeviceStatusProbe, EmptyReason, causeText } from '../content/EmptyReason.tsx';
import { emptyCause, type EmptyInput } from '../content/emptyReason.ts';
import { defaultPlan, isCategoryColumn, type PlanContext } from '../content/interaction.ts';
import { JournalLossNote, JOURNAL_LOSS } from '../monitor/SystemInfoCard.tsx';
import { engineToolsEnabled } from '../tools.ts';

afterEach(() => {
  vi.unstubAllGlobals();
});

const HOUR = 3_600_000;
const NOW = Date.parse('2026-12-26T12:00:00Z');
const RANGE = { fromMs: NOW - 24 * HOUR, toMs: NOW };

function device(partial: Partial<DeviceReceiveStatus>): DeviceReceiveStatus {
  return { device_id: 1, device_type_code: 1, eps: null, last_received_at: null, last_received_date: null, name: 'fw-1', state: 'receiving', ...partial };
}

const FIREWALL = { code: 1, display_name: '방화벽', name: 'NGFW', registered: true };
const IPS = { code: 2, display_name: 'IPS', name: 'IPS', registered: true };

function input(partial: Partial<EmptyInput>): EmptyInput {
  return {
    widget: { device_types: { items: [FIREWALL], source: 'declared' }, availability: { state: 'available', reasons: [] } },
    scopeCodes: null,
    snapshot: { devices: [device({ last_received_at: new Date(NOW - HOUR).toISOString() })], hasMore: false },
    range: RANGE,
    rawRows: 0,
    ...partial,
  };
}

describe('0건 이유 (J46, P3·DB-K4)', () => {
  it('① 이 유형 장비가 등록돼 있지 않다 — 유형 칩만으로(질의 없이) 안다', () => {
    const cause = emptyCause(input({ widget: { device_types: { items: [{ ...IPS, registered: false }], source: 'declared' }, availability: { state: 'available', reasons: [] } }, snapshot: null }));
    expect(cause).toEqual({ kind: 'no_device', types: ['IPS'] });
    expect(causeText(cause)).toBe('IPS 장비가 등록돼 있지 않아 0건이다');
  });

  it('① 유형을 모르면 수신 상태에서 그 유형(보기 유형)의 장비가 하나도 없을 때', () => {
    const widget = { device_types: { items: [], source: 'none' as const }, availability: { state: 'available' as const, reasons: [] } };
    expect(emptyCause(input({ widget, scopeCodes: [2] })).kind).toBe('no_device');
    // 첫 쪽만 읽었으면(장비 > 상한) "없다"고 말하지 않는다.
    expect(emptyCause(input({ widget, scopeCodes: [2], snapshot: { devices: [device({})], hasMore: true } })).kind).toBe('unknown');
  });

  it('② 장비는 있는데 기간 안에 받은 로그가 없다 — 받은 적 없음 / 마지막 수신이 기간 전', () => {
    const never = emptyCause(input({ snapshot: { devices: [device({ state: 'never' })], hasMore: false } }));
    expect(never).toEqual({ kind: 'no_receive', devices: 1, lastMs: null });
    expect(causeText(never)).toBe('장비 1대가 이 기간에 로그를 보내지 않았다 (받은 적 없음)');
    const old = NOW - 72 * HOUR;
    const stale = emptyCause(input({ snapshot: { devices: [device({ state: 'stale', last_received_at: new Date(old).toISOString() }), device({ device_id: 2, last_received_date: '2026-12-20' })], hasMore: false } }));
    expect(stale).toEqual({ kind: 'no_receive', devices: 2, lastMs: old });
    // 다른 유형 장비의 수신은 세지 않는다.
    const other = emptyCause(input({ snapshot: { devices: [device({ state: 'never' }), device({ device_id: 9, device_type_code: 2, last_received_at: new Date(NOW).toISOString() })], hasMore: false } }));
    expect(other.kind).toBe('no_receive');
  });

  it('③ 수신은 있는데 조건에 맞는 로그가 없다 / 받은 행을 표의 행 조건이 모두 걸렀다', () => {
    expect(emptyCause(input({}))).toEqual({ kind: 'no_match', rowFiltered: false });
    expect(causeText({ kind: 'no_match', rowFiltered: false })).toBe('로그는 들어오지만 이 카드 조건에 맞는 것이 없다');
    expect(emptyCause(input({ rawRows: 3, snapshot: null }))).toEqual({ kind: 'no_match', rowFiltered: true });
  });

  it('④ 필드가 매핑되지 않았다(server가 field_missing을 줄 때만) — 수신이 있어도 매핑이 먼저다', () => {
    const widget = { device_types: { items: [FIREWALL], source: 'declared' as const }, availability: { state: 'available' as const, reasons: [{ code: 'field_missing' as const, detail: 'threat_zone이 방화벽 로그 유형에 없다' }] } };
    expect(emptyCause(input({ widget }))).toEqual({ kind: 'unmapped', detail: 'threat_zone이 방화벽 로그 유형에 없다' });
    // 장비가 없거나 받지 않았으면 그쪽이 먼저다.
    expect(emptyCause(input({ widget, snapshot: { devices: [device({ state: 'never' })], hasMore: false } })).kind).toBe('no_receive');
  });

  it('모르면 "없다"고 말하지 않는다: 수신 상태를 못 읽었다 / 마지막 수신이 기간 뒤(지난 기간 보고서)', () => {
    expect(emptyCause(input({ snapshot: null })).kind).toBe('unknown');
    const report = { fromMs: NOW - 30 * 24 * HOUR, toMs: NOW - 20 * 24 * HOUR };
    expect(emptyCause(input({ range: report })).kind).toBe('unknown');
    expect(causeText({ kind: 'unknown' })).toBe('이 기간에 해당 행이 없다');
  });

  it('보드 단위로 한 번: 0건 카드가 여럿이어도 수신 상태는 한 번 읽고, 이유마다 갈 곳 링크를 단다', async () => {
    const seen: URL[] = [];
    vi.stubGlobal(
      'fetch',
      vi.fn(async (request: string | URL | Request) => {
        const url = new URL(typeof request === 'string' ? request : request.toString(), 'http://test');
        seen.push(url);
        const body = { devices: [device({ state: 'never' })], page: { has_more: false, next_cursor: null } };
        return new Response(JSON.stringify(body), { status: 200, headers: { 'Content-Type': 'application/json' } });
      }),
    );
    const probe = new DeviceStatusProbe('board|0');
    const widget = { device_types: { items: [FIREWALL], source: 'declared' as const }, availability: { state: 'available' as const, reasons: [] } };
    const props = { widget, scopeCodes: null, range: RANGE, rawRows: 0, conditionText: 'action = "deny"', searchHref: '#/search?x' };
    render(
      <DeviceProbeContext.Provider value={probe}>
        <EmptyReason {...props} />
        <EmptyReason {...props} />
        <EmptyReason {...props} widget={{ ...widget, device_types: { items: [{ ...IPS, registered: false }], source: 'declared' } }} />
      </DeviceProbeContext.Provider>,
    );
    expect(await screen.findAllByText('장비 1대가 이 기간에 로그를 보내지 않았다 (받은 적 없음)')).toHaveLength(2);
    expect(screen.getAllByRole('link', { name: '수신 상태 ›' })).toHaveLength(2);
    expect(screen.getByRole('link', { name: '장비 등록 ›' })).toBeTruthy();
    expect(seen.filter((url) => url.pathname === '/api/v1/devices/status')).toHaveLength(1);
    probe.dispose();
  });

  it('③에는 "조건 보기"(카드 조건 DSL + 검색에서 열기)', () => {
    render(<EmptyReason widget={{ device_types: { items: [], source: 'none' }, availability: { state: 'available', reasons: [] } }} scopeCodes={null} range={RANGE} rawRows={2} conditionText='severity IN (4, 5)' searchHref="#/search?s=1" />);
    expect(screen.getByText('받은 행은 있지만 이 표의 행 조건에 맞는 것이 없다')).toBeTruthy();
    expect(screen.getByText('조건 보기')).toBeTruthy();
    expect(screen.getByText('severity IN (4, 5)')).toBeTruthy();
    expect(screen.getByRole('link', { name: '검색에서 열기 ›' }).getAttribute('href')).toBe('#/search?s=1');
  });
});

describe('개체 값 = 옆 패널, 범주 값 = 거르기 (README §4.18, G7·SS-D22)', () => {
  const FIELDS: ReadonlyMap<string, ContentFilterField> = new Map([
    ['src_ip', { field: 'src_ip', type: 'ip', entity: 'ip' }],
    ['src_country', { field: 'src_country', type: 'country', entity: null }],
  ]);
  const ENTITIES: ReadonlyMap<string, ContentEntity> = new Map([['ip', { kind: 'ip', title: 'IP', type: 'ip', fields: ['src_ip', 'dst_ip'], drawer: 'entity.ip', page: 'analysis.target', order: 10 }]]);
  const act = (kind: 'filter' | 'exclude' | 'peek', partial: Record<string, unknown> = {}) => ({ kind, label: null, columns: [], column: null, entity: null, drawer: null, conditions: [], ...partial });
  const widget = {
    id: 'fw.top_blocked_sources',
    spec_ref: null,
    title: '차단 출발지',
    question: '누가 많이 막혔나?',
    basis: 'rollup',
    availability: { state: 'available', reasons: [] },
    source: { kind: 'stats', request: { version: 'v0' }, auto_interval: false, compare: 'none' },
    viz: { kind: 'top_table' },
    drilldown: null,
    interaction: {
      defaults: { value: 'peek', bucket: 'peek', tile: null, row: 'peek' },
      actions: [act('filter', { columns: ['src_ip', 'src_country'] }), act('exclude', { columns: ['src_ip', 'src_country'] }), act('peek', { column: 'src_ip', entity: 'ip', drawer: 'entity.ip' })],
    },
  } as unknown as ContentWidget;
  const context: PlanContext = { widget, fields: FIELDS, entities: ENTITIES, pillNodes: [], drill: null };
  const row = { src_ip: '203.0.113.45', src_country: 'KR', count: 7 };

  it('개체 칸·수 칸을 누르면 옆 패널, 범주 칸을 누르면 그 값으로 거른다', () => {
    expect(defaultPlan({ place: 'value', row, column: 'src_ip' }, context)).toMatchObject({ kind: 'peek', entity: 'ip', value: '203.0.113.45' });
    expect(defaultPlan({ place: 'value', row, column: 'count' }, context)).toMatchObject({ kind: 'peek', value: '203.0.113.45' });
    expect(defaultPlan({ place: 'value', row, column: 'src_country' }, context)).toMatchObject({ kind: 'filter', pills: [{ field: 'src_country', value: 'KR' }] });
    expect(isCategoryColumn('src_country', context)).toBe(true);
    expect(isCategoryColumn('src_ip', context)).toBe(false);
    expect(isCategoryColumn(null, context)).toBe(false);
  });
});

describe('제목 아래 한 줄 (G8)', () => {
  it('첫 문장만 늘 보이고, 뒤가 남았을 때만 ⓘ', () => {
    expect(firstLine('공격명별로 막은 것과 탐지만 한 것을 나란히 본다. 탐지만 한 건수가 크면 차단 정책 후보다.')).toEqual({
      line: '공격명별로 막은 것과 탐지만 한 것을 나란히 본다.',
      rest: true,
    });
    expect(firstLine('방화벽 장비의 숫자·추이·주요 목록(기본 24시간).')).toEqual({ line: '방화벽 장비의 숫자·추이·주요 목록(기본 24시간).', rest: false });
    expect(firstLine('첫 줄\n둘째 줄')).toEqual({ line: '첫 줄', rest: true });
    expect(firstLine('')).toEqual({ line: '', rest: false });
  });
});

describe('엔진 고르기·비교 숨김 (SS-D24)', () => {
  it('측정 플래그 VITE_ENGINE_TOOLS=1일 때만 — 개발 서버라도 기본은 숨김', () => {
    expect(engineToolsEnabled({})).toBe(false);
    expect(engineToolsEnabled({ DEV: true })).toBe(false);
    expect(engineToolsEnabled({ VITE_ENGINE_TOOLS: '1' })).toBe(true);
    expect(engineToolsEnabled({ VITE_ENGINE_TOOLS: 'true' })).toBe(false);
    // 테스트 번들에는 플래그가 없다.
    expect(engineToolsEnabled()).toBe(false);
  });
});

describe('Journal 모드 유실 범위 (ST-K3·ST-K7)', () => {
  it('모드마다 한 줄을 늘 보이고, 긴 설명·모드 바꾸기는 ⓘ에', async () => {
    const { unmount } = render(<JournalLossNote mode="performance" />);
    expect(screen.getByText(/정상 종료·프로세스 재시작은 유실 0/)).toBeTruthy();
    unmount();
    render(<JournalLossNote mode="durable" />);
    expect(screen.getByText(/마지막 확정\(약 0\.2초분\) 뒤만 잃을 수 있다/)).toBeTruthy();
    expect(JOURNAL_LOSS.durable.detail).toContain('fsync');
    await waitFor(() => expect(screen.getByRole('button', { name: /Journal 모드 유실 범위/ })).toBeTruthy());
  });
});
