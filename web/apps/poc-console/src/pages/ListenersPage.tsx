/**
 * System › 리스너 (`/system/ingestion/listeners`, J10 → J11. 옛 `/ingest`) — 수신 리스너 관리.
 *
 * 리스너 = **어디로** 받나(프로토콜·바인드·포트). 장비 유형·로그 형식은 갖지 않는다(S5, ingest-config.md §4.1 — 장비가 로그 유형을 고른다).
 * S5부터 리스너는 **저장된다**(server PostgreSQL → 설정 스냅샷 → ingest): 추가·수정은 `pending`으로 시작해 ingest가 그 리비전을
 * 적용하면 `listening`(또는 `error`와 이유)이 된다. 중지는 `enabled: false` 수정, 삭제는 저장된 설정에서 뺀다.
 *
 * 행마다 **테스트 로그 보내기**(IC-R16): 그 리스너로만, 최대 1,000건, 100 EPS 이하, udp·tcp만. 큰 부하는 System › 로그 생성기로 건다.
 * 수신 지표(EPS·장비 유형·모듈·파싱 실패)는 System › 수신 상태에 있다.
 *
 * 페이지 틀: 도구 줄(스트림·목록 수집 상태 · 새로 고침) → 목록 카드(머리줄에 "리스너 추가") → 거르개 → 표.
 *
 * 목록 화면 공통 패턴(사용자 결정 2026-12-16, docs/ui/list-screen.md):
 *   - **만들기**는 목록 카드 머리줄에 둔다(만들 대상 바로 위). 페이지 머리말에 두지 않는다.
 *   - **상태는 맨 앞 열**이다. 동작 칸에 섞여 있으면 누를 수 있는 것처럼 보인다.
 *   - **행 동작**은 `⋯` 하나다. **수정은 행을 두 번 누르면** 열리고, 눈에 보이는 길로 `⋯`에도 둔다.
 *   - 표는 **정렬·열 옮기기·열 보임/숨김**을 기본으로 갖는다(`useTableColumns`).
 *   - **도구 줄**(`ListToolbar`)은 카드 머리줄 안에 하나만 둔다. 오른쪽 묶음 `[🔍] [⟳] [+ 추가]`는
 *     **무슨 일이 있어도 자리가 안 바뀐다** — 고르는 중에도 그대로다. 검색은 늘 아이콘으로 있고 누르면 펴진다.
 *   - **고르기**(체크박스)는 설정 목록이라 둔다. 고르면 도구 줄 **왼쪽에** 일괄 동작이 나오고(`BatchBar`),
 *     그동안 행 동작은 흐려진다(Carbon 지침). **하나만 고르면 수정이 함께 나온다.**
 *   - 쪽 넘김을 쓰고 **무한 스크롤은 쓰지 않는다**.
 *
 * 옆 패널(J36, 사용자 피드백 2026-12-23 "알람처럼 우측 상세에서 추가/수정"): 행을 누르면 오른쪽 패널에 상세가 열리고,
 * 수정·저장·취소·테스트 로그·중지·삭제를 그 안에서 한다. "리스너 추가"도 같은 패널이다(옛 가운데 모달은 없앴다).
 * 1600px 이상이면 목록을 민다(ListPanel.tsx). 읽기 관리자(`change` 없음)는 바꾸는 단추를 보지 않는다.
 */
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  COLLECT_STATUS_LABELS,
  STREAM_STATE_DETAILS,
  STREAM_STATE_LABELS,
  STREAM_STATE_TONES,
  createListener,
  deleteListener,
  listDeviceTypes,
  sendListenerTestLogs,
  updateListener,
  type DeviceType,
  type TestLogsAccepted,
  type TestLogsRequest,
  formatBytes,
  formatBytesPerSec,
  formatNumber,
  formatTimestamp,
  instancesOf,
  isCollecting,
  listListeners,
  type Listener,
  type ListenerProtocol,
  type ListenerSpec,
  ApiError,
} from '@web/api-client';
import {
  BatchBar,
  type BatchAction,
  Button,
  Card,
  DataTable,
  EmptyState,
  Field,
  Flyout,
  Icon,
  ListToolbar,
  matchesFilter,
  useTableColumns,
  RowActions,
  type RowMenuItem,
  Page,
  ProblemView,
  StatusBadge,
  type StatusTone,
  ToolbarSlot,
  type TableColumn,
  type TableRow,
} from '@web/design-system';
import { PATHS, PageTools } from '@web/shell';
import { useRequest } from '../hooks/useRequest.ts';
import { usePipelineStream } from '../hooks/usePipelineStream.ts';
import { TEST_LOGS_DEFAULTS, TEST_LOGS_MAX_COUNT, TEST_LOGS_MAX_EPS, testLogsBlocked, testLogsProblem } from '../ingestion/test-logs.ts';
import { DetailList, FieldError, ListPanelHost, PanelCrumbs, confirmDiscard, useCanChange } from './ListPanel.tsx';
import './listeners.css';

/**
 * 열 차례. **상태가 맨 앞이다**(사용자 결정 2026-12-17) — 목록을 훑을 때 가장 먼저 보는 값이고,
 * 동작 칸에 섞여 있으면 "누를 수 있는 것"처럼 보인다. 사용자가 순서·보임을 바꾸면 그 설정이 남는다.
 */
const LISTENER_COLUMNS: readonly TableColumn[] = [
  {
    key: 'status',
    label: '상태',
    // 값(글)으로 정렬하고, 보이기는 색이 있는 배지로 한다.
    render: (_value, row) => {
      const status = row.values.status_code as keyof typeof LISTENER_TONES;
      return <StatusBadge tone={LISTENER_TONES[status]} label={LISTENER_STATUS_LABELS[status]} title={(row.values.error as string | null) ?? undefined} />;
    },
  },
  { key: 'id', label: 'ID' },
  // 행을 한 번 누르면(또는 Enter) 옆 패널에 상세가 열린다 — DataTable `onRowSelect`(J38).
  { key: 'name', label: '이름' },
  { key: 'protocol', label: '프로토콜' },
  { key: 'port', label: '포트', numeric: true },
  { key: 'bind', label: '바인드', defaultHidden: true },
  { key: 'instance', label: 'ingest', defaultHidden: true },
  { key: 'eps', label: 'EPS', numeric: true, sortBy: 'eps_n' },
  { key: 'received', label: '수신 건수', numeric: true, sortBy: 'received_n', defaultHidden: true },
  { key: 'since', label: '시작', defaultHidden: true },
  { key: 'error', label: '오류' },
];

/** 한 쪽에 보일 행 수. 리스너는 상한이 32라 넘을 일이 드물지만, 목록 화면은 모두 같은 틀을 쓴다. */
const LIST_PAGE_SIZE = 25;

/** 리스너 추가 기본값. 목·실제 모두 syslog TCP가 흔하다. */
const NEW_LISTENER_DEFAULTS = { protocol: 'tcp' as ListenerProtocol, port: 1514, name: '' };

const PROTOCOLS: readonly ListenerProtocol[] = ['udp', 'tcp', 'tls', 'http'];

/** 상태 배지 글. `pending`은 "저장했고 ingest가 아직 적용하지 않았다"(S5) — 오류가 아니다. */
const LISTENER_STATUS_LABELS: Record<Listener['status'], string> = {
  pending: '적용 대기',
  listening: '수신 중',
  starting: '여는 중',
  stopped: '중지됨',
  error: '오류',
};

/** 연 시각: 리스너 값, 없으면 ingest별 값 중 가장 이른 것. 아무도 열지 않았으면 `null`. */
function firstSince(listener: Listener): string | null {
  const times = [listener.since, ...(listener.instances ?? []).map((entry) => entry.since)].filter((value): value is string => value != null);
  if (times.length === 0) return null;
  return formatTimestamp(times.reduce((a, b) => (Date.parse(a) <= Date.parse(b) ? a : b)));
}

/** 리스너의 지금 설정을 `ListenerSpec`으로(수정·중지·시작은 본문 전체로 바꿔 쓴다 — 빠진 칸은 기본값이 된다). */
function specOf(listener: Listener): ListenerSpec {
  return {
    protocol: listener.protocol,
    port: listener.port,
    ...(listener.name == null ? {} : { name: listener.name }),
    ...(listener.bind == null ? {} : { bind: listener.bind }),
    ...(listener.tls_profile == null ? {} : { tls_profile: listener.tls_profile }),
    ...(listener.recv_buffer_bytes == null ? {} : { recv_buffer_bytes: listener.recv_buffer_bytes }),
    ...(listener.target_instance == null ? {} : { target_instance: listener.target_instance }),
    enabled: listener.enabled ?? true,
  };
}

const LISTENER_TONES: Record<Listener['status'], StatusTone> = {
  pending: 'warning',
  listening: 'good',
  starting: 'warning',
  stopped: 'neutral',
  error: 'critical',
};

export function ListenersPage() {
  const { snapshot, state: streamState } = usePipelineStream();

  const listeners = useRequest(
    useCallback((signal: AbortSignal) => listListeners({ signal }), []),
  );
  // 행의 중지·시작(= `enabled`만 바꾼 수정). 추가·수정 플라이아웃은 스스로 저장한다.
  const save = useRequest(
    useCallback((signal: AbortSignal, target: { readonly id: string; readonly spec: ListenerSpec }) => updateListener(target.id, target.spec, { signal }), []),
  );
  const removeListener = useRequest(useCallback((signal: AbortSignal, id: string) => deleteListener(id, { signal }), []));
  const deviceTypes = useRequest(useCallback((signal: AbortSignal) => listDeviceTypes({}, { signal }), []));

  useEffect(() => {
    void listeners.run();
    void deviceTypes.run();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // 저장한 리스너는 `pending`으로 시작한다. ingest가 적용할 때까지(목표 5초, IC-N8) 2초마다 다시 읽는다.
  const hasPending = (listeners.data?.listeners ?? []).some((listener) => listener.status === 'pending');
  const { run: reload } = listeners;
  useEffect(() => {
    if (!hasPending) return undefined;
    const timer = setInterval(() => void reload(), 2_000);
    return () => clearInterval(timer);
  }, [hasPending, reload]);

  const canChange = useCanChange();
  const [panel, setPanelState] = useState<PanelState | null>(null);
  // 폼의 "저장하지 않은 변경". 패널을 바꾸거나 닫기 전에 묻는다.
  const dirty = useRef(false);
  const setPanel = useCallback((next: PanelState | null): void => {
    if (!confirmDiscard(dirty.current)) return;
    dirty.current = false;
    setPanelState(next);
  }, []);
  const listenerList = listeners.data?.listeners ?? [];
  const panelId = panel === null || panel.kind === 'new' ? null : panel.id;
  const panelListener = panelId === null ? null : (listenerList.find((listener) => listener.id === panelId) ?? null);
  // 다시 읽은 목록에 없으면(지웠다) 패널을 닫는다.
  useEffect(() => {
    if (panelId !== null && listeners.data !== null && panelListener === null && !listeners.pending) {
      dirty.current = false;
      setPanelState(null);
    }
  }, [panelId, panelListener, listeners.data, listeners.pending]);
  const toggle = async (listener: Listener): Promise<void> => {
    await save.run({ id: listener.id, spec: { ...specOf(listener), enabled: listener.enabled === false } });
    void listeners.run();
  };
  const remove = async (id: string): Promise<void> => {
    await removeListener.run(id);
    void listeners.run();
  };

  const ingestInstances = instancesOf(snapshot, 'ingest');
  const collectStatus = listeners.data?.status;

  return (
    <ListPanelHost open={panel !== null}>
    <Page
      toolbar={
        <>
          <ToolbarSlot>
            <StatusBadge
              tone={STREAM_STATE_TONES[streamState]}
              label={STREAM_STATE_LABELS[streamState]}
              title={STREAM_STATE_DETAILS[streamState]}
            />
            <StatusBadge
              tone={collectStatus === undefined ? 'neutral' : isCollecting(collectStatus) ? 'good' : 'critical'}
              label={collectStatus === undefined ? '목록 확인 중' : `목록 ${COLLECT_STATUS_LABELS[collectStatus]}`}
              title={collectStatus !== undefined && !isCollecting(collectStatus) ? '목록이 비어 있거나 오래된 값이다' : '서버가 준 리스너 목록이 최신이다'}
            />
            <span className="ds-text-muted">{formatTimestamp(listeners.data?.collected_at)} 기준</span>
          </ToolbarSlot>
        </>
      }
      status={
        listeners.error !== null || removeListener.error !== null || save.error !== null ? (
          <>
            {listeners.error !== null && <ProblemView error={listeners.error} />}
            {save.error !== null && <ProblemView error={save.error} />}
            {removeListener.error !== null && <ProblemView error={removeListener.error} />}
          </>
        ) : undefined
      }
    >
      <PageTools>
        <a className="ds-button ds-button--empty" href={`#${PATHS.ingestionStatus}`}>
          <Icon name="gauge" size="sm" />
          수신 상태에서 보기
        </a>
      </PageTools>
      <div className="ds-g12">
        <ListenerPanel
          listeners={listenerList}
          canChange={canChange}
          selectedId={panelId}
          onOpen={(listener) => {
            if (panel?.kind === 'view' && panel.id === listener.id) return;
            setPanel({ kind: 'view', id: listener.id });
          }}
          onRemove={remove}
          onToggle={toggle}
          onAdd={() => setPanel({ kind: 'new' })}
          onEdit={(listener) => setPanel({ kind: 'edit', id: listener.id })}
          onTest={(listener) => setPanel({ kind: 'test', id: listener.id })}
          onReload={() => void listeners.run()}
          onBatch={async (targets, action) => {
            if (targets.length === 0) return;
            // 되돌릴 수 없는 일은 한 번 더 묻는다. 몇 개인지 반드시 적는다(일괄 삭제 사고 방지).
            if (action === 'delete' && !window.confirm(`리스너 ${targets.length}개를 삭제한다. 저장된 설정에서 빠지고 되돌릴 수 없다.\n\n${targets.map((listener) => listener.id).join(', ')}`)) {
              return;
            }
            for (const listener of targets) {
              if (action === 'delete') await removeListener.run(listener.id);
              else await save.run({ id: listener.id, spec: { ...specOf(listener), enabled: action === 'start' } });
            }
            void listeners.run();
          }}
          pending={save.pending || removeListener.pending}
        />
      </div>
    </Page>
      {panel !== null && (panel.kind === 'new' || panelListener !== null) && (
        <ListenerSidePanel
          key={panel.kind === 'new' ? 'new' : `${panel.kind}-${panel.id}`}
          panel={panel}
          listener={panelListener}
          instances={ingestInstances}
          deviceTypes={deviceTypes.data?.device_types ?? []}
          canChange={canChange}
          pending={save.pending || removeListener.pending}
          onDirty={(value) => {
            dirty.current = value;
          }}
          onPanel={setPanel}
          onClose={() => setPanel(null)}
          onSaved={(id) => {
            dirty.current = false;
            // 추가면 응답 id를 모를 수 있다(목록에서 다시 찾는다) — 있으면 그 리스너의 상세로 간다.
            setPanelState(id === null ? null : { kind: 'view', id });
            void listeners.run();
          }}
          onToggle={toggle}
          onRemove={async (id) => {
            await remove(id);
            dirty.current = false;
            setPanelState(null);
          }}
          onSent={() => void listeners.run()}
        />
      )}
    </ListPanelHost>
  );
}

function ListenerPanel({
  listeners,
  canChange,
  selectedId,
  onOpen,
  onRemove,
  onToggle,
  onAdd,
  onEdit,
  onTest,
  onBatch,
  onReload,
  pending,
}: {
  readonly listeners: readonly Listener[];
  /** `false`(읽기 관리자)면 추가·수정·중지·삭제·테스트 로그와 고르기를 숨긴다. */
  readonly canChange: boolean;
  /** 옆 패널에 열린 리스너. 그 행에 띠를 그린다. */
  readonly selectedId: string | null;
  /** 행을 한 번 누르면 옆 패널에 상세를 연다. */
  readonly onOpen: (listener: Listener) => void;
  readonly onRemove: (id: string) => Promise<void>;
  /** 중지(`enabled: false`)·시작(`enabled: true`). 저장된 설정을 바꾼다. */
  readonly onToggle: (listener: Listener) => Promise<void>;
  readonly onAdd: () => void;
  readonly onEdit: (listener: Listener) => void;
  /** 테스트 로그 모달을 연다. 대상은 그 행의 리스너 하나다. */
  readonly onTest: (listener: Listener) => void;
  /** 고른 리스너 여럿에 같은 일을 한다. 삭제는 부르는 쪽이 한 번 더 묻는다. */
  readonly onBatch: (targets: readonly Listener[], action: 'stop' | 'start' | 'delete') => Promise<void>;
  /** 목록을 다시 읽는다. 도구 줄의 고정 자리에 둔다(여기저기 흩어지지 않게). */
  readonly onReload: () => void;
  readonly pending: boolean;
}) {
  // S5: 리스너는 server에 저장된 하나다. 여러 ingest가 열면 `instances[]`에 ingest별 상태가 있다.
  const byKey = new Map(listeners.map((listener) => [listener.id, listener]));
  const rows: readonly TableRow[] = listeners.map((listener) => ({
    key: listener.id,
    values: {
      status: LISTENER_STATUS_LABELS[listener.status],
      // 배지 색을 고르는 원래 값. 열로 보이지 않고 render만 쓴다.
      status_code: listener.status,
      id: listener.id,
      name: listener.name ?? null,
      protocol: listener.protocol,
      port: listener.port,
      bind: listener.bind ?? null,
      instance: listener.instances === undefined ? null : listener.instances.map((entry) => `${entry.instance ?? entry.process}:${entry.status}`).join(', '),
      eps: formatNumber(listener.counters?.eps),
      eps_n: listener.counters?.eps ?? null,
      received: formatNumber(listener.counters?.received_events_total),
      received_n: listener.counters?.received_events_total ?? null,
      // server는 연 시각을 ingest별(`instances[].since`)로만 줄 수 있다. 맨 위 값이 없으면 가장 이른 ingest의 값을 보인다.
      since: firstSince(listener),
      error: listener.error ?? null,
    },
  }));

  // 거르기: 이름·ID·프로토콜·포트·바인드를 본다. 행이 10개 이하면 ListFilter가 스스로 숨는다.
  const [filter, setFilter] = useState('');
  // 저장 열쇠 v2: 기본 열을 일곱으로 줄였다(2026-12-29). 옛 저장값(열 전부 보임)이 새 기본을 덮지 않게 열쇠를 바꾼다.
  const cols = useTableColumns('listeners.v2', LISTENER_COLUMNS);
  // 고른 행. 거르기를 바꾸면 안 보이는 것이 고른 채 남지 않게 비운다(일괄 삭제 사고 방지).
  const [picked, setPicked] = useState<ReadonlySet<string>>(new Set());
  const shownRows = useMemo(
    () => rows.filter((row) => matchesFilter([row.values.id as string, row.values.name as string | null, row.values.protocol as string, row.values.port as number, row.values.bind as string | null], filter)),
    [rows, filter],
  );


  const pickedList = listeners.filter((listener) => picked.has(listener.id));
  const anyRunning = pickedList.some((listener) => listener.enabled !== false);
  const only = pickedList.length === 1 ? pickedList[0] : undefined;
  // 중지·시작은 **단추 하나**다(2026-12-17). 고른 것 중 하나라도 돌고 있으면 "중지",
  // 모두 멈춰 있으면 "시작"이다. 섞여 있을 때 중지는 **돌고 있는 것만** 멈춘다 — 멈춘 것을 건드리지 않는다.
  const toggleLabel = anyRunning ? '중지' : '시작';
  const batch: readonly BatchAction[] = [
    // 하나만 골랐을 때만 수정이 나온다 — 여럿에 같은 설정을 덮어쓰는 것은 뜻이 없다.
    ...(only === undefined ? [] : [{ key: 'edit', label: '수정', onSelect: () => onEdit(only) }]),
    {
      key: 'toggle',
      label: toggleLabel,
      disabled: pending,
      onSelect: () => void onBatch(pickedList.filter((l) => (anyRunning ? l.enabled !== false : l.enabled === false)), anyRunning ? 'stop' : 'start'),
    },
    { key: 'delete', label: '삭제', danger: true, disabled: pending, onSelect: () => void onBatch(pickedList, 'delete') },
  ];

  return (
    <Card
      span={12}
      title="수신 리스너"
      // 개수는 **한 곳에서만** 적는다(2026-12-17: 앞뒤로 두 번 나와 헷갈린다).
      //  고르는 중 → 일괄 동작이 적는다(여기선 숨긴다) / 거르는 중 → "3개 중 1개" / 평소 → "3개"
      meta={picked.size > 0 ? undefined : filter === '' ? `${formatNumber(rows.length)}개` : `${formatNumber(rows.length)}개 중 ${formatNumber(shownRows.length)}개`}
      actions={
        <ListToolbar
          search={{
            value: filter,
            onChange: (next) => {
              setFilter(next);
              setPicked(new Set());
            },
            fields: '이름 · ID · 프로토콜 · 포트 · 바인드',
            total: rows.length,
            shown: shownRows.length,
          }}
          batch={
            canChange && (
            <BatchBar
              count={picked.size}
              total={shownRows.length}
              filtered={filter !== ''}
              actions={batch}
              onCancel={() => setPicked(new Set())}
            />
            )
          }
          actions={
            <>
              {cols.settings}
              {/* 검색·열 설정 아이콘과 같은 모양이라 한 묶음으로 읽힌다. */}
              <button type="button" className="ds-iconbutton" aria-label="목록 다시 읽기" title="목록 다시 읽기" onClick={onReload}>
                <Icon name="refresh-cw" size="sm" />
              </button>
            </>
          }
          primary={
            canChange ? (
              <Button icon="plus" onClick={onAdd}>
                리스너 추가
              </Button>
            ) : undefined
          }
        />
      }
      hint="리스너는 포트·프로토콜만 갖는다 — 누가 보내는지(장비)와 어떻게 읽는지(로그 유형)는 System › 장비에서 정한다. 저장하면 ingest가 몇 초 안에 반영한다(적용 대기 → 수신 중). TLS 인증서는 설정에 두고 API로 보내지 않는다. tls_profile은 이름만 받는다."
    >
      <DataTable
        label="수신 리스너"
        columns={cols.columns}
        selectedKey={selectedId}
        onRowSelect={(row) => {
          const listener = byKey.get(row.key);
          if (listener !== undefined) onOpen(listener);
        }}
        sort={cols.sort}
        onSortChange={cols.onSortChange}
        onReorder={cols.onReorder}
        control={cols.control}
        onRowActivate={(row) => {
          // 두 번 누르면 바로 수정(list-screen.md §5.4). 읽기 관리자는 한 번 누르기의 상세만.
          const listener = byKey.get(row.key);
          if (listener !== undefined && canChange) onEdit(listener);
        }}
        rows={shownRows}
        selection={canChange ? { selected: picked, onChange: setPicked } : undefined}
        pageSize={LIST_PAGE_SIZE}
        detailTitle={(row) => `리스너 ${row.key}`}
        rowActions={(row) => {
          const listener = byKey.get(row.key);
          if (listener === undefined || !canChange) return null;
          const label = `${listener.protocol}/${listener.port}`;
          const blocked = testLogsBlocked(listener);
          const stopped = listener.enabled === false;
          // 상태는 맨 앞 열로 갔고, 수정은 행을 **두 번 누르면** 열린다(2026-12-17).
          // 두 번 누르기는 눈에 안 보이므로 `⋯`에도 남겨 둔다 — 보이는 길이 하나는 있어야 한다.
          const menu: readonly RowMenuItem[] = [
            { key: 'edit', label: '수정', title: '행을 두 번 눌러도 열린다', onSelect: () => onEdit(listener) },
            {
              key: 'test',
              label: '테스트 로그 보내기',
              disabled: blocked !== null,
              title: blocked ?? `이 리스너로만 보낸다(최대 ${TEST_LOGS_MAX_COUNT.toLocaleString('ko-KR')}건, ${TEST_LOGS_MAX_EPS} EPS 이하)`,
              onSelect: () => onTest(listener),
            },
            {
              key: 'toggle',
              label: stopped ? '시작' : '중지',
              disabled: pending,
              title: stopped ? '다시 받는다' : '설정은 남기고 받기를 멈춘다. 이미 받은 레코드는 남는다.',
              onSelect: () => void onToggle(listener),
            },
            {
              key: 'delete',
              label: '삭제',
              danger: true,
              disabled: pending,
              title: '저장된 설정에서 뺀다. 이미 받은 레코드는 남는다. 잠시 멈추려면 중지를 쓴다.',
              onSelect: () => void onRemove(listener.id),
            },
          ];
          return <RowActions menuLabel={`${label} 동작`} menu={menu} />;
        }}
        empty={
          <EmptyState icon="radio" title="리스너가 없다" detail="리스너를 추가하면 장비 로그를 받는다.">
            {canChange && (
              <Button icon="plus" variant="secondary" onClick={onAdd}>
                리스너 추가
              </Button>
            )}
          </EmptyState>
        }
      />
    </Card>
  );
}

/** 옆 패널에 지금 보이는 것. `view`가 바닥이고 `test`는 그 위 한 단(‹ 뒤로 = `view`). */
type PanelState =
  | { readonly kind: 'view'; readonly id: string }
  | { readonly kind: 'edit'; readonly id: string }
  | { readonly kind: 'new' }
  | { readonly kind: 'test'; readonly id: string };

interface SidePanelProps {
  readonly panel: PanelState;
  readonly listener: Listener | null;
  /** ingest가 둘 이상일 때만 값이 있다. 비어 있으면 `target_instance`를 보내지 않는다. */
  readonly instances: readonly string[];
  readonly deviceTypes: readonly DeviceType[];
  readonly canChange: boolean;
  /** 행 동작(중지·삭제)이 도는 중. */
  readonly pending: boolean;
  readonly onDirty: (dirty: boolean) => void;
  readonly onPanel: (next: PanelState) => void;
  readonly onClose: () => void;
  /** 저장했다. 저장한 리스너의 id(모르면 `null` — 패널을 닫는다). */
  readonly onSaved: (id: string | null) => void;
  readonly onToggle: (listener: Listener) => Promise<void>;
  readonly onRemove: (id: string) => Promise<void>;
  readonly onSent: () => void;
}

function ListenerSidePanel(props: SidePanelProps) {
  const { panel, listener } = props;
  if (panel.kind === 'new') return <ListenerForm {...props} editing={null} />;
  if (listener === null) return null;
  switch (panel.kind) {
    case 'view':
      return <ListenerView {...props} listener={listener} />;
    case 'edit':
      return <ListenerForm {...props} editing={listener} />;
    case 'test':
      return <TestLogsPanel {...props} listener={listener} />;
    default: {
      const unreachable: never = panel;
      throw new Error(`모르는 패널: ${JSON.stringify(unreachable)}`);
    }
  }
}

/** 리스너 읽기 상세. 바꾸는 단추는 `change` 권한이 있을 때만. */
function ListenerView({ listener, canChange, pending, onPanel, onClose, onToggle, onRemove }: SidePanelProps & { readonly listener: Listener }) {
  const stopped = listener.enabled === false;
  const blocked = testLogsBlocked(listener);
  const counters = listener.counters;
  return (
    <Flyout
      title={listener.name ?? listener.id}
      label={`리스너 상세: ${listener.id}`}
      onClose={onClose}
      subhead={
        <span className="lp-actions">
          <StatusBadge tone={LISTENER_TONES[listener.status]} label={LISTENER_STATUS_LABELS[listener.status]} />
          <span className="ds-text-muted">
            {listener.protocol}/{listener.port}
          </span>
        </span>
      }
      footer={
        canChange ? (
          <>
            <Button
              variant="danger"
              disabled={pending}
              title="저장된 설정에서 뺀다. 이미 받은 레코드는 남는다. 잠시 멈추려면 중지를 쓴다."
              onClick={() => {
                if (globalThis.confirm(`리스너 ${listener.id}를 삭제한다. 저장된 설정에서 빠지고 되돌릴 수 없다.`)) void onRemove(listener.id);
              }}
            >
              삭제
            </Button>
            <Button variant="secondary" disabled={pending} onClick={() => void onToggle(listener)} title={stopped ? '다시 받는다' : '설정은 남기고 받기를 멈춘다'}>
              {stopped ? '시작' : '중지'}
            </Button>
            <Button
              variant="secondary"
              icon="send"
              disabled={blocked !== null}
              title={blocked ?? `이 리스너로만 보낸다(최대 ${TEST_LOGS_MAX_COUNT.toLocaleString('ko-KR')}건, ${TEST_LOGS_MAX_EPS} EPS 이하)`}
              onClick={() => onPanel({ kind: 'test', id: listener.id })}
            >
              테스트 로그
            </Button>
            <Button icon="pencil" onClick={() => onPanel({ kind: 'edit', id: listener.id })}>
              수정
            </Button>
          </>
        ) : undefined
      }
    >
      {listener.error != null && (
        <p className="ds-card__hint ds-text-critical" role="status">
          {listener.error}
        </p>
      )}
      <div className="lp-section">
        <h3 className="ds-section-title">설정</h3>
        <DetailList
          items={[
            { label: 'ID', value: listener.id },
            { label: '프로토콜 · 포트', value: `${listener.protocol}/${listener.port}` },
            { label: '바인드', value: listener.bind ?? '0.0.0.0' },
            ...(listener.protocol === 'tls' ? [{ label: 'TLS 프로필', value: listener.tls_profile ?? null }] : []),
            { label: 'ingest instance', value: listener.target_instance ?? '모든 ingest' },
            { label: '받기', value: stopped ? '꺼짐(설정만 남김)' : '켜짐' },
            { label: '리비전', value: listener.revision == null ? null : String(listener.revision) },
          ]}
        />
      </div>
      <div className="lp-section">
        <h3 className="ds-section-title">수신</h3>
        <DetailList
          items={[
            { label: 'EPS', value: formatNumber(counters?.eps) },
            { label: '수신 건수', value: formatNumber(counters?.received_events_total) },
            { label: '수신 바이트', value: formatBytes(counters?.received_bytes_total) },
            { label: '초당 바이트', value: formatBytesPerSec(counters?.bytes_per_sec) },
            ...(counters?.udp_dropped_total == null ? [] : [{ label: 'UDP 버림', value: formatNumber(counters.udp_dropped_total) }]),
            ...(counters?.connections == null ? [] : [{ label: '연결', value: formatNumber(counters.connections) }]),
            { label: '시작', value: firstSince(listener) },
            ...(listener.instances ?? []).map((entry) => ({ label: `ingest ${entry.instance ?? entry.process}`, value: entry.status })),
          ]}
        />
      </div>
      {!canChange && <p className="ds-card__hint">읽기 관리자는 리스너 설정을 볼 수만 있다.</p>}
    </Flyout>
  );
}

/** 폼 칸(오류를 그 칸 아래에 놓는다). */
type ListenerField = 'protocol' | 'port' | 'bind' | 'tls_profile' | 'target_instance' | 'name';

/**
 * server 거절을 칸에 놓는다. 포트 충돌(409)은 포트 칸, `errors[].pointer`가 칸이면 그 칸, TLS 프로필·ingest instance를
 * 말하는 422는 그 칸. 놓지 못하면 `null`(폼 아래 ProblemView).
 */
function placeListenerProblem(cause: unknown): { readonly field: ListenerField; readonly text: string } | null {
  if (!(cause instanceof ApiError)) return null;
  const text = cause.problem?.detail ?? cause.message;
  if (cause.problem?.type === 'urn:problem:data.ops.listener-port-in-use') return { field: 'port', text };
  const pointer = cause.items[0]?.pointer?.replace(/^\//, '') ?? '';
  if (['protocol', 'port', 'bind', 'tls_profile', 'target_instance', 'name'].includes(pointer)) return { field: pointer as ListenerField, text };
  if (cause.problem?.type === 'urn:problem:data.ingest.listener-rejected') {
    if (text.includes('tls_profile')) return { field: 'tls_profile', text };
    if (text.includes('ingest instance')) return { field: 'target_instance', text };
  }
  return null;
}

/**
 * 리스너 추가·수정(패널 안). 장비 유형 칸이 없다 — 리스너는 문일 뿐이다(S5, §4.1).
 * 수정은 본문 전체로 바꿔 쓴다. 저장은 비동기다: 응답은 보통 `pending`이고 목록에서 `listening`으로 바뀐다.
 * 취소: 수정이면 상세로, 추가면 닫는다(변경이 있으면 묻는다).
 */
function ListenerForm({ editing, instances, onDirty, onPanel, onClose, onSaved }: SidePanelProps & { readonly editing: Listener | null }) {
  const initial = useMemo(
    () => ({
      protocol: editing?.protocol ?? NEW_LISTENER_DEFAULTS.protocol,
      port: editing?.port ?? NEW_LISTENER_DEFAULTS.port,
      name: editing?.name ?? NEW_LISTENER_DEFAULTS.name,
      bind: editing?.bind ?? '0.0.0.0',
      tlsProfile: editing?.tls_profile ?? '',
      target: editing?.target_instance ?? '',
      enabled: editing?.enabled ?? true,
    }),
    [editing],
  );
  const [form, setForm] = useState(initial);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [placed, setPlaced] = useState<{ readonly field: ListenerField; readonly text: string } | null>(null);
  const set = (patch: Partial<typeof initial>): void => {
    setForm((current) => ({ ...current, ...patch }));
    setPlaced(null);
  };
  const dirty = JSON.stringify(form) !== JSON.stringify(initial);
  useEffect(() => onDirty(dirty), [dirty, onDirty]);
  const tlsProblem = form.protocol === 'tls' && form.tlsProfile.trim().length === 0 ? 'tls 리스너에는 TLS 프로필 이름이 필요하다.' : null;
  const errorsOf = (field: ListenerField): readonly string[] => [
    ...(field === 'tls_profile' && tlsProblem !== null ? [tlsProblem] : []),
    ...(placed?.field === field ? [placed.text] : []),
  ];
  const cancel = (): void => (editing === null ? onClose() : onPanel({ kind: 'view', id: editing.id }));

  const submit = async (): Promise<void> => {
    if (tlsProblem !== null || pending) return;
    const spec: ListenerSpec = {
      protocol: form.protocol,
      port: form.port,
      ...(form.name.trim().length > 0 ? { name: form.name.trim() } : {}),
      bind: form.bind.trim().length > 0 ? form.bind.trim() : '0.0.0.0',
      ...(form.protocol === 'tls' ? { tls_profile: form.tlsProfile.trim() } : {}),
      ...(editing?.recv_buffer_bytes == null ? {} : { recv_buffer_bytes: editing.recv_buffer_bytes }),
      ...(form.target === '' ? {} : { target_instance: form.target }),
      enabled: form.enabled,
    };
    setPending(true);
    setError(null);
    setPlaced(null);
    try {
      const saved = editing === null ? await createListener(spec) : await updateListener(editing.id, spec);
      onDirty(false);
      onSaved(saved?.id ?? editing?.id ?? null);
    } catch (cause) {
      const where = placeListenerProblem(cause);
      setPlaced(where);
      setError(where === null ? cause : null);
      setPending(false);
    }
  };
  return (
    <Flyout
      title={editing === null ? '리스너 추가' : `리스너 수정 · ${editing.id}`}
      label={editing === null ? '리스너 추가' : '리스너 수정'}
      size="s"
      onClose={onClose}
      subhead={editing === null ? undefined : <PanelCrumbs back={{ label: editing.name ?? editing.id, onBack: cancel }} here="수정" />}
      footer={
        <>
          <Button variant="secondary" onClick={cancel}>
            취소
          </Button>
          <Button disabled={pending || tlsProblem !== null} onClick={() => void submit()}>
            {pending ? '저장 중…' : editing === null ? '추가' : '저장'}
          </Button>
        </>
      }
    >
      <form
        className="ingest-form"
        onSubmit={(event) => {
          event.preventDefault();
          void submit();
        }}
      >
        <Field label="프로토콜">
          <select className="ds-select" value={form.protocol} onChange={(event) => set({ protocol: event.target.value as ListenerProtocol })}>
            {PROTOCOLS.map((value) => (
              <option key={value} value={value}>
                {value}
              </option>
            ))}
          </select>
        </Field>
        <FieldError messages={errorsOf('protocol')} />
        <Field label="포트">
          <input
            className="ds-input"
            type="number"
            min={1}
            max={65535}
            value={form.port}
            onChange={(event) => set({ port: Math.min(65535, Math.max(1, Number(event.target.value) || 1)) })}
          />
        </Field>
        <FieldError messages={errorsOf('port')} />
        <Field label="바인드" hint="받을 주소. 0.0.0.0은 모든 인터페이스. 없는 주소면 저장은 되지만 ingest가 열지 못해 오류가 된다.">
          <input className="ds-input" value={form.bind} maxLength={45} onChange={(event) => set({ bind: event.target.value })} />
        </Field>
        <FieldError messages={errorsOf('bind')} />
        {form.protocol === 'tls' && (
          <>
            <Field label="TLS 프로필" hint="ingest 설정에 둔 인증서 프로필의 이름. 인증서 자체는 화면으로 보내지 않는다(단계 2에서 화면).">
              <input className="ds-input" value={form.tlsProfile} maxLength={64} onChange={(event) => set({ tlsProfile: event.target.value })} />
            </Field>
            <FieldError messages={errorsOf('tls_profile')} />
          </>
        )}
        {instances.length > 0 && (
          <>
            <Field label="ingest instance" hint="비우면 모든 ingest가 연다.">
              <select className="ds-select" value={form.target} onChange={(event) => set({ target: event.target.value })}>
                <option value="">모든 ingest</option>
                {instances.map((value) => (
                  <option key={value} value={value}>
                    {value}
                  </option>
                ))}
              </select>
            </Field>
            <FieldError messages={errorsOf('target_instance')} />
          </>
        )}
        <Field label="이름" hint="비우면 서버가 만든다.">
          <input className="ds-input" value={form.name} maxLength={64} onChange={(event) => set({ name: event.target.value })} />
        </Field>
        <FieldError messages={errorsOf('name')} />
        <label className="devices-toggle">
          <input type="checkbox" checked={form.enabled} onChange={(event) => set({ enabled: event.target.checked })} />
          받기(끄면 설정만 남기고 멈춘다)
        </label>
        {error !== null && <ProblemView error={error} />}
        <button type="submit" hidden tabIndex={-1} aria-hidden="true" />
      </form>
    </Flyout>
  );
}

/**
 * 테스트 로그 보내기(IC-R16, 패널 안 한 단). 대상은 그 리스너 하나로 고정이다 — 호스트·포트 입력이 없다.
 * 상한은 입력 칸(min·max)과 `testLogsProblem`이 막고, server가 다시 막는다.
 */
function TestLogsPanel({ listener, deviceTypes, onSent, onPanel, onClose }: SidePanelProps & { readonly listener: Listener }) {
  const [count, setCount] = useState<number>(TEST_LOGS_DEFAULTS.count);
  const [eps, setEps] = useState<number>(TEST_LOGS_DEFAULTS.eps);
  const [deviceTypeCode, setDeviceTypeCode] = useState('');
  const send = useRequest(
    useCallback((signal: AbortSignal, request: TestLogsRequest) => sendListenerTestLogs(listener.id, request, { signal }), [listener.id]),
  );
  const request: TestLogsRequest = { count, eps, ...(deviceTypeCode === '' ? {} : { device_type_code: Number(deviceTypeCode) }) };
  const problem = testLogsProblem(request);
  const accepted: TestLogsAccepted | null = send.data;
  const target = `${listener.name ?? listener.id} · ${listener.protocol}/${listener.port}`;
  const back = (): void => onPanel({ kind: 'view', id: listener.id });
  const submit = (): void => {
    if (problem === null) void send.run(request).then(onSent);
  };

  return (
    <Flyout
      title="테스트 로그 보내기"
      label="테스트 로그 보내기"
      size="s"
      onClose={onClose}
      subhead={<PanelCrumbs back={{ label: listener.name ?? listener.id, onBack: back }} here="테스트 로그" />}
      footer={
        <>
          <Button variant="secondary" onClick={back}>
            ‹ 상세로
          </Button>
          <Button icon="send" disabled={send.pending || problem !== null} onClick={submit}>
            {send.pending ? '보내는 중…' : accepted === null ? '보내기' : '다시 보내기'}
          </Button>
        </>
      }
    >
      <form
        className="ingest-form"
        onSubmit={(event) => {
          event.preventDefault();
          submit();
        }}
      >
        <Field label="대상 리스너" hint="이 리스너로만 보낸다. 다른 주소로는 보낼 수 없다 — 큰 부하는 System › 로그 생성기로 건다.">
          <output className="ingest-target">{target}</output>
        </Field>
        <Field label={`건수 (최대 ${TEST_LOGS_MAX_COUNT.toLocaleString('ko-KR')})`}>
          <input
            className="ds-input"
            type="number"
            min={1}
            max={TEST_LOGS_MAX_COUNT}
            value={count}
            onChange={(event) => setCount(Math.trunc(Number(event.target.value)))}
          />
        </Field>
        <Field label={`속도 EPS (최대 ${TEST_LOGS_MAX_EPS})`}>
          <input
            className="ds-input"
            type="number"
            min={1}
            max={TEST_LOGS_MAX_EPS}
            value={eps}
            onChange={(event) => setEps(Math.trunc(Number(event.target.value)))}
          />
        </Field>
        {problem !== null && <FieldError messages={[problem]} />}
        <Field label="로그 모양(장비 유형)" hint="그 장비 유형의 기본 로그 유형 예시로 줄을 만든다. 비우면 syslog 봉투만 있는 짧은 줄이다.">
          <select className="ds-select" value={deviceTypeCode} onChange={(event) => setDeviceTypeCode(event.target.value)}>
            <option value="">봉투만(짧은 줄)</option>
            {deviceTypes.map((type) => (
              <option key={type.code} value={type.code}>
                {type.display_name} ({type.name})
              </option>
            ))}
          </select>
        </Field>
        <p className="ds-card__hint">보내는 곳은 server 호스트다. 등록 장비의 출발지가 아니면 이 로그는 미등록 출발지로 저장·집계된다.</p>
        {send.error !== null && <ProblemView error={send.error} />}
        {accepted !== null && (
          <p className="ds-card__hint" role="status">
            {formatNumber(accepted.count)}건을 {formatNumber(accepted.eps)} EPS로 보내는 중이다(약 {formatNumber(accepted.estimated_seconds)}초).{' '}
            <a href={`#${PATHS.ingestionStatus}`}>수신 상태에서 보기</a>
          </p>
        )}
        <button type="submit" hidden tabIndex={-1} aria-hidden="true" />
      </form>
    </Flyout>
  );
}
