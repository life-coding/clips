/**
 * 받은 행 → 부품 입력(J14). 그리는 법(`viz`)이 가리키는 결과 칸 이름만 보고 모양을 만든다 — 장비·필드 이름을 코드에 적지 않는다(ADR-0009).
 *
 * - 시계열: 빈 버킷은 행이 없으므로 0으로 채운다(data-query.yaml StatsResult "0으로 채우는 일은 화면이 한다"). 같은 버킷·계열에 행이
 *   여럿이면(계열 칸 말고 다른 group_by 칸이 있을 때) 더한다. 계열은 많이 나온 4개 + "기타"(dataviz: 순환하지 않는다).
 * - 값 이름: 칸 이름과 같은 이름의 코드값 사전이 있으면(`device_type`·`severity`·`proto` …) 사전의 표시 이름으로 바꾼다. 사전은
 *   server가 주는 데이터다(`GET /api/v1/dictionaries`). 없으면 값 그대로.
 * - 장비가 보낸 문자열은 글자로만 쓴다. 표 칸은 RankTable이 한 번 더 `sanitizeCell`을 거친다.
 */
import type { BarViz, Dictionary, GanttViz, LineViz, MatrixViz, MirrorAreaViz, StackedBarViz, VizTableColumn, VizUnit } from '@web/api-client';
import { formatDateTime, severityId, severityLabel } from '@web/api-client';
import {
  OTHER_COLOR,
  OTHER_KEY,
  formatValue,
  formatInColumn,
  columnNeedsCompact,
  matrixKey,
  type BarCategory,
  type BarSeries,
  type CellTone,
  type GanttBar,
  type GanttRow,
  type MatrixAxisItem,
  type RankCell,
  type RankColumn,
  type RankRow,
  type TimeSeries,
} from '@web/design-system';
import { palette, type SeriesPaint } from './colors.ts';
import { CONDITION_LABEL, HANDLING_LABEL } from '../alerts/model.ts';
import { numeric, toRate, type ResolvedRange, type ResultRow } from './model.ts';
import { bucketList } from './report.ts';

/** 칸 이름 → (값 → 표시 이름, 사전 순서). */
export interface Labeler {
  readonly label: (column: string, value: unknown) => string;
  /** 사전 순서(낮은 것이 앞). 사전에 없으면 `null`. */
  readonly order: (column: string, value: unknown) => number | null;
  /** 순서형 값의 상태 색(위험도). 없으면 `undefined`. */
  readonly tone: (column: string, value: unknown) => CellTone | undefined;
  /** 칸 이름 → 사람이 읽는 이름(필드 목록의 설명 첫 마디). 모르면 칸 이름 그대로. */
  readonly title: (column: string) => string;
}

/** 표시할 글자. 객체·배열은 JSON으로(로그 값 목록), `null`·없음은 "–". */
export function plainText(value: unknown): string {
  if (value === null || value === undefined) return '–';
  if (typeof value === 'string') return value;
  if (typeof value === 'number' || typeof value === 'boolean') return String(value);
  // 목록 값(attacks `attack_phases` 등)은 쉼표로 잇는다 — JSON 괄호·따옴표는 운영자에게 뜻이 없다.
  if (Array.isArray(value)) return value.map((item) => plainText(item)).join(', ');
  return JSON.stringify(value) ?? '–';
}

/**
 * 위험도 사전(SC-D9, schema/dictionaries/severity.json)의 상태 색. 사전 코드(OCSF 눈금)로 고른다: 3 medium = 주의, 4 high = 심각,
 * 5 critical·6 fatal = 위급. 색은 점에만 쓰고 이름 글자가 늘 함께 있다(색만으로 알리지 않는다). 장비와 무관한 공통 필드의 눈금이다.
 */
// docs/ui/security-boards-design.md §7.2: 0~3 회색(점 없음), 4 high = 주의, 5 critical·6 fatal = 위험, 99 other = 회색.
const SEVERITY_TONES: Readonly<Record<number, CellTone>> = { 4: 'warning', 5: 'critical', 6: 'critical' };
const TONED_DICTIONARIES = new Set(['severity']);
const ALERT_STATE_LABELS: Readonly<Record<string, Readonly<Record<string, string>>>> = { handling_state: HANDLING_LABEL, condition_state: CONDITION_LABEL };

/** 필드 설명의 첫 마디(괄호·마침표 앞, 24자 상한). "출발지 Zone"처럼 짧은 이름만 쓴다. */
export function shortTitle(description: string | null | undefined): string | null {
  if (description === null || description === undefined) return null;
  const head = description.split(/[(.\n。]/)[0]?.trim() ?? '';
  return head.length === 0 || head.length > 24 ? null : head;
}

/** 값이 없는 묶음의 이름. */
export const NO_VALUE = '값 없음';

/**
 * @param deviceNames 장비 ID(글자) → 대장 이름(R3-11). `device_id` 칸의 값을 이름으로 보인다 — 없는 장비는 번호 그대로.
 */
export function makeLabeler(
  dictionaries: ReadonlyMap<string, Dictionary>,
  fieldTitles: ReadonlyMap<string, string> = new Map(),
  deviceNames: ReadonlyMap<string, string> = new Map(),
): Labeler {
  const find = (column: string, value: unknown) => {
    const dictionary = dictionaries.get(column);
    if (dictionary === undefined || (typeof value !== 'number' && typeof value !== 'string')) return null;
    return dictionary.entries.find((entry) => String(entry.code) === String(value)) ?? null;
  };
  return {
    label: (column, value) => {
      // 범주·범례에서 값이 없는 묶음(그 필드가 없는 레코드)은 "값 없음"으로 적는다 — "–"는 0이나 모름처럼 읽힌다.
      if (value === null || value === undefined) return NO_VALUE;
      // 위험도는 사전 라벨(OCSF 영문 이름)이 아니라 한국어 표로(J41) — 로그의 번호(4)와 알람 원천의 이름(`high`)이 같은 글자가 된다.
      if (TONED_DICTIONARIES.has(column)) {
        const korean = severityLabel(value);
        if (korean !== null) return korean;
      }
      // 알람 원천(A27 CC1)의 처리·조건 상태는 API 열거 값(영문)이다 — 알람 화면과 같은 한국어로(J41). 장비 지식이 아니라 알람 API의 값이다.
      const state = typeof value === 'string' ? ALERT_STATE_LABELS[column]?.[value] : undefined;
      if (state !== undefined) return state;
      if (column === 'device_id' && (typeof value === 'number' || typeof value === 'string')) {
        const name = deviceNames.get(String(value));
        if (name !== undefined) return name;
      }
      const entry = find(column, value);
      return entry === null ? plainText(value) : (entry.display_name ?? entry.label);
    },
    order: (column, value) => {
      const entry = find(column, value);
      if (entry === null && TONED_DICTIONARIES.has(column)) return severityId(value);
      return entry === null ? null : (entry.sort_order ?? Number(entry.code));
    },
    tone: (column, value) => {
      if (!TONED_DICTIONARIES.has(column)) return undefined;
      const id = severityId(value);
      return id === null ? undefined : (SEVERITY_TONES[id] ?? 'neutral');
    },
    title: (column) => fieldTitles.get(column) ?? column,
  };
}

export const PLAIN_LABELER: Labeler = { label: (_c, value) => (value === null || value === undefined ? NO_VALUE : plainText(value)), order: () => null, tone: () => undefined, title: (column) => column };

// --- 시계열 ------------------------------------------------------------------------------------------------

export interface SeriesOrigin {
  /** 계열 칸의 원래 값(`viz.series`). 계열이 하나면 `undefined`. "기타"면 `null`. */
  readonly seriesValue: unknown;
  /** 거울의 방향 값(`split.up`·`split.down`). */
  readonly splitValue?: string;
}

export interface ShapedTimeSeries {
  readonly bucketsMs: readonly number[];
  readonly spanMs: number;
  readonly series: readonly TimeSeries[];
  readonly unit: VizUnit;
  readonly origins: ReadonlyMap<string, SeriesOrigin>;
}

type TimeViz = LineViz | StackedBarViz | MirrorAreaViz;

/** 계열 키. 값 타입(수·글자)을 섞지 않게 타입을 앞에 붙인다. */
function valueKey(value: unknown): string {
  return `${typeof value}:${plainText(value)}`;
}

export function shapeTimeSeries(
  viz: TimeViz,
  rows: readonly ResultRow[],
  range: ResolvedRange,
  spanMs: number,
  measureIndex: number,
  labeler: Labeler,
  zone: string | null = null,
): ShapedTimeSeries {
  const measure = viz.measures[measureIndex] ?? viz.measures[0];
  const unit: VizUnit = measure?.unit ?? 'count';
  // 질의에 넣은 버킷 시간대와 같은 경계로 채운다(FX12 — 보고서는 시스템 시간대 자정, 그 밖은 UTC 내림).
  const buckets = bucketList(range, spanMs, zone);
  const index = new Map(buckets.map((startMs, at) => [startMs, at]));
  const split = viz.kind === 'mirror_area' ? viz.split : null;

  // 계열(+방향)별 버킷 값 합.
  interface Acc { readonly value: unknown; readonly side: 'up' | 'down' | undefined; readonly values: number[]; total: number }
  const groups = new Map<string, Acc>();
  for (const row of rows) {
    const at = index.get(Date.parse(String(row['bucket_start'])));
    if (at === undefined || measure === undefined) continue;
    let side: 'up' | 'down' | undefined;
    if (split !== null) {
      const direction = row[split.column];
      if (direction === split.up) side = 'up';
      else if (direction === split.down) side = 'down';
      else continue;
    }
    const seriesValue = viz.series === undefined ? undefined : row[viz.series];
    const key = `${side ?? ''}|${valueKey(seriesValue)}`;
    const raw = numeric(row[measure.column]);
    if (raw === null) continue;
    const value = measure.rate === undefined ? raw : (toRate(raw, measure.rate.multiplier, spanMs) ?? 0);
    const acc = groups.get(key) ?? { value: seriesValue, side, values: new Array<number>(buckets.length).fill(0), total: 0 };
    acc.values[at] = (acc.values[at] ?? 0) + value;
    acc.total += value;
    groups.set(key, acc);
  }

  // 색을 받을 계열 값: 방향을 합친 총량 상위 4개.
  const totals = new Map<string, { value: unknown; total: number }>();
  for (const acc of groups.values()) {
    const key = valueKey(acc.value);
    const entry = totals.get(key) ?? { value: acc.value, total: 0 };
    entry.total += acc.total;
    totals.set(key, entry);
  }
  const paints = palette(viz.series, [...totals.entries()].map(([key, entry]) => ({ key, value: entry.value, total: entry.total })));
  const kept = [...paints.keys()];

  // 아직 끝나지 않은 마지막 버킷에 행이 하나도 없으면 "0"이 아니라 "아직 모른다"(null)다 — 수신·롤업 지연(SC-D5) 동안 선이 0으로
  // 꺼지는 거짓 그림을 막는다. 끝난 버킷의 빈 자리는 0으로 채운다(StatsResult 규칙).
  const filled = new Set<number>();
  for (const row of rows) {
    const at = index.get(Date.parse(String(row['bucket_start'])));
    if (at !== undefined) filled.add(at);
  }
  const lastAt = buckets.length - 1;
  const openTail = lastAt >= 0 && (buckets[lastAt] ?? 0) + spanMs > range.toMs && !filled.has(lastAt);
  const finish = (values: readonly number[]): (number | null)[] => (openTail ? values.map((value, at) => (at === lastAt ? null : value)) : [...values]);

  const series: TimeSeries[] = [];
  const origins = new Map<string, SeriesOrigin>();
  const others = new Map<string, number[]>();
  // 색 표의 순서로 쌓는다(범례·쌓는 순서가 값의 뜻으로 고정 — 허용이 늘 아래, 차단이 그 위).
  const order = new Map(kept.map((key, at) => [key, at]));
  const orderedGroups = [...groups.values()].sort((a, b) => (order.get(valueKey(a.value)) ?? 99) - (order.get(valueKey(b.value)) ?? 99));
  for (const acc of orderedGroups) {
    const key = valueKey(acc.value);
    const sideTag = acc.side ?? '';
    if (!kept.includes(key)) {
      const sum = others.get(sideTag) ?? new Array<number>(buckets.length).fill(0);
      acc.values.forEach((value, at) => {
        sum[at] = (sum[at] ?? 0) + value;
      });
      others.set(sideTag, sum);
      continue;
    }
    const id = `${sideTag}|${key}`;
    series.push({
      key: id,
      label: viz.series === undefined ? (measure?.label ?? measure?.column ?? '') : labeler.label(viz.series, acc.value),
      color: paints.get(key)?.color ?? OTHER_COLOR,
      ...(paints.get(key)?.muted === true ? { muted: true } : {}),
      values: finish(acc.values),
      ...(acc.side === undefined ? {} : { side: acc.side }),
    });
    origins.set(id, { seriesValue: acc.value, ...(acc.side === undefined || split === null ? {} : { splitValue: acc.side === 'up' ? split.up : split.down }) });
  }
  for (const [sideTag, values] of others) {
    const id = `${sideTag}|${OTHER_KEY}`;
    const side = sideTag === 'up' || sideTag === 'down' ? sideTag : undefined;
    series.push({ key: id, label: '기타', color: OTHER_COLOR, values: finish(values), ...(side === undefined ? {} : { side }) });
    origins.set(id, { seriesValue: null, ...(side === undefined || split === null ? {} : { splitValue: side === 'up' ? split.up : split.down }) });
  }
  return { bucketsMs: buckets, spanMs, series, unit, origins };
}

/** 시계열에서 누른 점 → 드릴다운에 넘길 행(`bucket_start`, 계열 칸, 방향 칸). */
export function timeSeriesPickRow(viz: TimeViz, shaped: ShapedTimeSeries, bucketIndex: number, seriesKey: string | null): ResultRow {
  const row: Record<string, unknown> = { bucket_start: new Date(shaped.bucketsMs[bucketIndex] ?? 0).toISOString() };
  const origin = seriesKey === null ? undefined : shaped.origins.get(seriesKey);
  if (origin !== undefined) {
    if (viz.series !== undefined && origin.seriesValue !== null && origin.seriesValue !== undefined) row[viz.series] = origin.seriesValue;
    if (viz.kind === 'mirror_area' && origin.splitValue !== undefined) row[viz.split.column] = origin.splitValue;
  }
  return row;
}

// --- 막대(분포) ----------------------------------------------------------------------------------------------

export interface ShapedBars {
  readonly categories: readonly BarCategory[];
  readonly series: readonly BarSeries[];
  /** 범주 키 → 원래 값. */
  readonly categoryValues: ReadonlyMap<string, unknown>;
  readonly seriesValues: ReadonlyMap<string, unknown>;
}

/** 막대 범주 상한. 넘는 범주는 값 작은 쪽을 버린다(원천 `limit`이 이미 줄였고, 화면 자리를 넘지 않게). */
const MAX_BAR_CATEGORIES = 20;

export function shapeBars(viz: BarViz, rows: readonly ResultRow[], labeler: Labeler): ShapedBars {
  const seriesTotals = new Map<string, { value: unknown; total: number }>();
  const cats = new Map<string, { value: unknown; parts: Map<string, number>; total: number }>();
  for (const row of rows) {
    const value = numeric(row[viz.value.column]);
    if (value === null) continue;
    const catValue = row[viz.category];
    const catKey = valueKey(catValue);
    const seriesValue = viz.series === undefined ? undefined : row[viz.series];
    const seriesKey = valueKey(seriesValue);
    const cat = cats.get(catKey) ?? { value: catValue, parts: new Map<string, number>(), total: 0 };
    cat.parts.set(seriesKey, (cat.parts.get(seriesKey) ?? 0) + value);
    cat.total += value;
    cats.set(catKey, cat);
    const st = seriesTotals.get(seriesKey) ?? { value: seriesValue, total: 0 };
    st.total += value;
    seriesTotals.set(seriesKey, st);
  }
  const paints: ReadonlyMap<string, SeriesPaint> =
    viz.series === undefined
      ? new Map([...seriesTotals.keys()].map((key) => [key, { color: 'var(--series-1)', muted: false }]))
      : palette(viz.series, [...seriesTotals.entries()].map(([key, entry]) => ({ key, value: entry.value, total: entry.total })));
  const kept = [...paints.keys()];
  const hasOther = seriesTotals.size > kept.length;
  const series: BarSeries[] = kept.map((key) => ({
    key,
    label: viz.series === undefined ? (viz.value.label ?? viz.value.column) : labeler.label(viz.series, seriesTotals.get(key)?.value),
    color: paints.get(key)?.color ?? OTHER_COLOR,
    ...(paints.get(key)?.muted === true ? { muted: true } : {}),
  }));
  if (hasOther) series.push({ key: OTHER_KEY, label: '기타', color: OTHER_COLOR });

  const ordered = [...cats.entries()].sort((a, b) => {
    if (viz.order === 'dictionary') {
      const left = labeler.order(viz.category, a[1].value);
      const right = labeler.order(viz.category, b[1].value);
      if (left !== null && right !== null && left !== right) return left - right;
      if (left !== right) return left === null ? 1 : -1;
    }
    return b[1].total - a[1].total;
  });
  const categories: BarCategory[] = ordered.slice(0, MAX_BAR_CATEGORIES).map(([key, cat]) => ({
    key,
    label: labeler.label(viz.category, cat.value),
    values: series.map((s) => {
      if (s.key !== OTHER_KEY) return cat.parts.get(s.key) ?? null;
      let other = 0;
      for (const [partKey, value] of cat.parts) if (!kept.includes(partKey)) other += value;
      return other === 0 ? null : other;
    }),
  }));
  return {
    categories,
    series,
    categoryValues: new Map([...cats.entries()].map(([key, cat]) => [key, cat.value])),
    seriesValues: new Map([...seriesTotals.entries()].map(([key, st]) => [key, st.value])),
  };
}

// --- 행렬 ---------------------------------------------------------------------------------------------------

export interface ShapedMatrix {
  readonly xs: readonly MatrixAxisItem[];
  readonly ys: readonly MatrixAxisItem[];
  readonly values: ReadonlyMap<string, number>;
  readonly raw: ReadonlyMap<string, unknown>;
}

/** 축 하나의 칸 수 상한. 존·포트가 많으면 표가 읽히지 않는다 — 합이 큰 쪽부터 남긴다. */
const MAX_MATRIX_AXIS = 16;

export function shapeMatrix(viz: MatrixViz, rows: readonly ResultRow[], labeler: Labeler): ShapedMatrix {
  const values = new Map<string, number>();
  const raw = new Map<string, unknown>();
  const xTotals = new Map<string, number>();
  const yTotals = new Map<string, number>();
  for (const row of rows) {
    const value = numeric(row[viz.value.column]);
    if (value === null) continue;
    const xKey = valueKey(row[viz.x]);
    const yKey = valueKey(row[viz.y]);
    raw.set(xKey, row[viz.x]);
    raw.set(yKey, row[viz.y]);
    const cell = matrixKey(xKey, yKey);
    values.set(cell, (values.get(cell) ?? 0) + value);
    xTotals.set(xKey, (xTotals.get(xKey) ?? 0) + value);
    yTotals.set(yKey, (yTotals.get(yKey) ?? 0) + value);
  }
  const axis = (totals: Map<string, number>, column: string): MatrixAxisItem[] =>
    [...totals.entries()]
      .sort((a, b) => b[1] - a[1])
      .slice(0, MAX_MATRIX_AXIS)
      .sort((a, b) => labeler.label(column, raw.get(a[0])).localeCompare(labeler.label(column, raw.get(b[0]))))
      .map(([key]) => ({ key, label: labeler.label(column, raw.get(key)) }));
  return { xs: axis(xTotals, viz.x), ys: axis(yTotals, viz.y), values, raw };
}

// --- 간트 ---------------------------------------------------------------------------------------------------

export interface ShapedGantt {
  readonly rows: readonly GanttRow[];
  readonly bars: readonly GanttBar[];
  /** 막대 키 → 원래 행(드릴다운). */
  readonly source: ReadonlyMap<string, ResultRow>;
}

function timeOf(value: unknown): number | null {
  if (typeof value !== 'string' && typeof value !== 'number') return null;
  const ms = typeof value === 'number' ? value : Date.parse(value);
  return Number.isFinite(ms) ? ms : null;
}

/** README §4.8 `open_when`: 칸 값이 `equals`와 같으면 끝을 무시하고 진행 중이다. */
export function isOpenBar(viz: GanttViz, row: ResultRow): boolean {
  if (viz.open_when === undefined) return false;
  const value = row[viz.open_when.column];
  return value === viz.open_when.equals;
}

export function shapeGantt(viz: GanttViz, rows: readonly ResultRow[], labeler: Labeler, unitOf: (column: string) => VizUnit | undefined): ShapedGantt {
  const rowKeys = new Map<string, GanttRow>();
  const bars: GanttBar[] = [];
  const source = new Map<string, ResultRow>();
  rows.forEach((row, at) => {
    const startMs = timeOf(row[viz.start]);
    if (startMs === null) return;
    const open = isOpenBar(viz, row);
    // GanttViz: 끝 칸이 null이거나 없으면 진행 중.
    const endMs = open ? null : timeOf(row[viz.end]);
    const rowKey = valueKey(row[viz.row]);
    if (!rowKeys.has(rowKey)) rowKeys.set(rowKey, { key: rowKey, label: labeler.label(viz.row, row[viz.row]) });
    const key = `${at}:${valueKey(row[viz.bar])}`;
    const details = Object.entries(row)
      .filter(([column]) => ![viz.row, viz.bar, viz.start, viz.end, viz.label].includes(column))
      .slice(0, 4)
      .map(([column, value]) => `${column}: ${unitOf(column) === undefined ? labeler.label(column, value) : formatValue(numeric(value), unitOf(column))}`);
    bars.push({ key, rowKey, label: labeler.label(viz.label ?? viz.bar, row[viz.label ?? viz.bar]), startMs, endMs, details });
    source.set(key, row);
  });
  const sortedRows = [...rowKeys.values()].sort((a, b) => a.label.localeCompare(b.label));
  return { rows: sortedRows, bars, source };
}

// --- 표·목록 ---------------------------------------------------------------------------------------------

/** 표 칸 하나. 시각 칸은 `YYYY-MM-DD HH:mm:ss`(datetime.ts), 수 칸은 단위 서식, 나머지는 사전 이름 또는 글자. */
export function cellOf(column: VizTableColumn, value: unknown, labeler: Labeler, compactColumn?: boolean): RankCell {
  if (column.unit === 'timestamp') {
    const at = timeOf(value);
    return { text: at === null ? null : formatDateTime(at) };
  }
  const number = numeric(value);
  if (column.unit !== undefined && column.unit !== 'text' && number !== null) {
    return { text: compactColumn === undefined ? formatValue(number, column.unit) : formatInColumn(number, column.unit, compactColumn), value: number };
  }
  if (value === null || value === undefined) return { text: null };
  const tone = labeler.tone(column.column, value);
  return { text: labeler.label(column.column, value), value: number, ...(tone === undefined ? {} : { tone }) };
}

export function tableColumns(columns: readonly VizTableColumn[]): RankColumn[] {
  return columns.map((column) => ({
    key: column.column,
    label: column.label ?? column.column,
    numeric: column.unit !== undefined && column.unit !== 'text' && column.unit !== 'timestamp',
    bar: column.bar === true,
  }));
}

/** 행의 정체(새 행 강조용). 보이는 칸 값 전부를 이은 글자. */
export function rowIdentity(columns: readonly VizTableColumn[], row: ResultRow): string {
  return columns.map((column) => plainText(row[column.column])).join('\u001f');
}

export function tableRows(
  columns: readonly VizTableColumn[],
  rows: readonly ResultRow[],
  labeler: Labeler,
  seen: ReadonlySet<string> | null,
): RankRow[] {
  // 한 열의 건수는 같은 꼴로 적는다(큰 값이 하나라도 있으면 열 전체를 K·M로, R3-22).
  const compactColumns = columns.map((column) => columnNeedsCompact(rows.map((row) => numeric(row[column.column]))));
  return rows.map((row, at) => {
    const identity = rowIdentity(columns, row);
    return {
      key: `${at}`,
      cells: columns.map((column, index) => cellOf(column, row[column.column], labeler, compactColumns[index])),
      ...(seen !== null && !seen.has(identity) ? { fresh: true } : {}),
    };
  });
}
