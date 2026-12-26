/**
 * 탭 화면(J39, docs/ui/type-tabs.md T1~T7, spec/content/README.md §4.34) — 한 구역(Dashboard·Monitor·Analysis·Report)의 탭 보드를
 * 같은 탭 줄 [통합] [유형…] [＋ 다른 장비 유형]으로 묶어 그린다. 탭 하나 = 보드 파일 하나(또는 여럿).
 *
 * - 탭 줄 순서·글자는 콘텐츠(`menu.tab`·`tab_label`·`order`)가 정한다 — 장비 유형 이름을 코드에 두지 않는다(ADR-0009, AN-K3).
 * - T7: 장비가 등록되지 않은 유형 탭(보드 `enabled: false`)은 숨겨 "＋ 다른 장비 유형"에 모은다. 통합 탭은 숨지 않는다.
 *   등록됐지만 로그를 받은 적 없는 유형 탭은 보이고 "로그 없음 — 수신 설정으로"를 단다(NoLogsNotice, FC1).
 * - T6: 탭을 바꿔도 기간(`range`·`from`·`to`)과 필터 알약(`f`)은 주소에 남아 이어진다. 장비 고르개·옆 패널·인자는 그 탭 보드의 것이라 뺀다.
 *   옛 주소의 `?view=<보기 id>`(Dashboard 고르개)도 탭 키로 읽는다 — 보기 ID = 탭 키로 옮겼다(README §4.34 이행 규칙).
 * - 머리 숫자: 숨지 않은 탭마다 그 탭 보드의 `badge`를 읽는다(보드 정의를 받아야 위젯을 안다).
 * - 통합 탭 보드가 없는 구역(Analysis)은 `builtinOverview`가 통합 탭을 그린다(조사 화면, T5).
 */
import { useEffect, useMemo, useState, type ReactNode } from 'react';
import { getContentBoard, type ContentBoard, type ContentMenuSection } from '@web/api-client';
import { Page, Skeleton } from '@web/design-system';
import { BoardPage, boardPanelId, useHashSearch, type ScreenTabs } from './BoardPage.tsx';
import { useContentEnv } from './environment.tsx';
import { readBoardUrl } from './model.ts';
import { QueryQueue } from './queue.ts';
import { tabGroups, type TabGroup } from './routes.ts';
import { TypeTabs } from './TypeTabs.tsx';
import { BadgeCount } from './ViewBar.tsx';
import { NoLogsNotice } from './NoLogsNotice.tsx';
import { OVERVIEW_TAB, tabTypeCodes } from './views.ts';

/** 탭을 바꿀 때 주소에 남기는 칸(T6). */
const CARRIED = ['range', 'from', 'to', 'f'] as const;

export interface TabScreenProps {
  readonly section: ContentMenuSection;
  /** 탭 화면 경로(`/dashboard` 등). */
  readonly base: string;
  /** 탭 줄 이름(화면 낭독). */
  readonly label: string;
  /** 관제 순환 단추(Monitor). */
  readonly rotate?: boolean;
  /** 통합 탭 보드가 없을 때 통합 탭을 그린다 — 탭 줄(`header`)과 탭 단축키(`tabs`)를 받는다. */
  readonly builtinOverview?: (header: ReactNode, tabs: ScreenTabs) => ReactNode;
}

/** 주소의 탭 요청: `tab`, 없으면 옛 `view`. */
function requestedTab(query: URLSearchParams): string | null {
  return query.get('tab') ?? query.get('view');
}

export function TabScreen({ section, base, label, rotate = false, builtinOverview }: TabScreenProps) {
  const env = useContentEnv();
  const search = useHashSearch();
  const query = useMemo(() => new URLSearchParams(search), [search]);
  const groups = useMemo(() => tabGroups(env.boards, section, builtinOverview !== undefined), [env.boards, section, builtinOverview]);
  const shown = useMemo(() => groups.filter((group) => group.tab === OVERVIEW_TAB || group.enabled), [groups]);
  const hidden = groups.filter((group) => group.tab !== OVERVIEW_TAB && !group.enabled);
  const requested = requestedTab(query);
  const current = shown.find((group) => group.tab === requested) ?? shown[0];
  const askedHidden = requested !== null && current?.tab !== requested && hidden.some((group) => group.tab === requested);
  const askedBoard = query.get('board');
  const board =
    current?.boards.find((candidate) => candidate.id === askedBoard) ??
    current?.boards.find((candidate) => candidate.enabled) ??
    current?.boards[0];
  // 탭 머리 숫자와 보드가 같은 질의 줄을 쓴다 — 같은 위젯 질의(예: DDoS 진행 중 공격 수)를 한 번만 보낸다.
  const queue = useMemo(() => new QueryQueue(), []);
  useEffect(() => () => queue.clear(), [queue]);
  const badges = useTabBadges(shown, query, queue);

  if (current === undefined) {
    return (
      <Page>
        <Skeleton label="화면 목록 불러오는 중" lines={4} />
      </Page>
    );
  }

  const go = (tab: string, boardId: string | null, how: 'push' | 'replace'): void => {
    const next = new URLSearchParams();
    for (const key of CARRIED) for (const value of query.getAll(key)) next.append(key, value);
    if (tab !== OVERVIEW_TAB) next.set('tab', tab);
    if (boardId !== null) next.set('board', boardId);
    const rest = next.toString();
    const hash = `${base}${rest.length > 0 ? `?${rest}` : ''}`;
    if (how === 'push') globalThis.location.hash = hash;
    else globalThis.location.replace(`#${hash}`);
  };
  const panelId = boardPanelId(board?.id ?? `${section}.${current.tab}`);
  const typeCodes = board === undefined ? null : tabTypeCodes(board);
  const tabs: ScreenTabs = {
    key: `tabs:${section}`,
    ids: shown.map((group) => group.tab),
    current: current.tab,
    label: current.label,
    select: (tab, how) => {
      if (tab !== current.tab) go(tab, null, how);
    },
    rotate,
  };
  const header = (
    <>
      <TypeTabs
        label={label}
        tabs={shown.map((group) => ({ id: group.tab, label: group.label, ...(badges.has(group.tab) ? { badge: badges.get(group.tab) } : {}) }))}
        hidden={hidden.map((group) => group.label)}
        openHidden={askedHidden}
        current={current.tab}
        onSelect={(tab) => tabs.select(tab, 'push')}
        panelId={panelId}
      />
      {typeCodes !== null && <NoLogsNotice codes={typeCodes} label={current.label} />}
      {current.boards.length > 1 && board !== undefined && (
        // 한 탭에 보드가 여럿(README §4.34): 탭 안에서 `menu.label`로 고른다. 탭과 다른 모양 — 같은 탭 안의 화면 고르기다.
        <div className="cb-viewsel cb-tabboards" role="group" aria-label={`${current.label} 화면`}>
          {current.boards.map((candidate, at) => (
            <button
              key={candidate.id}
              type="button"
              className="cb-viewsel__item"
              aria-pressed={candidate.id === board.id}
              onClick={() => go(current.tab, at === 0 ? null : candidate.id, 'push')}
            >
              {candidate.menu?.label ?? candidate.title}
            </button>
          ))}
        </div>
      )}
    </>
  );

  if (board === undefined) {
    return builtinOverview === undefined ? null : <>{builtinOverview(header, tabs)}</>;
  }
  const first = current.boards[0]?.id === board.id;
  return (
    <BoardPage
      key={board.id}
      boardId={board.id}
      route={{
        base,
        fixed: [...(current.tab === OVERVIEW_TAB ? [] : ([['tab', current.tab]] as const)), ...(first ? [] : ([['board', board.id]] as const))],
        header,
        tabs,
        queue,
      }}
    />
  );
}

/**
 * 탭 머리 숫자(README §4.34): 숨지 않은 탭의 보드 정의를 받아 `badge`가 있으면 그 위젯 값을 그린다. 기간 = `badge.range`(없으면 주소의
 * 기간), 장비 고르개는 넣지 않는다(다른 탭의 장비가 아니다). 질의는 탭 화면의 줄 하나를 함께 쓴다.
 */
function useTabBadges(shown: readonly TabGroup[], query: URLSearchParams, queue: QueryQueue): ReadonlyMap<string, ReactNode> {
  const ids = useMemo(() => shown.flatMap((group) => group.boards.map((board) => board.id)), [shown]);
  const key = ids.join(',');
  const [defs, setDefs] = useState<ReadonlyMap<string, ContentBoard>>(new Map());
  useEffect(() => {
    const controller = new AbortController();
    const wanted = key.length === 0 ? [] : key.split(',');
    Promise.all(wanted.map((id) => getContentBoard(id, { signal: controller.signal }).catch(() => null))).then((loaded) => {
      if (controller.signal.aborted) return;
      setDefs(new Map(loaded.filter((board): board is ContentBoard => board !== null && board.badge != null).map((board) => [board.id, board])));
    }, () => undefined);
    return () => controller.abort();
  }, [key]);
  const out = new Map<string, ReactNode>();
  for (const group of shown) {
    const board = group.boards.map((candidate) => defs.get(candidate.id)).find((candidate) => candidate !== undefined);
    if (board === undefined) continue;
    const state = { ...readBoardUrl(query, board), device: null };
    out.set(
      group.tab,
      <BadgeCount board={board} badge={board.badge} typeNode={null} typeCodes={tabTypeCodes(board)} state={state} queue={queue} reloadToken={0} />,
    );
  }
  return out;
}
