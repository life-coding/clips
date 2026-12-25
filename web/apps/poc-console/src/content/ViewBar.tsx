/**
 * 보기 줄(J16 → J39, docs/ui/type-tabs.md T1, README §4.16) — 한 보드의 보기(`views[]`)를 공통 탭 줄(`TypeTabs`)로 그린다.
 *
 * - Monitor 보안 관제(`tabs`)와 Dashboard(`selector`) 모두 같은 탭 줄이다(T1: 오른쪽 위 구분 단추는 없앴다).
 *   주소 칸 이름만 다르다(`?tab=` · `?view=`, views.ts `viewParam`) — 옛 공유 링크가 그대로 열리도록.
 * - 탭 이름 옆 머리 숫자(`badge`): `tone` 아이콘(● 위험 · ▲ 주의 · · 알림) + 숫자 + 화면 낭독 문구. 값이 없거나 0이면 그리지 않는다.
 *   통합 탭에서 유형 전용 위젯을 뺀 자리(T2)는 그 유형 탭의 머리 숫자가 "숫자 + 링크" 몫을 한다.
 * - 숨은 보기(장비 없는 유형, SC2-D16)는 줄 끝 흐린 "＋ 다른 장비 유형" 한 칸 — 누르면 목록과 "System › Devices에서 등록" 안내.
 */
import type { ReactNode } from 'react';
import { readViz, type ContentBoard, type ContentBoardView } from '@web/api-client';
import { formatValue } from '@web/design-system';
import { toRate, type BoardUrlState, type IrNode } from './model.ts';
import { reduceTile, tileBaseline } from './S11Views.tsx';
import type { QueryQueue } from './queue.ts';
import { TypeTabs } from './TypeTabs.tsx';
import { useWidgetData } from './useWidgetData.ts';
import type { ViewChoice } from './views.ts';
import { viewTypeCodes, viewTypeNode } from './views.ts';

const TONE_ICON: Readonly<Record<string, string>> = { critical: '●', warning: '▲', info: '·' };
const TONE_WORD: Readonly<Record<string, string>> = { critical: '위험', warning: '주의', info: '알림' };

export interface ViewBarProps {
  readonly board: ContentBoard;
  readonly choice: ViewChoice;
  readonly state: BoardUrlState;
  readonly queue: QueryQueue;
  readonly reloadToken: number;
  readonly onSelect: (viewId: string) => void;
  /** 탭 패널 id(`aria-controls`). */
  readonly panelId: string;
}

export function ViewBar({ board, choice, state, queue, reloadToken, onSelect, panelId }: ViewBarProps) {
  return (
    <TypeTabs
      label={`${board.title} 탭`}
      tabs={choice.shown.map((view) => ({
        id: view.id,
        label: view.label,
        ...(view.badge === null
          ? {}
          : { badge: <ViewBadgeCount board={board} view={view} state={state} queue={queue} reloadToken={reloadToken} /> }),
      }))}
      hidden={choice.hidden.map((view) => view.label)}
      openHidden={choice.askedHidden}
      current={choice.view?.id ?? null}
      onSelect={onSelect}
      panelId={panelId}
    />
  );
}

/**
 * 보기 머리 숫자(README §4.16 `badge`): 그 위젯 + 보기 유형 거르기 + 장비 고르개, 기간 = `badge.range`(없으면 화면 기간),
 * `badge.refresh_s`마다. 질의는 화면 줄(동시 8개)을 함께 쓴다(SC2-N5).
 */
function ViewBadgeCount({
  board,
  view,
  state,
  queue,
  reloadToken,
}: {
  readonly board: ContentBoard;
  readonly view: ContentBoardView;
  readonly state: BoardUrlState;
  readonly queue: QueryQueue;
  readonly reloadToken: number;
}): ReactNode {
  return (
    <BadgeCount
      board={board}
      badge={view.badge}
      typeNode={viewTypeNode(view, { global: false })}
      typeCodes={viewTypeCodes(view, { global: false })}
      state={state}
      queue={queue}
      reloadToken={reloadToken}
    />
  );
}

/**
 * 머리 숫자 하나 — 보기 badge(§4.16)와 탭 보드 badge(§4.34)가 함께 쓴다. `typeNode`는 보기의 유형 거르기(§4.2 7번, 탭 보드는 이미
 * 정적 조건이라 `null`), `typeCodes`는 장비 상태 위젯의 `device_type_code`.
 */
export function BadgeCount({
  board,
  badge,
  typeNode,
  typeCodes,
  state,
  queue,
  reloadToken,
}: {
  readonly board: ContentBoard;
  readonly badge: ContentBoardView['badge'] | undefined;
  readonly typeNode: IrNode | null;
  readonly typeCodes: readonly number[] | null;
  readonly state: BoardUrlState;
  readonly queue: QueryQueue;
  readonly reloadToken: number;
}): ReactNode {
  const widget = badge == null ? undefined : board.widgets[badge.widget];
  const viz = widget === undefined ? null : readViz(widget.viz);
  const usable = badge != null && widget !== undefined && widget.availability.state === 'available' && viz?.kind === 'stat';
  const load = useWidgetData({
    // 쓸 수 없으면 막힌 채로 둔다(질의하지 않는다). 훅 순서를 지키려고 위젯 자리는 늘 채운다.
    widget: widget ?? Object.values(board.widgets)[0]!,
    board,
    state: { ...state, range: badge?.range == null ? state.range : { kind: 'relative', text: badge.range }, params: {} },
    conditions: { device: state.device, params: new Map(), extra: typeNode === null ? [] : [typeNode] },
    slot: { typeNode, typeCodes, inputPills: {}, inputParamFields: {} },
    blocked: !usable,
    refreshSeconds: badge?.refresh_s ?? 30,
    queue,
    reloadToken,
    paramFields: undefined,
    maxBuckets: 360,
  });
  if (!usable || viz?.kind !== 'stat' || load.data === null) return null;
  const tone = badge?.tone ?? 'info';
  const raw = reduceTile(load.data.rows, viz.value.column, viz.reduce);
  const value = viz.value.rate === undefined ? raw : toRate(raw, viz.value.rate.multiplier, load.data.range.toMs - load.data.range.fromMs);
  if (badge?.when === 'outside_baseline') {
    // §4.22 탭 머리 "!": 나쁜 쪽으로 벗어나면 숫자 없이 "!" — 쌓는 중·기준선 실패면 그리지 않는다.
    if (!tileBaseline(viz, load.data, value, Date.now()).badOutside) return null;
    return (
      <span className={`cb-badge cb-badge--${tone}`}>
        <span aria-hidden="true">!</span>
        <span className="ds-sr-only"> — {widget?.title} 평소 범위 벗어남</span>
      </span>
    );
  }
  if (value === null || value === 0) return null;
  return (
    <span className={`cb-badge cb-badge--${tone}`}>
      <span aria-hidden="true">{TONE_ICON[tone]} </span>
      {formatValue(value, viz.value.unit ?? 'count')}
      <span className="ds-sr-only">
        {' '}
        — {TONE_WORD[tone]}: {widget?.title} {value}
      </span>
    </span>
  );
}
