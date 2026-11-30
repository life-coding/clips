/**
 * 화면 2. 로그 검색 (`/search`) — J1 산출물 §화면 2.
 *
 * - 질의는 두 가지로 보낸다: 사용자가 쓴 **DSL**(`SearchRequestDsl`)과 예제의 **IR**
 *   (`SearchRequestIr`). 명세가 `oneOf`이므로 섞어 보내지 않는다.
 * - 시간 범위는 **필수**다. 상대 범위는 누른 시점에 절대 시각으로 풀린다.
 * - 엔진은 `clickhouse`·`lucene`·`양쪽 비교`. 비교는 `POST /api/v1/query/compare`를 쓴다.
 * - 응답 시간·스캔 행 수·사용한 엔진을 **결과 위에 항상** 표시한다.
 * - 파싱 오류는 서버가 준 열 위치와 이유를 그대로 보여준다.
 */
import { useCallback, useEffect, useMemo, useState } from 'react';
import {
  ENGINE_SELECTIONS,
  KNOWN_ENGINES,
  compareEngines,
  engineLabel,
  engineSelectionLabel,
  exampleSpanSeconds,
  examplesOfKind,
  formatNumber,
  listLogFields,
  searchLogs,
  withTimeRange,
  withoutCursor,
  type CompareResponse,
  type EngineSelection,
  type FieldDescriptor,
  type IrExample,
  type SearchRequest,
  type SearchResponse,
  type TimeRange,
} from '@web/api-client';
import {
  Button,
  Card,
  DataTable,
  EmptyState,
  Field,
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

/** 기본 시간 범위. 처음 열면 최근 1시간을 본다 (Q1). */
const DEFAULT_RANGE_SECONDS = 3600;

/** 결과 표에 기본으로 세울 컬럼. `GET /api/v1/logs/fields`가 오면 그 목록에서 고른다. */
const DEFAULT_COLUMNS = [
  'event_time',
  'device_id',
  'category',
  'action',
  'src_ip',
  'dst_ip',
  'dst_port',
  'bytes',
] as const;

/** 한 번에 받을 행 수. data-query.yaml의 `limit` 범위 안이다. */
const PAGE_SIZE = 100;

interface SearchSource {
  /** `ir`가 있으면 IR 요청, 없으면 DSL 요청이다. 둘을 섞지 않는다. */
  readonly ir: Readonly<Record<string, unknown>> | null;
  readonly dsl: string;
  /** 어느 예제에서 왔는지. 화면에 출처로 보여준다. */
  readonly exampleId: string | null;
}

export function SearchPage() {
  const [timeRange, setTimeRange] = useState<TimeRange>(() =>
    resolveQuickRange(DEFAULT_RANGE_SECONDS, 'event_time'),
  );
  const [engine, setEngine] = useState<EngineSelection>('clickhouse');
  const [source, setSource] = useState<SearchSource>({ ir: null, dsl: '', exampleId: null });
  /**
   * 예제에 적힌 절대 시간 범위를 그대로 쓸지.
   *
   * **기본은 꺼둔다.** 예제의 시각은 `2026-11-30` 전후로 고정돼 있어서 지금 돌리면 데이터가
   * 있는 구간을 벗어난다. 대신 예제를 실을 때 **기간 길이**를 지금 기준으로 다시 풀어서
   * 화면의 시간 범위에 넣는다 — 예제의 의도(1시간/24시간/7일/30일)는 그대로 지켜진다.
   */
  const [useExampleRange, setUseExampleRange] = useState(false);
  const [columns, setColumns] = useState<readonly string[]>(DEFAULT_COLUMNS);
  const [cursors, setCursors] = useState<readonly string[]>([]);

  const fields = useRequest(
    useCallback(
      (signal: AbortSignal) => listLogFields({ limit: 1000 }, { signal }),
      [],
    ),
  );
  useEffect(() => {
    // 필드 목록은 컬럼 선택의 원천이다. 실패하면 기본 컬럼으로 돈다 — 오류는 화면에 남긴다.
    void fields.run();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const search = useRequest(
    useCallback(
      (signal: AbortSignal, body: SearchRequest) => searchLogs(body, { signal }),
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

  const buildRequest = useCallback(
    (cursor: string | null): SearchRequest => {
      if (source.ir !== null) {
        // 예제 IR. 시간 범위만 화면 값으로 바꿀 수 있고, 커서는 응답의 next_cursor로 넣는다.
        const base = useExampleRange ? source.ir : withTimeRange(source.ir, timeRange);
        const withPage =
          cursor === null ? withoutCursor(base) : { ...withoutCursor(base), page: { cursor } };
        return { ir: withPage };
      }
      return {
        dsl: source.dsl,
        time_range: timeRange,
        limit: PAGE_SIZE,
        ...(cursor === null ? {} : { cursor }),
        ...(columns.length > 0 ? { fields: [...columns] } : {}),
      };
    },
    [source, timeRange, useExampleRange, columns],
  );

  const runSearch = useCallback(
    (cursor: string | null) => {
      const body = buildRequest(cursor);
      if (engine === 'compare') {
        compare.reset();
        void compare.run({
          kind: 'search',
          // 본문의 engine은 무시된다. 엔진은 engines가 정한다 (data-query.yaml).
          engines: [...KNOWN_ENGINES],
          request: body as Record<string, unknown>,
          compare_mode: 'rows',
        });
        return;
      }
      compare.reset();
      void search.run({ ...body, engine } as SearchRequest);
    },
    [buildRequest, engine, search, compare],
  );

  const onSubmit = useCallback(() => {
    setCursors([]);
    runSearch(null);
  }, [runSearch]);

  const onNextPage = useCallback(() => {
    const next = search.data?.page.next_cursor;
    if (next == null) return;
    setCursors((current) => [...current, next]);
    runSearch(next);
  }, [search.data, runSearch]);

  const onPrevPage = useCallback(() => {
    const trimmed = cursors.slice(0, -1);
    setCursors(trimmed);
    runSearch(trimmed.at(-1) ?? null);
  }, [cursors, runSearch]);

  const loadExample = useCallback((example: IrExample) => {
    setSource({ ir: example.ir, dsl: '', exampleId: example.id });
    setCursors([]);
    // 예제가 보는 기간의 길이를 지금 기준으로 다시 푼다.
    const span = exampleSpanSeconds(example);
    if (span !== null) {
      setTimeRange((current) => resolveQuickRange(span, current.field));
    }
  }, []);

  const availableFields = fields.data?.fields ?? [];

  return (
    <>
      <Card
        title="질의"
        hint="DSL은 필터 조건만 담는다. 시간 범위·정렬·페이징은 따로 보낸다 (data-query.yaml SearchRequestDsl)."
      >
        <QueryExamples onLoad={loadExample} activeId={source.exampleId} />

        {source.ir === null ? (
          <Field
            label="검색 DSL"
            hint="빈 문자열은 조건 없음이다. 문법은 H1이 정한다 — 목 서버는 `필드 연산 값`을 AND/OR로 이은 것만 받는다."
          >
            <textarea
              className="ds-textarea"
              value={source.dsl}
              spellCheck={false}
              placeholder="action = deny AND dst_port = 445"
              onChange={(event) =>
                setSource({ ir: null, dsl: event.target.value, exampleId: null })
              }
            />
          </Field>
        ) : (
          <IrPreview
            example={source.exampleId}
            ir={source.ir}
            useExampleRange={useExampleRange}
            onToggleRange={setUseExampleRange}
            onClear={() => setSource({ ir: null, dsl: '', exampleId: null })}
          />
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
          <Button onClick={onSubmit} disabled={search.pending || compare.pending}>
            {search.pending || compare.pending ? '실행 중…' : '검색'}
          </Button>
        </div>

        {source.ir === null && (
          <ColumnPicker
            fields={availableFields}
            selected={columns}
            onChange={setColumns}
          />
        )}
      </Card>

      {fields.error !== null && <ProblemView error={fields.error} />}
      {search.error !== null && <ProblemView error={search.error} dsl={source.dsl} />}
      {compare.error !== null && <ProblemView error={compare.error} dsl={source.dsl} />}

      {engine === 'compare' ? (
        <CompareView response={compare.data} />
      ) : (
        <ResultView
          response={search.data}
          columns={columns}
          onNext={onNextPage}
          onPrev={onPrevPage}
          page={cursors.length}
          pending={search.pending}
        />
      )}
    </>
  );
}

function QueryExamples({
  onLoad,
  activeId,
}: {
  readonly onLoad: (example: IrExample) => void;
  readonly activeId: string | null;
}) {
  const examples = useMemo(() => examplesOfKind('search'), []);
  return (
    <Field
      label="예제 질의 (Q1~Q12)"
      hint="spec/ir/examples/search의 IR을 그대로 보낸다. 화면이 IR을 다시 적지 않는다."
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

function IrPreview({
  example,
  ir,
  useExampleRange,
  onToggleRange,
  onClear,
}: {
  readonly example: string | null;
  readonly ir: Readonly<Record<string, unknown>>;
  readonly useExampleRange: boolean;
  readonly onToggleRange: (next: boolean) => void;
  readonly onClear: () => void;
}) {
  const comment = typeof ir['$comment'] === 'string' ? ir['$comment'] : null;
  return (
    <div style={{ marginTop: 'var(--space-3)' }}>
      <div className="ds-row" style={{ justifyContent: 'space-between' }}>
        <StatusBadge tone="neutral" label={`예제 IR: ${example ?? '알 수 없음'}`} />
        <Button variant="secondary" onClick={onClear}>
          DSL 입력으로 바꾸기
        </Button>
      </div>
      {comment !== null && <p className="ds-card__hint">{sanitizeCell(comment)}</p>}
      <label className="ds-row" style={{ gap: 'var(--space-1)', fontSize: 12 }}>
        <input
          type="checkbox"
          checked={useExampleRange}
          onChange={(event) => onToggleRange(event.target.checked)}
        />
        <span>
          예제에 적힌 절대 시간 범위를 쓴다 (2026-11-30 전후로 고정이라 지금은 비어 있을 수
          있다). 끄면 아래에서 고른 범위로 바꿔 보낸다 — 예제를 실을 때 기간 길이를 지금
          기준으로 맞춰 두었다.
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
          margin: 'var(--space-2) 0 0',
        }}
      >
        {JSON.stringify(ir, null, 2)}
      </pre>
    </div>
  );
}

function ColumnPicker({
  fields,
  selected,
  onChange,
}: {
  readonly fields: readonly FieldDescriptor[];
  readonly selected: readonly string[];
  readonly onChange: (next: readonly string[]) => void;
}) {
  if (fields.length === 0) {
    return (
      <p className="ds-card__hint" style={{ marginTop: 'var(--space-3)' }}>
        필드 목록을 받지 못했다. 기본 컬럼으로 검색한다.
      </p>
    );
  }
  const toggle = (name: string): void => {
    onChange(selected.includes(name) ? selected.filter((f) => f !== name) : [...selected, name]);
  };
  return (
    <Field
      label="컬럼 선택"
      hint="GET /api/v1/logs/fields가 돌려준 목록이다. 화면이 필드 이름을 만들어 쓰지 않는다."
    >
      <div
        className="ds-row"
        style={{ gap: 'var(--space-1)', maxHeight: 120, overflow: 'auto' }}
      >
        {fields.map((field) => (
          <label
            key={field.name}
            className="ds-badge"
            style={{ cursor: 'pointer', fontWeight: 400 }}
            title={`${field.type} · ${field.tier}${field.searchable === false ? ' · 조건 불가' : ''}`}
          >
            <input
              type="checkbox"
              checked={selected.includes(field.name)}
              onChange={() => toggle(field.name)}
            />
            {field.name}
          </label>
        ))}
      </div>
    </Field>
  );
}

function ResultView({
  response,
  columns,
  onNext,
  onPrev,
  page,
  pending,
}: {
  readonly response: SearchResponse | null;
  readonly columns: readonly string[];
  readonly onNext: () => void;
  readonly onPrev: () => void;
  readonly page: number;
  readonly pending: boolean;
}) {
  if (response === null) {
    return (
      <EmptyState
        title="아직 검색하지 않았다"
        detail="시간 범위는 필수다. 예제 질의를 누르거나 DSL을 입력하고 검색을 누른다."
      />
    );
  }

  // 응답에 실제로 들어온 필드로 컬럼을 만든다. 투영이 적용돼 일부만 올 수 있다.
  const present = new Set<string>();
  for (const row of response.rows) {
    for (const key of Object.keys(row.fields)) present.add(key);
  }
  const ordered = [...columns.filter((name) => present.has(name))];
  for (const name of present) if (!ordered.includes(name)) ordered.push(name);

  const tableColumns: readonly TableColumn[] = ordered.map((name) => ({
    key: name,
    label: name,
    numeric: response.rows.some((row) => typeof row.fields[name] === 'number'),
  }));

  const rows: readonly TableRow[] = response.rows.map((row, at) => ({
    // 같은 질의의 같은 페이지에서는 순서가 안정적이다. 행 식별자는 명세에 없다.
    key: `${page}-${at}`,
    values: row.fields,
    detail: row.raw === null ? row.fields : { ...row.fields, raw: row.raw },
  }));

  return (
    <Card
      title="결과"
      actions={
        <div className="ds-row" style={{ gap: 'var(--space-1)' }}>
          <Button variant="secondary" onClick={onPrev} disabled={page === 0 || pending}>
            이전
          </Button>
          <Button
            variant="secondary"
            onClick={onNext}
            disabled={!response.page.has_more || pending}
          >
            다음
          </Button>
        </div>
      }
    >
      <QueryMetaBar meta={response.meta} />
      <p className="ds-card__hint" style={{ marginTop: 'var(--space-2)' }}>
        {page + 1}번째 페이지 · {formatNumber(response.rows.length)}행
        {response.page.has_more ? ' · 더 있다' : ' · 마지막 페이지'}
      </p>
      <DataTable
        columns={tableColumns}
        rows={rows}
        empty={
          <EmptyState
            title="조건에 맞는 로그가 없다"
            detail="시간 범위를 넓히거나 조건을 줄여본다."
          />
        }
      />
    </Card>
  );
}

function CompareView({ response }: { readonly response: CompareResponse | null }) {
  if (response === null) {
    return (
      <EmptyState
        title="비교하지 않았다"
        detail={`같은 질의를 ${KNOWN_ENGINES.map(engineLabel).join('·')}에 각각 보내고 응답 시간과 결과 일치 여부를 나란히 본다.`}
      />
    );
  }
  return <CompareResult response={response} />;
}
