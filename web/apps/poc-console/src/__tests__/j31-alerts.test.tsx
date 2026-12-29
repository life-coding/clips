/**
 * J31 Monitor › 알람(docs/ui/core-flow.md 확정 v1): 순수 규칙(정렬·타일·쌓기·IR) + 화면(401, 읽기 관리자 단추 숨김, 처리 흐름).
 * 가짜 server를 fetch 자리에 꽂는다 — 네트워크에 붙지 않는다(AGENTS.md §6). 전이 표 자체는 목 서버 테스트(alerts.test.ts)가 본다.
 */
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { Alert, AlertDetail, ContentEntity } from '@web/api-client';
import { AlertsPage } from '../alerts/AlertsPage.tsx';
import { ContentEnvContext, EMPTY_ENV } from '../content/environment.tsx';
import {
  MAX_PANEL_STACK,
  compareAlerts,
  contextFilter,
  entityFilter,
  entityOfField,
  entityRange,
  fillSeries,
  freshIds,
  isInternalIp,
  pushPanel,
  rareFirst,
  relatedAlerts,
  rootAlertOf,
  tileCounts,
  type PanelEntry,
} from '../alerts/model.ts';

const NOW = Date.parse('2026-12-21T10:08:00Z');
const IP_ENTITY: ContentEntity = { kind: 'ip', title: 'IP', type: 'ip', fields: ['src_ip', 'dst_ip', 'entity_ip'], drawer: 'entity.ip', page: 'analysis.target', order: 10 };
const DEVICE_ENTITY: ContentEntity = { kind: 'device', title: '장비', type: 'int64', fields: ['device_id'], drawer: 'entity.device', page: 'entity.device', order: 50 };
const ENTITIES = [IP_ENTITY, DEVICE_ENTITY];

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
    group_values: [{ field: 'src_ip', value: '198.18.0.45' }],
    handling_state: 'new',
    condition_state: 'active',
    assignee: null,
    count: 6912,
    fire_count: 34,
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

describe('알람 규칙(model.ts)', () => {
  it('정렬: 처리 안 됨 → 심각도 → 마지막 시각, 해결은 아래', () => {
    const rows = [
      alert('A-1', { handling_state: 'acknowledged', severity: 'critical' }),
      alert('A-2', { handling_state: 'new', severity: 'medium' }),
      alert('A-3', { handling_state: 'new', severity: 'high', last_at: '2026-12-21T10:00:00Z' }),
      alert('A-4', { handling_state: 'resolved', severity: 'fatal' }),
      alert('A-5', { handling_state: 'new', severity: 'high' }),
    ];
    expect([...rows].sort(compareAlerts).map((row) => row.id)).toEqual(['A-5', 'A-3', 'A-2', 'A-1', 'A-4']);
  });

  it('숫자 타일: 발생·진행 중·심각·내 담당·오늘 해결', () => {
    const rows = [
      alert('A-1'),
      alert('A-2', { severity: 'critical', handling_state: 'assigned', assignee: { kind: 'user', id: 'u-1', display_name: 'me' } }),
      alert('A-3', { handling_state: 'resolved', resolution: { reason: 'fixed', at: new Date(NOW - 60_000).toISOString(), by: { kind: 'user', id: 'u-1' } } }),
    ];
    expect(tileCounts(rows, 'u-1', NOW)).toEqual({ unseen: 1, active: 2, critical: 1, mine: 1, resolvedToday: 1 });
  });

  it('새 알람은 두 번째 목록부터 — 첫 목록은 강조하지 않는다', () => {
    expect(freshIds(null, [alert('A-1')]).size).toBe(0);
    expect([...freshIds(new Set(['A-1']), [alert('A-2'), alert('A-1')])]).toEqual(['A-2']);
  });

  it('옆 패널 쌓기는 5단에서 가장 오래된 단을 버리고, 같은 단은 쌓지 않는다', () => {
    let stack: readonly PanelEntry[] = [{ kind: 'alert', alertId: 'A-1', tab: 'summary' }];
    for (let i = 0; i < 6; i += 1) stack = pushPanel(stack, { kind: 'entity', entity: 'ip', value: `10.0.0.${i}` });
    expect(stack).toHaveLength(MAX_PANEL_STACK);
    expect(rootAlertOf(stack)).toBeNull();
    const same = pushPanel(stack, { kind: 'entity', entity: 'ip', value: '10.0.0.5', range: '7d' });
    expect(same).toHaveLength(MAX_PANEL_STACK);
  });

  it('값 분류는 개체 사전이 정하고, 장비는 사전에 있어도 범주다(결정 D3)', () => {
    expect(entityOfField('src_ip', ENTITIES)?.kind).toBe('ip');
    expect(entityOfField('device_id', ENTITIES)).toBeNull();
    expect(entityOfField('policy', ENTITIES)).toBeNull();
  });

  it('개체 조건은 로그 필드만(entity_* 원천 칸 제외), 근거 맥락은 대상 + 묶음 키(룰 조건 없이)', () => {
    expect(entityFilter(IP_ENTITY, '198.18.0.45')).toEqual({
      op: 'or',
      nodes: [
        { op: 'eq', field: 'src_ip', value: { type: 'ip', value: '198.18.0.45' } },
        { op: 'eq', field: 'dst_ip', value: { type: 'ip', value: '198.18.0.45' } },
      ],
    });
    expect(contextFilter(alert('A-1'), ENTITIES)).toEqual({
      op: 'and',
      nodes: [
        { op: 'eq', field: 'device_id', value: { type: 'int64', value: 1 } },
        { op: 'eq', field: 'src_ip', value: { type: 'ip', value: '198.18.0.45' } },
      ],
    });
  });

  it('드문 처분 먼저, 빈 시계열 칸은 0, 알람에서 연 개체 기간은 ±1시간', () => {
    expect(rareFirst(new Map([['deny', 6912], ['allow', 214]]))).toEqual(['allow', 'deny']);
    const series = fillSeries(new Map([[NOW - 120_000, 5]]), NOW - 180_000, NOW, 60_000);
    expect(series.map((point) => point.value)).toEqual([0, 5, 0]);
    const range = entityRange('alert', alert('A-1'), NOW);
    expect(range.fromMs).toBe(Date.parse('2026-12-21T09:02:14Z'));
    expect(range.toMs).toBe(NOW);
  });

  it('관련 알람은 묶음 키 값으로 화면에서 거른다', () => {
    const rows = [alert('A-1'), alert('A-2', { group_values: [{ field: 'src_ip', value: '198.18.0.45' }, { field: 'dst_ip', value: '10.10.20.15' }] }), alert('A-3', { group_values: [{ field: 'src_ip', value: '192.0.2.1' }] })];
    expect(relatedAlerts(rows, new Set(['198.18.0.45']), 'A-1').map((row) => row.id)).toEqual(['A-2']);
  });

  it('내부/외부 꼬리표: 사설·루프백·링크 로컬은 내부', () => {
    expect(isInternalIp('10.10.20.15')).toBe(true);
    expect(isInternalIp('192.168.50.10')).toBe(true);
    expect(isInternalIp('198.18.0.45')).toBe(false);
  });
});

// ---------------------------------------------------------------- 화면

type SessionKind = 'admin' | 'readonly' | 'none';

interface Fake {
  readonly calls: { readonly method: string; readonly path: string; readonly body: unknown }[];
  alerts: Alert[];
  /** 이 알람들의 상세는 영영 오지 않는다(`hang`) 또는 500으로 실패한다(`fail`). */
  detail: Map<string, 'hang' | 'fail'>;
  /** 참이면 검색·집계가 끊길 때까지 답하지 않는다(끊기면 AbortError). */
  holdQueries: boolean;
  /** 목록 응답의 engine(알람 엔진 마지막 판정). 없으면 칸을 빼고 답한다(옛 server). */
  engine?: { evaluated_at: string | null; interval_seconds: number; stale: boolean };
}

function detailOf(row: Alert): AlertDetail {
  return {
    ...row,
    evidence: { time_range: { from: row.first_at, to: row.last_at, field: 'recv_time' }, filter: { op: 'eq', field: 'src_ip', value: { type: 'ip', value: '198.18.0.45' } } },
    activities: [],
    activities_total: 0,
    notifications: [],
    // 주의 문장(S30): A-1042만 있다. 나머지는 null(질문 없음·건수 미만·계산 실패)
    caution:
      row.id === 'A-1042'
        ? {
            text: '차단 알람인데 같은 출발지에서 허용된 로그 214건이 섞여 있다',
            count: 214,
            time_range: { from: row.first_at, to: row.last_at, field: 'recv_time' },
            filter: { op: 'and', nodes: [{ op: 'eq', field: 'action', value: { type: 'string', value: 'allow' } }, { op: 'eq', field: 'src_ip', value: { type: 'ip', value: '198.18.0.45' } }] },
          }
        : null,
  };
}

function installFake(session: SessionKind): Fake {
  const fake: Fake = { calls: [], detail: new Map(), holdQueries: false, alerts: [alert('A-1042'), alert('A-1041', { severity: 'critical', handling_state: 'assigned', assignee: { kind: 'user', id: 'u-102', display_name: 'lee.soc' }, group_values: [{ field: 'dst_ip', value: '10.10.0.20' }] })] };
  const json = (status: number, body: unknown) => new Response(JSON.stringify(body), { status, headers: { 'Content-Type': status >= 400 ? 'application/problem+json' : 'application/json' } });
  const problem = (status: number, type: string) => json(status, { type, title: type, status });
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
      const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
      const method = init?.method ?? 'GET';
      const body = init?.body === undefined || init.body === null ? undefined : JSON.parse(String(init.body));
      fake.calls.push({ method, path: `${url.pathname}${url.search}`, body });
      const path = url.pathname;
      if (path === '/api/v1/session' || path.startsWith('/api/v1/alert')) {
        if (session === 'none') return problem(401, 'urn:problem:common.unauthorized');
      }
      if (path === '/api/v1/session') {
        const kind = session === 'readonly' ? 'readonly' : 'admin';
        return json(200, {
          user: { id: kind === 'readonly' ? 'u-103' : 'u-101', login_id: kind === 'readonly' ? 'view.soc' : 'kim.sec', display_name: kind === 'readonly' ? 'view.soc' : 'kim.sec', kind },
          permissions: kind === 'readonly' ? ['view'] : ['view', 'change', 'export'],
          must_change_password: false,
          kiosk: false,
          expires_at: '2026-12-21T22:00:00Z',
        });
      }
      if (path === '/api/v1/alerts' && method === 'GET') {
        const states = url.searchParams.getAll('handling_state');
        return json(200, { alerts: fake.alerts.filter((row) => states.length === 0 || states.includes(row.handling_state)), page: { has_more: false, next_cursor: null }, ...(fake.engine === undefined ? {} : { engine: fake.engine }) });
      }
      const transition = /^\/api\/v1\/alerts\/([^/]+)\/(ack|assign|resolve|memos)$/.exec(path);
      if (transition !== null && method === 'POST') {
        if (session === 'readonly') return problem(403, 'urn:problem:common.forbidden');
        const row = fake.alerts.find((candidate) => candidate.id === transition[1]);
        if (row === undefined) return problem(404, 'urn:problem:common.not-found');
        if (transition[2] === 'ack' && row.handling_state === 'new') row.handling_state = 'acknowledged';
        if (transition[2] === 'assign') {
          row.handling_state = 'assigned';
          row.assignee = { kind: 'user', id: 'u-101', display_name: 'kim.sec' };
        }
        return json(200, row);
      }
      const detail = /^\/api\/v1\/alerts\/([^/]+)$/.exec(path);
      if (detail !== null) {
        const mode = fake.detail.get(detail[1] ?? '');
        if (mode === 'hang') return new Promise<Response>(() => {});
        if (mode === 'fail') return problem(500, 'urn:problem:common.internal');
        const row = fake.alerts.find((candidate) => candidate.id === detail[1]);
        return row === undefined ? problem(404, 'urn:problem:common.not-found') : json(200, detailOf(row));
      }
      if (path.startsWith('/api/v1/alert-rules/')) {
        return json(200, { id: 'fw.mass_block_same_src', origin: 'builtin', kind: 'realtime', kind_reasons: [], rule_version: 1, title: '방화벽', applies_to: '*', scope: 'device', severity: 'high', suppress: '15m', auto_resolve: false, channels: [], enabled: true, status: { state: 'ok' }, threshold: { window: '1m', count_gte: 100 } });
      }
      if (path === '/api/v1/devices/status') return json(200, { collected_at: '2026-12-21T10:08:00Z', stale_after_seconds: 300, history_available: true, devices: [{ device_id: 1, name: 'hq-fw-01', device_type_code: 1, state: 'receiving', eps: 10, last_received_at: '2026-12-21T10:07:59Z', last_received_date: '2026-12-21' }], page: { has_more: false, next_cursor: null } });
      if (path === '/api/v1/device-types') return json(200, { device_types: [{ code: 1, name: 'FIREWALL', display_name: '방화벽', origin: 'builtin', retired: false, default_log_type_id: null }] });
      if (fake.holdQueries && (path === '/api/v1/stats/query' || path === '/api/v1/logs/search')) {
        return new Promise<Response>((_resolve, reject) => {
          init?.signal?.addEventListener('abort', () => reject(new DOMException('aborted', 'AbortError')));
        });
      }
      if (path === '/api/v1/stats/query') return json(200, { meta: { engine: 'clickhouse', took_ms: 1, returned_rows: 0, truncated: false }, result: { columns: [{ name: 'action', role: 'dimension' }, { name: 'n', role: 'metric' }], rows: [] } });
      if (path === '/api/v1/logs/search') return json(200, { meta: { engine: 'clickhouse', took_ms: 1, returned_rows: 0, truncated: false }, rows: [], page: { has_more: false, next_cursor: null } });
      return problem(404, 'urn:problem:common.not-found');
    }),
  );
  return fake;
}

function renderPage() {
  return render(
    <ContentEnvContext.Provider value={{ ...EMPTY_ENV, entities: ENTITIES, entitiesReady: true }}>
      <AlertsPage />
    </ContentEnvContext.Provider>,
  );
}

describe('Monitor › 알람 화면', () => {
  it('알람 엔진 판정이 멈췄으면(engine.stale) 머리에 경고한다 — 알람이 없다고 평온한 것이 아니다', async () => {
    const fake = installFake('admin');
    fake.engine = { evaluated_at: '2026-12-21T10:00:00Z', interval_seconds: 1, stale: true };
    renderPage();
    expect(await screen.findByText(/알람 판정이 멈췄습니다/)).toBeTruthy();
  });

  it('알람 엔진이 돌고 있으면 경고가 없다', async () => {
    const fake = installFake('admin');
    fake.engine = { evaluated_at: '2026-12-21T10:00:00Z', interval_seconds: 1, stale: false };
    renderPage();
    expect(await screen.findByRole('table', { name: '알람 목록' })).toBeTruthy();
    expect(screen.queryByText(/알람 판정이 멈췄습니다/)).toBeNull();
  });

  it('로그인 세션이 없으면(401) 목록 대신 그 사실을 알린다', async () => {
    installFake('none');
    renderPage();
    expect(await screen.findByText('로그인 세션이 없습니다')).toBeTruthy();
    expect(screen.queryByRole('table', { name: '알람 목록' })).toBeNull();
  });

  it('목록: 묶인 건수 = fire_count, 행 전체 = 옆 패널, 처리 줄이 바닥에 있다', async () => {
    installFake('admin');
    renderPage();
    const table = await screen.findByRole('table', { name: '알람 목록' });
    const row = (await within(table).findByText('A-1042')).closest('tr') as HTMLTableRowElement;
    expect(within(row).getByText('34')).toBeTruthy();
    fireEvent.click(row);
    const panel = await screen.findByRole('complementary');
    const foot = await within(panel).findByLabelText('알람 A-1042 처리');
    expect(within(foot).getByRole('button', { name: '확인' })).toBeTruthy();
    expect(within(foot).getByRole('button', { name: '나에게 담당' })).toBeTruthy();
    expect(within(foot).getByRole('button', { name: '해결…' })).toBeTruthy();
  });

  it('표 동작(2026-12-29): 심각도는 순위로 정렬하고, 열 메뉴에 묶기는 있고 열 거르기는 없다(받은 알람만 있어 알약·찾기 칸이 거른다)', async () => {
    globalThis.localStorage?.removeItem?.('clips.table.alerts');
    installFake('admin');
    renderPage();
    const table = await screen.findByRole('table', { name: '알람 목록' });
    await within(table).findByText('A-1042');
    const ids = (): string[] => within(table).getAllByRole('row').slice(1).map((row) => row.querySelector('.al-mono')?.textContent ?? '');
    // 처음: 처리 안 됨(발생) → 심각도 차례(compareAlerts). 높음(발생)이 심각(담당)보다 위.
    expect(ids()).toEqual(['A-1042', 'A-1041']);
    fireEvent.click(screen.getByRole('button', { name: '심각도 열 메뉴' }));
    const menu = within(screen.getByRole('dialog', { name: '심각도 열 메뉴' }));
    fireEvent.click(menu.getByRole('button', { name: '내림차순 정렬' }));
    // 글자 차례(심각 < 높음)가 아니라 순위로: 심각이 위.
    expect(ids()).toEqual(['A-1041', 'A-1042']);
    expect(menu.getByRole('button', { name: '이 열로 묶기' })).toBeTruthy();
    expect(menu.queryByText('거르기')).toBeNull();
    // 기본 열: 처음·조건·담당은 숨겨 두고 열 보이기에서 켠다.
    expect(within(table).queryByRole('columnheader', { name: /^담당/ })).toBeNull();
    expect((menu.getByLabelText('담당') as HTMLInputElement).checked).toBe(false);
  });

  it('주의 상자(CF-D13): 상세의 caution 문장을 그대로 보이고, null이면 상자가 없다', async () => {
    installFake('admin');
    renderPage();
    const table = await screen.findByRole('table', { name: '알람 목록' });
    fireEvent.click((await within(table).findByText('A-1042')).closest('tr') as HTMLTableRowElement);
    const note = await screen.findByRole('note', { name: '주의' });
    expect(note.textContent).toContain('차단 알람인데 같은 출발지에서 허용된 로그 214건이 섞여 있다');
    expect(within(note).getByRole('link').getAttribute('href')).toContain('allow');

    fireEvent.click((await within(table).findByText('A-1041')).closest('tr') as HTMLTableRowElement);
    await screen.findByLabelText('알람 A-1041 처리');
    await waitFor(() => expect(screen.queryByRole('note', { name: '주의' })).toBeNull());
  });

  it('"나에게 담당" 한 번 = 확인 + 담당(CF-D7): 발생 상태면 ack를 먼저 보낸다', async () => {
    const fake = installFake('admin');
    renderPage();
    const table = await screen.findByRole('table', { name: '알람 목록' });
    fireEvent.click((await within(table).findByText('A-1042')).closest('tr') as HTMLTableRowElement);
    const foot = await screen.findByLabelText('알람 A-1042 처리');
    fireEvent.click(within(foot).getByRole('button', { name: '나에게 담당' }));
    await waitFor(() => expect(fake.calls.some((call) => call.path === '/api/v1/alerts/A-1042/assign')).toBe(true));
    const posts = fake.calls.filter((call) => call.method === 'POST' && call.path.startsWith('/api/v1/alerts/')).map((call) => call.path);
    expect(posts).toEqual(['/api/v1/alerts/A-1042/ack', '/api/v1/alerts/A-1042/assign']);
    expect(fake.calls.find((call) => call.path.endsWith('/assign'))?.body).toEqual({ assignee: 'me' });
  });

  it('읽기 관리자(권한 집합에 change 없음)에게는 처리 단추를 숨긴다(AC-R11)', async () => {
    installFake('readonly');
    renderPage();
    const table = await screen.findByRole('table', { name: '알람 목록' });
    expect(screen.queryByRole('button', { name: '고른 것 확인' })).toBeNull();
    expect(within(table).queryByRole('checkbox')).toBeNull();
    fireEvent.click((await within(table).findByText('A-1042')).closest('tr') as HTMLTableRowElement);
    const foot = await screen.findByLabelText('알람 A-1042 처리');
    // 처리 상태·담당은 보이고, 단추·메모 칸은 없다.
    expect(within(foot).getByText('읽기 전용', { exact: false })).toBeTruthy();
    await waitFor(() => expect(within(foot).queryByRole('button', { name: '확인' })).toBeNull());
    expect(within(foot).queryByRole('button', { name: '나에게 담당' })).toBeNull();
    expect(within(foot).queryByRole('button', { name: '해결…' })).toBeNull();
    expect(within(foot).queryByLabelText('메모')).toBeNull();
  });

  it('목록 폴링은 X-Background: 1을 붙인다(세션 유휴 시계를 늘리지 않는다)', async () => {
    installFake('admin');
    renderPage();
    await screen.findByRole('table', { name: '알람 목록' });
    const fetchMock = globalThis.fetch as unknown as { mock: { calls: [string, RequestInit][] } };
    const listCall = fetchMock.mock.calls.find(([input]) => String(input).includes('/api/v1/alerts?'));
    expect(new Headers(listCall?.[1].headers).get('X-Background')).toBe('1');
  });
});

describe('Monitor › 알람 — 처리 대상과 주소(FX7)', () => {
  afterEach(() => {
    globalThis.history.replaceState(null, '', '#/');
  });

  async function openRow(table: HTMLElement, id: string): Promise<void> {
    fireEvent.click((await within(table).findByText(id)).closest('tr') as HTMLTableRowElement);
  }

  for (const mode of ['hang', 'fail'] as const) {
    it(`다른 알람으로 바꾸면 그 상세가 ${mode === 'hang' ? '오기 전에도' : '실패해도'} 처리 줄·본문이 앞 알람에 남지 않는다`, async () => {
      const fake = installFake('admin');
      renderPage();
      const table = await screen.findByRole('table', { name: '알람 목록' });
      await openRow(table, 'A-1042');
      await screen.findByRole('note', { name: '주의' }); // A-1042 상세가 왔다
      fake.detail.set('A-1041', mode);
      await openRow(table, 'A-1041');
      const foot = await screen.findByLabelText('알람 A-1041 처리');
      expect(screen.queryByLabelText('알람 A-1042 처리')).toBeNull();
      expect(screen.queryByRole('note', { name: '주의' })).toBeNull();
      fireEvent.click(within(foot).getByRole('button', { name: '나에게 담당' }));
      const handled = () => fake.calls.filter((call) => call.method === 'POST' && call.path.startsWith('/api/v1/alerts/')).map((call) => call.path);
      await waitFor(() => expect(handled().length).toBeGreaterThan(0));
      const posts = handled();
      expect(posts).toEqual(['/api/v1/alerts/A-1041/assign']);
    });
  }

  it('질의가 도는 중에 패널을 닫아도 처리 안 된 거절(AbortError)을 남기지 않는다', async () => {
    const unhandled: unknown[] = [];
    const onUnhandled = (reason: unknown): void => {
      unhandled.push(reason);
    };
    process.on('unhandledRejection', onUnhandled);
    try {
      const fake = installFake('admin');
      fake.holdQueries = true;
      renderPage();
      const table = await screen.findByRole('table', { name: '알람 목록' });
      await openRow(table, 'A-1042');
      await screen.findByRole('note', { name: '주의' });
      await waitFor(() => expect(fake.calls.some((call) => call.path === '/api/v1/stats/query')).toBe(true));
      await waitFor(() => expect(fake.calls.some((call) => call.path === '/api/v1/logs/search')).toBe(true));
      fireEvent.click(screen.getByRole('button', { name: '옆 패널 닫기' }));
      await waitFor(() => expect(screen.queryByRole('complementary')).toBeNull());
      await new Promise((resolve) => setTimeout(resolve, 20));
      expect(unhandled).toEqual([]);
    } finally {
      process.off('unhandledRejection', onUnhandled);
    }
  });

  it('패널을 열고 닫으면 주소의 ?alert=가 따라간다(열기는 기록을 쌓는다)', async () => {
    globalThis.history.replaceState(null, '', '#/monitor/alerts');
    const before = globalThis.history.length;
    installFake('admin');
    renderPage();
    const table = await screen.findByRole('table', { name: '알람 목록' });
    await openRow(table, 'A-1042');
    await waitFor(() => expect(globalThis.location.hash).toBe('#/monitor/alerts?alert=A-1042'));
    expect(globalThis.history.length).toBe(before + 1);
    await openRow(table, 'A-1041');
    await waitFor(() => expect(globalThis.location.hash).toBe('#/monitor/alerts?alert=A-1041'));
    expect(globalThis.history.length).toBe(before + 1);
    fireEvent.click(screen.getByRole('button', { name: '옆 패널 닫기' }));
    await waitFor(() => expect(globalThis.location.hash).toBe('#/monitor/alerts'));
  });

  it('주소의 ?alert=가 바뀌면(뒤로 가기·링크) 패널이 그 알람으로 바뀌거나 닫힌다', async () => {
    globalThis.history.replaceState(null, '', '#/monitor/alerts?alert=A-1042');
    installFake('admin');
    renderPage();
    await screen.findByLabelText('알람 A-1042 처리');
    globalThis.location.hash = '#/monitor/alerts?alert=A-1041';
    await screen.findByLabelText('알람 A-1041 처리');
    expect(screen.queryByLabelText('알람 A-1042 처리')).toBeNull();
    globalThis.location.hash = '#/monitor/alerts';
    await waitFor(() => expect(screen.queryByRole('complementary')).toBeNull());
  });
});
