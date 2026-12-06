/**
 * 목 응답이 `spec/openapi/`를 지키는지 검증한다.
 *
 * 이 테스트가 깨지면 둘 중 하나다: 목이 명세를 벗어났거나, 명세가 바뀌었다.
 * 어느 쪽이든 화면을 고치기 전에 여기를 먼저 본다. 네트워크에 의존하지 않는다 (AGENTS.md §6).
 */
import { describe, expect, it } from 'vitest';
import { buildSpecValidators, type SpecFile } from '../spec-schemas.ts';
import { MockState } from '../state.ts';
import { runSearch, runStats } from '../query.ts';
import { IR_EXAMPLES } from '@web/api-client';
import { dictionary } from '../catalog.ts';
import { deviceTypePresence } from '../device-types.ts';

const spec = buildSpecValidators();
const REQUEST_ID = '01JD8X2Q3V4W5Y6Z7A8B9C0D1E';

/** 고정 시각. 예제 질의의 절대 시각과 목 데이터가 같은 구간에 있어야 한다. */
const NOW_MS = Date.parse('2026-12-01T00:00:00Z');

function check(file: SpecFile, schema: string, value: unknown): void {
  const validate = spec.validator(file, schema);
  const valid = validate(value);
  expect(valid, `${file}#${schema}: ${spec.explain(validate)}`).toBe(true);
}

describe('검색 응답 (data-query.yaml SearchResponse)', () => {
  const state = new MockState(undefined, NOW_MS);

  it('DSL 요청의 응답이 명세를 지킨다', () => {
    const outcome = runSearch(
      {
        dsl: 'action = deny AND dst_port = 445',
        time_range: { from: '2026-11-30T00:00:00Z', to: '2026-12-01T00:00:00Z' },
        limit: 50,
      },
      state.events,
      REQUEST_ID,
    );
    check('data-query.yaml', 'SearchResponse', outcome.response);
    expect(outcome.response.rows.length).toBeGreaterThan(0);
    expect(outcome.response.meta.engine).toBe('clickhouse');
    expect(outcome.response.meta.engine_default_used).toBe(true);
  });

  it('lucene은 scanned_rows를 모른다 — null이고 0이 아니다', () => {
    const outcome = runSearch(
      {
        dsl: '',
        time_range: { from: '2026-11-30T00:00:00Z', to: '2026-12-01T00:00:00Z' },
        limit: 10,
        engine: 'lucene',
      },
      state.events,
      REQUEST_ID,
    );
    check('data-query.yaml', 'SearchResponse', outcome.response);
    expect(outcome.response.meta.scanned_rows).toBeNull();
    expect(outcome.response.meta.returned_rows).toBe(10);
  });

  it('커서로 이어 읽고, 조건이 바뀐 커서는 거절한다', () => {
    const request = {
      dsl: '',
      time_range: { from: '2026-11-30T00:00:00Z', to: '2026-12-01T00:00:00Z' },
      limit: 25,
    };
    const first = runSearch(request, state.events, REQUEST_ID);
    const cursor = first.response.page.next_cursor;
    expect(first.response.page.has_more).toBe(true);
    expect(typeof cursor).toBe('string');

    const second = runSearch({ ...request, cursor }, state.events, REQUEST_ID);
    check('data-query.yaml', 'SearchResponse', second.response);
    // 같은 행이 두 번 오면 페이징이 깨진 것이다.
    const firstIds = first.response.rows.map((row) => row.fields['session_id']);
    const secondIds = second.response.rows.map((row) => row.fields['session_id']);
    expect(secondIds.some((id) => firstIds.includes(id))).toBe(false);

    // 커서를 만든 질의와 조건이 다르면 invalid-cursor다 (common.yaml §2).
    expect(() =>
      runSearch({ ...request, dsl: 'action = deny', cursor }, state.events, REQUEST_ID),
    ).toThrowError(/커서/);
  });

  it('시간 범위가 없으면 거절한다', () => {
    expect(() => runSearch({ dsl: '' }, state.events, REQUEST_ID)).toThrowError(/시간 범위/);
  });

  it('from >= to면 거절한다', () => {
    expect(() =>
      runSearch(
        { dsl: '', time_range: { from: '2026-12-01T00:00:00Z', to: '2026-12-01T00:00:00Z' } },
        state.events,
        REQUEST_ID,
      ),
    ).toThrowError(/from이 to보다 늦다/);
  });

  it('투영에서 빠뜨려도 time_range.field는 결과에 들어간다', () => {
    const outcome = runSearch(
      {
        dsl: '',
        time_range: { field: 'event_time', from: '2026-11-30T00:00:00Z', to: '2026-12-01T00:00:00Z' },
        limit: 3,
        fields: ['src_ip'],
      },
      state.events,
      REQUEST_ID,
    );
    check('data-query.yaml', 'SearchResponse', outcome.response);
    for (const row of outcome.response.rows) {
      expect(row.fields['event_time']).toBeDefined();
    }
  });
});

describe('DSL 파싱 오류 (common.yaml ProblemItem.column)', () => {
  const state = new MockState(undefined, NOW_MS);
  const timeRange = { from: '2026-11-30T00:00:00Z', to: '2026-12-01T00:00:00Z' };

  it('AND 뒤에 조건이 없으면 열 번호를 담는다', () => {
    try {
      runSearch({ dsl: 'action = deny AND', time_range: timeRange }, state.events, REQUEST_ID);
      expect.unreachable('거절해야 한다');
    } catch (cause) {
      const problem = (cause as { toBody: (id: string) => unknown }).toBody(REQUEST_ID);
      check('common.yaml', 'Problem', problem);
      const body = problem as { type: string; errors?: { column?: number }[] };
      expect(body.type).toBe('urn:problem:data.query.dsl-parse-error');
      expect(body.errors?.[0]?.column).toBeGreaterThan(0);
    }
  });

  it('모르는 필드는 열 번호와 필드 이름을 함께 담는다', () => {
    try {
      runSearch({ dsl: 'nope = 1', time_range: timeRange }, state.events, REQUEST_ID);
      expect.unreachable('거절해야 한다');
    } catch (cause) {
      const problem = (cause as { toBody: (id: string) => unknown }).toBody(REQUEST_ID);
      check('common.yaml', 'Problem', problem);
      expect((problem as { errors?: { field?: string }[] }).errors?.[0]?.field).toBe('nope');
    }
  });
});

describe('통계 응답 (data-query.yaml StatsResponse)', () => {
  const state = new MockState(undefined, NOW_MS);

  it('Top-N 결과가 명세를 지킨다', () => {
    const outcome = runStats(
      {
        time_range: { from: '2026-11-30T00:00:00Z', to: '2026-12-01T00:00:00Z' },
        aggregation: { kind: 'top_n', field: 'src_ip', limit: 10 },
      },
      state.events,
      REQUEST_ID,
    );
    check('data-query.yaml', 'StatsResponse', outcome.response);
    expect(outcome.response.result.columns.map((c) => c.role)).toEqual(['dimension', 'metric']);
    expect(outcome.response.result.rows.length).toBeLessThanOrEqual(10);
  });

  it('시계열 버킷 이름은 bucket_start고, 빈 버킷은 오지 않는다', () => {
    const outcome = runStats(
      {
        time_range: { from: '2026-11-30T00:00:00Z', to: '2026-12-01T00:00:00Z' },
        aggregation: {
          kind: 'time_series',
          interval: '1h',
          metrics: [{ op: 'count', alias: 'events' }],
        },
      },
      state.events,
      REQUEST_ID,
    );
    check('data-query.yaml', 'StatsResponse', outcome.response);
    expect(outcome.response.result.columns[0]?.name).toBe('bucket_start');
    for (const row of outcome.response.result.rows) {
      expect(Number(row[1])).toBeGreaterThan(0);
    }
  });

  it('ClickHouse는 롤업 사용 여부를 알리고, Lucene은 모른다(null)', () => {
    const request = {
      time_range: { from: '2026-11-30T00:00:00Z', to: '2026-12-01T00:00:00Z' },
      aggregation: { kind: 'time_series', interval: '1h', metrics: [{ op: 'count' }] },
    };
    const clickhouse = runStats({ ...request, engine: 'clickhouse' }, state.events, REQUEST_ID);
    const lucene = runStats({ ...request, engine: 'lucene' }, state.events, REQUEST_ID);
    check('data-query.yaml', 'StatsResponse', clickhouse.response);
    check('data-query.yaml', 'StatsResponse', lucene.response);
    expect(clickhouse.response.meta.from_rollup).toBe(true);
    expect(clickhouse.response.meta.rollup_interval).toBe('1h');
    expect(lucene.response.meta.from_rollup).toBeNull();
  });

  it('지원하지 않는 집계는 조용히 빈 결과를 주지 않고 거절한다', () => {
    expect(() =>
      runStats(
        {
          time_range: { from: '2026-11-30T00:00:00Z', to: '2026-12-01T00:00:00Z' },
          aggregation: { kind: 'percentile', field: 'bytes' },
        },
        state.events,
        REQUEST_ID,
      ),
    ).toThrowError(/목이 지원하지 않는 집계다/);
  });
});

describe('spec/ir 예제 질의가 목에서 실행된다 (Q1~Q12)', () => {
  const state = new MockState(undefined, NOW_MS);

  for (const example of IR_EXAMPLES) {
    const page = example.ir['page'];
    const hasPlaceholderCursor =
      typeof page === 'object' && page !== null && 'cursor' in page;

    if (hasPlaceholderCursor) {
      // 예제의 커서는 "불투명 문자열"을 보여주는 **자리 표시**다(q01-page2의 $comment).
      // 이 목이 발급한 커서가 아니므로 거절되는 것이 맞다 (common.yaml §2).
      // 화면은 예제를 실을 때 커서를 떼고 첫 페이지부터 읽는다 — api-client의 withoutCursor.
      it(`${example.querySetId} ${example.id} — 자리 표시 커서는 거절된다`, () => {
        expect(() => runSearch({ ir: example.ir }, state.events, REQUEST_ID)).toThrowError(
          /커서가 손상되었거나/,
        );
      });
      continue;
    }

    it(`${example.querySetId} ${example.id}`, () => {
      if (example.kind === 'search') {
        const outcome = runSearch({ ir: example.ir }, state.events, REQUEST_ID);
        check('data-query.yaml', 'SearchResponse', outcome.response);
      } else {
        const outcome = runStats({ ir: example.ir }, state.events, REQUEST_ID);
        check('data-query.yaml', 'StatsResponse', outcome.response);
      }
    });
  }
});

describe('파이프라인 스냅샷 (ops-metrics.yaml PipelineSnapshot)', () => {
  it('기본 구성의 스냅샷이 명세를 지킨다', () => {
    const state = new MockState(undefined, NOW_MS);
    check('ops-metrics.yaml', 'PipelineSnapshot', state.tickAndSnapshot(NOW_MS));
  });

  it('안 띄운 엔진은 not_configured고 그 지표는 전부 null이다', () => {
    const state = new MockState(undefined, NOW_MS);
    const snapshot = state.tickAndSnapshot(NOW_MS);
    const lucene = snapshot.processes.find((p) => p.process === 'store-lucene');
    expect(lucene?.status).toBe('not_configured');
    const resources = snapshot.resources?.find((r) => r.process === 'store-lucene');
    expect(resources?.rss_bytes).toBeNull();
    expect(snapshot.query?.by_engine?.find((e) => e.engine === 'lucene')?.available).toBe(false);
  });

  it('수집 상태를 강제하면 그 프로세스의 값이 null이 된다', () => {
    const state = new MockState(
      { processStatusOverrides: { journal: 'unreachable' } },
      NOW_MS,
    );
    const snapshot = state.tickAndSnapshot(NOW_MS);
    check('ops-metrics.yaml', 'PipelineSnapshot', snapshot);
    const journal = snapshot.processes.find((p) => p.process === 'journal');
    expect(journal?.status).toBe('unreachable');
    expect(journal?.collected_at).toBeNull();
    expect(journal?.scrape_error).toContain('journal');
  });

  it('저장 용량을 넘는 부하는 역압과 적체로 드러난다', () => {
    const state = new MockState(undefined, NOW_MS);
    state.applyLoadgenCommand(
      { action: 'start', target_eps: 110_000, modules: [{ module_id: 101, weight: 1 }] },
      NOW_MS,
    );
    let snapshot = state.tickAndSnapshot(NOW_MS);
    for (let i = 1; i <= 5; i += 1) snapshot = state.tickAndSnapshot(NOW_MS + i * 1000);
    check('ops-metrics.yaml', 'PipelineSnapshot', snapshot);

    const store = snapshot.stages?.find((s) => s.stage === 'store_insert');
    expect(store?.backpressure).toBe(true);
    expect(store?.queue_depth).toBeGreaterThan(0);
    const lag = snapshot.consumers?.find((c) => c.consumer === 'store');
    expect(lag?.lag_records).toBeGreaterThan(0);
  });
});

describe('리스너와 부하 생성 (ops-metrics.yaml)', () => {
  it('목록·추가·중지가 명세를 지킨다', () => {
    const state = new MockState(undefined, NOW_MS);
    for (const listener of state.listListeners(NOW_MS)) {
      check('ops-metrics.yaml', 'Listener', listener);
    }
    const created = state.createListener({ protocol: 'tcp', port: 1514 }, NOW_MS);
    check('ops-metrics.yaml', 'Listener', created);
    expect(created.status).toBe('listening');

    // 같은 protocol·port는 409다.
    expect(() => state.createListener({ protocol: 'tcp', port: 1514 }, NOW_MS)).toThrowError(
      /이미 리스너가 있다/,
    );

    // 중지는 멱등이다.
    state.deleteListener(created.id);
    state.deleteListener(created.id);
    expect(state.listListeners(NOW_MS).some((l) => l.id === created.id)).toBe(false);
  });

  it('UDP가 아닌 리스너의 udp_dropped_total은 null이다 (해당 없음)', () => {
    const state = new MockState(undefined, NOW_MS);
    const listeners = state.listListeners(NOW_MS);
    const tcp = listeners.find((l) => l.protocol === 'tcp');
    const udp = listeners.find((l) => l.protocol === 'udp');
    expect(tcp?.counters?.udp_dropped_total).toBeNull();
    expect(udp?.counters?.connections).toBeNull();
  });

  it('부하 생성 상태 전이가 명세를 지킨다', () => {
    const state = new MockState(undefined, NOW_MS);
    check('ops-metrics.yaml', 'LoadgenState', state.loadgenState(NOW_MS));

    const started = state.applyLoadgenCommand(
      { action: 'start', target_eps: 20_000, modules: [{ module_id: 101, weight: 3 }] },
      NOW_MS,
    );
    check('ops-metrics.yaml', 'LoadgenState', started);
    expect(started.state).toBe('running');
    expect(started.actual_eps).toBeGreaterThan(0);

    const updated = state.applyLoadgenCommand({ action: 'update', target_eps: 5_000 }, NOW_MS);
    check('ops-metrics.yaml', 'LoadgenState', updated);
    expect(updated.target_eps).toBe(5_000);

    const stopped = state.applyLoadgenCommand({ action: 'stop' }, NOW_MS);
    check('ops-metrics.yaml', 'LoadgenState', stopped);
    expect(stopped.state).toBe('stopped');
    // stop은 멱등이다.
    expect(state.applyLoadgenCommand({ action: 'stop' }, NOW_MS).state).toBe('stopped');
  });

  it('멈춘 생성기에 update를 보내면 거절한다', () => {
    const state = new MockState(undefined, NOW_MS);
    expect(() => state.applyLoadgenCommand({ action: 'update', target_eps: 10 }, NOW_MS)).toThrowError(
      /돌고 있는 생성기에만/,
    );
  });
});

describe('운영 스냅샷이 스키마 사전·S4 형식을 따른다 (J3)', () => {
  it('장비 종류·모듈 분포의 코드와 이름이 스키마 사전(dictionaries.json)과 같다', () => {
    const snapshot = new MockState(undefined, NOW_MS).tickAndSnapshot(NOW_MS);
    const deviceTypes = new Map(
      (dictionary('device_type')?.entries ?? []).map((e) => [Number(e.code), e.display_name ?? e.label]),
    );
    const modules = new Map(
      (dictionary('module_id')?.entries ?? []).map((e) => [Number(e.code), e.display_name ?? e.label]),
    );
    const byDeviceType = snapshot.ingest?.by_device_type ?? [];
    const byModule = snapshot.ingest?.by_module ?? [];
    expect(byDeviceType.length).toBeGreaterThan(0);
    expect(byModule.length).toBeGreaterThan(0);
    for (const entry of byDeviceType) expect(entry.label).toBe(deviceTypes.get(entry.device_type));
    for (const entry of byModule) expect(entry.label).toBe(modules.get(entry.module_id));
  });

  it('query에 stream_aborted_total이 있고, 안 띄운 엔진은 null이다', () => {
    const snapshot = new MockState(undefined, NOW_MS).tickAndSnapshot(NOW_MS);
    expect(snapshot.query?.stream_aborted_total).toBe(0);
    const engines = new Map((snapshot.query?.by_engine ?? []).map((e) => [e.engine, e]));
    expect(engines.get('clickhouse')?.stream_aborted_total).toBe(0);
    expect(engines.get('lucene')?.stream_aborted_total).toBeNull();
  });

  it('ingest가 하나면 instance를 생략하고, 리스너 행에 process를 채운다', () => {
    const state = new MockState(undefined, NOW_MS);
    const snapshot = state.tickAndSnapshot(NOW_MS);
    expect(snapshot.processes.every((p) => p.instance === undefined)).toBe(true);
    for (const row of snapshot.ingest?.listeners ?? []) {
      expect(row.process).toBe('ingest');
      expect(row.instance).toBeUndefined();
    }
    for (const listener of state.listListeners(NOW_MS)) expect(listener.process).toBe('ingest');
  });

  it('ingest가 둘이면 행을 instance마다 따로 내고 합산하지 않는다 (S4 규칙 1·4)', () => {
    const state = new MockState({ processStatusOverrides: { 'ingest/java': 'unreachable' }, ingestInstances: ['go', 'java'] }, NOW_MS);
    const snapshot = state.tickAndSnapshot(NOW_MS);
    check('ops-metrics.yaml', 'PipelineSnapshot', snapshot);
    const ingest = snapshot.processes.filter((p) => p.process === 'ingest');
    expect(ingest.map((p) => [p.instance, p.status])).toEqual([
      ['go', 'ok'],
      ['java', 'unreachable'],
    ]);
    const recv = (snapshot.stages ?? []).filter((s) => s.stage === 'recv');
    expect(recv.map((s) => s.instance)).toEqual(['go', 'java']);
    const resources = (snapshot.resources ?? []).filter((r) => r.process === 'ingest');
    expect(resources.map((r) => r.instance)).toEqual(['go', 'java']);
    // 하나뿐인 역할은 instance가 없다.
    expect(snapshot.processes.find((p) => p.process === 'server')?.instance).toBeUndefined();
    const owners = new Set((snapshot.ingest?.listeners ?? []).map((l) => l.instance));
    expect(owners).toEqual(new Set(['go', 'java']));
  });

  it('ingest가 둘이면 리스너 추가에 instance가 필요하고, 모르는 이름은 400이다', () => {
    const state = new MockState({ processStatusOverrides: {}, ingestInstances: ['go', 'java'] }, NOW_MS);
    expect(() => state.createListener({ protocol: 'tcp', port: 1514 }, NOW_MS)).toThrowError(/instance/);
    expect(() => state.createListener({ protocol: 'tcp', port: 1514 }, NOW_MS, 'rust')).toThrowError(
      /수집하지 않는 instance/,
    );
    const created = state.createListener({ protocol: 'tcp', port: 1514 }, NOW_MS, 'java');
    check('ops-metrics.yaml', 'Listener', created);
    expect(created.instance).toBe('java');

    // 다른 instance로는 지워지지 않는다. 같은 id가 다른 ingest에 있을 수 있으므로 섞지 않는다.
    state.deleteListener(created.id, 'go');
    expect(state.listListeners(NOW_MS).some((l) => l.id === created.id)).toBe(true);
    state.deleteListener(created.id, 'java');
    expect(state.listListeners(NOW_MS).some((l) => l.id === created.id)).toBe(false);
  });
});

describe('기간 안에 로그가 있는 장비 유형 (data-query.yaml listLogDeviceTypes, J9)', () => {
  const state = new MockState(undefined, NOW_MS);
  const params = (from: string, to: string) => new URLSearchParams({ from, to });

  it('응답이 DeviceTypePresenceResponse 원본 스키마를 따르고, 범위를 UTC 날짜로 넓힌다', () => {
    const response = deviceTypePresence(state.events, params('2026-11-30T10:00:00Z', '2026-11-30T23:30:00Z'));
    check('data-query.yaml', 'DeviceTypePresenceResponse', response);
    expect(response.covered).toEqual({ from: '2026-11-30T00:00:00.000Z', to: '2026-12-01T00:00:00.000Z' });
    expect(response.registry).toBe('none');
    expect(response.items.length).toBeGreaterThan(0);
    for (const item of response.items) {
      expect(item.event_count).toBeGreaterThanOrEqual(1);
      expect(item.registered).toBeNull();
    }
  });

  it('건수가 0인 유형은 담지 않고, 사전 순서를 따른다', () => {
    const response = deviceTypePresence(state.events, params('2026-11-30T00:00:00Z', '2026-12-01T00:00:00Z'));
    const order = (dictionary('device_type')?.entries ?? []).map((entry) => Number(entry.code));
    const codes = response.items.map((item) => item.device_type);
    expect(codes).toEqual([...codes].sort((a, b) => order.indexOf(a) - order.indexOf(b)));
    // 아주 먼 과거에는 로그가 없다.
    expect(deviceTypePresence(state.events, params('2020-01-01T00:00:00Z', '2020-01-02T00:00:00Z')).items).toEqual([]);
  });

  it('범위가 없거나 뒤집혔거나 366일을 넘으면 거절한다', () => {
    expect(() => deviceTypePresence(state.events, new URLSearchParams({ from: '2026-11-30T00:00:00Z' }))).toThrowError();
    expect(() => deviceTypePresence(state.events, params('2026-12-01T00:00:00Z', '2026-11-30T00:00:00Z'))).toThrowError();
    expect(() => deviceTypePresence(state.events, params('2024-01-01T00:00:00Z', '2026-01-01T00:00:00Z'))).toThrowError(/366/);
  });
});
