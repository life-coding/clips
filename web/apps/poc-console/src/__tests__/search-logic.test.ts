/**
 * 검색 화면의 순수 로직 — 조건 → DSL, URL 상태, 히스토그램 채우기, 범위·필드 묶기.
 * 화면 테스트(search.test.tsx)보다 경계 사례를 촘촘히 본다.
 */
import { describe, expect, it } from 'vitest';
import type { Dictionary, FieldDescriptor, StatsResult } from '@web/api-client';
import { hashPath } from '@web/shell';
import {
  chipToDsl,
  combineDsl,
  quoteDslValue,
  scopeToDsl,
  type ConditionChip,
} from '../search/query.ts';
import { defaultState, hashQuery, parseState, serializeState } from '../search/state.ts';
import { OTHER_KEY, buildHistogram, chooseInterval, rangeOfBuckets } from '../search/histogram.ts';
import {
  buildScopeCounts,
  buildScopeTree,
  groupFields,
  presentFields,
  sampleTopValues,
  labelOf,
  scopeCount,
  scopeParams,
  singleCategory,
} from '../search/catalog.ts';

const chip = (change: Partial<ConditionChip>): ConditionChip => ({
  id: 'c1',
  field: 'action',
  value: 'deny',
  exclude: false,
  enabled: true,
  ...change,
});

describe('조건 → DSL (docs/ui/search.md §3.5)', () => {
  it('값은 언제나 따옴표로 감싸고 \\·"·줄바꿈을 이스케이프한다', () => {
    expect(quoteDslValue('a"b\\c')).toBe('"a\\"b\\\\c"');
    expect(quoteDslValue('x\ny')).toBe('"x\\\ny"');
    expect(quoteDslValue(445)).toBe('"445"');
    // 키워드·와일드카드도 따옴표 안에서는 글자다 — 로그 값이 조건 구조를 바꿀 수 없다.
    expect(quoteDslValue('a OR b*')).toBe('"a OR b*"');
  });

  it('포함·제외·값 없음 칩', () => {
    expect(chipToDsl(chip({}))).toBe('action = "deny"');
    expect(chipToDsl(chip({ exclude: true }))).toBe('NOT action = "deny"');
    expect(chipToDsl(chip({ value: null }))).toBe('NOT _exists_ : action');
    expect(chipToDsl(chip({ value: null, exclude: true }))).toBe('_exists_ : action');
  });

  it('필드 이름 규칙을 어긴 칩은 보내지 않는다', () => {
    expect(chipToDsl(chip({ field: 'a) OR (b' }))).toBeNull();
  });

  it('사용자 DSL은 괄호로 감싸 맨 앞에 두고, 꺼진 칩은 빼고 AND로 잇는다', () => {
    const dsl = combineDsl(
      'action = deny OR action = drop',
      { deviceTypes: [1, 4], categories: ['threat'], modules: [] },
      [chip({ field: 'severity', value: 4 }), chip({ id: 'c2', field: 'src_ip', value: '203.0.113.9', enabled: false })],
    );
    expect(dsl).toBe(
      '(action = deny OR action = drop) AND device_type IN ("1", "4") AND category = "threat" AND severity = "4"',
    );
  });

  it('아무 조건도 없으면 빈 문자열(조건 없음)이다', () => {
    expect(combineDsl('   ', { deviceTypes: [], categories: [], modules: [] }, [])).toBe('');
    expect(scopeToDsl({ deviceTypes: [], categories: [], modules: [2201] })).toEqual(['module_id = "2201"']);
  });
});

describe('URL 상태 (J2 상태 보존)', () => {
  const range = { from: '2026-12-01T00:00:00.000Z', to: '2026-12-01T01:00:00.000Z', field: 'event_time' as const };

  it('직렬화한 상태를 그대로 읽는다', () => {
    const state = {
      ...defaultState(range),
      scope: { deviceTypes: [1], categories: ['threat'], modules: [2201] },
      chips: [chip({ value: null, exclude: true, enabled: false })],
      dsl: 'dst_port = 445',
      columns: ['event_time', 'severity'],
      split: { kind: 'field' as const, field: 'action' },
      engine: 'lucene' as const,
    };
    const parsed = parseState(serializeState(state));
    expect(parsed).not.toBeNull();
    expect({ ...parsed, chips: parsed?.chips.map(({ id: _id, ...rest }) => rest) }).toEqual({
      ...state,
      chips: [{ field: 'action', value: null, exclude: true, enabled: false }],
    });
  });

  it('깨진·적대적 링크는 항목 단위로 버린다', () => {
    const payload = {
      v: 1,
      t: range,
      sc: { d: [1, -3, 'x', 1.5], c: ['threat', 'DROP TABLE'], m: 'nope' },
      ch: [
        { f: 'action', v: 'deny' },
        { f: 'a b', v: 'x' },
        { f: 'user', v: { nested: true } },
      ],
      q: 'x'.repeat(9000),
      cols: ['event_time', '<script>'],
      sp: 123,
      e: 'mysql',
      ex: '../../etc',
    };
    const parsed = parseState(new URLSearchParams({ s: JSON.stringify(payload) }).toString());
    expect(parsed?.scope).toEqual({ deviceTypes: [1], categories: ['threat'], modules: [] });
    expect(parsed?.chips.map((c) => c.field)).toEqual(['action']);
    expect(parsed?.dsl.length).toBe(8192);
    expect(parsed?.columns).toEqual(['event_time']);
    expect(parsed?.split).toEqual({ kind: 'preset' });
    expect(parsed?.engine).toBe('clickhouse');
    expect(parsed?.exampleId).toBeNull();
  });

  it('기간이 없거나 거꾸로면 상태 전체를 쓰지 않는다', () => {
    const reversed = { v: 1, t: { from: range.to, to: range.from } };
    expect(parseState(new URLSearchParams({ s: JSON.stringify(reversed) }).toString())).toBeNull();
    expect(parseState('s=%7Bnot-json')).toBeNull();
    expect(parseState('')).toBeNull();
  });

  it('해시에서 ? 뒤만 꺼낸다', () => {
    expect(hashQuery('#/search?s=abc')).toBe('s=abc');
    expect(hashQuery('#/search')).toBe('');
  });
});

describe('히스토그램 (§3.6)', () => {
  const range = { from: '2026-12-01T00:00:00Z', to: '2026-12-01T00:10:00Z', field: 'event_time' as const };

  it('간격은 엔진이 반드시 지원하는 값에서 고른다', () => {
    expect(chooseInterval(range).interval).toBe('1m');
    expect(chooseInterval({ ...range, to: '2026-12-01T06:00:00Z' }).interval).toBe('5m');
    expect(chooseInterval({ ...range, to: '2026-12-05T00:00:00Z' }).interval).toBe('1h');
    expect(chooseInterval({ ...range, to: '2026-12-31T00:00:00Z' }).interval).toBe('1d');
  });

  it('빈 버킷은 0으로 채우고, 모르는 건수는 null로 남긴다', () => {
    const result: StatsResult = {
      columns: [
        { name: 'bucket_start', role: 'bucket' },
        { name: 'count', role: 'metric' },
      ],
      rows: [
        ['2026-12-01T00:02:00Z', 5],
        ['2026-12-01T00:07:00Z', null],
      ],
    };
    const histogram = buildHistogram(result, range, 60_000, null, 4);
    expect(histogram.buckets).toHaveLength(10);
    expect(histogram.buckets.map((b) => b.total)).toEqual([0, 0, 5, 0, 0, 0, 0, null, 0, 0]);
  });

  it('계열은 건수 순으로 상위만 그리고 나머지는 기타로 묶는다', () => {
    const rows = [
      ['2026-12-01T00:00:00Z', 1, 10],
      ['2026-12-01T00:00:00Z', 2, 8],
      ['2026-12-01T00:00:00Z', 3, 6],
      ['2026-12-01T00:00:00Z', 4, 4],
      ['2026-12-01T00:01:00Z', 5, 2],
    ];
    const histogram = buildHistogram(
      {
        columns: [
          { name: 'bucket_start', role: 'bucket' },
          { name: 'severity', role: 'dimension' },
          { name: 'count', role: 'metric' },
        ],
        rows,
      },
      range,
      60_000,
      'severity',
      4,
    );
    expect(histogram.series.map((s) => s.value)).toEqual([1, 2, 3]);
    expect(histogram.hasOther).toBe(true);
    expect(histogram.buckets[0]?.parts.get(OTHER_KEY)).toBe(4);
    expect(histogram.buckets[1]?.parts.get(OTHER_KEY)).toBe(2);
    expect(histogram.buckets[0]?.total).toBe(28);
  });

  it('막대 구간 → 기간. 원래 기간 밖으로 나가지 않는다', () => {
    const offset = { ...range, from: '2026-12-01T00:00:30Z' };
    const histogram = buildHistogram({ columns: [{ name: 'bucket_start', role: 'bucket' }, { name: 'count', role: 'metric' }], rows: [] }, offset, 60_000, null, 4);
    expect(rangeOfBuckets(histogram, offset, 2, 0)).toEqual({
      from: '2026-12-01T00:00:30.000Z',
      to: '2026-12-01T00:03:00.000Z',
      field: 'event_time',
    });
  });
});

describe('사전·범위·필드 묶기 (§3.2·§3.3)', () => {
  const modules: Dictionary = {
    name: 'module_id',
    version: 1,
    key_type: 'int64',
    entries: [
      { code: 2201, label: 'security_ips', display_name: 'IPS 로그', category: 'threat', device_types: [1] },
      { code: 2101, label: 'traffic_allow', display_name: '허용 로그', category: 'traffic', device_types: [1] },
      { code: 3170, label: 'Attack_Start', display_name: '공격 시작', category: 'ddos', device_types: [4] },
      { code: 1001, label: '1001', display_name: '탐지 로그', category: null, device_types: [8] },
    ],
  };

  it('사전에 없는 코드는 라벨을 지어내지 않는다', () => {
    expect(labelOf(modules, 2201)).toBe('IPS 로그');
    expect(labelOf(modules, '2201')).toBe('IPS 로그');
    expect(labelOf(modules, 9999)).toBeNull();
  });

  it('트리는 장비 유형으로 거르고, 카테고리 없는 모듈을 맨 뒤에 둔다', () => {
    expect(buildScopeTree(modules, [], '').map((n) => n.category)).toEqual(['ddos', 'threat', 'traffic', null]);
    expect(buildScopeTree(modules, [4], '').map((n) => n.category)).toEqual(['ddos']);
    expect(buildScopeTree(modules, [], 'ips').flatMap((n) => n.modules.map((m) => m.code))).toEqual([2201]);
  });

  it('범위 건수는 장비 유형 선택을 반영한다', () => {
    const counts = buildScopeCounts(
      ['device_type', 'category', 'module_id', 'count'],
      [
        [1, 'threat', 2201, 7],
        [2, 'threat', 2201, 3],
        [null, null, null, 9],
      ],
    );
    expect(counts.byDeviceType.get(1)).toBe(7);
    expect(scopeCount(counts, 'module', [], 2201)).toBe(10);
    expect(scopeCount(counts, 'module', [2], 2201)).toBe(3);
    expect(scopeCount(counts, 'category', [9], 'threat')).toBe(0);
  });

  it('카테고리 하나·모듈 하나 판단과 프리셋 범위 파라미터', () => {
    expect(singleCategory({ deviceTypes: [], categories: [], modules: [2201] }, modules)).toBe('threat');
    expect(singleCategory({ deviceTypes: [], categories: ['traffic'], modules: [2201] }, modules)).toBeNull();
    // 한 축에서 여러 값을 골랐으면 그 축을 생략한다 (getSearchPreset).
    // 모듈 하나면 카테고리를 보내지 않는다 — 서버가 채우고, 필드 목록은 축 교집합이라 장비 고유 필드가 빠진다(H2).
    expect(scopeParams({ deviceTypes: [1, 4], categories: [], modules: [2201] }, modules)).toEqual({
      module_id: 2201,
    });
    expect(scopeParams({ deviceTypes: [1], categories: [], modules: [2201, 2101] }, modules)).toEqual({
      device_type: 1,
    });
    expect(scopeParams({ deviceTypes: [], categories: ['threat'], modules: [] }, modules)).toEqual({
      category: 'threat',
    });
  });

  it('필드 묶음: 카테고리·장비 고유 필드는 범위가 좁혀졌을 때만, 계층 순서로 늘어놓는다', () => {
    const fields: FieldDescriptor[] = [
      { name: 'ips_rule_no', type: 'int64', tier: 'device' },
      { name: 'signature', type: 'string', tier: 'category', category: 'threat', aliases: ['attack_name'] },
      { name: 'event_time', type: 'timestamp', tier: 'common' },
      { name: 'recv_time', type: 'timestamp', tier: 'common' },
    ];
    const base = { scoped: fields, all: fields, preset: null, present: null } as const;
    const wide = groupFields({ ...base, columns: ['signature'], category: null, module: null, search: '' });
    expect(wide.available.map((f) => f.name)).toEqual(['event_time']);
    expect(wide.empty).toBeNull();
    expect(wide.meta.map((f) => f.name)).toEqual(['recv_time']);
    expect(wide.selected.map((f) => f.name)).toEqual(['signature']);

    const narrow = groupFields({ ...base, columns: [], category: 'threat', module: 2201, search: '' });
    expect(narrow.available.map((f) => f.name)).toEqual(['event_time', 'signature', 'ips_rule_no']);
    const searched = groupFields({ ...base, columns: [], category: 'threat', module: 2201, search: 'attack' });
    expect(searched.available.map((f) => f.name)).toEqual(['signature']);
  });

  it('필드 묶음: 받은 페이지에 값이 없는 필드는 빈 필드로 간다', () => {
    const fields: FieldDescriptor[] = [
      { name: 'event_time', type: 'timestamp', tier: 'common' },
      { name: 'src_ip', type: 'ip', tier: 'common' },
      { name: 'url', type: 'string', tier: 'common' },
    ];
    const present = presentFields([
      { fields: { event_time: '2026-12-05T00:00:00Z', src_ip: '192.0.2.1', url: null } },
      { fields: { event_time: '2026-12-05T00:00:01Z' } },
    ]);
    const groups = groupFields({ scoped: fields, all: fields, columns: [], preset: null, category: null, module: null, search: '', present });
    expect(groups.available.map((f) => f.name)).toEqual(['event_time', 'src_ip']);
    expect(groups.empty?.map((f) => f.name)).toEqual(['url']);
  });

  it('받은 행으로 상위 값을 센다 (서버 집계를 못 쓰는 필드)', () => {
    const rows = [{ fields: { a: 1 } }, { fields: { a: 2 } }, { fields: { a: 1 } }, { fields: {} }];
    expect(sampleTopValues(rows, 'a', 2)).toEqual([
      { value: 1, count: 2 },
      { value: 2, count: 1 },
    ]);
  });
});

describe('해시 경로 (shell)', () => {
  it('검색 상태(? 뒤)는 경로 판별에 섞지 않는다', () => {
    expect(hashPath('#/search?s=%7B%7D')).toBe('/search');
    expect(hashPath('#/monitor')).toBe('/monitor');
  });
});
