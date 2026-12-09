/**
 * 콘텐츠 화면 하나(J14) — `#/board/<id>?range=…&device=…&p.<인자>=…`.
 *
 * 화면 정의는 `GET /api/v1/content/boards/{id}`(server가 펼친 것)에서 온다. 이 파일은 그 정의를 **그리기만** 한다 — 장비 유형별 분기가
 * 없다(ADR-0009). 화면 공통 조건(기간·장비 한 대·인자)은 주소에 남고 모든 위젯이 같이 쓴다(SC-R10).
 *
 * - 기간: 화면 `time.ranges`(없으면 기본 목록) 중 고르기. 드릴다운으로 온 절대 기간은 알약으로 보이고 해제할 수 있다.
 * - 장비 고르개(`device_selector`): 화면 `device_types`마다 장비 대장(`GET /api/v1/devices?device_type_code=`)을 읽어 "전체 / 한 대".
 * - 인자(`params`): 입력 칸. 필수 인자가 없으면 위젯 대신 인자를 묻는다(질의하지 않는다).
 * - 꺼진 화면(`enabled: false`, SC-D4): 위젯 대신 "이 유형의 장비를 등록하면 보입니다 — System › Devices".
 * - 질의 줄(QueryQueue)은 화면마다 하나 — 동시 8개(SC-N4). 화면을 떠나면 비운다.
 */
import { useEffect, useMemo, useState, useSyncExternalStore, type FormEvent } from 'react';
import {
  getContentBoard,
  getDictionary,
  listDevices,
  listDictionaries,
  type ContentBoard,
  type Device,
  type Dictionary,
} from '@web/api-client';
import { Icon, Page, ProblemView, RecordFlyout, SegmentedControl, Skeleton } from '@web/design-system';
import { PATHS, PageTools } from '@web/shell';
import { formatDateTimeShort } from '@web/api-client';
import type { DrillAction } from './drilldown.ts';
import {
  DEFAULT_RANGES,
  boardHref,
  dynamicConditions,
  missingRequiredParams,
  readBoardUrl,
  relativeMs,
  type BoardUrlState,
  type ResultRow,
} from './model.ts';
import { QueryQueue } from './queue.ts';
import { PLAIN_LABELER, makeLabeler } from './shape.ts';
import { WidgetView } from './WidgetView.tsx';
import './board.css';

/** 해시의 `?` 뒤. 해시가 바뀔 때마다 다시 읽는다. */
function useHashSearch(): string {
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

/** 코드값 사전 — 앱에서 한 번 읽어 나눠 쓴다(값 → 표시 이름). 실패하면 값 그대로 그린다(사전은 보조 정보다). */
let dictionaryCache: Promise<ReadonlyMap<string, Dictionary>> | null = null;
function loadDictionaries(): Promise<ReadonlyMap<string, Dictionary>> {
  dictionaryCache ??= listDictionaries()
    .then(async (list) => {
      const loaded = await Promise.all(list.dictionaries.map((summary) => getDictionary(summary.name).catch(() => null)));
      return new Map(loaded.filter((entry): entry is Dictionary => entry !== null).map((entry) => [entry.name, entry]));
    })
    .catch(() => {
      dictionaryCache = null;
      return new Map<string, Dictionary>();
    });
  return dictionaryCache;
}

export interface BoardPageProps {
  readonly boardId: string;
  /** 화면 id → 제목(드릴다운 대상 이름). 화면 목록에서 온다. */
  readonly boardTitles: ReadonlyMap<string, string>;
}

export function BoardPage({ boardId, boardTitles }: BoardPageProps) {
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
        <ProblemView error={request.error} />
      </Page>
    );
  }
  if (request.data === null || request.data.id !== boardId) {
    return (
      <Page>
        <Skeleton label="화면 정의 불러오는 중" lines={4} />
      </Page>
    );
  }
  return <BoardBody key={boardId} board={request.data} boardTitles={boardTitles} />;
}

function BoardBody({ board, boardTitles }: { readonly board: ContentBoard; readonly boardTitles: ReadonlyMap<string, string> }) {
  const search = useHashSearch();
  const state = useMemo(() => readBoardUrl(new URLSearchParams(search), board), [search, board]);
  const { conditions, invalid } = useMemo(() => dynamicConditions(board, state), [board, state]);
  const missing = missingRequiredParams(board, conditions);
  const queue = useMemo(() => new QueryQueue(), []);
  const [reloadToken, setReloadToken] = useState(0);
  const [logRow, setLogRow] = useState<ResultRow | null>(null);
  const [labeler, setLabeler] = useState(PLAIN_LABELER);

  useEffect(() => () => queue.clear(), [queue]);
  useEffect(() => {
    let alive = true;
    void loadDictionaries().then((dictionaries) => {
      if (alive) setLabeler(makeLabeler(dictionaries));
    });
    return () => {
      alive = false;
    };
  }, []);

  const go = (next: BoardUrlState): void => {
    globalThis.location.hash = boardHref(board.id, next).slice(1);
  };
  const onDrill = (action: DrillAction): void => {
    if (action.kind === 'log') setLogRow(action.row);
    else globalThis.location.hash = action.href.slice(1);
  };

  const blocked = !board.enabled || missing.length > 0;
  const refresh = Math.min(...board.layout.items.map((item) => item.refresh_s).filter((s) => s > 0), Infinity);

  return (
    <Page
      {...(board.params.length > 0 ? { toolbar: <ParamForm board={board} state={state} onApply={go} /> } : {})}
      status={
        invalid.length > 0 ? (
          <div className="cb-status" role="alert">
            인자 값이 맞지 않아 빼고 질의했다: {invalid.join(', ')}
          </div>
        ) : undefined
      }
    >
      <PageTools>
        <BoardTools board={board} state={state} onChange={go} />
        <button type="button" className="cb-iconbutton" onClick={() => setReloadToken((n) => n + 1)} title="모든 위젯을 지금 다시 읽는다">
          <Icon name="refresh-cw" size="sm" />
          <span>{Number.isFinite(refresh) ? `${refresh}초` : '수동'}</span>
        </button>
      </PageTools>
      {!board.enabled ? (
        <DisabledNotice board={board} />
      ) : missing.length > 0 ? (
        <div className="cb-notice" role="note">
          <Icon name="search" />
          <div>
            <strong>{missing.map((param) => param.label).join(', ')}</strong>를 넣으면 보인다.
            <div className="cb-notice__sub">다른 화면의 행을 눌러 들어오면 값이 채워진다(예: Monitor › Firewall 상위 차단 출발지).</div>
          </div>
        </div>
      ) : null}
      {board.description !== null && <p className="cb-description">{board.description}</p>}
      <div className={blocked ? 'cb-grid cb-grid--blocked' : 'cb-grid'} aria-hidden={blocked ? true : undefined}>
        {board.layout.items.map((item, at) => {
          const widget = board.widgets[item.widget];
          if (widget === undefined) return null;
          return (
            <WidgetView
              key={`${item.widget}:${at}`}
              widget={widget}
              item={item}
              board={board}
              state={state}
              conditions={conditions}
              blocked={blocked}
              queue={queue}
              labeler={labeler}
              boardTitles={boardTitles}
              reloadToken={reloadToken}
              onDrill={onDrill}
            />
          );
        })}
      </div>
      {logRow !== null && <RecordFlyout title="로그 상세" record={logRow} onClose={() => setLogRow(null)} />}
    </Page>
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

function BoardTools({ board, state, onChange }: { readonly board: ContentBoard; readonly state: BoardUrlState; readonly onChange: (next: BoardUrlState) => void }) {
  const [devices, setDevices] = useState<readonly Device[]>([]);
  useEffect(() => {
    if (!board.device_selector || board.device_types.length === 0) return undefined;
    const controller = new AbortController();
    void Promise.all(
      board.device_types.map((type) =>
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
  }, [board.device_selector, board.device_types]);

  const ranges = rangeOptions(board);
  return (
    <span className="cb-tools">
      {state.range.kind === 'absolute' ? (
        <span className="cb-pill" title="드릴다운으로 들고 온 기간">
          <Icon name="clock" size="sm" />
          {formatDateTimeShort(state.range.fromMs)} ~ {formatDateTimeShort(state.range.toMs)}
          <button type="button" aria-label="기간 해제" onClick={() => onChange({ ...state, range: { kind: 'relative', text: board.time.default_range } })}>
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
