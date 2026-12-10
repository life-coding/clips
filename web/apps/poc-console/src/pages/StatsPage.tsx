/**
 * Analysis › Statistics (`/analysis/stats`, J10. 옛 `/stats`) — J1 산출물 §화면 3.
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
import { useCallback, useEffect, useMemo, useState } from 'react';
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
  Skeleton,
  DataTable,
  EmptyState,
  Field,
  Icon,
  LineChart,
  MAX_SERIES,
  MenuList,
  Page,
  PopoverButton,
  ProblemView,
  QueryBar,
  QueryInput,
  QueryMetaBar,
  QuerySubmit,
  SegmentedControl,
  TimeRangePicker,
  resolveQuickRange,
  sanitizeCell,
  type TableColumn,
  type TableRow,
} from '@web/design-system';
import { DslHelp, renderDsl } from '../search/DslSyntax.tsx';
import { PageTools } from '@web/shell';
import { useRequest } from '../hooks/useRequest.ts';
import { drilldownHash, readContext, writeContext } from '../context/console-context.ts';
import { EMPTY_SCOPE } from '../search/query.ts';
import '../search/search.css';
import './stats.css';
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
  // 기간은 검색 화면과 공유한다(P1). 공유 값이 없으면 기본 기간이다.
  const [timeRange, setTimeRange] = useState<TimeRange>(
    () => readContext()?.timeRange ?? resolveQuickRange(DEFAULT_RANGE_SECONDS, 'event_time'),
  );
  useEffect(() => {
    // 통계는 범위(장비·모듈)를 고르지 않는다. 검색이 고른 범위는 그대로 두고 기간만 바꾼다.
    writeContext({ timeRange, scope: readContext()?.scope ?? EMPTY_SCOPE });
  }, [timeRange]);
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

  const pending = stats.pending || compare.pending;

  return (
    <Page
      toolbar={
        <form
          className="stats-querybar"
          onSubmit={(event) => {
            event.preventDefault();
            onSubmit();
          }}
        >
          <QueryBar
            query={
              exampleIr !== null ? (
                <div className="disc__example">
                  <Icon name="folder-open" size="sm" />
                  <span>
                    예제 IR <strong>{exampleIr.id}</strong>
                  </span>
                  <Button variant="empty" onClick={() => setExampleIr(null)}>
                    직접 설정으로 바꾸기
                  </Button>
                </div>
              ) : (
                <QueryInput
                  value={form.dsl}
                  onChange={(dsl) => setForm({ ...form, dsl })}
                  onSubmit={onSubmit}
                  maxLength={8192}
                  label="조건 DSL"
                  placeholder="category = threat"
                  language="DSL"
                  highlight={(value) => renderDsl(value, null)}
                  help={<DslHelp />}
                />
              )
            }
            time={<TimeRangePicker value={timeRange} onChange={setTimeRange} />}
            actions={<QuerySubmit pending={pending} dirty submitType="submit" onSubmit={onSubmit} label="집계 실행" />}
          />
        </form>
      }
      status={
        <>
          {formError !== null && (
            <p className="ds-text-critical stats-error" role="alert">
              {formError}
            </p>
          )}
          {stats.error !== null && <ProblemView error={stats.error} dsl={form.dsl} />}
          {compare.error !== null && <ProblemView error={compare.error} dsl={form.dsl} />}
        </>
      }
    >
      <PageTools>
        <SegmentedControl
          ariaLabel="엔진 선택"
          value={engine}
          options={ENGINE_SELECTIONS.map((value) => ({ value, label: engineSelectionLabel(value) }))}
          onChange={setEngine}
        />
        <span className="page-tools__sep" aria-hidden="true" />
        <PopoverButton label="예제 질의" icon="folder-open" panelLabel="예제 질의 (Q2·Q7~Q11)" align="end" width={320}>
          {(close) => (
            <StatsExamples
              activeId={exampleIr?.id ?? null}
              onLoad={(example) => {
                setExampleIr({ id: example.id, ir: example.ir });
                // 예제가 보는 기간의 길이를 지금 기준으로 다시 푼다.
                const span = exampleSpanSeconds(example);
                if (span !== null) setTimeRange((current) => resolveQuickRange(span, current.field));
                close();
              }}
            />
          )}
        </PopoverButton>
      </PageTools>

      <Card
        title="집계 설정"
        hint="입력 칸에서 Enter로 실행한다. 집계 정의의 모양은 spec/ir/aggregation.schema.json이 정한다."
      >
        {/* 폼으로 묶어 어느 입력에서든 Enter로 실행한다(키보드 조작). */}
        <form
          className="stats-form"
          onSubmit={(event) => {
            event.preventDefault();
            onSubmit();
          }}
        >
          {exampleIr !== null ? (
            <div className="stats-example">
              <label className="stats-check">
                <input
                  type="checkbox"
                  checked={useExampleRange}
                  onChange={(event) => setUseExampleRange(event.target.checked)}
                />
                <span>예제에 적힌 절대 시간 범위를 쓴다 (고정 시각이라 지금은 비어 있을 수 있다)</span>
              </label>
              <pre className="ds-code-block">{JSON.stringify(exampleIr.ir, null, 2)}</pre>
            </div>
          ) : (
            <FormControls form={form} onChange={setForm} />
          )}
          {/* Enter 제출용. 보이는 실행 버튼은 도구 줄에 있다. */}
          <button type="submit" hidden tabIndex={-1} aria-hidden="true" />
        </form>
      </Card>

      {engine === 'compare' ? (
        compare.data === null ? (
          <Card title="엔진 비교">
            <EmptyState icon="server" title="비교하지 않았다" detail="같은 집계를 두 엔진에 보낸다." />
          </Card>
        ) : (
          <CompareResult response={compare.data} />
        )
      ) : stats.pending && stats.data === null ? (
        <div className="ds-g12">
          <Card span={7} title="집계 차트">
            <Skeleton block label="집계 결과를 불러오는 중" />
          </Card>
          <Card span={5} spanMd={12} title="집계 결과">
            <Skeleton lines={6} label="집계 표를 불러오는 중" />
          </Card>
        </div>
      ) : (
        <StatsResultView
          response={stats.data}
          drill={
            exampleIr === null
              ? { timeRange, dsl: form.dsl }
              : { timeRange: useExampleRange ? timeRange : timeRange, dsl: '' }
          }
        />
      )}
    </Page>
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
    <MenuList
      items={examples.map((example) => ({
        key: example.id,
        label: `${example.querySetId} ${example.id.replace(/^q\d+-/, '')}`,
        icon: example.id === activeId ? 'play' : undefined,
        pressed: example.id === activeId,
        onSelect: () => onLoad(example),
      }))}
    />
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
    <div className="stats-controls">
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

    </div>
  );
}

/** 결과에서 검색으로 내려갈 때 함께 싣는 조건. */
interface StatsDrill {
  readonly timeRange: TimeRange;
  readonly dsl: string;
}

/** 드릴다운 칩에 실을 수 있는 값. 객체·배열은 필드 값이 아니라서 싣지 않는다. */
function chipValue(value: unknown): string | number | boolean | null | undefined {
  if (value === null) return null;
  if (typeof value === 'string' || typeof value === 'boolean') return value;
  if (typeof value === 'number' && Number.isFinite(value)) return value;
  return undefined;
}

function StatsResultView({
  response,
  drill,
}: {
  readonly response: StatsResponse | null;
  readonly drill: StatsDrill;
}) {
  if (response === null) {
    return (
      <Card title="집계 결과">
        <EmptyState icon="chart-column" title="아직 집계하지 않았다" detail="설정을 고르고 집계 실행을 누른다." />
      </Card>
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

  const hasChart = bucket >= 0 || (dimensions.length === 1 && metrics.length >= 1);

  // 차트 | 표를 나란히 둔다(12열 그리드, 1600 아래에서는 위아래). 차트가 없는 집계는 표가 한 줄을 쓴다.
  return (
    <div className="ds-g12">
      {hasChart && (
        <Card span={7} title="집계 차트" unit={metrics[0]?.column.name}>
          {bucket >= 0 ? (
            <TimeSeriesChart response={response} bucketAt={bucket} dimensions={dimensions} metrics={metrics} />
          ) : (
            <TopNChart
              response={response}
              dimensionAt={dimensions[0]?.at ?? 0}
              metricAt={metrics[0]?.at ?? 1}
              metricName={metrics[0]?.column.name ?? 'count'}
            />
          )}
        </Card>
      )}
      <Card
        span={hasChart ? 5 : 12}
        spanMd={12}
        title="집계 결과"
        meta={`${formatNumber(rows.length)}행`}
      >
        <div className="stats-meta">
          <QueryMetaBar meta={response.meta} showRollup />
        </div>
        <div className="stats-table">
          <DataTable
            columns={tableColumns}
            rows={tableRows}
            rowLink={
              dimensions.length === 0
                ? undefined
                : (row) => {
                    // 차원 값(예: src_ip = 203.0.113.45)을 조건 칩으로 싣고 같은 기간·DSL로 검색을 연다(P2).
                    const conditions = dimensions.flatMap(({ column }) => {
                      const value = chipValue(row.values[column.name]);
                      return value === undefined ? [] : [{ field: column.name, value }];
                    });
                    return {
                      href: drilldownHash({ timeRange: drill.timeRange, conditions, dsl: drill.dsl }),
                      label: '근거 로그',
                    };
                  }
            }
            empty={
              <EmptyState
                title="집계 결과가 비었다"
                detail="조건에 맞는 로그가 없다."
              />
            }
          />
        </div>
      </Card>
    </div>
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
      <LineChart x={x} series={series} height={320} formatValue={(v) => formatNumber(v)} />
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
