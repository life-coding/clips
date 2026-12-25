/**
 * 보안 화면 정보 구조의 세 화면(J16, navigation.md §1, SC2-D15~D18).
 *
 * - Monitor › 보안 관제 `#/monitor/security?tab=`: 구역 monitor의 탭 화면을 그린다. 없으면(S11-IA 이전 콘텐츠) 구역 monitor 화면들을
 *   탭으로 묶는다(호환 — 통합 탭·머리 숫자 없이, 탭마다 그 화면을 그대로).
 * - Dashboard › Overview `#/dashboard?view=`: 구역 dashboard의 첫 화면(고르개가 있으면 고르개). 없으면 빈 자리.
 * - Analysis › 조사 `#/analysis/investigate?entity=&v=`: 개체 종류 고르개 + 값 입력, 아래는 그 개체의 전체 화면(인자 = `v`).
 * - J39(type-tabs): 구역에 탭 보드(`menu.tab`)가 있으면 네 화면 모두 같은 탭 줄(`TabScreen`)이다 — 위 방식은 탭 보드를 모르는 server·콘텐츠의 호환.
 *   Analysis는 통합 탭이 조사 화면(T5), Report는 `#/report`가 탭 화면이다.
 */
import { useEffect, useRef, useState, type FormEvent, type ReactNode } from 'react';
import { getContentBoard, type ContentBoardSummary, type ContentEntity } from '@web/api-client';
import { Icon, Page, Skeleton } from '@web/design-system';
import { PATHS } from '@web/shell';
import { BoardPage, useHashSearch } from './BoardPage.tsx';
import { useContentEnv } from './environment.tsx';
import { toLiteral } from './model.ts';
import { compatMonitorTabs, dashboardBoard, hasTabBoards, investigateHref, securityBoard, singleParam } from './routes.ts';
import { TabScreen } from './TabScreen.tsx';
import type { ScreenTabs } from './BoardPage.tsx';
import { DashboardPage, ReportPage } from '../pages/PlaceholderPage.tsx';
import { firstBoardPath } from './menu.ts';

export function SecurityMonitorScreen() {
  const env = useContentEnv();
  const loaded = env.listed;
  if (hasTabBoards(env.boards, 'monitor')) return <TabScreen section="monitor" base={PATHS.monitorSecurity} label="보안 관제 탭" rotate />;
  const tabsBoard = securityBoard(env.boards);
  if (tabsBoard !== null) return <BoardPage boardId={tabsBoard.id} route={{ base: PATHS.monitorSecurity }} />;
  const compat = compatMonitorTabs(env.boards);
  if (compat.length === 0) {
    return <Page>{loaded ? <EmptyNotice text="보안 관제 콘텐츠가 없다 — 콘텐츠 팩에 구역 monitor 화면이 없다." /> : <Skeleton label="화면 목록 불러오는 중" lines={4} />}</Page>;
  }
  return <CompatTabs tabs={compat} />;
}

/**
 * 호환 탭(S11-IA 이전 콘텐츠): 화면마다 탭 하나. 꺼진 화면(장비 없음)은 "＋ 다른 장비 유형"으로(SC2-D16). 기간·장비는 주소를 함께 쓰므로 이어진다.
 */
function CompatTabs({ tabs }: { readonly tabs: readonly { readonly tab: string; readonly board: ContentBoardSummary }[] }) {
  const search = useHashSearch();
  const query = new URLSearchParams(search);
  const shown = tabs.filter((entry) => entry.board.enabled);
  const hidden = tabs.filter((entry) => !entry.board.enabled);
  const requested = query.get('tab');
  const current = shown.find((entry) => entry.tab === requested) ?? shown[0] ?? tabs[0];
  const list = useRef<HTMLDivElement | null>(null);
  if (current === undefined) return null;
  const select = (tab: string): void => {
    query.set('tab', tab);
    globalThis.location.hash = `${PATHS.monitorSecurity}?${query.toString()}`;
  };
  const header = (
    <div className="cb-tabs" ref={list}>
      <div className="cb-tabs__list" role="tablist" aria-label="보안 관제 탭">
        {shown.map((entry, at) => (
          <button
            key={entry.tab}
            type="button"
            role="tab"
            className="cb-tabs__tab"
            aria-selected={entry.tab === current.tab}
            tabIndex={entry.tab === current.tab ? 0 : -1}
            onClick={() => select(entry.tab)}
            onKeyDown={(event) => {
              if (event.key !== 'ArrowRight' && event.key !== 'ArrowLeft') return;
              event.preventDefault();
              const next = shown[(at + (event.key === 'ArrowRight' ? 1 : -1) + shown.length) % shown.length];
              if (next !== undefined) select(next.tab);
            }}
          >
            <span className="cb-tabs__key" aria-hidden="true">
              {at + 1}
            </span>
            {entry.board.menu?.label ?? entry.board.title}
          </button>
        ))}
      </div>
      {hidden.length > 0 && (
        <span className="cb-tabs__more" title={`등록된 장비가 없어 숨긴 유형: ${hidden.map((entry) => entry.board.title).join(', ')} — System › Devices에서 등록`}>
          ＋ 다른 장비 유형 ({hidden.length})
        </span>
      )}
    </div>
  );
  return <BoardPage key={current.board.id} boardId={current.board.id} route={{ base: PATHS.monitorSecurity, fixed: [['tab', current.tab]], header }} />;
}

export function DashboardScreen() {
  const env = useContentEnv();
  const loaded = env.listed;
  if (hasTabBoards(env.boards, 'dashboard')) return <TabScreen section="dashboard" base={PATHS.dashboard} label="대시보드 탭" />;
  const board = dashboardBoard(env.boards);
  if (board !== null) return <BoardPage boardId={board.id} route={{ base: PATHS.dashboard }} />;
  return loaded ? (
    <DashboardPage />
  ) : (
    <Page>
      <Skeleton label="화면 목록 불러오는 중" lines={4} />
    </Page>
  );
}

/**
 * Report 빈 자리(`#/report`, J24): 보고서 콘텐츠 화면(메뉴 구역 report)이 있으면 첫 화면으로 바꿔 보낸다(replace — 빈 자리를 기록에 남기지 않는다).
 * 없을 때만 빈 상태 화면(A22 "빈 상태 화면은 콘텐츠가 없을 때만").
 */
export function ReportScreen() {
  const env = useContentEnv();
  const tabbed = hasTabBoards(env.boards, 'report');
  const target = tabbed ? null : firstBoardPath(env.boards, 'report');
  useEffect(() => {
    if (target !== null) globalThis.location.replace(`#${target}`);
  }, [target]);
  if (tabbed) return <TabScreen section="report" base={PATHS.report} label="보고서 탭" />;
  if (target !== null || !env.listed) {
    return (
      <Page>
        <Skeleton label="보고서 불러오는 중" lines={4} />
      </Page>
    );
  }
  return <ReportPage />;
}

function EmptyNotice({ text }: { readonly text: string }) {
  return (
    <div className="cb-notice" role="note">
      <Icon name="info" />
      <div>{text}</div>
    </div>
  );
}

/** 조사 화면 머리: 개체 종류 고르개 + 값 입력(SC2-D18). 값은 개체 `type`의 리터럴로 맞는지 보고 넣는다. */
function InvestigatePicker({ entities, current, value }: { readonly entities: readonly ContentEntity[]; readonly current: ContentEntity; readonly value: string }) {
  const [draft, setDraft] = useState(value);
  useEffect(() => setDraft(value), [value]);
  const valid = draft.trim().length === 0 || toLiteral(current.type, draft) !== null;
  const submit = (event: FormEvent): void => {
    event.preventDefault();
    if (!valid) return;
    const keep = new URLSearchParams(globalThis.location.hash.split('?')[1] ?? '');
    const extra = new URLSearchParams();
    for (const key of ['range', 'from', 'to']) {
      const got = keep.get(key);
      if (got !== null) extra.set(key, got);
    }
    globalThis.location.hash = investigateHref(current.kind, draft.trim(), extra).slice(1);
  };
  return (
    <form className="cb-investigate" onSubmit={submit} role="search" aria-label="조사 대상">
      <div className="cb-viewsel" role="group" aria-label="개체 종류">
        {entities.map((entity) => (
          <button
            key={entity.kind}
            type="button"
            className="cb-viewsel__item"
            aria-pressed={entity.kind === current.kind}
            onClick={() => {
              globalThis.location.hash = investigateHref(entity.kind, null).slice(1);
            }}
          >
            {entity.title}
          </button>
        ))}
      </div>
      <label className="cb-param">
        <span>{current.title}</span>
        <input
          value={draft}
          maxLength={256}
          aria-invalid={!valid}
          placeholder={current.fields.join(' · ')}
          onChange={(event) => setDraft(event.target.value)}
        />
      </label>
      <button type="submit" className="ds-button ds-button--primary" disabled={!valid}>
        조사
      </button>
      {!valid && <span className="cb-status">{current.title} 값 모양이 아니다</span>}
    </form>
  );
}

export function InvestigateScreen() {
  const env = useContentEnv();
  if (hasTabBoards(env.boards, 'analysis')) {
    return (
      <TabScreen
        section="analysis"
        base={PATHS.investigate}
        label="분석 탭"
        builtinOverview={(header, tabs) => <Investigate tabsHeader={header} tabs={tabs} />}
      />
    );
  }
  return <Investigate />;
}

/** 조사 화면 본문. 탭 화면(J39)이면 탭 줄을 머리 위에 두고 탭 단축키를 넘긴다. */
function Investigate({ tabsHeader, tabs }: { readonly tabsHeader?: ReactNode; readonly tabs?: ScreenTabs } = {}) {
  const env = useContentEnv();
  const search = useHashSearch();
  const query = new URLSearchParams(search);
  const loaded = env.entitiesReady;
  const entities = [...env.entities].sort((a, b) => a.order - b.order || a.kind.localeCompare(b.kind));
  const requested = query.get('entity');
  const entity = entities.find((candidate) => candidate.kind === requested) ?? entities[0];
  const rawValue = query.get('v') ?? '';
  const value = rawValue.length > 256 ? '' : rawValue;
  const [param, setParam] = useState<{ readonly page: string; readonly name: string | null } | null>(null);
  useEffect(() => {
    if (entity === undefined) return undefined;
    const known = env.pageParams.get(entity.page);
    if (known !== undefined) {
      setParam({ page: entity.page, name: known });
      return undefined;
    }
    const controller = new AbortController();
    getContentBoard(entity.page, { signal: controller.signal }).then(
      (board) => setParam({ page: entity.page, name: singleParam(board) }),
      () => {
        if (!controller.signal.aborted) setParam({ page: entity.page, name: null });
      },
    );
    return () => controller.abort();
  }, [entity, env.pageParams]);

  if (entity === undefined) {
    return (
      <Page>
        {loaded ? <EmptyNotice text="개체 사전이 없다 — 콘텐츠 팩에 조사할 개체 종류(entities)가 없다." /> : <Skeleton label="개체 사전 불러오는 중" lines={3} />}
      </Page>
    );
  }
  const header = (
    <>
      {tabsHeader}
      <InvestigatePicker entities={entities} current={entity} value={value} />
    </>
  );
  if (param === null || param.page !== entity.page) {
    return (
      <Page>
        {header}
        <Skeleton label="조사 화면 불러오는 중" lines={3} />
      </Page>
    );
  }
  const literalOk = value.length > 0 && toLiteral(entity.type, value) !== null;
  return (
    <BoardPage
      key={`${entity.page}:${entity.kind}`}
      boardId={entity.page}
      route={{
        base: PATHS.investigate,
        fixed: [['entity', entity.kind], ...(value.length > 0 ? ([['v', value]] as const) : [])],
        paramValue: param.name === null || !literalOk ? null : { name: param.name, value },
        hideParamForm: param.name !== null,
        header,
        ...(tabs === undefined ? {} : { tabs }),
      }}
    />
  );
}
