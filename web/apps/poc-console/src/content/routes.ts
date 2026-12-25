/**
 * 보안 화면 정보 구조(J16, navigation.md §1·§2, SC2-D15~D18)의 경로 규칙 — 순수 함수.
 *
 * | 화면 | 경로 | 어떤 콘텐츠 화면을 그리나 |
 * |---|---|---|
 * | Monitor › 보안 관제 | `#/monitor/security?tab=` | 구역 monitor의 `presentation: tabs` 화면. 없으면(S11-IA 이전 콘텐츠) 구역 monitor의 화면들을 탭으로 묶는다(호환) |
 * | Dashboard › Overview | `#/dashboard?view=` | 구역 dashboard의 첫 화면(`selector` 또는 `page`) |
 * | Analysis › 조사 | `#/analysis/investigate?entity=&v=` | 개체 사전의 `page` 화면, 인자 = `v` |
 * | 네 구역의 탭 화면(J39) | 위 경로 + `?tab=<탭 키>[&board=<보드>]` | 구역의 탭 보드(`menu.tab`, README §4.34). 통합 탭이 보드가 아니면(Analysis) 내장 화면 |
 *
 * 장비 중립(ADR-0009): 장비 유형 이름을 보지 않는다. 화면 구역·모양·개체 사전만 본다.
 */
import type { ContentBoard, ContentBoardSummary, ContentEntity, ContentMenuSection } from '@web/api-client';
import { PATHS } from '@web/shell';
import { OVERVIEW_TAB, tabOf } from './views.ts';

function byOrder(a: ContentBoardSummary, b: ContentBoardSummary): number {
  return (a.menu?.order ?? 0) - (b.menu?.order ?? 0) || a.id.localeCompare(b.id);
}

function inSection(boards: readonly ContentBoardSummary[], section: string): ContentBoardSummary[] {
  return boards.filter((board) => board.menu?.section === section).sort(byOrder);
}

// --- 탭 보드(J39, README §4.34) ----------------------------------------------------------------------------------

/** 구역마다 탭 화면의 경로. 탭 보드의 옛 주소(`#/board/<id>`)는 이리로 바뀐다. */
export const SECTION_PATH: Readonly<Record<ContentMenuSection, string>> = {
  dashboard: PATHS.dashboard,
  monitor: PATHS.monitorSecurity,
  analysis: PATHS.investigate,
  report: PATHS.report,
};

/** 탭 하나 = 같은 `section`·`tab`의 탭 보드들. */
export interface TabGroup {
  readonly tab: string;
  /** 장비 유형 탭 = `menu.tab_label`, 통합 탭 = "통합"(화면 글자, README §4.34). */
  readonly label: string;
  /** `order` 순. 첫 보드가 탭의 기본. 비면 내장 통합 화면(Analysis 조사). */
  readonly boards: readonly ContentBoardSummary[];
  /** 장비 유형 탭: 보드 중 하나라도 켜져 있나(T7 — 꺼지면 숨긴다). 통합 탭은 늘 참. */
  readonly enabled: boolean;
}

export const OVERVIEW_LABEL = '통합';

/** 구역에 탭 보드가 있나(J39 이후 server·콘텐츠). 없으면 화면은 옛 방식(보기 화면·v1 메뉴 줄)으로 그린다. */
export function hasTabBoards(boards: readonly ContentBoardSummary[], section: ContentMenuSection): boolean {
  return boards.some((board) => board.menu?.section === section && tabOf(board) !== null);
}

/**
 * 구역의 탭 보드를 탭으로 묶는다: 통합 탭 먼저, 그다음 장비 유형 탭을 각 탭 첫 보드의 `order` 순으로(README §4.34).
 * `builtinOverview`면 통합 탭 보드가 없어도 빈 통합 탭(내장 화면 자리)을 맨 앞에 둔다.
 */
export function tabGroups(boards: readonly ContentBoardSummary[], section: ContentMenuSection, builtinOverview = false): TabGroup[] {
  const byTab = new Map<string, ContentBoardSummary[]>();
  for (const board of inSection(boards, section)) {
    const tab = tabOf(board);
    if (tab === null) continue;
    const list = byTab.get(tab) ?? [];
    list.push(board);
    byTab.set(tab, list);
  }
  if (byTab.size === 0) return [];
  const groups: TabGroup[] = [];
  const overview = byTab.get(OVERVIEW_TAB);
  if (overview !== undefined || builtinOverview) groups.push({ tab: OVERVIEW_TAB, label: OVERVIEW_LABEL, boards: overview ?? [], enabled: true });
  for (const [tab, list] of byTab) {
    if (tab === OVERVIEW_TAB) continue;
    const first = list[0];
    groups.push({ tab, label: first?.menu?.tab_label ?? first?.menu?.label ?? tab, boards: list, enabled: list.some((board) => board.enabled) });
  }
  return groups;
}

/** 탭 보드 주소(`#/board/<id>?…`) → 그 구역 탭 화면 주소. 탭 보드가 아니면 `null`. 통합 탭·탭의 첫 보드면 칸을 줄인다. */
export function tabBoardHref(summary: ContentBoardSummary, boards: readonly ContentBoardSummary[], search: URLSearchParams): string | null {
  const tab = tabOf(summary);
  const section = summary.menu?.section;
  if (tab === null || section === undefined) return null;
  const next = new URLSearchParams();
  if (tab !== OVERVIEW_TAB) next.set('tab', tab);
  const group = tabGroups(boards, section).find((candidate) => candidate.tab === tab);
  if (group !== undefined && group.boards[0]?.id !== summary.id) next.set('board', summary.id);
  // 옛 보기 화면(dashboard.overview 고르개 등 — 지금은 통합 탭 보드) 주소의 `view=`는 탭 화면이 탭 키로 읽는다(이행 규칙). 유형 탭이면 버린다.
  for (const [key, value] of search) {
    if (key === 'tab' || key === 'board' || (key === 'view' && tab !== OVERVIEW_TAB)) continue;
    next.append(key, value);
  }
  const rest = next.toString();
  return `#${SECTION_PATH[section]}${rest.length > 0 ? `?${rest}` : ''}`;
}

/** 보안 관제의 탭 화면(구역 monitor, `presentation: tabs`). 없으면 `null`. */
export function securityBoard(boards: readonly ContentBoardSummary[]): ContentBoardSummary | null {
  return inSection(boards, 'monitor').find((board) => board.presentation === 'tabs') ?? null;
}

/**
 * 호환 탭(S11-IA 이전 콘텐츠): 구역 monitor의 보기 없는 화면들. 탭 ID = 화면 ID의 마지막 마디(`monitor.firewall` → `firewall`) —
 * 옛 주소 `#/board/monitor.firewall`이 `?tab=firewall`로 바뀌는 규칙(shell `legacyBoardRedirect`)과 같다.
 */
export function compatMonitorTabs(boards: readonly ContentBoardSummary[]): { readonly tab: string; readonly board: ContentBoardSummary }[] {
  return inSection(boards, 'monitor')
    .filter((board) => (board.presentation ?? 'page') === 'page')
    .map((board) => ({ tab: board.id.slice(board.id.lastIndexOf('.') + 1), board }));
}

/** Dashboard › Overview가 그릴 화면(구역 dashboard의 첫 화면). 없으면 `null`(빈 자리). */
export function dashboardBoard(boards: readonly ContentBoardSummary[]): ContentBoardSummary | null {
  return inSection(boards, 'dashboard')[0] ?? null;
}

/** 이 화면을 `page`로 가진 개체 종류(조사 화면으로 옮겨 갈 화면). 없으면 `null`. */
export function entityOfPage(boardId: string, entities: readonly ContentEntity[]): ContentEntity | null {
  return entities.find((entity) => entity.page === boardId) ?? null;
}

/** 조사 화면 주소. */
export function investigateHref(entity: string, value: string | null, extra: URLSearchParams = new URLSearchParams()): string {
  const search = new URLSearchParams();
  search.set('entity', entity);
  if (value !== null && value.length > 0) search.set('v', value);
  for (const [key, val] of extra) if (key !== 'entity' && key !== 'v') search.append(key, val);
  return `#${PATHS.investigate}?${search.toString()}`;
}

/**
 * 콘텐츠 화면 주소(`#/board/<id>?…`, v1 드릴다운)를 새 정보 구조의 경로로 바꾼다:
 * 탭 화면 → 보안 관제(`view=` → `tab=`), 구역 dashboard 화면 → `#/dashboard`, 개체 전체 화면 → 조사(`p.<인자>` → `v`). 그 밖은 그대로.
 */
export function rewriteBoardHref(
  href: string,
  boards: readonly ContentBoardSummary[],
  entities: readonly ContentEntity[],
  pageParam: (boardId: string) => string | null = () => null,
): string {
  const match = /^#\/board\/([^?]+)(?:\?(.*))?$/.exec(href);
  if (match === null) return href;
  const id = match[1] ?? '';
  const search = new URLSearchParams(match[2] ?? '');
  const summary = boards.find((board) => board.id === id);
  const tabbed = summary === undefined ? null : tabBoardHref(summary, boards, search);
  if (tabbed !== null) return tabbed;
  if (summary?.presentation === 'tabs' && summary.menu?.section === 'monitor') {
    const view = search.get('view');
    search.delete('view');
    const rest = search.toString();
    return `#${PATHS.monitorSecurity}?${view === null ? '' : `tab=${encodeURIComponent(view)}`}${view !== null && rest.length > 0 ? '&' : ''}${rest}`;
  }
  if (summary?.menu?.section === 'dashboard' && dashboardBoard(boards)?.id === id) {
    const rest = search.toString();
    return `#${PATHS.dashboard}${rest.length > 0 ? `?${rest}` : ''}`;
  }
  const entity = entityOfPage(id, entities);
  if (entity !== null) {
    const name = pageParam(id);
    const value = name === null ? null : search.get(`p.${name}`);
    if (name !== null) search.delete(`p.${name}`);
    search.delete('view');
    return investigateHref(entity.kind, value, search);
  }
  return href;
}

/**
 * 개체 사전이 없을 때(S11-IA 이전 server — `GET /content/entities` `404`) 화면 정의에서 짐작한다: 구역 analysis의 화면 중
 * **필수 인자가 하나뿐인** 화면이 그 인자 이름의 개체 종류의 전체 화면이다(v1 대상 조사 = `ip`). 옆 패널도 같은 화면을 쓴다.
 */
export function guessEntities(boards: readonly Pick<ContentBoard, 'id' | 'params' | 'menu' | 'title'>[]): ContentEntity[] {
  const out: ContentEntity[] = [];
  for (const board of boards) {
    if (board.menu?.section !== 'analysis') continue;
    const required = board.params.filter((param) => param.required);
    const param = required[0];
    if (required.length !== 1 || param === undefined || out.some((entity) => entity.kind === param.name)) continue;
    out.push({ kind: param.name, title: param.label, type: param.type, fields: [...param.fields], drawer: board.id, page: board.id, order: board.menu.order });
  }
  return out;
}

/** 화면의 필수 인자 하나의 이름(옆 패널·조사 화면이 값을 넣을 자리). 없거나 둘 이상이면 `null`. */
export function singleParam(board: Pick<ContentBoard, 'params'>): string | null {
  const required = board.params.filter((param) => param.required);
  return required.length === 1 ? (required[0]?.name ?? null) : board.params.length === 1 ? (board.params[0]?.name ?? null) : null;
}
