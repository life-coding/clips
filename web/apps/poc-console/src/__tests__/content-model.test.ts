/**
 * 콘텐츠 화면(J14)의 순수 규칙: 주소 상태, 질의 조립(spec/content/README.md §4.2), 간격 사다리·이전 기간(§4.3), 드릴다운(§4.4),
 * 메뉴 섞기(§4.6), 질의 줄(§4.7·SC-N4), 받은 행 거르기(§4.9), 시계열 모양. 네트워크에 붙지 않는다.
 */
import { describe, expect, it } from 'vitest';
import type { ContentBoard, ContentBoardSummary, ContentDrilldown, ContentStatsSource, LineViz, MirrorAreaViz } from '@web/api-client';
import { NAV_SECTIONS, PATHS } from '@web/shell';
import { drillAction, irToDsl, routeFor, searchHref } from '../content/drilldown.ts';
import { DISABLED_NOTE, firstBoardPath, mergeContentMenu } from '../content/menu.ts';
import {
  applyDerive,
  applyRowFilter,
  ignoredParams,
  MAX_BAR_BUCKETS,
  buildSearchRequest,
  buildStatsRequest,
  composeFilter,
  dynamicConditions,
  missingRequiredParams,
  nextInterval,
  pickInterval,
  previousRange,
  readBoardUrl,
  resolveRange,
  toLiteral,
  toRate,
  writeBoardUrl,
  type BoardUrlState,
  type DynamicConditions,
} from '../content/model.ts';
import { MAX_CONCURRENT_QUERIES, QueryQueue, isAbortError } from '../content/queue.ts';
import { PLAIN_LABELER, shapeTimeSeries } from '../content/shape.ts';
import { palette } from '../content/colors.ts';
import { operatorText } from '../content/BoardPage.tsx';
import { OTHER_COLOR } from '@web/design-system';
import { hashQuery, parseState } from '../search/state.ts';

const H = 3_600_000;

const BOARD: Pick<ContentBoard, 'time' | 'device_selector' | 'params'> = {
  time: { default_range: '1h', ranges: ['15m', '1h', '24h'], max_range: '24h' },
  device_selector: true,
  params: [{ name: 'ip', label: 'IP', type: 'ip', fields: ['src_ip', 'dst_ip'], required: true }],
};

const NO_CONDITIONS: DynamicConditions = { device: null, params: new Map() };

describe('화면 주소 상태 (README §4.4, SC-R10)', () => {
  it('range·device·p.* 를 읽고 그대로 다시 적는다', () => {
    const state = readBoardUrl(new URLSearchParams('range=24h&device=3&p.ip=203.0.113.45'), BOARD);
    expect(state).toEqual({ range: { kind: 'relative', text: '24h' }, device: 3, params: { ip: '203.0.113.45' } });
    expect(readBoardUrl(new URLSearchParams(writeBoardUrl(state)), BOARD)).toEqual(state);
  });

  it('주소는 외부 입력이다: 상한을 넘은 기간·이상한 장비·모르는 인자는 버린다', () => {
    const state = readBoardUrl(new URLSearchParams('range=30d&device=-1&p.zzz=1&p.ip='), BOARD);
    expect(state).toEqual({ range: { kind: 'relative', text: '1h' }, device: null, params: {} });
    expect(readBoardUrl(new URLSearchParams('range=1x'), BOARD).range).toEqual({ kind: 'relative', text: '1h' });
  });

  it('절대 기간(from·to)은 순서와 상한을 본다', () => {
    const ok = readBoardUrl(new URLSearchParams('from=2026-12-01T00:00:00Z&to=2026-12-01T01:00:00Z'), BOARD);
    expect(ok.range).toEqual({ kind: 'absolute', fromMs: Date.parse('2026-12-01T00:00:00Z'), toMs: Date.parse('2026-12-01T01:00:00Z') });
    const reversed = readBoardUrl(new URLSearchParams('from=2026-12-01T01:00:00Z&to=2026-12-01T00:00:00Z'), BOARD);
    expect(reversed.range.kind).toBe('relative');
    const tooLong = readBoardUrl(new URLSearchParams('from=2026-11-01T00:00:00Z&to=2026-12-01T00:00:00Z'), BOARD);
    expect(tooLong.range.kind).toBe('relative');
  });

  it('장비 고르개가 없는 화면은 device를 무시한다', () => {
    expect(readBoardUrl(new URLSearchParams('device=3'), { ...BOARD, device_selector: false }).device).toBeNull();
  });
});

describe('기간과 간격 (README §4.3)', () => {
  it('사다리에서 버킷 360개 이하가 되는 가장 작은 간격', () => {
    expect(pickInterval(1 * H)).toBe('1m');
    expect(pickInterval(24 * H)).toBe('5m');
    expect(pickInterval(7 * 24 * H)).toBe('1h');
    expect(pickInterval(30 * 24 * H)).toBe('6h');
    expect(pickInterval(30 * 24 * H, new Set(['6h']))).toBe('1d');
    expect(pickInterval(3 * 24 * H, new Set(['15m']))).toBe('1h');
  });

  it('엔진이 거절하면 다음 칸, 끝이면 null', () => {
    expect(nextInterval('15m')).toBe('1h');
    expect(nextInterval('1d')).toBeNull();
    expect(nextInterval('7m')).toBeNull();
  });

  it('상대 기간은 지금에서 풀고, 이전 기간은 같은 길이의 바로 앞이다', () => {
    const range = resolveRange({ kind: 'relative', text: '24h' }, 100 * H);
    expect(range).toEqual({ fromMs: 76 * H, toMs: 100 * H });
    expect(previousRange(range)).toEqual({ fromMs: 52 * H, toMs: 76 * H });
  });

  it('초당 값 = 값 × 배수 ÷ 구간 초 (bytes → bps는 8)', () => {
    expect(toRate(75_000, 8, 60_000)).toBe(10_000);
    expect(toRate(null, 8, 60_000)).toBeNull();
    expect(toRate(5, 1, 0)).toBeNull();
  });
});

describe('질의 조립 (README §4.2)', () => {
  const staticFilter = { op: 'eq', field: 'category', value: { type: 'string', value: 'traffic' } };

  it('인자 값은 인자 타입의 리터럴로 — 해석할 수 없으면 넣지 않는다', () => {
    expect(toLiteral('ip', '203.0.113.45')).toEqual({ type: 'ip', value: '203.0.113.45' });
    expect(toLiteral('ip', '<script>')).toBeNull();
    expect(toLiteral('int64', '443')).toEqual({ type: 'int64', value: 443 });
    expect(toLiteral('int64', '4.5')).toBeNull();
    expect(toLiteral('bool', 'true')).toEqual({ type: 'bool', value: true });
    expect(toLiteral('country', 'kr')).toEqual({ type: 'country', value: 'KR' });
    const { conditions, invalid } = dynamicConditions(BOARD, { range: { kind: 'relative', text: '1h' }, device: null, params: { ip: 'nope!' } });
    expect(invalid).toEqual(['ip']);
    expect(missingRequiredParams(BOARD, conditions).map((param) => param.name)).toEqual(['ip']);
  });

  it('and(request.filter, 장비, 인자) — 인자 fields가 여럿이면 or of eq', () => {
    const { conditions } = dynamicConditions(BOARD, { range: { kind: 'relative', text: '1h' }, device: 3, params: { ip: '203.0.113.45' } });
    expect(composeFilter(staticFilter, BOARD, conditions)).toEqual({
      op: 'and',
      nodes: [
        staticFilter,
        { op: 'eq', field: 'device_id', value: { type: 'int64', value: 3 } },
        {
          op: 'or',
          nodes: [
            { op: 'eq', field: 'src_ip', value: { type: 'ip', value: '203.0.113.45' } },
            { op: 'eq', field: 'dst_ip', value: { type: 'ip', value: '203.0.113.45' } },
          ],
        },
      ],
    });
  });

  it('하나뿐이면 and 없이 그 노드, 하나도 없으면 filter를 뺀다', () => {
    expect(composeFilter(staticFilter, BOARD, NO_CONDITIONS)).toBe(staticFilter);
    expect(composeFilter(undefined, BOARD, NO_CONDITIONS)).toBeUndefined();
  });

  it('통계 요청: time_range(event_time, 절대)·interval 바꿈·나머지는 그대로', () => {
    const source: ContentStatsSource = {
      kind: 'stats',
      request: { version: 'v0', aggregation: { kind: 'time_series', interval: '1m', metrics: [{ op: 'count' }], group_by: ['action'], limit: 8 } },
      auto_interval: true,
      compare: 'none',
    };
    const body = buildStatsRequest(source, BOARD, NO_CONDITIONS, { fromMs: 0, toMs: 24 * H }, '5m');
    expect(body).toEqual({
      ir: {
        version: 'v0',
        time_range: { from: '1970-01-01T00:00:00.000Z', to: '1970-01-02T00:00:00.000Z', field: 'event_time' },
        aggregation: { kind: 'time_series', interval: '5m', metrics: [{ op: 'count' }], group_by: ['action'], limit: 8 },
      },
    });
    // 원천은 바뀌지 않는다(같은 정의로 다음 새로고침을 만든다).
    expect((source.request['aggregation'] as { interval: string }).interval).toBe('1m');
  });

  it('검색 요청: 첫 페이지만(page 없음), 정렬·limit·fields는 원천 그대로', () => {
    const body = buildSearchRequest(
      { kind: 'search', request: { version: 'v0', filter: staticFilter, limit: 20, sort: [{ field: 'event_time', order: 'desc' }] } },
      BOARD,
      { device: 4, params: new Map() },
      { fromMs: 0, toMs: H },
    );
    expect('ir' in body && body.ir['limit']).toBe(20);
    expect('ir' in body && body.ir['page']).toBeUndefined();
    expect('ir' in body && body.ir['filter']).toEqual({ op: 'and', nodes: [staticFilter, { op: 'eq', field: 'device_id', value: { type: 'int64', value: 4 } }] });
  });
});

describe('받은 행 거르기 row_filter (README §4.9)', () => {
  const rows = [
    { attack_id: 'a', phases: 1 },
    { attack_id: 'b', phases: 2 },
    { attack_id: 'c', phases: 1.0 },
    { attack_id: 'd', phases: null },
    { attack_id: 'e' },
    { attack_id: 'f', phases: '1' },
  ];

  it('equals: 수는 수로(1 = 1.0), 순서 유지, null·없음·다른 타입은 남기지 않는다', () => {
    expect(applyRowFilter(rows, { column: 'phases', equals: 1 }).map((row) => row['attack_id'])).toEqual(['a', 'c']);
  });

  it('in: 값 하나라도 같으면, 문자열은 대소문자 구분', () => {
    const named = [{ zone: 'dmz' }, { zone: 'DMZ' }, { zone: 'trust' }];
    expect(applyRowFilter(named, { column: 'zone', in: ['dmz', 'trust'] }).map((row) => row['zone'])).toEqual(['dmz', 'trust']);
  });

  it('없으면 그대로', () => {
    expect(applyRowFilter(rows, undefined)).toBe(rows);
  });
});

describe('질의 줄 (SC-N4: 동시 8개, 같은 질의 한 번)', () => {
  function deferred<T>() {
    let resolve: (value: T) => void = () => undefined;
    const promise = new Promise<T>((ok) => {
      resolve = ok;
    });
    return { promise, resolve };
  }

  it('8개를 넘으면 줄을 서고, 끝나는 대로 나간다', async () => {
    const queue = new QueryQueue();
    const gates = Array.from({ length: 12 }, () => deferred<number>());
    const results = gates.map((gate, at) => queue.run(`q${at}`, () => gate.promise));
    expect(queue.active).toBe(MAX_CONCURRENT_QUERIES);
    expect(queue.queued).toBe(4);
    gates[0]?.resolve(0);
    await results[0];
    expect(queue.active).toBe(MAX_CONCURRENT_QUERIES);
    expect(queue.queued).toBe(3);
    gates.forEach((gate, at) => gate.resolve(at));
    expect(await Promise.all(results)).toEqual(gates.map((_, at) => at));
    expect(queue.active).toBe(0);
  });

  it('같은 키는 한 번만 보내고 결과를 나눠 받는다', async () => {
    const queue = new QueryQueue();
    let calls = 0;
    const gate = deferred<string>();
    const task = (): Promise<string> => {
      calls += 1;
      return gate.promise;
    };
    const first = queue.run('same', task);
    const second = queue.run('same', task);
    gate.resolve('ok');
    expect(await Promise.all([first, second])).toEqual(['ok', 'ok']);
    expect(calls).toBe(1);
  });

  it('받는 쪽이 모두 떠나면 줄에서 빼고 나간 질의는 끊는다', async () => {
    const queue = new QueryQueue(1);
    const gate = deferred<string>();
    let aborted = false;
    const running = queue.run('a', (signal) => {
      signal.addEventListener('abort', () => {
        aborted = true;
      });
      return gate.promise;
    });
    const controller = new AbortController();
    const waiting = queue.run('b', () => Promise.resolve('b'), controller.signal);
    expect(queue.queued).toBe(1);
    controller.abort();
    await expect(waiting).rejects.toSatisfy(isAbortError);
    expect(queue.queued).toBe(0);
    gate.resolve('a');
    expect(await running).toBe('a');
    expect(aborted).toBe(false);

    const leaving = new AbortController();
    const cut = queue.run('c', (signal) => new Promise((_, reject) => signal.addEventListener('abort', () => reject(new Error('cut')))), leaving.signal);
    leaving.abort();
    await expect(cut).rejects.toSatisfy(isAbortError);
    expect(queue.active).toBe(0);
  });
});

describe('드릴다운 (README §4.4)', () => {
  const state: BoardUrlState = { range: { kind: 'relative', text: '1h' }, device: 3, params: {} };
  const context = { board: { params: [] }, state, range: { fromMs: 10 * H, toMs: 11 * H }, conditions: { device: 3, params: new Map() } };

  it('화면 대상: 누른 칸 값을 p.<인자>로, 기간은 지금 화면 기간, 장비는 들고 가지 않는다', () => {
    const drill: ContentDrilldown = { target: { board: 'analysis.target' }, pass: [{ column: 'src_ip', to: 'ip' }], filter: null, time: 'board' };
    expect(drillAction(drill, { src_ip: '203.0.113.45', count: 3 }, context)).toEqual({
      kind: 'href',
      href: '#/board/analysis.target?range=1h&p.ip=203.0.113.45',
    });
    expect(drillAction(drill, { count: 3 }, context)).toBeNull();
  });

  it('검색 대상: pass는 칩, drilldown.filter는 DSL, 장비 고르개도 들고 간다, clicked_bucket이면 그 버킷', () => {
    const drill: ContentDrilldown = {
      target: { screen: 'search' },
      pass: [{ column: 'action', to: 'action' }],
      filter: { op: 'in', field: 'severity', values: [{ type: 'int64', value: 4 }, { type: 'int64', value: 5 }] },
      time: 'clicked_bucket',
    };
    const { href, dropped } = searchHref(drill, { action: 'deny' }, { ...context, bucket: { startMs: 10 * H, spanMs: 60_000 } });
    expect(dropped).toBe(false);
    expect(href.startsWith(`#${PATHS.search}?`)).toBe(true);
    const parsed = parseState(hashQuery(href));
    expect(parsed?.chips.map((chip) => [chip.field, chip.value])).toEqual([
      ['action', 'deny'],
      ['device_id', 3],
    ]);
    expect(parsed?.dsl).toBe('severity IN ("4", "5")');
    expect(parsed?.timeRange.from).toBe(new Date(10 * H).toISOString());
    expect(parsed?.timeRange.to).toBe(new Date(10 * H + 60_000).toISOString());
  });

  it('로그 상세·Monitor › Devices', () => {
    const row = { event_time: '2026-12-01T00:00:00Z' };
    expect(drillAction({ target: { screen: 'log_detail' }, pass: [], filter: null, time: 'board' }, row, context)).toEqual({ kind: 'log', row });
    expect(drillAction({ target: { screen: 'monitor.devices' }, pass: [], filter: null, time: 'board' }, row, context)).toEqual({
      kind: 'href',
      href: `#${PATHS.monitorDevices}`,
    });
    expect(drillAction(null, row, context)).toBeNull();
  });

  it('IR → DSL: 값은 따옴표로(로그 값이 조건 구조를 바꾸지 못한다), 모르는 연산은 null', () => {
    expect(irToDsl({ op: 'eq', field: 'signature', value: { type: 'string', value: 'a" OR x = "1' } })).toBe('signature = "a\\" OR x = \\"1"');
    expect(
      irToDsl({ op: 'and', nodes: [{ op: 'gte', field: 'severity', value: { type: 'int64', value: 4 } }, { op: 'not', node: { op: 'exists', field: 'url' } }] }),
    ).toBe('(severity >= "4" AND NOT (_exists_ : url))');
    expect(irToDsl({ op: 'cidr', field: 'src_ip', value: { type: 'string', value: '10.0.0.0/8' } })).toBeNull();
    expect(irToDsl({ op: 'eq', field: 'bad field', value: { type: 'string', value: 'x' } })).toBeNull();
  });
});

describe('메뉴 섞기 (README §4.6)', () => {
  const summary = (id: string, section: ContentBoardSummary['menu'], enabled = true): ContentBoardSummary => ({
    id,
    title: id,
    description: null,
    menu: section,
    device_types: [],
    enabled,
    disabled_reason: enabled ? null : 'no_registered_device',
  });
  const boards = [
    summary('dashboard.overview', { section: 'dashboard', order: 10, label: 'Overview' }),
    summary('monitor.ddos', { section: 'monitor', order: 40, label: 'DDoS' }, false),
    summary('monitor.firewall', { section: 'monitor', order: 20, label: 'Firewall' }),
    summary('monitor.ips', { section: 'monitor', order: 30, label: 'IPS' }),
    summary('analysis.target', { section: 'analysis', order: 10, label: '대상 조사' }),
    summary('analysis.detail', null),
  ];

  it('J16: Monitor = 보안 관제 · 알람(J31) · Devices · System — 유형 화면은 메뉴가 아니라 탭이다. 탭이 될 화면이 모두 꺼졌을 때만 흐리게', () => {
    const merged = mergeContentMenu(NAV_SECTIONS, boards);
    const monitor = merged.find((section) => section.id === 'monitor');
    expect(monitor?.screens.map((screen) => screen.label)).toEqual(['보안 관제', '알람', 'Devices', 'System']);
    expect(monitor?.screens[0]?.path).toBe(PATHS.monitorSecurity);
    expect(monitor?.screens[0]?.dimmed).toBeUndefined();
    const allOff = boards.map((board) => (board.menu?.section === 'monitor' ? { ...board, enabled: false } : board));
    const dimmed = mergeContentMenu(NAV_SECTIONS, allOff).find((section) => section.id === 'monitor')?.screens[0];
    expect(dimmed?.dimmed).toBe(true);
    expect(dimmed?.note).toBe(DISABLED_NOTE);
    // 탭 화면이 있으면 그 화면의 enabled를 따른다.
    const tabs = [...boards, { ...summary('monitor.security', { section: 'monitor', order: 15, label: '보안 관제' }, false), presentation: 'tabs' as const }];
    expect(mergeContentMenu(NAV_SECTIONS, tabs).find((section) => section.id === 'monitor')?.screens[0]?.dimmed).toBe(true);
  });

  it('J16: Analysis = 조사 · 콘텐츠 화면 · Statistics, 개체 전체 화면(v1 대상 조사)은 조사가 그리므로 뺀다', () => {
    const merged = mergeContentMenu(NAV_SECTIONS, [...boards, summary('analysis.ddos_history', { section: 'analysis', order: 20, label: 'DDoS 공격 이력' })]);
    expect(merged.find((section) => section.id === 'analysis')?.screens.map((screen) => screen.label)).toEqual(['조사', '대상 조사', 'DDoS 공격 이력', 'Statistics']);
    const entities = [{ kind: 'ip', title: 'IP', type: 'ip' as const, fields: ['src_ip'], drawer: 'entity.ip', page: 'analysis.target', order: 10 }];
    const withEntities = mergeContentMenu(NAV_SECTIONS, boards, entities);
    expect(withEntities.find((section) => section.id === 'analysis')?.screens.map((screen) => screen.label)).toEqual(['조사', 'Statistics']);
  });

  it('J16: Dashboard는 내장 Overview(#/dashboard) 하나 — 그 화면이 콘텐츠를 그린다. 메뉴 없는 화면은 메뉴에 없다', () => {
    const merged = mergeContentMenu(NAV_SECTIONS, boards);
    expect(merged.find((section) => section.id === 'dashboard')?.screens.map((screen) => screen.path)).toEqual([PATHS.dashboard]);
    expect(merged.flatMap((section) => section.screens).some((screen) => screen.path.includes('analysis.detail'))).toBe(false);
    expect(firstBoardPath(boards, 'dashboard')).toBe('/board/dashboard.overview');
    expect(firstBoardPath(boards, 'report')).toBeNull();
    // 콘텐츠가 없으면 내장 메뉴 그대로.
    expect(mergeContentMenu(NAV_SECTIONS, [])).toEqual([...NAV_SECTIONS]);
  });
});

describe('시계열 모양', () => {
  const range = { fromMs: 0, toMs: 4 * 60_000 + 30_000 };
  const line: LineViz = { kind: 'line', measures: [{ column: 'count', unit: 'count' }, { column: 'count', unit: 'eps', rate: { multiplier: 1 } }], series: 'action' };

  it('빈 버킷은 0, 끝나지 않은 마지막 빈 버킷은 null(모른다), 초당 값은 버킷 초로 나눈다', () => {
    const rows = [
      { bucket_start: new Date(0).toISOString(), action: 'deny', count: 60 },
      { bucket_start: new Date(120_000).toISOString(), action: 'deny', count: 120 },
    ];
    const counts = shapeTimeSeries(line, rows, range, 60_000, 0, PLAIN_LABELER);
    expect(counts.bucketsMs).toHaveLength(5);
    expect(counts.series[0]?.values).toEqual([60, 0, 120, 0, null]);
    const eps = shapeTimeSeries(line, rows, range, 60_000, 1, PLAIN_LABELER);
    expect(eps.series[0]?.values).toEqual([1, 0, 2, 0, null]);
    expect(eps.unit).toBe('eps');
  });

  it('값이 정해지지 않은 칸은 많은 3개 + 기타(§7.1)', () => {
    const zones: LineViz = { ...line, series: 'zone' };
    const rows = ['a', 'b', 'c', 'd', 'e', 'f'].map((zone, at) => ({ bucket_start: new Date(0).toISOString(), zone, count: 10 + at }));
    const shaped = shapeTimeSeries(zones, rows, { fromMs: 0, toMs: 60_000 }, 60_000, 0, PLAIN_LABELER);
    expect(shaped.series.map((s) => s.label)).toEqual(['d', 'e', 'f', '기타']);
    expect(shaped.series.map((s) => s.color)).toEqual(['var(--series-1)', 'var(--series-2)', 'var(--series-3)', OTHER_COLOR]);
    expect(shaped.series.at(-1)?.values).toEqual([33]);
  });

  it('조치 색은 뜻으로 고정: 허용 파랑·차단 묶음 주황(둘째부터 옅게)·탐지 호박, 허용이 먼저 쌓인다(§7.1)', () => {
    const rows = [
      ['deny', 50],
      ['allow', 10],
      ['drop', 30],
      ['detect', 5],
    ].map(([action, count]) => ({ bucket_start: new Date(0).toISOString(), action, count }));
    const shaped = shapeTimeSeries(line, rows, { fromMs: 0, toMs: 60_000 }, 60_000, 0, PLAIN_LABELER);
    expect(shaped.series.map((s) => [s.label, s.color, s.muted === true])).toEqual([
      ['allow', 'var(--series-1)', false],
      ['deny', 'var(--series-2)', false],
      ['drop', 'var(--series-2)', true],
      ['detect', 'var(--series-4)', false],
    ]);
  });

  it('거울: split 값으로 위·아래를 나누고, 모르는 방향 값은 버린다', () => {
    const mirror: MirrorAreaViz = {
      kind: 'mirror_area',
      measures: [{ column: 'sum_bytes', unit: 'bps', rate: { multiplier: 8 } }],
      series: 'proto',
      split: { column: 'stat_direction', up: 'inbound', down: 'outbound' },
    };
    const rows = [
      { bucket_start: new Date(0).toISOString(), stat_direction: 'inbound', proto: 6, sum_bytes: 750 },
      { bucket_start: new Date(0).toISOString(), stat_direction: 'outbound', proto: 6, sum_bytes: 75 },
      { bucket_start: new Date(0).toISOString(), stat_direction: 'sideways', proto: 6, sum_bytes: 1 },
    ];
    const shaped = shapeTimeSeries(mirror, rows, { fromMs: 0, toMs: 60_000 }, 60_000, 0, PLAIN_LABELER);
    expect(shaped.series.map((s) => [s.side, s.values[0]])).toEqual([
      ['up', 100],
      ['down', 10],
    ]);
  });
});

describe('S8·S10 계약', () => {
  const PARAM_BOARD = { params: [{ name: 'attack', label: '공격 ID', type: 'string' as const, fields: ['attack_id', 'threat_attack_id'], required: true }] };
  const conditions: DynamicConditions = { device: null, params: new Map([['attack', { type: 'string' as const, value: 'atk-1' }]]) };

  it('param_fields: 자리마다 적용 필드로 조건, 빈 목록이면 붙이지 않고 "거르지 않음" 대상', () => {
    expect(composeFilter(undefined, PARAM_BOARD, conditions, { attack: ['threat_attack_id'] })).toEqual({
      op: 'eq',
      field: 'threat_attack_id',
      value: { type: 'string', value: 'atk-1' },
    });
    expect(composeFilter(undefined, PARAM_BOARD, conditions, { attack: [] })).toBeUndefined();
    expect(ignoredParams(PARAM_BOARD, conditions, { attack: [] }).map((param) => param.name)).toEqual(['attack']);
    // param_fields가 없는 옛 server: fields 전체(or).
    expect(composeFilter(undefined, PARAM_BOARD, conditions)).toMatchObject({ op: 'or' });
    expect(ignoredParams(PARAM_BOARD, conditions, undefined)).toEqual([]);
  });

  it('derive ratio: Σ분자 ÷ Σ분모 × scale, 분모 0이면 null, 분자 없으면 0 (README §4.12)', () => {
    const derive = {
      columns: [{ name: 'block_ratio', op: 'ratio' as const, numerator: { column: 'count', where: { column: 'action', in: ['deny', 'drop'] } }, denominator: { column: 'count' }, scale: 100 }],
    };
    const rows = [
      { action: 'allow', count: 60 },
      { action: 'deny', count: 30 },
      { action: 'drop', count: 10 },
    ];
    expect(applyDerive(rows, derive, false)).toEqual([{ block_ratio: 40 }]);
    expect(applyDerive([{ action: 'allow', count: 5 }], derive, false)).toEqual([{ block_ratio: 0 }]);
    expect(applyDerive([], derive, false)).toEqual([{ block_ratio: null }]);
    // 시계열은 버킷마다.
    const series = applyDerive(
      [
        { bucket_start: 'a', action: 'deny', count: 1 },
        { bucket_start: 'a', action: 'allow', count: 1 },
        { bucket_start: 'b', action: 'allow', count: 2 },
      ],
      derive,
      true,
    );
    expect(series).toEqual([
      { bucket_start: 'a', block_ratio: 50 },
      { bucket_start: 'b', block_ratio: 0 },
    ]);
  });

  it('routes: 값이 맞는 첫 대상으로, 없으면 기본 대상 (README §4.14)', () => {
    const drill: ContentDrilldown = {
      target: { screen: 'search' },
      pass: [{ column: 'device_type', to: 'device_type' }],
      filter: null,
      time: 'board',
      routes: { column: 'device_type', cases: [{ in: [4], target: { board: 'monitor.ddos' }, pass: [], filter: null }] },
    };
    expect(routeFor(drill, { device_type: 4 }).target).toEqual({ board: 'monitor.ddos' });
    expect(routeFor(drill, { device_type: 1 }).target).toEqual({ screen: 'search' });
    expect(routeFor(drill, { device_type: '4' }).target).toEqual({ screen: 'search' });
  });

  it('막대 시계열은 96개 이하(24시간 → 15분), 선은 360개 이하(24시간 → 5분) (J14-10)', () => {
    expect(pickInterval(24 * H, new Set(), MAX_BAR_BUCKETS)).toBe('15m');
    expect(pickInterval(24 * H)).toBe('5m');
  });

  it('화면 설명에서 명세 번호를 뺀다 (J14-1)', () => {
    expect(operatorText('장비를 가리지 않고 "지금 위험한가"에 답한다(SC-R1). 1차 위젯 D1~D5·D7·D8.')).toBe('장비를 가리지 않고 "지금 위험한가"에 답한다.');
    expect(operatorText('방화벽 허용·차단, 존 간 흐름(M-FW1·FW3·FW6).')).toBe('방화벽 허용·차단, 존 간 흐름.');
    expect(operatorText('IP 하나가 무엇을 했나(출발지·목적지 둘 다).')).toBe('IP 하나가 무엇을 했나(출발지·목적지 둘 다).');
  });

  it('색 표: 프로토콜 ICMP v4·v6 같은 색, 카테고리 뜻 고정', () => {
    const paints = palette('proto', [
      { key: 'p1', value: 1, total: 5 },
      { key: 'p58', value: 58, total: 4 },
      { key: 'p6', value: 6, total: 50 },
    ]);
    expect([...paints.keys()]).toEqual(['p6', 'p1', 'p58']);
    expect(paints.get('p58')).toEqual({ color: 'var(--series-3)', muted: true });
    expect(palette('category', [{ key: 'd', value: 'ddos', total: 1 }]).get('d')?.color).toBe('var(--series-3)');
  });
});
