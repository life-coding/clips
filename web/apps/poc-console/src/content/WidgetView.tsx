/**
 * 위젯 하나(J14): 머리줄(제목 · ⓘ 질문 · "원본" · 값 전환 · 표로 보기 · 데이터 기준 시각) + 그리는 법(`viz.kind`)에 맞는 부품.
 *
 * 그리지 않는 경우(질의도 하지 않는다):
 * - 사용 불가(`availability: unavailable`) → "데이터 없음 — <이유>"(README §4.5). 카운터 저장 전 M-DD5·DD6이 여기다.
 * - 모르는 `viz.kind` → "이 콘솔이 그릴 수 없는 위젯" 자리만(README §8).
 * - 화면이 꺼짐(SC-D4)·필수 인자 없음 → 화면(BoardPage)이 위젯 대신 안내를 둔다.
 */
import { useEffect, useMemo, useRef, useState } from 'react';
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
  CategoryBarChart,
  GanttChart,
  HeatMatrix,
  HelpTip,
  ProblemView,
  RankTable,
  SegmentedControl,
  Skeleton,
  StatCompare,
  TimeSeriesChart,
  formatValue,
  type RankRow,
} from '@web/design-system';
import { formatDateTime } from '@web/api-client';
import { drillAction, drillLabel, type DrillAction, type DrillContext } from './drilldown.ts';
import { applyRowFilter, numeric, toRate, type BoardUrlState, type DynamicConditions, type ResultRow } from './model.ts';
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
import { bucketSpan, useWidgetData, type WidgetData } from './useWidgetData.ts';

/** 격자 한 줄 높이·간격(px). board.css와 같은 값이어야 차트 높이가 칸에 맞는다. */
export const GRID_ROW_PX = 52;
export const GRID_GAP_PX = 12;
/** 위젯 머리줄 + 본문 안쪽 여백(px). */
const FRAME_CHROME_PX = 40 + 20;
/** 범례 한 줄 자리(px). */
const LEGEND_PX = 26;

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
}

function frameHeight(h: number): number {
  return h * GRID_ROW_PX + (h - 1) * GRID_GAP_PX;
}

export function WidgetView(props: WidgetViewProps) {
  const { widget, item, board, state, conditions, blocked, queue, labeler, boardTitles, reloadToken, onDrill } = props;
  const viz = readViz(widget.viz);
  const unavailable = widget.availability.state === 'unavailable';
  const load = useWidgetData({
    widget,
    board,
    state,
    conditions,
    blocked: blocked || unavailable || viz === null,
    refreshSeconds: item.refresh_s,
    queue,
    reloadToken,
  });
  const [measureIndex, setMeasureIndex] = useState(0);
  const [asTable, setAsTable] = useState(false);
  const measures = viz !== null && 'measures' in viz ? viz.measures : [];
  const chartish = viz !== null && ['line', 'stacked_bar', 'mirror_area', 'bar', 'gantt'].includes(viz.kind);

  const visibleRows = useMemo(() => {
    if (load.data === null || viz === null) return [];
    return viz.kind === 'top_table' || viz.kind === 'list' ? applyRowFilter(load.data.rows, viz.row_filter) : load.data.rows;
  }, [load.data, viz]);

  // list `hide_when_empty`(D12 띠): 거른 뒤 행이 없으면 자리를 비운다(README §4.9).
  if (viz?.kind === 'list' && viz.hide_when_empty === true && load.data !== null && visibleRows.length === 0) return null;

  const context: DrillContext | null =
    load.data === null ? null : { board, state, range: load.data.range, conditions };
  const drill = (row: ResultRow, bucket?: { startMs: number; spanMs: number }): void => {
    if (context === null) return;
    const action = drillAction(widget.drilldown, row, bucket === undefined ? context : { ...context, bucket });
    if (action !== null) onDrill(action);
  };
  const target = drillLabel(widget.drilldown, boardTitles);
  const bodyHeight = frameHeight(item.h) - FRAME_CHROME_PX;

  return (
    <section
      className={`cb-widget${viz?.kind === 'stat' ? ' cb-widget--stat' : ''}`}
      style={{ gridColumn: `${item.x + 1} / span ${item.w}`, gridRow: `${item.y + 1} / span ${item.h}` }}
      aria-labelledby={`w-${widget.id}`}
    >
      <header className="cb-widget__head">
        <h2 className="cb-widget__title" id={`w-${widget.id}`}>
          {widget.title}
        </h2>
        <HelpTip label={`${widget.title} 도움말`}>
          <span>{widget.question}</span>
          {widget.spec_ref !== null && <span className="cb-widget__ref"> ({widget.spec_ref})</span>}
          {target !== null && <span className="cb-widget__hint"> 누르면 {target} 간다.</span>}
          {load.data?.meta !== null && load.data?.meta !== undefined && (
            <span className="cb-widget__hint">
              {' '}
              {load.data.meta.engine} {load.data.meta.took_ms}ms
              {'from_rollup' in load.data.meta && load.data.meta.from_rollup === true ? ' · 롤업' : ''}
              {load.data.interval !== null ? ` · 간격 ${load.data.interval}` : ''}
            </span>
          )}
        </HelpTip>
        {widget.basis === 'raw' && (
          <span className="cb-badge" title="원본 테이블을 훑는 위젯이다(롤업이 아니다, SC-N1). 기간이 길면 느릴 수 있다.">
            원본
          </span>
        )}
        <span className="cb-widget__tools">
          {measures.length > 1 && (
            <SegmentedControl
              ariaLabel={`${widget.title} 값 고르기`}
              value={String(measureIndex)}
              options={measures.map((measure, at) => ({ value: String(at), label: measure.label ?? measure.column }))}
              onChange={(value) => setMeasureIndex(Number(value))}
            />
          )}
          {chartish && load.data !== null && (
            <button type="button" className="cb-linkbutton" aria-pressed={asTable} onClick={() => setAsTable((current) => !current)}>
              {asTable ? '그림' : '표'}
            </button>
          )}
          {load.data !== null && (
            <span className="cb-widget__asof" title="이 위젯이 데이터를 받은 시각(데이터 기준 시각)">
              {formatDateTime(load.data.fetchedAt)?.slice(11)}
              {load.loading ? ' ⟳' : ''}
            </span>
          )}
        </span>
      </header>
      <div className="cb-widget__body">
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
          <ProblemView error={load.error} />
        ) : load.data === null ? (
          <Skeleton label={`${widget.title} 불러오는 중`} block={viz.kind !== 'stat'} lines={1} />
        ) : (
          <VizBody
            viz={viz}
            widget={widget}
            data={load.data}
            rows={visibleRows}
            labeler={labeler}
            measureIndex={Math.min(measureIndex, Math.max(0, measures.length - 1))}
            asTable={asTable}
            height={Math.max(80, bodyHeight)}
            drillable={widget.drilldown !== null}
            context={context}
            onDrill={drill}
          />
        )}
      </div>
    </section>
  );
}

interface VizBodyProps {
  readonly viz: Viz;
  readonly widget: ContentWidget;
  readonly data: WidgetData;
  readonly rows: readonly ResultRow[];
  readonly labeler: Labeler;
  readonly measureIndex: number;
  readonly asTable: boolean;
  readonly height: number;
  readonly drillable: boolean;
  readonly context: DrillContext | null;
  readonly onDrill: (row: ResultRow, bucket?: { startMs: number; spanMs: number }) => void;
}

function VizBody(props: VizBodyProps) {
  const { viz, widget, data, rows, labeler, measureIndex, asTable, height, drillable, context, onDrill } = props;
  switch (viz.kind) {
    case 'stat': {
      const measure = viz.value;
      const spanMs = data.range.toMs - data.range.fromMs;
      const read = (source: readonly ResultRow[] | null): number | null => {
        const value = source === null ? null : numeric(source[0]?.[measure.column]);
        return measure.rate === undefined ? value : toRate(value, measure.rate.multiplier, spanMs);
      };
      const comparing = widget.source.kind === 'stats' && widget.source.compare === 'previous_period';
      const action = drillable && context !== null ? drillAction(widget.drilldown, data.rows[0] ?? {}, context) : null;
      return (
        <StatCompare
          // 위젯 제목이 머리줄에 있으므로 타일 라벨은 "무엇을 · 어느 기간"만 적는다(같은 글자를 두 번 쓰지 않는다).
          label={`${measure.label ?? '건수'} · ${context?.state.range.kind === 'relative' ? `지난 ${context.state.range.text}` : '고른 기간'}`}
          value={read(data.rows)}
          unit={measure.unit ?? 'count'}
          {...(comparing ? { previous: read(data.previous) } : {})}
          warnWhenNonzero={viz.tone === 'warn_when_nonzero'}
          {...(action?.kind === 'href' ? { href: action.href, hrefLabel: '근거 보기' } : {})}
        />
      );
    }
    case 'line':
    case 'stacked_bar':
    case 'mirror_area': {
      const spanMs = bucketSpan(data);
      const shaped = shapeTimeSeries(viz, rows, data.range, spanMs, measureIndex, labeler);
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
              onDrill(timeSeriesPickRow(viz, shaped, at, null), { startMs: Number(key), spanMs });
            } } : {})}
          />
        );
      }
      const legendRoom = shaped.series.length > 1 ? LEGEND_PX : 0;
      return (
        <TimeSeriesChart
          mode={viz.kind === 'line' ? 'line' : viz.kind === 'stacked_bar' ? 'stacked' : 'mirror'}
          bucketsMs={shaped.bucketsMs}
          bucketSpanMs={spanMs}
          series={shaped.series}
          unit={shaped.unit}
          height={Math.max(80, height - legendRoom)}
          label={widget.title}
          {...(viz.kind === 'mirror_area' ? { upLabel: labeler.label(viz.split.column, viz.split.up), downLabel: labeler.label(viz.split.column, viz.split.down) } : {})}
          {...(drillable
            ? {
                onPick: (bucketIndex: number, seriesKey: string | null) =>
                  onDrill(timeSeriesPickRow(viz, shaped, bucketIndex, seriesKey), { startMs: shaped.bucketsMs[bucketIndex] ?? 0, spanMs }),
              }
            : {})}
        />
      );
    }
    case 'bar': {
      const shaped = shapeBars(viz, rows, labeler);
      const pick = (categoryKey: string, seriesKey: string | null): void => {
        const row: Record<string, unknown> = { [viz.category]: shaped.categoryValues.get(categoryKey) };
        if (viz.series !== undefined && seriesKey !== null && shaped.seriesValues.has(seriesKey)) row[viz.series] = shaped.seriesValues.get(seriesKey);
        onDrill(row);
      };
      if (asTable) {
        return (
          <ScrollTable
            label={`${widget.title} 표`}
            columns={[{ key: 'c', label: viz.category }, ...shaped.series.map((s) => ({ key: s.key, label: s.label, numeric: true }))]}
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
          xTitle={viz.x}
          yTitle={viz.y}
          label={widget.title}
          {...(drillable ? { onPick: (xKey: string, yKey: string) => onDrill({ [viz.x]: shaped.raw.get(xKey), [viz.y]: shaped.raw.get(yKey) }) } : {})}
        />
      );
    }
    case 'gantt':
      return <GanttBody viz={viz} widget={widget} data={data} rows={rows} labeler={labeler} asTable={asTable} drillable={drillable} onDrill={onDrill} />;
    case 'top_table':
    case 'list':
      return <TableBody viz={viz} widget={widget} rows={rows} labeler={labeler} drillable={drillable} onDrill={onDrill} />;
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
  readonly onDrill: (row: ResultRow) => void;
}) {
  const shaped = shapeGantt(viz, rows, labeler, () => undefined);
  const pickBar = (key: string): void => {
    const row = shaped.source.get(key);
    if (row !== undefined) onDrill(row);
  };
  if (asTable) {
    return (
      <ScrollTable
        label={`${widget.title} 표`}
        columns={[
          { key: 'r', label: viz.row },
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
      {...(drillable ? { onPick: (bar: { key: string }) => pickBar(bar.key) } : {})}
    />
  );
}

function TableBody({
  viz,
  widget,
  rows,
  labeler,
  drillable,
  onDrill,
}: {
  readonly viz: TopTableViz | ListViz;
  readonly widget: ContentWidget;
  readonly rows: readonly ResultRow[];
  readonly labeler: Labeler;
  readonly drillable: boolean;
  readonly onDrill: (row: ResultRow) => void;
}) {
  // list `highlight_new`: 앞선 새로고침에 없던 행을 강조한다. 처음 받은 결과는 강조하지 않는다.
  const seen = useRef<Set<string> | null>(null);
  const highlight = viz.kind === 'list' && viz.highlight_new === true;
  const previous = highlight ? seen.current : null;
  const shown: RankRow[] = tableRows(viz.columns, rows, labeler, previous);
  useEffect(() => {
    if (highlight) seen.current = new Set(rows.map((row) => rowIdentity(viz.columns, row)));
  }, [highlight, rows, viz.columns]);
  return (
    <RankTable
      columns={tableColumns(viz.columns)}
      rows={shown}
      label={widget.title}
      tone={viz.kind === 'list' && viz.tone === 'alert' ? 'alert' : 'neutral'}
      empty={<div className="cb-placeholder">{viz.row_filter === undefined ? '행이 없다' : '조건에 맞는 행이 없다'}</div>}
      {...(drillable
        ? {
            onPick: (key: string) => {
              const row = rows[Number(key)];
              if (row !== undefined) onDrill(row);
            },
          }
        : {})}
    />
  );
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
