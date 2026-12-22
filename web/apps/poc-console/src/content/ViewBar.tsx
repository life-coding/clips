/**
 * 보기 줄(J16, docs/ui/security-boards-design.md §1.2·§1.3, README §4.16).
 *
 * - `tabs`(Monitor 보안 관제): WAI-ARIA 탭(`role="tablist"`, 초점은 고른 탭 하나, `←` `→`로 옮기며 고른다). 탭 이름 옆에 머리 숫자(`badge`):
 *   `tone` 아이콘(● 위험 · ▲ 주의 · · 알림) + 숫자 + 화면 낭독 문구. 값이 없거나 0이면 그리지 않는다.
 * - `selector`(Dashboard): 화면 제목 옆 구분 단추(탭과 모양이 달라 "같은 화면의 보는 범위"임을 드러낸다). 머리 숫자는 달지 않는다.
 * - 숨은 보기(장비 없는 유형, SC2-D16)는 줄 끝 흐린 "＋ 다른 장비 유형" 한 칸 — 누르면 목록과 "System › Devices에서 등록" 안내.
 */
import { useEffect, useRef, useState, type ReactNode } from 'react';
import { readViz, type ContentBoard, type ContentBoardView } from '@web/api-client';
import { Popover, formatValue } from '@web/design-system';
import { PATHS } from '@web/shell';
import { toRate, type BoardUrlState } from './model.ts';
import { reduceTile, tileBaseline } from './S11Views.tsx';
import type { QueryQueue } from './queue.ts';
import { useWidgetData } from './useWidgetData.ts';
import type { ViewChoice } from './views.ts';
import { viewTypeCodes, viewTypeNode } from './views.ts';

const TONE_ICON: Readonly<Record<string, string>> = { critical: '●', warning: '▲', info: '·' };
const TONE_WORD: Readonly<Record<string, string>> = { critical: '위험', warning: '주의', info: '알림' };

export interface ViewBarProps {
  readonly board: ContentBoard;
  readonly choice: ViewChoice;
  readonly mode: 'tabs' | 'selector';
  readonly state: BoardUrlState;
  readonly queue: QueryQueue;
  readonly reloadToken: number;
  readonly onSelect: (viewId: string) => void;
  /** 탭 패널 id(`aria-controls`). */
  readonly panelId: string;
}

export function viewTabId(panelId: string, viewId: string): string {
  return `${panelId}-tab-${viewId}`;
}

export function ViewBar({ board, choice, mode, state, queue, reloadToken, onSelect, panelId }: ViewBarProps) {
  const holder = useRef<HTMLDivElement | null>(null);
  const current = choice.view?.id ?? null;

  const focusTab = (viewId: string): void => {
    holder.current?.querySelector<HTMLButtonElement>(`#${CSS.escape(viewTabId(panelId, viewId))}`)?.focus();
  };

  if (mode === 'selector') {
    return (
      <div className="cb-viewsel" role="group" aria-label="장비 유형 보기">
        {choice.shown.map((view) => (
          <button
            key={view.id}
            type="button"
            className="cb-viewsel__item"
            aria-pressed={view.id === current}
            onClick={() => onSelect(view.id)}
          >
            {view.label}
          </button>
        ))}
        <HiddenViews hidden={choice.hidden} openFirst={choice.askedHidden} compact />
      </div>
    );
  }

  return (
    <div className="cb-tabs" ref={holder}>
      <div className="cb-tabs__list" role="tablist" aria-label={`${board.title} 탭`}>
        {choice.shown.map((view, at) => (
          <button
            key={view.id}
            id={viewTabId(panelId, view.id)}
            type="button"
            role="tab"
            className="cb-tabs__tab"
            aria-selected={view.id === current}
            aria-controls={panelId}
            tabIndex={view.id === current ? 0 : -1}
            onClick={() => onSelect(view.id)}
            onKeyDown={(event) => {
              if (event.key !== 'ArrowRight' && event.key !== 'ArrowLeft' && event.key !== 'Home' && event.key !== 'End') return;
              event.preventDefault();
              const n = choice.shown.length;
              const next =
                event.key === 'Home' ? 0 : event.key === 'End' ? n - 1 : (at + (event.key === 'ArrowRight' ? 1 : -1) + n) % n;
              const target = choice.shown[next];
              if (target === undefined) return;
              onSelect(target.id);
              requestAnimationFrame(() => focusTab(target.id));
            }}
          >
            <span className="cb-tabs__key" aria-hidden="true">
              {at + 1 <= 9 ? at + 1 : ''}
            </span>
            {view.label}
            {view.badge !== null && (
              <ViewBadgeCount board={board} view={view} state={state} queue={queue} reloadToken={reloadToken} />
            )}
          </button>
        ))}
      </div>
      <HiddenViews hidden={choice.hidden} openFirst={choice.askedHidden} />
    </div>
  );
}

function HiddenViews({ hidden, openFirst, compact = false }: { readonly hidden: readonly ContentBoardView[]; readonly openFirst: boolean; readonly compact?: boolean }) {
  const anchor = useRef<HTMLButtonElement | null>(null);
  const [open, setOpen] = useState(openFirst);
  useEffect(() => {
    if (openFirst) setOpen(true);
  }, [openFirst]);
  if (hidden.length === 0) return null;
  return (
    <>
      <button
        ref={anchor}
        type="button"
        className="cb-tabs__more"
        aria-haspopup="dialog"
        aria-expanded={open}
        title="장비가 등록되지 않은 유형"
        onClick={() => setOpen((value) => !value)}
      >
        ＋{compact ? '' : ' 다른 장비 유형'}
        {compact && <span className="ds-sr-only">다른 장비 유형</span>}
      </button>
      <Popover open={open} onClose={() => setOpen(false)} anchor={anchor} label="다른 장비 유형" align="end" width={280}>
        <div className="cb-hidden">
          <p className="cb-hidden__head">등록된 장비가 없어 숨긴 유형</p>
          <ul>
            {hidden.map((view) => (
              <li key={view.id}>{view.label}</li>
            ))}
          </ul>
          <p className="cb-hidden__sub">
            <a href={`#${PATHS.devices}`}>System › Devices</a>에서 이 유형의 장비를 등록하면 탭이 생긴다.
          </p>
        </div>
      </Popover>
    </>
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
  const badge = view.badge;
  const widget = badge === null ? undefined : board.widgets[badge.widget];
  const viz = widget === undefined ? null : readViz(widget.viz);
  const usable = badge !== null && widget !== undefined && widget.availability.state === 'available' && viz?.kind === 'stat';
  const typeNode = viewTypeNode(view, { global: false });
  const load = useWidgetData({
    // 쓸 수 없으면 막힌 채로 둔다(질의하지 않는다). 훅 순서를 지키려고 위젯 자리는 늘 채운다.
    widget: widget ?? Object.values(board.widgets)[0]!,
    board,
    state: { ...state, range: badge?.range == null ? state.range : { kind: 'relative', text: badge.range }, params: {} },
    conditions: { device: state.device, params: new Map(), extra: typeNode === null ? [] : [typeNode] },
    slot: { typeNode, typeCodes: viewTypeCodes(view, { global: false }), inputPills: {}, inputParamFields: {} },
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
