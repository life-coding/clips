/**
 * J16 순수 규칙: 필터 알약(주소 `f`·상한·범위·조건, README §4.20·§4.4, SC2-N7), 보기(§4.16), 옆 패널 주소(`peek`), 누르기 계획(§4.18),
 * 새 정보 구조 경로(navigation.md §2 옛 경로). 네트워크에 붙지 않는다.
 */
import { describe, expect, it } from 'vitest';
import type { ContentBoard, ContentBoardView, ContentEntity, ContentFilterField, ContentWidget } from '@web/api-client';
import { legacyBoardRedirect, redirectHash } from '@web/shell';
import { screenHash } from '../content/BoardPage.tsx';
import { defaultPlan, firstNavigation, hoverPlans, planActions, type PlanContext } from '../content/interaction.ts';
import {
  MAX_PILLS,
  MAX_PILL_VALUE_LENGTH,
  addConst,
  addFieldValue,
  clearUnpinned,
  constTable,
  decodePill,
  encodePill,
  invertPill,
  pillNode,
  readPills,
  slotPills,
  switchViewPills,
  type Pill,
} from '../content/pills.ts';
import { guessEntities, investigateHref, rewriteBoardHref } from '../content/routes.ts';
import { chooseView, decodePeek, encodePeek, viewTypeNode } from '../content/views.ts';

const FIELDS: ReadonlyMap<string, ContentFilterField> = new Map([
  ['src_ip', { field: 'src_ip', type: 'ip', entity: 'ip' }],
  ['src_country', { field: 'src_country', type: 'country', entity: null }],
  ['severity', { field: 'severity', type: 'int64', entity: null }],
  ['signature', { field: 'signature', type: 'string', entity: null }],
]);
const HIGH = { op: 'in', field: 'severity', values: [{ type: 'int64', value: 4 }, { type: 'int64', value: 5 }] };
const CONSTANTS = new Map([['high_severity', { title: '고위험', filter: HIGH }]]);
const ENTITIES: ReadonlyMap<string, ContentEntity> = new Map([
  ['ip', { kind: 'ip', title: 'IP', type: 'ip', fields: ['src_ip', 'dst_ip'], drawer: 'entity.ip', page: 'analysis.target', order: 10 }],
]);

const field = (name: string, op: 'eq' | 'ne', values: string[], pinned = false, disabled = false): Pill => ({ kind: 'field', field: name, op, values, pinned, disabled });

describe('알약 주소 f (README §4.4)', () => {
  it('필드·상수 알약이 왕복하고, 값의 , : %는 인코딩된다', () => {
    const pills: Pill[] = [
      field('signature', 'eq', ['SMB, RCE: 100%', 'x'], true, true),
      { kind: 'const', ref: 'high_severity', negate: true, pinned: false, disabled: false },
    ];
    const encoded = pills.map(encodePill);
    expect(encoded[0]).toBe('signature:eq:SMB%2C%20RCE%3A%20100%25,x:pd');
    expect(encoded[1]).toBe('@high_severity:ne');
    expect(readPills(encoded, FIELDS, CONSTANTS)).toEqual(pills);
    // URLSearchParams를 한 번 더 거쳐도 같다(주소는 두 번 인코딩된다).
    const search = new URLSearchParams();
    for (const value of encoded) search.append('f', value);
    expect(readPills(new URLSearchParams(search.toString()).getAll('f'), FIELDS, CONSTANTS)).toEqual(pills);
  });

  it('SC2-N7: 모르는 필드·상수, 타입이 맞지 않는 값, 256자 초과, 이상한 표시는 그 알약만 버린다. 20개 상한', () => {
    expect(decodePill('dst_port:eq:1', FIELDS, CONSTANTS)).toBeNull();
    expect(decodePill('@nothing:eq', FIELDS, CONSTANTS)).toBeNull();
    expect(decodePill('src_ip:eq:not-an-ip!', FIELDS, CONSTANTS)).toBeNull();
    expect(decodePill('severity:eq:abc', FIELDS, CONSTANTS)).toBeNull();
    expect(decodePill(`signature:eq:${'a'.repeat(MAX_PILL_VALUE_LENGTH + 1)}`, FIELDS, CONSTANTS)).toBeNull();
    expect(decodePill(`signature:eq:${'a'.repeat(MAX_PILL_VALUE_LENGTH)}`, FIELDS, CONSTANTS)).not.toBeNull();
    expect(decodePill('signature:lt:a', FIELDS, CONSTANTS)).toBeNull();
    expect(decodePill('signature:eq:a:zz', FIELDS, CONSTANTS)).toBeNull();
    expect(decodePill('signature:eq:%E0%A4%A', FIELDS, CONSTANTS)).toBeNull();
    const many = Array.from({ length: 30 }, (_value, at) => `signature:${at % 2 === 0 ? 'eq' : 'ne'}:v${at}`);
    // 같은 필드·연산은 하나로 묶이지 않고(주소에 적힌 그대로) 서로 다른 열쇠만 남는다 — 여기서는 열쇠가 2개.
    expect(readPills(many, FIELDS, CONSTANTS)).toHaveLength(2);
    const distinct = Array.from({ length: 30 }, () => '@high_severity:eq').concat(['src_country:eq:CN']);
    expect(readPills(distinct, FIELDS, CONSTANTS)).toHaveLength(2);
  });
});

describe('알약 바꾸기 (README §4.20)', () => {
  it('같은 필드·연산이면 값을 더한다(= 또는). 반대 연산의 같은 값은 지운다', () => {
    let pills = addFieldValue([], 'src_country', 'eq', 'CN');
    pills = addFieldValue(pills, 'src_country', 'eq', 'RU');
    expect(pills).toEqual([field('src_country', 'eq', ['CN', 'RU'])]);
    pills = addFieldValue(pills, 'src_country', 'ne', 'CN');
    expect(pills).toEqual([field('src_country', 'eq', ['RU']), field('src_country', 'ne', ['CN'])]);
    expect(invertPill(pills, 0)).toEqual([field('src_country', 'ne', ['CN', 'RU'])]);
  });

  it('상한: 알약 20개를 넘기지 않는다. 모두 지우기는 고정 알약을 남긴다', () => {
    let pills: Pill[] = [];
    for (let at = 0; at < MAX_PILLS + 5; at += 1) pills = addConst(pills, `c${at}`, false);
    expect(pills).toHaveLength(MAX_PILLS);
    expect(clearUnpinned([field('a', 'eq', ['1'], true), field('b', 'eq', ['2'])])).toEqual([field('a', 'eq', ['1'], true)]);
  });

  it('SC2-D20 범위: 보기를 바꾸면 고정 알약만 들고 가고, 떠난 보기의 알약은 기억했다가 돌아오면 꺼낸다', () => {
    const pinned = field('src_ip', 'eq', ['203.0.113.45'], true);
    const zone = field('signature', 'eq', ['dmz']);
    const first = switchViewPills([pinned, zone], new Map(), 'firewall', 'ddos');
    expect(first.pills).toEqual([pinned]);
    const back = switchViewPills(first.pills, first.memory, 'ddos', 'firewall');
    expect(back.pills).toEqual([pinned, zone]);
  });

  it('조건(§4.2 8번): = 하나 eq, 여럿 in, ≠는 not, 상수는 상수 노드. 꺼진 알약은 빠지고 못 붙는 자리는 skipped', () => {
    expect(pillNode(field('severity', 'eq', ['4']), FIELDS, CONSTANTS)).toEqual({ op: 'eq', field: 'severity', value: { type: 'int64', value: 4 } });
    expect(pillNode(field('src_country', 'ne', ['cn', 'RU']), FIELDS, CONSTANTS)).toEqual({
      op: 'not',
      node: { op: 'in', field: 'src_country', values: [{ type: 'country', value: 'CN' }, { type: 'country', value: 'RU' }] },
    });
    expect(pillNode({ kind: 'const', ref: 'high_severity', negate: false, pinned: false, disabled: false }, FIELDS, CONSTANTS)).toEqual(HIGH);
    const pills: Pill[] = [field('src_ip', 'eq', ['10.0.0.1']), field('signature', 'eq', ['x'], false, true), { kind: 'const', ref: 'high_severity', negate: false, pinned: false, disabled: false }];
    const slot = slotPills(pills, ['src_ip'], FIELDS, CONSTANTS);
    expect(slot.nodes).toEqual([{ op: 'eq', field: 'src_ip', value: { type: 'ip', value: '10.0.0.1' } }]);
    expect(slot.skipped.map((pill) => pill.kind)).toEqual(['const']);
    // filter_fields가 없는(S11-IA 이전) 자리에는 아무것도 붙지 않는다.
    expect(slotPills(pills, undefined, FIELDS, CONSTANTS).nodes).toEqual([]);
  });
});

function view(id: string, group: ContentBoardView['group'], enabled: boolean, order: number, codes: number[] = []): ContentBoardView {
  return {
    id,
    label: id,
    group,
    device_types: codes.map((code) => ({ code, name: `T${code}`, display_name: `유형${code}` })),
    order,
    enabled,
    disabled_reason: enabled ? null : 'no_registered_device',
    refresh_s: 10,
    badge: null,
    layout: { columns: 12, items: [{ widget: `w.${id}`, x: 0, y: 0, w: 12, h: 2, refresh_s: 10 }] },
  };
}

describe('보기 (README §4.16)', () => {
  const board = {
    presentation: 'tabs' as const,
    views: [view('ddos', 'device_type', false, 40, [4]), view('overview', 'integrated', true, 10), view('firewall', 'device_type', true, 20, [1])],
  };

  it('order 순, 첫 보기 = 통합. 숨은 보기는 "＋"로, 모르는·숨은 ID는 기본 보기(숨은 것을 가리켰으면 askedHidden)', () => {
    const choice = chooseView(board, null);
    expect(choice.view?.id).toBe('overview');
    expect(choice.shown.map((entry) => entry.id)).toEqual(['overview', 'firewall']);
    expect(choice.hidden.map((entry) => entry.id)).toEqual(['ddos']);
    expect(chooseView(board, 'firewall').view?.id).toBe('firewall');
    expect(chooseView(board, 'nope').view?.id).toBe('overview');
    const hidden = chooseView(board, 'ddos');
    expect(hidden.view?.id).toBe('overview');
    expect(hidden.askedHidden).toBe(true);
    expect(chooseView({ presentation: 'page' }, 'firewall').view).toBeNull();
  });

  it('§4.2 7번: 유형 보기의 global 아닌 자리만 device_type in (코드)', () => {
    const firewall = view('firewall', 'device_type', true, 20, [1, 2]);
    expect(viewTypeNode(firewall, {})).toEqual({ op: 'in', field: 'device_type', values: [{ type: 'int64', value: 1 }, { type: 'int64', value: 2 }] });
    expect(viewTypeNode(firewall, { global: true })).toBeNull();
    expect(viewTypeNode(view('overview', 'integrated', true, 10), {})).toBeNull();
  });

  it('peek 주소: 사전에 있는 종류만, 값은 퍼센트 인코딩·256자 상한', () => {
    const raw = encodePeek({ entity: 'ip', value: '2001:db8::1' });
    expect(decodePeek(raw, ENTITIES)).toEqual({ entity: 'ip', value: '2001:db8::1' });
    expect(decodePeek('zone:dmz', ENTITIES)).toBeNull();
    expect(decodePeek(`ip:${'1'.repeat(300)}`, ENTITIES)).toBeNull();
    expect(decodePeek('ip:', ENTITIES)).toBeNull();
  });

  it('주소 쓰기: 고정 칸 → 기간·장비 → 보기 → 알약 → peek, 조사 화면의 인자는 p.*로 적지 않는다', () => {
    const hash = screenHash(
      { base: '/analysis/investigate', fixed: [['entity', 'ip'], ['v', '10.0.0.1']], paramValue: { name: 'ip', value: '10.0.0.1' } },
      { state: { range: { kind: 'relative', text: '24h' }, device: null, params: { ip: '10.0.0.1' } }, viewKey: null, viewId: null, pills: [field('signature', 'eq', ['x'])], peek: { entity: 'ip', value: '1.1.1.1' } },
    );
    expect(hash).toBe('#/analysis/investigate?entity=ip&v=10.0.0.1&range=24h&f=signature%3Aeq%3Ax&peek=ip%3A1.1.1.1');
    const tabs = screenHash({ base: '/monitor/security' }, { state: { range: { kind: 'relative', text: '1h' }, device: 3, params: {} }, viewKey: 'tab', viewId: 'firewall', pills: [], peek: null });
    expect(tabs).toBe('#/monitor/security?range=1h&device=3&tab=firewall');
  });
});

function widget(partial: Partial<ContentWidget>): ContentWidget {
  return {
    id: 'w.x',
    spec_ref: null,
    title: 'x',
    question: 'q',
    basis: 'rollup',
    availability: { state: 'available', reasons: [] },
    source: { kind: 'stats', request: { version: 'v0', aggregation: { kind: 'count' } }, auto_interval: false, compare: 'none' },
    viz: { kind: 'stat' },
    drilldown: null,
    ...partial,
  };
}

const act = (kind: 'filter' | 'exclude' | 'peek' | 'search' | 'open' | 'time_zoom' | 'expand', partial: Record<string, unknown> = {}) => ({
  kind,
  label: null,
  columns: [],
  column: null,
  entity: null,
  drawer: null,
  conditions: [],
  ...partial,
});

describe('누르기 계획 (README §4.18)', () => {
  const drill = {
    board: { params: [] },
    state: { range: { kind: 'relative' as const, text: '1h' }, device: null, params: {} },
    range: { fromMs: 0, toMs: 3_600_000 },
    conditions: { device: null, params: new Map() },
  };
  const table = widget({
    drilldown: { target: { board: 'analysis.target' }, pass: [{ column: 'src_ip', to: 'ip' }], filter: null, time: 'board' },
    interaction: {
      defaults: { value: 'filter', bucket: 'filter', tile: 'open', row: 'filter' },
      actions: [act('filter', { columns: ['src_ip', 'src_country'] }), act('exclude', { columns: ['src_ip', 'src_country'] }), act('peek', { column: 'src_ip', entity: 'ip', drawer: 'entity.ip' }), act('search', { columns: ['src_ip', 'src_country'] }), act('open', { label: '대상 조사' })],
    },
  });
  const context = (target: ContentWidget, pillNodes: PlanContext['pillNodes'] = []): PlanContext => ({
    widget: target,
    fields: FIELDS,
    entities: ENTITIES,
    pillNodes,
    drill,
    rewriteHref: (href) => rewriteBoardHref(href, [], [...ENTITIES.values()], () => 'ip'),
  });
  const row = { src_ip: '203.0.113.45', src_country: 'KR', count: 2 };

  it('표 칸: 누른 칸의 값으로 거르기(수 칸이면 첫 필드 칸), 메뉴는 actions 순서', () => {
    const plans = planActions({ place: 'value', row, column: 'src_country' }, context(table));
    expect(plans.map((plan) => plan.kind)).toEqual(['filter', 'exclude', 'peek', 'search', 'open']);
    expect(plans[0]).toMatchObject({ kind: 'filter', pills: [{ kind: 'field', field: 'src_country', value: 'KR' }] });
    const count = planActions({ place: 'value', row, column: 'count' }, context(table));
    expect(count[0]).toMatchObject({ pills: [{ field: 'src_ip', value: '203.0.113.45' }] });
    expect(defaultPlan({ place: 'value', row, column: 'src_country' }, context(table))?.kind).toBe('filter');
    expect(hoverPlans(plans).peek).toMatchObject({ kind: 'peek', entity: 'ip', value: '203.0.113.45', drawer: 'entity.ip', field: 'src_ip' });
  });

  it('검색은 이 자리 알약 + 누른 행을 들고, 이동은 개체 전체 화면이면 조사 화면으로 바꾼다. Ctrl = 첫 이동', () => {
    const plans = planActions({ place: 'value', row, column: 'src_ip' }, context(table, [{ op: 'eq', field: 'signature', value: { type: 'string', value: 'x' } }]));
    const search = plans.find((plan) => plan.kind === 'search');
    expect(search && 'href' in search ? decodeURIComponent((search.href ?? '').replace(/\+/g, ' ')) : '').toMatch(/signature = \\?"x/);
    const open = plans.find((plan) => plan.kind === 'open');
    expect(open && 'href' in open ? open.href : null).toBe('#/analysis/investigate?entity=ip&v=203.0.113.45&range=1h');
    expect(firstNavigation(plans)?.kind).toBe('open');
  });

  it('타일: conditions의 상수 → 상수 알약, eq·in 노드 → 필드 알약. 시계열 버킷 = 기간 좁히기', () => {
    const tile = widget({
      interaction: {
        defaults: { value: null, bucket: null, tile: 'filter', row: null },
        actions: [act('filter', { conditions: [{ const_ref: 'high_severity', title: '고위험', filter: HIGH }, { const_ref: null, title: null, filter: { op: 'eq', field: 'src_country', value: { type: 'country', value: 'CN' } } }] })],
      },
    });
    expect(defaultPlan({ place: 'tile', row: {}, column: null }, context(tile))).toMatchObject({
      kind: 'filter',
      pills: [{ kind: 'const', ref: 'high_severity' }, { kind: 'field', field: 'src_country', value: 'CN' }],
    });
    const series = widget({ interaction: { defaults: { value: 'filter', bucket: 'time_zoom', tile: null, row: null }, actions: [act('time_zoom'), act('filter', { columns: ['signature'] })] } });
    const zoom = defaultPlan({ place: 'bucket', row: { bucket_start: 'x' }, column: null, bucket: { startMs: 60_000, spanMs: 60_000 } }, context(series));
    expect(zoom).toEqual({ kind: 'time_zoom', label: '이 구간으로 기간 좁히기', fromMs: 60_000, toMs: 120_000 });
    // 값이 없는 자리의 기본 동작은 없다 → 메뉴만.
    expect(defaultPlan({ place: 'value', row: {}, column: null }, context(series))).toBeNull();
  });

  it('interaction이 없는 위젯(S11-IA 이전 server)은 계획이 없다 — v1 이동', () => {
    expect(planActions({ place: 'value', row, column: 'src_ip' }, context(widget({})))).toEqual([]);
  });
});

describe('새 정보 구조 경로 (navigation.md §2)', () => {
  it('옛 Monitor 화면 → 보안 관제 탭(view가 있으면 그 값), dashboard.overview → #/dashboard, 그 밖은 그대로', () => {
    expect(legacyBoardRedirect('monitor.firewall', 'range=1h&device=3')).toBe('/monitor/security?tab=firewall&range=1h&device=3');
    expect(legacyBoardRedirect('monitor.security', 'view=ips&range=1h')).toBe('/monitor/security?tab=ips&range=1h');
    expect(legacyBoardRedirect('dashboard.overview', 'range=24h')).toBe('/dashboard?range=24h');
    expect(legacyBoardRedirect('analysis.ddos_history', '')).toBeNull();
    expect(redirectHash('#/board/monitor.ddos?range=6h')).toBe('#/monitor/security?tab=ddos&range=6h');
    expect(redirectHash('#/board/analysis.target?p.ip=1.2.3.4')).toBeNull();
  });

  it('개체 전체 화면 → 조사(p.<인자> → v), 탭·고르개 화면의 view → tab/view', () => {
    const entities = [...ENTITIES.values()];
    expect(rewriteBoardHref('#/board/analysis.target?range=1h&p.ip=1.2.3.4', [], entities, () => 'ip')).toBe('#/analysis/investigate?entity=ip&v=1.2.3.4&range=1h');
    const summaries = [
      { presentation: 'tabs' as const, id: 'monitor.security', title: '보안 관제', description: null, menu: { section: 'monitor' as const, order: 15, label: '보안 관제' }, device_types: [], enabled: true, disabled_reason: null },
      { presentation: 'selector' as const, id: 'dashboard.overview', title: 'Overview', description: null, menu: { section: 'dashboard' as const, order: 10, label: 'Overview' }, device_types: [], enabled: true, disabled_reason: null },
    ];
    expect(rewriteBoardHref('#/board/monitor.security?range=1h&view=firewall', summaries, [])).toBe('#/monitor/security?tab=firewall&range=1h');
    expect(rewriteBoardHref('#/board/dashboard.overview?view=ips', summaries, [])).toBe('#/dashboard?view=ips');
    expect(rewriteBoardHref('#/search?s=x', summaries, [])).toBe('#/search?s=x');
    expect(investigateHref('ip', null)).toBe('#/analysis/investigate?entity=ip');
  });

  it('개체 사전이 없을 때(S11-IA 이전 server): 구역 analysis의 필수 인자 하나 화면이 그 종류', () => {
    const boards = [
      { id: 'analysis.target', title: '대상 조사', menu: { section: 'analysis' as const, order: 10, label: '대상 조사' }, params: [{ name: 'ip', label: 'IP', type: 'ip' as const, fields: ['src_ip', 'dst_ip'], required: true }] },
      { id: 'analysis.ddos_history', title: 'DDoS', menu: { section: 'analysis' as const, order: 20, label: 'DDoS' }, params: [] },
      { id: 'monitor.x', title: 'x', menu: { section: 'monitor' as const, order: 20, label: 'x' }, params: [{ name: 'v', label: 'v', type: 'string' as const, fields: ['a'], required: true }] },
    ];
    expect(guessEntities(boards)).toEqual([{ kind: 'ip', title: 'IP', type: 'ip', fields: ['src_ip', 'dst_ip'], drawer: 'analysis.target', page: 'analysis.target', order: 10 }]);
  });

  it('constTable은 위젯 interaction의 conditions에서 상수를 모은다', () => {
    const board = { widgets: { a: widget({ interaction: { defaults: { value: null, bucket: null, tile: 'filter', row: null }, actions: [act('filter', { conditions: [{ const_ref: 'high_severity', title: '고위험', filter: HIGH }] })] } }) } } as Pick<ContentBoard, 'widgets'>;
    expect(constTable(board).get('high_severity')).toEqual({ title: '고위험', filter: HIGH });
  });
});
