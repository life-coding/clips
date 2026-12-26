/**
 * 콘텐츠 API 목(content.ts)이 명세를 지키는지 — content.yaml 응답 모양, 펼치기 규칙(spec/content/README.md §4.1·§4.2),
 * 펼친 질의가 IR 스키마를 통과하는지, 그리는 법이 widget.schema.json `Viz`를 통과하는지. 네트워크에 의존하지 않는다.
 */
import { readFileSync, readdirSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import Ajv2020 from 'ajv/dist/2020.js';
import addFormats from 'ajv-formats';
import { describe, expect, it } from 'vitest';
import { buildSpecValidators } from '../spec-schemas.ts';
import { MockState } from '../state.ts';
import { runSearch, runStats } from '../query.ts';
import { ContentCatalog, andOf } from '../content.ts';

const spec = buildSpecValidators();
const here = dirname(fileURLToPath(import.meta.url));
const SPEC_ROOT = resolve(here, '../../../../spec');
const NOW_MS = Date.parse('2026-12-01T00:00:00Z');

/** spec/ir·spec/content의 JSON Schema를 `$id`로 묶는다(widget.schema.json이 IR을 `$id`로 가리킨다). */
function contentAjv(): InstanceType<typeof Ajv2020> {
  const ajv = new Ajv2020({ strict: false, allErrors: true });
  addFormats(ajv);
  for (const dir of ['ir', 'content']) {
    for (const file of readdirSync(resolve(SPEC_ROOT, dir)).filter((name) => name.endsWith('.schema.json'))) {
      ajv.addSchema(JSON.parse(readFileSync(resolve(SPEC_ROOT, dir, file), 'utf8')) as object);
    }
  }
  return ajv;
}

const ajv = contentAjv();
const VIZ = 'https://clipsplatform.dev/spec/content/v0/widget.schema.json#/$defs/Viz';
const AGGREGATION_IR = 'https://clipsplatform.dev/spec/ir/v0/aggregation.schema.json';
const QUERY_IR = 'https://clipsplatform.dev/spec/ir/v0/query.schema.json';

function check(schema: string, value: unknown): void {
  const validate = spec.validator('content.yaml', schema);
  expect(validate(value), `content.yaml#${schema}: ${spec.explain(validate)}`).toBe(true);
}

function stripScoreExpansion(viz: Record<string, unknown>): Record<string, unknown> {
  const score = viz['score'];
  if (typeof score !== 'object' || score === null) return viz;
  const { max: _max, factors, ...rest } = score as Record<string, unknown>;
  void _max;
  const cleaned = (Array.isArray(factors) ? factors : []).map((factor: Record<string, unknown>) => {
    const { label: _l, tiers: _t, per: _p, max_points: _m, min: _n, ...kept } = factor;
    void _l; void _t; void _p; void _m; void _n;
    return kept;
  });
  return { ...viz, score: { ...rest, factors: cleaned } };
}

const TIME_RANGE = { from: '2026-11-30T00:00:00Z', to: '2026-12-01T00:00:00Z', field: 'event_time' };

describe('콘텐츠 화면 목록·화면 하나 (content.yaml)', () => {
  const state = new MockState({ processStatusOverrides: {}, refreshStore: false }, NOW_MS);
  const context = state.contentContext();

  it('목록이 명세를 지키고 정렬이 section → order다', () => {
    const list = state.content.list(null, context);
    check('BoardListResponse', list);
    const ids = list.items.map((item) => item.id);
    // J39 팩: Dashboard 탭 보드 → 보안 관제 탭 보드 → Analysis, 메뉴 없는 화면(옆 패널·드릴 전용)은 뒤.
    expect(ids.slice(0, 5)).toEqual(['dashboard.overview', 'dashboard.firewall', 'dashboard.ips', 'dashboard.ddos', 'monitor.overview']);
    expect(ids).toContain('entity.ip');
    expect(state.content.list('monitor', context).items.every((item) => item.menu?.section === 'monitor')).toBe(true);
  });

  it('모든 화면이 명세를 지키고, 펼친 질의는 IR, 그리는 법은 Viz 스키마를 통과한다', () => {
    const vizValid = ajv.getSchema(VIZ);
    expect(vizValid).toBeDefined();
    for (const summary of state.content.list(null, context).items) {
      const board = state.content.get(summary.id, context);
      check('Board', board);
      for (const widget of Object.values(board.widgets)) {
        // content.yaml Widget.viz: server는 점수 모델을 풀어 score.max·factors[].label·tiers…를 넣는다(S11) — 그 칸을 빼고 원본 모양을 본다.
        const viz = stripScoreExpansion(widget.viz);
        expect(vizValid?.(viz), `${widget.id} viz: ${JSON.stringify(vizValid?.errors)}`).toBe(true);
        if (widget.source.kind === 'stats') {
          const validate = ajv.getSchema(AGGREGATION_IR);
          const ir = { ...widget.source.request, time_range: TIME_RANGE };
          expect(validate?.(ir), `${widget.id} IR: ${JSON.stringify(validate?.errors)}`).toBe(true);
        } else if (widget.source.kind === 'search') {
          const validate = ajv.getSchema(QUERY_IR);
          const ir = { ...widget.source.request, time_range: TIME_RANGE };
          expect(validate?.(ir), `${widget.id} IR: ${JSON.stringify(validate?.errors)}`).toBe(true);
        }
      }
    }
  });

  // 위젯마다 테스트 하나(J20): 카운터 레코드 위 집계가 위젯당 ~0.2초라 한 테스트에 몰면 느린 CI에서 5초 제한에 닿는다.
  const ddosWidgets = Object.values(state.content.get('monitor.ddos', context).widgets).filter(
    (widget) => widget.source.kind === 'stats' && widget.id.startsWith('ddos.'),
  );
  it('ddos 위젯이 있다', () => {
    expect(ddosWidgets.length).toBeGreaterThan(0);
  });
  it.each(ddosWidgets.map((widget) => [widget.id, widget] as const))('펼친 질의를 목이 그대로 실행한다(min·max 포함) — %s', (_id, widget) => {
    if (widget.source.kind !== 'stats') return;
    const outcome = runStats({ ir: { ...widget.source.request, time_range: TIME_RANGE } }, state.eventsFor({ ir: widget.source.request }), 'req');
    expect(outcome.response.result.columns.length).toBeGreaterThan(0);
  });

  it('§4.2 조립 순서: 화면 장비 유형 → 위젯 scope → 위젯 조건(상수 풀림)', () => {
    // J39: 방화벽 탭 보드의 device_types(NGFW)가 1번 — 옛 보안 관제 화면 하나는 세 유형 모두였다.
    const board = state.content.get('monitor.firewall', context);
    const widget = board.widgets['fw.top_blocked_sources'];
    expect(widget?.source.kind).toBe('stats');
    const filter = widget?.source.kind === 'stats' ? widget.source.request['filter'] : null;
    expect(filter).toEqual({
      op: 'and',
      nodes: [
        { op: 'in', field: 'device_type', values: [1].map((value) => ({ type: 'int64', value })) },
        { op: 'eq', field: 'category', value: { type: 'string', value: 'traffic' } },
        {
          op: 'in',
          field: 'action',
          values: ['deny', 'reset', 'rate_limit', 'quarantine'].map((value) => ({ type: 'string', value })),
        },
      ],
    });
    expect(widget?.drilldown).toEqual({ target: { board: 'analysis.target' }, pass: [{ column: 'src_ip', to: 'ip' }], filter: null, time: 'board' });
  });

  it('조건이 없으면 filter를 빼고, 하나면 and 없이 그 노드다', () => {
    expect(andOf([])).toBeNull();
    const node = { op: 'eq', field: 'a', value: { type: 'string', value: 'x' } };
    expect(andOf([node])).toBe(node);
    const dashboard = state.content.get('dashboard.overview', context);
    const trend = dashboard.widgets['dashboard.event_trend'];
    expect(trend?.source.kind === 'stats' && 'filter' in trend.source.request).toBe(false);
  });

  it('자리 새로고침은 자리 → 위젯 → 화면 순으로 고른다', () => {
    const ddos = state.content.get('monitor.ddos', context);
    const refresh = Object.fromEntries(ddos.layout.items.map((item) => [item.widget, item.refresh_s]));
    // 화면 refresh_s(5, J39 탭 보드 — 옛 DDoS 보기 값): 위젯 값이 없는 자리는 화면 값, 위젯이 정한 자리는 위젯 값.
    expect(refresh['ddos.attack_table']).toBe(5);
    expect(refresh['ddos.pass_vs_drop']).toBe(10);
    expect(state.content.get('analysis.target', context).layout.items.every((item) => item.refresh_s === 0)).toBe(true);
  });

  it('SC-D4: 그 유형의 장비가 모두 삭제되면 화면이 꺼진다(200, enabled false)', () => {
    const local = new MockState({ processStatusOverrides: {}, refreshStore: false }, NOW_MS);
    const ddos = local.registry.list(new URLSearchParams()).devices.filter((device) => device.device_type_code === 4);
    for (const device of ddos) local.registry.remove(device.id, NOW_MS);
    const board = local.content.get('analysis.ddos_history', local.contentContext());
    check('Board', board);
    expect(board.enabled).toBe(false);
    expect(board.disabled_reason).toBe('no_registered_device');
    expect(local.content.get('dashboard.overview', local.contentContext()).enabled).toBe(true);
  });

  it('못 하는 기능을 쓰는 위젯은 unavailable(이유와 함께)', () => {
    const local = new MockState({ processStatusOverrides: {}, refreshStore: false, contentUnavailable: ['store.category.metrics', 'ir.metric.min'] }, NOW_MS);
    const board = local.content.get('monitor.ddos', local.contentContext());
    expect(board.widgets['ddos.health_layers']?.availability.state).toBe('unavailable');
    expect(board.widgets['ddos.health_layers']?.availability.reasons[0]?.code).toBe('capability_missing');
    expect(board.widgets['ddos.attack_timeline']?.availability.reasons.some((reason) => reason.detail.includes('min'))).toBe(true);
    expect(board.widgets['ddos.attack_types']?.availability.state).toBe('available');
  });

  it('S8: from → IR source, 자리마다 param_fields(범위 밖 필드는 빼고 ignore_params면 빈 목록)', () => {
    const board = state.content.get('analysis.attack_detail', context);
    const fields = Object.fromEntries(board.layout.items.map((item) => [item.widget, item.param_fields?.['attack']]));
    expect(fields['ddos.attack_summary']).toEqual(['attack_id']);
    expect(fields['ddos.attack_phase_log']).toEqual(['attack_id']);
    expect(fields['ddos.attack_top_sources']).toEqual(['threat_attack_id']);
    expect(fields['ddos.traffic_inout']).toEqual([]);
    expect(fields['ddos.attack_phase_compare']).toEqual([]);
    const summary = board.widgets['ddos.attack_summary'];
    expect(summary !== undefined && 'request' in summary.source && summary.source.request['source']).toBe('attacks');
    // 인자 없는 화면은 칸을 뺀다.
    expect(state.content.get('monitor.overview', context).layout.items.every((item) => item.param_fields === undefined)).toBe(true);
  });

  it('S10: routes의 장비 유형 이름 → 코드, derive where 상수 → {column, in}', () => {
    const dashboard = state.content.get('dashboard.overview', context);
    const routes = dashboard.widgets['dashboard.device_type_activity']?.drilldown?.routes;
    expect(routes?.column).toBe('device_type');
    expect(routes?.cases.map((entry) => [entry.in, entry.target])).toContainEqual([[4], { board: 'monitor.ddos' }]);
    const ratio = state.content.get('dashboard.firewall', context).widgets['fw.block_ratio']?.viz as { derive: { columns: { numerator: { where: unknown } }[] } };
    expect(ratio.derive.columns[0]?.numerator.where).toEqual({ column: 'action', in: ['deny', 'reset', 'rate_limit', 'quarantine'] });
  });

  it('모르는 화면은 404, 모르는 구역은 400', () => {
    expect(() => state.content.get('monitor.nothing', context)).toThrow();
    expect(() => state.content.list('nowhere', context)).toThrow();
  });

  it('ETag는 등록 장비 유형이 바뀌면 바뀐다', () => {
    const catalog = new ContentCatalog();
    const before = catalog.etag({ registeredTypeCodes: new Set([1, 4]), unavailable: new Set() });
    expect(catalog.etag({ registeredTypeCodes: new Set([4, 1]), unavailable: new Set() })).toBe(before);
    expect(catalog.etag({ registeredTypeCodes: new Set([1]), unavailable: new Set() })).not.toBe(before);
  });
});

describe('S11-IA 펼치기 (J16 목 — README §4.16~§4.20)', () => {
  const state = new MockState({ processStatusOverrides: {}, refreshStore: false }, NOW_MS);
  const context = state.contentContext();

  it('J39 탭 보드: 구역 monitor의 탭 보드 넷이 menu.tab·tab_label·badge를 갖고, 보기는 없다(README §4.34)', () => {
    const tabs = state.content.list('monitor', context).items.map((item) => [item.id, item.menu?.tab, item.menu?.tab_label]);
    expect(tabs).toEqual([
      ['monitor.overview', 'overview', null],
      ['monitor.firewall', 'firewall', '방화벽'],
      ['monitor.ips', 'ips', 'IPS'],
      ['monitor.ddos', 'ddos', 'DDoS'],
    ]);
    const ips = state.content.get('monitor.ips', context);
    check('Board', ips);
    expect(ips.presentation).toBe('page');
    expect(ips.views).toBeUndefined();
    expect(ips.device_types.map((type) => type.name)).toEqual(['IPS', 'NGFW']);
    expect(ips.badge).toEqual({ widget: 'ips.high_severity_count', tone: 'warning', range: '15m', refresh_s: 30, when: 'nonzero' });
    // A17b 팩: 방화벽 탭 머리 "!"(badge.when outside_baseline, §4.22).
    expect(state.content.get('monitor.firewall', context).badge).toMatchObject({ widget: 'fw.block_eps', when: 'outside_baseline' });
    const ddos = state.content.get('monitor.ddos', context);
    expect(ddos.badge?.tone).toBe('critical');
    // 머리 숫자 위젯도 widgets에 든다.
    for (const id of ['monitor.overview', 'monitor.firewall', 'monitor.ips', 'monitor.ddos']) {
      const board = state.content.get(id, context);
      if (board.badge != null) expect(board.widgets[board.badge.widget]).toBeDefined();
    }
  });

  it('T7: 유형의 장비가 모두 삭제되면 그 탭 보드만 enabled false(통합은 그대로)', () => {
    const local = new MockState({ processStatusOverrides: {}, refreshStore: false }, NOW_MS);
    for (const device of local.registry.list(new URLSearchParams()).devices.filter((entry) => entry.device_type_code === 4)) local.registry.remove(device.id, NOW_MS);
    const ddos = local.content.get('monitor.ddos', local.contentContext());
    check('Board', ddos);
    expect(ddos.enabled).toBe(false);
    expect(ddos.disabled_reason).toBe('no_registered_device');
    expect(local.content.get('monitor.overview', local.contentContext()).enabled).toBe(true);
    expect(local.content.get('monitor.firewall', local.contentContext()).enabled).toBe(true);
  });

  it('통합 탭 보드: global 자리 없음, 알약 필드는 화면 전체 ∩ 위젯 범위, 장비 상태 자리는 빈 목록', () => {
    const board = state.content.get('dashboard.overview', context);
    check('Board', board);
    expect(board.presentation).toBe('page');
    const band = board.layout.items.find((item) => item.widget === 'dashboard.disconnected_devices');
    expect(band?.global).toBe(false);
    expect(band?.filter_fields).toEqual([]);
    const names = (board.filter_fields ?? []).map((entry) => entry.field);
    expect(names).toEqual([...names].sort());
    expect(names).toContain('signature');
    for (const item of board.layout.items) for (const field of item.filter_fields ?? []) expect(names).toContain(field);
  });

  it('누르기: 명시 동작은 순서대로, 개체 칸 표 기본 = peek(V18, G7), peek은 개체 사전으로 drawer를 채운다', () => {
    const board = state.content.get('monitor.firewall', context);
    const table = board.widgets['fw.top_blocked_sources'];
    check('Widget', table);
    expect(table?.interaction?.actions.map((action) => action.kind)).toEqual(['filter', 'exclude', 'peek', 'search', 'open']);
    expect(table?.interaction?.defaults.value).toBe('peek');
    const peek = table?.interaction?.actions.find((action) => action.kind === 'peek');
    expect(peek).toMatchObject({ column: 'src_ip', entity: 'ip', drawer: 'entity.ip' });
    expect(board.filter_fields?.find((entry) => entry.field === 'src_ip')).toEqual({ field: 'src_ip', type: 'ip', entity: 'ip' });
  });

  it('누르기: 타일 conditions는 상수를 풀고, 묵시 동작은 시계열 time_zoom·옛 대상 search를 더한다', () => {
    const board = state.content.get('monitor.overview', context);
    const tile = board.widgets['dashboard.high_severity_count'];
    expect(tile?.interaction?.defaults.tile).toBe('filter');
    const condition = tile?.interaction?.actions.find((action) => action.kind === 'filter')?.conditions[0];
    expect(condition?.const_ref).toBe('high_severity');
    expect(condition?.filter['op']).toBe('in');
    const trend = state.content.get('monitor.firewall', context).widgets['fw.allow_deny_trend'];
    expect(trend?.interaction?.defaults.bucket).toBe('time_zoom');
    expect(trend?.group).toBeDefined();
  });

  it('J17 server(H16 WidgetInteractions)와 같은 규칙: 묵시 peek은 칸·종류를 누를 때 정하고, 대상이 검색이면 search 칸 없음, expand는 레코드 검색만, 시각 칸은 알약이 아님, global은 늘 준다', () => {
    const security = state.content.get('monitor.overview', context);
    // 레코드 검색 위젯의 peek(칸 없음 — 누를 때 정한다)·expand. A27: 통합 탭은 장비 전체 흐름(security.high_severity_feed), ips.high_severity_feed는 IPS 탭.
    const feed = state.content.get('monitor.ips', context).widgets['ips.high_severity_feed'];
    const peek = feed?.interaction?.actions.find((action) => action.kind === 'peek');
    expect(peek).toMatchObject({ column: null, entity: null, drawer: null });
    expect(feed?.interaction?.actions.some((action) => action.kind === 'expand')).toBe(true);
    const topAttacks = state.content.get('dashboard.overview', context).widgets['dashboard.top_attacks'];
    const search = topAttacks?.interaction?.actions.find((action) => action.kind === 'search');
    expect(search?.columns).toEqual([]);
    const attackTable = state.content.get('monitor.ddos', context).widgets['ddos.attack_table'];
    expect(attackTable?.interaction?.actions.some((action) => action.kind === 'expand')).toBe(false);
    for (const action of attackTable?.interaction?.actions ?? []) expect(action.columns).not.toContain('attack_started_at');
    for (const item of security.layout.items) expect(typeof item.global).toBe('boolean');
  });

  it('개체 사전: GET /content/entities 모양, page가 없으면 drawer', () => {
    const entities = state.content.entities();
    check('EntityListResponse', entities);
    expect(entities.items[0]).toMatchObject({ kind: 'ip', drawer: 'entity.ip', page: 'analysis.target' });
    const drawer = state.content.get('entity.ip', context);
    check('Board', drawer);
    expect(drawer.presentation).toBe('drawer');
    expect(drawer.menu).toBeNull();
  });
});

describe('S11 펼치기 (J15 목 — README §4.21~§4.28)', () => {
  const state = new MockState({ processStatusOverrides: {}, refreshStore: false }, NOW_MS);
  const context = state.contentContext();

  it('보조 질의: 질의마다 정적 조건(자기 scope), then·bind·time 그대로, 자리마다 input_fields', () => {
    const board = state.content.get('dashboard.overview', context);
    const risk = board.widgets['analysis.source_risk'];
    check('Widget', risk);
    const source = risk?.source;
    expect(source?.kind).toBe('stats');
    const inputs = source?.kind === 'stats' ? (source.inputs ?? []) : [];
    // S14 예제 모양(J22 목): 고위험 + 처음 봄(원천 entities, scope {} — 위젯 category 범위를 받지 않는다).
    expect(inputs.map((input) => input.id)).toEqual(['high', 'seen']);
    const seen = inputs[1];
    expect(seen?.request['source']).toBe('entities');
    expect(JSON.stringify(seen?.request['filter'])).toContain('"field":"entity_kind"');
    expect(seen?.then[0]).toMatchObject({ input: 'main', column: 'src_ip', field: 'entity_ip' });
    const slot = board.layout.items.find((item) => item.widget === 'analysis.source_risk');
    expect(Object.keys(slot?.input_fields ?? {})).toEqual(['high', 'seen']);
    const viz = risk?.viz as { score: { columns: { name: string; key?: string; where?: unknown }[]; factors: { factor: string }[] } };
    expect(viz.score.columns.find((column) => column.name === 'seen_new')).toMatchObject({ key: 'entity_ip', where: [{ column: 'first_seen', within_range: true }] });
    expect(viz.score.factors.map((factor) => factor.factor)).toContain('first_seen');
    expect(viz.score.factors.map((factor) => factor.factor)).not.toContain('allowed_after');
    // 처음 봄 질의가 목에서 돈다(then은 화면이 붙인다 — 여기서는 틀 그대로).
    const seenIr = { ...seen?.request, time_range: TIME_RANGE };
    const outcome = runStats({ ir: seenIr }, state.eventsFor({ ir: seenIr }), 'req');
    expect(outcome.response.result.columns.map((column) => column.name)).toEqual(['entity_ip', 'first_seen', 'count']);
    const validate = ajv.getSchema(AGGREGATION_IR);
    for (const input of inputs) expect(validate?.({ ...input.request, time_range: TIME_RANGE }), JSON.stringify(validate?.errors)).toBe(true);
  });

  it('점수 모델을 풀고(label·tiers·per, max), 장비 유형이 없는 항목은 뺀다', () => {
    const viz = state.content.get('dashboard.overview', context).widgets['analysis.source_risk']?.viz as { score: { max: number; factors: { factor: string; label?: string; per?: number; tiers?: unknown[] }[] } };
    expect(viz.score.max).toBe(100);
    expect(viz.score.factors.find((factor) => factor.factor === 'high_severity')).toMatchObject({ label: '고위험 탐지', per: 10, max_points: 30 });
    expect(viz.score.factors.some((factor) => factor.factor === 'ddos_party')).toBe(true);
    const local = new MockState({ processStatusOverrides: {}, refreshStore: false }, NOW_MS);
    for (const device of local.registry.list(new URLSearchParams()).devices.filter((entry) => entry.device_type_code === 4)) local.registry.remove(device.id, NOW_MS);
    const without = local.content.get('dashboard.overview', local.contentContext()).widgets['analysis.source_risk']?.viz as typeof viz;
    expect(without.score.factors.some((factor) => factor.factor === 'ddos_party')).toBe(false);
  });

  it('카드 장비 유형 칩(server H17 규칙): 선언(선언 순서) → 질의(화면 device_types 포함 정적 조건, 사전 순서) → 범위, registered', () => {
    const dashboard = state.content.get('dashboard.overview', context);
    expect(dashboard.widgets['analysis.source_risk']?.device_types).toMatchObject({ source: 'declared' });
    expect(dashboard.widgets['analysis.source_risk']?.device_types?.items.map((item) => item.name)).toEqual(['NGFW', 'IPS', 'DDOS']);
    expect(dashboard.widgets['analysis.source_risk']?.device_types?.items.every((item) => item.registered)).toBe(true);
    const security = state.content.get('monitor.firewall', context);
    // 화면 device_types(§4.2 1번)도 질의 조건이다 — 탭 화면 위젯은 화면 유형을 칩 출처로 갖는다(J15 결정 5를 server에 맞춰 되돌림).
    expect(security.widgets['fw.top_blocked_sources']?.device_types?.source).toBe('query');
    // 화면 유형이 없는 Dashboard의 범위만 있는 위젯은 카테고리(범위)에서.
    const categoryOnly = Object.values(dashboard.widgets).find((widget) => widget.device_types?.source === 'category');
    expect(categoryOnly).toBeDefined();
    const codes = categoryOnly?.device_types?.items.map((item) => item.code) ?? [];
    // 사전 순서(코드 순서가 아니다 — 사전 항목 순).
    // D6: vmCallback(ATP)이 threat 카테고리에 들어와 ATP(8)도 범위에 있다.
    expect(codes).toEqual([1, 5, 4, 8].filter((code) => codes.includes(code)));
  });

  it('점수 모델 per 항목은 min 기본 1(server ScoreModels.resolveFactor)', () => {
    const viz = state.content.get('dashboard.overview', context).widgets['analysis.source_risk']?.viz as { score: { factors: { factor: string; min?: number; per?: number }[] } };
    for (const factor of viz.score.factors.filter((entry) => entry.per !== undefined)) expect(factor.min).toBe(1);
  });

  it('목 예제: 기준선 거울 차트가 보안 관제 DDoS 탭 맨 아래에 있다(J18)', () => {
    const security = state.content.get('monitor.ddos', context);
    expect(security.layout.items.at(-1)?.widget).toBe('mock.traffic_inout_baseline');
    const viz = security.widgets['mock.traffic_inout_baseline']?.viz as { kind: string; baseline?: unknown };
    expect(viz.kind).toBe('mirror_area');
    expect(viz.baseline).toBeDefined();
  });
});

describe('S12 원천 entities·예제 (J19 목 — IR §3.4, README §4.29~§4.32)', () => {
  it('개체 행: 날 단위, first_seen은 기간 시작으로 자르지 않는다, events·days는 기간과 겹친 날만', async () => {
    const { entityRows } = await import('../entities.ts');
    const at = (iso: string) => ({ event_time: iso, device_type: 1, device_id: 3, category: 'threat', src_ip: '10.0.0.1', signature: 'X' });
    const events = [at('2026-11-01T05:00:00Z'), at('2026-11-30T23:00:00Z'), at('2026-12-01T01:00:00Z'), at('2026-12-01T02:00:00Z')];
    const rows = entityRows(events, { from: '2026-12-01T01:30:00Z', to: '2026-12-01T02:30:00Z' });
    const ip = rows.find((row) => row['entity_kind'] === 'src_ip');
    expect(ip).toMatchObject({ entity_value: '10.0.0.1', entity_ip: '10.0.0.1', entity_first_seen: '2026-11-01T05:00:00.000Z', entity_events: 2, entity_days: 1 });
    expect(ip?.['entity_last_seen']).toBe('2026-12-01T02:00:00.000Z');
    expect(rows.some((row) => row['entity_kind'] === 'signature' && row['entity_value'] === 'X')).toBe(true);
    // 다른 날만 있는 기간은 행이 없다.
    expect(entityRows(events, { from: '2026-11-10T00:00:00Z', to: '2026-11-11T00:00:00Z' })).toEqual([]);
  });

  it('개체 종류 = 저장소 기본 entity.kinds(columns.json): 앱을 모으고, 목적지 포트는 허용만·traffic 출발지는 막은 조치만, 대소문자 무시, 포트 0 포함 (J21)', async () => {
    const { entityRows, ENTITY_KINDS } = await import('../entities.ts');
    const columns = JSON.parse(readFileSync(resolve(SPEC_ROOT, '../schema/ddl/clickhouse/columns.json'), 'utf8')) as {
      entity_seen: { kinds: { category: string; entity_kind: string; actions: string[] }[] };
    };
    expect(ENTITY_KINDS.map((kind) => `${kind.category}.${kind.field}`)).toEqual(columns.entity_seen.kinds.map((kind) => `${kind.category}.${kind.entity_kind}`));
    const base = { event_time: '2026-12-01T01:00:00Z', device_type: 1, device_id: 3, category: 'traffic', src_ip: '10.0.0.9', app: 'ssh' };
    const rows = entityRows(
      [
        { ...base, action: 'allow', dst_port: 22 },
        { ...base, action: 'Deny', dst_port: 23 },
        { ...base, action: 'allow', dst_port: 0, src_ip: '::' },
      ],
      { from: '2026-12-01T00:00:00Z', to: '2026-12-02T00:00:00Z' },
    );
    const kinds = (kind: string) => rows.filter((row) => row['entity_kind'] === kind).map((row) => row['entity_value']).sort();
    expect(kinds('dst_port')).toEqual(['0', '22']);
    expect(rows.find((row) => row['entity_kind'] === 'dst_port' && row['entity_value'] === '22')).toMatchObject({ entity_port: 22, entity_ip: null, category: 'traffic' });
    // traffic 출발지는 막은 조치(Deny — 대소문자 무시)일 때만, '::'은 값이 아니다.
    expect(kinds('src_ip')).toEqual(['10.0.0.9']);
    expect(rows.filter((row) => row['entity_kind'] === 'src_ip')[0]?.['entity_events']).toBe(1);
    expect(kinds('app')).toEqual(['ssh']);
    expect(kinds('dst_ip')).toEqual([]);
  });

  it('IR source entities로 집계하고 time_series는 거절한다', () => {
    const state = new MockState({ processStatusOverrides: {}, refreshStore: false }, NOW_MS);
    const ir = {
      version: 'v0',
      source: 'entities',
      time_range: TIME_RANGE,
      filter: { op: 'eq', field: 'entity_kind', value: { type: 'string', value: 'src_ip' } },
      aggregation: { kind: 'group_by', fields: ['entity_ip'], metrics: [{ op: 'min', field: 'entity_first_seen', alias: 'first_seen' }], limit: 5 },
    };
    const outcome = runStats({ ir }, state.eventsFor({ ir }), 'req');
    expect(outcome.response.result.columns.map((column) => column.name)).toEqual(['entity_ip', 'first_seen']);
    expect(outcome.response.result.rows.length).toBeGreaterThan(0);
    expect(() => runStats({ ir: { ...ir, aggregation: { kind: 'time_series', interval: '1h', metrics: [{ op: 'count' }] } } }, state.eventsFor({ ir }), 'req')).toThrow();
  });

  it('목 예제 자리와 사용 가능 여부(원천 entities 없음 → unavailable)', () => {
    // 같은 시각의 상태는 자료를 나눠 쓴다(state.ts STORE_CACHE) — 상태를 둘 만들어도 수만 행을 다시 만들지 않는다.
    const state = new MockState({ processStatusOverrides: {}, refreshStore: false }, NOW_MS);
    const dashboard = state.content.get('dashboard.overview', state.contentContext());
    check('Board', dashboard);
    // A20부터 원천 entities 위젯은 팩이 놓는다 — 목 전용 mock.new_sources는 없다.
    expect(dashboard.widgets['mock.new_sources']).toBeUndefined();
    expect(dashboard.layout.items.some((item) => item.widget === 'security.new_threat_sources')).toBe(true);
    expect(dashboard.widgets['security.new_threat_sources']?.availability.state).toBe('available');
    // S12 모양은 팩(A19)이 놓는다 — 목은 같은 위젯을 다시 놓지 않는다(한 번만 나온다).
    const ipsItems = state.content.get('dashboard.ips', state.contentContext()).layout.items;
    expect(ipsItems.some((item) => item.widget === 'ips.first_seen_signatures')).toBe(false);
    const entityIp = state.content.get('entity.ip', state.contentContext());
    expect(entityIp.layout.items.filter((item) => item.widget === 'entity.ip_event_strip')).toHaveLength(1);
    const local = new MockState({ processStatusOverrides: {}, refreshStore: false, contentUnavailable: ['source.entities'] }, NOW_MS);
    const off = local.content.get('dashboard.overview', local.contentContext()).widgets['security.new_threat_sources'];
    expect(off?.availability).toMatchObject({ state: 'unavailable', reasons: [{ code: 'capability_missing' }] });
  });
});

describe('콘텐츠용 목 데이터', () => {
  const state = new MockState({ processStatusOverrides: {}, refreshStore: false }, NOW_MS);
  const lastHour = { from: '2026-11-30T23:00:00Z', to: '2026-12-01T00:00:00Z' };

  it('진행 중 공격(시작만 있다)이 최근 1시간에 있다', () => {
    const outcome = runStats(
      {
        ir: {
          version: 'v0',
          time_range: lastHour,
          filter: { op: 'eq', field: 'category', value: { type: 'string', value: 'ddos' } },
          aggregation: {
            kind: 'group_by',
            fields: ['attack_id'],
            metrics: [
              { op: 'distinct_count', field: 'attack_phase', alias: 'phases' },
              { op: 'min', field: 'event_time', alias: 'started_at' },
              { op: 'max', field: 'rate', alias: 'peak' },
              { op: 'avg', field: 'rate', alias: 'mean' },
            ],
            limit: 100,
          },
        },
      },
      state.events,
      'req',
    );
    const rows = outcome.response.result.rows;
    expect(rows.some((row) => row[1] === 1)).toBe(true);
    // min(event_time)은 시각 문자열, max·avg는 수(spec/ir/README.md §3.2 3.23).
    expect(typeof rows[0]?.[2]).toBe('string');
    expect(typeof rows[0]?.[3]).toBe('number');
  });

  it('카운터 레코드는 category = metrics를 고정한 질의에서만 읽힌다', () => {
    const metricsFilter = { op: 'eq', field: 'category', value: { type: 'string', value: 'metrics' } };
    expect(state.eventsFor({ ir: { filter: metricsFilter } }).every((event) => event['category'] === 'metrics')).toBe(true);
    expect(state.eventsFor({ ir: {} }).some((event) => event['category'] === 'metrics')).toBe(false);
    const outcome = runStats(
      {
        ir: {
          version: 'v0',
          time_range: lastHour,
          filter: { op: 'and', nodes: [metricsFilter, { op: 'eq', field: 'summary', value: { type: 'bool', value: true } }] },
          aggregation: { kind: 'time_series', interval: '5m', metrics: [{ op: 'sum', field: 'bytes' }], group_by: ['stat_direction'], limit: 4 },
        },
      },
      state.eventsFor({ ir: { filter: metricsFilter } }),
      'req',
    );
    expect(new Set(outcome.response.result.rows.map((row) => row[1]))).toEqual(new Set(['inbound', 'outbound']));
  });

  it('attacks 원천: 공격 하나 = 행 하나, 진행 중은 attack_state = open, 최고 속도는 연결된 탐지 레코드까지(S8·S9)', () => {
    const search = runSearch(
      {
        ir: {
          version: 'v0',
          source: 'attacks',
          time_range: lastHour,
          filter: { op: 'eq', field: 'attack_state', value: { type: 'string', value: 'open' } },
          limit: 50,
        },
      },
      state.events,
      'req',
    );
    expect(search.response.rows.length).toBeGreaterThanOrEqual(2);
    for (const row of search.response.rows) {
      expect(row.fields['attack_state']).toBe('open');
      expect(row.fields['attack_phases']).toEqual(['start']);
    }
    const started = search.response.rows.map((row) => String(row.fields['attack_started_at']));
    expect([...started].sort().reverse()).toEqual(started);
    // S13 §3.3: attacks의 time_series는 시작 시각이 든 버킷 하나에만 — 버킷 합 = 기간에 시작한 공격 수.
    const series = runStats({ ir: { version: 'v0', source: 'attacks', time_range: lastHour, aggregation: { kind: 'time_series', interval: '1m', metrics: [{ op: 'count' }] } } }, state.events, 'req');
    const total = series.response.result.rows.reduce((sum, row) => sum + Number(row[1]), 0);
    const startedInRange = runStats(
      {
        ir: {
          version: 'v0',
          source: 'attacks',
          time_range: lastHour,
          filter: { op: 'gte', field: 'attack_started_at', value: { type: 'timestamp', value: lastHour.from } },
          aggregation: { kind: 'count' },
        },
      },
      state.events,
      'req',
    );
    expect(total).toBe(Number(startedInRange.response.result.rows[0]?.[0]));
  });

  it('S13: percentile(기본 이름 p<p>_<field>, 선형 보간, 근사 표시)·having(지표 칸, and) — pending 예제 q20·q23', () => {
    const range = { from: '2026-11-30T00:00:00Z', to: '2026-12-01T00:00:00Z', field: 'event_time' };
    const p = runStats(
      { ir: { version: 'v0', time_range: range, aggregation: { kind: 'group_by', fields: ['category'], metrics: [{ op: 'percentile', field: 'bytes', p: 95 }, { op: 'percentile', field: 'bytes', p: 50, approximate: false }], limit: 5 } } },
      state.events,
      'req',
    );
    expect(p.response.result.columns.map((column) => [column.name, column.approximate ?? false])).toEqual([
      ['category', false],
      ['p95_bytes', true],
      ['p50_bytes', false],
    ]);
    for (const row of p.response.result.rows) expect(Number(row[1])).toBeGreaterThanOrEqual(Number(row[2]));
    const having = runStats(
      {
        ir: {
          version: 'v0',
          time_range: range,
          aggregation: { kind: 'group_by', fields: ['src_ip'], metrics: [{ op: 'count' }], having: [{ key: 'count', op: 'gte', value: { type: 'int64', value: 3 } }], limit: 100 },
        },
      },
      state.events,
      'req',
    );
    expect(having.response.result.rows.length).toBeGreaterThan(0);
    for (const row of having.response.result.rows) expect(Number(row[1])).toBeGreaterThanOrEqual(3);
    expect(() =>
      runStats({ ir: { version: 'v0', time_range: range, aggregation: { kind: 'group_by', fields: ['src_ip'], metrics: [{ op: 'count' }], having: [{ key: 'src_ip', op: 'eq', value: { type: 'ip', value: '1.1.1.1' } }], limit: 5 } } }, state.events, 'req'),
    ).toThrow();
    for (const name of ['q20-slow-scan-having', 'q21-attacks-daily-starts', 'q23-percentile-session-bytes']) {
      const ir = JSON.parse(readFileSync(resolve(SPEC_ROOT, 'ir/examples/stats', `${name}.json`), 'utf8')) as Record<string, unknown>;
      delete ir['$comment'];
      expect(runStats({ ir }, state.eventsFor({ ir }), 'req').response.result.columns.length, name).toBeGreaterThan(0);
    }
  });

  it('min·max는 값이 하나도 없으면 null이다(0이 아니다)', () => {
    const outcome = runStats(
      {
        ir: {
          version: 'v0',
          time_range: lastHour,
          filter: { op: 'eq', field: 'category', value: { type: 'string', value: 'traffic' } },
          aggregation: { kind: 'group_by', fields: ['action'], metrics: [{ op: 'max', field: 'rate', alias: 'peak' }], limit: 5 },
        },
      },
      state.events,
      'req',
    );
    expect(outcome.response.result.rows.every((row) => row[1] === null)).toBe(true);
  });
});
