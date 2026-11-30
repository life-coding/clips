/**
 * 화면 3. 통계 (`/stats`) — J1 산출물 §화면 3.
 *
 * 설정(기간·조건 DSL·기준 필드·집계 종류·간격·limit)을 `AggregationSpec`으로 만들어 보낸다.
 * 집계 정의의 모양은 `spec/ir/aggregation.schema.json`이 소유한다 — 화면은 그 스키마가 받는
 * 필드만 만들고, 명세에 없는 필드를 더하지 않는다.
 *
 * 결과는 집계 종류와 무관하게 `{ columns, rows }` 표 하나다. 차트 모양은 컬럼의 `role`로
 * 고른다: `bucket`이 있으면 선, 차원 하나면 막대, 그 밖은 표만.
 *
 * **비어 있는 시계열 버킷은 응답에 오지 않는다.** 0으로 채우는 일은 이 화면이 한다.
 */
import { useCallback, useMemo, useState } from 'react';
import {
  ENGINE_SELECTIONS,
  KNOWN_ENGINES,
  compareEngines,
  engineSelectionLabel,
  exampleSpanSeconds,
  examplesOfKind,
  formatNumber,
  queryStats,
  withTimeRange,
  type AggregationSpec,
  type EngineSelection,
  type IrExample,
  type StatsRequest,
  type StatsResponse,
  type TimeRange,
} from '@web/api-client';
import {
  BarChart,
  Button,
  Card,
  DataTable,
  EmptyState,
  Field,
  LineChart,
  MAX_SERIES,
  ProblemView,
  QueryMetaBar,
  SegmentedControl,
  StatusBadge,
  TimeRangePicker,
  resolveQuickRange,
  sanitizeCell,
  type TableColumn,
  type TableRow,
} from '@web/design-system';
import { useRequest } from '../hooks/useRequest.ts';
import { CompareResult } from '../components/CompareResult.tsx';

/** 집계 종류. aggregation.schema.json의 `kind` 열거와 같아야 한다. */
const AGG_KINDS = [
  { value: 'top_n', label: 'Top-N' },
  { value: 'time_series', label: '시간 추이' },
  { value: 'group_by', label: '다차원 교차' },
  { value: 'distinct_count', label: '고유값 수' },
  { value: 'count', label: '건수' },
] as const;

type AggKind = (typeof AGG_KINDS)[number]['value'];

/** 엔진이 최소한 지원해야 하는 간격 (spec/ir/common.schema.json Interval). */
const INTERVALS = ['1m', '5m', '1h', '1d'] as const;

/** 기본 기간. 하루를 본다 (Q7·Q8). */
const DEFAULT_RANGE_SECONDS = 86_400;
const DEFAULT_LIMIT = 10;
/** 다차원 교차의 기본 행 수. GroupBy.limit의 범위 안이다. */
const DEFAULT_GROUP_LIMIT = 100;

interface StatsForm {
  readonly kind: AggKind;
  readonly dsl: string;
  /** Top-N·고유값 수의 기준 필드. */
  readonly field: string;
  /** 다차원 교차의 차원들 (쉼표로 입력). */
  readonly fields: string;
  /** 시간 추이의 계열 차원 (비우면 계열 하나). */
  readonly groupBy: string;
  readonly interval: (typeof INTERVALS)[number];
  readonly limit: number;
}

const DEFAULT_FORM: StatsForm = {
  kind: 'top_n',
  dsl: '',
  field: 'src_ip',
  fields: 'src_country, action',
  groupBy: '',
  interval: '1h',
  limit: DEFAULT_LIMIT,
};

function splitFields(text: string): readonly string[] {
  return text
    .split(',')
    .map((part) => part.trim())
    .filter((part) => part.length > 0);
}

/**
 * 화면 설정을 `AggregationSpec`으로 바꾼다.
 *
 * @throws Error 명세가 요구하는 값이 비었을 때. 보내기 전에 화면에서 막는다.
 */
function toAggregation(form: StatsForm): AggregationSpec {
  switch (form.kind) {
    case 'count':
      return { kind: 'count' } as AggregationSpec;
    case 'distinct_count':
      if (form.field.length === 0) throw new Error('고유값 수에는 기준 필드가 필요하다.');
      // approximate는 기본이 true다. 정확한 값은 엔진이 거절할 수 있다.
      return { kind: 'distinct_count', field: form.field, approximate: true } as AggregationSpec;
    case 'top_n':
      if (form.field.length === 0) throw new Error('Top-N에는 기준 필드가 필요하다.');
      return {
        kind: 'top_n',
        field: form.field,
        metric: { op: 'count', alias: 'events' },
        order: 'desc',
        limit: form.limit,
      } as AggregationSpec;
    case 'time_series': {
      const groupBy = splitFields(form.groupBy);
      return {
        kind: 'time_series',
        interval: form.interval,
        metrics: [{ op: 'count', alias: 'events' }],
        ...(groupBy.length > 0 ? { group_by: groupBy, limit: form.limit } : {}),
      } as AggregationSpec;
    }
    case 'group_by': {
      const fields = splitFields(form.fields);
      if (fields.length === 0) throw new Error('다차원 교차에는 차원이 하나 이상 필요하다.');
      return {
        kind: 'group_by',
        fields,
        metrics: [{ op: 'count', alias: 'events' }],
        sort: [{ key: 'events', order: 'desc' }],
        limit: DEFAULT_GROUP_LIMIT,
      } as AggregationSpec;
    }
    default: {
      const exhaustive: never = form.kind;
      throw new Error(`모르는 집계 종류다: ${String(exhaustive)}`);
    }
  }
}

export function StatsPage() {
  const [timeRange, setTimeRange] = useState<TimeRange>(() =>
    resolveQuickRange(DEFAULT_RANGE_SECONDS, 'event_time'),
  );
  const [engine, setEngine] = useState<EngineSelection>('clickhouse');
  const [form, setForm] = useState<StatsForm>(DEFAULT_FORM);
  const [exampleIr, setExampleIr] = useState<{
    readonly id: string;
    readonly ir: Readonly<Record<string, unknown>>;
  } | null>(null);
  /** 검색 화면과 같은 이유로 기본은 꺼둔다 (SearchPage의 같은 상태 설명 참고). */
  const [useExampleRange, setUseExampleRange] = useState(false);
  const [formError, setFormError] = useState<string | null>(null);

  const stats = useRequest(
    useCallback(
      (signal: AbortSignal, body: StatsRequest) => queryStats(body, { signal }),
      [],
    ),
  );
  const compare = useRequest(
    useCallback(
      (signal: AbortSignal, body: Parameters<typeof compareEngines>[0]) =>
        compareEngines(body, { signal }),
      [],
    ),
  );

  const onSubmit = useCallback(() => {
    let body: StatsRequest;
    try {
      body =
        exampleIr !== null
          ? { ir: useExampleRange ? exampleIr.ir : withTimeRange(exampleIr.ir, timeRange) }
          : {
              time_range: timeRange,
              aggregation: toAggregation(form),
              ...(form.dsl.length > 0 ? { dsl: form.dsl } : {}),
            };
      setFormError(null);
    } catch (cause) {
      // 명세를 못 채운 요청은 보내지 않는다. 이유를 숨기지 않는다.
      setFormError(cause instanceof Error ? cause.message : String(cause));
      return;
    }

    if (engine === 'compare') {
      compare.reset();
      void compare.run({
        kind: 'stats',
        engines: [...KNOWN_ENGINES],
        request: body as Record<string, unknown>,
        compare_mode: 'rows',
      });
      return;
    }
    compare.reset();
    void stats.run({ ...body, engine } as StatsRequest);
  }, [exampleIr, useExampleRange, timeRange, form, engine, stats, compare]);

  return (
    <>
      <Card
        title="집계 설정"
        hint="집계 정의의 모양은 spec/ir/aggregation.schema.json이 정한다. 화면은 그 스키마가 받는 필드만 만든다."
      >
        <StatsExamples
          onLoad={(example) => {
            setExampleIr({ id: example.id, ir: example.ir });
            // 예제가 보는 기간의 길이를 지금 기준으로 다시 푼다.
            const span = exampleSpanSeconds(example);
            if (span !== null) {
              setTimeRange((current) => resolveQuickRange(span, current.field));
            }
          }}
          activeId={exampleIr?.id ?? null}
        />

        {exampleIr !== null ? (
          <div style={{ marginTop: 'var(--space-3)' }}>
            <div className="ds-row" style={{ justifyContent: 'space-between' }}>
              <StatusBadge tone="neutral" label={`예제 IR: ${exampleIr.id}`} />
              <Button variant="secondary" onClick={() => setExampleIr(null)}>
                직접 설정으로 바꾸기
              </Button>
            </div>
            <label className="ds-row" style={{ gap: 'var(--space-1)', fontSize: 12 }}>
              <input
                type="checkbox"
                checked={useExampleRange}
                onChange={(event) => setUseExampleRange(event.target.checked)}
              />
              <span>
                예제에 적힌 절대 시간 범위를 쓴다 (고정 시각이라 지금은 비어 있을 수 있다)
              </span>
            </label>
            <pre
              style={{
                background: 'var(--surface-sunken)',
                border: '1px solid var(--border-hairline)',
                borderRadius: 'var(--radius-sm)',
                padding: 'var(--space-2)',
                fontSize: 11,
                maxHeight: 180,
                overflow: 'auto',
              }}
            >
              {JSON.stringify(exampleIr.ir, null, 2)}
            </pre>
          </div>
        ) : (
          <FormControls form={form} onChange={setForm} />
        )}

        <div style={{ marginTop: 'var(--space-3)' }}>
          <TimeRangePicker value={timeRange} onChange={setTimeRange} />
        </div>

        <div className="ds-row" style={{ marginTop: 'var(--space-3)' }}>
          <Field label="엔진">
            <SegmentedControl
              ariaLabel="엔진 선택"
              value={engine}
              options={ENGINE_SELECTIONS.map((value) => ({
                value,
                label: engineSelectionLabel(value),
              }))}
              onChange={setEngine}
            />
          </Field>
          <Button onClick={onSubmit} disabled={stats.pending || compare.pending}>
            {stats.pending || compare.pending ? '실행 중…' : '집계 실행'}
          </Button>
        </div>

        {formError !== null && (
          <p className="ds-card__hint" style={{ color: 'var(--status-critical)' }}>
            {formError}
          </p>
        )}
      </Card>

      {stats.error !== null && <ProblemView error={stats.error} dsl={form.dsl} />}
      {compare.error !== null && <ProblemView error={compare.error} dsl={form.dsl} />}

      {engine === 'compare' ? (
        compare.data === null ? (
          <EmptyState title="비교하지 않았다" detail="같은 집계를 두 엔진에 보낸다." />
        ) : (
          <CompareResult response={compare.data} />
        )
      ) : (
        <StatsResultView response={stats.data} />
      )}
    </>
  );
}

function StatsExamples({
  onLoad,
  activeId,
}: {
  readonly onLoad: (example: IrExample) => void;
  readonly activeId: string | null;
}) {
  const examples = useMemo(() => examplesOfKind('stats'), []);
  return (
    <Field
      label="예제 질의 (Q2·Q7~Q11)"
      hint="spec/ir/examples/stats의 IR을 그대로 보낸다."
    >
      <div className="ds-row" style={{ gap: 'var(--space-1)' }}>
        {examples.map((example) => (
          <Button
            key={example.id}
            variant={example.id === activeId ? 'primary' : 'secondary'}
            onClick={() => onLoad(example)}
            title={`${example.comment}\n출처: ${example.file}`}
          >
            {example.querySetId} {example.id.replace(/^q\d+-/, '')}
          </Button>
        ))}
      </div>
    </Field>
  );
}

function FormControls({
  form,
  onChange,
}: {
  readonly form: StatsForm;
  readonly onChange: (next: StatsForm) => void;
}) {
  return (
    <div className="ds-row" style={{ marginTop: 'var(--space-3)' }}>
      <Field label="집계 종류">
        <select
          className="ds-select"
          value={form.kind}
          onChange={(event) => onChange({ ...form, kind: event.target.value as AggKind })}
        >
          {AGG_KINDS.map((kind) => (
            <option key={kind.value} value={kind.value}>
              {kind.label}
            </option>
          ))}
        </select>
      </Field>

      {(form.kind === 'top_n' || form.kind === 'distinct_count') && (
        <Field label="기준 필드">
          <input
            className="ds-input"
            value={form.field}
            onChange={(event) => onChange({ ...form, field: event.target.value })}
          />
        </Field>
      )}

      {form.kind === 'group_by' && (
        <Field label="차원 (쉼표로 구분, 1~4개)">
          <input
            className="ds-input"
            value={form.fields}
            onChange={(event) => onChange({ ...form, fields: event.target.value })}
          />
        </Field>
      )}

      {form.kind === 'time_series' && (
        <>
          <Field label="간격">
            <select
              className="ds-select"
              value={form.interval}
              onChange={(event) =>
                onChange({
                  ...form,
                  interval: event.target.value as (typeof INTERVALS)[number],
                })
              }
            >
              {INTERVALS.map((interval) => (
                <option key={interval} value={interval}>
                  {interval}
                </option>
              ))}
            </select>
          </Field>
          <Field label="계열 차원 (비우면 하나)" hint={`계열은 ${MAX_SERIES}개까지 그린다`}>
            <input
              className="ds-input"
              value={form.groupBy}
              placeholder="device_id"
              onChange={(event) => onChange({ ...form, groupBy: event.target.value })}
            />
          </Field>
        </>
      )}

      {(form.kind === 'top_n' || form.kind === 'time_series') && (
        <Field label={form.kind === 'top_n' ? 'limit (상위 N)' : '계열 수 상한'}>
          <input
            className="ds-input"
            type="number"
            min={1}
            max={1000}
            value={form.limit}
            onChange={(event) =>
              onChange({ ...form, limit: Math.max(1, Number(event.target.value) || 1) })
            }
          />
        </Field>
      )}

      <Field label="조건 DSL (비우면 조건 없음)">
        <input
          className="ds-input"
          value={form.dsl}
          placeholder="category = threat"
          onChange={(event) => onChange({ ...form, dsl: event.target.value })}
          style={{ minWidth: 220 }}
        />
      </Field>
    </div>
  );
}

function StatsResultView({ response }: { readonly response: StatsResponse | null }) {
  if (response === null) {
    return (
      <EmptyState title="아직 집계하지 않았다" detail="설정을 고르고 집계 실행을 누른다." />
    );
  }

  const { columns, rows } = response.result;
  const bucket = columns.findIndex((column) => column.role === 'bucket');
  const dimensions = columns
    .map((column, at) => ({ column, at }))
    .filter((entry) => entry.column.role === 'dimension');
  const metrics = columns
    .map((column, at) => ({ column, at }))
    .filter((entry) => entry.column.role === 'metric');

  const tableColumns: readonly TableColumn[] = columns.map((column) => ({
    key: column.name,
    label: column.approximate === true ? `${column.name} (근사)` : column.name,
    numeric: column.role === 'metric',
  }));
  const tableRows: readonly TableRow[] = rows.map((row, at) => ({
    key: `row-${at}`,
    values: Object.fromEntries(columns.map((column, index) => [column.name, row[index] ?? null])),
  }));

  return (
    <Card title="집계 결과">
      <QueryMetaBar meta={response.meta} showRollup />

      {bucket >= 0 && (
        <div style={{ marginTop: 'var(--space-4)' }}>
          <TimeSeriesChart
            response={response}
            bucketAt={bucket}
            dimensions={dimensions}
            metrics={metrics}
          />
        </div>
      )}

      {bucket < 0 && dimensions.length === 1 && metrics.length >= 1 && (
        <div style={{ marginTop: 'var(--space-4)' }}>
          <TopNChart
            response={response}
            dimensionAt={dimensions[0]?.at ?? 0}
            metricAt={metrics[0]?.at ?? 1}
            metricName={metrics[0]?.column.name ?? 'count'}
          />
        </div>
      )}

      <div style={{ marginTop: 'var(--space-4)' }}>
        <DataTable
          columns={tableColumns}
          rows={tableRows}
          empty={
            <EmptyState
              title="집계 결과가 비었다"
              detail="조건에 맞는 로그가 없다. 시계열은 비어 있는 버킷을 행으로 주지 않는다."
            />
          }
        />
      </div>
    </Card>
  );
}

interface ColumnRef {
  readonly column: StatsResponse['result']['columns'][number];
  readonly at: number;
}

function TimeSeriesChart({
  response,
  bucketAt,
  dimensions,
  metrics,
}: {
  readonly response: StatsResponse;
  readonly bucketAt: number;
  readonly dimensions: readonly ColumnRef[];
  readonly metrics: readonly ColumnRef[];
}) {
  const { rows } = response.result;
  const metric = metrics[0];
  if (metric === undefined || rows.length === 0) {
    return <EmptyState title="그릴 값이 없다" />;
  }

  // 버킷 시각을 모아 x축을 만든다. 비어 있는 버킷은 응답에 없으므로 여기서 null로 채운다.
  const buckets = [...new Set(rows.map((row) => String(row[bucketAt] ?? '')))].sort();
  const x = buckets.map((iso) => Date.parse(iso) / 1000);

  const seriesKey = (row: readonly unknown[]): string =>
    dimensions.length === 0
      ? (metric.column.name)
      : dimensions.map((entry) => String(row[entry.at] ?? '')).join(' / ');

  const bySeries = new Map<string, Map<string, number | null>>();
  for (const row of rows) {
    const key = seriesKey(row);
    const value = row[metric.at];
    const points = bySeries.get(key) ?? new Map<string, number | null>();
    points.set(String(row[bucketAt] ?? ''), typeof value === 'number' ? value : null);
    bySeries.set(key, points);
  }

  const series = [...bySeries.entries()]
    .slice(0, MAX_SERIES)
    .map(([label, points]) => ({
      // 계열 이름은 로그에서 온 값일 수 있다. 미리 정리해서 넘긴다.
      label: sanitizeCell(label) ?? label,
      // 응답에 없는 버킷은 0이다 — **시계열에서만** 그렇다. 명세가 "빈 버킷은 보내지 않는다"고
      // 못 박았으므로 없는 버킷은 "값이 0"이지 "모른다"가 아니다 (StatsResult 설명).
      values: buckets.map((iso) => points.get(iso) ?? 0),
    }));

  const truncated = bySeries.size > MAX_SERIES;

  return (
    <>
      <LineChart x={x} series={series} height={220} formatValue={(v) => formatNumber(v)} />
      {truncated && (
        <p className="ds-card__hint">
          계열이 {bySeries.size}개다. 앞 {MAX_SERIES}개만 그렸다 — 나머지는 아래 표에서 본다.
        </p>
      )}
    </>
  );
}

function TopNChart({
  response,
  dimensionAt,
  metricAt,
  metricName,
}: {
  readonly response: StatsResponse;
  readonly dimensionAt: number;
  readonly metricAt: number;
  readonly metricName: string;
}) {
  const { rows } = response.result;
  if (rows.length === 0) return <EmptyState title="그릴 값이 없다" />;
  return (
    <BarChart
      label={metricName}
      // 범주 라벨도 로그에서 온 값이다. 제어문자를 치워서 넘긴다.
      categories={rows.map((row) => sanitizeCell(row[dimensionAt]) ?? '—')}
      values={rows.map((row) => {
        const value = row[metricAt];
        return typeof value === 'number' ? value : null;
      })}
      formatValue={(value) => formatNumber(value)}
    />
  );
}
