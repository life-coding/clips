/**
 * 위젯 하나(J14) — 카드 뼈대(docs/ui/security-boards-design.md §5): 머리(제목 · ⓘ · 범위 칩 · 값 전환 · ⋯) + 몸(그림 하나 또는 표 하나)
 * + 발(있을 때만: 잘림 · "원본에서 계산 — 느릴 수 있음" · 더 보기). 데이터 기준 시각은 카드가 아니라 화면 위 한 곳(BoardPage)에 둔다.
 *
 * 그리지 않는 경우(질의도 하지 않는다):
 * - 사용 불가(`availability: unavailable`) → "데이터 없음 — <이유>"(README §4.5).
 * - 모르는 `viz.kind` → "이 콘솔이 그릴 수 없는 위젯" 자리만(README §8).
 * - 화면이 꺼짐(SC-D4)·필수 인자 없음 → 화면(BoardPage)이 위젯 대신 안내를 둔다.
 */
import { memo, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  readViz,
  type ContentBoard,
  type ContentLayoutItem,
  type ContentWidget,
  type GanttViz,
  type ListViz,
  type TopTableViz,
  type Viz,
} from '@web/api-client';
import {
  CardMenu,
  CategoryBarChart,
  Flyout,
  GanttChart,
  HeatMatrix,
  HelpTip,
  ProblemView,
  RankTable,
  SegmentedControl,
  Skeleton,
  StatCompare,
  statDetailLines,
  TimeSeriesChart,
  formatValue,
  type PickIntent,
  type RankRow,
} from '@web/design-system';
import { formatDateTime, freshnessDelaySeconds, freshnessText, type FreshnessMeta } from '@web/api-client';
import { APPROX_TITLE, hasApproximate, relabelViz, widgetQueryFacts } from './approx.ts';
import { drillAction, drillLabel, irToDsl, searchHref, type DrillAction, type DrillContext } from './drilldown.ts';
import { EmptyReason } from './EmptyReason.tsx';
import { ACTION_TEXT, type ClickTarget, type Place } from './interaction.ts';
import {
  MAX_BAR_BUCKETS,
  MAX_BUCKETS,
  applyDerive,
  applyRowFilter,
  ignoredParams,
  numeric,
  toRate,
  type BoardUrlState,
  type DeriveSpec,
  type DynamicConditions,
  type IrNode,
  type ResultRow,
} from './model.ts';
import type { QueryQueue } from './queue.ts';
import {
  rowIdentity,
  shapeBars,
  shapeGantt,
  shapeMatrix,
  shapeTimeSeries,
  tableColumns,
  tableRows,
  timeSeriesPickRow,
  type Labeler,
} from './shape.ts';
import { bucketSpan, useWidgetData, type SlotQueryParts, type WidgetData } from './useWidgetData.ts';
import { AuxFailure, CardRetryContext } from './CardFailure.tsx';
import { ChainBody, EventStripBody, HeatmapWeekBody, LayersBody, PhaseBody, deltaBadge, filtersAfterExtras, needsTableExtras, reduceTile, seriesOverlay, tableExtras, tileBaseline, tileSpark, type TableExtras } from './S11Views.tsx';

/** 격자 한 줄 높이·간격(px). 차트 높이를 콘텐츠의 `h`에서 정하는 데 쓴다(board.css의 간격과 같다). */
export const GRID_ROW_PX = 52;
export const GRID_GAP_PX = 12;
/** 위젯 머리줄 + 본문 안쪽 여백(px). */
/**
 * 0건이면 그림 대신 이유 한 줄을 그리는 그림(J46). 숫자 타일(0은 값이다)·보조 질의 그림(단계 잇기·전중후 — 자기 빈 문구가 있다)은 뺀다.
 */
const EMPTY_REASON_KINDS: ReadonlySet<string> = new Set(['top_table', 'list', 'bar', 'line', 'stacked_bar', 'mirror_area', 'matrix', 'gantt', 'heatmap_week']);

/** 0건 이유를 다는 원천 — 로그 원천만. 장비 상태·알람 목록의 0건(끊긴 장비 없음·열린 알람 없음)은 그 자체가 답이라 예전 문구 그대로다. */
const RECORD_SOURCES: ReadonlySet<string> = new Set(['stats', 'search']);

/** 원천 질의의 IR 필터(펼친 것 — 범위·상수) + 이 자리 알약. 레코드 원천(`stats`·`search`)만. */
function emptyFilterNodes(widget: ContentWidget, extra: readonly unknown[]): unknown[] {
  if (widget.source.kind !== 'stats' && widget.source.kind !== 'search') return [];
  return [widget.source.request['filter'], ...extra].filter((node) => node !== null && node !== undefined);
}

/** "조건 보기"에 보일 DSL 글. 옮기지 못하는 노드는 빼지 않고 "…"로 둔다(조건이 없어 보이지 않게). */
function conditionDsl(widget: ContentWidget, extra: readonly unknown[]): string {
  return emptyFilterNodes(widget, extra)
    .map((node) => irToDsl(node) ?? '…')
    .join(' AND ');
}

/** 같은 조건으로 검색을 연다(조건 보기의 "검색에서 열기"). 레코드 원천이 아니면 `null`. */
function emptySearchHref(widget: ContentWidget, context: DrillContext, extra: readonly unknown[]): string | null {
  if (widget.source.kind !== 'stats' && widget.source.kind !== 'search') return null;
  if (widget.source.kind === 'stats' && widget.source.request['source'] !== undefined && widget.source.request['source'] !== 'records') return null;
  const filter = widget.source.request['filter'] ?? null;
  return searchHref({ pass: [], filter: filter as Record<string, unknown> | null, time: 'board' }, {}, context, extra).href;
}

/** 카드 머리(40) + 질문 한 줄(18, J46) + 몸 안쪽 여백(20). */
const FRAME_CHROME_PX = 40 + 18 + 20;
/** 범례 한 줄 자리(px). */
const LEGEND_PX = 26;
/**
 * 표 행 수(§9): 나눠 보기 카드 5행, 화면 폭 전체(12칸) 상세 카드 10행. 정한 수를 다 보이고 넘으면 "더 보기 ›"(J14-6).
 * 카드 안 스크롤로 마지막 행이 반쯤 보이는 일을 없앤다.
 */
const TABLE_ROWS = 5;
/** 보고서 표 상한(J24) — 원천 limit이 이보다 작다(상위 10). 너무 긴 표가 인쇄를 끝없이 늘리지 않게. */
const EXPANDED_TABLE_ROWS = 100;
const WIDE_TABLE_ROWS = 10;
/** 이보다 오래 걸린 원본 위젯만 발에 "느릴 수 있음"을 적는다(§5: "원본" 칩 대신, 느릴 때만). SC-N2 Dashboard 목표 1초. */
const SLOW_RAW_MS = 1000;

export interface WidgetViewProps {
  readonly widget: ContentWidget;
  readonly item: ContentLayoutItem;
  readonly board: ContentBoard;
  readonly state: BoardUrlState;
  readonly conditions: DynamicConditions;
  /** 화면 전체가 막혔다(꺼짐·필수 인자 없음). 위젯은 질의하지 않는다. */
  readonly blocked: boolean;
  readonly queue: QueryQueue;
  readonly labeler: Labeler;
  readonly boardTitles: ReadonlyMap<string, string>;
  readonly reloadToken: number;
  readonly onDrill: (action: DrillAction) => void;
  /** 이 자리가 데이터를 받은 시각을 화면에 알린다(화면 위 "데이터 기준 시각"). */
  readonly onFetched: (slot: string, fetchedAt: number | null) => void;
  /** S11-IA 자리 조건(§4.2 7·8번: 보기 유형, 이 자리에 붙는 알약). */
  readonly extra?: readonly IrNode[];
  /**
   * 지금 보기의 장비 유형 코드(유형 보기일 때). 카드 칩이 이것과 같으면 숨긴다 — 유형 탭에서는 탭이 말해 준다(lead 결정 2026-12-10).
   * 통합 보기·보기 없는 화면은 `undefined`(칩을 그린다).
   */
  readonly viewTypeCodes?: readonly number[];
  /** 카드 머리 범위 칩(“출발 국가로 거르지 않음”, “전체”, “방화벽으로 거름”). */
  readonly scopeNotes?: readonly string[];
  /**
   * 새 누르기 모델(J16). 위젯에 `interaction`이 있으면 화면이 준다 — 값 누르기는 이동이 아니라 제자리 거르기·메뉴·옆 패널.
   * 없거나 `null`을 돌려주면 v1처럼 `drilldown`으로 이동한다.
   */
  readonly makeInteractor?: (widget: ContentWidget, item: ContentLayoutItem, drill: DrillContext | null, pillNodes: readonly IrNode[]) => Interactor | null;
  /** `expand` 동작으로 펼친 행(이 자리의 것). */
  readonly expandedRow?: ResultRow | null;
  /** S11 보조 질의·기준선용 자리 조건(BoardGrid가 만든다). */
  readonly slot?: SlotQueryParts;
  readonly onCollapse?: () => void;
  /** 보고서(J24): 표를 모두 펼친다. */
  readonly expandTables?: boolean;
}

/** 카드 칩 유형 = 지금 보기 유형(등록된 것만 견준다). 보기 유형이 없으면 거짓. */
export function sameTypes(items: readonly { readonly code: number; readonly registered: boolean }[], viewCodes: readonly number[] | undefined): boolean {
  if (viewCodes === undefined || viewCodes.length === 0) return false;
  const chips = new Set(items.filter((item) => item.registered).map((item) => item.code));
  const view = new Set(viewCodes);
  return chips.size === view.size && [...chips].every((code) => view.has(code));
}

/** 칸 끝 아이콘(＋ − ⓘ)이 부를 동작. 쓸 수 없는 것은 빠진다. */
export interface QuickActions {
  readonly filter?: () => void;
  readonly exclude?: () => void;
  readonly peek?: () => void;
}

/** 위젯 하나의 누르기 처리(화면이 만든다). */
export interface Interactor {
  readonly act: (target: ClickTarget, pick: PickIntent) => void;
  readonly quick: (target: ClickTarget) => QuickActions;
  /** 표에서 `↑` `↓`로 옮긴 행: 옆 패널이 열려 있으면 그 행의 개체로 바꾼다(J17). */
  readonly follow: (target: ClickTarget) => void;
  /** 시계열에서 끌어 고른 구간으로 기간 좁히기(J23, `time_zoom` — 되돌리기 Ctrl+Z). */
  readonly zoom?: (fromMs: number, toMs: number) => void;
}

/** 부품이 알린 누르기 → 누른 자리. */
export interface PickInfo {
  readonly place: Place;
  readonly column: string | null;
  readonly bucket?: { readonly startMs: number; readonly spanMs: number };
  /** 표의 보이는 행(J23). */
  readonly siblings?: readonly ResultRow[];
}

const DEFAULT_PICK: PickIntent = { intent: 'default', newTab: false, x: 0, y: 0, anchor: null };

function frameHeight(h: number): number {
  return h * GRID_ROW_PX + (h - 1) * GRID_GAP_PX;
}

/** 시계열이면 화면이 그 원천의 결과에 `derive`를 적용한 행(README §4.12). 없으면 받은 행 그대로. */
function deriveOf(viz: Viz): DeriveSpec | undefined {
  return viz.kind === 'stat' || viz.kind === 'line' ? (viz.derive as DeriveSpec | undefined) : undefined;
}

/** 격자가 렌더마다 새로 만드는 값(배열·객체)은 내용으로 견준다. 나머지는 같은 참조여야 같다. */
const CONTENT_PROPS: ReadonlySet<keyof WidgetViewProps> = new Set(['extra', 'slot', 'scopeNotes', 'viewTypeCodes']);

/**
 * 카드 하나가 결과를 받으면 화면(기준 시각)이 다시 그려진다. 그때 입력이 같은 다른 카드는 다시 그리지 않는다 —
 * 큰 보드에서 갱신마다 표·차트 전체를 다시 그리지 않게(첫 적재가 카드 수의 제곱 번 렌더가 되지 않게).
 */
export function sameWidgetProps(before: WidgetViewProps, after: WidgetViewProps): boolean {
  const keys = new Set([...Object.keys(before), ...Object.keys(after)] as (keyof WidgetViewProps)[]);
  for (const key of keys) {
    const a = before[key];
    const b = after[key];
    if (Object.is(a, b)) continue;
    if (CONTENT_PROPS.has(key) && JSON.stringify(a) === JSON.stringify(b)) continue;
    return false;
  }
  return true;
}

export const WidgetView = memo(WidgetViewCard, sameWidgetProps);

function WidgetViewCard(props: WidgetViewProps) {
  const { widget, item, board, state, blocked, queue, labeler, boardTitles, reloadToken, onDrill, onFetched } = props;
  const extra = props.extra;
  const extraKey = JSON.stringify(extra ?? []);
  const conditions = useMemo<DynamicConditions>(
    () => (extra === undefined || extra.length === 0 ? props.conditions : { ...props.conditions, extra }),
    // extraKey가 extra의 내용이다 — 같은 조건이면 새 배열이라도 같은 객체를 쓴다(질의를 다시 보내지 않게).
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [props.conditions, extraKey],
  );
  // S13: 근사 백분위 칸 " (근사)"·공격 시계열 "시작한 공격 수"(approx.ts). widget이 같으면 같은 객체.
  const facts = useMemo(() => widgetQueryFacts(widget), [widget]);
  // J26: 이 카드만 다시 읽기(보조 질의·원천 실패의 "다시 시도").
  const [retry, setRetry] = useState(0);
  const retryCard = useCallback(() => setRetry((count) => count + 1), []);
  const viz = useMemo(() => {
    const raw = readViz(widget.viz);
    return raw === null ? null : relabelViz(raw, facts);
  }, [widget.viz, facts]);
  const approximate = hasApproximate(facts);
  const unavailable = widget.availability.state === 'unavailable';
  const slot = `${item.widget}@${item.x},${item.y}`;
  const load = useWidgetData({
    widget,
    board,
    state,
    conditions,
    blocked: blocked || unavailable || viz === null,
    refreshSeconds: item.refresh_s,
    queue,
    reloadToken,
    retryToken: retry,
    paramFields: item.param_fields,
    maxBuckets: viz?.kind === 'stacked_bar' ? MAX_BAR_BUCKETS : MAX_BUCKETS,
    ...(props.slot === undefined ? {} : { slot: props.slot }),
  });
  const [measureIndex, setMeasureIndex] = useState(0);
  const [asTable, setAsTable] = useState(false);
  const measures = viz !== null && 'measures' in viz ? viz.measures : [];
  const chartish = viz !== null && ['line', 'stacked_bar', 'mirror_area', 'bar', 'gantt'].includes(viz.kind);
  const fetchedAt = load.data?.fetchedAt ?? null;

  useEffect(() => {
    onFetched(slot, fetchedAt);
  }, [onFetched, slot, fetchedAt]);
  useEffect(() => () => onFetched(slot, null), [onFetched, slot]);

  const visibleRows = useMemo(() => {
    if (load.data === null || viz === null) return [];
    const screen = load.data.screenRange ?? load.data.range;
    // 점수·꼬리표가 있는 표는 행 조건을 그 뒤에 건다(§4.32 순서 — tableExtras).
    const later = (viz.kind === 'top_table' || viz.kind === 'list') && filtersAfterExtras(viz);
    const filtered =
      (viz.kind === 'top_table' || viz.kind === 'list' || viz.kind === 'stat') && !later ? applyRowFilter(load.data.rows, viz.row_filter, screen) : load.data.rows;
    // 알람 원천의 막대(README §4.35): 받은 행을 범주(·계열) 값마다 센 표로 바꾼다 — 그 값이 `row_count`다.
    if (viz.kind === 'bar' && widget.source.kind === 'alerts' && viz.value.column === 'row_count') return countByCategory(filtered, viz.category, viz.series);
    const derive = deriveOf(viz);
    return derive === undefined ? filtered : applyDerive(filtered, derive, viz.kind === 'line');
  }, [load.data, viz, widget.source.kind]);

  // list `hide_when_empty`(D12 띠): 거른 뒤 행이 없으면 자리를 비운다(README §4.9).
  if (viz?.kind === 'list' && viz.hide_when_empty === true && load.data !== null && visibleRows.length === 0) return null;

  const context: DrillContext | null =
    // 드릴다운·검색 기간은 화면 기간이다(되돌아본 기간이 아니다, §4.29).
    load.data === null ? null : { board, state, range: load.data.screenRange ?? load.data.range, conditions };
  const interactor = widget.interaction === undefined ? null : (props.makeInteractor?.(widget, item, context, conditions.extra ?? []) ?? null);
  const drill = (row: ResultRow, info: PickInfo, pick: PickIntent = DEFAULT_PICK): void => {
    if (interactor !== null) {
      interactor.act(
        {
          place: info.place,
          row,
          column: info.column,
          ...(info.bucket === undefined ? {} : { bucket: info.bucket }),
          ...(info.siblings === undefined ? {} : { siblings: info.siblings }),
        },
        pick,
      );
      return;
    }
    // v1(S11-IA 이전 server): 누르면 드릴다운 대상으로 간다. 메뉴·빼기 키는 뜻이 없다.
    if (context === null || pick.intent === 'menu' || pick.intent === 'exclude' || pick.intent === 'peek') return;
    const action = drillAction(widget.drilldown, row, info.bucket === undefined ? context : { ...context, bucket: info.bucket });
    if (action !== null) onDrill(action);
  };
  const quick =
    interactor === null
      ? undefined
      : (row: ResultRow, column: string, siblings?: readonly ResultRow[]): QuickActions =>
          interactor.quick({ place: widget.source.kind === 'search' ? 'row' : 'value', row, column, ...(siblings === undefined ? {} : { siblings }) });
  const follow = interactor === null ? undefined : (row: ResultRow): void => interactor.follow({ place: 'value', row, column: null });
  const target = interactor === null ? drillLabel(widget.drilldown, boardTitles) : null;
  const bodyHeight = frameHeight(item.h) - FRAME_CHROME_PX;
  // S11: `bind`로 인자를 묶은 질의는 그 인자로 걸린다(§4.21 — 놓는 자리는 ignore_params에 적는다). "거르지 않음"으로 보이지 않게 뺀다.
  const bound = new Set(
    widget.source.kind === 'stats'
      ? [...(widget.source.bind ?? []), ...(widget.source.inputs ?? []).flatMap((input) => input.bind)].map((entry) => entry.param)
      : [],
  );
  const notApplied = ignoredParams(board, conditions, item.param_fields).filter((param) => !bound.has(param.name));
  // 기준 시각 위젯은 화면 기간 고르개와 무관하다(§4.25) — 머리 범위 칩에 "공격 기준 ±30분".
  const anchorSpec = widget.source.kind === 'stats' ? (widget.source.time as { anchor?: { pad?: string } } | null | undefined)?.anchor : undefined;
  // S12 되돌아보기(§4.29): "지난 30일 중 처음" — 행 조건 within_range가 있을 때 "처음", 없으면 "지난 30일".
  const lookback = widget.source.kind === 'stats' ? (widget.source.time as { lookback?: string } | null | undefined)?.lookback : undefined;
  const lookbackNote =
    lookback === undefined
      ? null
      : `지난 ${lookback.replace(/d$/, '일')}${viz !== null && 'row_filter' in viz && viz.row_filter?.within_range === true ? ' 중 처음' : ''}`;
  // S12 원천 entities(§4.30): 날 단위로 넓혀 읽는다 — ⓘ에 적는다.
  const daily = widget.source.kind !== 'device_status' && widget.source.kind !== 'alerts' && widget.source.kind !== 'device_outages' && widget.source.kind !== 'alert_summary' && widget.source.request['source'] === 'entities';
  const anchorNote = anchorSpec === undefined ? null : `기준 구간 ±${anchorSpec.pad ?? '30m'}`.replace(/m$/, '분').replace(/h$/, '시간');
  const slowRaw = widget.basis === 'raw' && (load.data?.meta?.took_ms ?? 0) >= SLOW_RAW_MS;
  // 숫자 타일의 자세한 값(단위·기간·증감·평소 범위)은 카드 머리 ⓘ 하나에 합친다(J38 — 타일에 ⓘ를 따로 두지 않는다).
  const statLines =
    viz?.kind === 'stat' && load.data !== null && load.error === null && !unavailable && !blocked
      ? statDetailLines(statModel(viz, widget, load.data, visibleRows, context).tile)
      : [];
  const intrinsic = viz !== null && ['gantt', 'top_table', 'list', 'matrix', 'bar', 'stat'].includes(viz.kind);

  return (
    <CardRetryContext.Provider value={retryCard}>
    <section
      className={`cb-widget${viz?.kind === 'stat' ? ' cb-widget--stat' : ''}`}
      style={{
        gridColumn: `${item.x + 1} / span ${item.w}`,
        gridRow: `${item.y + 1} / span ${item.h}`,
        // 내용 높이로 서는 카드(간트·표·행렬·막대·숫자)는 높이를 강제하지 않는다 — 같은 줄의 카드끼리는 격자가 같은 높이로 맞춘다(§4).
        ...(intrinsic ? {} : { minHeight: frameHeight(item.h) }),
      }}
      aria-labelledby={`w-${slot}`}
    >
      <header className="cb-widget__head">
        <h2 className="cb-widget__title" id={`w-${slot}`} title={widget.title}>
          {widget.title}
        </h2>
        <HelpTip label={`${widget.title} 도움말`}>
          {statLines.map((line) => (
            <span key={line} className="ds-stat__detail">
              {line}
            </span>
          ))}
          {widget.basis === 'raw' && <span className="cb-widget__hint"> 원본 로그에서 계산한다 — 기간이 길면 느릴 수 있다.</span>}
          {daily && <span className="cb-widget__hint"> 개체 상태 표에서 날 단위로 읽는다 — 짧은 기간도 그날 전체를 센다.</span>}
          {target !== null && <span className="cb-widget__hint"> 누르면 {target} 간다.</span>}
          {interactor !== null && (
            <span className="cb-widget__hint">
              {widget.interaction?.defaults.value === 'peek'
                ? ' IP·공격명 같은 개체 값을 누르면 옆 패널, 유형·심각도 같은 범주 값을 누르면 이 화면을 그 값으로 거른다(되돌리기 Ctrl+Z).'
                : ' 값을 누르면 이 화면을 그 값으로 거른다(되돌리기 Ctrl+Z).'}{' '}
              오른쪽 누르기·Shift+F10 = 동작 메뉴.
            </span>
          )}
          {load.data?.meta !== null && load.data?.meta !== undefined && (
            <span className="cb-widget__hint">
              {' '}
              ({load.data.meta.took_ms}ms
              {'from_rollup' in load.data.meta && load.data.meta.from_rollup === true ? ' · 롤업' : ''}
              {'from_rollup' in load.data.meta ? freshnessSuffix(load.data.meta) : ''}
              {load.data.interval !== null ? ` · 간격 ${load.data.interval}` : ''})
            </span>
          )}
        </HelpTip>
        {load.data?.meta !== null && load.data?.meta !== undefined && 'from_rollup' in load.data.meta && (
          <LagChip meta={load.data.meta} />
        )}
        {notApplied.map((param) => (
          <span key={param.name} className="cb-scope" title="이 위젯은 화면 인자로 거르지 않는다(콘텐츠 ignore_params, README §4.10)">
            {param.label}로 거르지 않음
          </span>
        ))}
        {widget.group === 'integrated' &&
          !sameTypes(widget.device_types?.items ?? [], props.viewTypeCodes) &&
          (widget.device_types?.items ?? [])
            .filter((type) => type.registered)
            .map((type) => (
              // 카드 장비 유형 칩(§4.27): 통합 위젯만, 등록된 유형만. 질의 조건이 아니다.
              <span key={type.code} className="cb-typechip" title="이 카드가 쓰는 장비 유형">
                {type.display_name}
              </span>
            ))}
        {lookbackNote !== null && (
          <span className="cb-scope" title="질의는 이 기간을 되돌아보고, 표에는 처음 본 시각이 화면 기간 안인 것만 남긴다(README §4.29)">
            {lookbackNote}
          </span>
        )}
        {approximate && (
          <span className="cb-scope" title={`${APPROX_TITLE} — 백분위는 근사로 계산한다(IR §3.2)`}>
            근사
          </span>
        )}
        {anchorNote !== null && (
          <span className="cb-scope" title="이 카드는 화면 기간이 아니라 고른 공격의 시작·끝으로 기간을 정한다(README §4.25)">
            {anchorNote}
          </span>
        )}
        {(props.scopeNotes ?? []).map((note) => (
          <span key={note} className="cb-scope" title="이 카드에 붙는 화면 조건">
            {note}
          </span>
        ))}
        <span className="cb-widget__tools">
          {measures.length > 1 && (
            <SegmentedControl
              ariaLabel={`${widget.title} 값 고르기`}
              value={String(measureIndex)}
              options={measures.map((measure, at) => ({ value: String(at), label: measure.label ?? measure.column }))}
              onChange={(value) => setMeasureIndex(Number(value))}
            />
          )}
          {load.loading && load.data !== null && <span className="cb-widget__refreshing" role="status" aria-label={load.stale ? '바뀐 조건으로 읽는 중' : '다시 읽는 중'} />}
          {chartish && load.data !== null && (
            <CardMenu
              label={`${widget.title} 메뉴`}
              items={[{ key: 'table', label: asTable ? '그림으로 보기' : '표로 보기', onSelect: () => setAsTable((current) => !current) }]}
            />
          )}
        </span>
      </header>
      {widget.question.length > 0 && (
        // G8(J46): 카드가 답하는 질문을 ⓘ 안이 아니라 제목 아래 한 줄로 늘 보인다. 넘치면 자르고 전체는 title로.
        <p className="cb-widget__question" title={widget.question}>
          {widget.question}
        </p>
      )}
      <div
        className={`cb-widget__body${load.stale ? ' cb-widget__body--stale' : ''}`}
        {...(load.stale ? { 'aria-busy': true, title: '앞 조건의 값이다 — 바뀐 조건으로 읽는 중' } : {})}
      >
        {viz === null ? (
          <div className="cb-placeholder">이 콘솔이 그릴 수 없는 위젯이다 ({String(widget.viz['kind']).slice(0, 32)})</div>
        ) : unavailable ? (
          <div className="cb-placeholder" role="note">
            <span>
              <strong>데이터 없음</strong> — {widget.availability.reasons.map((reason) => reason.detail).join(' · ') || '지금 실행할 수 없다'}
            </span>
          </div>
        ) : blocked ? (
          <div className="cb-placeholder">–</div>
        ) : load.error !== null ? (
          <div className="cb-cardfail">
            <ProblemView error={load.error} />
            <button type="button" className="cb-linkbutton" onClick={retryCard}>
              다시 시도
            </button>
          </div>
        ) : load.data === null ? (
          <Skeleton label={`${widget.title} 불러오는 중`} block={viz.kind !== 'stat'} lines={1} />
        ) : EMPTY_REASON_KINDS.has(viz.kind) && RECORD_SOURCES.has(widget.source.kind) && visibleRows.length === 0 ? (
          <EmptyReason
            widget={widget}
            scopeCodes={props.viewTypeCodes ?? null}
            range={load.data.range}
            rawRows={load.data.rows.length}
            conditionText={conditionDsl(widget, conditions.extra ?? [])}
            searchHref={context === null ? null : emptySearchHref(widget, context, conditions.extra ?? [])}
          />
        ) : (
          <VizBody
            viz={viz}
            widget={widget}
            item={item}
            data={load.data}
            rows={visibleRows}
            labeler={labeler}
            measureIndex={Math.min(measureIndex, Math.max(0, measures.length - 1))}
            asTable={asTable}
            height={Math.max(80, bodyHeight)}
            drillable={widget.drilldown !== null || interactor !== null}
            interactive={interactor !== null}
            context={context}
            onDrill={drill}
            {...(quick === undefined ? {} : { quick })}
            {...(follow === undefined ? {} : { follow })}
            {...(interactor?.zoom === undefined ? {} : { onZoomRange: interactor.zoom })}
            expandedRow={props.expandedRow ?? null}
            {...(props.expandTables === true ? { expandTables: true } : {})}
            {...(props.onCollapse === undefined ? {} : { onCollapse: props.onCollapse })}
          />
        )}
      </div>
      {slowRaw && <footer className="cb-widget__foot">원본에서 계산 — 느릴 수 있음</footer>}
      {(load.data?.limitedTo ?? null) !== null && <footer className="cb-widget__foot">상위 {load.data?.limitedTo}개만 계산</footer>}
    </section>
    </CardRetryContext.Provider>
  );
}

interface VizBodyProps {
  readonly viz: Viz;
  readonly widget: ContentWidget;
  readonly item: ContentLayoutItem;
  readonly data: WidgetData;
  readonly rows: readonly ResultRow[];
  readonly labeler: Labeler;
  readonly measureIndex: number;
  readonly asTable: boolean;
  readonly height: number;
  readonly drillable: boolean;
  /** 새 누르기 모델(타일이 단추가 된다). */
  readonly interactive: boolean;
  readonly context: DrillContext | null;
  readonly onDrill: (row: ResultRow, info: PickInfo, pick?: PickIntent) => void;
  readonly quick?: (row: ResultRow, column: string, siblings?: readonly ResultRow[]) => QuickActions;
  readonly follow?: (row: ResultRow) => void;
  readonly expandedRow: ResultRow | null;
  readonly onCollapse?: () => void;
  /** 끌어 고른 구간(J23). 새 누르기 모델에서만. */
  readonly onZoomRange?: (fromMs: number, toMs: number) => void;
  /** 보고서(J24): 표를 모두 펼친다(인쇄에 상위 N 전부). */
  readonly expandTables?: boolean;
}

type StatViz = Extract<Viz, { readonly kind: 'stat' }>;

/**
 * 숫자 타일 하나의 값·비교·기준선(카드 머리 ⓘ와 타일 몸이 같은 값을 쓴다 — 따로 셈하면 둘이 어긋날 수 있다).
 * 행·이전 기간 행은 화면이 이미 거른 것이다.
 */
/** 받은 행을 `category`(+ `series`) 값마다 센 표(`row_count` 칸). 값이 없는 행은 세지 않는다. 알람 원천의 막대가 쓴다(README §4.35). */
export function countByCategory(rows: readonly ResultRow[], category: string, series: string | undefined): ResultRow[] {
  const counts = new Map<string, { row: Record<string, unknown>; n: number }>();
  for (const row of rows) {
    const value = row[category];
    if (value === null || value === undefined) continue;
    const part = series === undefined ? undefined : row[series];
    const key = JSON.stringify([value, part ?? null]);
    const hit = counts.get(key);
    if (hit !== undefined) hit.n += 1;
    else counts.set(key, { row: series === undefined ? { [category]: value } : { [category]: value, [series]: part ?? null }, n: 1 });
  }
  return [...counts.values()].map(({ row, n }) => ({ ...row, row_count: n }) as ResultRow);
}

function statModel(
  viz: StatViz,
  widget: ContentWidget,
  data: WidgetData,
  rows: readonly ResultRow[],
  context: DrillContext | null,
): { readonly tile: Parameters<typeof StatCompare>[0]; readonly foot: ReturnType<typeof tileBaseline>['foot'] } {
  const measure = viz.value;
  const spanMs = data.range.toMs - data.range.fromMs;
  const derive = viz.derive as DeriveSpec | undefined;
  // 장비 상태·알람 원천의 `row_count` = (row_filter로 거른 뒤) 받은 행 수(README §4.13·§4.35).
  const countRows = (widget.source.kind === 'device_status' || widget.source.kind === 'alerts') && measure.column === 'row_count';
  const read = (source: readonly ResultRow[] | null): number | null => {
    if (source === null) return null;
    if (countRows) return source.length;
    // 시계열 원천 타일은 `reduce`로 버킷을 모은다(§4.22 "타일과 시계열 원천").
    const value = source.some((row) => row['bucket_start'] !== undefined) ? reduceTile(source, measure.column, viz.reduce) : numeric(source[0]?.[measure.column]);
    return measure.rate === undefined ? value : toRate(value, measure.rate.multiplier, spanMs);
  };
  const current = read(rows);
  const tile = tileBaseline(viz, data, current, Date.now());
  const spark = viz.spark === true ? tileSpark(data, measure.column) : null;
  const unit = measure.unit ?? 'count';
  const previousRows = data.previous === null ? null : derive === undefined ? data.previous : applyDerive(data.previous, derive, false);
  // 기간 알람 요약(§4.36)도 지난 기간과 비교한다(stats와 같은 규칙).
  const comparing = (widget.source.kind === 'stats' || widget.source.kind === 'alert_summary') && widget.source.compare === 'previous_period';
  const period = context?.state.range.kind === 'relative' ? `지난 ${context.state.range.text}` : '고른 기간';
  // 변화 배지: 기준선이 있으면 지난주 같은 시각 대비, 없으면 이전 기간 대비 — 좋고 나쁨 색은 delta_polarity(§4.22).
  const delta = tile.delta ?? (comparing && viz.delta_polarity !== undefined ? deltaBadge(current, read(previousRows), unit, viz.delta_polarity, '이전 기간 대비') : null);
  return {
    tile: {
      // 위젯 제목이 머리줄에 있으므로 값 아래에는 "단위 · 기간"만 적는다(§6).
      caption: `${measure.label ?? unitWord(measure.unit, countRows)} · ${countRows ? '지금' : period}`,
      value: current,
      unit,
      atLeast: countRows && data.truncated,
      ...(comparing && delta === null ? { previous: read(previousRows) } : {}),
      delta,
      baseline: tile.baseline,
      spark,
      warnWhenNonzero: viz.tone === 'warn_when_nonzero',
    },
    foot: tile.foot,
  };
}

function VizBody(props: VizBodyProps) {
  const { viz, widget, item, data, rows, labeler, measureIndex, asTable, height, drillable, interactive, context, onDrill } = props;
  switch (viz.kind) {
    case 'stat': {
      const model = statModel(viz, widget, data, rows, context);
      const action = drillable && !interactive && context !== null ? drillAction(widget.drilldown, rows[0] ?? {}, context) : null;
      return (
        <>
        <StatCompare
          {...model.tile}
          // 자세한 값은 카드 머리 ⓘ에 합쳤다(J38 — 한 카드에 ⓘ 하나).
          help={false}
          {...(action?.kind === 'href' ? { href: action.href, hrefLabel: `${widget.title} 근거 보기` } : {})}
          {...(interactive
            ? { onPick: (pick: PickIntent) => onDrill(rows[0] ?? {}, { place: 'tile', column: null }, pick), pickLabel: `${widget.title}: 이 숫자의 조건으로 거르기` }
            : {})}
        />
        {model.foot !== null && <div className="cb-tablefoot">{model.foot}</div>}
        </>
      );
    }
    case 'line':
    case 'stacked_bar':
    case 'mirror_area': {
      const spanMs = bucketSpan(data);
      const shaped = shapeTimeSeries(viz, rows, data.range, spanMs, measureIndex, labeler, data.zone ?? null);
      if (asTable) {
        return (
          <ScrollTable
            label={`${widget.title} 표`}
            columns={[
              { key: 't', label: '시각' },
              ...shaped.series.map((s) => ({ key: s.key, label: `${s.side === 'down' ? '▼ ' : s.side === 'up' ? '▲ ' : ''}${s.label}`, numeric: true })),
            ]}
            rows={shaped.bucketsMs.map((startMs, at) => ({
              key: String(startMs),
              cells: [{ text: formatDateTime(startMs) }, ...shaped.series.map((s) => ({ text: formatValue(s.values[at] ?? null, shaped.unit) }))],
            }))}
            {...(drillable ? { onPick: (key: string) => {
              const at = shaped.bucketsMs.indexOf(Number(key));
              onDrill(timeSeriesPickRow(viz, shaped, at, null), { place: 'bucket', column: null, bucket: { startMs: Number(key), spanMs } });
            } } : {})}
          />
        );
      }
      const legendRoom = shaped.series.length > 1 ? LEGEND_PX : 0;
      const overlay = viz.kind === 'stacked_bar' ? null : seriesOverlay(viz, data, shaped.bucketsMs, spanMs, measureIndex, Date.now());
      return (
        <>
        {overlay?.note != null && <div className="cb-usual">{overlay.note}</div>}
        <TimeSeriesChart
          {...(overlay === null ? {} : { bands: overlay.bands, ghosts: overlay.ghosts, marks: overlay.marks })}
          mode={viz.kind === 'line' ? 'line' : viz.kind === 'stacked_bar' ? 'stacked' : 'mirror'}
          bucketsMs={shaped.bucketsMs}
          bucketSpanMs={spanMs}
          series={shaped.series}
          unit={shaped.unit}
          height={Math.max(80, height - legendRoom)}
          label={widget.title}
          {...(viz.kind === 'mirror_area' ? { upLabel: labeler.label(viz.split.column, viz.split.up), downLabel: labeler.label(viz.split.column, viz.split.down) } : {})}
          {...(props.onZoomRange === undefined
            ? {}
            : { onRange: (from: number, to: number) => props.onZoomRange?.(shaped.bucketsMs[from] ?? 0, (shaped.bucketsMs[to] ?? 0) + spanMs) })}
          {...(drillable
            ? {
                onPick: (bucketIndex: number, seriesKey: string | null, pick?: PickIntent) =>
                  onDrill(
                    timeSeriesPickRow(viz, shaped, bucketIndex, seriesKey),
                    { place: 'bucket', column: null, bucket: { startMs: shaped.bucketsMs[bucketIndex] ?? 0, spanMs } },
                    pick,
                  ),
              }
            : {})}
        />
        {overlay?.foot != null && <div className="cb-tablefoot">{overlay.foot}</div>}
        </>
      );
    }
    case 'bar': {
      const shaped = shapeBars(viz, rows, labeler);
      const pick = (categoryKey: string, seriesKey: string | null, intent?: PickIntent): void => {
        const row: Record<string, unknown> = { [viz.category]: shaped.categoryValues.get(categoryKey) };
        const withSeries = viz.series !== undefined && seriesKey !== null && shaped.seriesValues.has(seriesKey);
        if (withSeries && viz.series !== undefined) row[viz.series] = shaped.seriesValues.get(seriesKey ?? '');
        // 막대 하나 = 범주 값, 조각 = 범주 + 계열(두 값 함께, 짝 문서 §2.3).
        onDrill(row, { place: 'value', column: withSeries ? null : viz.category }, intent);
      };
      if (asTable) {
        return (
          <ScrollTable
            label={`${widget.title} 표`}
            columns={[{ key: 'c', label: labeler.title(viz.category) }, ...shaped.series.map((s) => ({ key: s.key, label: s.label, numeric: true }))]}
            rows={shaped.categories.map((category) => ({
              key: category.key,
              cells: [{ text: category.label }, ...category.values.map((value) => ({ text: formatValue(value, viz.value.unit ?? 'count') }))],
            }))}
            {...(drillable ? { onPick: (key: string) => pick(key, null) } : {})}
          />
        );
      }
      return (
        <CategoryBarChart
          categories={shaped.categories}
          series={viz.series === undefined ? shaped.series.slice(0, 1) : shaped.series}
          unit={viz.value.unit ?? 'count'}
          orientation={viz.orientation ?? 'horizontal'}
          label={widget.title}
          {...(drillable ? { onPick: pick } : {})}
        />
      );
    }
    case 'matrix': {
      const shaped = shapeMatrix(viz, rows, labeler);
      return (
        <HeatMatrix
          xs={shaped.xs}
          ys={shaped.ys}
          values={shaped.values}
          unit={viz.value.unit ?? 'count'}
          xTitle={labeler.title(viz.x)}
          yTitle={labeler.title(viz.y)}
          label={widget.title}
          {...(drillable
            ? {
                onPick: (xKey: string, yKey: string, intent?: PickIntent) =>
                  onDrill({ [viz.x]: shaped.raw.get(xKey), [viz.y]: shaped.raw.get(yKey) }, { place: 'value', column: null }, intent),
              }
            : {})}
        />
      );
    }
    case 'gantt':
      return <GanttBody viz={viz} widget={widget} data={data} rows={rows} labeler={labeler} asTable={asTable} drillable={drillable} onDrill={(row, pick) => onDrill(row, { place: 'value', column: null }, pick)} />;
    case 'top_table':
    case 'list': {
      const extras = needsTableExtras(viz) ? tableExtras(viz, data, rows) : null;
      if (extras?.error != null) return <AuxFailure failed={extras.failed} />;
      return (
        <TableBody
          {...(extras === null ? {} : { extras })}
          viz={viz}
          widget={widget}
          rows={rows}
          limit={props.expandTables === true ? EXPANDED_TABLE_ROWS : item.w === 12 ? WIDE_TABLE_ROWS : TABLE_ROWS}
          truncated={data.truncated}
          labeler={labeler}
          drillable={drillable}
          onDrill={(row, column, pick, siblings) =>
            onDrill(row, { place: widget.source.kind === 'search' ? 'row' : 'value', column, ...(siblings === undefined ? {} : { siblings }) }, pick)
          }
          {...(props.quick === undefined ? {} : { quick: props.quick })}
          {...(props.follow === undefined ? {} : { follow: props.follow })}
          expandedRow={props.expandedRow}
          {...(props.onCollapse === undefined ? {} : { onCollapse: props.onCollapse })}
        />
      );
    }
    case 'chain':
      if (data.aux === undefined && rows.length === 0) return <div className="cb-placeholder">값을 넣으면 보인다</div>;
      return <ChainBody viz={viz} data={data} labeler={labeler} widget={widget} context={context} />;
    case 'phase_compare':
      return <PhaseBody viz={viz} data={data} label={widget.title} />;
    case 'layers':
      return <LayersBody viz={viz} data={data} labeler={labeler} height={height} label={widget.title} {...(props.onZoomRange === undefined ? {} : { onZoomRange: props.onZoomRange })} />;
    case 'event_strip':
      return (
        <EventStripBody
          viz={viz}
          data={data}
          labeler={labeler}
          label={widget.title}
          {...(drillable
            ? {
                // 점 = 버킷(기본 time_zoom, 메뉴에 줄 값 거르기·검색), 막대 = 그 행(공격 — 기본 peek, §4.31).
                onPickDot: (row: ResultRow, bucket: { startMs: number; spanMs: number }, pick?: PickIntent) => onDrill(row, { place: 'bucket', column: null, bucket }, pick),
                onPickSpan: (row: ResultRow, pick?: PickIntent) => onDrill(row, { place: 'value', column: null }, pick),
              }
            : {})}
        />
      );
    case 'heatmap_week':
      return (
        <HeatmapWeekBody
          viz={viz}
          data={data}
          label={widget.title}
          {...(drillable
            ? {
                // 칸 = 그 (요일, 시)의 버킷들 — 거르기가 아니라 검색·이동(§4.26). 그냥 누르면 메뉴로 고르게 한다(가장 최근 버킷).
                onPick: (bucketMs: number, pick?: PickIntent) =>
                  onDrill({ bucket_start: new Date(bucketMs).toISOString() }, { place: 'bucket', column: null, bucket: { startMs: bucketMs, spanMs: 3_600_000 } }, {
                    ...(pick ?? { newTab: false, x: 0, y: 0, anchor: null }),
                    intent: 'menu',
                  }),
              }
            : {})}
        />
      );
    default: {
      const exhaustive: never = viz;
      return <div className="cb-placeholder">{String(exhaustive)}</div>;
    }
  }
}

function GanttBody({
  viz,
  widget,
  data,
  rows,
  labeler,
  asTable,
  drillable,
  onDrill,
}: {
  readonly viz: GanttViz;
  readonly widget: ContentWidget;
  readonly data: WidgetData;
  readonly rows: readonly ResultRow[];
  readonly labeler: Labeler;
  readonly asTable: boolean;
  readonly drillable: boolean;
  readonly onDrill: (row: ResultRow, pick?: PickIntent) => void;
}) {
  const shaped = shapeGantt(viz, rows, labeler, () => undefined);
  const pickBar = (key: string, pick?: PickIntent): void => {
    const row = shaped.source.get(key);
    if (row !== undefined) onDrill(row, pick);
  };
  if (asTable) {
    return (
      <ScrollTable
        label={`${widget.title} 표`}
        columns={[
          { key: 'r', label: labeler.title(viz.row) },
          { key: 'b', label: viz.label ?? viz.bar },
          { key: 's', label: '시작' },
          { key: 'e', label: '끝' },
        ]}
        rows={shaped.bars.map((bar) => ({
          key: bar.key,
          cells: [
            { text: shaped.rows.find((row) => row.key === bar.rowKey)?.label ?? null },
            { text: bar.label },
            { text: formatDateTime(bar.startMs) },
            { text: bar.endMs === null ? '진행 중' : formatDateTime(bar.endMs) },
          ],
        }))}
        {...(drillable ? { onPick: pickBar } : {})}
      />
    );
  }
  return (
    <GanttChart
      rows={shaped.rows}
      bars={shaped.bars}
      fromMs={data.range.fromMs}
      toMs={data.range.toMs}
      nowMs={data.range.toMs}
      label={widget.title}
      {...(drillable ? { onPick: (bar: { key: string }, pick?: PickIntent) => pickBar(bar.key, pick) } : {})}
    />
  );
}

function TableBody({
  viz,
  widget,
  rows,
  limit,
  truncated,
  labeler,
  drillable,
  onDrill,
  quick,
  follow,
  expandedRow,
  onCollapse,
  extras,
}: {
  /** S11 점수·행 추이·순위 변화(그린 행·칸을 바꾼다). */
  readonly extras?: TableExtras;
  readonly viz: TopTableViz | ListViz;
  readonly widget: ContentWidget;
  readonly rows: readonly ResultRow[];
  /** 카드에 보일 행 수. 넘는 행은 "더 보기 ›"(옆 패널)에서. */
  readonly limit: number;
  /** 원천이 잘린 결과다(실행 계층 상한). 발에 알린다. */
  readonly truncated: boolean;
  readonly labeler: Labeler;
  readonly drillable: boolean;
  readonly onDrill: (row: ResultRow, column: string | null, pick?: PickIntent, siblings?: readonly ResultRow[]) => void;
  readonly quick?: (row: ResultRow, column: string, siblings?: readonly ResultRow[]) => QuickActions;
  readonly follow?: (row: ResultRow) => void;
  readonly expandedRow: ResultRow | null;
  readonly onCollapse?: () => void;
}) {
  // list `highlight_new`: 앞선 새로고침에 없던 행을 강조한다. 처음 받은 결과는 강조하지 않는다.
  const seen = useRef<Set<string> | null>(null);
  const [more, setMore] = useState(false);
  const highlight = viz.kind === 'list' && viz.highlight_new === true;
  const previous = highlight ? seen.current : null;
  const shownRows = extras?.rows ?? rows;
  const shown: RankRow[] = extras === undefined ? tableRows(viz.columns, rows, labeler, previous) : extras.rankRows(labeler, previous);
  useEffect(() => {
    if (highlight) seen.current = new Set(rows.map((row) => rowIdentity(viz.columns, row)));
  }, [highlight, rows, viz.columns]);
  const pick = drillable
    ? quick !== undefined
      ? {
          // 새 누르기 모델: 칸마다 누르고(그 칸의 값), 행 초점에서 키, 칸 끝 ＋ − ⓘ.
          onCellPick: (key: string, column: string | null, intent: PickIntent) => {
            const row = shownRows[Number(key)];
            if (row === undefined) return;
            onDrill(row, column, intent, shownRows.slice(0, limit));
          },
          onRowStep: (key: string) => {
            const row = shownRows[Number(key)];
            if (row !== undefined) follow?.(row);
          },
          cellExtra: (key: string, column: string) => {
            const row = shownRows[Number(key)];
            if (row === undefined) return null;
            return <CellActions actions={quick(row, column, shownRows.slice(0, limit))} value={labeler.label(column, row[column])} />;
          },
        }
      : {
          onPick: (key: string) => {
            const row = shownRows[Number(key)];
            if (row === undefined) return;
            setMore(false);
            onDrill(row, null);
          },
        }
    : {};
  const columns = extras?.columns ?? tableColumns(viz.columns);
  return (
    <>
      <RankTable
        columns={columns}
        rows={shown.slice(0, limit)}
        label={widget.title}
        tone={viz.kind === 'list' && viz.tone === 'alert' ? 'alert' : 'neutral'}
        empty={<div className="cb-placeholder">{viz.row_filter === undefined ? '이 기간에 해당 행이 없다' : '조건에 맞는 행이 없다'}</div>}
        {...pick}
      />
      {(shown.length > limit || truncated) && (
        <div className="cb-tablefoot">
          <span>
            {shown.length}개 중 {Math.min(limit, shown.length)}개{truncated ? ' · 원천 상한에서 잘림' : ''}
          </span>
          {shown.length > limit && (
            <button type="button" className="cb-more" onClick={() => setMore(true)}>
              더 보기 ›
            </button>
          )}
        </div>
      )}
      {expandedRow !== null && rows.includes(expandedRow) && <ExpandedRow row={expandedRow} labeler={labeler} {...(onCollapse === undefined ? {} : { onCollapse })} />}
      {more && (
        <Flyout title={widget.title} label={`${widget.title} 전체`} onClose={() => setMore(false)}>
          <RankTable columns={columns} rows={shown} label={`${widget.title} 전체`} {...pick} />
        </Flyout>
      )}
    </>
  );
}

/** 칸 끝 아이콘(짝 문서 §2.3: 마우스를 올리거나 초점이 오면 보인다): ＋ 이 값만 · − 빼기 · ⓘ 옆 패널. */
function CellActions({ actions, value }: { readonly actions: QuickActions; readonly value: string }) {
  if (actions.filter === undefined && actions.exclude === undefined && actions.peek === undefined) return null;
  const button = (label: string, glyph: string, run: (() => void) | undefined) =>
    run === undefined ? null : (
      <button
        type="button"
        className="cb-cellact"
        aria-label={`${label}: ${value}`}
        title={label}
        onClick={(event) => {
          event.stopPropagation();
          run();
        }}
        onContextMenu={(event) => event.stopPropagation()}
        onKeyDown={(event) => event.stopPropagation()}
      >
        {glyph}
      </button>
    );
  return (
    <span className="cb-cellacts">
      {button(ACTION_TEXT.filter, '＋', actions.filter)}
      {button(ACTION_TEXT.exclude, '−', actions.exclude)}
      {button(ACTION_TEXT.peek, 'ⓘ', actions.peek)}
    </span>
  );
}

/** `expand`(README §4.18): 검색 행을 제자리에서 펼친다 — 필드 전체. 값은 글자로만 그린다. */
function ExpandedRow({ row, labeler, onCollapse }: { readonly row: ResultRow; readonly labeler: Labeler; readonly onCollapse?: () => void }) {
  const entries = Object.entries(row).filter(([, value]) => value !== null && value !== undefined && value !== '');
  return (
    <div className="cb-expanded" role="region" aria-label="펼친 행">
      <div className="cb-expanded__head">
        <strong>행 상세</strong>
        {onCollapse !== undefined && (
          <button type="button" className="cb-linkbutton" onClick={onCollapse}>
            접기
          </button>
        )}
      </div>
      <dl>
        {entries.slice(0, 64).map(([name, value]) => (
          <div key={name} className="cb-expanded__row">
            <dt>{labeler.title(name)}</dt>
            <dd>{labeler.label(name, value)}</dd>
          </div>
        ))}
      </dl>
    </div>
  );
}

/** 단위 낱말(숫자 타일의 값 아래). */
function unitWord(unit: string | undefined, devices: boolean): string {
  if (devices) return '대';
  switch (unit) {
    case 'percent':
      return '비율';
    case 'eps':
      return '초당 건수';
    case 'bps':
    case 'pps':
      return '속도';
    case 'seconds':
      return '시간';
    default:
      return '건';
  }
}

function ScrollTable(props: {
  readonly label: string;
  readonly columns: readonly { key: string; label: string; numeric?: boolean }[];
  readonly rows: readonly RankRow[];
  readonly onPick?: (key: string) => void;
}) {
  return (
    <div className="cb-scroll">
      <RankTable {...props} />
    </div>
  );
}

/** 위젯 도움말 끝에 붙는 신선도(H39, "롤업 기준 hh:mm(최대 n분 지연)"). 서버가 모르면 붙이지 않는다. */
function freshnessSuffix(meta: FreshnessMeta): string {
  const text = freshnessText(meta, Date.now());
  return text === null ? '' : ` · ${text}`;
}

/**
 * 눈에 띄게 늦은 숫자만 카드 머리에 칩으로 보인다(H39). 평소(저장 지연 수 초)에는 도움말에만 두어 화면을 어지럽히지 않는다 — 저장
 * 지연 알람(sys.ingest_backlog 60초)보다 넉넉한 5분부터다.
 */
const LAG_CHIP_SECONDS = 300;

function LagChip({ meta }: { readonly meta: FreshnessMeta }) {
  const delay = freshnessDelaySeconds(meta, Date.now());
  const text = freshnessText(meta, Date.now());
  if (delay === null || text === null || delay < LAG_CHIP_SECONDS) return null;
  return (
    <span className="cb-scope" title="이 시각 뒤에 발생한 로그는 아직 저장되지 않아 숫자에 없다">
      {text}
    </span>
  );
}
