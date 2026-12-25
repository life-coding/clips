/**
 * 옆 패널(J16, docs/ui/security-boards-design.md §2.4, README §4.19, SC2-D21).
 *
 * - 오른쪽 겹침, 폭 480px(넓은 화면은 40%까지 끌어서 넓힌다). 보던 화면을 흐리게·막지 않는다(뒤 화면도 누를 수 있다).
 * - 내용 = 개체 사전의 `drawer` 화면(`presentation: drawer`)을 인자 하나 = 누른 값으로 그린 것. 같은 콘텐츠 API·같은 위젯 렌더러.
 * - 기간: 보던 화면의 기간으로 연다(옆 패널 화면이 고를 수 있는 기간 안이면), 패널 안 빠른 전환 = 옆 패널 화면의 `time.ranges`.
 * - 패널 안 누르기: 다른 개체 → 패널 안에서 바뀌고 ‹ 뒤로(최대 5단). 거르기·빼기 → 알약은 **보던 화면**에(보던 화면이 못 쓰는 필드면 빠진다).
 *   이동(검색·전체 화면)은 화면을 떠난다 — `Ctrl`/가운데 누르기는 새 탭(링크라서 브라우저가 한다).
 * - `role="complementary"`, 열면 제목에 초점, `Esc`·✕로 닫으면 누른 자리로 초점이 돌아간다(BoardScreen).
 */
import { useEffect, useMemo, useRef, useState, type KeyboardEvent as ReactKeyboardEvent, type PointerEvent as ReactPointerEvent } from 'react';
import { getContentBoard, type ContentBoard, type ContentEntity } from '@web/api-client';
import { Icon, ProblemView, SegmentedControl, Skeleton } from '@web/design-system';
import { BoardGrid, useAsOf } from './BoardGrid.tsx';
import type { DrillAction } from './drilldown.ts';
import { searchHref } from './drilldown.ts';
import { relativeMs, toLiteral, type BoardRange, type BoardUrlState, type DynamicConditions, type IrNode } from './model.ts';
import type { ConstTable } from './pills.ts';
import { QueryQueue } from './queue.ts';
import { investigateHref, singleParam } from './routes.ts';
import type { Labeler } from './shape.ts';
import type { PeekRef } from './views.ts';
import type { WidgetViewProps } from './WidgetView.tsx';

export const DRAWER_WIDTH = 480;
const MIN_WIDTH = 360;
/** 넓은 화면의 최대 폭(화면의 40%). 480보다 좁아지지는 않는다. */
const MAX_SHARE = 0.4;
/** 패널 안 ‹ 뒤로 깊이(§2.4). */
export const MAX_DRAWER_STACK = 5;

export interface DrawerEntry extends PeekRef {
  /** 누른 칸의 필드(“이 값으로 거르기”에 쓴다). 주소에서 다시 열면 모른다. */
  readonly field?: string;
  /** 표의 `↑` `↓`로 넘어온 개체(J17) — 초점은 표에 남긴다(패널 제목으로 옮기면 다음 `↓`가 표에 닿지 않는다). */
  readonly stepped?: boolean;
  /**
   * 옆 패널 안 표에서 연 개체(J23): 그 표의 앞뒤 행 개체 목록과 지금 자리. 패널이 표를 덮으므로 `↑` `↓`(패널 제목에서)·‹ › 단추로
   * 앞뒤 행의 개체로 넘긴다(쌓지 않고 바꾼다 — 보드 표의 J17 넘기기와 같다).
   */
  readonly siblings?: readonly DrawerSibling[];
  readonly index?: number;
}

export interface DrawerSibling extends PeekRef {
  readonly field?: string;
}

export interface EntityDrawerProps {
  readonly entry: DrawerEntry;
  readonly entity: ContentEntity;
  readonly depth: number;
  readonly parentRange: BoardRange;
  /** 보던 화면이 알약으로 쓸 수 있는 필드(“이 값으로 거르기” 단추·패널 안 거르기를 켤지). */
  readonly parentFields: ReadonlySet<string>;
  readonly labeler: Labeler;
  readonly boardTitles: ReadonlyMap<string, string>;
  readonly onBack: () => void;
  readonly onClose: () => void;
  /** 앞뒤 행 개체로 넘기기(J23, `entry.siblings`가 있을 때). */
  readonly onStep?: (delta: -1 | 1) => void;
  /** 보던 화면에 알약을 더한다. */
  readonly onFilter: (field: string, value: string, op: 'eq' | 'ne') => void;
  readonly onDrill: (action: DrillAction) => void;
  /** 패널 안 위젯의 누르기(거르기는 보던 화면, 개체는 패널 안). BoardScreen이 만든다. */
  readonly makeInteractor: (drawerBoard: ContentBoard, onZoom: (range: BoardRange) => void) => WidgetViewProps['makeInteractor'];
}

function clampWidth(width: number): number {
  const max = Math.max(DRAWER_WIDTH, Math.floor(globalThis.innerWidth * MAX_SHARE));
  return Math.max(MIN_WIDTH, Math.min(width, max));
}

/** 패널을 열 때의 기간: 보던 화면의 상대 기간이 패널 화면 목록에 있으면 그것, 아니면 패널 화면 기본. 절대 기간은 상한 안이면 그대로. */
export function drawerRange(board: Pick<ContentBoard, 'time'>, parent: BoardRange): BoardRange {
  const maxMs = board.time.max_range === null ? null : relativeMs(board.time.max_range);
  if (parent.kind === 'absolute') {
    return maxMs === null || parent.toMs - parent.fromMs <= maxMs ? parent : { kind: 'relative', text: board.time.default_range };
  }
  if (board.time.ranges.includes(parent.text)) return parent;
  return { kind: 'relative', text: board.time.default_range };
}

export function EntityDrawer(props: EntityDrawerProps) {
  const { entry, entity, depth, parentRange, parentFields, labeler, boardTitles, onBack, onClose, onFilter, onDrill } = props;
  const [request, setRequest] = useState<{ readonly board: ContentBoard | null; readonly error: unknown }>({ board: null, error: null });
  const [width, setWidth] = useState(() => clampWidth(DRAWER_WIDTH));
  const heading = useRef<HTMLHeadingElement | null>(null);

  useEffect(() => {
    const controller = new AbortController();
    setRequest({ board: null, error: null });
    getContentBoard(entity.drawer, { signal: controller.signal }).then(
      (board) => setRequest({ board, error: null }),
      (error: unknown) => {
        if (!controller.signal.aborted) setRequest({ board: null, error });
      },
    );
    return () => controller.abort();
  }, [entity.drawer]);

  useEffect(() => {
    if (entry.stepped !== true) heading.current?.focus();
  }, [entry.entity, entry.value, entry.stepped]);

  const startResize = (event: ReactPointerEvent<HTMLDivElement>): void => {
    event.preventDefault();
    const onMove = (move: PointerEvent): void => setWidth(clampWidth(globalThis.innerWidth - move.clientX));
    const onUp = (): void => {
      globalThis.removeEventListener('pointermove', onMove);
      globalThis.removeEventListener('pointerup', onUp);
    };
    globalThis.addEventListener('pointermove', onMove);
    globalThis.addEventListener('pointerup', onUp);
  };
  const keyResize = (event: ReactKeyboardEvent<HTMLDivElement>): void => {
    if (event.key !== 'ArrowLeft' && event.key !== 'ArrowRight') return;
    event.preventDefault();
    setWidth((current) => clampWidth(current + (event.key === 'ArrowLeft' ? 40 : -40)));
  };

  const siblingCount = entry.siblings?.length ?? 0;
  const index = entry.index ?? -1;
  const stepping = props.onStep !== undefined && siblingCount > 1 && index >= 0;

  // “이 값으로 거르기”: 누른 칸의 필드, 모르면 개체 필드 중 보던 화면이 쓸 수 있는 첫 것. 넓히지 않는다(§4.20).
  const filterField = entry.field !== undefined && parentFields.has(entry.field) ? entry.field : entity.fields.find((field) => parentFields.has(field)) ?? null;
  const literal = toLiteral(entity.type, entry.value);
  const searchLink = useMemo(() => {
    if (literal === null) return null;
    const nodes = entity.fields.map((field) => ({ op: 'eq', field, value: { type: literal.type, value: literal.value } }));
    const filter: IrNode = nodes.length === 1 ? (nodes[0] as IrNode) : { op: 'or', nodes };
    const now = Date.now();
    const span = parentRange.kind === 'relative' ? (relativeMs(parentRange.text) ?? 3_600_000) : parentRange.toMs - parentRange.fromMs;
    const range = parentRange.kind === 'relative' ? { fromMs: now - span, toMs: now } : { fromMs: parentRange.fromMs, toMs: parentRange.toMs };
    return searchHref(
      { pass: [], filter, time: 'board' },
      {},
      { board: { params: [] }, state: { range: parentRange, device: null, params: {} }, range, conditions: { device: null, params: new Map() } },
    ).href;
  }, [entity.fields, literal, parentRange]);
  const fullHref = useMemo(() => {
    const extra = new URLSearchParams();
    if (parentRange.kind === 'relative') extra.set('range', parentRange.text);
    else {
      extra.set('from', new Date(parentRange.fromMs).toISOString());
      extra.set('to', new Date(parentRange.toMs).toISOString());
    }
    return investigateHref(entity.kind, entry.value, extra);
  }, [entity.kind, entry.value, parentRange]);

  return (
    <aside className="cb-drawer" role="complementary" aria-label={`${entity.title} ${entry.value} 상세`} style={{ width }}>
      <div
        className="cb-drawer__resize"
        role="separator"
        aria-orientation="vertical"
        aria-label="옆 패널 폭 (← → 로 조절)"
        aria-valuenow={width}
        aria-valuemin={MIN_WIDTH}
        aria-valuemax={Math.max(DRAWER_WIDTH, Math.floor(globalThis.innerWidth * MAX_SHARE))}
        tabIndex={0}
        onPointerDown={startResize}
        onKeyDown={keyResize}
      />
      <header className="cb-drawer__head">
        {depth > 1 && (
          <button type="button" className="cb-linkbutton" onClick={onBack} aria-label="앞 개체로 뒤로">
            ‹ 뒤로
          </button>
        )}
        <h2
          className="cb-drawer__title"
          ref={heading}
          tabIndex={-1}
          onKeyDown={
            stepping
              ? (event) => {
                  // 제목에 초점이 있을 때 ↑ ↓ = 앞뒤 행 개체(J23). 초점은 제목에 남아 다음 ↓가 이어진다.
                  if (event.key !== 'ArrowUp' && event.key !== 'ArrowDown') return;
                  event.preventDefault();
                  props.onStep?.(event.key === 'ArrowUp' ? -1 : 1);
                }
              : undefined
          }
          {...(stepping ? { 'aria-description': '↑ ↓ 로 표의 앞뒤 행' } : {})}
        >
          <span className="cb-drawer__kind">{entity.title}</span> {entry.value}
        </h2>
        {stepping && (
          <span className="cb-drawer__step" role="group" aria-label="표의 앞뒤 행">
            <button type="button" className="cb-iconbutton" disabled={index <= 0} onClick={() => props.onStep?.(-1)} aria-label="앞 행 개체 (↑)" title="앞 행 (↑)">
              ‹
            </button>
            <span className="cb-drawer__stepcount">
              {index + 1}/{siblingCount}
            </span>
            <button type="button" className="cb-iconbutton" disabled={index >= siblingCount - 1} onClick={() => props.onStep?.(1)} aria-label="뒤 행 개체 (↓)" title="뒤 행 (↓)">
              ›
            </button>
          </span>
        )}
        {/* J46(G7): 값 누르기의 기본이 옆 패널이 되어도 예전 기본(보던 화면 거르기)이 한 번에 되게 머리에 둔다. 보던 화면이 못 거르는 필드면 숨긴다. */}
        {filterField !== null && (
          <button
            type="button"
            className="cb-iconbutton cb-drawer__filter"
            title={`보던 화면을 ${entry.value}(으)로 거른다 — 알약으로 더한다`}
            onClick={() => onFilter(filterField, entry.value, 'eq')}
          >
            <Icon name="filter" size="sm" />
            <span>이 값으로 거르기</span>
          </button>
        )}
        <button type="button" className="cb-iconbutton" onClick={onClose} aria-label="옆 패널 닫기 (Esc)" title="닫기 (Esc)">
          <Icon name="x" size="sm" />
        </button>
      </header>
      <div className="cb-drawer__body">
        {request.error !== null ? (
          <ProblemView error={request.error} />
        ) : request.board === null ? (
          <Skeleton label="옆 패널 불러오는 중" lines={3} />
        ) : (
          <DrawerBoard
            key={`${entry.entity}:${entry.value}`}
            board={request.board}
            value={entry.value}
            parentRange={parentRange}
            labeler={labeler}
            boardTitles={boardTitles}
            onDrill={onDrill}
            makeInteractor={props.makeInteractor}
          />
        )}
      </div>
      <footer className="cb-drawer__foot">
        {searchLink !== null && (
          <a className="ds-button ds-button--secondary" href={searchLink}>
            검색에서 열기
          </a>
        )}
        <a className="ds-button ds-button--secondary" href={fullHref} title="Analysis › 조사에서 연다 (Ctrl+누르기 = 새 탭)">
          전체 화면 ↗
        </a>
      </footer>
    </aside>
  );
}

/** 옆 패널 화면 하나(인자 하나 = 개체 값). 패널 안 기간 전환은 패널만 바꾼다(주소에 남기지 않는다). */
function DrawerBoard({
  board,
  value,
  parentRange,
  labeler,
  boardTitles,
  onDrill,
  makeInteractor,
}: {
  readonly board: ContentBoard;
  readonly value: string;
  readonly parentRange: BoardRange;
  readonly labeler: Labeler;
  readonly boardTitles: ReadonlyMap<string, string>;
  readonly onDrill: (action: DrillAction) => void;
  readonly makeInteractor: EntityDrawerProps['makeInteractor'];
}) {
  const [range, setRange] = useState<BoardRange>(() => drawerRange(board, parentRange));
  const queue = useMemo(() => new QueryQueue(), []);
  useEffect(() => () => queue.clear(), [queue]);
  const asOf = useAsOf();
  const param = singleParam(board);
  const state: BoardUrlState = { range, device: null, params: param === null ? {} : { [param]: value } };
  const conditions = useMemo<DynamicConditions>(() => {
    const params = new Map();
    const declared = board.params.find((candidate) => candidate.name === param);
    const literal = declared === undefined ? null : toLiteral(declared.type, value);
    if (declared !== undefined && literal !== null) params.set(declared.name, literal);
    return { device: null, params };
  }, [board.params, param, value]);
  const interactor = useMemo(() => makeInteractor(board, setRange), [board, makeInteractor]);
  const constants: ConstTable = useMemo(() => new Map(), []);
  return (
    <>
      {board.time.ranges.length > 1 && (
        <div className="cb-drawer__range">
          {range.kind === 'relative' ? (
            <SegmentedControl
              ariaLabel="옆 패널 기간"
              value={range.text}
              options={board.time.ranges.map((text) => ({ value: text, label: text }))}
              onChange={(text) => setRange({ kind: 'relative', text })}
            />
          ) : (
            <button type="button" className="cb-linkbutton" onClick={() => setRange({ kind: 'relative', text: board.time.default_range })}>
              보던 기간 · 해제
            </button>
          )}
        </div>
      )}
      <BoardGrid
        board={board}
        items={board.layout.items}
        view={null}
        state={state}
        conditions={conditions}
        pills={[]}
        fields={new Map()}
        constants={constants}
        describeField={(field) => labeler.title(field)}
        blocked={conditions.params.size === 0 && param !== null}
        queue={queue}
        labeler={labeler}
        boardTitles={boardTitles}
        reloadToken={0}
        onDrill={onDrill}
        onFetched={asOf.report}
        {...(interactor === undefined ? {} : { makeInteractor: interactor })}
        expanded={null}
        onCollapse={() => undefined}
      />
    </>
  );
}
