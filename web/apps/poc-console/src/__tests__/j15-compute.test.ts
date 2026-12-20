/**
 * J15 화면 계산(spec/content/README.md §4.21~§4.26): 기준선(가운데값·MAD·주 수·쌓는 중·좋고 나쁨), 위험 점수, 단계 잇기, 전·중·후,
 * 요일 × 시간, 행 추이·순위 변화, 보조 질의 순서·then 값. 네트워크에 붙지 않는다.
 */
import { describe, expect, it } from 'vitest';
import type { ChainViz, HeatmapWeekViz, PhaseCompareViz } from '@web/api-client';
import {
  badDeviation,
  bandOf,
  baselineRange,
  collectingDays,
  dataStartOf,
  deviationOf,
  deviationText,
  floorHour,
  hourlyValues,
  median,
  polarityOf,
  seriesBand,
  tileBand,
  usableWeeks,
  weeksBefore,
} from '../content/compute/baseline.ts';
import { evaluateChain, verdictText } from '../content/compute/chain.ts';
import { anchorRange, anchorWindow, phaseRatio, phaseRow } from '../content/compute/phase.ts';
import { computeScores, factorPoints, reasonText, type ExpandedScore } from '../content/compute/score.ts';
import { foldWeek, rankChangeText, rankChanges, rowTrends } from '../content/compute/week.ts';
import { querySteps, querySpecs, thenValues } from '../content/execute.ts';
import { deltaBadge, reduceTile } from '../content/S11Views.tsx';

const H = 3_600_000;
const D = 86_400_000;

describe('기준선 (§4.22)', () => {
  it('7일 앞은 달력 기준(같은 벽시계 시각), 기간은 [⌊from⌋ₕ − W주, ⌈to⌉ₕ − 7일)', () => {
    const at = new Date(2026, 11, 10, 9, 30).getTime();
    const before = new Date(weeksBefore(at, 1));
    expect([before.getDate(), before.getHours(), before.getMinutes()]).toEqual([3, 9, 30]);
    const range = baselineRange(at, at + H, 4);
    expect(range.fromMs).toBe(weeksBefore(floorHour(at), 4));
    expect(range.toMs).toBe(weeksBefore(floorHour(at + H) + H, 1));
  });

  it('가운데값·MAD 띠: h = max(k × 1.4826 × MAD, abs, c × rel), 아래는 0에서 자른다', () => {
    expect(median([3, 1, 2])).toBe(2);
    expect(median([4, 1, 2, 3])).toBe(2.5);
    const band = bandOf([10, 12, 14, 100], { k: 3 });
    // c = 13, |x − c| = 3,1,1,87 → MAD = 2 → h = 3 × 1.4826 × 2 ≈ 8.9
    expect(band?.center).toBe(13);
    expect(band?.high).toBeCloseTo(13 + 3 * 1.4826 * 2, 5);
    expect(bandOf([0, 0, 0], {})).toEqual({ center: 0, low: 0, high: 1 });
    expect(bandOf([], {})).toBeNull();
  });

  it('시계열·타일 표본: 지난 W주의 같은 시 칸(빈 칸 0), 5분 버킷은 시 칸 ÷ 12', () => {
    const t = floorHour(new Date(2026, 11, 10, 9).getTime());
    const hourly = new Map([1, 2, 3, 4].map((week) => [floorHour(weeksBefore(t, week)), week * 12]));
    const bands = seriesBand([t], 5 * 60_000, hourly, 4, { k: 0, min_width: { abs: 0, rel: 0 } });
    // 표본 = 1,2,3,4 (12 ÷ 12 …) → 가운데 2.5
    expect(bands[0]?.center).toBe(2.5);
    const tile = tileBand(t, t + H, hourly, 2, { k: 0, min_width: { abs: 0, rel: 0 } });
    expect(tile?.center).toBe(18);
    expect(seriesBand([t], H, hourly, 0, {})).toEqual([null]);
  });

  it('데이터 시작·쓸 주 수·쌓는 중(N일)', () => {
    const rows = [
      { bucket_start: '2026-11-20T00:00:00Z', count: 0 },
      { bucket_start: '2026-11-21T00:00:00Z', count: 5 },
      { bucket_start: '2026-11-22T00:00:00Z', count: 9 },
    ];
    const start = dataStartOf(rows);
    expect(start).toBe(Date.parse('2026-11-21T00:00:00Z'));
    expect(usableWeeks(start, Date.parse('2026-12-10T00:00:00Z'), 4)).toBe(2);
    expect(usableWeeks(start, Date.parse('2026-11-25T00:00:00Z'), 4)).toBe(0);
    expect(collectingDays(start, Date.parse('2026-11-26T12:00:00Z'))).toBe(5);
    expect(usableWeeks(null, 0, 4)).toBe(0);
  });

  it('벗어남·정도·좋고 나쁨: up_bad는 위만, up_good은 아래만, neutral은 양쪽이 "!"', () => {
    const band = { center: 100, low: 80, high: 120 };
    expect(deviationOf(130, band)).toBe('above');
    expect(deviationOf(70, band)).toBe('below');
    expect(deviationOf(100, band)).toBeNull();
    expect(deviationText(210, band, String)).toBe('평소의 ×2.1');
    expect(deviationText(37.5, { center: 0.5, low: 0, high: 1.5 }, String)).toBe('평소보다 +37');
    expect(badDeviation('up_bad', 'above')).toBe(true);
    expect(badDeviation('up_bad', 'below')).toBe(false);
    expect(badDeviation('up_good', 'below')).toBe(true);
    expect(badDeviation(undefined, 'below')).toBe(true);
    expect(polarityOf('up_good', 'up')).toBe('good');
  });

  it('변화 배지: 늘면 나쁨(up_bad) = bad, 비교 값 0은 "비교 불가"', () => {
    expect(deltaBadge(150, 100, 'count', 'up_bad', '지난주 같은 시각 대비')).toMatchObject({ tone: 'bad', text: '지난주 같은 시각 대비 ▲ +150 (+50.0%)'.replace('+150', '+50') });
    expect(deltaBadge(50, 100, 'count', 'up_good', '이전 기간 대비')?.tone).toBe('bad');
    expect(deltaBadge(5, 0, 'count', 'up_bad', 'x')?.text).toBe('x: 비교 불가');
  });

  it('시계열 원천 타일 reduce: sum·max·last, 시 칸 묶기는 where에 맞는 행만', () => {
    const rows = [
      { bucket_start: '2026-12-10T00:00:00Z', count: 2, action: 'deny' },
      { bucket_start: '2026-12-10T00:05:00Z', count: 5, action: 'deny' },
      { bucket_start: '2026-12-10T00:10:00Z', count: 1, action: 'allow' },
    ];
    expect(reduceTile(rows, 'count', 'sum')).toBe(8);
    expect(reduceTile(rows, 'count', 'max')).toBe(5);
    expect(reduceTile(rows, 'count', 'last')).toBe(1);
    expect([...hourlyValues(rows, 'count', [{ column: 'action', equals: 'deny' }]).values()]).toEqual([7]);
  });
});

const SCORE: ExpandedScore = {
  model: 'source_risk',
  key: 'src_ip',
  name: 'risk_score',
  reasons: 'risk_reasons',
  top: 10,
  max: 100,
  columns: [
    { name: 'kinds', column: 'distinct_device_type' },
    { name: 'high', input: 'high', column: 'count' },
    { name: 'high_detect', input: 'high', column: 'count', where: [{ column: 'action', equals: 'detect' }] },
    { name: 'allowed', input: 'allowed', column: 'count' },
  ],
  factors: [
    { factor: 'high_severity', column: 'high', label: '고위험 탐지', per: 10, max_points: 30 },
    { factor: 'not_blocked', ratio: ['high_detect', 'high'], label: '막지 못함', tiers: [{ gte: 0.5, points: 15 }] },
    { factor: 'multi_device', column: 'kinds', label: '여러 장비', tiers: [{ gte: 2, points: 15 }, { gte: 3, points: 25 }] },
    { factor: 'allowed_after', column: 'allowed', label: '허용 연결 있음', tiers: [{ gte: 1, points: 25 }] },
  ],
};

describe('위험 점수 (§4.23)', () => {
  it('항목 점수: tiers 가장 높은 구간, per는 상한·min 아래 0, null은 0', () => {
    expect(factorPoints({ factor: 'a', tiers: [{ gte: 2, points: 15 }, { gte: 3, points: 25 }] }, 3)).toBe(25);
    expect(factorPoints({ factor: 'a', per: 10, max_points: 30 }, 5)).toBe(30);
    expect(factorPoints({ factor: 'a', per: 10, max_points: 30 }, 0.5)).toBe(0);
    expect(factorPoints({ factor: 'a', per: 10 }, null)).toBe(0);
  });

  it('원천 키마다 이은 칸 → 점수 큰 순, 이유는 점수 큰 순(같으면 항목 순), 보조 질의에만 있는 키는 버린다, 0점은 뺀다', () => {
    const main = [
      { src_ip: '10.0.0.1', count: 9, distinct_device_type: 3 },
      { src_ip: '10.0.0.2', count: 5, distinct_device_type: 1 },
      { src_ip: '10.0.0.3', count: 1, distinct_device_type: 1 },
    ];
    const inputs = new Map([
      [
        'high',
        [
          { src_ip: '10.0.0.1', action: 'detect', count: 2 },
          { src_ip: '10.0.0.1', action: 'deny', count: 1 },
          { src_ip: '10.0.0.2', action: 'detect', count: 1 },
          { src_ip: '10.9.9.9', action: 'detect', count: 99 },
        ],
      ],
      ['allowed', [{ src_ip: '10.0.0.2', count: 4 }]],
    ]);
    const rows = computeScores(SCORE, main, inputs);
    expect(rows.map((row) => [row['src_ip'], row['risk_score']])).toEqual([
      ['10.0.0.1', 70],
      ['10.0.0.2', 50],
    ]);
    const reasons = rows[0]?.['risk_reasons'] as { factor: string; points: number }[];
    expect(reasons.map((reason) => [reason.factor, reason.points])).toEqual([
      ['high_severity', 30],
      ['multi_device', 25],
      ['not_blocked', 15],
    ]);
    expect(reasonText({ factor: 'x', label: '막지 못함', value: 0.667, points: 15 })).toBe('막지 못함 67% +15');
  });

  it('S14: 점수 칸 key(입력의 키 칸 — entity_ip를 src_ip에 잇는다)·where within_range = 화면 기간, 기간이 없으면 거짓', () => {
    const score: ExpandedScore = {
      ...SCORE,
      columns: [{ name: 'seen_new', input: 'seen', key: 'entity_ip', column: 'count', where: [{ column: 'first_seen', within_range: true }] }],
      factors: [{ factor: 'first_seen', column: 'seen_new', label: '처음 봄', tiers: [{ gte: 1, points: 10 }] }],
    };
    const main = [{ src_ip: '10.0.0.1' }, { src_ip: '10.0.0.2' }, { src_ip: '10.0.0.3' }];
    const inputs = new Map([
      [
        'seen',
        [
          { entity_ip: '10.0.0.1', first_seen: '2026-12-10T05:00:00Z', count: 2 },
          { entity_ip: '10.0.0.2', first_seen: '2026-11-01T00:00:00Z', count: 1 },
          // 키 칸이 src_ip가 아니다 — 옛 규칙(score.key)으로 읽으면 잇지 못한다.
          { src_ip: '10.0.0.3', first_seen: '2026-12-10T05:00:00Z', count: 1 },
        ],
      ],
    ]);
    const range = { fromMs: Date.parse('2026-12-10T00:00:00Z'), toMs: Date.parse('2026-12-11T00:00:00Z') };
    const rows = computeScores(score, main, inputs, range);
    expect(rows.map((row) => [row['src_ip'], row['risk_score'], row['seen_new']])).toEqual([['10.0.0.1', 10, 2]]);
    expect((rows[0]?.['risk_reasons'] as { label: string }[])[0]?.label).toBe('처음 봄');
    // 화면 기간 끝은 빠진다([from, to)).
    expect(computeScores(score, main, inputs, { fromMs: range.fromMs, toMs: Date.parse('2026-12-10T05:00:00Z') })).toEqual([]);
    // 기간을 모르면 "모두 처음"으로 세지 않는다.
    expect(computeScores(score, main, inputs)).toEqual([]);
  });

  it('합은 모델 max에서 자르고 0.5 올림', () => {
    const rows = computeScores({ ...SCORE, max: 40, factors: [{ factor: 'f', column: 'kinds', label: 'x', per: 12.25 }] }, [{ src_ip: 'a', distinct_device_type: 3 }], new Map());
    expect(rows[0]?.['risk_score']).toBe(37);
    const capped = computeScores({ ...SCORE, max: 40, factors: [{ factor: 'f', column: 'kinds', label: 'x', per: 50 }] }, [{ src_ip: 'a', distinct_device_type: 3 }], new Map());
    expect(capped[0]?.['risk_score']).toBe(40);
  });
});

const CHAIN: ChainViz = {
  kind: 'chain',
  key: 'dst_ip',
  tolerance_s: 60,
  rows: 5,
  stages: [
    { id: 'recon', label: '정찰', per_key: false, where: [{ column: 'category', equals: 'traffic' }], first: 'first_seen', last: 'last_seen', count: 'count' },
    { id: 'attempt', label: '공격 시도', input: 'attempts', first: 'first_seen', last: 'last_seen', count: 'count' },
    { id: 'allowed', label: '허용 연결', input: 'allowed', first: 'first_seen', last: 'last_seen', count: 'count' },
  ],
};

describe('단계 잇기 (§4.24)', () => {
  const t = (minutes: number): string => new Date(Date.UTC(2026, 11, 10, 10, minutes)).toISOString();
  it('성립·일부·이후에도 있음·허용 오차', () => {
    const results = new Map([
      ['main', [{ category: 'traffic', count: 30, first_seen: t(0), last_seen: t(5) }]],
      [
        'attempts',
        [
          { dst_ip: 'A', count: 2, first_seen: t(7), last_seen: t(8) },
          { dst_ip: 'B', count: 1, first_seen: t(20), last_seen: t(21) },
          // 정찰보다 일찍 시작했지만 뒤에도 있었다 → "이후에도 있음"
          { dst_ip: 'C', count: 3, first_seen: new Date(Date.UTC(2026, 11, 10, 9, 50)).toISOString(), last_seen: t(10) },
        ],
      ],
      [
        'allowed',
        [
          { dst_ip: 'A', count: 1, first_seen: t(9), last_seen: t(9) },
          // 공격 시도보다 59초 앞 → 허용 오차(60초) 안
          { dst_ip: 'B', count: 1, first_seen: new Date(Date.UTC(2026, 11, 10, 10, 19, 1)).toISOString(), last_seen: t(19) },
        ],
      ],
    ]);
    const rows = evaluateChain(CHAIN, results, 24 * H);
    const byKey = new Map(rows.map((row) => [row.key, row]));
    expect(byKey.get('A')?.verdict).toBe('complete');
    expect(byKey.get('B')?.verdict).toBe('complete');
    expect(byKey.get('C')?.verdict).toBe('partial');
    expect(byKey.get('C')?.stages[1]?.later).toBe(true);
    expect(verdictText(byKey.get('C') as never)).toBe('①→② 이어짐, ③ 없음');
    // 창(window)을 넘으면 일부.
    expect(evaluateChain(CHAIN, results, 60_000).find((row) => row.key === 'A')?.verdict).toBe('partial');
  });

  it('then 빈 값(단계 결과 없음)은 "없음"이지 실패가 아니다', () => {
    const rows = evaluateChain(CHAIN, new Map([['main', []], ['attempts', []], ['allowed', []]]), H);
    expect(rows.every((row) => row.verdict === 'none')).toBe(true);
  });
});

describe('공격 전·중·후 (§4.25)', () => {
  const start = Date.UTC(2026, 11, 10, 10, 0);
  const viz: PhaseCompareViz = {
    kind: 'phase_compare',
    rows: [
      { label: '인바운드 평균', column: 'sum_bytes', where: [{ column: 'outcome', equals: 'rx' }], reduce: 'avg_rate', multiplier: 8, unit: 'bps' },
      { label: '최고', column: 'sum_bytes', where: [{ column: 'outcome', equals: 'rx' }], reduce: 'max', vs_pre: true },
    ],
    ratios: [{ label: '차단 비율', numerator: { column: 'sum_bytes', where: { column: 'outcome', equals: 'drop' } }, denominator: { column: 'sum_bytes', where: { column: 'outcome', in: ['tx', 'drop'] } } }],
  };
  const window = anchorWindow({ input: 'attack', start: 's', end: 'e', open_when: { column: 'state', equals: 'open' }, pad: '2m' }, { s: new Date(start).toISOString(), e: new Date(start + 2 * 60_000).toISOString(), state: 'closed' }, start + D);
  it('기준 구간·자르기·진행 중', () => {
    expect(window).toMatchObject({ startMs: start, endMs: start + 120_000, open: false, padMs: 120_000 });
    expect(anchorRange(window!, 'span', start + D)).toEqual({ fromMs: start - 120_000, toMs: start + 240_000 });
    expect(anchorRange(window!, 'post', start + 150_000)).toEqual({ fromMs: start + 120_000, toMs: start + 150_000 });
    expect(anchorWindow({ input: 'a', start: 's', end: 'e' }, undefined, 0)).toBeNull();
    const open = anchorWindow({ input: 'a', start: 's', end: 'e', open_when: { column: 'state', equals: 'open' } }, { s: new Date(start).toISOString(), e: new Date(start + 60_000).toISOString(), state: 'open' }, start + 600_000);
    expect(open?.open).toBe(true);
    expect(open?.endMs).toBe(start + 600_000);
  });

  it('구간마다 avg_rate(빈 버킷 포함)·max·vs_pre, 비율은 분모 0이면 null', () => {
    const buckets = [-2, -1, 0, 1, 2, 3].map((minute) => start + minute * 60_000);
    const rows = [
      { bucket_start: new Date(buckets[0] as number).toISOString(), outcome: 'rx', sum_bytes: 60 },
      { bucket_start: new Date(buckets[2] as number).toISOString(), outcome: 'rx', sum_bytes: 600 },
      { bucket_start: new Date(buckets[3] as number).toISOString(), outcome: 'rx', sum_bytes: 300 },
      { bucket_start: new Date(buckets[2] as number).toISOString(), outcome: 'drop', sum_bytes: 30 },
      { bucket_start: new Date(buckets[2] as number).toISOString(), outcome: 'tx', sum_bytes: 70 },
      { bucket_start: new Date(buckets[4] as number).toISOString(), outcome: 'rx', sum_bytes: 120 },
    ];
    const avg = phaseRow(viz.rows[0]!, rows, buckets, 60_000, window!);
    // 전: (60 + 0) × 8 ÷ 120초 = 4, 중: 900 × 8 ÷ 120 = 60, 후: 120 × 8 ÷ 120 = 8
    expect([avg.pre, avg.during, avg.post]).toEqual([4, 60, 8]);
    const max = phaseRow(viz.rows[1]!, rows, buckets, 60_000, window!);
    expect([max.pre, max.during, max.vsPre]).toEqual([60, 600, 1000]);
    const ratio = phaseRatio(viz.ratios![0]!, rows, buckets, window!);
    expect(ratio.during).toBe(30);
    expect(ratio.pre).toBeNull();
  });
});

describe('요일 × 시간·행 추이·순위 변화 (§4.26)', () => {
  it('브라우저 시간대의 (요일, 시)로 접고, avg는 나온 횟수로 나눈다, 나오지 않은 칸은 null', () => {
    const viz: HeatmapWeekViz = { kind: 'heatmap_week', value: { column: 'count' } };
    const monday9 = new Date(2026, 11, 7, 9).getTime();
    const rows = [
      { bucket_start: new Date(monday9).toISOString(), count: 10 },
      { bucket_start: new Date(monday9 + 7 * D).toISOString(), count: 30 },
    ];
    const folded = foldWeek(viz, rows, monday9, monday9 + 7 * D + H);
    expect(folded.days[0]).toBe(1);
    expect(folded.cells[0]?.[9]?.value).toBe(20);
    expect(folded.cells[0]?.[9]?.samples).toBe(2);
    expect(folded.cells[0]?.[9]?.latestMs).toBe(monday9 + 7 * D);
    const short = foldWeek(viz, rows, monday9, monday9 + 2 * H);
    expect(short.cells[1]?.[9]?.value).toBeNull();
  });

  it('행 추이는 키마다 버킷 값(빈 버킷 0), 순위 변화는 ↑n·↓n·=·신규', () => {
    const trends = rowTrends(
      [
        { signature: 'A', bucket_start: '2026-12-10T00:00:00Z', count: 3 },
        { signature: 'A', bucket_start: '2026-12-10T02:00:00Z', count: 1 },
      ],
      'signature',
      'count',
      [0, 1, 2].map((hour) => Date.parse('2026-12-10T00:00:00Z') + hour * H),
    );
    expect(trends.get('A')).toEqual([3, 0, 1]);
    const changes = rankChanges([{ s: 'B' }, { s: 'A' }, { s: 'C' }, { s: 'D' }], [{ s: 'A' }, { s: 'B' }, { s: 'D' }, { s: 'C' }], 's');
    expect(changes.map(rankChangeText)).toEqual(['↑1', '↓1', '↑1', '↓1']);
    expect(rankChanges([{ s: 'Z' }, { s: 'A' }], [{ s: 'A' }, { s: 'B' }], 's').map(rankChangeText)).toEqual(['신규', '↓1']);
    expect(rankChanges([{ s: 'A' }], null, 's')).toEqual([null]);
  });
});

describe('보조 질의 순서·then (§4.21)', () => {
  it('then·anchor가 가리키는 질의를 먼저, 서로 기대지 않는 질의는 함께', () => {
    const specs = querySpecs({
      kind: 'stats',
      request: { version: 'v0', aggregation: { kind: 'count' } },
      auto_interval: false,
      compare: 'none',
      time: { anchor: { input: 'attack', start: 's', end: 'e' } },
      inputs: [
        { id: 'attack', kind: 'search', request: {}, auto_interval: false, then: [], bind: [], time: null },
        { id: 'trend', kind: 'stats', request: {}, auto_interval: false, then: [{ input: 'main', column: 'k', field: 'k', type: 'string' }], bind: [], time: null },
      ],
    } as never);
    expect(querySteps(specs).map((step) => step.map((spec) => spec.id))).toEqual([['attack'], ['main'], ['trend']]);
  });

  it('then 값: 결과 순서·중복과 null 빼기·limit, 넘거나 앞이 잘렸으면 잘림, 0개면 노드 없음', () => {
    const rows = [{ ip: '10.0.0.1' }, { ip: '10.0.0.1' }, { ip: null }, { ip: '10.0.0.2' }, { ip: '10.0.0.3' }];
    const result = thenValues(rows, { input: 'main', column: 'ip', field: 'src_ip', type: 'ip', limit: 2 }, false);
    expect(result.node).toEqual({ op: 'in', field: 'src_ip', values: [{ type: 'ip', value: '10.0.0.1' }, { type: 'ip', value: '10.0.0.2' }] });
    expect(result.truncated).toBe(true);
    expect(thenValues([], { input: 'main', column: 'ip', field: 'src_ip', type: 'ip' }, false).node).toBeNull();
    expect(thenValues(rows.slice(0, 1), { input: 'main', column: 'ip', field: 'src_ip', type: 'ip' }, true).truncated).toBe(true);
  });
});
