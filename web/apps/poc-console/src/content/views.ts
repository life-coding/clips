/**
 * 화면 보기(J16, spec/content/README.md §4.16, SC2-D15~D17) — Monitor 탭(`presentation: tabs`, `?tab=`)과
 * Dashboard 보기(`selector`, `?view=` — 그리는 모양은 J39 T1부터 같은 탭 줄), 그리고 옆 패널 주소(`peek`). 순수 규칙.
 *
 * - 보기 순서 = server가 준 `views`(order 순). 첫 보기가 통합(기본).
 * - 숨은 보기(`enabled: false`)는 탭·고르개에 그리지 않고 "＋ 다른 장비 유형"에 모은다(SC2-D16).
 * - 주소의 보기 ID가 없거나 모르는 값·숨은 보기면 기본 보기. 숨은 보기를 가리켰으면 화면이 "＋" 목록을 연다.
 * - 장비 유형 보기의 자리(`global`이 아닌 것)에는 `device_type in (보기 코드)`(§4.2 7번).
 */
import type { ContentBoard, ContentBoardView, ContentEntity, ContentLayoutItem } from '@web/api-client';
import type { IrNode } from './model.ts';

export type Presentation = NonNullable<ContentBoard['presentation']>;

export function presentationOf(board: Pick<ContentBoard, 'presentation'>): Presentation {
  return board.presentation ?? 'page';
}

/** 보기가 있는 화면인가(탭·고르개이고 server가 `views`를 줬다). */
export function hasViews(board: Pick<ContentBoard, 'presentation' | 'views'>): boolean {
  const presentation = presentationOf(board);
  return (presentation === 'tabs' || presentation === 'selector') && (board.views?.length ?? 0) > 0;
}

/** 주소 칸 이름: 탭 화면은 `tab`, 고르개 화면은 `view`(README §4.4). */
export function viewParam(board: Pick<ContentBoard, 'presentation'>): 'tab' | 'view' {
  return presentationOf(board) === 'tabs' ? 'tab' : 'view';
}

export interface ViewChoice {
  /** 지금 보기. 보기 없는 화면이면 `null`. */
  readonly view: ContentBoardView | null;
  /** 탭·고르개에 그릴 보기(켜진 것, 순서대로). */
  readonly shown: readonly ContentBoardView[];
  /** "＋ 다른 장비 유형"에 모을 숨은 보기. */
  readonly hidden: readonly ContentBoardView[];
  /** 주소가 숨은 보기를 가리켰다(화면이 "＋" 목록을 연다). */
  readonly askedHidden: boolean;
}

const VIEW_ID = /^[a-z][a-z0-9_]{0,31}$/;

export function chooseView(board: Pick<ContentBoard, 'presentation' | 'views'>, requested: string | null): ViewChoice {
  if (!hasViews(board)) return { view: null, shown: [], hidden: [], askedHidden: false };
  const views = [...(board.views ?? [])].sort((a, b) => a.order - b.order);
  // 통합 보기는 화면이 켜져 있는 한 늘 보인다(첫 탭). 장비 유형 보기만 숨는다.
  const shown = views.filter((view, at) => view.enabled || at === 0);
  const hidden = views.filter((view, at) => !view.enabled && at !== 0);
  const valid = requested !== null && VIEW_ID.test(requested) ? requested : null;
  const hit = valid === null ? undefined : shown.find((view) => view.id === valid);
  const askedHidden = valid !== null && hit === undefined && hidden.some((view) => view.id === valid);
  return { view: hit ?? shown[0] ?? null, shown, hidden, askedHidden };
}

/** 지금 보기의 배치. 보기가 없으면 화면 배치. */
export function layoutOf(board: Pick<ContentBoard, 'layout'>, view: ContentBoardView | null): readonly ContentLayoutItem[] {
  return (view?.layout ?? board.layout).items;
}

/** §4.2 7번: 장비 유형 보기이고 자리가 `global`이 아니면 `device_type in (코드…)`. 그 밖은 `null`. */
export function viewTypeNode(view: ContentBoardView | null, item: Pick<ContentLayoutItem, 'global'>): IrNode | null {
  const codes = viewTypeCodes(view, item);
  if (codes === null) return null;
  return { op: 'in', field: 'device_type', values: codes.map((code) => ({ type: 'int64', value: code })) };
}

/**
 * §4.2 7번의 유형 코드. 장비 유형 보기이고 자리가 `global`이 아닐 때만, 아니면 `null`.
 * IR 노드(`viewTypeNode`)와 장비 상태 API 인자 `device_type_code`(H37)가 같은 판단을 쓰도록 한 곳에 둔다.
 */
export function viewTypeCodes(view: ContentBoardView | null, item: Pick<ContentLayoutItem, 'global'>): readonly number[] | null {
  if (view === null || view.group !== 'device_type' || item.global === true || view.device_types.length === 0) return null;
  return view.device_types.map((type) => type.code);
}

// --- 탭 보드(J39, README §4.34) ----------------------------------------------------------------------------------

/** 통합 탭의 탭 키. */
export const OVERVIEW_TAB = 'overview';

/** 탭 보드의 탭 키. 탭 보드가 아니면 `null`(J39 이전 server는 `menu.tab`을 주지 않는다 — v1 메뉴 줄). */
export function tabOf(board: { readonly menu: { readonly tab?: string | null } | null }): string | null {
  const tab = board.menu?.tab;
  return typeof tab === 'string' && VIEW_ID.test(tab) ? tab : null;
}

/**
 * 장비 유형 탭 보드의 유형 코드 — §4.2: 보드 `device_types`(1번)는 IR이라 장비 상태 원천에 닿지 않아 `device_type_code`로 넣는다.
 * 통합 탭·탭이 아닌 화면은 `null`(넣지 않는다).
 */
export function tabTypeCodes(board: Pick<ContentBoard, 'menu' | 'device_types'>): readonly number[] | null {
  const tab = tabOf(board);
  if (tab === null || tab === OVERVIEW_TAB || board.device_types.length === 0) return null;
  return board.device_types.map((type) => type.code);
}

/** 장비 유형 탭 보드의 글자(`menu.tab_label`). 그 밖은 `null`. */
export function tabTypeLabel(board: Pick<ContentBoard, 'menu' | 'device_types'>): string | null {
  return tabTypeCodes(board) === null ? null : (board.menu?.tab_label ?? null);
}

/** 보기 머리 숫자의 질의 기간(`badge.range`, 없으면 화면 기간). */
export function badgeRange(view: ContentBoardView): string | null {
  return view.badge?.range ?? null;
}

// --- 옆 패널 주소 `peek=<종류>:<값>` ----------------------------------------------------------------------------

export interface PeekRef {
  readonly entity: string;
  readonly value: string;
}

const ENTITY_KIND = /^[a-z][a-z0-9_]{0,31}$/;
/** 개체 값 글자 상한(SC2-N7: 주소 값 256자). */
export const MAX_PEEK_VALUE = 256;

export function encodePeek(peek: PeekRef): string {
  return `${peek.entity}:${encodeURIComponent(peek.value)}`;
}

/** 주소 `peek` → 개체. 개체 사전에 없는 종류, 빈 값·256자 초과는 버린다. */
export function decodePeek(raw: string | null, entities: ReadonlyMap<string, ContentEntity>): PeekRef | null {
  if (raw === null || raw.length > MAX_PEEK_VALUE * 3 + 40) return null;
  const at = raw.indexOf(':');
  if (at <= 0) return null;
  const entity = raw.slice(0, at);
  if (!ENTITY_KIND.test(entity) || !entities.has(entity)) return null;
  let value: string;
  try {
    value = decodeURIComponent(raw.slice(at + 1));
  } catch {
    return null;
  }
  return value.length === 0 || value.length > MAX_PEEK_VALUE ? null : { entity, value };
}
