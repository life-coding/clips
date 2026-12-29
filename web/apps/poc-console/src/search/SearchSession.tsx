/**
 * 검색 세션 하나(검색 탭 하나의 화면) — J2: docs/ui/search.md의 PoC 범위(§5 PoC 열), J8: Discover 배치·탭.
 *
 * 탭 화면(pages/SearchPage.tsx)이 탭마다 하나씩 마운트한다. 처음 상태(`initial`)로 시작하고 바뀔 때마다 `onChange`로 알린다
 * (탭 저장·이름·URL에 쓴다). 결과는 마운트된 동안만 들고 있다. 지금 탭이 아니면(`active=false`) 숨겨 두고
 * 머리말 도구·URL·공유 조건·`/` 키·플라이아웃을 건드리지 않는다. 질의는 숨긴 동안에도 끝까지 받는다(탭마다 동시에 검색).
 *
 * 배치(J8): 페이지 머리말(엔진·예제 질의) → 질의 막대(범위 · DSL · 기간 · 검색) → 필터 알약 →
 * [왼쪽 필드 목록 | 히스토그램 + 문서 표] → 행을 펼치면 오른쪽 문서 플라이아웃(표·JSON).
 * 화면 끝까지 붙는 앱형 배치라 필드 목록과 문서 표가 각자 스크롤한다.
 * 작업 탭·피벗·저장 검색·자동완성·이전 기간 비교는 단계 2다.
 *
 * 한 번 실행에 나가는 요청(§4.3 "한 화면이 여는 쿼리 수"):
 * - 문서 목록(`logs/search`) 또는 비교(`query/compare`)
 * - 건수(`stats/query` count) — 결과 위 건수와 팝오버 비율의 분모
 * - 히스토그램(`stats/query` time_series) — 접으면 보내지 않는다
 * - 범위 트리 건수는 **기간·엔진이 바뀔 때만**, 필드 값 Top-N은 **누를 때만**(조건이 같으면 캐시)
 *
 * 검색 상태는 URL 하나에 담긴다(`#/search?s=...`). 새로고침·링크 공유가 그대로 된다.
 */
import { DeviceNamesContext, useDeviceNames } from '../content/device-names.ts';
import { memo, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  ApiError,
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
  listLogDeviceTypes,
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
  type DeviceTypePresenceResponse,
} from '@web/api-client';
import {
  Button,
  EmptyState,
  HelpTip,
  Icon,
  MAX_SERIES,
  MenuList,
  Popover,
  PopoverButton,
  ProblemView,
  QueryBar,
  QueryInput,
  QueryMetaBar,
  QuerySubmit,
  SegmentedControl,
  Skeleton,
  TimeRangePicker,
  resolveQuickRange,
  sanitizeCell,
  usePopover,
} from '@web/design-system';
import { PageTools } from '@web/shell';
import { useRequest } from '../hooks/useRequest.ts';
import { CompareResult } from '../components/CompareResult.tsx';
import { engineToolsEnabled } from '../tools.ts';
import {
  MODULE_DICTIONARY,
  buildScopeCounts,
  groupFields,
  presentFields,
  scopeParams,
  singleCategory,
  singleModule,
  type DictionaryMap,
  type ScopeCounts,
} from './catalog.ts';
import { ConditionChips } from './ConditionChips.tsx';
import { DslHelp, renderDsl } from './DslSyntax.tsx';
import { userErrorOffset } from './dsl-syntax.ts';
import { FieldPanel, type OpenField } from './FieldPanel.tsx';
import { FieldValuePopover, TOP_VALUES, type PopoverCache } from './FieldValuePopover.tsx';
import { HistogramCard } from './HistogramCard.tsx';
import { buildHistogram, chooseInterval } from './histogram.ts';
import {
  buildSearchRequest,
  buildStatsRequest,
  combineDsl,
  sourceKey,
  type ChipValue,
  type ConditionChip,
  type QuerySource,
  type SearchScope,
} from './query.ts';
import { DENSITY_LABELS, DetailPanel, ResultTable } from './ResultTable.tsx';
import { ExportButton } from './ExportButton.tsx';
import { SearchRuleMenu } from '../alerting/SearchRuleMenu.tsx';
import type { Density, TabStatus, TabUi } from './tabs.ts';
import { ScopePanel } from './ScopePanel.tsx';
import {
  defaultState,
  hashQuery,
  newChipId,
  parseState,
  serializeState,
  freezeState,
  refreshRelative,
  type SearchState,
  type SortChoice,
  type SplitChoice,
} from './state.ts';
import { useCatalog } from './useCatalog.ts';
import { BareValueHints, useQueryAssist } from './QueryAssist.tsx';
import { pinBareValue } from './autocomplete.ts';
import { rememberSearch } from './recent.ts';
import { SearchHistory } from './SearchHistory.tsx';
import { SearchLogPanel } from './SearchLogPanel.tsx';
import { useSessionState } from '../alerts/data.ts';
import type { PanelLogRow } from '../alerts/model.ts';
import { readContext, writeContext } from '../context/console-context.ts';
import './search.css';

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
 * 새 탭의 처음 상태: 링크(URL)가 있으면 그것, 없으면 다른 화면과 공유하는 기간·범위(P1), 그것도 없으면 최근 1시간.
 */
export function initialSearchState(): SearchState {
  const parsed = parseState(hashQuery(globalThis.location?.hash ?? ''));
  if (parsed !== null) return parsed;
  return freshSearchState();
}

/** 링크를 보지 않는 새 탭 상태(+ 버튼). 공유 기간·범위가 있으면 그것으로 시작한다(P1). */
export function freshSearchState(): SearchState {
  const shared = readContext();
  if (shared !== null) return { ...defaultState(shared.timeRange), scope: shared.scope };
  return defaultState(resolveQuickRange(DEFAULT_RANGE_SECONDS, 'event_time'), DEFAULT_RANGE_SECONDS);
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

export interface SearchSessionProps {
  /** 지금 보이는 탭인가. 아니면 숨기고 화면 밖 일(URL·머리말·키)을 하지 않는다. */
  readonly active: boolean;
  /** 처음 상태. 마운트할 때만 읽는다(다시 마운트되면 탭이 저장한 최신 상태로 시작한다). */
  readonly initial: { readonly state: SearchState; readonly ui: TabUi };
  /** 검색 상태·화면 상태가 바뀌었다. */
  readonly onChange: (state: SearchState, ui: TabUi) => void;
  /** 실행 상태가 바뀌었다(탭의 도는 표시·새 결과 점). */
  readonly onStatus: (status: TabStatus) => void;
}

function SearchSessionView({ active, initial, onChange, onStatus }: SearchSessionProps) {
  const catalog = useCatalog();
  // 결과 칸의 장비를 번호 대신 이름으로(R3-11). 세션 하나가 한 번 읽어 칸들에 나눠 준다.
  const deviceNames = useDeviceNames();
  // 상대 기간은 탭을 열 때(세션이 마운트될 때)마다 그때의 "지금"으로 다시 푼다(J8 결정 2026-12-06).
  // 다시 풀면 기간이 옮겨지므로 저장된 쪽 커서·열린 문서는 쓸 수 없다(커서는 옛 기간에 묶인다). 절대 기간 탭만 돌아간다.
  const engineTools = useMemo(() => engineToolsEnabled(), []);
  // 엔진 고르기가 숨은 화면에서는 주소의 `e=`(옛 공유 주소)도 기본 엔진으로 읽는다 — 보이지 않는 단추의 상태로 질의하지 않는다.
  const [state, setState] = useState<SearchState>(() => {
    const start = refreshRelative(initial.state);
    return engineTools || start.engine === 'clickhouse' ? start : { ...start, engine: 'clickhouse' };
  });
  const reResolved = initial.state.relative !== null;
  const [dslDraft, setDslDraft] = useState(state.dsl);
  const [runNonce, setRunNonce] = useState(0);
  const [collapsed, setCollapsed] = useState(initial.ui.chartHidden);
  const [cursors, setCursors] = useState<readonly string[]>(reResolved ? [] : initial.ui.cursors);
  const [selectedRow, setSelectedRow] = useState<number | null>(reResolved ? null : initial.ui.selectedRow);
  const [fieldSearch, setFieldSearch] = useState('');
  const [openField, setOpenField] = useState<OpenField | null>(null);
  const [cancelled, setCancelled] = useState(false);
  const [sidebarOpen, setSidebarOpen] = useState(initial.ui.sidebarOpen);
  const [density, setDensity] = useState<Density>(initial.ui.density);
  // J42: 옆 패널(원본 + 같은 장비 앞뒤 로그)에 연 행. 문서 플라이아웃과 함께 열지 않는다.
  const [logRow, setLogRow] = useState<PanelLogRow | null>(null);
  // J42: 최근 검색을 쌓은 횟수 — 검색 기록 팝오버가 열려 있으면 다시 읽는다.
  const [recentVersion, setRecentVersion] = useState(0);
  const session = useSessionState();
  // 공유 검색을 만들 수 있나(권한 집합의 change). 세션을 모르면 막지 않는다 — 막는 것은 서버다(403).
  const canShare = session.status === 'ok' ? session.session.permissions.includes('change') : null;

  // 부모에 알리는 함수는 렌더마다 새로 올 수 있다. 최신 것을 ref로 들고 effect 의존성에서 뺀다.
  const callbacks = useRef({ onChange, onStatus });
  useEffect(() => {
    callbacks.current = { onChange, onStatus };
  });
  useEffect(() => {
    callbacks.current.onChange(state, { density, chartHidden: collapsed, sidebarOpen, cursors, selectedRow });
  }, [state, density, collapsed, sidebarOpen, cursors, selectedRow]);

  // --- URL 상태 --------------------------------------------------------------
  // --- 키보드 -----------------------------------------------------------------
  // `/`는 DSL 칸으로(검색 도구들의 관례). 입력 중일 때는 가로채지 않는다. Esc는 문서 플라이아웃이 스스로 받는다.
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
      }
    };
    if (!active) return undefined;
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [active]);

  useEffect(() => {
    // URL은 지금 탭의 상태를 비춘다(링크 복사 = 이 검색). 숨은 탭은 URL·공유 조건을 건드리지 않는다.
    if (!active) return;
    const next = `#${SEARCH_PATH}?${serializeState(state)}`;
    // hashchange를 일으키지 않고 바꾼다. 검색 상태가 바뀔 때마다 기록을 쌓으면 뒤로 가기가 쓸모없어진다.
    if (globalThis.location.hash !== next) globalThis.history.replaceState(null, '', next);
    // 기간·범위는 다른 화면과 공유한다(P1). 조건(DSL·칩)은 검색에만 의미가 있어 싣지 않는다.
    writeContext({ timeRange: state.timeRange, scope: state.scope });
  }, [state, active]);
  // 다른 링크가 들어오면(주소창·드릴다운) 탭 화면이 새 탭으로 연다. 이 세션은 자기 상태를 바꾸지 않는다.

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
  // 범위의 장비 유형 → 룰 장비 유형 이름(사전 label, 예: NGFW). 사전에 없는 코드는 옮기지 않는다(조건 글에는 남는다).
  const deviceTypeDictionary = catalog.dictionaries.get('device_type');
  const ruleDeviceTypes = useMemo(
    () =>
      state.scope.deviceTypes
        .map((code) => deviceTypeDictionary?.entries.find((entry) => String(entry.code) === String(code))?.label ?? null)
        .filter((label): label is string => label !== null),
    [state.scope.deviceTypes, deviceTypeDictionary],
  );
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
  const typePresence = useRequest(
    useCallback(
      (signal: AbortSignal, range: { readonly from: string; readonly to: string }) => listLogDeviceTypes(range, { signal }),
      [],
    ),
  );

  const runDocuments = useCallback(
    (cursor: string | null, keepSelection = false) => {
      const body = buildSearchRequest({
        source,
        timeRange: state.timeRange,
        limit: PAGE_SIZE,
        cursor,
        sort: source.kind === 'dsl' ? state.sort : null,
      });
      if (!keepSelection) setSelectedRow(null);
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
    [source, state.timeRange, state.sort, state.engine, engine, search.run, search.reset, compare.run, compare.reset],
  );

  // 조건이 바뀌면(또는 실행을 누르면) 문서와 건수를 다시 받는다. 정렬만 바뀌면 문서만 다시 받는다(건수는 같다).
  const sortKey = state.sort === null ? '' : `${state.sort.field}:${state.sort.order}`;
  // 다시 마운트된 탭(결과 캐시에서 밀려났다 돌아온 탭, 새로 고침)은 저장된 쪽·열린 문서로 돌아간다.
  // StrictMode가 effect를 두 번 돌려도 같은 결과가 나오게, "처음 조건 그대로인가"를 키로 비교한다.
  const restoring = useRef<string | null>(
    !reResolved && (initial.ui.cursors.length > 0 || initial.ui.selectedRow !== null) ? `${queryKey}|${sortKey}` : null,
  );
  useEffect(() => {
    setCancelled(false);
    if (restoring.current === `${queryKey}|${sortKey}` && runNonce === 0) {
      runDocuments(cursors.at(-1) ?? null, true);
      return;
    }
    restoring.current = null;
    setCursors([]);
    runDocuments(null);
    // queryKey가 source·기간·엔진을 모두 담는다.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [queryKey, sortKey, runNonce]);
  useEffect(() => {
    void count.run(withEngine(buildStatsRequest(source, state.timeRange, { kind: 'count' }), engine));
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

  // 기간 안에 로그가 있는 장비 유형(J9, H8 요약). 기간만 반영한다 — 요약은 엔진 구분이 없고 조건도 빼고 센다.
  useEffect(() => {
    void typePresence.run({ from: state.timeRange.from, to: state.timeRange.to });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [state.timeRange.from, state.timeRange.to]);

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
  // 실행 단추의 "취소"는 문서 검색(또는 비교)이 도는 동안만이다(J13). 건수·히스토그램은 문서 뒤에 따라오고, 히스토그램은 프리셋이 온 뒤에야
  // 나가므로 이것까지 넣으면 검색이 끝나 "검색"으로 돌아온 단추가 잠시 뒤 다시 "취소"로 바뀌어, 그때 누른 사용자는 다시 실행 대신 취소를 했다.
  // 다시 실행하면 따라오는 요청도 새로 보낸다(useRequest가 앞 요청을 끊는다). 탭의 도는 표시(onStatus)는 모든 요청을 본다.
  const runPending = search.pending || compare.pending;
  useEffect(() => {
    callbacks.current.onStatus(pending ? 'running' : 'done');
  }, [pending]);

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
    // 새로 고침: 상대 기간이면 지금 기준으로 다시 푼다(절대 기간은 그대로).
    setState((current) => refreshRelative({ ...current, dsl: dslDraft }));
    setRunNonce((n) => n + 1);
    // 최근 검색(J42): 실행한 조건을 이 브라우저에 쌓는다. 예제 IR은 쌓지 않는다(검색 기록이 아니라 예제다).
    if (example === null) {
      rememberSearch({ ...state, dsl: dslDraft });
      setRecentVersion((n) => n + 1);
    }
  };
  /** 저장된·최근 검색을 연다(J42): 그 상태로 바꾸고 바로 검색한다 — 다시 하는 데 클릭 2번. */
  const openSaved = (next: SearchState): void => {
    setState(refreshRelative(next));
    setDslDraft(next.dsl);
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
      ...(span === null
        ? {}
        : { timeRange: resolveQuickRange(span, state.timeRange.field ?? 'event_time'), relative: span }),
    });
  };

  // --- 필드 패널 --------------------------------------------------------------
  const category = singleCategory(state.scope, modulesDictionary);
  const module = singleModule(state.scope);
  const pageRows = search.data?.rows;
  const present = useMemo(() => (pageRows === undefined ? null : presentFields(pageRows)), [pageRows]);
  const groups = groupFields({
    scoped: panelFields,
    all: catalog.fields,
    columns,
    preset: presetValue,
    category,
    module,
    search: fieldSearch,
    present,
  });
  const openDescriptor =
    openField === null
      ? undefined
      : (panelFields.find((field) => field.name === openField.name) ??
        catalog.fieldsByName.get(openField.name));
  const splitOptions = panelFields.filter(
    (field) => field.aggregatable !== false && field.type !== 'timestamp',
  );

  const rows = search.data?.rows ?? null;
  const selected = selectedRow === null || rows === null ? undefined : rows[selectedRow];
  const dirty = example === null && dslDraft !== state.dsl;
  // 서버가 준 오류 자리를 입력 위에 밑줄로 — 보낸 뒤 고치지 않은 동안만(고치면 자리가 맞지 않는다).
  const dslError = search.error instanceof ApiError ? search.error.items.find((item) => item.column !== undefined) : undefined;
  const errorAt =
    dslError === undefined || dirty || source.kind !== 'dsl'
      ? null
      : userErrorOffset(source.dsl, state.dsl, dslError.line, dslError.column);

  // 검색창 자동완성(J42). 값 후보는 범위·칩 조건 안에서 센다 — 치는 중인 글은 깨져 있을 수 있어 넣지 않는다.
  const contextDsl = example === null ? combineDsl('', state.scope, state.chips) : '';
  const assist = useQueryAssist({
    value: dslDraft,
    onChange: setDslDraft,
    fields: panelFields.filter((field) => field.searchable !== false),
    timeRange: state.timeRange,
    contextDsl,
    engine,
    cacheKey: `${state.timeRange.from}|${state.timeRange.to}|${contextDsl}|${engine ?? ''}`,
    focusInput: (caret) => {
      const input = dslInput.current;
      if (input === null) return;
      input.focus();
      // 값이 바뀐 뒤 그려진 다음에 커서를 옮긴다(먼저 옮기면 React가 값을 다시 넣으며 끝으로 보낸다).
      globalThis.requestAnimationFrame(() => input.setSelectionRange(caret, caret));
    },
  });

  return (
    <DeviceNamesContext.Provider value={deviceNames}>
    <div className="disc" hidden={!active}>
      {active && (
      <PageTools>
        {engineTools && (
          // SS-D24: 엔진 고르기·비교는 개발 빌드(또는 VITE_ENGINE_TOOLS=1)에서만.
          <>
            <SegmentedControl
              ariaLabel="엔진 선택"
              value={state.engine}
              options={ENGINE_SELECTIONS.map((value) => ({ value, label: engineSelectionLabel(value) }))}
              onChange={(next) => update({ engine: next })}
            />
            <span className="page-tools__sep" aria-hidden="true" />
          </>
        )}
        <PopoverButton
          label="예제 질의"
          icon="folder-open"
          panelLabel="예제 질의 (Q1~Q12, spec/ir/examples의 IR)"
          align="end"
          width={340}
        >
          {(close) => (
            <QueryExamples
              activeId={state.exampleId}
              onLoad={(loaded) => {
                loadExample(loaded);
                close();
              }}
            />
          )}
        </PopoverButton>
        <SearchHistory state={{ ...state, dsl: dslDraft }} canShare={canShare} onOpen={openSaved} recentVersion={recentVersion} />
        <ShareButton state={state} />
      </PageTools>
      )}

      <div className="disc__top">
        <QueryBar
          leading={
            <ScopePicker
              dictionaries={catalog.dictionaries}
              scope={state.scope}
              counts={scopeCounts}
              countsError={treeCounts.error}
              presence={typePresence.data}
              presencePending={typePresence.pending}
              presenceError={typePresence.error}
              disabled={example !== null}
              onChange={(scope: SearchScope) => update({ scope })}
            />
          }
          query={
            example !== null ? (
              <div className="disc__example">
                <Icon name="folder-open" size="sm" />
                <span title={`${example.comment ?? ''} — 예제 IR을 그대로 보낸다. 범위·필터·DSL은 쓰지 않는다.`}>
                  예제 IR <strong>{example.id}</strong>
                </span>
                <Button variant="empty" onClick={() => update({ exampleId: null })}>
                  DSL·칩으로 돌아가기
                </Button>
              </div>
            ) : (
              <QueryInput
                inputRef={dslInput}
                value={dslDraft}
                onChange={setDslDraft}
                onSubmit={onRun}
                maxLength={8192}
                label="검색 DSL"
                placeholder="10.1.2.3 · example.com · alice — 또는 action = deny AND dst_port = 445"
                language="DSL"
                highlight={(value) => renderDsl(value, errorAt)}
                help={<DslHelp />}
                onKeyDown={assist.onKeyDown}
                onCaret={assist.onCaret}
                onFocusChange={assist.onFocusChange}
                overlay={assist.overlay}
              />
            )
          }
          time={
            <TimeRangePicker
              value={state.timeRange}
              relative={state.relative}
              onChange={(timeRange: TimeRange, relative: number | null) => update({ timeRange, relative })}
            />
          }
          actions={<QuerySubmit pending={runPending} dirty={dirty} onSubmit={onRun} onCancel={onCancel} />}
        />
        {example === null && (
          <ConditionChips
            scope={state.scope}
            chips={state.chips}
            dictionaries={catalog.dictionaries}
            fieldsByName={catalog.fieldsByName}
            fields={panelFields.filter((field) => field.searchable !== false)}
            onScopeChange={(scope) => update({ scope })}
            onChipsChange={(chips) => update({ chips })}
            onAdd={addChip}
            trailing={
              source.kind === 'dsl' && source.dsl.length > 0 ? (
                <HelpTip label="보낸 DSL">
                  <code className="disc__sent">{sanitizeCell(source.dsl)}</code>
                </HelpTip>
              ) : undefined
            }
          />
        )}
        {example === null && (
          <BareValueHints
            dsl={dslDraft}
            labelOf={(field) => field}
            onPin={(bare, field) => setDslDraft((current) => pinBareValue(current, bare, field))}
          />
        )}
        {runPending && <SearchProgress onCancel={onCancel} />}
        {/* 파싱 오류의 열 번호는 서버에 보낸 DSL 전문 위에 찍는다(칩이 붙어 사용자 입력과 다를 수 있다). */}
        {search.error !== null && <ProblemView error={search.error} dsl={source.kind === 'dsl' ? source.dsl : undefined} />}
        {compare.error !== null && <ProblemView error={compare.error} dsl={source.kind === 'dsl' ? source.dsl : undefined} />}
        {count.error !== null && search.error === null && <ProblemView error={count.error} />}
        {cancelled && (
          <p className="disc__status" role="status">
            실행을 취소했다. 받은 결과를 버렸다. 다시 보려면 검색을 누른다.
          </p>
        )}
      </div>

      <div className={sidebarOpen ? 'disc__body' : 'disc__body disc__body--nosidebar'}>
        {sidebarOpen ? (
          <aside className="disc__sidebar" aria-label="필드 목록">
            <FieldPanel
              groups={groups}
              columns={columns}
              search={fieldSearch}
              onSearch={setFieldSearch}
              onToggleColumn={toggleColumn}
              openField={openField}
              onOpenField={setOpenField}
              onCollapse={() => setSidebarOpen(false)}
              notice={
                <>
                  {catalog.errors.map((error, at) => (
                    <ProblemView key={at} error={error} />
                  ))}
                  {scopedFields?.error != null && <ProblemView error={scopedFields.error} />}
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
                    sample={rows}
                    selected={columns.includes(openDescriptor.name)}
                    onToggleColumn={() => toggleColumn(openDescriptor.name)}
                    onAdd={(value, exclude) => addChip(openDescriptor.name, value, exclude)}
                  />
                )
              }
            />
          </aside>
        ) : (
          <div className="disc__rail">
            <button
              type="button"
              className="ds-iconbutton"
              aria-label="필드 목록 펼치기"
              title="필드 목록 펼치기"
              onClick={() => setSidebarOpen(true)}
            >
              <Icon name="panel-left-open" />
            </button>
          </div>
        )}

        <div className="disc__main">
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
            // 끌어서 고른 구간은 사용자가 고른 절대 기간이다.
            onSelectRange={(timeRange) => update({ timeRange, relative: null })}
            dictionaries={catalog.dictionaries}
            fieldsByName={catalog.fieldsByName}
            seriesLimited={seriesLimited}
          />

          {state.engine === 'compare' ? (
            <section className="disc__docs disc__docs--pad" aria-label="엔진 비교">
              <CompareView response={compare.data} />
            </section>
          ) : (
            <section className="disc__docs" aria-label="문서">
              <div className="ds-toolbar">
                <h2 className="ds-toolbar__title">
                  문서
                  <span
                    className="ds-toolbar__count"
                    title={total === null ? '건수를 모른다 (아직 받지 못했거나 엔진이 주지 않았다)' : '같은 조건의 전체 건수'}
                  >
                    {formatNumber(total)}
                  </span>
                </h2>
                {search.data !== null && <QueryMetaBar meta={search.data.meta} showStoreTime />}
                <span className="ds-toolbar__spacer" />
                <div className="ds-toolbar__group">
                  {/* 이 검색으로 → 알람 룰 만들기(SS-R6, AL-G2, J41). 검색 화면을 떠나지 않고 룰 패널이 이 조건으로 열린다. */}
                  <SearchRuleMenu
                    dsl={source.kind === 'dsl' ? source.dsl : ''}
                    deviceTypes={ruleDeviceTypes}
                    disabledReason={example !== null ? '예제 질의를 보는 중에는 만들 수 없다. 검색 조건으로 바꾼 뒤 만든다' : undefined}
                  />
                  {/* 원본 내보내기(SS-R17). 열·정렬보다 앞에 둔다 — 결과 전체에 대한 동작이라 보기 방식과 성격이 다르다. */}
                  <ExportButton
                    dsl={source.kind === 'dsl' ? source.dsl : ''}
                    timeRange={state.timeRange}
                    // 이 가지는 비교 모드가 아니다(비교는 위의 CompareView가 받는다). 그래서 엔진이 늘 하나다.
                    engine={state.engine}
                    disabledReason={
                      example !== null
                        ? '예제 질의를 보는 중에는 내보낼 수 없다. 검색 조건으로 바꾼 뒤 내보낸다'
                        : undefined
                    }
                  />
                  <PopoverButton label={`열 ${columns.length}`} icon="columns-3" panelLabel="열 고르기" align="end" width={280}>
                    {() => (
                      <ColumnChooser
                        columns={columns}
                        onMove={moveColumn}
                        onRemove={toggleColumn}
                        onReset={state.columns === null ? undefined : () => update({ columns: null })}
                      />
                    )}
                  </PopoverButton>
                  <PopoverButton
                    label={state.sort === null ? '정렬' : `정렬 1`}
                    icon="arrow-up-down"
                    panelLabel="정렬"
                    align="end"
                    width={260}
                    disabled={example !== null}
                  >
                    {(close) => (
                      <SortChooser
                        columns={columns}
                        sort={state.sort}
                        onChange={(sort) => {
                          update({ sort });
                          close();
                        }}
                      />
                    )}
                  </PopoverButton>
                  <PopoverButton label="표시" icon="settings-2" panelLabel="표시 설정" align="end" width={220}>
                    {() => (
                      <>
                        <h3 className="ds-popover__title">행 밀도</h3>
                        <SegmentedControl
                          ariaLabel="행 밀도"
                          value={density}
                          options={(Object.keys(DENSITY_LABELS) as Density[]).map((value) => ({ value, label: DENSITY_LABELS[value] }))}
                          onChange={setDensity}
                        />
                      </>
                    )}
                  </PopoverButton>
                </div>
              </div>
              <div className="disc__grid">
                {rows === null ? (
                  search.pending ? (
                    <div className="disc__docs--pad">
                      <Skeleton lines={12} label="검색 중" />
                    </div>
                  ) : (
                    <EmptyState title="검색하지 않았다" detail="조건을 걸고 검색한다." />
                  )
                ) : rows.length === 0 ? (
                  <EmptyState title="조건에 맞는 로그가 없다" detail="시간 범위를 넓히거나 조건을 줄여본다." />
                ) : (
                  <ResultTable
                    rows={rows}
                    columns={columns}
                    fieldsByName={catalog.fieldsByName}
                    dictionaries={catalog.dictionaries}
                    selected={selectedRow}
                    onSelect={setSelectedRow}
                    density={density}
                    sort={state.sort}
                    onSort={example === null ? (sort) => update({ sort }) : undefined}
                    onMoveColumn={moveColumn}
                    onRemoveColumn={toggleColumn}
                    onReorderColumns={(next) => update({ columns: next })}
                    onResetColumns={state.columns === null ? undefined : () => update({ columns: null })}
                  />
                )}
              </div>
              {search.data !== null && (
                <div className="ds-pager">
                  <span className="ds-pager__info">
                    {cursors.length + 1}번째 페이지 · {formatNumber(search.data.rows.length)}행
                    {search.data.page.has_more ? ' · 더 있다' : ' · 마지막 페이지'}
                  </span>
                  <Button variant="empty" icon="chevron-left" onClick={onPrevPage} disabled={cursors.length === 0 || pending}>
                    이전
                  </Button>
                  <Button variant="empty" onClick={onNextPage} disabled={search.data.page.has_more !== true || pending}>
                    다음
                    <Icon name="chevron-right" size="sm" />
                  </Button>
                </div>
              )}
            </section>
          )}
        </div>
      </div>

      {active && selected !== undefined && selectedRow !== null && rows !== null && (
        <DetailPanel
          row={selected}
          index={selectedRow}
          count={rows.length}
          onNavigate={setSelectedRow}
          fieldsByName={catalog.fieldsByName}
          dictionaries={catalog.dictionaries}
          columns={columns}
          onToggleColumn={toggleColumn}
          onAdd={addChip}
          onClose={() => setSelectedRow(null)}
          onOpenContext={() => {
            setLogRow({ fields: selected.fields, raw: selected.raw ?? null });
            setSelectedRow(null);
          }}
        />
      )}
      {active && logRow !== null && (
        <SearchLogPanel row={logRow} onAddCondition={(field, value) => addChip(field, value, false)} onClose={() => setLogRow(null)} />
      )}
    </div>
    </DeviceNamesContext.Provider>
  );
}

/** 진행 표시 시작까지(ms). 짧은 검색에 깜빡이지 않게 1초를 기다린다. */
const PROGRESS_DELAY_MS = 1000;
/** 이보다 길면 "오래 걸린다"를 앞에 둔다(G5 결정: 5초 넘게 도는 검색은 진행 표시 + 취소, SS-R20). */
const PROGRESS_SLOW_MS = 5000;

/**
 * 긴 검색의 진행 표시(J42, SR-K2·SS-R20). 서버가 진행률을 주지 않으므로 **지난 시간**과 끝을 모르는 막대를 보인다 — 부분 결과는
 * 만들지 않는다(SS-R15). 취소는 검색 단추 자리에도 있지만, 오래 걸릴 때 눈이 가는 이 줄에도 둔다.
 */
function SearchProgress({ onCancel }: { readonly onCancel: () => void }) {
  const [startedAt] = useState(() => Date.now());
  const [now, setNow] = useState(startedAt);
  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), 250);
    return () => clearInterval(timer);
  }, []);
  const elapsed = now - startedAt;
  if (elapsed < PROGRESS_DELAY_MS) return null;
  const slow = elapsed >= PROGRESS_SLOW_MS;
  return (
    <div className={slow ? 'disc__progress disc__progress--slow' : 'disc__progress'} role="status" aria-live="polite">
      <span className="disc__progress-bar" aria-hidden="true" />
      <span>
        검색 중 · {Math.floor(elapsed / 1000)}초
        {slow && ' — 오래 걸린다. 기간을 좁히거나 조건을 더하면 빨라진다'}
      </span>
      <Button variant="empty" icon="x" onClick={onCancel}>
        취소
      </Button>
    </div>
  );
}

/** 공유 링크: 상대 기간을 지금 푼 절대 기간으로 굳힌 이 검색의 주소. */
export function frozenShareLink(state: SearchState, base: string): string {
  return `${base}#${SEARCH_PATH}?${serializeState(freezeState(state))}`;
}

/**
 * 공유(J8 결정 2026-12-06): 장애 공유용으로 기간을 **절대 시각으로 굳힌** 링크를 만든다. URL 막대의 링크는 상대 기간이라
 * 받는 사람이 나중에 열면 다른 시간을 본다. 굳힌 링크는 언제 열어도 같은 기간이고, 받는 쪽에서는 새 탭으로 열린다.
 * 클립보드를 쓸 수 없으면(권한·http) 입력 칸의 글자를 직접 복사하게 둔다.
 */
function ShareButton({ state }: { readonly state: SearchState }) {
  const [copied, setCopied] = useState<'idle' | 'ok' | 'failed'>('idle');
  const base = `${globalThis.location.origin}${globalThis.location.pathname}`;
  const link = frozenShareLink(state, base);
  return (
    <PopoverButton label="공유" icon="copy" panelLabel="공유 링크" align="end" width={420}>
      {() => (
        <div className="disc-share">
          <h3 className="ds-popover__title">
            기간을 고정한 링크 · {state.timeRange.from} ~ {state.timeRange.to}
          </h3>
          <input
            className="ds-input"
            readOnly
            aria-label="기간을 고정한 공유 링크"
            value={link}
            onFocus={(event) => event.currentTarget.select()}
          />
          <div className="ds-popover__foot">
            <span className="disc-addfilter__spacer" role="status">
              {copied === 'ok' ? '복사했다' : copied === 'failed' ? '복사하지 못했다. 위 칸에서 직접 복사한다.' : ''}
            </span>
            <button
              type="button"
              className="ds-button"
              onClick={() => {
                const clipboard = globalThis.navigator?.clipboard;
                if (clipboard === undefined) {
                  setCopied('failed');
                  return;
                }
                clipboard.writeText(link).then(
                  () => setCopied('ok'),
                  () => setCopied('failed'),
                );
              }}
            >
              <Icon name="copy" size="sm" />
              링크 복사
            </button>
          </div>
        </div>
      )}
    </PopoverButton>
  );
}

/** 범위 고르기(Discover의 데이터 뷰 자리). 장비 유형 → 카테고리 → 모듈 트리를 팝오버로 연다. */
function ScopePicker({
  dictionaries,
  scope,
  counts,
  countsError,
  presence,
  presencePending,
  presenceError,
  disabled,
  onChange,
}: {
  readonly dictionaries: DictionaryMap;
  readonly scope: SearchScope;
  readonly counts: ScopeCounts | null;
  readonly countsError: unknown;
  readonly presence: DeviceTypePresenceResponse | null;
  readonly presencePending: boolean;
  readonly presenceError: unknown;
  readonly disabled: boolean;
  readonly onChange: (scope: SearchScope) => void;
}) {
  const popover = usePopover();
  const picked = scope.deviceTypes.length + scope.categories.length + scope.modules.length;
  return (
    <>
      <button
        ref={popover.anchor}
        type="button"
        className="ds-querybar__picker"
        aria-haspopup="dialog"
        aria-expanded={popover.open}
        aria-label={picked === 0 ? '범위: 전체' : `범위: ${picked}개 고름`}
        disabled={disabled}
        onClick={popover.toggle}
      >
        <Icon name="database" size="sm" />
        <span>{picked === 0 ? '전체 범위' : `범위 ${picked}개`}</span>
        <Icon name="chevron-down" size="sm" />
      </button>
      <Popover open={popover.open} onClose={popover.close} anchor={popover.anchor} label="범위 고르기" width={340}>
        <div className="disc-scope">
          <h3 className="ds-popover__title">
            범위
            <HelpTip label="범위 도움말">
              장비 유형 → 카테고리 → 모듈. 장비 유형은 기간 안에 로그가 있는 것만 보인다. 건수는 현재 기간만 반영한다(조건 제외, ≈는 날짜 단위 요약).
            </HelpTip>
          </h3>
          <ScopePanel
            dictionaries={dictionaries}
            scope={scope}
            counts={counts}
            countsError={countsError}
            presence={presence}
            presencePending={presencePending}
            presenceError={presenceError}
            onChange={onChange}
          />
        </div>
      </Popover>
    </>
  );
}

/** 열 고르기: 지금 열의 순서 바꾸기·빼기. 넣기는 필드 목록·문서 플라이아웃에서 한다. */
function ColumnChooser({
  columns,
  onMove,
  onRemove,
  onReset,
}: {
  readonly columns: readonly string[];
  readonly onMove: (name: string, delta: -1 | 1) => void;
  readonly onRemove: (name: string) => void;
  readonly onReset: (() => void) | undefined;
}) {
  return (
    <>
      <h3 className="ds-popover__title">열 ({columns.length})</h3>
      <ul className="disc-columns">
        {columns.map((name, at) => (
          <li key={name}>
            <span className="disc-columns__name">{name}</span>
            <button type="button" className="ds-iconbutton ds-iconbutton--sm" aria-label={`${name} 앞으로`} disabled={at === 0} onClick={() => onMove(name, -1)}>
              <Icon name="arrow-up" size="sm" />
            </button>
            <button
              type="button"
              className="ds-iconbutton ds-iconbutton--sm"
              aria-label={`${name} 뒤로`}
              disabled={at === columns.length - 1}
              onClick={() => onMove(name, 1)}
            >
              <Icon name="arrow-down" size="sm" />
            </button>
            <button type="button" className="ds-iconbutton ds-iconbutton--sm" aria-label={`${name} 열 빼기`} onClick={() => onRemove(name)}>
              <Icon name="x" size="sm" />
            </button>
          </li>
        ))}
      </ul>
      {onReset !== undefined && (
        <div className="ds-popover__foot">
          <button type="button" className="ds-linkbutton" onClick={onReset}>
            범위 기본 열로 되돌리기
          </button>
        </div>
      )}
    </>
  );
}

/** 정렬 고르기: 열 하나 + 방향. 서버 `sort`로 보낸다. */
function SortChooser({
  columns,
  sort,
  onChange,
}: {
  readonly columns: readonly string[];
  readonly sort: SortChoice | null;
  readonly onChange: (sort: SortChoice | null) => void;
}) {
  const [field, setField] = useState(sort?.field ?? columns[0] ?? 'event_time');
  const [order, setOrder] = useState<'asc' | 'desc'>(sort?.order ?? 'desc');
  return (
    <div className="disc-sort">
      <h3 className="ds-popover__title">정렬 기준</h3>
      <select className="ds-select" aria-label="정렬 필드" value={field} onChange={(event) => setField(event.target.value)}>
        {[...new Set([...columns, 'event_time'])].map((name) => (
          <option key={name} value={name}>
            {name}
          </option>
        ))}
      </select>
      <SegmentedControl
        ariaLabel="정렬 방향"
        value={order}
        options={[
          { value: 'desc', label: '내림차순' },
          { value: 'asc', label: '오름차순' },
        ]}
        onChange={setOrder}
      />
      <div className="ds-popover__foot">
        <button type="button" className="ds-linkbutton" onClick={() => onChange(null)}>
          기본 (최신순)
        </button>
        <span className="disc-addfilter__spacer" />
        <button type="button" className="ds-button" onClick={() => onChange({ field, order })}>
          적용
        </button>
      </div>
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

function CompareView({ response }: { readonly response: CompareResponse | null }) {
  if (response === null) {
    return (
      <EmptyState
        title="비교하지 않았다"
        detail={`같은 질의를 ${KNOWN_ENGINES.map(engineLabel).join('·')}에 보내 응답 시간과 결과를 나란히 본다.`}
      />
    );
  }
  return <CompareResult response={response} />;
}

/**
 * 탭 패널(J21): `active`가 같으면 다시 그리지 않는다. 부모(SearchPage)는 탭 모델이 바뀔 때마다(새 탭·다른 탭의 상태 표시·저장) 모든 패널에
 * 새 콜백·`initial` 객체를 넘기는데, `initial`은 마운트할 때만 읽고 콜백은 ref로 최신 것을 쓰므로 그 렌더는 하는 일이 없다 —
 * 열린 탭 수만큼 결과 표·히스토그램을 다시 만드는 비용만 든다.
 */
export const SearchSession = memo(SearchSessionView, (before, after) => before.active === after.active);
