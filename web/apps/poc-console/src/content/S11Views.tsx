/**
 * S11 그림(J15, spec/content/README.md §4.22~§4.28): 기준선(타일·시계열), 위험 점수 표, 단계 잇기, 공격 전·중·후, 겹쳐 그리기, 요일 × 시간.
 *
 * 계산은 `compute/`의 순수 함수가, 그리기는 design-system 부품이 한다. 이 파일은 둘을 잇고 실패·일부 결과를 §4.28 규칙대로 그린다.
 */
import { useState, type ReactNode } from 'react';
import type {
  ChainViz,
  ContentWidget,
  EventStripViz,
  DeltaPolarity,
  HeatmapWeekViz,
  LayersViz,
  LineViz,
  MirrorAreaViz,
  PhaseCompareViz,
  ListViz,
  StatViz,
  TopTableViz,
  VizBaseline,
} from '@web/api-client';
import { formatDateTime } from '@web/api-client';
import {
  EventStrip,
  HeatMatrix,
  RankTable,
  TimeSeriesChart,
  formatValue,
  matrixKey,
  type ChartBand,
  type ChartGhost,
  type ChartMark,
  type ChartShade,
  type DeltaBadge,
  compactPercent,
  type PickIntent,
  type RankRow,
  type StatBaseline,
  type ValueUnit,
} from '@web/design-system';
import {
  bandOf,
  badDeviation,
  collectingDays,
  deviationColor,
  deviationOf,
  deviationText,
  hourlyValues,
  polarityOf,
  seriesBand,
  tileBand,
  usableWeeks,
  weeksBefore,
  withDefaults,
  type Band,
} from './compute/baseline.ts';
import { AuxFailure, failedInputs, type FailedInput } from './CardFailure.tsx';
import { evaluateChain, stageEvidence, verdictText, type ChainRow } from './compute/chain.ts';
import { searchHref, type DrillContext } from './drilldown.ts';
import { phaseRatio, phaseRow, type PhaseCells } from './compute/phase.ts';
import { isReasonList, reasonText, computeScores, type ExpandedScore } from './compute/score.ts';
import { matchesAll, timeMs } from './compute/rows.ts';
import { WEEKDAY_LABELS, foldWeek, rankChangeText, rankChanges, rowTrends } from './compute/week.ts';
import { applyTags, tagLabels } from './compute/tags.ts';
import { applyRowFilter, intervalMs, numeric, toRate, type ResultRow } from './model.ts';
import { bucketList } from './report.ts';
import { shapeTimeSeries, tableColumns, tableRows, type Labeler } from './shape.ts';
import type { WidgetData } from './useWidgetData.ts';

// --- 타일 ------------------------------------------------------------------------------------------------------

/** 시계열 원천 타일의 값(`reduce`: sum·max·last). 시계열이 아니면 첫 행 칸. */
export function reduceTile(rows: readonly ResultRow[], column: string, reduce: StatViz['reduce']): number | null {
  const timed = rows.filter((row) => row['bucket_start'] !== undefined);
  if (timed.length === 0) return numeric(rows[0]?.[column]);
  const byBucket = bucketSums(timed, column);
  const values = [...byBucket.entries()].sort((a, b) => a[0] - b[0]).map(([, value]) => value);
  if (values.length === 0) return 0;
  switch (reduce ?? 'sum') {
    case 'max':
      return Math.max(...values);
    case 'last':
      return values.at(-1) ?? null;
    default:
      return values.reduce((sum, value) => sum + value, 0);
  }
}

function bucketSums(rows: readonly ResultRow[], column: string, where?: VizBaseline['where']): Map<number, number> {
  const out = new Map<number, number>();
  for (const row of rows) {
    if (where !== undefined && !matchesAll(row, where)) continue;
    const at = timeMs(row['bucket_start']);
    const value = numeric(row[column]);
    if (at === null || value === null) continue;
    out.set(at, (out.get(at) ?? 0) + value);
  }
  return out;
}

/** 타일 작은 추이: 기간의 버킷마다 값(빈 버킷 0, 끝나지 않은 마지막 빈 버킷은 `null`). */
export function tileSpark(data: WidgetData, column: string): (number | null)[] | null {
  if (data.interval === null) return null;
  const step = intervalMs(data.interval);
  const sums = bucketSums(data.rows, column);
  const buckets = bucketList(data.range, step, data.zone ?? null);
  return buckets.map((bucket, at) => sums.get(bucket) ?? (at === buckets.length - 1 && bucket + step > data.range.toMs ? null : 0));
}

const DIRECTION_WORD = { up: '많음', down: '적음' } as const;

/** 좋고 나쁨 배지(지난주 대비 또는 이전 기간 대비). 값이 없거나 비교 값이 0이면 "비교 불가". */
export function deltaBadge(current: number | null, before: number | null, unit: ValueUnit, polarity: DeltaPolarity | undefined, against: string, basis: string = against): DeltaBadge | null {
  if (current === null) return null;
  if (before === null || (before === 0 && unit !== 'percent')) return { text: `${against}: 비교 불가`, tone: 'neutral', spoken: `${against} 비교 불가`, amount: null, basis };
  const delta = current - before;
  const direction = delta >= 0 ? 'up' : 'down';
  const tone = delta === 0 ? 'neutral' : polarityOf(polarity, direction);
  const sign = delta > 0 ? '▲ +' : delta < 0 ? '▼ −' : '– ';
  const magnitude = unit === 'percent' ? `${Math.abs(delta).toFixed(1)}%p` : formatValue(Math.abs(delta), unit);
  const pct = unit === 'percent' || before === 0 ? '' : ` (${delta >= 0 ? '+' : '−'}${Math.abs((delta / before) * 100).toFixed(1)}%)`;
  const word = tone === 'bad' ? ' — 나쁨' : tone === 'good' ? ' — 좋음' : '';
  // 타일 칩(J35)은 비율 하나만: 비율 지표는 %p, 비교 값이 0인 비율은 크기 그대로.
  const amount = unit === 'percent' || before === 0 ? magnitude : compactPercent((delta / before) * 100);
  const arrow = delta > 0 ? '▲' : delta < 0 ? '▼' : '–';
  return { text: `${against} ${sign}${magnitude}${pct}`, tone, spoken: `${against}보다 ${delta === 0 ? '같음' : DIRECTION_WORD[direction]}${word}`, arrow, amount, basis };
}

export interface TileBaselineResult {
  readonly baseline: StatBaseline | null;
  readonly delta: DeltaBadge | null;
  /** 탭 머리 "!": 나쁜 쪽으로 벗어났다(§4.22). */
  readonly badOutside: boolean;
  /** 발 문구("평소 = 지난 2주", "평소 범위를 읽지 못했습니다"). */
  readonly foot: string | null;
}

/** 타일 기준선(§4.22 타일 띠·변화 배지는 지난주 같은 시각 대비). */
export function tileBaseline(viz: StatViz, data: WidgetData, value: number | null, nowMs: number): TileBaselineResult {
  const base = data.baseline;
  if (viz.baseline === undefined || base === null || base === undefined) return { baseline: null, delta: null, badOutside: false, foot: null };
  const settings = withDefaults(viz.baseline);
  const unit = (viz.value.unit ?? 'count') as ValueUnit;
  const spanMs = data.range.toMs - data.range.fromMs;
  const toUnit = (raw: number): number => (viz.value.rate === undefined ? raw : (toRate(raw, viz.value.rate.multiplier, spanMs) ?? raw));
  const lastWeekValue = base.lastWeek === null ? null : (() => {
    const raw = reduceTile(base.lastWeek, viz.value.column, viz.reduce);
    return raw === null ? null : toUnit(raw);
  })();
  const delta = base.lastWeek === null ? null : deltaBadge(value, lastWeekValue, unit, viz.delta_polarity, '지난주 같은 시각 대비', '지난주 대비');
  if (base.failed || base.hourly === null || base.dataStartMs === undefined) {
    return { baseline: null, delta, badOutside: false, foot: '평소 범위를 읽지 못했습니다 · 다시 시도' };
  }
  const weeks = usableWeeks(base.dataStartMs, data.range.fromMs, settings.weeks);
  if (weeks === 0) {
    return { baseline: { rangeText: null, deviation: null, note: `기준선 쌓는 중(${collectingDays(base.dataStartMs, nowMs)}일)`, band: null }, delta, badOutside: false, foot: null };
  }
  const hourly = hourlyValues(base.hourly, settings.measure ?? viz.value.column, settings.where);
  const raw = tileBand(data.range.fromMs, data.range.toMs, hourly, weeks, settings);
  const band = raw === null ? null : { center: toUnit(raw.center), low: toUnit(raw.low), high: toUnit(raw.high) };
  const deviation = deviationOf(value, band);
  const format = (v: number): string => formatValue(v, unit);
  return {
    baseline: {
      rangeText: band === null ? null : `평소 ${format(band.low)}~${format(band.high)}`,
      deviation: deviation === null || band === null || value === null ? null : { text: deviationText(value, band, format), tone: deviationColor(viz.delta_polarity, deviation), direction: deviation },
      note: null,
      band: band === null ? null : { low: band.low, high: band.high },
    },
    delta,
    badOutside: badDeviation(viz.delta_polarity, deviation),
    foot: weeks < settings.weeks ? `평소 = 지난 ${weeks}주` : null,
  };
}

// --- 시계열 띠 -----------------------------------------------------------------------------------------------------

export interface SeriesOverlay {
  readonly bands: readonly ChartBand[];
  readonly ghosts: readonly ChartGhost[];
  readonly marks: readonly ChartMark[];
  readonly note: string | null;
  readonly foot: string | null;
}

const EMPTY_OVERLAY: SeriesOverlay = { bands: [], ghosts: [], marks: [], note: null, foot: null };

/**
 * 시계열 띠·지난주 선·띠 밖 점(§4.22). 선은 `where`에 맞는 행의 값, 거울은 `split.up`·`down`마다 따로.
 * 그리는 값과 같은 단위(측정 `rate`)로 바꿔 그린다.
 */
export function seriesOverlay(viz: LineViz | MirrorAreaViz, data: WidgetData, bucketsMs: readonly number[], spanMs: number, measureIndex: number, nowMs: number): SeriesOverlay {
  const base = data.baseline;
  if (viz.baseline === undefined || base === null || base === undefined) return EMPTY_OVERLAY;
  const settings = withDefaults(viz.baseline);
  const measure = viz.measures[measureIndex] ?? viz.measures[0];
  const column = settings.measure ?? measure?.column ?? 'count';
  const toUnit = (raw: number | null): number | null => (raw === null ? null : measure?.rate === undefined ? raw : toRate(raw, measure.rate.multiplier, spanMs));
  const sides: { side?: 'up' | 'down'; where: VizBaseline['where'] }[] =
    viz.kind === 'mirror_area'
      ? [
          { side: 'up', where: [...(settings.where ?? []), { column: viz.split.column, equals: viz.split.up }] },
          { side: 'down', where: [...(settings.where ?? []), { column: viz.split.column, equals: viz.split.down }] },
        ]
      : [{ where: settings.where }];
  const ghosts: ChartGhost[] = [];
  if (base.lastWeek !== null) {
    for (const entry of sides) {
      const sums = bucketSums(base.lastWeek, column, entry.where);
      ghosts.push({ label: '지난주', ...(entry.side === undefined ? {} : { side: entry.side }), values: bucketsMs.map((bucket) => toUnit(sums.get(weeksBefore(bucket, 1)) ?? 0)) });
    }
  }
  if (base.failed || base.hourly === null || base.dataStartMs === undefined) return { bands: [], ghosts, marks: [], note: null, foot: '평소 범위를 읽지 못했습니다 · 다시 시도' };
  const weeks = usableWeeks(base.dataStartMs, data.range.fromMs, settings.weeks);
  if (weeks === 0) return { bands: [], ghosts, marks: [], note: `기준선 쌓는 중(${collectingDays(base.dataStartMs, nowMs)}일)`, foot: null };
  const bands: ChartBand[] = [];
  const marks: ChartMark[] = [];
  for (const entry of sides) {
    const hourly = hourlyValues(base.hourly, column, entry.where);
    const raw = seriesBand(bucketsMs, spanMs, hourly, weeks, settings);
    const converted = raw.map((band): Band | null => (band === null ? null : { center: toUnit(band.center) ?? 0, low: toUnit(band.low) ?? 0, high: toUnit(band.high) ?? 0 }));
    bands.push({ ...(entry.side === undefined ? {} : { side: entry.side }), low: converted.map((band) => band?.low ?? null), high: converted.map((band) => band?.high ?? null) });
    const current = bucketSums(data.rows, column, entry.where);
    bucketsMs.forEach((bucket, index) => {
      // 끝나지 않은 마지막 버킷은 견주지 않는다(값이 아직 다 오지 않았다).
      if (bucket + spanMs > data.range.toMs) return;
      const value = toUnit(current.get(bucket) ?? 0);
      const deviation = deviationOf(value, converted[index] ?? null);
      if (deviation === null || value === null) return;
      marks.push({ index, value, tone: deviationColor(viz.delta_polarity, deviation), direction: deviation, ...(entry.side === undefined ? {} : { side: entry.side }) });
    });
  }
  return { bands, ghosts, marks, note: null, foot: weeks < settings.weeks ? `평소 = 지난 ${weeks}주` : null };
}

// --- 위험 점수 표·행 추이·순위 변화 -----------------------------------------------------------------------------------

export interface TableExtras {
  readonly rows: readonly ResultRow[];
  /** 그릴 칸(점수 이유 칸은 칩, 추이·변화 칸이 끝에 붙는다). */
  readonly rankRows: (labeler: Labeler, seen: ReadonlySet<string> | null) => RankRow[];
  readonly columns: ReturnType<typeof tableColumns>;
  readonly error: string | null;
  /** 실패한 보조 질의(J26) — 카드가 이름·사유·다시 시도를 그린다. */
  readonly failed: readonly FailedInput[];
}

/** 순위 표의 S11 계산(점수·행 추이·순위 변화). 점수 보조 질의가 하나라도 실패하면 오류(§4.28 — 일부로 판정하면 뜻이 바뀐다). */
/** 표에 S11·S12 계산이 있는가(점수·행 추이·순위 변화·꼬리표). */
export function needsTableExtras(viz: TopTableViz | ListViz): boolean {
  return viz.tags !== undefined || (viz.kind === 'top_table' && (viz.score !== undefined || viz.row_trend !== undefined || viz.rank_change === true));
}

/** 점수·꼬리표가 있으면 `row_filter`를 그 뒤에 건다(§4.32 순서) — 화면은 원천 행을 거르지 않고 넘긴다. */
export function filtersAfterExtras(viz: TopTableViz | ListViz): boolean {
  return viz.tags !== undefined || (viz.kind === 'top_table' && viz.score !== undefined);
}

export function tableExtras(viz: TopTableViz | ListViz, data: WidgetData, baseRows: readonly ResultRow[]): TableExtras {
  const aux = data.aux ?? new Map();
  let rows = baseRows;
  let error: string | null = null;
  let failed: FailedInput[] = [];
  if (viz.kind === 'top_table' && viz.score !== undefined) {
    const score = viz.score as unknown as ExpandedScore;
    const needed = new Set(score.columns.map((column) => column.input ?? 'main').filter((id) => id !== 'main'));
    failed = failedInputs(aux, needed);
    if (failed.length > 0) error = '일부 질의 실패 — 다시 시도';
    else {
      const inputs = new Map([...needed].map((id) => [id, aux.get(id)?.rows ?? []] as const));
      // S14: 점수 칸 within_range는 화면 기간으로(되돌아보기로 질의 기간이 길어져도).
      const screen = data.screenRange ?? data.range;
      rows = computeScores(score, baseRows, inputs, { fromMs: screen.fromMs, toMs: screen.toMs });
    }
  }
  // ② 꼬리표 → ③ 행 조건(꼬리표 칸을 볼 수 있다, §4.32).
  if (viz.tags !== undefined) rows = applyTags(rows, viz.tags);
  if (filtersAfterExtras(viz)) rows = [...applyRowFilter(rows, viz.row_filter, data.screenRange ?? data.range)];
  const labels = viz.tags === undefined ? null : tagLabels(viz.tags);
  const columns = tableColumns(viz.columns);
  const rowTrend = viz.kind === 'top_table' ? viz.row_trend : undefined;
  const trendKey = rowTrend?.key;
  let trends: Map<string, (number | null)[]> | null = null;
  if (rowTrend !== undefined) {
    const trend = aux.get(rowTrend.input);
    if (trend?.rows != null && trend.interval !== null) {
      trends = rowTrends(trend.rows, rowTrend.key, rowTrend.column, bucketList(trend.range, intervalMs(trend.interval), data.zone ?? null));
    }
    columns.push({ key: '__trend', label: rowTrend.label ?? '추이' });
  }
  const rankKey = viz.columns[0]?.column;
  const changes = viz.kind === 'top_table' && viz.rank_change === true && rankKey !== undefined ? rankChanges(rows, data.previous, rankKey) : null;
  if (changes !== null) columns.push({ key: '__rank', label: '변화' });
  const reasonsColumn = viz.kind === 'top_table' ? viz.score?.reasons : undefined;
  return {
    rows,
    columns,
    error,
    failed,
    rankRows: (labeler, seen) =>
      tableRows(viz.columns, rows, labeler, seen).map((row, at) => {
        const source = rows[at] ?? {};
        const cells = row.cells.map((cell, index) => {
          const column = viz.columns[index]?.column;
          if (column !== undefined && column === reasonsColumn) {
            const reasons = source[column];
            return { text: null, chips: isReasonList(reasons) ? reasons.map(reasonText) : [] };
          }
          // 꼬리표 칸: 라벨 칩(색 + 글자, 색만으로 알리지 않는다). 값 없음은 빈 칸.
          if (labels !== null && column !== undefined && column === viz.tags?.name) {
            const tag = source[column];
            const found = typeof tag === 'string' ? labels.get(tag) : undefined;
            return found === undefined ? { text: null, chips: [] } : { text: null, chips: [found.label], chipTones: [found.tone] };
          }
          return cell;
        });
        if (rowTrend !== undefined) {
          const id = trendKey === undefined ? null : source[trendKey];
          const values = trends === null || id === null || id === undefined ? null : (trends.get(typeof id === 'string' ? id : JSON.stringify(id)) ?? null);
          cells.push({ text: null, spark: values });
        }
        if (changes !== null) cells.push({ text: rankChangeText(changes[at] ?? null) });
        return { ...row, cells };
      }),
  };
}

// --- 단계 잇기 ------------------------------------------------------------------------------------------------------

/** 근거 표에 보일 행 수 상한(J23) — 더 보려면 검색으로. */
const EVIDENCE_ROWS = 20;

const ISO_TIME = /^\d{4}-\d{2}-\d{2}T/;
const IP_TEXT = /^(\d{1,3}\.){3}\d{1,3}$|:/;

function literalOf(value: unknown): { readonly type: string; readonly value: string | number } | null {
  if (typeof value === 'number' && Number.isFinite(value)) return { type: Number.isInteger(value) ? 'int64' : 'double', value };
  if (typeof value === 'string' && value.length > 0) return { type: IP_TEXT.test(value) ? 'ip' : 'string', value };
  return null;
}

/**
 * 단계 근거의 검색 주소(README §4.24 "근거로 가기"): 그 단계 질의의 펼친 조건 + 묶은 인자(`bind` — 방향이 있는 IP) + 키 값(`eq`) +
 * 기간 [처음ᵢ, 마지막ᵢ]. 화면 인자를 `fields` 전체에 `or`로 붙이지 않는다(단계 질의가 `bind`로 방향을 정했다).
 */
export function stageSearchHref(widget: ContentWidget, viz: ChainViz, stageIndex: number, keyValue: unknown, firstMs: number, lastMs: number, context: DrillContext): string | null {
  const stage = viz.stages[stageIndex];
  if (stage === undefined || widget.source.kind !== 'stats') return null;
  const input = stage.input ?? 'main';
  const query = input === 'main' ? { request: widget.source.request, bind: widget.source.bind ?? [] } : widget.source.inputs?.find((candidate) => candidate.id === input);
  if (query === undefined) return null;
  const nodes: unknown[] = [];
  if (query.request['filter'] !== undefined) nodes.push(query.request['filter']);
  for (const bind of query.bind ?? []) {
    const literal = context.conditions.params.get(bind.param);
    if (literal !== undefined) nodes.push({ op: 'eq', field: bind.field, value: literal });
  }
  const shared = viz.key === undefined || stage.per_key === false;
  const keyLiteral = shared ? null : literalOf(keyValue);
  if (keyLiteral !== null && viz.key !== undefined) nodes.push({ op: 'eq', field: viz.key, value: keyLiteral });
  const filter = nodes.length === 0 ? null : nodes.length === 1 ? nodes[0] : { op: 'and', nodes };
  // 마지막 시각의 행도 들게 1초 넓힌다(검색 기간은 [from, to)).
  const range = { fromMs: firstMs, toMs: lastMs + 1000 };
  return searchHref(
    { pass: [], filter: filter as never, time: 'board' },
    {},
    { ...context, board: { params: [] }, state: { ...context.state, range: { kind: 'absolute', ...range } }, range: { ...context.range, ...range } },
  ).href;
}

export function ChainBody({
  viz,
  data,
  labeler,
  widget,
  context,
}: {
  readonly viz: ChainViz;
  readonly data: WidgetData;
  readonly labeler: Labeler;
  /** 근거의 검색 주소를 만들 때(J23). 없으면 근거 행만. */
  readonly widget?: ContentWidget;
  readonly context?: DrillContext | null;
}): ReactNode {
  const [open, setOpen] = useState<{ readonly row: string; readonly stage: number } | null>(null);
  const aux = data.aux ?? new Map();
  const needed = new Set(viz.stages.map((stage) => stage.input ?? 'main').filter((id) => id !== 'main'));
  const failed = failedInputs(aux, needed);
  if (failed.length > 0) return <AuxFailure failed={failed} />;
  const results = new Map<string, readonly ResultRow[]>([['main', data.rows], ...[...aux].map(([id, result]) => [id, result.rows ?? []] as const)]);
  const rows: ChainRow[] = evaluateChain(viz, results, data.range.toMs - data.range.fromMs);
  if (rows.length === 0 || rows.every((row) => row.verdict === 'none' && row.stages.every((stage) => stage.count === 0))) {
    return <div className="cb-placeholder">이 기간에 이어진 단계가 없다</div>;
  }
  const cell = (column: string, value: unknown): string =>
    typeof value === 'string' && ISO_TIME.test(value) ? (formatDateTime(Date.parse(value))?.slice(5, 19) ?? value) : labeler.label(column, value);
  return (
    <div className="cb-chain">
      {rows.map((row) => {
        const rowId = row.key ?? 'all';
        const shown = open !== null && open.row === rowId ? open.stage : null;
        const stage = shown === null ? undefined : row.stages[shown];
        const evidence = shown === null ? [] : stageEvidence(viz, shown, results, row.key);
        const columns = evidence.length === 0 ? [] : Object.keys(evidence[0] ?? {}).slice(0, 8);
        const href =
          stage === undefined || shown === null || widget === undefined || context == null || stage.firstMs === null || stage.lastMs === null
            ? null
            : stageSearchHref(widget, viz, shown, row.keyValue, stage.firstMs, stage.lastMs, context);
        return (
          <div key={rowId} className={`cb-chain__row cb-chain__row--${row.verdict}`}>
            {viz.key !== undefined && <div className="cb-chain__key">{labeler.label(viz.key, row.keyValue)}</div>}
            <ol className="cb-chain__stages" aria-label={`${row.key ?? ''} 단계: ${verdictText(row)}`}>
              {row.stages.map((value, at) => (
                <li key={value.id} className={value.count === 0 ? 'cb-chain__stage cb-chain__stage--none' : value.linked ? 'cb-chain__stage cb-chain__stage--linked' : 'cb-chain__stage'}>
                  {at > 0 && <span className="cb-chain__arrow" aria-hidden="true">→</span>}
                  <span className="cb-chain__label">
                    {['①', '②', '③', '④'][at]} {value.label}
                  </span>
                  <span className="cb-chain__detail">
                    {value.count === 0 ? '없음' : `${formatValue(value.count, 'count')}건 · ${formatDateTime(value.atMs ?? value.firstMs ?? 0)?.slice(5, 16) ?? ''}${value.later ? ' (이후에도 있음)' : ''}`}
                  </span>
                  {value.count > 0 && (
                    <button
                      type="button"
                      className="cb-linkbutton cb-chain__why"
                      aria-expanded={shown === at}
                      aria-label={`${['①', '②', '③', '④'][at]} ${value.label} 근거 보기`}
                      onClick={() => setOpen(shown === at ? null : { row: rowId, stage: at })}
                    >
                      근거
                    </button>
                  )}
                </li>
              ))}
            </ol>
            <div className="cb-chain__verdict">{verdictText(row)}</div>
            {stage !== undefined && (
              <div className="cb-chain__evidence" role="region" aria-label={`${stage.label} 근거`}>
                <table className="cb-mini">
                  <thead>
                    <tr>
                      {columns.map((column) => (
                        <th key={column} scope="col">
                          {/* 단계가 읽는 칸은 단계의 뜻으로(지표 별칭은 필드 제목이 아니다). */}
                          {column === viz.stages[shown ?? 0]?.count ? '건수' : column === viz.stages[shown ?? 0]?.first ? '처음' : column === viz.stages[shown ?? 0]?.last ? '마지막' : labeler.title(column)}
                        </th>
                      ))}
                    </tr>
                  </thead>
                  <tbody>
                    {evidence.slice(0, EVIDENCE_ROWS).map((line, at) => (
                      <tr key={at}>
                        {columns.map((column) => (
                          <td key={column}>{cell(column, line[column])}</td>
                        ))}
                      </tr>
                    ))}
                  </tbody>
                </table>
                <div className="cb-tablefoot">
                  <span>
                    셈에 넣은 행 {evidence.length}개{evidence.length > EVIDENCE_ROWS ? ` 중 ${EVIDENCE_ROWS}개` : ''} · {formatDateTime(stage.firstMs ?? 0)?.slice(5, 16)} ~ {formatDateTime(stage.lastMs ?? 0)?.slice(5, 16)}
                  </span>
                  {href !== null && (
                    <a className="cb-linkbutton" href={href}>
                      검색에서 원본 보기 ↗
                    </a>
                  )}
                </div>
              </div>
            )}
          </div>
        );
      })}
      <div className="cb-tablefoot">
        <span>처음·마지막 시각으로 본 순서 후보 · 장비 시각 차이가 크면 순서가 틀릴 수 있음 · 허용 오차 {viz.tolerance_s ?? 60}초</span>
      </div>
    </div>
  );
}

// --- 공격 전·중·후 --------------------------------------------------------------------------------------------------

export function PhaseBody({ viz, data, label }: { readonly viz: PhaseCompareViz; readonly data: WidgetData; readonly label: string }): ReactNode {
  if (data.anchor === null) return <div className="cb-placeholder">공격을 찾지 못했습니다(보관 기간이 지났을 수 있음)</div>;
  if (data.anchor === undefined) return <div className="cb-placeholder">공격을 고르면 보인다</div>;
  const window = data.anchor;
  const step = intervalMs(data.interval ?? '1m');
  const buckets = bucketList(data.range, step, data.zone ?? null);
  const cell = (value: number | null, unit: ValueUnit, open = false): { text: string | null; value?: number | null } =>
    open ? { text: '진행 중' } : { text: value === null ? null : formatValue(value, unit), value };
  const toneOf = (cells: PhaseCells, polarity: DeltaPolarity | undefined): 'neutral' | 'warning' | 'good' => {
    if (cells.pre === null || cells.during === null || cells.during === cells.pre) return 'neutral';
    const tone = polarityOf(polarity, cells.during > cells.pre ? 'up' : 'down');
    return tone === 'bad' ? 'warning' : tone === 'good' ? 'good' : 'neutral';
  };
  const rows: RankRow[] = [
    ...viz.rows.map((row, at) => {
      const cells = phaseRow(row, data.rows, buckets, step, window);
      const unit = (row.unit ?? 'count') as ValueUnit;
      return {
        key: `r${at}`,
        cells: [
          { text: row.label },
          cell(cells.pre, unit),
          { ...cell(cells.during, unit), tone: toneOf(cells, row.delta_polarity) },
          cell(cells.post, unit, window.open),
          { text: cells.vsPre === null ? (row.vs_pre === true ? '–' : null) : `${cells.vsPre.toFixed(0)}%` },
        ],
      };
    }),
    ...(viz.ratios ?? []).map((ratio, at) => {
      const cells = phaseRatio(ratio, data.rows, buckets, window);
      const unit = (ratio.unit ?? 'percent') as ValueUnit;
      return {
        key: `q${at}`,
        cells: [{ text: ratio.label }, cell(cells.pre, unit), { ...cell(cells.during, unit), tone: toneOf(cells, ratio.delta_polarity) }, cell(cells.post, unit, window.open), { text: null }],
      };
    }),
  ];
  return (
    <>
      <RankTable
        label={label}
        columns={[
          { key: 'label', label: '항목' },
          { key: 'pre', label: '공격 전', numeric: true },
          { key: 'during', label: window.open ? '공격 중(지금까지)' : '공격 중', numeric: true },
          { key: 'post', label: '공격 후', numeric: true },
          { key: 'vs', label: '공격 전 대비', numeric: true },
        ]}
        rows={rows}
      />
      <div className="cb-tablefoot">
        <span>
          {formatDateTime(window.startMs)} ~ {window.open ? '진행 중' : formatDateTime(window.endMs)} · 구간 경계 ±{data.interval ?? '1m'}
        </span>
      </div>
    </>
  );
}

// --- 겹쳐 그리기 ----------------------------------------------------------------------------------------------------

export function LayersBody({
  viz,
  data,
  labeler,
  height,
  label,
  onZoomRange,
}: {
  readonly viz: LayersViz;
  readonly data: WidgetData;
  readonly labeler: Labeler;
  readonly height: number;
  readonly label: string;
  /** 끌어 고른 구간(J23) — 층마다 같은 시간축이라 어느 층에서 끌어도 같다. */
  readonly onZoomRange?: (fromMs: number, toMs: number) => void;
}): ReactNode {
  const aux = data.aux ?? new Map();
  const step = intervalMs(data.interval ?? '1m');
  const totalWeight = viz.layers.reduce((sum, layer) => sum + (layer.weight ?? 1), 0);
  const shades: ChartShade[] = [];
  if (viz.shade !== undefined) {
    const result = aux.get(viz.shade.input);
    for (const row of (result?.rows ?? []).slice(0, 50)) {
      const fromMs = timeMs(row[viz.shade.start]);
      if (fromMs === null) continue;
      const open = viz.shade.open_when !== undefined && row[viz.shade.open_when.column] === viz.shade.open_when.equals;
      const toMs = open ? data.range.toMs : (timeMs(row[viz.shade.end]) ?? data.range.toMs);
      const name = viz.shade.label === undefined ? undefined : row[viz.shade.label];
      shades.push({ fromMs, toMs, ...(name === undefined || name === null ? {} : { label: labeler.label(viz.shade.label ?? '', name) }) });
    }
  }
  return (
    <div className="cb-layers">
      {viz.layers.map((layer, at) => {
        const input = layer.input ?? 'main';
        const result = input === 'main' ? { rows: data.rows, error: null, interval: data.interval, range: data.range } : aux.get(input);
        const layerHeight = Math.max(70, Math.floor(((height - 8 * viz.layers.length) * (layer.weight ?? 1)) / totalWeight));
        const last = at === viz.layers.length - 1;
        return (
          <section key={at} className="cb-layers__layer" aria-label={layer.label ?? `층 ${at + 1}`}>
            {layer.label !== undefined && <div className="cb-layers__label">{layer.label}</div>}
            {result === undefined || result.rows === null || result.error != null ? (
              <div style={{ minHeight: layerHeight }}>
                <AuxFailure failed={result?.error != null ? failedInputs(aux, [input]) : [{ id: input, reason: '결과 없음' }]} message="이 층을 읽지 못함" />
              </div>
            ) : (
              (() => {
                const shaped = shapeTimeSeries(layer.chart, result.rows, data.range, step, 0, labeler, data.zone ?? null);
                return (
                  <TimeSeriesChart
                    mode={layer.chart.kind === 'line' ? 'line' : layer.chart.kind === 'stacked_bar' ? 'stacked' : 'mirror'}
                    bucketsMs={shaped.bucketsMs}
                    bucketSpanMs={step}
                    series={shaped.series}
                    unit={shaped.unit}
                    height={layerHeight}
                    label={`${label} — ${layer.label ?? ''}`}
                    shades={shades}
                    hideTimeAxis={!last}
                    {...(onZoomRange === undefined ? {} : { onRange: (from: number, to: number) => onZoomRange(shaped.bucketsMs[from] ?? 0, (shaped.bucketsMs[to] ?? 0) + step) })}
                    {...(layer.chart.kind === 'mirror_area'
                      ? { upLabel: labeler.label(layer.chart.split.column, layer.chart.split.up), downLabel: labeler.label(layer.chart.split.column, layer.chart.split.down) }
                      : {})}
                  />
                );
              })()
            )}
          </section>
        );
      })}
      {viz.shade !== undefined && aux.get(viz.shade.input)?.error != null && <div className="cb-tablefoot">공격 구간을 읽지 못해 음영 없이 그렸다</div>}
    </div>
  );
}

// --- 사건 띠 (S12 §4.31) -----------------------------------------------------------------------------------------------

export function EventStripBody({
  viz,
  data,
  labeler,
  label,
  onPickDot,
  onPickSpan,
}: {
  readonly viz: EventStripViz;
  readonly data: WidgetData;
  readonly labeler: Labeler;
  readonly label: string;
  readonly onPickDot?: (row: ResultRow, bucket: { startMs: number; spanMs: number }, pick?: PickIntent) => void;
  readonly onPickSpan?: (row: ResultRow, pick?: PickIntent) => void;
}): ReactNode {
  const step = intervalMs(data.interval ?? '1h');
  const buckets = bucketList(data.range, step, data.zone ?? null);
  const index = new Map(buckets.map((bucket, at) => [bucket, at]));
  // 줄 = lane 칸 값. 순서 = 사전 순서(장비 유형 등 사전이 있는 칸), 없으면 값 합 큰 순(§4.31).
  const lanes = new Map<string, { value: unknown; values: number[]; total: number }>();
  for (const row of data.rows) {
    if (!matchesAll(row, viz.where)) continue;
    const at = index.get(timeMs(row['bucket_start']) ?? NaN);
    const value = numeric(row[viz.value.column]);
    if (at === undefined || value === null) continue;
    const laneValue = row[viz.lane];
    const key = typeof laneValue === 'string' ? laneValue : JSON.stringify(laneValue ?? null);
    let lane = lanes.get(key);
    if (lane === undefined) {
      lane = { value: laneValue, values: new Array<number>(buckets.length).fill(0), total: 0 };
      lanes.set(key, lane);
    }
    lane.values[at] = (lane.values[at] ?? 0) + value;
    lane.total += value;
  }
  const ordered = [...lanes.entries()].sort(([, a], [, b]) => {
    const orderA = labeler.order(viz.lane, a.value);
    const orderB = labeler.order(viz.lane, b.value);
    if (orderA !== null && orderB !== null && orderA !== orderB) return orderA - orderB;
    return b.total - a.total;
  });
  const spanRows: ResultRow[] = [];
  const spans = [];
  if (viz.spans !== undefined) {
    const result = data.aux?.get(viz.spans.input);
    for (const row of (result?.rows ?? []).slice(0, 50)) {
      const fromMs = timeMs(row[viz.spans.start]);
      if (fromMs === null) continue;
      const open = viz.spans.open_when !== undefined && row[viz.spans.open_when.column] === viz.spans.open_when.equals;
      const toMs = open ? data.range.toMs : (timeMs(row[viz.spans.end]) ?? data.range.toMs);
      const name = viz.spans.label === undefined ? undefined : row[viz.spans.label];
      spans.push({ key: String(spanRows.length), fromMs, toMs, open, ...(name === undefined || name === null ? {} : { label: labeler.label(viz.spans.label ?? '', name) }) });
      spanRows.push(row);
    }
  }
  if (ordered.length === 0 && spans.length === 0) return <div className="cb-placeholder">이 기간에 보인 곳이 없다</div>;
  return (
    <>
      <EventStrip
        lanes={ordered.map(([key, lane]) => ({ key, label: labeler.label(viz.lane, lane.value), values: lane.values }))}
        bucketsMs={buckets}
        bucketSpanMs={step}
        spans={spans}
        {...(viz.spans === undefined ? {} : { spanLaneLabel: viz.spans.lane_label })}
        unit={(viz.value.unit ?? 'count') as ValueUnit}
        label={label}
        {...(onPickDot === undefined
          ? {}
          : {
              onPick: (laneKey: string, bucketIndex: number, pick?: PickIntent) => {
                const lane = lanes.get(laneKey);
                const bucket = buckets[bucketIndex] ?? 0;
                onPickDot({ [viz.lane]: lane?.value, bucket_start: new Date(bucket).toISOString() }, { startMs: bucket, spanMs: step }, pick);
              },
            })}
        {...(onPickSpan === undefined ? {} : { onPickSpan: (key: string, pick?: PickIntent) => {
          const row = spanRows[Number(key)];
          if (row !== undefined) onPickSpan(row, pick);
        } })}
      />
      <div className="cb-tablefoot">
        <span>점 크기 = 이 카드 안 값의 세 구간 · 가까운 점은 묶어 수를 적는다</span>
      </div>
    </>
  );
}

// --- 요일 × 시간 ----------------------------------------------------------------------------------------------------

export function HeatmapWeekBody({
  viz,
  data,
  label,
  onPick,
}: {
  readonly viz: HeatmapWeekViz;
  readonly data: WidgetData;
  readonly label: string;
  readonly onPick?: (bucketMs: number, pick?: PickIntent) => void;
}): ReactNode {
  const folded = foldWeek(viz, data.rows, data.range.fromMs, data.range.toMs);
  // 24칸은 반 폭 카드에서 머리 글자가 말줄임된다 — 3시간마다만 적는다(J18). 칸 이름(말풍선·낭독)은 늘 "N시".
  const xs = Array.from({ length: 24 }, (_value, hour) => ({ key: String(hour), label: `${hour}시`, short: hour % 3 === 0 ? String(hour) : '' }));
  const ys = folded.days.map((day) => ({ key: String(day), label: WEEKDAY_LABELS[day] ?? String(day) }));
  const values = new Map<string, number>();
  folded.days.forEach((day, row) =>
    folded.cells[row]?.forEach((cell, hour) => {
      // 한 번도 나오지 않은 칸은 비운다("없음" — 0과 다르다).
      if (cell.value !== null) values.set(matrixKey(String(hour), String(day)), Math.round(cell.value * 10) / 10);
    }),
  );
  const unit = (viz.value.unit ?? 'count') as ValueUnit;
  return (
    <>
      <HeatMatrix
        xs={xs}
        ys={ys}
        values={values}
        unit={unit}
        xTitle="시"
        yTitle="요일"
        label={label}
        {...(onPick === undefined
          ? {}
          : {
              onPick: (xKey: string, yKey: string, pick?: PickIntent) => {
                const row = folded.days.indexOf(Number(yKey));
                const latest = folded.cells[row]?.[Number(xKey)]?.latestMs;
                if (latest !== null && latest !== undefined) onPick(latest, pick);
              },
            })}
      />
      <div className="cb-tablefoot">
        <span>
          {viz.fold === 'sum' ? '칸 = 합' : '칸 = 평균(그 요일·시가 나온 횟수로 나눔)'} · 이 브라우저 시간대 · 빈 칸 = 기간에 없음
        </span>
      </div>
    </>
  );
}

export { bandOf };
