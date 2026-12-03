/**
 * 화면 2. 로그 검색 (`/search`) — J2: docs/ui/search.md의 PoC 범위(§5 PoC 열).
 *
 * 배치(§2): 왼쪽에 범위 선택(§3.2)과 필드 패널(§3.3), 가운데에 질의·조건 칩(§3.5)·히스토그램(§3.6)·
 * 결과 표(§3.7), 오른쪽에 행 상세. 작업 탭·피벗·저장 검색·자동완성·이전 기간 비교는 단계 2다.
 *
 * 한 번 실행에 나가는 요청(§4.3 "한 화면이 여는 쿼리 수"):
 * - 문서 목록(`logs/search`) 또는 비교(`query/compare`)
 * - 건수(`stats/query` count) — 결과 위 건수와 팝오버 비율의 분모
 * - 히스토그램(`stats/query` time_series) — 접으면 보내지 않는다
 * - 범위 트리 건수는 **기간·엔진이 바뀔 때만**, 필드 값 Top-N은 **누를 때만**(조건이 같으면 캐시)
 *
 * 검색 상태는 URL 하나에 담긴다(`#/search?s=...`). 새로고침·링크 공유가 그대로 된다.
 */
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  ENGINE_SELECTIONS,
  KNOWN_ENGINES,
  compareEngines,
  engineLabel,
  engineSelectionLabel,
  exampleSpanSeconds,
  examplesOfKind,
  formatNumber,
  getSearchPreset,
  listAllLogFields,
  queryStats,
  searchLogs,
  type AggregationSpec,
  type CompareResponse,
  type FieldDescriptor,
  type IrExample,
  type SearchPreset,
  type SearchRequest,
  type StatsRequest,
  type StatsResponse,
  type TimeRange,
} from '@web/api-client';
import {
  Button,
  Card,
  EmptyState,
  Field,
  MAX_SERIES,
  ProblemView,
  QueryMetaBar,
  SegmentedControl,
  Skeleton,
  StatusBadge,
  TimeRangePicker,
  resolveQuickRange,
  sanitizeCell,
} from '@web/design-system';
import { useRequest } from '../hooks/useRequest.ts';
import { CompareResult } from '../components/CompareResult.tsx';
import {
  MODULE_DICTIONARY,
  buildScopeCounts,
  groupFields,
  scopeParams,
  singleCategory,
  singleModule,
} from '../search/catalog.ts';
import { ConditionChips } from '../search/ConditionChips.tsx';
import { FieldPanel, type OpenField } from '../search/FieldPanel.tsx';
import { FieldValuePopover, TOP_VALUES, type PopoverCache } from '../search/FieldValuePopover.tsx';
import { HistogramCard } from '../search/HistogramCard.tsx';
import { buildHistogram, chooseInterval } from '../search/histogram.ts';
import {
  buildSearchRequest,
  buildStatsRequest,
  combineDsl,
  sourceKey,
  type ChipValue,
  type ConditionChip,
  type QuerySource,
  type SearchScope,
} from '../search/query.ts';
import { DetailPanel, ResultTable } from '../search/ResultTable.tsx';
import { ScopePanel } from '../search/ScopePanel.tsx';
import {
  defaultState,
  hashQuery,
  newChipId,
  parseState,
  serializeState,
  type SearchState,
  type SplitChoice,
} from '../search/state.ts';
import { useCatalog } from '../search/useCatalog.ts';
import { readContext, writeContext } from '../context/console-context.ts';
import '../search/search.css';

/** 기본 시간 범위. 처음 열면 최근 1시간을 본다 (Q1). */
const DEFAULT_RANGE_SECONDS = 3600;

/** 한 번에 받을 행 수. data-query.yaml의 `limit` 범위 안이다. */
const PAGE_SIZE = 100;

/** 프리셋이 오기 전·실패했을 때의 컬럼. 시간 축만 둔다 — 화면이 필드 이름을 지어내지 않는다. */
const FALLBACK_COLUMNS: readonly string[] = ['event_time'];

/**
 * 히스토그램 분할 계열 수 상한(`time_series.limit`). 그리는 것은 상위 3개 + 기타(색 슬롯 4개)지만,
 * "기타"를 정확히 세려면 그보다 많이 받아야 한다. 상한 밖 계열은 응답에 없으므로 그 사실을 표시한다.
 */
const SPLIT_SERIES_LIMIT = 50;

/** 범위 트리 건수 요청의 행 상한. 장비 유형 × 카테고리 × 모듈 조합 수보다 넉넉하다. */
const SCOPE_GROUP_LIMIT = 2000;

/** 이 화면의 해시 경로. shell의 nav와 같다. */
const SEARCH_PATH = '/search';

/**
 * 처음 상태: 링크(URL)가 있으면 그것, 없으면 다른 화면과 공유하는 기간·범위(P1), 그것도 없으면 최근 1시간.
 */
function initialState(): SearchState {
  const parsed = parseState(hashQuery(globalThis.location?.hash ?? ''));
  if (parsed !== null) return parsed;
  const shared = readContext();
  if (shared !== null) return { ...defaultState(shared.timeRange), scope: shared.scope };
  return defaultState(resolveQuickRange(DEFAULT_RANGE_SECONDS, 'event_time'));
}

function findExample(id: string | null): IrExample | null {
  if (id === null) return null;
  return examplesOfKind('search').find((example) => example.id === id) ?? null;
}

/** `count` 집계(1행 1열)의 값. 모르면 `null`. */
function readCount(response: StatsResponse | null): number | null {
  const value = response?.result.rows[0]?.[0];
  return typeof value === 'number' && Number.isFinite(value) ? value : null;
}

function withEngine<T extends SearchRequest | StatsRequest>(request: T, engine: string | undefined): T {
  return engine === undefined ? request : { ...request, engine };
}

export function SearchPage() {
  const catalog = useCatalog();
  const [state, setState] = useState<SearchState>(initialState);
  const [dslDraft, setDslDraft] = useState(state.dsl);
  const [runNonce, setRunNonce] = useState(0);
  const [collapsed, setCollapsed] = useState(false);
  const [cursors, setCursors] = useState<readonly string[]>([]);
  const [selectedRow, setSelectedRow] = useState<number | null>(null);
  const [fieldSearch, setFieldSearch] = useState('');
  const [openField, setOpenField] = useState<OpenField | null>(null);
  const [cancelled, setCancelled] = useState(false);

  // --- URL 상태 --------------------------------------------------------------
  // --- 키보드 -----------------------------------------------------------------
  // `/`는 DSL 칸으로(검색 도구들의 관례), Esc는 행 상세를 닫는다. 입력 중일 때는 가로채지 않는다.
  const dslInput = useRef<HTMLTextAreaElement | null>(null);
  useEffect(() => {
    const onKey = (event: KeyboardEvent): void => {
      const target = event.target as HTMLElement | null;
      const typing =
        target !== null &&
        (target.tagName === 'INPUT' || target.tagName === 'TEXTAREA' || target.tagName === 'SELECT' || target.isContentEditable);
      if (typing || event.ctrlKey || event.metaKey || event.altKey) return;
      if (event.key === '/') {
        event.preventDefault();
        dslInput.current?.focus();
      } else if (event.key === 'Escape') {
        setSelectedRow(null);
      }
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, []);

  const stateRef = useRef(state);
  useEffect(() => {
    stateRef.current = state;
    const next = `#${SEARCH_PATH}?${serializeState(state)}`;
    // hashchange를 일으키지 않고 바꾼다. 검색 상태가 바뀔 때마다 기록을 쌓으면 뒤로 가기가 쓸모없어진다.
    if (globalThis.location.hash !== next) globalThis.history.replaceState(null, '', next);
    // 기간·범위는 다른 화면과 공유한다(P1). 조건(DSL·칩)은 검색에만 의미가 있어 싣지 않는다.
    writeContext({ timeRange: state.timeRange, scope: state.scope });
  }, [state]);
  useEffect(() => {
    // 같은 화면에서 다른 링크를 열면(주소창에 붙여넣기) 그 상태로 바꾼다.
    const onHashChange = (): void => {
      const parsed = parseState(hashQuery(globalThis.location.hash));
      if (parsed !== null && serializeState(parsed) !== serializeState(stateRef.current)) {
        setState(parsed);
        setDslDraft(parsed.dsl);
      }
    };
    window.addEventListener('hashchange', onHashChange);
    return () => window.removeEventListener('hashchange', onHashChange);
  }, []);

  // --- 질의 원천 --------------------------------------------------------------
  const example = findExample(state.exampleId);
  const source: QuerySource = useMemo(
    () =>
      example !== null
        ? { kind: 'ir', ir: example.ir }
        : { kind: 'dsl', dsl: combineDsl(state.dsl, state.scope, state.chips) },
    [example, state.dsl, state.scope, state.chips],
  );
  const engine = state.engine === 'compare' ? undefined : state.engine;
  const queryKey = `${sourceKey(source, state.timeRange)}|${engine ?? ''}`;

  // --- 범위 → 프리셋·필드 -----------------------------------------------------
  const modulesDictionary = catalog.dictionaries.get(MODULE_DICTIONARY);
  const presetParams = scopeParams(state.scope, modulesDictionary);
  const presetKey = JSON.stringify(presetParams);
  const [preset, setPreset] = useState<{ key: string; value: SearchPreset | null; error: unknown } | null>(
    null,
  );
  const [scopedFields, setScopedFields] = useState<{
    key: string;
    value: readonly FieldDescriptor[] | null;
    error: unknown;
  } | null>(null);

  useEffect(() => {
    // 범위 파라미터가 모듈 사전에 기대므로(카테고리 추론) 사전이 온 뒤에 고른다.
    if (catalog.loading) return undefined;
    const controller = new AbortController();
    const params = JSON.parse(presetKey) as ReturnType<typeof scopeParams>;
    getSearchPreset(params, { signal: controller.signal }).then(
      (value) => setPreset({ key: presetKey, value, error: null }),
      (error: unknown) => {
        if (!controller.signal.aborted) setPreset({ key: presetKey, value: null, error });
      },
    );
    if (Object.keys(params).length === 0) {
      setScopedFields({ key: presetKey, value: null, error: null });
    } else {
      listAllLogFields(params, { signal: controller.signal }).then(
        (response) => setScopedFields({ key: presetKey, value: response.fields, error: null }),
        (error: unknown) => {
          if (!controller.signal.aborted) setScopedFields({ key: presetKey, value: null, error });
        },
      );
    }
    return () => controller.abort();
  }, [presetKey, catalog.loading]);

  const presetReady = preset !== null && preset.key === presetKey;
  const presetValue = presetReady ? preset.value : null;
  const columns = state.columns ?? presetValue?.default_columns ?? FALLBACK_COLUMNS;
  const presetSplit = presetValue?.histogram_split ?? null;
  const effectiveSplit =
    state.split.kind === 'preset' ? presetSplit : state.split.kind === 'none' ? null : state.split.field;
  const panelFields =
    scopedFields !== null && scopedFields.key === presetKey && scopedFields.value !== null
      ? scopedFields.value
      : catalog.fields;

  // --- 요청 -------------------------------------------------------------------
  const search = useRequest(
    useCallback((signal: AbortSignal, body: SearchRequest) => searchLogs(body, { signal }), []),
  );
  const compare = useRequest(
    useCallback(
      (signal: AbortSignal, body: Parameters<typeof compareEngines>[0]) => compareEngines(body, { signal }),
      [],
    ),
  );
  const count = useRequest(
    useCallback((signal: AbortSignal, body: StatsRequest) => queryStats(body, { signal }), []),
  );
  const histogramRequest = useRequest(
    useCallback((signal: AbortSignal, body: StatsRequest) => queryStats(body, { signal }), []),
  );
  const treeCounts = useRequest(
    useCallback((signal: AbortSignal, body: StatsRequest) => queryStats(body, { signal }), []),
  );

  const runDocuments = useCallback(
    (cursor: string | null) => {
      const body = buildSearchRequest({ source, timeRange: state.timeRange, limit: PAGE_SIZE, cursor });
      setSelectedRow(null);
      if (state.engine === 'compare') {
        search.reset();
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
      void search.run(withEngine(body, engine));
    },
    // search·compare 핸들은 렌더마다 새 객체라 run·reset만 본다.
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [source, state.timeRange, state.engine, engine, search.run, search.reset, compare.run, compare.reset],
  );

  // 조건이 바뀌면(또는 실행을 누르면) 문서와 건수를 다시 받는다.
  useEffect(() => {
    setCursors([]);
    setCancelled(false);
    runDocuments(null);
    void count.run(withEngine(buildStatsRequest(source, state.timeRange, { kind: 'count' }), engine));
    // queryKey가 source·기간·엔진을 모두 담는다.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [queryKey, runNonce]);

  // 히스토그램은 따로 요청한다. 분할이 프리셋을 따르면 프리셋이 온 뒤에 보낸다(두 번 보내지 않게).
  const histogramPlan = useMemo(() => {
    const { interval, ms } = chooseInterval(state.timeRange);
    const aggregation: AggregationSpec = {
      kind: 'time_series',
      interval,
      metrics: [{ op: 'count' }],
      ...(effectiveSplit === null ? {} : { group_by: [effectiveSplit], limit: SPLIT_SERIES_LIMIT }),
    };
    return { intervalMs: ms, aggregation, split: effectiveSplit };
  }, [state.timeRange, effectiveSplit]);
  const histogramWaits = state.split.kind === 'preset' && !presetReady;
  useEffect(() => {
    if (collapsed || histogramWaits) {
      histogramRequest.reset();
      return;
    }
    void histogramRequest.run(
      withEngine(buildStatsRequest(source, state.timeRange, histogramPlan.aggregation), engine),
    );
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [queryKey, runNonce, histogramPlan, collapsed, histogramWaits]);

  // 범위 트리 건수: 기간·엔진만 반영한다(§3.2). 조건은 빼서 칩을 바꿔도 다시 세지 않는다.
  useEffect(() => {
    void treeCounts.run(
      withEngine(
        buildStatsRequest({ kind: 'dsl', dsl: '' }, state.timeRange, {
          kind: 'group_by',
          fields: ['device_type', 'category', 'module_id'],
          metrics: [{ op: 'count' }],
          limit: SCOPE_GROUP_LIMIT,
        }),
        engine,
      ),
    );
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [state.timeRange.from, state.timeRange.to, state.timeRange.field, engine]);

  const scopeCounts = useMemo(
    () =>
      treeCounts.data === null
        ? null
        : buildScopeCounts(
            treeCounts.data.result.columns.map((column) => column.name),
            treeCounts.data.result.rows,
          ),
    [treeCounts.data],
  );

  const histogram = useMemo(
    () =>
      histogramRequest.data === null
        ? null
        : buildHistogram(
            histogramRequest.data.result,
            state.timeRange,
            histogramPlan.intervalMs,
            histogramPlan.split,
            MAX_SERIES,
          ),
    [histogramRequest.data, state.timeRange, histogramPlan],
  );
  const seriesLimited = useMemo(() => {
    if (histogramRequest.data === null || histogramPlan.split === null) return false;
    const at = histogramRequest.data.result.columns.findIndex((column) => column.name === histogramPlan.split);
    const distinct = new Set(histogramRequest.data.result.rows.map((row) => JSON.stringify(row[at])));
    return distinct.size >= SPLIT_SERIES_LIMIT;
  }, [histogramRequest.data, histogramPlan]);

  const total = count.pending ? null : readCount(count.data);
  const pending = search.pending || compare.pending || count.pending || histogramRequest.pending;

  // --- 팝오버 캐시: 조건이 바뀌면 버린다(§3.4) ---------------------------------
  const popoverCache: PopoverCache = useMemo(() => new Map(), [queryKey]); // eslint-disable-line react-hooks/exhaustive-deps
  const buildTopN = useCallback(
    (field: string) =>
      withEngine(buildStatsRequest(source, state.timeRange, { kind: 'top_n', field, limit: TOP_VALUES }), engine),
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [queryKey],
  );

  // --- 상태 바꾸기 --------------------------------------------------------------
  const update = useCallback((change: Partial<SearchState>) => {
    setState((current) => ({ ...current, ...change }));
  }, []);

  const addChip = useCallback((field: string, value: ChipValue, exclude: boolean) => {
    setState((current) => {
      const same = current.chips.find((chip) => chip.field === field && chip.value === value);
      const chips: readonly ConditionChip[] =
        same === undefined
          ? [...current.chips, { id: newChipId(), field, value, exclude, enabled: true }]
          : current.chips.map((chip) => (chip.id === same.id ? { ...chip, exclude, enabled: true } : chip));
      return { ...current, chips };
    });
    setOpenField(null);
  }, []);

  const toggleColumn = (name: string): void => {
    const next = columns.includes(name) ? columns.filter((column) => column !== name) : [...columns, name];
    update({ columns: next });
  };
  const moveColumn = (name: string, delta: -1 | 1): void => {
    const at = columns.indexOf(name);
    const to = at + delta;
    if (at < 0 || to < 0 || to >= columns.length) return;
    const next = [...columns];
    next.splice(at, 1);
    next.splice(to, 0, name);
    update({ columns: next });
  };

  const onRun = (): void => {
    update({ dsl: dslDraft });
    setRunNonce((n) => n + 1);
  };
  const onCancel = (): void => {
    search.reset();
    compare.reset();
    count.reset();
    histogramRequest.reset();
    setCancelled(true);
  };
  const onNextPage = (): void => {
    const next = search.data?.page.next_cursor;
    if (next == null) return;
    setCursors((current) => [...current, next]);
    runDocuments(next);
  };
  const onPrevPage = (): void => {
    const trimmed = cursors.slice(0, -1);
    setCursors(trimmed);
    runDocuments(trimmed.at(-1) ?? null);
  };
  const loadExample = (loaded: IrExample): void => {
    // 예제가 보는 기간의 길이를 지금 기준으로 다시 푼다. 예제의 절대 시각은 지난 날짜다.
    const span = exampleSpanSeconds(loaded);
    update({
      exampleId: loaded.id,
      ...(span === null ? {} : { timeRange: resolveQuickRange(span, state.timeRange.field ?? 'event_time') }),
    });
  };

  // --- 필드 패널 --------------------------------------------------------------
  const category = singleCategory(state.scope, modulesDictionary);
  const module = singleModule(state.scope);
  const groups = groupFields({
    scoped: panelFields,
    all: catalog.fields,
    columns,
    preset: presetValue,
    category,
    module,
    search: fieldSearch,
  });
  const openDescriptor =
    openField === null
      ? undefined
      : (panelFields.find((field) => field.name === openField.name) ??
        catalog.fieldsByName.get(openField.name));
  const splitOptions = panelFields.filter(
    (field) => field.aggregatable !== false && field.type !== 'timestamp',
  );

  const selected = selectedRow === null ? undefined : search.data?.rows[selectedRow];

  return (
    <div className={`search-layout${selected === undefined ? '' : ' search-layout--detail'}`}>
      <div className="search-side">
        <Card title="범위" hint="장비 유형 → 카테고리 → 모듈. 건수는 현재 기간만 반영한다(조건 제외).">
          <ScopePanel
            dictionaries={catalog.dictionaries}
            scope={state.scope}
            counts={scopeCounts}
            countsError={treeCounts.error}
            onChange={(scope: SearchScope) => update({ scope })}
          />
        </Card>
        <Card title="필드" hint="이름을 누르면 값 분포, +는 결과 표 컬럼.">
          <FieldPanel
            groups={groups}
            columns={columns}
            search={fieldSearch}
            onSearch={setFieldSearch}
            onToggleColumn={toggleColumn}
            onMoveColumn={moveColumn}
            openField={openField}
            onOpenField={setOpenField}
            notice={
              <>
                {catalog.errors.map((error, at) => (
                  <ProblemView key={at} error={error} />
                ))}
                {scopedFields?.error != null && (
                  <>
                    <p className="ds-card__hint">이 범위의 필드 목록을 받지 못해 전체 목록을 보인다.</p>
                    <ProblemView error={scopedFields.error} />
                  </>
                )}
                {preset?.error != null && <ProblemView error={preset.error} />}
              </>
            }
            popover={
              openDescriptor === undefined ? null : (
                <FieldValuePopover
                  field={openDescriptor}
                  buildRequest={buildTopN}
                  total={total}
                  dictionaries={catalog.dictionaries}
                  cache={popoverCache}
                  onAdd={(value, exclude) => addChip(openDescriptor.name, value, exclude)}
                  onClose={() => setOpenField(null)}
                />
              )
            }
          />
        </Card>
      </div>

      <div className="search-main">
        <Card title="질의" meta="칩·범위·DSL은 AND로 묶여 질의 하나가 된다 (data-query.yaml SearchRequestDsl)">
          <details className="search-examples">
            <summary>예제 질의 (Q1~Q12, spec/ir/examples의 IR)</summary>
            <QueryExamples onLoad={loadExample} activeId={state.exampleId} />
          </details>

          {example !== null ? (
            <div className="ds-row" style={{ justifyContent: 'space-between', marginTop: 'var(--space-2)' }}>
              <StatusBadge tone="neutral" label={`예제 IR: ${example.id}`} title={example.comment} />
              <span className="ds-card__hint">예제 IR을 그대로 보낸다. 범위·칩·DSL은 쓰지 않는다.</span>
              <Button variant="secondary" onClick={() => update({ exampleId: null })}>
                DSL·칩으로 돌아가기
              </Button>
            </div>
          ) : (
            <Field label="검색 DSL" hint="Ctrl+Enter로 실행 · / 로 이 칸에 들어온다 · 빈 문자열은 조건 없음 · 문법: H1(services/server/data-query/README.md §1)">
              <textarea
                ref={dslInput}
                className="ds-textarea search-dsl"
                value={dslDraft}
                spellCheck={false}
                maxLength={8192}
                placeholder="action = deny AND dst_port = 445"
                onChange={(event) => setDslDraft(event.target.value)}
                onKeyDown={(event) => {
                  if (event.key === 'Enter' && (event.ctrlKey || event.metaKey)) {
                    event.preventDefault();
                    onRun();
                  }
                }}
              />
            </Field>
          )}

          {/* 기간·엔진·실행을 한 줄에 둔다. 좁으면 줄바꿈된다. */}
          <div className="search-toolbar">
            <TimeRangePicker value={state.timeRange} onChange={(timeRange: TimeRange) => update({ timeRange })} />
            <Field label="엔진">
              <SegmentedControl
                ariaLabel="엔진 선택"
                value={state.engine}
                options={ENGINE_SELECTIONS.map((value) => ({ value, label: engineSelectionLabel(value) }))}
                onChange={(next) => update({ engine: next })}
              />
            </Field>
            <Button onClick={onRun} disabled={pending}>
              {pending ? '실행 중…' : '검색'}
            </Button>
            {pending && (
              <Button variant="danger" onClick={onCancel}>
                취소
              </Button>
            )}
          </div>

          {example === null && (
            <>
              <div className="ds-stack-gap">
                <ConditionChips
                  scope={state.scope}
                  chips={state.chips}
                  dictionaries={catalog.dictionaries}
                  fieldsByName={catalog.fieldsByName}
                  onScopeChange={(scope) => update({ scope })}
                  onChipsChange={(chips) => update({ chips })}
                />
              </div>
              {source.kind === 'dsl' && source.dsl.length > 0 && (
                <p className="search-sent" title="서버의 DSL 파서가 이 문자열 하나를 IR 하나로 바꾼다">
                  보낸 DSL: <code>{sanitizeCell(source.dsl)}</code>
                </p>
              )}
            </>
          )}
        </Card>

        {/* 파싱 오류의 열 번호는 서버에 보낸 DSL 전문 위에 찍는다(칩이 붙어 사용자 입력과 다를 수 있다). */}
        {search.error !== null && (
          <ProblemView error={search.error} dsl={source.kind === 'dsl' ? source.dsl : undefined} />
        )}
        {compare.error !== null && (
          <ProblemView error={compare.error} dsl={source.kind === 'dsl' ? source.dsl : undefined} />
        )}
        {count.error !== null && search.error === null && <ProblemView error={count.error} />}
        {cancelled && (
          <p className="ds-card__hint" role="status">
            실행을 취소했다. 받은 결과를 버렸다. 다시 보려면 검색을 누른다.
          </p>
        )}

        <HistogramCard
          histogram={histogram}
          meta={histogramRequest.data?.meta ?? null}
          pending={histogramRequest.pending || histogramWaits}
          error={histogramRequest.error}
          collapsed={collapsed}
          onToggleCollapsed={() => setCollapsed((current) => !current)}
          split={state.split}
          presetSplit={presetSplit}
          splitOptions={splitOptions}
          onSplitChange={(split: SplitChoice) => update({ split })}
          effectiveSplit={effectiveSplit}
          timeRange={state.timeRange}
          onSelectRange={(timeRange) => update({ timeRange })}
          dictionaries={catalog.dictionaries}
          fieldsByName={catalog.fieldsByName}
          seriesLimited={seriesLimited}
        />

        {state.engine === 'compare' ? (
          <CompareView response={compare.data} />
        ) : (
          <Card
            title="결과"
            actions={
              <div className="ds-row" style={{ gap: 'var(--space-1)' }}>
                <Button variant="secondary" onClick={onPrevPage} disabled={cursors.length === 0 || pending}>
                  이전
                </Button>
                <Button
                  variant="secondary"
                  onClick={onNextPage}
                  disabled={search.data?.page.has_more !== true || pending}
                >
                  다음
                </Button>
              </div>
            }
          >
            <div className="ds-row" style={{ gap: 'var(--space-4)', alignItems: 'center' }}>
              <span title={total === null ? '건수를 모른다 (아직 받지 못했거나 엔진이 주지 않았다)' : '같은 조건의 전체 건수'}>
                <span className="ds-meta__label">건수 </span>
                <strong>{formatNumber(total)}</strong>
              </span>
              {search.data !== null && <QueryMetaBar meta={search.data.meta} showStoreTime />}
            </div>
            {search.data === null ? (
              search.pending ? (
                <Skeleton lines={12} label="검색 중" />
              ) : (
                <EmptyState title="결과가 없다" detail="시간 범위는 필수다. 범위·칩·DSL로 조건을 걸고 검색한다." />
              )
            ) : (
              <>
                <p className="ds-card__hint search-pageinfo">
                  {cursors.length + 1}번째 페이지 · {formatNumber(search.data.rows.length)}행
                  {search.data.page.has_more ? ' · 더 있다' : ' · 마지막 페이지'} · 행을 누르면(Enter) 오른쪽에 상세 · Esc로
                  닫기
                </p>
                {search.data.rows.length === 0 ? (
                  <EmptyState title="조건에 맞는 로그가 없다" detail="시간 범위를 넓히거나 조건을 줄여본다." />
                ) : (
                  <ResultTable
                    rows={search.data.rows}
                    columns={columns}
                    fieldsByName={catalog.fieldsByName}
                    dictionaries={catalog.dictionaries}
                    selected={selectedRow}
                    onSelect={setSelectedRow}
                  />
                )}
              </>
            )}
          </Card>
        )}
      </div>

      {selected !== undefined && (
        <DetailPanel
          row={selected}
          fieldsByName={catalog.fieldsByName}
          dictionaries={catalog.dictionaries}
          onAdd={addChip}
          onClose={() => setSelectedRow(null)}
        />
      )}
    </div>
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
    <div className="ds-row" style={{ gap: 'var(--space-1)', marginTop: 'var(--space-2)' }}>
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
