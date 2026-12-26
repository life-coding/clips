/**
 * 집계 실행 (spec/ir/aggregation.schema.json → data-query.yaml `StatsResult`).
 *
 * 컬럼 이름 규칙은 `spec/ir/README.md` §5가 정한다:
 * 차원 = 필드 이름, 시계열 버킷 = `bucket_start`, 지표 = `metric.alias` 또는 기본 이름.
 * **비어 있는 시계열 버킷은 행으로 내려보내지 않는다.** 0으로 채우는 일은 화면이 한다.
 */
import type { DataQueryComponents } from '@web/api-client';
import { KNOWN_FIELDS, type FieldValue, type MockEvent } from './log-store.ts';
import { badRequest, unknownField, unsupportedCapability } from './problems.ts';
import { bucketStartMs, readBucketZone } from './bucket-zone.ts';

type StatsResult = DataQueryComponents['schemas']['StatsResult'];
type StatsColumn = DataQueryComponents['schemas']['StatsColumn'];

/** 복합 키를 이을 때 쓰는 구분자. 필드 값에 나타날 수 없는 문자여야 한다. */
const KEY_SEPARATOR = String.fromCharCode(0x1f);

type MetricOp = 'count' | 'distinct_count' | 'sum' | 'min' | 'max' | 'avg' | 'percentile';
const METRIC_OPS: readonly MetricOp[] = ['count', 'distinct_count', 'sum', 'min', 'max', 'avg', 'percentile'];

interface Metric {
  readonly op: MetricOp;
  readonly field?: string;
  readonly alias?: string;
  readonly approximate?: boolean;
  /** S13 percentile의 p(1~99 정수). */
  readonly p?: number;
}

/** 지표 기본 이름 (spec/ir/README.md §5). */
function metricColumnName(metric: Metric): string {
  switch (metric.op) {
    case 'count':
      return metric.alias ?? 'count';
    case 'sum':
      return metric.alias ?? `sum_${metric.field ?? ''}`;
    case 'distinct_count':
      return metric.alias ?? `distinct_${metric.field ?? ''}`;
    case 'min':
    case 'max':
    case 'avg':
      // S7: 나머지 지표의 기본 이름은 `<op>_<field>`다(spec/ir/README.md §5).
      return metric.alias ?? `${metric.op}_${metric.field ?? ''}`;
    case 'percentile':
      // S13: 기본 이름 `p<p>_<field>`(spec/ir/README.md §5).
      return metric.alias ?? `p${metric.p ?? 0}_${metric.field ?? ''}`;
    default: {
      const exhaustive: never = metric.op;
      throw unsupportedCapability(`모르는 지표 연산이다: ${String(exhaustive)}`);
    }
  }
}

function readMetric(raw: unknown): Metric {
  if (typeof raw !== 'object' || raw === null) {
    throw unsupportedCapability('지표는 객체여야 한다.');
  }
  const record = raw as Record<string, unknown>;
  const op = METRIC_OPS.find((candidate) => candidate === record['op']);
  if (op === undefined) {
    throw unsupportedCapability(`지표 연산은 ${METRIC_OPS.join('·')}이다: ${String(record['op'])}`);
  }
  const field = record['field'];
  if (field !== undefined && typeof field !== 'string') {
    throw unsupportedCapability('지표의 field는 문자열이어야 한다.');
  }
  if (field !== undefined && !KNOWN_FIELDS.has(field)) {
    throw unknownField(field, { reason: '목이 아는 필드가 아니다', field });
  }
  if (op !== 'count' && field === undefined) {
    throw badRequest(`${op}에는 field가 필요하다 (spec/ir/common.schema.json Metric).`);
  }
  const alias = record['alias'];
  const p = record['p'];
  if (op === 'percentile' && (typeof p !== 'number' || !Number.isInteger(p) || p < 1 || p > 99)) {
    throw badRequest('percentile의 p는 1~99 정수다 (spec/ir/common.schema.json PercentileMetric).');
  }
  return {
    op,
    ...(op === 'percentile' ? { p: p as number } : {}),
    ...(field === undefined ? {} : { field }),
    ...(typeof alias === 'string' ? { alias } : {}),
    ...(typeof record['approximate'] === 'boolean'
      ? { approximate: record['approximate'] }
      : {}),
  };
}

function readMetrics(raw: unknown): readonly Metric[] {
  if (!Array.isArray(raw) || raw.length === 0) {
    throw badRequest(
      'metrics는 하나 이상이어야 한다 (spec/ir/aggregation.schema.json MetricList).',
    );
  }
  return raw.map(readMetric);
}

function readFields(raw: unknown, what: string): readonly string[] {
  if (!Array.isArray(raw) || raw.length === 0) {
    throw badRequest(`${what}는 하나 이상이어야 한다.`);
  }
  return raw.map((field) => {
    if (typeof field !== 'string') throw badRequest(`${what}의 항목은 문자열이어야 한다.`);
    if (!KNOWN_FIELDS.has(field)) {
      throw unknownField(field, { reason: '목이 아는 필드가 아니다', field });
    }
    return field;
  });
}

/**
 * 지표 하나. `min`·`max`·`avg`는 값이 있는 레코드만 보고, 값이 하나도 없으면 `null`이다(spec/ir/README.md §3.2 3.21·3.22).
 * 시각 필드의 `min`·`max`는 RFC 3339 문자열로 돌려준다(3.23). 목은 시각을 늘 `...Z` ISO 문자열로 두므로 글자 비교가 시간 순서와 같다.
 */
function computeMetric(metric: Metric, rows: readonly MockEvent[]): FieldValue {
  switch (metric.op) {
    case 'count':
      return rows.length;
    case 'sum': {
      const field = metric.field ?? '';
      return rows.reduce((total, row) => {
        const value = row[field];
        return total + (typeof value === 'number' ? value : 0);
      }, 0);
    }
    case 'distinct_count': {
      const field = metric.field ?? '';
      const seen = new Set<string>();
      for (const row of rows) {
        const value = row[field];
        if (value != null) seen.add(String(value));
      }
      return seen.size;
    }
    case 'min':
    case 'max':
      return extreme(metric.op, metric.field ?? '', rows);
    case 'avg': {
      const field = metric.field ?? '';
      let total = 0;
      let n = 0;
      for (const row of rows) {
        const value = row[field];
        if (typeof value === 'number') {
          total += value;
          n += 1;
        }
      }
      return n === 0 ? null : total / n;
    }
    case 'percentile': {
      // S13 §3.5: 정확 = 선형 보간(Hyndman–Fan 7). 근사를 허용해도 목은 정확한 값을 준다(순위 오차 0 — 계약 안).
      const field = metric.field ?? '';
      const values = rows.map((row) => row[field]).filter((value): value is number => typeof value === 'number').sort((a, b) => a - b);
      if (values.length === 0) return null;
      const h = ((values.length - 1) * (metric.p ?? 50)) / 100;
      const low = Math.floor(h);
      const high = Math.ceil(h);
      return (values[low] ?? 0) + (h - low) * ((values[high] ?? 0) - (values[low] ?? 0));
    }
    default: {
      const exhaustive: never = metric.op;
      throw unsupportedCapability(`모르는 지표 연산이다: ${String(exhaustive)}`);
    }
  }
}

function extreme(op: 'min' | 'max', field: string, rows: readonly MockEvent[]): FieldValue {
  let best: number | string | null = null;
  for (const row of rows) {
    const value = row[field];
    if (typeof value !== 'number' && typeof value !== 'string') continue;
    if (typeof value === 'string' && Number.isNaN(Date.parse(value))) {
      // 3.20: min·max는 수·시각에만. 목의 문자열 필드가 섞이면 실행 전에 거절해야 하는 질의다.
      throw unsupportedCapability(`${op}는 수·시각 필드에만 쓴다: ${field}`);
    }
    if (best === null || (op === 'min' ? value < best : value > best)) best = value;
  }
  return best;
}

/** 순위·계열 상한을 고를 때의 첫 지표 값. 수가 아니면(시각·없음) 0으로 본다 — 순서만 정하는 데 쓴다. */
function rankValue(value: FieldValue | undefined): number {
  return typeof value === 'number' ? value : 0;
}

const INTERVAL_PATTERN = /^([1-9][0-9]{0,4})([smhd])$/;
const UNIT_MS: Record<string, number> = { s: 1000, m: 60_000, h: 3_600_000, d: 86_400_000 };

/** `spec/ir/common.schema.json`의 `Interval`을 밀리초로 바꾼다. */
export function intervalToMs(interval: string): number {
  const match = INTERVAL_PATTERN.exec(interval);
  const count = match?.[1];
  const unit = match?.[2];
  if (count === undefined || unit === undefined) {
    throw badRequest(
      `시계열 간격 형식이 아니다: ${interval} (spec/ir/common.schema.json Interval)`,
    );
  }
  const unitMs = UNIT_MS[unit];
  if (unitMs === undefined) throw badRequest(`모르는 간격 단위다: ${unit}`);
  return Number(count) * unitMs;
}

function groupKey(row: MockEvent, fields: readonly string[]): string {
  return fields.map((field) => String(row[field] ?? '')).join(KEY_SEPARATOR);
}

function dimensionColumns(fields: readonly string[]): StatsColumn[] {
  return fields.map((field) => ({ name: field, role: 'dimension' as const }));
}

function metricColumns(metrics: readonly Metric[]): StatsColumn[] {
  return metrics.map((metric) => ({
    name: metricColumnName(metric),
    role: 'metric' as const,
    // distinct_count는 기본이 근사값이다 (spec/ir/common.schema.json Metric.approximate).
    ...((metric.op === 'distinct_count' || metric.op === 'percentile') && metric.approximate !== false
      ? { approximate: true }
      : {}),
  }));
}

/**
 * 집계 하나를 실행한다.
 *
 * @param aggregation `AggregationSpec` (= aggregation.schema.json `$defs/Aggregation`)
 * @param rows 시간 범위와 필터를 이미 통과한 행
 * @throws HttpProblem 명세를 벗어난 집계 정의일 때. 조용히 빈 결과를 돌려주지 않는다.
 */
export function runAggregation(aggregation: unknown, rows: readonly MockEvent[]): StatsResult {
  if (typeof aggregation !== 'object' || aggregation === null) {
    throw badRequest('aggregation은 객체여야 한다.');
  }
  const spec = aggregation as Record<string, unknown>;
  const kind = spec['kind'];

  switch (kind) {
    case 'count':
      return { columns: [{ name: 'count', role: 'metric' }], rows: [[rows.length]] };

    case 'distinct_count': {
      const metric = readMetric({ ...spec, op: 'distinct_count' });
      return {
        columns: [
          {
            name: `distinct_${metric.field ?? ''}`,
            role: 'metric',
            approximate: spec['approximate'] !== false,
          },
        ],
        rows: [[computeMetric(metric, rows)]],
      };
    }

    case 'top_n': {
      const [field] = readFields([spec['field']], 'top_n.field');
      if (field === undefined) throw badRequest('top_n에는 field가 필요하다.');
      const metric = readMetric(spec['metric'] ?? { op: 'count' });
      const limit = spec['limit'];
      if (typeof limit !== 'number') throw badRequest('top_n에는 limit이 필요하다.');
      const descending = spec['order'] !== 'asc';

      const buckets = new Map<FieldValue, MockEvent[]>();
      for (const row of rows) {
        const key = row[field] ?? null;
        const bucket = buckets.get(key);
        if (bucket) bucket.push(row);
        else buckets.set(key, [row]);
      }
      const ranked = [...buckets.entries()]
        .map(([key, bucketRows]) => [key, computeMetric(metric, bucketRows)] as const)
        .sort((a, b) => (descending ? rankValue(b[1]) - rankValue(a[1]) : rankValue(a[1]) - rankValue(b[1])))
        .slice(0, limit);

      return {
        columns: [...dimensionColumns([field]), ...metricColumns([metric])],
        rows: ranked.map(([key, value]) => [key, value]),
      };
    }

    case 'time_series':
      return timeSeries(spec, rows);

    case 'group_by':
      return groupBy(spec, rows);

    default:
      throw unsupportedCapability(`목이 지원하지 않는 집계다: ${String(kind)}`);
  }
}

function timeSeries(spec: Record<string, unknown>, rows: readonly MockEvent[]): StatsResult {
  const interval = spec['interval'];
  if (typeof interval !== 'string') throw badRequest('time_series에는 interval이 필요하다.');
  const stepMs = intervalToMs(interval);
  const metrics = readMetrics(spec['metrics']);
  const dimensions = spec['group_by'] === undefined ? [] : readFields(spec['group_by'], 'group_by');
  const seriesLimit = typeof spec['limit'] === 'number' ? spec['limit'] : undefined;
  const zone = readBucketZone(spec, stepMs);

  // 버킷 경계: time_zone이 없으면 UTC 내림, 있으면 그 시간대 자정에서 간격씩(spec/ir §3.8·3.8a, FX12).
  const buckets = new Map<string, MockEvent[]>();
  for (const row of rows) {
    const start = bucketStartMs(Date.parse(String(row['event_time'])), stepMs, zone);
    const key = `${start}${KEY_SEPARATOR}${groupKey(row, dimensions)}`;
    const bucket = buckets.get(key);
    if (bucket) bucket.push(row);
    else buckets.set(key, [row]);
  }

  let entries = [...buckets.values()].map((bucketRows) => ({
    start: bucketStartMs(Date.parse(String(bucketRows[0]?.['event_time'])), stepMs, zone),
    dimensions: dimensions.map((field) => bucketRows[0]?.[field] ?? null),
    values: metrics.map((metric) => computeMetric(metric, bucketRows)),
  }));

  // group_by가 있으면 첫 지표 기준 상위 계열만 남긴다 (TimeSeries.limit).
  if (dimensions.length > 0 && seriesLimit !== undefined) {
    const totals = new Map<string, number>();
    for (const entry of entries) {
      const key = entry.dimensions.join(KEY_SEPARATOR);
      totals.set(key, (totals.get(key) ?? 0) + rankValue(entry.values[0]));
    }
    const keep = new Set(
      [...totals.entries()]
        .sort((a, b) => b[1] - a[1])
        .slice(0, seriesLimit)
        .map(([key]) => key),
    );
    entries = entries.filter((entry) => keep.has(entry.dimensions.join(KEY_SEPARATOR)));
  }

  entries.sort((a, b) => a.start - b.start);
  return {
    columns: [
      { name: 'bucket_start', role: 'bucket', type: 'timestamp' },
      ...dimensionColumns(dimensions),
      ...metricColumns(metrics),
    ],
    rows: entries.map((entry) => [
      new Date(entry.start).toISOString(),
      ...entry.dimensions,
      ...entry.values,
    ]),
  };
}

function groupBy(spec: Record<string, unknown>, rows: readonly MockEvent[]): StatsResult {
  const fields = readFields(spec['fields'], 'fields');
  const metrics = readMetrics(spec['metrics']);
  const limit = spec['limit'];
  if (typeof limit !== 'number') throw badRequest('group_by에는 limit이 필요하다.');

  const buckets = new Map<string, MockEvent[]>();
  for (const row of rows) {
    const key = groupKey(row, fields);
    const bucket = buckets.get(key);
    if (bucket) bucket.push(row);
    else buckets.set(key, [row]);
  }

  const columns = [...dimensionColumns(fields), ...metricColumns(metrics)];
  const names = columns.map((column) => column.name);
  const result = [...buckets.values()].map((bucketRows) => [
    ...fields.map((field) => bucketRows[0]?.[field] ?? null),
    ...metrics.map((metric) => computeMetric(metric, bucketRows)),
  ]);

  // S13 having(§3.6): 묶기 → 지표 → having → 정렬 → limit. key = 지표 칸, 조건끼리 and. 값이 null이면 거짓.
  const having = readHaving(spec['having'], names.slice(fields.length));
  const kept = having.length === 0 ? result : result.filter((row) => having.every((condition) => condition(row[names.indexOf(condition.key)] ?? null)));
  const sort = spec['sort'];
  // 생략하면 첫 metric 내림차순이다 (aggregation.schema.json GroupBy.sort).
  const sortKeys =
    Array.isArray(sort) && sort.length > 0
      ? sort
      : [{ key: names[fields.length] ?? 'count', order: 'desc' }];

  return { columns, rows: sortRows(kept, names, sortKeys).slice(0, limit) };
}

type HavingCheck = ((value: FieldValue) => boolean) & { readonly key: string };

function readHaving(raw: unknown, metricNames: readonly string[]): HavingCheck[] {
  if (raw === undefined) return [];
  if (!Array.isArray(raw) || raw.length === 0 || raw.length > 4) throw badRequest('having은 1~4개다 (aggregation.schema.json HavingCondition).');
  return raw.map((item) => {
    const record = (typeof item === 'object' && item !== null ? item : {}) as Record<string, unknown>;
    const key = String(record['key']);
    if (!metricNames.includes(key)) throw badRequest(`having.key는 지표 칸이다: ${key} (spec/ir/README.md 4.16)`);
    const literal = (record['value'] ?? {}) as Record<string, unknown>;
    const target = literal['value'];
    const op = String(record['op']);
    const compare = (value: FieldValue): number | null => {
      if (value === null || target === null || target === undefined) return null;
      if (typeof value === 'number' && typeof target === 'number') return value - target;
      return String(value) < String(target) ? -1 : String(value) > String(target) ? 1 : 0;
    };
    const check = ((value: FieldValue) => {
      const diff = compare(value);
      if (diff === null) return false;
      switch (op) {
        case 'eq':
          return diff === 0;
        case 'ne':
          return diff !== 0;
        case 'gt':
          return diff > 0;
        case 'gte':
          return diff >= 0;
        case 'lt':
          return diff < 0;
        case 'lte':
          return diff <= 0;
        default:
          throw badRequest(`having.op을 모른다: ${op}`);
      }
    }) as HavingCheck;
    return Object.assign(check, { key });
  });
}

function sortRows(
  rows: readonly FieldValue[][],
  names: readonly string[],
  sortKeys: readonly unknown[],
): FieldValue[][] {
  const keys = sortKeys.map((raw) => {
    const record = (typeof raw === 'object' && raw !== null ? raw : {}) as Record<string, unknown>;
    const key = record['key'];
    if (typeof key !== 'string') throw badRequest('sort[].key는 문자열이어야 한다.');
    const at = names.indexOf(key);
    if (at < 0) {
      // 명세: 정렬 키가 차원·지표 어느 쪽도 아니면 거절한다 (common.yaml unknown-sort-key).
      throw badRequest(`정렬 키가 결과 컬럼에 없다: ${key}`);
    }
    return { at, descending: record['order'] !== 'asc' };
  });

  return [...rows].sort((left, right) => {
    for (const { at, descending } of keys) {
      const a = left[at] ?? null;
      const b = right[at] ?? null;
      const diff =
        typeof a === 'number' && typeof b === 'number' ? a - b : String(a).localeCompare(String(b));
      if (diff !== 0) return descending ? -diff : diff;
    }
    return 0;
  });
}
