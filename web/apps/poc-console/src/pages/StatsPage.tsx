/**
 * Analysis › 통계 (`/analysis/stats`) — 통계 빌더(J43, docs/spec/search-stats.md §4.3 SS-R8·SS-R21).
 *
 * 문법을 몰라도 쓴다: **무엇을(지표) · 무엇별로(0~2) · 시간으로 나눔 · 기간**을 고르면 IR을 만들고 차트를 추천한다
 * (규칙은 `stats/builder.ts`). 조건 DSL은 선택이다(비우면 전체). 예제 IR·엔진 비교는 화면 도구의 전문가용으로 남긴다.
 *
 * - **지난 기간 대비**(기본 켬): 같은 IR을 앞 기간(대시보드와 같은 규칙 — 달력 단위면 앞 달력, 아니면 같은 길이 바로 앞)으로 한 번 더
 *   묻고, 타일에 증감 칩(▲▼ %), 표에 "지난 기간 · 증감" 칸, 시간 추이에 옅은 점선(지난 기간)을 그린다.
 * - **값 누르기 = 그 값의 로그 검색**(P4): 막대·교차표 칸·표 행·추이 버킷이 같은 기간·조건 + 누른 값으로 검색을 연다.
 * - 값 라벨: 코드값은 사전 라벨(장비 유형·위험도), 장비 번호는 장비 이름으로 보인다. 로그에서 온 글자는 글자로만 그린다.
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
  type EngineSelection,
  type FieldDescriptor,
  type IrExample,
  type StatsRequest,
  type StatsResponse,
  type TimeRange,
} from '@web/api-client';
import {
  Button,
  Card,
  CategoryBarChart,
  DataTable,
  EmptyState,
  Field,
  HeatMatrix,
  Icon,
  MenuList,
  OTHER_COLOR,
  Page,
  PopoverButton,
  ProblemView,
  QueryBar,
  QueryInput,
  QueryMetaBar,
  QuerySubmit,
  SERIES_COLOR_VARS,
  SegmentedControl,
  Skeleton,
  StatCompare,
  StatTile,
  TimeRangePicker,
  TimeSeriesChart,
  resolveQuickRange,
  sanitizeCell,
  useTableColumns,
  type TableColumn,
  type TableRow,
} from '@web/design-system';
import { DslHelp, renderDsl } from '../search/DslSyntax.tsx';
import { PageTools } from '@web/shell';
import { useRequest } from '../hooks/useRequest.ts';
import { drilldownHash, readContext, writeContext } from '../context/console-context.ts';
import { EMPTY_SCOPE } from '../search/query.ts';
import { useCatalog } from '../search/useCatalog.ts';
import { labelOf } from '../search/catalog.ts';
import { fieldLabel } from '../alerts/model.ts';
import { useDeviceDirectory } from '../alerts/data.ts';
import { CompareResult } from '../components/CompareResult.tsx';
import { engineToolsEnabled } from '../tools.ts';
import { deltaBadge } from '../content/S11Views.tsx';
import {
  BUILDER_PRESETS,
  CHART_LABEL,
  DEFAULT_BUILDER,
  MATRIX_AXIS_MAX,
  MAX_DIMENSIONS,
  METRIC_OPS,
  SPLIT_INTERVALS,
  biggestRise,
  changeText,
  clampLimit,
  compareRows,
  dimensionCandidates,
  dimensionsOf,
  metricFieldCandidates,
  opLabel,
  opUnavailable,
  previousTimeRange,
  recommendChart,
  shapeResult,
  sumRows,
  toAggregation,
  comparisonLimit,
  type BuilderForm,
  type MetricOp,
  type ResultRow,
  type RowChange,
  type Shaped,
  type SplitInterval,
} from '../stats/builder.ts';
import '../search/search.css';
import './stats.css';

/** 기본 기간. 하루를 본다 (Q7·Q8). */
const DEFAULT_RANGE_SECONDS = 86_400;
/** 시간 추이에 그릴 계열 수(색 4 + 기타). 나머지는 표에서 본다. */
const MAX_LINES = 8;

/** 한 번의 실행이 보낸 것: 지금 응답, 지난 기간 응답(비교했으면), 그때의 폼·기간·조건. */
interface RunResult {
  readonly form: BuilderForm;
  readonly range: TimeRange;
  readonly previousRange: TimeRange | null;
  readonly dsl: string;
  readonly current: StatsResponse;
  readonly previous: StatsResponse | null;
  /** 지난 기간 질의만 실패했을 때(지금 결과는 그린다). */
  readonly previousError: unknown;
}

type ValueLabeler = (field: string, value: unknown) => string;

export function StatsPage() {
  // 기간은 검색 화면과 공유한다(P1). 공유 값이 없으면 기본 기간이다.
  const [timeRange, setTimeRange] = useState<TimeRange>(
    () => readContext()?.timeRange ?? resolveQuickRange(DEFAULT_RANGE_SECONDS, 'event_time'),
  );
  useEffect(() => {
    // 통계는 범위(장비·모듈)를 고르지 않는다. 검색이 고른 범위는 그대로 두고 기간만 바꾼다.
    writeContext({ timeRange, scope: readContext()?.scope ?? EMPTY_SCOPE });
  }, [timeRange]);
  const engineTools = useMemo(() => engineToolsEnabled(), []);
  const [engine, setEngine] = useState<EngineSelection>('clickhouse');
  const [form, setForm] = useState<BuilderForm>(DEFAULT_BUILDER);
  const [dsl, setDsl] = useState('');
  const [exampleIr, setExampleIr] = useState<{ readonly id: string; readonly ir: Readonly<Record<string, unknown>> } | null>(null);
  /** 검색 화면과 같은 이유로 기본은 꺼둔다 (SearchPage의 같은 상태 설명 참고). */
  const [useExampleRange, setUseExampleRange] = useState(false);
  const [formError, setFormError] = useState<string | null>(null);
  const catalog = useCatalog();
  const directory = useDeviceDirectory();

  const labeler = useCallback<ValueLabeler>(
    (field, value) => {
      if (value === null || value === undefined || value === '') return '(값 없음)';
      if (field === 'device_id') {
        const device = directory.devices.get(Number(value));
        if (device !== undefined) return device.name;
      }
      const descriptor = catalog.fieldsByName.get(field);
      const dictionary = descriptor?.label_dictionary == null ? undefined : catalog.dictionaries.get(descriptor.label_dictionary);
      const label = labelOf(dictionary, value);
      return sanitizeCell(label ?? String(value)) ?? String(value);
    },
    [catalog, directory],
  );

  const run = useRequest(
    useCallback(async (signal: AbortSignal, job: { readonly body: StatsRequest; readonly previousBody: StatsRequest | null; readonly meta: Omit<RunResult, 'current' | 'previous' | 'previousError'> }) => {
      // 두 기간을 함께 묻는다. 지난 기간이 실패해도 지금 결과는 그린다(칸마다 따로 실패, core-flow §3).
      const [current, previous] = await Promise.allSettled([
        queryStats(job.body, { signal }),
        job.previousBody === null ? Promise.resolve(null) : queryStats(job.previousBody, { signal }),
      ]);
      if (current.status === 'rejected') throw current.reason;
      return {
        ...job.meta,
        current: current.value,
        previous: previous.status === 'fulfilled' ? previous.value : null,
        previousError: previous.status === 'rejected' ? previous.reason : null,
      } satisfies RunResult;
    }, []),
  );
  const example = useRequest(useCallback((signal: AbortSignal, body: StatsRequest) => queryStats(body, { signal }), []));
  const compare = useRequest(
    useCallback((signal: AbortSignal, body: Parameters<typeof compareEngines>[0]) => compareEngines(body, { signal }), []),
  );

  const onSubmit = useCallback(() => {
    compare.reset();
    if (exampleIr !== null) {
      const body = { ir: useExampleRange ? exampleIr.ir : withTimeRange(exampleIr.ir, timeRange) } as StatsRequest;
      setFormError(null);
      if (engine === 'compare') void compare.run({ kind: 'stats', engines: [...KNOWN_ENGINES], request: body as Record<string, unknown>, compare_mode: 'rows' });
      else void example.run({ ...body, engine } as StatsRequest);
      return;
    }
    let body: StatsRequest;
    let previousBody: StatsRequest | null = null;
    const previousRange = form.compare ? previousTimeRange(timeRange) : null;
    try {
      const condition = dsl.trim().length > 0 ? { dsl } : {};
      body = { time_range: timeRange, aggregation: toAggregation(form, timeRange), ...condition } as StatsRequest;
      if (previousRange !== null) {
        // 앞 기간의 간격·버킷은 같은 규칙으로 다시 푼다(길이가 다른 달력 달도 버킷 수가 맞게).
        previousBody = { time_range: previousRange, aggregation: toAggregation(form, previousRange, { comparison: true }), ...condition } as StatsRequest;
      }
      setFormError(null);
    } catch (cause) {
      // 칸을 못 채운 요청은 보내지 않는다. 이유를 숨기지 않는다.
      setFormError(cause instanceof Error ? cause.message : String(cause));
      return;
    }
    if (engine === 'compare') {
      void compare.run({ kind: 'stats', engines: [...KNOWN_ENGINES], request: body as Record<string, unknown>, compare_mode: 'rows' });
      return;
    }
    example.reset();
    void run.run({
      body: { ...body, engine } as StatsRequest,
      previousBody: previousBody === null ? null : ({ ...previousBody, engine } as StatsRequest),
      meta: { form, range: timeRange, previousRange, dsl },
    });
  }, [exampleIr, useExampleRange, timeRange, form, dsl, engine, run, example, compare]);

  const pending = run.pending || compare.pending || example.pending;
  const errors = [run.error, example.error, compare.error].filter((error) => error !== null);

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
                  value={dsl}
                  onChange={setDsl}
                  onSubmit={onSubmit}
                  maxLength={8192}
                  label="조건 (선택)"
                  placeholder="조건 없이 전체 — 예: category = threat"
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
          {errors.map((error, at) => (
            <ProblemView key={at} error={error} dsl={dsl} />
          ))}
        </>
      }
    >
      <PageTools>
        {engineTools && (
          // SS-D24: 엔진 고르기·비교는 개발 빌드(또는 VITE_ENGINE_TOOLS=1)에서만.
          <>
            <SegmentedControl
              ariaLabel="엔진 선택"
              value={engine}
              options={ENGINE_SELECTIONS.map((value) => ({ value, label: engineSelectionLabel(value) }))}
              onChange={setEngine}
            />
            <span className="page-tools__sep" aria-hidden="true" />
          </>
        )}
        <PopoverButton label="예제 질의" icon="folder-open" panelLabel="예제 질의 (Q2·Q7~Q11)" align="end" width={320}>
          {(close) => (
            <StatsExamples
              activeId={exampleIr?.id ?? null}
              onLoad={(picked) => {
                setExampleIr({ id: picked.id, ir: picked.ir });
                const span = exampleSpanSeconds(picked);
                if (span !== null) setTimeRange((current) => resolveQuickRange(span, current.field));
                close();
              }}
            />
          )}
        </PopoverButton>
      </PageTools>

      <Card
        title="통계 만들기"
        meta={exampleIr === null ? `추천 그림: ${CHART_LABEL[recommendChart(form)]}` : undefined}
        hint="무엇을 · 무엇별로(0~2개) · 시간으로 나눌지 고르면 차트를 추천한다. 무엇별로가 없으면 숫자 타일, 하나면 막대, 둘이면 교차표, 시간으로 나누면 선이다. 조건은 비워도 된다. 값을 누르면 그 값의 로그 검색으로 간다."
      >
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
                <input type="checkbox" checked={useExampleRange} onChange={(event) => setUseExampleRange(event.target.checked)} />
                <span>예제에 적힌 절대 시간 범위를 쓴다 (고정 시각이라 지금은 비어 있을 수 있다)</span>
              </label>
              <pre className="ds-code-block">{JSON.stringify(exampleIr.ir, null, 2)}</pre>
            </div>
          ) : (
            <BuilderControls form={form} onChange={setForm} fields={catalog.fields} />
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
      ) : exampleIr !== null ? (
        <ExampleResult response={example.data} pending={example.pending} />
      ) : run.pending && run.data === null ? (
        <div className="ds-g12">
          <Card span={7} title="차트">
            <Skeleton block label="집계 결과를 불러오는 중" />
          </Card>
          <Card span={5} spanMd={12} title="결과 표">
            <Skeleton lines={6} label="집계 표를 불러오는 중" />
          </Card>
        </div>
      ) : run.data === null ? (
        <Card title="결과">
          <EmptyState icon="chart-column" title="아직 집계하지 않았다" detail="위에서 고르고 집계 실행을 누른다. 자주 쓰는 통계를 누르면 바로 채워진다." />
        </Card>
      ) : (
        <BuilderResult result={run.data} labeler={labeler} />
      )}
    </Page>
  );
}

function StatsExamples({ onLoad, activeId }: { readonly onLoad: (example: IrExample) => void; readonly activeId: string | null }) {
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

// ------------------------------------------------------------------ 고르기

function fieldOptionLabel(field: FieldDescriptor): string {
  const label = fieldLabel(field.name);
  const extra = label !== field.name ? label : (field.description ?? '');
  return extra.length > 0 ? `${field.name} · ${extra}` : field.name;
}

/** 필드 고르개: 목록에서 고르거나 이름을 바로 친다(장비 고유 필드도 받는다 — 필드 목록을 못 읽어도 쓸 수 있게). */
function FieldPicker({ id, label, value, onChange, fields, placeholder }: { readonly id: string; readonly label: string; readonly value: string; readonly onChange: (value: string) => void; readonly fields: readonly FieldDescriptor[]; readonly placeholder: string }) {
  return (
    <Field label={label}>
      <input className="ds-input stats-field" list={`${id}-list`} value={value} placeholder={placeholder} spellCheck={false} maxLength={128} onChange={(event) => onChange(event.target.value.trim())} />
      <datalist id={`${id}-list`}>
        {fields.map((field) => (
          <option key={field.name} value={field.name}>
            {fieldOptionLabel(field)}
          </option>
        ))}
      </datalist>
    </Field>
  );
}

function BuilderControls({ form, onChange, fields }: { readonly form: BuilderForm; readonly onChange: (next: BuilderForm) => void; readonly fields: readonly FieldDescriptor[] }) {
  const dims = [...form.dimensions, '', ''].slice(0, MAX_DIMENSIONS);
  const dimFields = useMemo(() => dimensionCandidates(fields), [fields]);
  const metricFields = useMemo(() => metricFieldCandidates(fields, form.op), [fields, form.op]);
  const setDim = (index: number, value: string): void => {
    const next = [...dims];
    next[index] = value;
    // 빈 칸도 자리를 지킨다(기준 1을 비워도 기준 2가 기준 1로 당겨지지 않게). 보낼 때 `dimensionsOf`가 빈 칸을 뺀다.
    onChange({ ...form, dimensions: next });
  };
  const unavailable = opUnavailable(form.op, form);
  return (
    <div className="stats-builder">
      <div className="stats-controls">
        <fieldset className="stats-group">
          <legend>무엇을</legend>
          <Field label="지표">
            <select className="ds-select" value={form.op} onChange={(event) => onChange({ ...form, op: event.target.value as MetricOp })}>
              {METRIC_OPS.map((op) => {
                const reason = opUnavailable(op.value, form);
                return (
                  <option key={op.value} value={op.value} disabled={reason !== null && op.value !== form.op} title={reason ?? undefined}>
                    {op.label}
                  </option>
                );
              })}
            </select>
          </Field>
          {form.op !== 'count' && (
            <FieldPicker id="stats-metric" label="대상 필드" value={form.metricField} onChange={(metricField) => onChange({ ...form, metricField })} fields={metricFields} placeholder={form.op === 'distinct_count' ? 'src_ip' : 'bytes'} />
          )}
        </fieldset>
        <fieldset className="stats-group">
          <legend>무엇별로 (0~{MAX_DIMENSIONS}개)</legend>
          {dims.map((value, index) => (
            <FieldPicker key={index} id={`stats-dim-${index}`} label={`기준 ${index + 1}`} value={value} onChange={(next) => setDim(index, next)} fields={dimFields} placeholder={index === 0 ? '없으면 전체 하나' : '없음'} />
          ))}
        </fieldset>
        <fieldset className="stats-group">
          <legend>어떻게 나눠</legend>
          <Field label="시간으로 나눔">
            <select
              className="ds-select"
              value={form.split ?? 'none'}
              onChange={(event) => onChange({ ...form, split: event.target.value === 'none' ? null : (event.target.value as SplitInterval) })}
            >
              <option value="none">나누지 않음</option>
              {SPLIT_INTERVALS.map((interval) => (
                <option key={interval} value={interval}>
                  {interval === 'auto' ? '시간 — 간격 자동' : `시간 — ${interval}`}
                </option>
              ))}
            </select>
          </Field>
          {(dimensionsOf(form).length > 0) && (
            <Field label="상위">
              <input className="ds-input stats-limit" type="number" min={1} max={100} value={form.limit} onChange={(event) => onChange({ ...form, limit: clampLimit(Number(event.target.value)) })} />
            </Field>
          )}
        </fieldset>
        <label className="stats-check stats-compare">
          <input type="checkbox" checked={form.compare} onChange={(event) => onChange({ ...form, compare: event.target.checked })} />
          <span>지난 기간 대비</span>
        </label>
      </div>
      {unavailable !== null && <p className="ds-text-muted stats-note">{unavailable}</p>}
      <div className="stats-presets" role="group" aria-label="자주 쓰는 통계">
        <span className="ds-text-muted">자주 쓰는 통계</span>
        {BUILDER_PRESETS.map((preset) => (
          <button key={preset.id} type="button" className="ds-chip stats-preset" onClick={() => onChange({ ...form, ...preset.form, metricField: preset.form.op === 'count' ? '' : form.metricField })}>
            {preset.label}
          </button>
        ))}
      </div>
    </div>
  );
}

// ------------------------------------------------------------------ 결과

function ExampleResult({ response, pending }: { readonly response: StatsResponse | null; readonly pending: boolean }) {
  if (response === null) {
    return <Card title="결과">{pending ? <Skeleton lines={6} label="집계 표를 불러오는 중" /> : <EmptyState icon="chart-column" title="아직 집계하지 않았다" detail="집계 실행을 누른다." />}</Card>;
  }
  const { columns, rows } = response.result;
  return (
    <Card title="결과 표" meta={`${formatNumber(rows.length)}행`}>
      <div className="stats-meta">
        <QueryMetaBar meta={response.meta} showRollup />
      </div>
      <div className="stats-table">
        <ExampleTable columns={columns} rows={rows} />
      </div>
    </Card>
  );
}

/**
 * 통계 결과 표의 열 동작(정렬·옮기기·너비·고정·열 보이기). 결과는 server가 준 상위 N행이다 — 받은 것만 거르면 틀린 답이라
 * 열 거르기는 끈다. 묶기도 두지 않는다(차원이 이미 묶음이다). 열은 질의마다 바뀐다(`useTableColumns`가 새 열을 뒤에 붙인다).
 */
const STATS_TABLE = { filterable: false } as const;

function ExampleTable({ columns, rows }: { readonly columns: StatsResponse['result']['columns']; readonly rows: StatsResponse['result']['rows'] }) {
  const all = useMemo<readonly TableColumn[]>(
    () => columns.map((column) => ({ key: column.name, label: column.approximate === true ? `${column.name} (근사)` : column.name, numeric: column.role === 'metric' })),
    [columns],
  );
  const cols = useTableColumns('stats-example', all, STATS_TABLE);
  return (
    <DataTable
      label="결과 표"
      columns={cols.columns}
      sort={cols.sort}
      onSortChange={cols.onSortChange}
      onReorder={cols.onReorder}
      control={cols.control}
      rows={rows.map((row, at) => ({ key: `row-${at}`, values: Object.fromEntries(columns.map((column, index) => [column.name, row[index] ?? null])) }))}
      empty={<EmptyState title="집계 결과가 비었다" detail="조건에 맞는 로그가 없다." />}
    />
  );
}

function rowLabel(row: Pick<ResultRow, 'dims'>, labeler: ValueLabeler): string {
  return row.dims.length === 0 ? '전체' : row.dims.map((dim) => labeler(dim.field, dim.value)).join(' / ');
}

/** 검색 조건 칩에 실을 수 있는 값. 객체·배열은 필드 값이 아니라서 싣지 않는다. */
function chipValue(value: unknown): string | number | boolean | null | undefined {
  if (value === null) return null;
  if (typeof value === 'string' || typeof value === 'boolean') return value;
  if (typeof value === 'number' && Number.isFinite(value)) return value;
  return undefined;
}

function searchFor(result: RunResult, dims: ResultRow['dims'], range: TimeRange = result.range): string {
  const conditions = dims.flatMap((dim) => {
    const value = chipValue(dim.value);
    return value === undefined ? [] : [{ field: dim.field, value }];
  });
  return drilldownHash({ timeRange: range, conditions, dsl: result.dsl });
}

function go(href: string): void {
  globalThis.location.hash = href.startsWith('#') ? href.slice(1) : href;
}

function BuilderResult({ result, labeler }: { readonly result: RunResult; readonly labeler: ValueLabeler }) {
  const { form } = result;
  const shaped = useMemo(() => shapeResult(result.current, form, result.range), [result, form]);
  const previous = useMemo(
    () => (result.previous === null || result.previousRange === null ? null : shapeResult(result.previous, form, result.previousRange)),
    [result, form],
  );
  const previousFull = previous !== null && shaped.dimensionNames.length > 0 && previous.rows.length >= comparisonLimit(form);
  const changes = useMemo(() => (previous === null ? new Map<string, RowChange>() : compareRows(shaped.rows, previous.rows, previousFull)), [shaped, previous, previousFull]);
  const metricName = form.op === 'count' ? '건수' : `${opLabel(form.op)}(${form.metricField})`;
  const comparing = result.previousRange !== null;
  const basis = comparing ? '지난 기간 대비' : '';

  const tiles = <ResultTiles shaped={shaped} previous={previous} changes={changes} form={form} metricName={metricName} comparing={comparing} labeler={labeler} result={result} />;
  const meta = (
    <div className="stats-meta">
      <QueryMetaBar meta={result.current.meta} showRollup />
      {comparing && result.previousRange !== null && (
        <span className="ds-text-muted stats-basis">
          {basis}: {formatRange(result.previousRange)}
          {result.previousError !== null && ' · 지난 기간을 읽지 못했다'}
        </span>
      )}
    </div>
  );

  if (shaped.chart === 'tile') {
    return (
      <>
        {tiles}
        <Card title="질의 근거">{meta}</Card>
      </>
    );
  }

  return (
    <>
      {tiles}
      <div className="ds-g12">
        <Card span={7} title={`${metricName} — ${CHART_LABEL[shaped.chart]}`} hint="막대·칸·버킷을 누르면 그 값의 로그 검색으로 간다.">
          <ResultChart shaped={shaped} previous={previous} result={result} labeler={labeler} metricName={metricName} />
        </Card>
        <Card span={5} spanMd={12} title="결과 표" meta={`${formatNumber(shaped.rows.length)}행`}>
          {meta}
          <ResultTable shaped={shaped} changes={changes} comparing={comparing} result={result} labeler={labeler} metricName={metricName} />
        </Card>
      </div>
    </>
  );
}

function formatRange(range: TimeRange): string {
  const fmt = (iso: string) => new Date(iso).toLocaleString('ko-KR', { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false });
  return `${fmt(range.from)} → ${fmt(range.to)}`;
}

function ResultTiles({ shaped, previous, changes, form, metricName, comparing, labeler, result }: { readonly shaped: Shaped; readonly previous: Shaped | null; readonly changes: ReadonlyMap<string, RowChange>; readonly form: BuilderForm; readonly metricName: string; readonly comparing: boolean; readonly labeler: ValueLabeler; readonly result: RunResult }) {
  const dimCount = shaped.dimensionNames.length;
  const spark = shaped.series.length === 1 ? (shaped.series[0]?.values ?? null) : null;
  const total = dimCount === 0 ? shaped.total : sumRows(form.op, shaped.rows);
  // 지난 기간은 더 넓게 물었다(비교용). 합은 같은 개수(지금 표에 보인 수)의 상위끼리 비교한다.
  const previousTotal = previous === null ? null : dimCount === 0 ? previous.total : sumRows(form.op, previous.rows.slice(0, shaped.rows.length));
  const rise = comparing ? biggestRise(shaped.rows, changes) : null;
  const top = shaped.rows[0];
  const sameAsTop = rise !== null && top !== undefined && rise.row.key === top.key;
  const format = (value: number) => formatNumber(value);
  return (
    <section className="ds-g12 stats-tiles" aria-label="결과 요약">
      <Card span={dimCount === 0 ? 6 : 3} spanMd={6} title={dimCount === 0 ? metricName : `${metricName} — 상위 ${formatNumber(shaped.rows.length)}개 합`}>
        <StatCompare
          caption={dimCount === 0 ? metricName : '지난 기간도 같은 개수의 상위를 더했다'}
          value={total}
          delta={comparing ? deltaBadge(total, previousTotal, 'count', undefined, '지난 기간 대비') : null}
          spark={dimCount === 0 ? spark : null}
          href={searchFor(result, [])}
          hrefLabel="이 기간 로그"
        />
      </Card>
      {comparing && (
        <Card span={dimCount === 0 ? 6 : 3} spanMd={6} title="지난 기간">
          <StatCompare caption={result.previousRange === null ? '' : formatRange(result.previousRange)} value={previousTotal} spark={dimCount === 0 && previous !== null && previous.series.length === 1 ? (previous.series[0]?.values ?? null) : null} href={result.previousRange === null ? undefined : searchFor(result, [], result.previousRange)} hrefLabel="그 기간 로그" />
        </Card>
      )}
      {dimCount > 0 && top !== undefined && sameAsTop && rise !== null ? (
        // 1위가 곧 가장 많이 늘어난 항목이면 타일 하나로 — 같은 값을 두 번 그리지 않는다.
        <Card span={6} spanMd={12} title="가장 큰 항목 · 가장 많이 늘어남">
          <StatTile label={rowLabel(top, labeler)} value={top.value === null ? null : format(top.value)} tone="warning" toneLabel={rise.change.fresh ? '신규' : '증가'} delta={changeText(rise.change, format)} href={searchFor(result, top.dims)} hrefLabel="그 값의 로그" />
        </Card>
      ) : (
        <>
          {dimCount > 0 && top !== undefined && (
            <Card span={3} spanMd={6} title="가장 큰 항목">
              <StatTile label={rowLabel(top, labeler)} value={top.value === null ? null : format(top.value)} delta={comparing ? changeText(changes.get(top.key), format) : undefined} href={searchFor(result, top.dims)} hrefLabel="그 값의 로그" />
            </Card>
          )}
          {dimCount > 0 && comparing && (
            <Card span={3} spanMd={6} title="가장 많이 늘어남">
              {rise === null ? (
                <StatTile label="늘어난 항목" value="없음" />
              ) : (
                <StatTile label={rowLabel(rise.row, labeler)} value={rise.row.value === null ? null : format(rise.row.value)} tone="warning" toneLabel={rise.change.fresh ? '신규' : '증가'} delta={changeText(rise.change, format)} href={searchFor(result, rise.row.dims)} hrefLabel="그 값의 로그" />
              )}
            </Card>
          )}
        </>
      )}
    </section>
  );
}

function ResultChart({ shaped, previous, result, labeler, metricName }: { readonly shaped: Shaped; readonly previous: Shaped | null; readonly result: RunResult; readonly labeler: ValueLabeler; readonly metricName: string }) {
  if (shaped.rows.length === 0) return <EmptyState title="그릴 값이 없다" detail="조건에 맞는 로그가 없다." />;
  if (shaped.chart === 'bar') {
    const byKey = new Map(shaped.rows.map((row) => [row.key, row] as const));
    return (
      <CategoryBarChart
        label={metricName}
        orientation="horizontal"
        categories={shaped.rows.map((row) => ({ key: row.key, label: rowLabel(row, labeler), values: [row.value] }))}
        series={[{ key: 'value', label: metricName, color: SERIES_COLOR_VARS[0] }]}
        onPick={(key) => {
          const row = byKey.get(key);
          if (row !== undefined) go(searchFor(result, row.dims));
        }}
      />
    );
  }
  if (shaped.chart === 'matrix') return <CrossMatrix shaped={shaped} result={result} labeler={labeler} metricName={metricName} />;
  // 선: 계열이 많으면 앞 8개만(나머지는 표). 차원이 없으면 지난 기간을 옅은 점선으로 겹친다.
  const lines = shaped.series.slice(0, MAX_LINES);
  const ghost = shaped.dimensionNames.length === 0 && previous !== null && previous.series.length === 1 ? previous.series[0] : undefined;
  return (
    <>
      <TimeSeriesChart
        mode="line"
        label={metricName}
        bucketsMs={shaped.bucketsMs}
        bucketSpanMs={shaped.bucketSpanMs}
        height={300}
        series={lines.map((entry, index) => ({
          key: entry.key || 'value',
          label: entry.dims.length === 0 ? metricName : rowLabel(entry, labeler),
          color: SERIES_COLOR_VARS[index % SERIES_COLOR_VARS.length] ?? OTHER_COLOR,
          values: entry.values,
          ...(index >= SERIES_COLOR_VARS.length ? { muted: true } : {}),
        }))}
        ghosts={ghost === undefined ? [] : [{ label: '지난 기간', values: shaped.bucketsMs.map((_, index) => ghost.values[index] ?? null) }]}
        onPick={(index, seriesKey) => {
          const at = shaped.bucketsMs[index];
          if (at === undefined) return;
          const entry = lines.find((candidate) => (candidate.key || 'value') === seriesKey);
          const range: TimeRange = { ...result.range, from: new Date(at).toISOString(), to: new Date(at + shaped.bucketSpanMs).toISOString() };
          go(searchFor(result, entry?.dims ?? [], range));
        }}
      />
      {shaped.series.length > MAX_LINES && <p className="ds-card__hint">계열이 {shaped.series.length}개다. 앞 {MAX_LINES}개만 그렸다 — 나머지는 표에서 본다.</p>}
    </>
  );
}

function CrossMatrix({ shaped, result, labeler, metricName }: { readonly shaped: Shaped; readonly result: RunResult; readonly labeler: ValueLabeler; readonly metricName: string }) {
  const [yName, xName] = shaped.dimensionNames;
  // 축마다 합이 큰 값부터 12개.
  const axis = (at: 0 | 1) => {
    const sums = new Map<string, { value: unknown; sum: number }>();
    for (const row of shaped.rows) {
      const dim = row.dims[at];
      if (dim === undefined) continue;
      const key = String(dim.value ?? '');
      const entry = sums.get(key) ?? { value: dim.value, sum: 0 };
      entry.sum += row.value ?? 0;
      sums.set(key, entry);
    }
    return [...sums.entries()].sort((a, b) => b[1].sum - a[1].sum).slice(0, MATRIX_AXIS_MAX).map(([key, entry]) => ({ key, value: entry.value, label: labeler(at === 0 ? (yName ?? '') : (xName ?? ''), entry.value) }));
  };
  const ys = axis(0);
  const xs = axis(1);
  const values = new Map<string, number>();
  for (const row of shaped.rows) {
    const y = String(row.dims[0]?.value ?? '');
    const x = String(row.dims[1]?.value ?? '');
    if (row.value !== null) values.set(`${x}\u001f${y}`, row.value);
  }
  return (
    <HeatMatrix
      xs={xs.map((entry) => ({ key: entry.key, label: entry.label }))}
      ys={ys.map((entry) => ({ key: entry.key, label: entry.label }))}
      values={values}
      xTitle={fieldLabel(xName ?? '')}
      yTitle={fieldLabel(yName ?? '')}
      label={metricName}
      onPick={(xKey, yKey) => {
        const x = xs.find((entry) => entry.key === xKey);
        const y = ys.find((entry) => entry.key === yKey);
        if (x === undefined || y === undefined) return;
        go(searchFor(result, [{ field: yName ?? '', value: y.value }, { field: xName ?? '', value: x.value }]));
      }}
    />
  );
}

function ResultTable({ shaped, changes, comparing, result, labeler, metricName }: { readonly shaped: Shaped; readonly changes: ReadonlyMap<string, RowChange>; readonly comparing: boolean; readonly result: RunResult; readonly labeler: ValueLabeler; readonly metricName: string }) {
  const format = (value: number) => formatNumber(value);
  const dimensionKey = shaped.dimensionNames.join('|');
  const all = useMemo<readonly TableColumn[]>(
    () => [
      ...shaped.dimensionNames.map((name) => ({ key: `d:${name}`, label: fieldLabel(name) === name ? name : `${fieldLabel(name)} (${name})` })),
      { key: 'value', label: metricName, numeric: true, sortBy: 'value_n' },
      ...(comparing ? [{ key: 'previous', label: '지난 기간', numeric: true, sortBy: 'previous_n' }, { key: 'change', label: '증감', numeric: true, sortBy: 'change_n' }] : []),
    ],
    // eslint-disable-next-line react-hooks/exhaustive-deps -- 차원 이름 목록이 같으면 같은 열이다.
    [dimensionKey, metricName, comparing],
  );
  const cols = useTableColumns('stats-result', all, STATS_TABLE);
  const byKey = new Map(shaped.rows.map((row) => [row.key, row] as const));
  const rows: TableRow[] = shaped.rows.map((row) => {
    const change = changes.get(row.key);
    return {
      key: row.key || 'total',
      values: {
        ...Object.fromEntries(row.dims.map((dim) => [`d:${dim.field}`, labeler(dim.field, dim.value)])),
        value: row.value === null ? null : format(row.value),
        value_n: row.value,
        ...(comparing ? { previous: change?.previous == null ? null : format(change.previous), previous_n: change?.previous ?? null, change: changeText(change, format), change_n: change?.delta ?? null } : {}),
      },
    };
  });
  return (
    <div className="stats-table">
      <DataTable
        label="결과 표"
        columns={cols.columns}
        sort={cols.sort}
        onSortChange={cols.onSortChange}
        onReorder={cols.onReorder}
        control={cols.control}
        rows={rows}
        rowLink={(row) => {
          const found = byKey.get(row.key === 'total' ? '' : row.key);
          return found === undefined ? null : { href: searchFor(result, found.dims), label: '근거 로그' };
        }}
        empty={<EmptyState title="집계 결과가 비었다" detail="조건에 맞는 로그가 없다." />}
      />
    </div>
  );
}
