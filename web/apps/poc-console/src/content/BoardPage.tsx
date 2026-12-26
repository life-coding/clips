/**
 * 콘텐츠 화면 하나(J14 → J16). 화면 정의는 `GET /api/v1/content/boards/{id}`(server가 펼친 것)에서 오고 이 파일은 **그리기만** 한다 —
 * 장비 유형별 분기가 없다(ADR-0009). 화면 공통 조건(기간·장비·인자·보기·알약·옆 패널)은 주소에 남는다(SC-R10, README §4.4).
 *
 * 경로(navigation.md): `#/board/<id>`(메뉴 없는 화면·드릴다운), `#/monitor/security?tab=`(탭), `#/dashboard?view=`(고르개),
 * `#/analysis/investigate?entity=&v=`(개체 전체 화면). 경로는 부르는 쪽(screens.tsx)이 `route`로 준다.
 *
 * J16 누르기 모델(SC2-D19~D21, 짝 문서 §2):
 * - 값 그냥 누르기 = 그 자리에서 거르기(알약 + 되돌리기). 메뉴(오른쪽 누르기·`Shift+F10`)에 빼기·옆 패널·검색·이동·새 탭·기간 좁히기·펼치기·값 복사.
 * - 알약은 지금 보기의 것, 📌이면 모든 보기. 알약·기간 좁히기는 브라우저 기록에 쌓지 않고(되돌리기가 맡음) 보기·옆 패널 열기는 쌓는다.
 * - 옆 패널(개체 상세)은 오른쪽 겹침 — 보던 화면은 그대로다.
 * - 키: `1`~`9` 보기, `Ctrl+Z` 되돌리기, `f` 알약 줄, `/` 검색(알약·기간을 들고), `?` 단축키 도움말, `Esc` 메뉴 → 옆 패널 → (두 번) 마지막 알약.
 * - server가 `interaction`을 주지 않는 위젯(S11-IA 이전)은 v1처럼 누르면 드릴다운 대상으로 간다.
 */
import { useCallback, useEffect, useMemo, useRef, useState, useSyncExternalStore, type FormEvent, type ReactNode } from 'react';
import { getContentBoard, listDevices, type ContentBoard, type ContentLayoutItem, type ContentWidget, type Device } from '@web/api-client';
import { HelpTip, Icon, Page, ProblemView, RecordFlyout, SegmentedControl, Skeleton, type PickIntent } from '@web/design-system';
import { PATHS, PageTools } from '@web/shell';
import { formatDateTime, formatDateTimeShort } from '@web/api-client';
import { BoardGrid, slotKey, useAsOf, useLabeler } from './BoardGrid.tsx';
import { searchHref, type DrillAction, type DrillContext } from './drilldown.ts';
import { ROTATE_CHOICES, useRotateSetting, useTabRotation, type RotateSetting, type RotateSeconds } from './rotation.ts';
import { DeviceProbeContext, DeviceStatusProbe } from './EmptyReason.tsx';
import { AlertPeek } from './AlertPeek.tsx';
import { EntityDrawer, MAX_DRAWER_STACK, type DrawerEntry, type DrawerSibling } from './EntityDrawer.tsx';
import { useContentEnv } from './environment.tsx';
import { defaultPlan, entityTable, firstNavigation, hoverPlans, planActions, type ClickTarget, type PlanContext, type PlannedAction } from './interaction.ts';
import {
  DEFAULT_RANGES,
  dynamicConditions,
  missingRequiredParams,
  readBoardUrl,
  relativeMs,
  resolveRange,
  writeBoardUrl,
  type BoardRange,
  type BoardUrlState,
  type IrNode,
  type ResultRow,
} from './model.ts';
import { PillBar, pillSentence, type PillBarHandle, type PillText } from './PillBar.tsx';
import {
  MAX_UNDO,
  addConst,
  addFieldValue,
  clearUnpinned,
  constTable,
  encodePill,
  filterFieldTable,
  invertPill,
  pillNode,
  readPills,
  removePill,
  switchViewPills,
  togglePill,
  typedValue,
  type Pill,
} from './pills.ts';
import { QueryQueue } from './queue.ts';
import { comparisonRange, dayCount, describeRange, isReportBoard, matchingPreset, parsePreset, presetRange, reportPreset, systemTimeZone, type ReportPreset } from './report.ts';
import { ReportActions } from '../report/ReportActions.tsx';
import { ReportRange } from './ReportRange.tsx';
import { rewriteBoardHref } from './routes.ts';
import { ValueMenu, type ValueMenuItem } from './ValueMenu.tsx';
import { ViewBar } from './ViewBar.tsx';
import { chooseView, decodePeek, encodePeek, hasViews, layoutOf, presentationOf, viewParam, type PeekRef } from './views.ts';
import type { Interactor, QuickActions } from './WidgetView.tsx';
import './board.css';

/** 해시의 `?` 뒤. 해시가 바뀔 때마다 다시 읽는다. */
export function useHashSearch(): string {
  return useSyncExternalStore(
    (notify) => {
      window.addEventListener('hashchange', notify);
      return () => window.removeEventListener('hashchange', notify);
    },
    () => {
      const hash = globalThis.location.hash;
      const at = hash.indexOf('?');
      return at < 0 ? '' : hash.slice(at + 1);
    },
  );
}

/** 고르개에 둘 장비 수 상한(장비 대장 한 페이지). 넘으면 이름 검색이 필요하다 — 단계 2. */
const DEVICE_PICK_LIMIT = 200;
/** "필터 추가됨 · 되돌리기" 알림 시간(짝 문서 §2.5: 3초). */
const TOAST_MS = 3000;
/** `Esc` 두 번(마지막 알약 지우기)으로 보는 간격. */
const DOUBLE_ESC_MS = 1000;

/**
 * 화면 설명에서 명세 번호를 뺀다(J14-1: 운영자에게 "SC-R1", "M-FW1·FW3" 같은 추적용 번호는 뜻이 없다). 번호만 든 괄호와
 * "1차 위젯 D1~D5…" 같은 문장을 지운다. 콘텐츠 문구 자체를 고치는 일은 A 흐름 몫이다.
 */
export function operatorText(text: string): string {
  return text
    .replace(/\s*\((?:[A-Z]{1,3}(?:-[A-Z0-9]+)+|[A-Z]\d+)(?:[^()]*)\)/g, '')
    .replace(/\s*\d차 위젯[^.]*\.?/g, '')
    .replace(/\s{2,}/g, ' ')
    .trim();
}

/**
 * 설명의 첫 줄(J46, G8): 제목 아래 늘 보이는 한 줄. 첫 줄바꿈 또는 첫 문장(마침표·물음표 뒤 공백)까지. `rest`는 그 뒤가 남았는가 —
 * 남았을 때만 ⓘ에 전체를 둔다(같은 글을 두 번 보이지 않게).
 */
export function firstLine(text: string): { readonly line: string; readonly rest: boolean } {
  const trimmed = text.trim();
  const newline = trimmed.indexOf('\n');
  const head = newline < 0 ? trimmed : trimmed.slice(0, newline);
  const sentence = /^(.+?[.?!])\s/.exec(head);
  const line = (sentence?.[1] ?? head).trim();
  return { line, rest: line.length < trimmed.length };
}

/** 화면 경로와 경로가 고정한 것. */
export interface ScreenRoute {
  /** `?` 앞 경로(`/board/<id>`, `/monitor/security` …). */
  readonly base: string;
  /** 주소에 늘 남길 칸(조사 화면의 `entity`·`v`). */
  readonly fixed?: readonly (readonly [string, string])[];
  /** 인자 하나를 주소 `p.*`가 아니라 밖에서 채운다(조사 화면의 `v`). */
  readonly paramValue?: { readonly name: string; readonly value: string } | null;
  /** 화면 위(탭 줄 위)에 둘 것(조사 화면의 개체 고르개). */
  readonly header?: ReactNode;
  /** 인자 입력 줄을 숨긴다(조사 화면은 머리의 값 입력이 인자다). */
  readonly hideParamForm?: boolean;
  /** 질의 줄을 화면 밖(탭 화면)과 함께 쓴다 — 탭 머리 숫자와 같은 질의를 한 번만 보낸다. 없으면 이 화면이 하나 만든다. */
  readonly queue?: QueryQueue;
  /**
   * 탭 보드 화면(J39, README §4.34)의 탭 줄. 있으면 화면 단축키 1~9와 관제 순환(J23)이 보기 대신 이 탭을 돈다 —
   * 탭 줄은 보드 바깥(탭 화면)에 있지만 패널·메뉴가 열렸는지는 이 화면만 안다.
   */
  readonly tabs?: ScreenTabs;
}

export interface ScreenTabs {
  /** 순환 설정을 기억할 열쇠(구역마다). */
  readonly key: string;
  /** 보이는 탭(순서대로). */
  readonly ids: readonly string[];
  readonly current: string;
  /** 지금 탭 글자(탭 패널 이름). */
  readonly label: string;
  readonly select: (id: string, how: 'push' | 'replace') => void;
  /** 관제 순환 단추를 둔다(Monitor). */
  readonly rotate: boolean;
}

export interface BoardPageProps {
  readonly boardId: string;
  /** 없으면 `#/board/<id>`. */
  readonly route?: ScreenRoute;
}

export function BoardPage({ boardId, route }: BoardPageProps) {
  const [request, setRequest] = useState<{ readonly data: ContentBoard | null; readonly error: unknown }>({ data: null, error: null });
  useEffect(() => {
    const controller = new AbortController();
    setRequest({ data: null, error: null });
    getContentBoard(boardId, { signal: controller.signal }).then(
      (data) => setRequest({ data, error: null }),
      (error: unknown) => {
        if (!controller.signal.aborted) setRequest({ data: null, error });
      },
    );
    // 화면을 옮기면 읽던 정의를 버린다.
    return () => controller.abort();
  }, [boardId]);

  if (request.error !== null) {
    return (
      <Page>
        {route?.header}
        <ProblemView error={request.error} />
      </Page>
    );
  }
  if (request.data === null || request.data.id !== boardId) {
    return (
      <Page>
        {route?.header}
        <Skeleton label="화면 정의 불러오는 중" lines={4} />
      </Page>
    );
  }
  return <BoardScreen key={boardId} board={request.data} route={route ?? { base: `/board/${boardId}` }} />;
}

interface UndoEntry {
  readonly pills: readonly Pill[];
  readonly range: BoardRange;
}

/** 화면 상태 → 주소 해시. 순서: 고정 칸 → 기간·장비·인자 → 보기 → 알약 → 옆 패널. */
export function screenHash(
  route: Pick<ScreenRoute, 'base' | 'fixed' | 'paramValue'>,
  next: {
    readonly state: BoardUrlState;
    readonly viewKey: 'tab' | 'view' | null;
    readonly viewId: string | null;
    readonly pills: readonly Pill[];
    readonly peek: PeekRef | null;
  },
): string {
  const search = new URLSearchParams();
  for (const [key, value] of route.fixed ?? []) search.set(key, value);
  for (const [key, value] of new URLSearchParams(writeBoardUrl(next.state))) {
    if (route.paramValue != null && key === `p.${route.paramValue.name}`) continue;
    search.append(key, value);
  }
  if (next.viewKey !== null && next.viewId !== null) search.set(next.viewKey, next.viewId);
  for (const pill of next.pills) search.append('f', encodePill(pill));
  if (next.peek !== null) search.set('peek', encodePeek(next.peek));
  return `#${route.base}?${search.toString()}`;
}

/**
 * 주소가 이미 이 화면을 떠났나(다른 탭·다른 고정 칸). 주소가 바뀐 직후 탭 화면이 이 화면을 내리기 전에 이 화면이 먼저 새 주소로
 * 다시 그려질 수 있다 — 그때 이 화면이 주소를 쓰면(보고서 기간 프리셋) 자기 탭으로 되돌려 새 탭 요청을 지운다.
 */
export function addressLeftScreen(route: Pick<ScreenRoute, 'fixed' | 'tabs'>, query: URLSearchParams): boolean {
  if ((route.fixed ?? []).some(([key, value]) => query.get(key) !== value)) return true;
  const tabs = route.tabs;
  if (tabs === undefined) return false;
  const requested = query.get('tab') ?? query.get('view');
  return requested !== null && requested !== tabs.current && tabs.ids.includes(requested);
}

/** 화면의 탭 패널 id. 탭 화면(J39)의 탭 줄 `aria-controls`가 같은 값을 쓴다. */
export function boardPanelId(boardId: string): string {
  return `cb-panel-${boardId.replace(/\./g, '-')}`;
}

function isTyping(target: EventTarget | null): boolean {
  if (!(target instanceof HTMLElement)) return false;
  return target.isContentEditable || ['INPUT', 'TEXTAREA', 'SELECT'].includes(target.tagName);
}

type Draft = { readonly kind: 'field'; readonly field: string; readonly value: string } | { readonly kind: 'const'; readonly ref: string };

interface MenuState {
  readonly x: number;
  readonly y: number;
  readonly label: string;
  readonly items: readonly ValueMenuItem[];
  readonly anchor: HTMLElement | null;
}

function BoardScreen({ board, route }: { readonly board: ContentBoard; readonly route: ScreenRoute }) {
  const env = useContentEnv();
  const search = useHashSearch();
  const query = useMemo(() => new URLSearchParams(search), [search]);
  const fields = useMemo(() => filterFieldTable(board), [board]);
  const constants = useMemo(() => constTable(board), [board]);
  const entities = useMemo(() => entityTable(env.entities), [env.entities]);
  const labeler = useLabeler();

  const paramValue = route.paramValue;
  const state = useMemo(() => {
    const read = readBoardUrl(query, board);
    return paramValue == null ? read : { ...read, params: { ...read.params, [paramValue.name]: paramValue.value } };
  }, [query, board, paramValue]);
  const presentation = presentationOf(board);
  const viewKey = hasViews(board) ? viewParam(board) : null;
  const choice = useMemo(() => chooseView(board, viewKey === null ? null : query.get(viewKey)), [board, viewKey, query]);
  const view = choice.view;
  const pills = useMemo(() => readPills(query.getAll('f'), fields, constants), [query, fields, constants]);
  const peek = useMemo(() => decodePeek(query.get('peek'), entities), [query, entities]);
  const { conditions, invalid } = useMemo(() => dynamicConditions(board, state), [board, state]);
  const missing = missingRequiredParams(board, conditions);
  const sharedQueue = route.queue;
  const queue = useMemo(() => sharedQueue ?? new QueryQueue(), [sharedQueue]);
  const [reloadToken, setReloadToken] = useState(0);
  // J46 0건 이유: 장비 수신 상태는 보드에서 한 번(0건 카드가 생길 때) 읽는다. 다시 읽기를 누르면 새로 읽는다.
  const probeKey = `${board.id}|${reloadToken}`;
  const deviceProbe = useMemo(() => new DeviceStatusProbe(probeKey), [probeKey]);
  useEffect(() => () => deviceProbe.dispose(), [deviceProbe]);
  const [logRow, setLogRow] = useState<ResultRow | null>(null);
  const [alertPeek, setAlertPeek] = useState<{ readonly id: string; readonly row: ResultRow } | null>(null);
  const [undo, setUndo] = useState<readonly UndoEntry[]>([]);
  const [menu, setMenu] = useState<MenuState | null>(null);
  const [announce, setAnnounce] = useState('');
  const [toast, setToast] = useState<string | null>(null);
  const [expanded, setExpanded] = useState<{ readonly slot: string; readonly row: ResultRow } | null>(null);
  const [stack, setStack] = useState<readonly DrawerEntry[]>([]);
  const [help, setHelp] = useState(false);
  const pillMemory = useRef<ReadonlyMap<string, readonly Pill[]>>(new Map());
  const deviceMemory = useRef<Map<string, number | null>>(new Map());
  const peekReturn = useRef<HTMLElement | null>(null);
  const lastEsc = useRef(0);
  const pillBar = useRef<PillBarHandle | null>(null);
  const asOf = useAsOf();

  // 함께 쓰는 줄은 주인(탭 화면)이 비운다. 이 화면이 떠나면 기다리던 쪽이 끊겨(신호) 아무도 기다리지 않는 질의는 버려진다.
  useEffect(() => () => {
    if (sharedQueue === undefined) queue.clear();
  }, [queue, sharedQueue]);

  // 옆 패널 스택은 주소 `peek`(마지막 것)를 따른다 — 뒤로 가기·공유 링크로 바뀌면 스택을 그 하나로 맞춘다.
  useEffect(() => {
    setStack((current) => {
      if (peek === null) return [];
      const last = current.at(-1);
      if (last !== undefined && last.entity === peek.entity && last.value === peek.value) return current;
      const at = current.findIndex((entry) => entry.entity === peek.entity && entry.value === peek.value);
      return at >= 0 ? current.slice(0, at + 1) : [...current, peek].slice(-MAX_DRAWER_STACK);
    });
  }, [peek]);

  const describe = useCallback(
    (pill: Pill): PillText => {
      if (pill.kind === 'const') return { field: constants.get(pill.ref)?.title ?? pill.ref, values: [] };
      const definition = fields.get(pill.field);
      return { field: labeler.title(pill.field), values: pill.values.map((value) => labeler.label(pill.field, typedValue(definition, value))) };
    },
    [constants, fields, labeler],
  );

  const write = useCallback(
    (next: Partial<{ state: BoardUrlState; viewId: string | null; pills: readonly Pill[]; peek: PeekRef | null }>, how: 'push' | 'replace'): void => {
      const hash = screenHash(route, {
        state: next.state ?? state,
        viewKey,
        viewId: next.viewId !== undefined ? next.viewId : (view?.id ?? null),
        pills: next.pills ?? pills,
        peek: next.peek !== undefined ? next.peek : peek,
      });
      if (how === 'push') globalThis.location.hash = hash.slice(1);
      else globalThis.location.replace(hash);
    },
    [route, state, viewKey, view, pills, peek],
  );

  const say = useCallback((text: string, withToast = false): void => {
    setAnnounce(text);
    if (withToast) setToast(text);
  }, []);
  useEffect(() => {
    if (toast === null) return undefined;
    const timer = setTimeout(() => setToast(null), TOAST_MS);
    return () => clearTimeout(timer);
  }, [toast]);

  const changePills = useCallback(
    (next: readonly Pill[], message: string): void => {
      setUndo((current) => [...current, { pills, range: state.range }].slice(-MAX_UNDO));
      write({ pills: next }, 'replace');
      say(message, true);
    },
    [pills, state.range, write, say],
  );
  const doUndo = useCallback((): void => {
    const last = undo.at(-1);
    if (last === undefined) return;
    setUndo(undo.slice(0, -1));
    write({ pills: last.pills, state: { ...state, range: last.range } }, 'replace');
    say('되돌렸다');
  }, [undo, write, state, say]);

  const go = (next: BoardUrlState): void => write({ state: next }, 'push');

  // J24 보고서: 주소에 기간이 없으면 달력 프리셋(어제·지난주·지난달)을 절대 from·to로 적는다(replace — 처음 연 것이라 기록 하나).
  // J38: 옛 주소(report.daily|weekly|monthly)는 shell이 `preset=`을 남긴다 — 있으면 그 프리셋, 없으면 화면 기본 기간의 프리셋.
  const report = isReportBoard(board);
  const preset: ReportPreset | null = report ? reportPreset(board) : null;
  const presetPending = preset !== null && query.get('range') === null && query.get('from') === null;
  const asked = parsePreset(query.get('preset'));
  const left = addressLeftScreen(route, query);
  useEffect(() => {
    if (!presetPending || preset === null || left) return;
    write({ state: { ...state, range: { kind: 'absolute', ...presetRange(asked ?? preset, Date.now()) } } }, 'replace');
  }, [presetPending, preset, asked, state, write, left]);
  // 인쇄(J24): 보고서가 떠 있는 동안 표시를 달고(인쇄 CSS가 셸을 숨긴다), 인쇄할 때만 라이트 색으로 바꿨다가 되돌린다.
  useEffect(() => {
    if (!report) return undefined;
    const root = document.documentElement;
    root.dataset['report'] = 'on';
    let saved: string | undefined;
    const before = (): void => {
      saved = root.dataset['theme'];
      root.dataset['theme'] = 'light';
    };
    const after = (): void => {
      if (saved === undefined) delete root.dataset['theme'];
      else root.dataset['theme'] = saved;
    };
    globalThis.addEventListener('beforeprint', before);
    globalThis.addEventListener('afterprint', after);
    return () => {
      delete root.dataset['report'];
      globalThis.removeEventListener('beforeprint', before);
      globalThis.removeEventListener('afterprint', after);
    };
  }, [report]);
  const rewrite = useCallback(
    (href: string) => rewriteBoardHref(href, env.boards, env.entities, (id) => env.pageParams.get(id) ?? null),
    [env],
  );
  const onDrill = useCallback(
    (action: DrillAction): void => {
      if (action.kind === 'log') setLogRow(action.row);
      else if (action.kind === 'alert') setAlertPeek({ id: action.id, row: action.row });
      else globalThis.location.hash = rewrite(action.href).slice(1);
    },
    [rewrite],
  );

  const selectView = useCallback(
    (viewId: string, how: 'push' | 'replace' = 'push'): void => {
      if (view === null || viewId === view.id) return;
      const switched = switchViewPills(pills, pillMemory.current, view.id, viewId);
      pillMemory.current = switched.memory;
      // 장비 고르개는 보기마다 따로 기억한다 — 다른 유형 장비 ID는 그 보기에서 뜻이 없다(§4.16).
      deviceMemory.current.set(view.id, state.device);
      const device = deviceMemory.current.get(viewId) ?? null;
      write({ viewId, pills: switched.pills, state: { ...state, device } }, how);
      say(`${board.views?.find((candidate) => candidate.id === viewId)?.label ?? viewId} 보기`);
    },
    [view, pills, state, write, say, board.views],
  );

  // J23 관제 화면 탭 순환(SC2-D12): 켠 화면만, 만지면 멈춤, 패널·메뉴가 열려 있으면 멈춤. 주소는 바꿔 쓴다.
  // J39: 탭 보드 화면이면 탭 화면이 준 탭을, 아니면 보기를 돈다.
  const outer = route.tabs;
  const tabIds = useMemo(() => outer?.ids ?? choice.shown.map((candidate) => candidate.id), [outer, choice.shown]);
  const selectTab = useCallback(
    (id: string, how: 'push' | 'replace' = 'push'): void => (outer === undefined ? selectView(id, how) : outer.select(id, how)),
    [outer, selectView],
  );
  const canRotate = (outer === undefined ? presentation === 'tabs' : outer.rotate) && tabIds.length > 1;
  const [rotate, setRotate] = useRotateSetting(outer?.key ?? board.id);
  const rotating = rotate.on && canRotate;
  const pausedUntil = useTabRotation({
    setting: { ...rotate, on: rotating },
    shown: tabIds,
    current: outer?.current ?? view?.id ?? null,
    busy: stack.length > 0 || menu !== null || help,
    onRotate: (id) => selectTab(id, 'replace'),
  });

  const openPeek = useCallback(
    (entry: DrawerEntry, anchor: HTMLElement | null): void => {
      const last = stack.at(-1);
      // 같은 값을 다시 누르면 닫는다(§2.4).
      if (last !== undefined && last.entity === entry.entity && last.value === entry.value) {
        setStack([]);
        write({ peek: null }, 'replace');
        return;
      }
      if (stack.length === 0) peekReturn.current = anchor;
      setStack([...stack, entry].slice(-MAX_DRAWER_STACK));
      write({ peek: { entity: entry.entity, value: entry.value } }, 'push');
      say(`옆 패널: ${entities.get(entry.entity)?.title ?? entry.entity} ${entry.value}`);
    },
    [stack, write, say, entities],
  );
  const closePeek = useCallback((): void => {
    setStack([]);
    write({ peek: null }, 'replace');
    const back = peekReturn.current;
    peekReturn.current = null;
    if (back?.isConnected === true) back.focus();
  }, [write]);
  const backPeek = useCallback((): void => {
    const previous = stack.at(-2);
    if (previous === undefined) return;
    setStack(stack.slice(0, -1));
    write({ peek: { entity: previous.entity, value: previous.value } }, 'replace');
  }, [stack, write]);

  /**
   * 표 `↑` `↓`(J17, 짝 문서 §2.4 "표에서 이전·다음"): 옆 패널이 열려 있으면 맨 위 개체를 그 행의 개체로 바꾼다. 스택을 쌓지 않고
   * 주소도 바꿔 쓴다(replace) — 훑어보기는 기록이 아니다. 패널이 닫혀 있거나 그 행에 개체가 없으면 아무것도 하지 않는다.
   */
  const stepPeek = useCallback(
    (plans: readonly PlannedAction[]): void => {
      if (stack.length === 0) return;
      const plan = plans.find((candidate) => candidate.kind === 'peek');
      if (plan === undefined || plan.kind !== 'peek') return;
      const last = stack.at(-1);
      if (last !== undefined && last.entity === plan.entity && last.value === plan.value) return;
      setStack([...stack.slice(0, -1), { entity: plan.entity, value: plan.value, field: plan.field, stepped: true }]);
      write({ peek: { entity: plan.entity, value: plan.value } }, 'replace');
      say(`옆 패널: ${entities.get(plan.entity)?.title ?? plan.entity} ${plan.value}`);
    },
    [stack, write, say, entities],
  );

  /** J23: 패널 안 표에서 연 개체를 그 표의 앞(-1)·뒤(+1) 행 개체로 바꾼다(쌓지 않음, 주소 replace). 끝에서는 멈춘다. */
  const stepSibling = useCallback(
    (delta: -1 | 1): void => {
      const last = stack.at(-1);
      if (last?.siblings === undefined || last.index === undefined) return;
      const index = last.index + delta;
      const next = last.siblings[index];
      if (next === undefined) return;
      setStack([...stack.slice(0, -1), { ...next, siblings: last.siblings, index, stepped: true }]);
      write({ peek: { entity: next.entity, value: next.value } }, 'replace');
      say(`옆 패널: ${entities.get(next.entity)?.title ?? next.entity} ${next.value} (${index + 1}/${last.siblings.length})`);
    },
    [stack, write, say, entities],
  );

  const addPills = useCallback(
    (drafts: readonly Draft[], op: 'eq' | 'ne'): void => {
      let next: Pill[] = [...pills];
      for (const draft of drafts) {
        next = draft.kind === 'field' ? addFieldValue(next, draft.field, op, draft.value) : addConst(next, draft.ref, op === 'ne');
      }
      const added = next.filter((pill) => !pills.includes(pill));
      const words = added.map((pill) => pillSentence(pill, describe(pill))).join(', ');
      changePills(next, `필터 ${op === 'eq' ? '추가' : '제외 추가'}: ${words || '같은 조건'} — 되돌리려면 Ctrl+Z`);
    },
    [pills, describe, changePills],
  );

  const run = useCallback(
    (plan: PlannedAction, slot: string, pick: PickIntent | null, newTab = false): void => {
      switch (plan.kind) {
        case 'filter':
        case 'exclude':
          addPills(plan.pills, plan.kind === 'filter' ? 'eq' : 'ne');
          return;
        case 'peek':
          openPeek({ entity: plan.entity, value: plan.value, field: plan.field }, pick?.anchor ?? null);
          return;
        case 'search':
        case 'open':
          if (plan.alert !== undefined && !newTab) {
            setAlertPeek(plan.alert);
            return;
          }
          if (plan.href === null) {
            if (plan.log !== undefined) setLogRow(plan.log);
            return;
          }
          if (newTab) globalThis.open(plan.href, '_blank', 'noopener');
          else globalThis.location.hash = plan.href.slice(1);
          return;
        case 'time_zoom':
          setUndo((current) => [...current, { pills, range: state.range }].slice(-MAX_UNDO));
          write({ state: { ...state, range: { kind: 'absolute', fromMs: plan.fromMs, toMs: plan.toMs } } }, 'replace');
          say(`기간을 ${formatDateTimeShort(plan.fromMs)} ~ ${formatDateTimeShort(plan.toMs)}로 좁혔다 — 되돌리려면 Ctrl+Z`, true);
          return;
        case 'expand':
          setExpanded({ slot, row: plan.row });
          return;
        default: {
          const exhaustive: never = plan;
          void exhaustive;
        }
      }
    },
    [addPills, openPeek, pills, state, write, say],
  );

  const openMenu = useCallback(
    (plans: readonly PlannedAction[], target: ClickTarget, slot: string, pick: PickIntent, title: string, runner = run): void => {
      const nav = firstNavigation(plans);
      const value = target.column === null ? null : target.row[target.column];
      const copied = value === null || value === undefined ? null : String(value);
      const hint: Partial<Record<PlannedAction['kind'], string>> = { filter: 'Enter', exclude: '-', peek: 'i' };
      const items: ValueMenuItem[] = [
        ...plans.map((plan) => {
          const key = hint[plan.kind];
          return { key: plan.kind, label: plan.label, ...(key === undefined ? {} : { hint: key }), onSelect: () => runner(plan, slot, pick) };
        }),
        ...(nav === null ? [] : [{ key: 'newtab', label: '새 탭에서 열기', hint: 'Ctrl+누르기', onSelect: () => runner(nav, slot, pick, true) }]),
        ...(copied === null
          ? []
          : [
              {
                key: 'copy',
                label: '값 복사',
                onSelect: () => {
                  const clipboard = globalThis.navigator.clipboard as Clipboard | undefined;
                  if (clipboard === undefined) return say('복사하지 못했다');
                  void clipboard.writeText(copied).then(
                    () => say('값을 복사했다'),
                    () => say('복사하지 못했다'),
                  );
                },
              },
            ]),
      ];
      if (items.length === 0) return;
      const rect = pick.anchor?.getBoundingClientRect();
      const pointer = pick.x !== 0 || pick.y !== 0;
      const label = `${title}${copied === null ? '' : ` ${labeler.label(target.column ?? '', value)}`} 동작`;
      setMenu({ x: pointer ? pick.x : (rect?.left ?? 0), y: pointer ? pick.y : (rect?.bottom ?? 0), label, items, anchor: pick.anchor });
    },
    [run, say, labeler],
  );

  /** 위젯 하나의 누르기 처리. 보던 화면(이 화면)의 알약·옆 패널·이동으로 이어진다. */
  const makeInteractor = useCallback(
    (widget: ContentWidget, item: ContentLayoutItem, drill: DrillContext | null, pillNodes: readonly IrNode[]): Interactor | null => {
      const slot = slotKey(item);
      const context: PlanContext = { widget, fields, entities, pillNodes, drill, rewriteHref: rewrite };
      return {
        act: (target, pick) => {
          const plans = planActions(target, context);
          if (pick.intent === 'menu') return openMenu(plans, target, slot, pick, widget.title);
          if (pick.intent === 'exclude' || pick.intent === 'peek') {
            const plan = plans.find((candidate) => candidate.kind === pick.intent);
            if (plan !== undefined) run(plan, slot, pick);
            return;
          }
          if (pick.newTab) {
            const nav = firstNavigation(plans);
            if (nav !== null) return run(nav, slot, pick, true);
          }
          const plan = defaultPlan(target, context, plans);
          if (plan !== null) run(plan, slot, pick);
          else openMenu(plans, target, slot, pick, widget.title);
        },
        quick: (target): QuickActions => quickOf(hoverPlans(planActions(target, context)), (plan) => run(plan, slot, null)),
        follow: (target) => stepPeek(planActions(target, context)),
        // J23 끌어 고르기: 버킷 누르기의 time_zoom과 같은 길(되돌리기 기록·알림).
        zoom: (fromMs, toMs) => run({ kind: 'time_zoom', label: '고른 구간으로 기간 좁히기', fromMs, toMs }, slot, null),
      };
    },
    [fields, entities, rewrite, openMenu, run, stepPeek],
  );

  /** 옆 패널 안 위젯의 누르기: 거르기·빼기는 보던 화면(쓸 수 있는 필드만), 개체는 패널 안, 기간 좁히기는 패널 기간. */
  const makeDrawerInteractor = useCallback(
    (drawerBoard: ContentBoard, onZoom: (range: BoardRange) => void) =>
      (widget: ContentWidget, item: ContentLayoutItem, drill: DrillContext | null, pillNodes: readonly IrNode[]): Interactor | null => {
        const slot = `drawer:${drawerBoard.id}:${slotKey(item)}`;
        const context: PlanContext = { widget, fields: filterFieldTable(drawerBoard), entities, pillNodes, drill, rewriteHref: rewrite };
        const usable = (plans: readonly PlannedAction[]): PlannedAction[] =>
          plans.flatMap((plan): PlannedAction[] => {
            if (plan.kind === 'filter' || plan.kind === 'exclude') {
              const kept = plan.pills.filter((draft) => (draft.kind === 'field' ? fields.has(draft.field) : constants.has(draft.ref)));
              return kept.length === 0 ? [] : [{ ...plan, pills: kept }];
            }
            return plan.kind === 'expand' ? [] : [plan];
          });
        const runHere = (plan: PlannedAction, _slot: string, pick: PickIntent | null, newTab = false, siblings?: readonly DrawerSibling[]): void => {
          if (plan.kind === 'time_zoom') onZoom({ kind: 'absolute', fromMs: plan.fromMs, toMs: plan.toMs });
          else if (plan.kind === 'peek' && siblings !== undefined && siblings.length > 1) {
            // J23: 패널 안 표에서 연 개체는 그 표의 앞뒤 행 개체를 기억한다(‹ › · ↑ ↓로 넘긴다).
            const index = siblings.findIndex((sibling) => sibling.entity === plan.entity && sibling.value === plan.value);
            openPeek({ entity: plan.entity, value: plan.value, field: plan.field, ...(index < 0 ? {} : { siblings, index }) }, pick?.anchor ?? null);
          } else run(plan, slot, pick, newTab);
        };
        /** 표의 보이는 행 → 행마다 옆 패널 개체(없는 행은 빼고, 같은 개체는 한 번). */
        const siblingsOf = (target: ClickTarget): DrawerSibling[] | undefined => {
          if (target.siblings === undefined) return undefined;
          const out: DrawerSibling[] = [];
          for (const row of target.siblings) {
            const peek = usable(planActions({ ...target, row, siblings: undefined }, context)).find((plan) => plan.kind === 'peek');
            if (peek === undefined || peek.kind !== 'peek') continue;
            if (out.some((entry) => entry.entity === peek.entity && entry.value === peek.value)) continue;
            out.push({ entity: peek.entity, value: peek.value, field: peek.field });
          }
          return out;
        };
        return {
          act: (target, pick) => {
            const plans = usable(planActions(target, context));
            const siblings = siblingsOf(target);
            const runHere_ = (plan: PlannedAction, slot_: string, pick_: PickIntent | null, newTab = false): void => runHere(plan, slot_, pick_, newTab, siblings);
            if (pick.intent === 'menu') return openMenu(plans, target, slot, pick, widget.title, runHere_);
            if (pick.intent === 'exclude' || pick.intent === 'peek') {
              const plan = plans.find((candidate) => candidate.kind === pick.intent);
              if (plan !== undefined) runHere_(plan, slot, pick);
              return;
            }
            if (pick.newTab) {
              const nav = firstNavigation(plans);
              if (nav !== null) return runHere_(nav, slot, pick, true);
            }
            const plan = defaultPlan(target, context, plans);
            if (plan !== null) runHere_(plan, slot, pick);
            else openMenu(plans, target, slot, pick, widget.title, runHere_);
          },
          quick: (target): QuickActions => {
            const siblings = siblingsOf(target);
            return quickOf(hoverPlans(usable(planActions(target, context))), (plan) => runHere(plan, slot, null, false, siblings));
          },
          follow: () => undefined,
          zoom: (fromMs, toMs) => onZoom({ kind: 'absolute', fromMs, toMs }),
        };
      },
    [entities, rewrite, fields, constants, run, openMenu, openPeek],
  );

  const pillNodesAll = useMemo(
    () =>
      pills
        .filter((pill) => !pill.disabled)
        .flatMap((pill) => {
          const node = pillNode(pill, fields, constants);
          return node === null ? [] : [node];
        }),
    [pills, fields, constants],
  );
  // 화면 단축키(짝 문서 §2.6). 입력 칸에서는 받지 않는다. 앞선 처리기(메뉴·팝오버)가 막은 키는 넘긴다.
  useEffect(() => {
    const onKey = (event: KeyboardEvent): void => {
      if (event.defaultPrevented || menu !== null || help) return;
      if ((event.ctrlKey || event.metaKey) && !event.shiftKey && event.key.toLowerCase() === 'z') {
        if (isTyping(event.target) || undo.length === 0) return;
        event.preventDefault();
        doUndo();
        return;
      }
      if (event.ctrlKey || event.metaKey || event.altKey || isTyping(event.target)) return;
      if (event.key === 'Escape') {
        if (stack.length > 0) {
          event.preventDefault();
          closePeek();
          return;
        }
        const now = Date.now();
        if (now - lastEsc.current < DOUBLE_ESC_MS) {
          const at = pills.map((pill, index) => (pill.pinned ? -1 : index)).filter((index) => index >= 0).at(-1);
          if (at !== undefined) changePills(removePill(pills, at), '마지막 필터를 지웠다 — 되돌리려면 Ctrl+Z');
          lastEsc.current = 0;
        } else {
          lastEsc.current = now;
        }
        return;
      }
      if (/^[1-9]$/.test(event.key) && tabIds.length > 0) {
        const target = tabIds[Number(event.key) - 1];
        if (target !== undefined) {
          event.preventDefault();
          selectTab(target);
        }
        return;
      }
      if (event.key === 'f') {
        event.preventDefault();
        pillBar.current?.focus();
        return;
      }
      if (event.key === '/') {
        event.preventDefault();
        const range = resolveRange(state.range, Date.now());
        globalThis.location.hash = searchHref({ pass: [], filter: null, time: 'board' }, {}, { board, state, range, conditions }, pillNodesAll).href.slice(1);
        return;
      }
      if (event.key === '?') {
        event.preventDefault();
        setHelp(true);
      }
    };
    document.addEventListener('keydown', onKey);
    return () => document.removeEventListener('keydown', onKey);
  }, [menu, help, undo, doUndo, stack, closePeek, pills, changePills, tabIds, selectTab, state, board, conditions, pillNodesAll]);

  // 보고서가 프리셋 기간을 적기 전에는 질의하지 않는다(굴러가는 기본 기간으로 한 번 더 읽지 않게).
  const collapse = useCallback(() => setExpanded(null), []);
  const blocked = !board.enabled || missing.length > 0 || presetPending;
  const items = layoutOf(board, view);
  const refresh = Math.min(...items.map((item) => item.refresh_s).filter((s) => s > 0), Infinity);
  const description = board.description === null ? '' : operatorText(board.description);
  const about = firstLine(description);
  const deviceTypes = view !== null && view.group === 'device_type' ? view.device_types : board.device_types;
  const panelId = boardPanelId(board.id);
  const showParams = board.params.length > 0 && route.hideParamForm !== true;
  const top = stack.at(-1);
  const topEntity = top === undefined ? undefined : entities.get(top.entity);
  const parentFields = useMemo(() => new Set(fields.keys()), [fields]);

  return (
    <Page
      {...(showParams ? { toolbar: <ParamForm board={board} state={state} onApply={go} /> } : {})}
      status={
        invalid.length > 0 ? (
          <div className="cb-status" role="alert">
            인자 값이 맞지 않아 빼고 질의했다: {invalid.join(', ')}
          </div>
        ) : undefined
      }
    >
      <PageTools>
        {about.rest && <HelpTip label={`${board.title} 화면 설명`}>{description}</HelpTip>}
        <AsOf at={asOf.oldest} refreshSeconds={Number.isFinite(refresh) ? refresh : 0} />
        <BoardTools board={board} state={state} onChange={go} deviceTypes={deviceTypes} {...(preset === null ? {} : { preset })} />
        <button type="button" className="cb-iconbutton" onClick={() => setReloadToken((n) => n + 1)} title="모든 위젯을 지금 다시 읽는다">
          <Icon name="refresh-cw" size="sm" />
          <span>{Number.isFinite(refresh) ? `${refresh}초` : '수동'}</span>
        </button>
        {report && !presetPending && (
          // J40: 지금 보는 탭 보드·기간 그대로 server가 PDF·Excel을 만든다(RP-R3). 읽기 관리자는 보기만(RP-D8).
          <ReportActions
            templateId={board.id}
            range={state.range.kind === 'absolute' ? resolveRange(state.range, Date.now()) : null}
            preset={state.range.kind === 'absolute' ? matchingPreset(resolveRange(state.range, Date.now()), Date.now()) : null}
          />
        )}
        {report && (
          <button type="button" className="cb-iconbutton" onClick={() => globalThis.print()} title="인쇄(브라우저 인쇄 → PDF로 저장)">
            <Icon name="file-text" size="sm" />
            <span>인쇄</span>
          </button>
        )}
        {canRotate && (
          <RotateControl setting={rotate} onChange={setRotate} pausedUntil={pausedUntil} />
        )}
        <button type="button" className="cb-iconbutton" onClick={() => setHelp((open) => !open)} title="단축키 (?)" aria-label="단축키 도움말">
          ?
        </button>
      </PageTools>
      <div className={top === undefined ? 'cb-screen' : 'cb-screen cb-screen--peek'}>
        {route.header}
        {report && !presetPending && <ReportHead title={board.title} range={resolveRange(state.range, Date.now())} generatedAt={asOf.oldest} />}
        {view !== null && (
          // T1: 보안 관제(tabs)와 Dashboard(selector)가 같은 탭 줄 — 제목 아래 왼쪽.
          <ViewBar board={board} choice={choice} state={state} queue={queue} reloadToken={reloadToken} onSelect={selectView} panelId={panelId} />
        )}
        {about.line.length > 0 && (
          // G8: 이 화면이 답하는 질문을 ⓘ 안이 아니라 제목 아래 한 줄로 늘 보인다. 탭 줄 아래 — 탭을 바꾸면 그 탭 보드의 설명이다.
          <p className="cb-about" title={description}>
            {about.line}
          </p>
        )}
        <PillBar
          ref={pillBar}
          pills={pills}
          describe={describe}
          pinnable={viewKey !== null}
          canUndo={undo.length > 0}
          onInvert={(index) => changePills(invertPill(pills, index), '필터를 반전했다')}
          onToggle={(index, flag) =>
            changePills(
              togglePill(pills, index, flag),
              flag === 'pinned' ? (pills[index]?.pinned === true ? '고정을 풀었다(지금 보기에만)' : '모든 보기에 고정했다') : '필터를 껐다 켰다',
            )
          }
          onRemove={(index) => changePills(removePill(pills, index), '필터를 지웠다 — 되돌리려면 Ctrl+Z')}
          onClear={() => changePills(clearUnpinned(pills), '필터를 모두 지웠다(고정 알약은 남김)')}
          onUndo={doUndo}
        />
        {!board.enabled ? (
          <DisabledNotice board={board} />
        ) : missing.length > 0 ? (
          <div className="cb-notice" role="note">
            <Icon name="search" />
            <div>
              <strong>{missing.map((param) => param.label).join(', ')}</strong>를 넣으면 보인다.
              <div className="cb-notice__sub">다른 화면에서 값을 누르고 "상세 보기"를 고르거나, 옆 패널의 "전체 화면"으로 오면 값이 채워진다.</div>
            </div>
          </div>
        ) : null}
        <div
          id={panelId}
          {...(view !== null
            ? { role: 'tabpanel', 'aria-label': `${view.label} 탭` }
            : route.tabs !== undefined
              ? { role: 'tabpanel', 'aria-label': `${route.tabs.label} 탭` }
              : {})}
        >
          <DeviceProbeContext.Provider value={deviceProbe}>
          <BoardGrid
            board={board}
            items={items}
            view={view}
            state={state}
            conditions={conditions}
            pills={pills}
            fields={fields}
            constants={constants}
            describeField={(field) => labeler.title(field)}
            blocked={blocked}
            {...(report ? { expandTables: true } : {})}
            queue={queue}
            labeler={labeler}
            boardTitles={env.boardTitles}
            reloadToken={reloadToken}
            onDrill={onDrill}
            onFetched={asOf.report}
            makeInteractor={makeInteractor}
            expanded={expanded}
            onCollapse={collapse}
          />
          </DeviceProbeContext.Provider>
        </div>
      </div>
      {top !== undefined && topEntity !== undefined && (
        <EntityDrawer
          entry={top}
          entity={topEntity}
          depth={stack.length}
          parentRange={state.range}
          parentFields={parentFields}
          labeler={labeler}
          boardTitles={env.boardTitles}
          onBack={backPeek}
          onClose={closePeek}
          onStep={stepSibling}
          onFilter={(field, value, op) => addPills([{ kind: 'field', field, value }], op)}
          onDrill={onDrill}
          makeInteractor={makeDrawerInteractor}
        />
      )}
      {menu !== null && <ValueMenu label={menu.label} x={menu.x} y={menu.y} items={menu.items} returnFocus={menu.anchor} onClose={() => setMenu(null)} />}
      {help && <ShortcutHelp onClose={() => setHelp(false)} />}
      <div className="ds-sr-only" role="status" aria-live="polite">
        {announce}
      </div>
      {toast !== null && (
        <div className="cb-toast">
          <span>{toast}</span>
          {undo.length > 0 && (
            <button type="button" className="cb-linkbutton" onClick={doUndo}>
              되돌리기
            </button>
          )}
        </div>
      )}
      {logRow !== null && <RecordFlyout title="로그 상세" record={logRow} onClose={() => setLogRow(null)} />}
      {alertPeek !== null && <AlertPeek key={alertPeek.id} id={alertPeek.id} row={alertPeek.row} onClose={() => setAlertPeek(null)} />}
    </Page>
  );
}

/** 칸 끝 아이콘이 부를 것. */
function quickOf(
  found: { readonly filter?: PlannedAction; readonly exclude?: PlannedAction; readonly peek?: PlannedAction },
  runner: (plan: PlannedAction) => void,
): QuickActions {
  const { filter, exclude, peek } = found;
  return {
    ...(filter === undefined ? {} : { filter: () => runner(filter) }),
    ...(exclude === undefined ? {} : { exclude: () => runner(exclude) }),
    ...(peek === undefined ? {} : { peek: () => runner(peek) }),
  };
}

/** 단축키 도움말(`?`). 모든 동작은 메뉴에도 있다 — 단축키를 몰라도 된다. */
function ShortcutHelp({ onClose }: { readonly onClose: () => void }) {
  const close = useRef<HTMLButtonElement | null>(null);
  useEffect(() => {
    close.current?.focus();
    const onKey = (event: KeyboardEvent): void => {
      if (event.key === 'Escape') {
        event.preventDefault();
        event.stopImmediatePropagation();
        onClose();
      }
    };
    document.addEventListener('keydown', onKey, true);
    return () => document.removeEventListener('keydown', onKey, true);
  }, [onClose]);
  const rows: readonly (readonly [string, string])[] = [
    ['1 ~ 9', '탭·보기 고르기 (탭 줄에서는 ← →)'],
    ['Enter', '값: 개체(IP·공격명) = 옆 패널, 범주 = 이 값만 보기 · 시계열: 기간 좁히기 · 행: 펼치기'],
    ['Shift+F10 · 메뉴 키 · 오른쪽 누르기', '값 동작 메뉴'],
    ['-', '이 값 빼기'],
    ['i', '옆 패널(개체 값일 때)'],
    ['Ctrl+누르기 · 가운데 누르기', '이동을 새 탭에서'],
    ['Ctrl+Z', '되돌리기 (필터·기간 좁히기 마지막 10개)'],
    ['f', '필터 알약 줄로 (← → 사이, Delete 지우기, Space 끄기/켜기)'],
    ['/', '지금 필터·기간으로 검색 열기'],
    ['Esc', '메뉴 → 옆 패널 닫기 → (두 번) 마지막 알약 지우기'],
  ];
  return (
    <div className="cb-help" role="dialog" aria-modal="false" aria-label="단축키">
      <div className="cb-help__head">
        <strong>단축키</strong>
        <button ref={close} type="button" className="cb-iconbutton" onClick={onClose} aria-label="단축키 닫기">
          <Icon name="x" size="sm" />
        </button>
      </div>
      <dl>
        {rows.map(([keys, what]) => (
          <div key={keys} className="cb-help__row">
            <dt>
              <kbd>{keys}</kbd>
            </dt>
            <dd>{what}</dd>
          </div>
        ))}
      </dl>
    </div>
  );
}

/** 오래됨: 기준 시각이 새로고침 간격의 2배 넘게 지났으면 주의 색 + 아이콘(§8 "오래됨"). 누를 때만 읽는 화면은 오래됨을 따지지 않는다. */
/**
 * 탭 순환 단추(J23, SC2-D12 "작게"): 켜고 끄기 + 간격. 켠 동안 만지면 멈췄다는 것을 적는다 — 화면이 왜 안 넘어가는지 보인다.
 */
function RotateControl({ setting, onChange, pausedUntil }: { readonly setting: RotateSetting; readonly onChange: (next: RotateSetting) => void; readonly pausedUntil: number | null }) {
  return (
    <span className="cb-rotate">
      <button
        type="button"
        className="cb-iconbutton"
        aria-pressed={setting.on}
        onClick={() => onChange({ ...setting, on: !setting.on })}
        title={setting.on ? '탭 순환 끄기' : '관제 화면: 탭을 차례로 넘긴다(만지면 1분 멈춤)'}
      >
        <Icon name="refresh-cw" size="sm" />
        <span>순환</span>
      </button>
      {setting.on && (
        <>
          <select
            className="cb-rotate__seconds"
            aria-label="탭 순환 간격"
            value={setting.seconds}
            onChange={(event) => {
              const seconds = ROTATE_CHOICES.find((choice) => String(choice) === event.target.value);
              if (seconds !== undefined) onChange({ ...setting, seconds: seconds as RotateSeconds });
            }}
          >
            {ROTATE_CHOICES.map((choice) => (
              <option key={choice} value={choice}>
                {choice < 60 ? `${choice}초` : `${choice / 60}분`}
              </option>
            ))}
          </select>
          {pausedUntil !== null && (
            <span className="cb-rotate__paused" role="status">
              멈춤(조작 중)
            </span>
          )}
        </>
      )}
    </span>
  );
}

/**
 * 보고서 머리(J24): 화면 제목·기간·비교 기간·시간대·생성 시각. 인쇄에도 남는 유일한 머리다(셸은 인쇄에서 숨는다).
 * J40: 비교 기간은 달력 단위(RP-D4)라 길이가 다를 수 있다 — 날 수가 다르면 둘 다 적는다(reports.yaml §2). 시간대 = 시스템 시간대(RP-D3).
 * 생성 시각 = 위젯들이 가장 먼저 받은 시각(다시 읽으면 바뀐다) — 아직 없으면 "읽는 중".
 */
/** 비교 기간 글자. 날 수가 다르면 "(30일 — 이번 31일)"을 붙인다. */
function compareText(range: { readonly fromMs: number; readonly toMs: number }): string {
  const compare = comparisonRange(range);
  const days = dayCount(range);
  const before = dayCount(compare);
  return `${describeRange(compare)}${days === before ? '' : ` (${before}일 — 이번 ${days}일)`}`;
}

function ReportHead({ title, range, generatedAt }: { readonly title: string; readonly range: { readonly fromMs: number; readonly toMs: number }; readonly generatedAt: number | null }) {
  return (
    <header className="cb-report" aria-label="보고서 머리">
      <h2 className="cb-report__title">{title}</h2>
      <dl className="cb-report__meta">
        <div>
          <dt>기간</dt>
          <dd>{describeRange(range)}</dd>
        </div>
        <div>
          <dt>비교</dt>
          <dd>{compareText(range)}</dd>
        </div>
        <div>
          <dt>시간대</dt>
          <dd>{systemTimeZone()}</dd>
        </div>
        <div>
          <dt>생성</dt>
          <dd>{generatedAt === null ? '읽는 중' : formatDateTime(generatedAt)}</dd>
        </div>
      </dl>
    </header>
  );
}

function AsOf({ at, refreshSeconds }: { readonly at: number | null; readonly refreshSeconds: number }) {
  if (at === null) return null;
  const stale = refreshSeconds > 0 && Date.now() - at > refreshSeconds * 2000;
  return (
    <span className={stale ? 'cb-asof cb-asof--stale' : 'cb-asof'} title="화면의 위젯들이 받은 데이터 가운데 가장 오래된 것의 시각">
      {stale && <Icon name="triangle-alert" size="sm" />}
      데이터 기준 {formatDateTime(at)?.slice(11)}
    </span>
  );
}

function DisabledNotice({ board }: { readonly board: ContentBoard }) {
  const names = board.device_types.map((type) => type.display_name).join(', ');
  return (
    <div className="cb-notice cb-notice--disabled" role="note">
      <Icon name="hard-drive" />
      <div>
        <strong>이 유형의 장비를 등록하면 보입니다</strong> — {names.length > 0 ? `${names} 장비가 아직 없다.` : ''}
        <div className="cb-notice__sub">
          <a href={`#${PATHS.devices}`}>System › Devices</a>에서 장비를 등록하면 이 화면이 켜진다.
        </div>
      </div>
    </div>
  );
}

function rangeOptions(board: ContentBoard): readonly string[] {
  const maxMs = board.time.max_range === null ? null : relativeMs(board.time.max_range);
  const list = board.time.ranges.length > 0 ? board.time.ranges : DEFAULT_RANGES;
  return list.filter((text) => maxMs === null || (relativeMs(text) ?? 0) <= maxMs);
}

function BoardTools({
  board,
  state,
  onChange,
  deviceTypes,
  preset,
}: {
  readonly board: ContentBoard;
  readonly state: BoardUrlState;
  readonly onChange: (next: BoardUrlState) => void;
  /** 보고서의 기본 달력 프리셋(J24). 있으면 보고서 기간 고르개(어제·지난주·지난달·직접 지정, J38)를 쓴다. */
  readonly preset?: ReportPreset;
  /** 장비 고르개 목록의 유형(보기마다 — 유형 보기는 그 유형, 통합 보기는 화면 유형, README §4.16). */
  readonly deviceTypes: ContentBoard['device_types'];
}) {
  const [devices, setDevices] = useState<readonly Device[]>([]);
  const typeKey = deviceTypes.map((type) => type.code).join(',');
  useEffect(() => {
    if (!board.device_selector || deviceTypes.length === 0) {
      setDevices([]);
      return undefined;
    }
    const controller = new AbortController();
    void Promise.all(
      deviceTypes.map((type) =>
        listDevices({ deviceTypeCode: type.code, limit: DEVICE_PICK_LIMIT }, { signal: controller.signal }).then((response) => response.devices),
      ),
    )
      .then((lists) => {
        const seen = new Set<number>();
        setDevices(lists.flat().filter((device) => (seen.has(device.id) ? false : (seen.add(device.id), true))));
      })
      .catch(() => {
        // 장비 목록을 못 읽어도 화면은 "전체"로 돈다. 고르개만 비운다(오류는 장비 화면에서 본다).
        if (!controller.signal.aborted) setDevices([]);
      });
    return () => controller.abort();
    // typeKey가 deviceTypes의 내용이다(보기를 바꿀 때만 다시 읽는다).
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [board.device_selector, typeKey]);

  const ranges = rangeOptions(board);
  return (
    <span className="cb-tools">
      {preset !== undefined ? (
        // 보고서(J38): 어제·지난주·지난달·직접 지정을 늘 모두 보인다.
        <ReportRange range={state.range} fallback={preset} maxRange={board.time.max_range} onChange={(range) => onChange({ ...state, range })} />
      ) : state.range.kind === 'absolute' ? (
        <span className="cb-pill" title="드릴다운으로 들고 온 기간">
          <Icon name="clock" size="sm" />
          {formatDateTimeShort(state.range.fromMs)} ~ {formatDateTimeShort(state.range.toMs)}
          <button
            type="button"
            aria-label="기간 해제"
            onClick={() =>
              onChange({
                ...state,
                range: { kind: 'relative', text: board.time.default_range },
              })
            }
          >
            ×
          </button>
        </span>
      ) : (
        <SegmentedControl
          ariaLabel="기간"
          value={state.range.text}
          options={ranges.map((text) => ({ value: text, label: text }))}
          onChange={(text) => onChange({ ...state, range: { kind: 'relative', text } })}
        />
      )}
      {board.device_selector && (
        <label className="cb-select">
          <span className="ds-sr-only">장비</span>
          <select
            value={state.device === null ? '' : String(state.device)}
            onChange={(event) => onChange({ ...state, device: event.target.value === '' ? null : Number(event.target.value) })}
          >
            <option value="">장비 전체</option>
            {state.device !== null && !devices.some((device) => device.id === state.device) && (
              <option value={String(state.device)}>장비 #{state.device}</option>
            )}
            {devices.map((device) => (
              <option key={device.id} value={String(device.id)}>
                {device.name}
              </option>
            ))}
          </select>
        </label>
      )}
    </span>
  );
}

function ParamForm({ board, state, onApply }: { readonly board: ContentBoard; readonly state: BoardUrlState; readonly onApply: (next: BoardUrlState) => void }) {
  const [draft, setDraft] = useState<Record<string, string>>({ ...state.params });
  const stateKey = JSON.stringify(state.params);
  useEffect(() => {
    setDraft(JSON.parse(stateKey) as Record<string, string>);
  }, [stateKey]);
  const submit = (event: FormEvent): void => {
    event.preventDefault();
    const params: Record<string, string> = {};
    for (const [name, value] of Object.entries(draft)) if (value.trim().length > 0) params[name] = value.trim();
    onApply({ ...state, params });
  };
  return (
    <form className="cb-params" onSubmit={submit}>
      {board.params.map((param) => (
        <label key={param.name} className="cb-param">
          <span>
            {param.label}
            {param.required ? ' *' : ''}
          </span>
          <input
            value={draft[param.name] ?? ''}
            maxLength={1024}
            placeholder={param.fields.join(' 또는 ')}
            onChange={(event) => setDraft((current) => ({ ...current, [param.name]: event.target.value }))}
          />
        </label>
      ))}
      <button type="submit" className="ds-button ds-button--primary">
        보기
      </button>
    </form>
  );
}
