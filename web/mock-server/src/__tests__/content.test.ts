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

const TIME_RANGE = { from: '2026-11-30T00:00:00Z', to: '2026-12-01T00:00:00Z', field: 'event_time' };

describe('콘텐츠 화면 목록·화면 하나 (content.yaml)', () => {
  const state = new MockState({ processStatusOverrides: {}, refreshStore: false }, NOW_MS);
  const context = state.contentContext();

  it('목록이 명세를 지키고 정렬이 section → order다', () => {
    const list = state.content.list(null, context);
    check('BoardListResponse', list);
    const ids = list.items.map((item) => item.id);
    expect(ids.slice(0, 4)).toEqual(['dashboard.overview', 'monitor.firewall', 'monitor.ips', 'monitor.ddos']);
    expect(state.content.list('monitor', context).items.every((item) => item.menu?.section === 'monitor')).toBe(true);
  });

  it('모든 화면이 명세를 지키고, 펼친 질의는 IR, 그리는 법은 Viz 스키마를 통과한다', () => {
    const vizValid = ajv.getSchema(VIZ);
    expect(vizValid).toBeDefined();
    for (const summary of state.content.list(null, context).items) {
      const board = state.content.get(summary.id, context);
      check('Board', board);
      for (const widget of Object.values(board.widgets)) {
        expect(vizValid?.(widget.viz), `${widget.id} viz: ${JSON.stringify(vizValid?.errors)}`).toBe(true);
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

  it('펼친 질의를 목이 그대로 실행한다(min·max 포함)', () => {
    const board = state.content.get('monitor.ddos', context);
    for (const widget of Object.values(board.widgets)) {
      if (widget.source.kind !== 'stats') continue;
      const outcome = runStats({ ir: { ...widget.source.request, time_range: TIME_RANGE } }, state.eventsFor({ ir: widget.source.request }), 'req');
      expect(outcome.response.result.columns.length).toBeGreaterThan(0);
    }
  });

  it('§4.2 조립 순서: 화면 장비 유형 → 위젯 scope → 위젯 조건(상수 풀림)', () => {
    const board = state.content.get('monitor.firewall', context);
    const widget = board.widgets['fw.top_blocked_sources'];
    expect(widget?.source.kind).toBe('stats');
    const filter = widget?.source.kind === 'stats' ? widget.source.request['filter'] : null;
    expect(filter).toEqual({
      op: 'and',
      nodes: [
        { op: 'in', field: 'device_type', values: [{ type: 'int64', value: 1 }] },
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
    const board = state.content.get('monitor.ddos', context);
    const refresh = Object.fromEntries(board.layout.items.map((item) => [item.widget, item.refresh_s]));
    expect(refresh['ddos.traffic_inout']).toBe(5);
    expect(refresh['ddos.attack_table']).toBe(10);
    expect(state.content.get('analysis.target', context).layout.items.every((item) => item.refresh_s === 0)).toBe(true);
  });

  it('SC-D4: 그 유형의 장비가 모두 삭제되면 화면이 꺼진다(200, enabled false)', () => {
    const local = new MockState({ processStatusOverrides: {}, refreshStore: false }, NOW_MS);
    const ddos = local.registry.list(new URLSearchParams()).devices.filter((device) => device.device_type_code === 4);
    for (const device of ddos) local.registry.remove(device.id, NOW_MS);
    const board = local.content.get('monitor.ddos', local.contentContext());
    check('Board', board);
    expect(board.enabled).toBe(false);
    expect(board.disabled_reason).toBe('no_registered_device');
    expect(local.content.get('dashboard.overview', local.contentContext()).enabled).toBe(true);
  });

  it('못 하는 기능을 쓰는 위젯은 unavailable(이유와 함께)', () => {
    const local = new MockState({ processStatusOverrides: {}, refreshStore: false, contentUnavailable: ['store.category.metrics', 'ir.metric.min'] }, NOW_MS);
    const board = local.content.get('monitor.ddos', local.contentContext());
    expect(board.widgets['ddos.traffic_inout']?.availability.state).toBe('unavailable');
    expect(board.widgets['ddos.traffic_inout']?.availability.reasons[0]?.code).toBe('capability_missing');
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
    const summary = board.widgets['ddos.attack_summary'];
    expect(summary?.source.kind !== 'device_status' && summary?.source.request['source']).toBe('attacks');
    // 인자 없는 화면은 칸을 뺀다.
    expect(state.content.get('monitor.firewall', context).layout.items.every((item) => item.param_fields === undefined)).toBe(true);
  });

  it('S10: routes의 장비 유형 이름 → 코드, derive where 상수 → {column, in}', () => {
    const dashboard = state.content.get('dashboard.overview', context);
    const routes = dashboard.widgets['dashboard.device_type_activity']?.drilldown?.routes;
    expect(routes?.column).toBe('device_type');
    expect(routes?.cases.map((entry) => [entry.in, entry.target])).toContainEqual([[4], { board: 'monitor.ddos' }]);
    const ratio = state.content.get('monitor.firewall', context).widgets['fw.block_ratio']?.viz as { derive: { columns: { numerator: { where: unknown } }[] } };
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
    expect(() =>
      runStats({ ir: { version: 'v0', source: 'attacks', time_range: lastHour, aggregation: { kind: 'time_series', interval: '1m', metrics: [{ op: 'count' }] } } }, state.events, 'req'),
    ).toThrow();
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
