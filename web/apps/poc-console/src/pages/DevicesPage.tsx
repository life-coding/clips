/**
 * System › 장비 (`/system/devices`, J10 → J11 → J36) — 관리 장비 등록. 장비 대장 API(device-registry.yaml, S5)에 붙는다.
 *
 * 연결 규칙(docs/ui/navigation.md §3, 수신 설정 명세 docs/spec/ingest-config.md): 장비(누가 보내나: 이름·장비 유형·site·식별 키·
 * 허용 출발지·시간대·토큰) ↔ 로그 유형(어떻게 해석하나: 장비가 고르고, 비우면 장비 유형의 기본값). **장비는 리스너에 묶이지 않는다**(§4.1).
 * ingest는 호스트 이름·헤더 장비 ID(장비별로 켠 경우, 허용 출발지 안에서만) → 출발지 IP(HTTP는 토큰) 순으로 장비를 식별하고,
 * 맞는 장비가 없으면 미등록으로 **저장하고**(`device_id = 0`) 미등록 출발지로 센다. 이 화면의 미등록 표에서 "이 장비 등록"으로 이어진다.
 *
 * 화면 틀(J36): 타일 4칸 → 표 둘. **행을 누르면 오른쪽 패널**에 상세가 열리고, 그 패널 안에서 수정·저장·취소·토큰·삭제를 한다.
 * "장비 등록"·"이 장비 등록"도 같은 패널이다(ListPanel.tsx — 1600px 이상 밀기, 패널 안 ‹ 뒤로). 읽기 관리자는 바꾸는 단추가 없다.
 * 바꾸는 요청은 server 리비전을 올리고, ingest 반영 여부는 System › 수신 상태의 "설정 리비전"에서 본다.
 * 수신 상태는 5초, 미등록 출발지는 10초마다 다시 읽는다(ops-metrics.yaml 권고 주기와 같다).
 */
import { useCallback, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import {
  ApiError,
  DEVICE_TOKENS_MAX,
  IDENT_MODES,
  createDevice,
  deleteDevice,
  formatNumber,
  formatTimestamp,
  getPipelineSnapshot,
  issueDeviceToken,
  listCandidates,
  listDeviceReceiveStatus,
  listDeviceTypes,
  listDevices,
  listListeners,
  listLogTypes,
  listUnregisteredSources,
  revokeDeviceToken,
  updateDevice,
  type Device,
  type DeviceReceiveStatus,
  type DeviceSpec,
  type DeviceType,
  type IdentMode,
  type IssuedDeviceToken,
  type ConfigRevisionSummary,
  type Listener,
  type UnregisteredSource,
} from '@web/api-client';
import {
  Button,
  Card,
  DataTable,
  ListToolbar,
  matchesFilter,
  RowActions,
  type RowMenuItem,
  useTableColumns,
  type TableColumn,
  EmptyState,
  Field,
  Flyout,
  HelpTip,
  ProblemView,
  Page,
  StatTile,
  StatusBadge,
  type StatusTone,
  type TableRow,
} from '@web/design-system';
import { useRequest } from '../hooks/useRequest.ts';
import {
  IDENT_MODE_LABELS,
  RECEIVE_STATE_LABELS,
  describeMatch,
  deviceTypeLabel,
  draftFieldProblems,
  draftFromDevice,
  draftFromUnregistered,
  emptyDraft,
  fieldOfPointer,
  groupByField,
  keyConflictProblems,
  specFromDraft,
  wantsUnregistered,
  type DeviceDraft,
  type DeviceField,
  type DraftProblem,
} from '../devices/model.ts';
import { DetailList, FieldError, ListPanelHost, PanelCrumbs, confirmDiscard, useCanChange } from './ListPanel.tsx';
import { applyState, diagnoseDevice, type Diagnosis, type DiagnosisInputs } from '../devices/diagnosis.ts';
import { DiagnosisLine, LogCheck } from '../devices/Onboarding.tsx';
import { deviceLogsHref } from '../devices/links.ts';
import { useVolumeTrend } from '../devices/useVolumeTrend.ts';
import './listeners.css';

/** 시간대 칸의 제안 목록(입력은 자유 — IANA 이름이면 받는다). */
const COMMON_TIMEZONES = ['Asia/Seoul', 'UTC', 'Asia/Tokyo', 'America/New_York', 'Europe/London'];

const STATUS_POLL_MS = 5_000;
const UNREGISTERED_POLL_MS = 10_000;

const RECEIVE_TONES: Record<DeviceReceiveStatus['state'], StatusTone> = {
  receiving: 'good',
  stale: 'warning',
  never: 'neutral',
  unknown: 'neutral',
};

/**
 * 옆 패널에 지금 보이는 것. `view`가 바닥이고 `tokens`·`delete`는 그 위에 한 단 쌓인다(‹ 뒤로 = `view`).
 * 토큰 원문은 TokensBody의 상태에만 있고 그 단을 떠나면 버린다(IC-N6).
 */
type PanelState =
  | { readonly kind: 'view'; readonly deviceId: number }
  | { readonly kind: 'edit'; readonly deviceId: number }
  | { readonly kind: 'new'; readonly draft: DeviceDraft }
  | { readonly kind: 'tokens'; readonly deviceId: number }
  | { readonly kind: 'delete'; readonly deviceId: number };

export function DevicesPage() {
  const [includeDeleted, setIncludeDeleted] = useState(false);
  const [panel, setPanelState] = useState<PanelState | null>(null);
  // 폼이 "저장하지 않은 변경"을 알린다. 패널을 바꾸거나 닫기 전에 묻는 데 쓴다(렌더와 무관해 ref).
  const dirty = useRef(false);
  const canChange = useCanChange();
  // 화면을 열 때 한 번 읽는다. 해시가 바뀌면(같은 화면 안 링크) 화면이 다시 마운트되지 않으므로 처음 값으로 충분하다.
  const [unregisteredFirst] = useState(() => wantsUnregistered(globalThis.location?.hash ?? ''));
  // 요약 타일 바탕의 추이(최근 1시간 수신량). 값이 실제로 움직이는 두 타일에만 둔다.
  const receiveTrend = useVolumeTrend('registered');
  const unregisteredTrend = useVolumeTrend('unregistered');
  // 요약 타일로 고른 수신 상태. 표를 그 상태의 장비로 거른다.
  const [stateFilter, setStateFilter] = useState<StateFilter | null>(null);

  /** 패널을 바꾼다. 폼에 저장하지 않은 변경이 있으면 먼저 묻고, 거절하면 그대로 둔다. */
  const setPanel = useCallback((next: PanelState | null): void => {
    if (!confirmDiscard(dirty.current)) return;
    dirty.current = false;
    setPanelState(next);
  }, []);

  const devices = useRequest(useCallback((signal: AbortSignal, deleted: boolean) => listDevices({ includeDeleted: deleted, limit: 1000 }, { signal }), []));
  const unregistered = useRequest(useCallback((signal: AbortSignal) => listUnregisteredSources({ limit: 1000 }, { signal }), []));
  const status = useRequest(useCallback((signal: AbortSignal) => listDeviceReceiveStatus({ limit: 1000 }, { signal }), []));
  const types = useRequest(useCallback((signal: AbortSignal) => listDeviceTypes({}, { signal }), []));
  const logTypes = useRequest(useCallback((signal: AbortSignal) => listLogTypes({ limit: 200 }, { signal }), []));
  const listeners = useRequest(useCallback((signal: AbortSignal) => listListeners({ signal }), []));
  // 행 진단(J45)에만 쓰는 값. 못 읽어도 화면 오류로 올리지 않는다 — 진단이 그 이유를 건너뛸 뿐이다.
  const candidates = useRequest(useCallback((signal: AbortSignal) => listCandidates({ limit: 200 }, { signal }), []));
  const pipeline = useRequest(useCallback((signal: AbortSignal) => getPipelineSnapshot({ signal }), []));

  const { run: runDevices } = devices;
  const { run: runUnregistered } = unregistered;
  const { run: runStatus } = status;
  const { run: runListeners } = listeners;
  const { run: runCandidates } = candidates;
  const { run: runPipeline } = pipeline;
  // 수신 상태와 함께 읽는 것(5초): 설정 반영·리스너는 등록 직후 몇 초 사이에 바뀐다.
  const pollFast = useCallback(() => {
    void runStatus();
    void runPipeline();
    void runListeners();
  }, [runStatus, runPipeline, runListeners]);
  const pollSlow = useCallback(() => {
    void runUnregistered();
    void runCandidates();
  }, [runUnregistered, runCandidates]);
  const reloadAll = useCallback(() => {
    void runDevices(includeDeleted);
    pollFast();
    pollSlow();
  }, [runDevices, pollFast, pollSlow, includeDeleted]);

  useEffect(() => {
    void types.run();
    void logTypes.run();
    // 참조 목록은 화면을 열 때 한 번이면 된다.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);
  useEffect(() => {
    reloadAll();
  }, [reloadAll]);
  useEffect(() => {
    const statusTimer = setInterval(pollFast, STATUS_POLL_MS);
    const sourcesTimer = setInterval(pollSlow, UNREGISTERED_POLL_MS);
    return () => {
      clearInterval(statusTimer);
      clearInterval(sourcesTimer);
    };
  }, [pollFast, pollSlow]);

  const deviceList = useMemo(() => devices.data?.devices ?? [], [devices.data]);
  const active = deviceList.filter((device) => device.deleted_at === null);
  const typeList = useMemo(() => types.data?.device_types ?? [], [types.data]);
  const statusById = new Map((status.data?.devices ?? []).map((row) => [row.device_id, row]));
  const sources = unregistered.data?.sources ?? [];
  const receiving = (status.data?.devices ?? []).filter((row) => row.state === 'receiving').length;
  // 끊김(받은 적은 있다)과 받은 적 없음은 따로 센다 — Monitor Devices·Dashboard·알람과 같은 정의(device-registry.yaml "끊김 기준").
  const stale = (status.data?.devices ?? []).filter((row) => row.state === 'stale').length;
  const never = (status.data?.devices ?? []).filter((row) => row.state === 'never').length;
  const unregisteredTotal = unregistered.data?.counters.total ?? null;
  const defaultType = typeList[0]?.code ?? 1;
  // 요약 타일의 아래 한 줄: 숫자 다음에 바로 궁금한 것 — 누가, 언제부터(사용자 결정 2026-12-27: 정보를 늘리지 않고 뜻이 있는 한 줄로).
  const statusRows = status.data?.devices ?? [];
  const totalEps = statusRows.reduce<number | null>((sum, row) => (row.eps == null ? sum : (sum ?? 0) + row.eps), null);
  const staleLine = whoSince(
    statusRows.filter((row) => row.state === 'stale').map((row) => ({ name: row.name, sinceMs: row.last_received_at == null ? null : Date.parse(row.last_received_at) })),
    (elapsed) => `${elapsed} 전부터`,
  );
  const createdById = new Map(deviceList.map((device) => [device.id, Date.parse(device.created_at)]));
  const neverLine = whoSince(
    statusRows.filter((row) => row.state === 'never').map((row) => ({ name: row.name, sinceMs: createdById.get(row.device_id) ?? null })),
    (elapsed) => `등록 ${elapsed}째`,
  );
  const busiestSource = sources.reduce<UnregisteredSource | null>((top, source) => (top === null || source.event_count > top.event_count ? source : top), null);

  const listenerList = listeners.data?.listeners ?? null;
  const config = pipeline.data?.config ?? null;
  const diagnosisInputs: DiagnosisInputs = {
    listeners: listenerList,
    sources,
    candidates: candidates.data?.candidates ?? [],
    modules: pipeline.data?.ingest?.by_module ?? null,
    config,
  };
  const diagnosisById = new Map(deviceList.map((device) => [device.id, diagnoseDevice(device, statusById.get(device.id), diagnosisInputs)]));

  const logTypeOptions = useMemo(() => logTypeChoices(typeList, logTypes.data?.log_types ?? []), [typeList, logTypes.data]);

  const panelDeviceId = panel === null || panel.kind === 'new' ? null : panel.deviceId;
  const panelDevice = panelDeviceId === null ? null : (deviceList.find((device) => device.id === panelDeviceId) ?? null);
  // 다시 읽은 목록에 패널의 장비가 없으면(다른 곳에서 지웠고 "삭제된 장비 포함"이 꺼져 있다) 패널을 닫는다.
  useEffect(() => {
    if (panelDeviceId !== null && devices.data !== null && panelDevice === null && !devices.pending) {
      dirty.current = false;
      setPanelState(null);
    }
  }, [panelDeviceId, panelDevice, devices.data, devices.pending]);

  const unregisteredCard = (
    <UnregisteredTable
      key="unregistered"
      sources={sources}
      counters={unregistered.data?.counters ?? null}
      listeners={listeners.data?.listeners ?? []}
      types={typeList}
      canChange={canChange}
      onRegister={(source) => setPanel({ kind: 'new', draft: draftFromUnregistered(source, defaultType) })}
    />
  );
  const deviceCard = (
    <DeviceTable
      key="devices"
      devices={deviceList}
      types={typeList}
      statusById={statusById}
      diagnosisById={diagnosisById}
      includeDeleted={includeDeleted}
      stateFilter={stateFilter}
      onClearStateFilter={() => setStateFilter(null)}
      canChange={canChange}
      selectedId={panelDeviceId}
      onIncludeDeleted={setIncludeDeleted}
      onOpen={(device) => {
        if (panel !== null && panel.kind === 'view' && panel.deviceId === device.id) return;
        setPanel({ kind: 'view', deviceId: device.id });
      }}
      onAdd={() => setPanel({ kind: 'new', draft: emptyDraft(defaultType) })}
      onEdit={(device) => setPanel({ kind: 'edit', deviceId: device.id })}
      onConnect={(device) => {
        if (panel !== null && panel.kind === 'view' && panel.deviceId === device.id) return;
        setPanel({ kind: 'view', deviceId: device.id });
      }}
      onTokens={(device) => setPanel({ kind: 'tokens', deviceId: device.id })}
      onDelete={(device) => setPanel({ kind: 'delete', deviceId: device.id })}
    />
  );
  const loadErrors = [devices.error, unregistered.error, status.error, types.error].filter((error) => error !== null);

  return (
    <ListPanelHost open={panel !== null}>
      <Page status={loadErrors.length > 0 ? loadErrors.map((error, at) => <ProblemView key={at} error={error} />) : undefined}>
        <section className="ds-grid ds-grid--tiles-4" aria-label="장비 요약">
          {/* 요약 타일의 색은 아래 표의 상태 점과 같다(수신 중 초록·끊김 주황·받은 적 없음 회색). 미등록 출발지는 장비 상태가 아니라서 색을 두지 않는다.
              상태 타일을 누르면 아래 표를 그 상태로 거른다(다시 누르면 푼다). 바탕 추이는 뜻이 있는 수신량에만 둔다(useVolumeTrend) —
              타일에 마우스를 올리면 그 시각의 값이 머리 오른쪽에 보인다. */}
          <StatTile
            kpi
            accent="good"
            label="수신 중"
            value={status.data === null ? null : devices.data === null ? formatNumber(receiving) : `${formatNumber(receiving)} / ${formatNumber(active.length)}대`}
            delta={totalEps === null ? undefined : `지금 ${formatNumber(Math.round(totalEps))} eps`}
            trend={receiveTrend}
            hint="로그가 들어오고 있는 장비 / 등록 장비. 누르면 아래 표를 수신 중인 장비로 거른다."
            pressed={stateFilter === 'receiving'}
            onActivate={() => setStateFilter(stateFilter === 'receiving' ? null : 'receiving')}
          />
          <StatTile
            kpi
            accent="warning"
            label="끊김"
            value={status.data === null ? null : formatNumber(stale)}
            delta={staleLine ?? undefined}
            hint={`받은 적이 있는데 그 장비의 끊김 기준 동안 안 들어온 장비. 누르면 아래 표를 끊긴 장비로 거른다.${nameList(statusRows.filter((row) => row.state === 'stale').map((row) => row.name))}`}
            pressed={stateFilter === 'stale'}
            onActivate={() => setStateFilter(stateFilter === 'stale' ? null : 'stale')}
          />
          <StatTile
            kpi
            accent="muted"
            label="받은 적 없음"
            value={status.data === null ? null : formatNumber(never)}
            delta={neverLine ?? undefined}
            hint={`등록 뒤 아직 한 줄도 안 온 장비 — 끊김과 따로 센다. 누르면 아래 표를 그 장비로 거른다.${nameList(statusRows.filter((row) => row.state === 'never').map((row) => row.name))}`}
            pressed={stateFilter === 'never'}
            onActivate={() => setStateFilter(stateFilter === 'never' ? null : 'never')}
          />
          <StatTile
            kpi
            accent="none"
            label="미등록 출발지"
            value={unregisteredTotal === null ? null : formatNumber(unregisteredTotal)}
            delta={busiestSource === null ? undefined : `가장 많이 ${busiestSource.source_ip} · ${formatNumber(busiestSource.event_count)}건`}
            trend={unregisteredTrend}
            hint="등록한 장비와 맞지 않는 출발지에서 로그가 들어오고 있다. 아래 '미등록 출발지' 표에서 장비로 등록한다."
          />
        </section>
        <div className="ds-g12">{unregisteredFirst ? [unregisteredCard, deviceCard] : [deviceCard, unregisteredCard]}</div>
      </Page>
      {panel !== null && (panel.kind === 'new' || panelDevice !== null) && (
        <DevicePanel
          // 단이 바뀌면 새로 연다 — 폼 상태가 섞이지 않고 포커스가 패널로 간다.
          key={panel.kind === 'new' ? 'new' : `${panel.kind}-${panel.deviceId}`}
          panel={panel}
          device={panelDevice}
          devices={active}
          types={typeList}
          receive={panelDevice === null ? undefined : statusById.get(panelDevice.id)}
          diagnosis={panelDevice === null ? null : (diagnosisById.get(panelDevice.id) ?? null)}
          listeners={listenerList}
          config={config}
          logTypeOptions={logTypeOptions}
          logTypesUnavailable={logTypes.error !== null}
          canChange={canChange}
          onDirty={(value) => {
            dirty.current = value;
          }}
          onPanel={setPanel}
          onClose={() => setPanel(null)}
          onSaved={(saved) => {
            // 등록하면 그 출발지가 미등록에서 빠진다(server가 뺀다) — 세 목록을 함께 다시 읽는다.
            reloadAll();
            dirty.current = false;
            setPanelState({ kind: 'view', deviceId: saved.id });
          }}
          onTokensChanged={() => void runDevices(includeDeleted)}
          onDeleted={() => {
            dirty.current = false;
            setPanelState(null);
            reloadAll();
          }}
        />
      )}
    </ListPanelHost>
  );
}

/** 로그 유형 선택지: 장비 유형 기본값들(콘텐츠) + 사용자 로그 유형(Log types). 중복은 한 번만. */
function logTypeChoices(
  types: readonly DeviceType[],
  logTypes: readonly { readonly id: string; readonly display_name: string; readonly origin: string }[],
): readonly { readonly id: string; readonly label: string }[] {
  const out = new Map<string, string>();
  for (const type of types) {
    if (type.default_log_type_id != null && !out.has(type.default_log_type_id)) {
      out.set(type.default_log_type_id, `${type.default_log_type_id} (${type.name} 기본)`);
    }
  }
  for (const logType of logTypes) {
    if (!out.has(logType.id)) out.set(logType.id, `${logType.display_name} (${logType.origin === 'builtin' ? '기본 제공' : '사용자 등록'})`);
  }
  return [...out].map(([id, label]) => ({ id, label }));
}

/** 리스너 id를 사람이 읽는 이름으로. 목록에 없으면(지운 리스너) id 그대로 둔다. */
/** 열 차례. 상태가 맨 앞이다(docs/ui/list-screen.md T1). 사용자가 순서·보임을 바꾸면 남는다. */
const DEVICE_COLUMNS: readonly TableColumn[] = [
  {
    key: 'state',
    label: '상태',
    // 값(글)으로 정렬하고 보이기는 색 배지로 한다(list-screen.md T2).
    render: (value, row) => {
      const code = row.values.state_code as string;
      if (code === 'deleted') return <StatusBadge tone="neutral" label="삭제됨" title="저장된 로그는 남는다" />;
      if (code === 'unknown') return <StatusBadge tone="neutral" label="모름" />;
      return <StatusBadge tone={RECEIVE_TONES[code as keyof typeof RECEIVE_TONES]} label={String(value)} />;
    },
  },
  // 행을 한 번 누르면(또는 Enter) 옆 패널에 상세가 열린다 — DataTable `onRowSelect`(J38).
  { key: 'name', label: '이름' },
  { key: 'type', label: '장비 유형' },
  { key: 'match', label: '식별 키' },
  { key: 'last', label: '마지막 수신' },
  // 한 줄 진단(J45): 왜 안 들어오나 + 할 일. 값(글)으로 정렬하고, 그리기는 행이 만든 노드(할 일 단추가 행의 콜백을 쓴다).
  { key: 'diagnosis', label: '진단', render: (_value, row) => row.values.diagnosis_node as ReactNode },
  // 아래 넷은 기본으로 숨긴다 — 가로 스크롤 없이 한눈에 보이게(사용자 결정 2026-12-27). 행을 누르면 옆 패널에 다 있고, ⚙ 열 설정에서 켤 수 있다.
  { key: 'site', label: 'site', numeric: true, defaultHidden: true },
  { key: 'ident', label: '식별 방법', defaultHidden: true },
  { key: 'log_type', label: '로그 유형', defaultHidden: true },
  { key: 'timezone', label: '시간대', defaultHidden: true },
];

/** 요약 타일로 거를 수 있는 수신 상태. */
type StateFilter = 'receiving' | 'stale' | 'never';

/** 타일 툴팁에 덧붙이는 장비 이름 목록(줄마다 하나, 많으면 앞의 열만). 없으면 빈 글. */
function nameList(names: readonly string[]): string {
  if (names.length === 0) return '';
  const shown = names.slice(0, 10).map((name) => `\n· ${name}`).join('');
  return `${shown}${names.length > 10 ? `\n… 외 ${names.length - 10}대` : ''}`;
}

/** 지난 시간을 가장 큰 단위 하나로: 45초 · 12분 · 2시간 · 3일. */
function elapsedLabel(ms: number): string {
  const seconds = Math.max(0, Math.floor(ms / 1000));
  if (seconds < 60) return `${seconds}초`;
  if (seconds < 3600) return `${Math.floor(seconds / 60)}분`;
  if (seconds < 86_400) return `${Math.floor(seconds / 3600)}시간`;
  return `${Math.floor(seconds / 86_400)}일`;
}

/**
 * 요약 타일 아래 한 줄: 가장 오래된 장비 이름 + 언제부터(+ "외 n대"). 장비가 없으면 `null`.
 * 시각을 모르는 장비는 이름만 적는다. 이름은 등록한 사람이 넣은 글이고 React가 글자로만 그린다.
 */
function whoSince(items: readonly { readonly name: string; readonly sinceMs: number | null }[], phrase: (elapsed: string) => string): string | null {
  if (items.length === 0) return null;
  const sorted = [...items].sort((a, b) => (a.sinceMs ?? Number.POSITIVE_INFINITY) - (b.sinceMs ?? Number.POSITIVE_INFINITY));
  const first = sorted[0];
  if (first === undefined) return null;
  const since = first.sinceMs === null || !Number.isFinite(first.sinceMs) ? '' : ` · ${phrase(elapsedLabel(Date.now() - first.sinceMs))}`;
  const others = sorted.length > 1 ? ` 외 ${sorted.length - 1}대` : '';
  return `${first.name}${others}${since}`;
}

function listenerName(id: string | null | undefined, listeners: readonly Listener[]): string | null {
  if (id == null) return null;
  const found = listeners.find((listener) => listener.id === id);
  return found === undefined ? id : `${found.name ?? found.id} (${found.protocol}/${found.port})`;
}

/** 한 쪽에 보일 행 수. 목록 화면은 모두 같은 값을 쓴다(list-screen.md §5.3). */
const LIST_PAGE_SIZE = 25;

function DeviceTable({
  devices,
  types,
  statusById,
  diagnosisById,
  includeDeleted,
  stateFilter,
  onClearStateFilter,
  canChange,
  selectedId,
  onIncludeDeleted,
  onOpen,
  onAdd,
  onEdit,
  onConnect,
  onTokens,
  onDelete,
}: {
  readonly devices: readonly Device[];
  readonly types: readonly DeviceType[];
  readonly statusById: ReadonlyMap<number, DeviceReceiveStatus>;
  /** 장비별 한 줄 진단(diagnosis.ts). 삭제한 장비는 `null`. */
  readonly diagnosisById: ReadonlyMap<number, Diagnosis | null>;
  readonly includeDeleted: boolean;
  /** 요약 타일로 고른 수신 상태. `null`이면 거르지 않는다. */
  readonly stateFilter: StateFilter | null;
  readonly onClearStateFilter: () => void;
  /** `false`(읽기 관리자)면 등록·수정·토큰·삭제 단추를 숨긴다. */
  readonly canChange: boolean;
  /** 옆 패널에 열린 장비. 그 행에 띠를 그린다. */
  readonly selectedId: number | null;
  readonly onIncludeDeleted: (value: boolean) => void;
  /** 행을 한 번 누르면 옆 패널에 상세를 연다. */
  readonly onOpen: (device: Device) => void;
  readonly onAdd: () => void;
  readonly onEdit: (device: Device) => void;
  /** 진단의 "보낼 곳": 그 장비 상세(맨 위 "로그 확인")를 연다. */
  readonly onConnect: (device: Device) => void;
  readonly onTokens: (device: Device) => void;
  readonly onDelete: (device: Device) => void;
}) {
  // 저장 열쇠 v2: 기본 열을 줄였다(2026-12-27). 옛 저장값(열 전부 보임)이 새 기본을 덮지 않게 열쇠를 바꾼다.
  const cols = useTableColumns('devices.v2', DEVICE_COLUMNS, { groupable: true });
  const [filter, setFilter] = useState('');
  const byKey = new Map(devices.map((device) => [String(device.id), device]));
  const rows: readonly TableRow[] = devices.map((device) => {
    const receive = statusById.get(device.id);
    const diagnosis = diagnosisById.get(device.id) ?? null;
    return {
      key: String(device.id),
      values: {
        state: device.deleted_at !== null ? '삭제됨' : receive === undefined ? '모름' : RECEIVE_STATE_LABELS[receive.state],
        state_code: device.deleted_at !== null ? 'deleted' : (receive?.state ?? 'unknown'),
        diagnosis: diagnosis?.text ?? null,
        diagnosis_node:
          diagnosis === null ? null : (
            <DiagnosisLine diagnosis={diagnosis} onEdit={canChange ? () => onEdit(device) : undefined} onConnect={() => onConnect(device)} />
          ),
        name: device.name,
        type: deviceTypeLabel(types, device.device_type_code),
        site: device.site_id,
        ident: IDENT_MODE_LABELS[device.ident_mode],
        match: describeMatch(device),
        log_type:
          device.effective_log_type_id === null
            ? '없음(봉투만)'
            : `${device.effective_log_type_id}${device.log_type_id === null ? ' · 유형 기본' : ''}`,
        timezone: device.timezone ?? '어플라이언스',
        last: receive?.last_received_at == null ? (receive?.last_received_date ?? null) : formatTimestamp(receive.last_received_at),
      },
    };
  });
  const shownRows = useMemo(
    () =>
      rows
        .filter((row) => stateFilter === null || row.values.state_code === stateFilter)
        .filter((row) => matchesFilter([row.values.name as string, row.values.type as string, row.values.match as string, row.values.log_type as string, (row.values.diagnosis as string | null) ?? ''], filter)),
    [rows, filter, stateFilter],
  );
  const narrowed = filter !== '' || stateFilter !== null;

  return (
    <Card
      span={12}
      title="등록 장비"
      // 개수는 한 곳에서만 적는다(list-screen.md §3.2).
      meta={
        !narrowed ? (
          `${formatNumber(rows.length)}대`
        ) : (
          <>
            {`${formatNumber(rows.length)}대 중 ${formatNumber(shownRows.length)}대`}
            {stateFilter !== null && (
              <button type="button" className="devices-statefilter" onClick={onClearStateFilter} title="상태 거르기 풀기">
                {RECEIVE_STATE_LABELS[stateFilter]}만 ✕
              </button>
            )}
          </>
        )
      }
      hint="식별: 호스트 이름·헤더 장비 ID(켠 장비만, 허용 출발지 안에서) → 출발지 IP(HTTP는 토큰) 순(ingest-config.md §4.2). 장비는 리스너에 묶이지 않는다 — 어느 리스너로 보내도 같은 장비다. 삭제해도 저장된 로그와 검색의 장비 이름은 남는다."
      actions={
        <ListToolbar
          search={{ value: filter, onChange: setFilter, fields: '이름 · 장비 유형 · 식별 키 · 로그 유형 · 진단', total: rows.length, shown: shownRows.length }}
          actions={
            <>
              <label className="devices-toggle">
                <input type="checkbox" checked={includeDeleted} onChange={(event) => onIncludeDeleted(event.target.checked)} />
                삭제된 장비 포함
              </label>
              {cols.settings}
            </>
          }
          primary={
            canChange ? (
              <Button icon="plus" onClick={onAdd}>
                장비 등록
              </Button>
            ) : undefined
          }
        />
      }
    >
      <DataTable
        label="등록 장비"
        columns={cols.columns}
        selectedKey={selectedId === null ? null : String(selectedId)}
        onRowSelect={(row) => {
          const device = byKey.get(row.key);
          if (device !== undefined) onOpen(device);
        }}
        sort={cols.sort}
        onSortChange={cols.onSortChange}
        onReorder={cols.onReorder}
        control={cols.control}
        onRowActivate={(row) => {
          // 두 번 누르면 바로 수정(설정 목록 공통, list-screen.md §5.4). 읽기 관리자는 상세만.
          const device = byKey.get(row.key);
          if (device !== undefined && device.deleted_at === null && canChange) onEdit(device);
        }}
        pageSize={LIST_PAGE_SIZE}
        rows={shownRows}
        // 그 장비(device_id)의 로그 — 장비 유형이 아니다(J45). 받은 시각 기준 최근 15분.
        rowLink={(row) => (byKey.get(row.key)?.deleted_at === null ? { href: deviceLogsHref(Number(row.key)), label: '로그' } : null)}
        detailTitle={(row) => `장비 ${String(row.values['name'])}`}
        rowActions={(row) => {
          const device = byKey.get(row.key);
          if (device === undefined || !canChange) return null;
          // 삭제된 장비는 되살리는 동작이 없다 — 상태 열이 "삭제됨"을 말한다.
          if (device.deleted_at !== null) return null;
          // 수정은 행을 두 번 눌러도 열린다. 보이는 길로 `⋯`에도 둔다(list-screen.md §5.4).
          const menu: readonly RowMenuItem[] = [
            { key: 'edit', label: '수정', title: '행을 두 번 눌러도 열린다', onSelect: () => onEdit(device) },
            { key: 'tokens', label: `HTTP 토큰 ${device.tokens.length}개`, title: 'HTTP 수집 토큰 발급·폐기', onSelect: () => onTokens(device) },
            { key: 'delete', label: '삭제', danger: true, title: '저장된 로그와 검색의 장비 이름은 남는다', onSelect: () => onDelete(device) },
          ];
          return <RowActions menuLabel={`${device.name} 동작`} menu={menu} />;
        }}
        empty={
          // 검색어나 상태 거르기로 0건이 된 것과, 등록한 장비가 정말 없는 것은 다른 말이다.
          narrowed && rows.length > 0 ? (
            <EmptyState icon="search" title="조건에 맞는 장비가 없다" detail="검색어나 상태 거르기를 풀면 등록한 장비가 모두 보인다." />
          ) : (
          <EmptyState icon="hard-drive" title="등록한 장비가 없다" detail="장비를 등록하면 로그가 장비 이름으로 묶이고 장비의 로그 유형·시간대로 읽힌다.">
            {canChange && (
              <Button icon="plus" variant="secondary" onClick={onAdd}>
                장비 등록
              </Button>
            )}
          </EmptyState>
          )
        }
      />
    </Card>
  );
}

/** 미등록 출발지 표의 열. 기본 여섯 — 헤더 장비 ID·처음 수신은 숨겨 두고 열 머리 `⋮`에서 켠다. */
const UNREGISTERED_COLUMNS: readonly TableColumn[] = [
  { key: 'ip', label: '출발지 IP' },
  { key: 'hostname', label: '호스트 이름' },
  { key: 'header', label: '헤더 장비 ID', defaultHidden: true },
  { key: 'listener', label: '받은 리스너' },
  { key: 'guess', label: '짐작한 유형' },
  { key: 'events', label: '건수', numeric: true, sortBy: 'events_n' },
  { key: 'first', label: '처음 수신', defaultHidden: true },
  { key: 'last', label: '마지막 수신' },
];

function UnregisteredTable({
  sources,
  counters,
  listeners,
  types,
  canChange,
  onRegister,
}: {
  readonly sources: readonly UnregisteredSource[];
  readonly counters: { readonly total: number; readonly ingests_reporting: number; readonly ingests_expected: number; readonly evicted_total: number } | null;
  readonly listeners: readonly Listener[];
  readonly types: readonly DeviceType[];
  readonly canChange: boolean;
  readonly onRegister: (source: UnregisteredSource) => void;
}) {
  // ingest마다 모은 목록이라 일부만 올 수 있다(응답 안 한 ingest · 상한으로 잊은 출발지) — 받은 것만 거르면 틀린 답이라 열 거르기는 끈다.
  const cols = useTableColumns('unregistered-sources', UNREGISTERED_COLUMNS, { filterable: false });
  const byKey = new Map(sources.map((source) => [source.source_ip, source]));
  const partial = counters !== null && counters.ingests_reporting < counters.ingests_expected;
  return (
    <Card
      list
      span={12}
      title="미등록 출발지"
      meta={
        <>
          {formatNumber(counters?.total ?? sources.length)}곳
          {partial && ` · ingest ${counters.ingests_reporting}/${counters.ingests_expected}만 응답 — 목록이 모자랄 수 있다`}
          {counters !== null && counters.evicted_total > 0 && ` · 상한으로 잊은 출발지 ${formatNumber(counters.evicted_total)}`}
        </>
      }
      hint="등록된 장비와 맞지 않는 로그를 보낸 곳이다. 그 로그는 장비 없이(device_id = 0) 이미 저장됐다 — 등록하면 이후 로그부터 그 장비로 들어오고 지난 로그를 다시 붙이지는 않는다. 건수는 ingest가 기동한 뒤부터 센 값이다."
    >
      <DataTable
        label="미등록 출발지"
        columns={cols.columns}
        sort={cols.sort}
        onSortChange={cols.onSortChange}
        onReorder={cols.onReorder}
        control={cols.control}
        rows={sources.map((source) => ({
          key: source.source_ip,
          // 호스트 이름·헤더 ID는 장비가 보낸 적대적 입력이다. DataTable이 글자로만 그린다.
          values: {
            ip: source.source_ip,
            hostname: source.hostname ?? null,
            header: source.header_device_id ?? null,
            listener: listenerName(source.listener_id, listeners),
            guess: source.guessed_device_type_code == null ? null : deviceTypeLabel(types, source.guessed_device_type_code),
            events: formatNumber(source.event_count),
            events_n: source.event_count,
            first: formatTimestamp(source.first_seen),
            last: formatTimestamp(source.last_seen),
          },
        }))}
        rowActions={(row) => {
          const source = byKey.get(row.key);
          if (source === undefined || !canChange) return null;
          return (
            <span className="ingest-rowactions">
              <Button variant="secondary" icon="plus" ariaLabel={`${source.source_ip} 장비 등록`} onClick={() => onRegister(source)}>
                이 장비 등록
              </Button>
            </span>
          );
        }}
        empty={<EmptyState icon="shield" title="미등록 출발지가 없다" detail="들어오는 로그가 모두 등록 장비와 맞는다." />}
      />
    </Card>
  );
}

interface DevicePanelProps {
  readonly panel: PanelState;
  /** `view`·`edit`·`tokens`·`delete`의 장비. `new`면 `null`. */
  readonly device: Device | null;
  readonly devices: readonly Device[];
  readonly types: readonly DeviceType[];
  readonly receive: DeviceReceiveStatus | undefined;
  /** 이 장비의 한 줄 진단. `new`·삭제한 장비면 `null`. */
  readonly diagnosis: Diagnosis | null;
  /** 열린 리스너 안내("보낼 곳"). 못 읽었으면 `null`. */
  readonly listeners: readonly Listener[] | null;
  /** 설정 반영 확인. 못 읽었으면 `null`. */
  readonly config: ConfigRevisionSummary | null;
  readonly logTypeOptions: readonly { readonly id: string; readonly label: string }[];
  readonly logTypesUnavailable: boolean;
  readonly canChange: boolean;
  /** 폼이 처음 값과 달라졌는지 알린다. 패널을 바꾸거나 닫을 때 묻는 데 쓴다. */
  readonly onDirty: (dirty: boolean) => void;
  readonly onPanel: (next: PanelState) => void;
  readonly onClose: () => void;
  readonly onSaved: (device: Device) => void;
  readonly onTokensChanged: () => void;
  readonly onDeleted: () => void;
}

/** 장비 옆 패널. 상세(바닥) ↔ 수정, 새 장비 등록, 그 위에 한 단 쌓이는 토큰·삭제. */
function DevicePanel(props: DevicePanelProps) {
  const { panel, device } = props;
  if (panel.kind === 'new') {
    return <DeviceForm {...props} editing={null} initial={panel.draft} />;
  }
  if (device === null) return null;
  switch (panel.kind) {
    case 'view':
      return <DeviceView {...props} device={device} />;
    case 'edit':
      return <DeviceForm {...props} editing={device} initial={draftFromDevice(device)} />;
    case 'tokens':
      return <TokensPanel device={device} onChanged={props.onTokensChanged} onBack={() => props.onPanel({ kind: 'view', deviceId: device.id })} onClose={props.onClose} />;
    case 'delete':
      return <DeletePanel device={device} onDeleted={props.onDeleted} onBack={() => props.onPanel({ kind: 'view', deviceId: device.id })} onClose={props.onClose} />;
    default: {
      const unreachable: never = panel;
      throw new Error(`모르는 패널: ${JSON.stringify(unreachable)}`);
    }
  }
}

/** 읽기 상세. 바꾸는 단추(수정·토큰·삭제)는 `change` 권한이 있고 지우지 않은 장비에만 있다. */
function DeviceView({ device, types, receive, diagnosis, listeners, config, canChange, onPanel, onClose }: DevicePanelProps & { readonly device: Device }) {
  const deleted = device.deleted_at !== null;
  const stateCode = deleted ? 'deleted' : (receive?.state ?? 'unknown');
  const badge =
    stateCode === 'deleted' ? (
      <StatusBadge tone="neutral" label="삭제됨" title="저장된 로그는 남는다" />
    ) : stateCode === 'unknown' ? (
      <StatusBadge tone="neutral" label="모름" />
    ) : (
      <StatusBadge tone={RECEIVE_TONES[stateCode]} label={RECEIVE_STATE_LABELS[stateCode]} />
    );
  const list = (values: readonly string[] | undefined): string => (values ?? []).join(', ');
  const editable = canChange && !deleted;
  return (
    <Flyout
      title={device.name}
      label={`장비 상세: ${device.name}`}
      onClose={onClose}
      subhead={
        <span className="lp-actions">
          {badge}
          <span className="ds-text-muted">{deviceTypeLabel(types, device.device_type_code)}</span>
        </span>
      }
      footer={
        editable ? (
          <>
            <Button variant="danger" onClick={() => onPanel({ kind: 'delete', deviceId: device.id })}>
              삭제
            </Button>
            <Button variant="secondary" onClick={() => onPanel({ kind: 'tokens', deviceId: device.id })} title="HTTP 수집 토큰 발급·폐기">
              HTTP 토큰 {device.tokens.length}개
            </Button>
            <Button icon="pencil" onClick={() => onPanel({ kind: 'edit', deviceId: device.id })}>
              수정
            </Button>
          </>
        ) : undefined
      }
    >
      {!deleted && (
        <>
          {/* 경고·오류만 위에 한 줄로. "아직 로그 없음"·"반영 중"은 아래 "로그 확인" 단계가 같은 말을 한다(중복을 두지 않는다). */}
          {diagnosis !== null && (diagnosis.tone === 'warning' || diagnosis.tone === 'critical') && (
            <p className="devices-panel-diag">
              <DiagnosisLine diagnosis={diagnosis} onEdit={editable ? () => onPanel({ kind: 'edit', deviceId: device.id }) : undefined} />
            </p>
          )}
          <LogCheck device={device} receiving={receive?.state === 'receiving'} apply={applyState(device, config)} listeners={listeners} />
        </>
      )}
      <div className="lp-section">
        <h3 className="ds-section-title">누가 보내나 · 어떻게 알아보나</h3>
        <DetailList
          items={[
            { label: '장비 번호', value: String(device.id) },
            { label: 'site', value: String(device.site_id) },
            { label: '식별 방법', value: IDENT_MODE_LABELS[device.ident_mode] },
            { label: '출발지 IP', value: list(device.match.source_ips) },
            ...(device.ident_mode === 'hostname_first' ? [{ label: 'syslog 호스트 이름', value: list(device.match.hostnames) }] : []),
            ...(device.ident_mode === 'header_id_first' ? [{ label: '로그 헤더 장비 ID', value: list(device.match.header_ids) }] : []),
            ...(device.ident_mode === 'ip' ? [] : [{ label: '허용 출발지', value: list(device.match.allowed_sources) }]),
          ]}
        />
      </div>
      <div className="lp-section">
        <h3 className="ds-section-title">어떻게 해석하나</h3>
        <DetailList
          items={[
            { label: '로그 유형', value: device.log_type_id ?? '장비 유형 기본' },
            { label: '실제 쓰는 유형', value: device.effective_log_type_id ?? '없음 — 봉투만 읽는다' },
            { label: '시간대', value: device.timezone ?? '어플라이언스 시간대' },
          ]}
        />
      </div>
      <div className="lp-section">
        <h3 className="ds-section-title">수신 · 기록</h3>
        <DetailList
          items={[
            { label: '마지막 수신', value: receive?.last_received_at == null ? (receive?.last_received_date ?? null) : formatTimestamp(receive.last_received_at) },
            { label: 'HTTP 토큰', value: `${device.tokens.length}개` },
            { label: '리비전', value: String(device.revision) },
            { label: '등록', value: formatTimestamp(device.created_at) },
            ...(deleted ? [{ label: '삭제', value: formatTimestamp(device.deleted_at) }] : []),
          ]}
        />
      </div>
      {!canChange && <p className="ds-card__hint">읽기 관리자는 장비 설정을 볼 수만 있다.</p>}
    </Flyout>
  );
}

/**
 * 장비 등록·수정 폼(패널 안). 검사 오류와 server 거절(422 칸 위치·409 키 중복)은 **그 칸 바로 아래**에 보인다.
 * 위치를 모르는 거절만 폼 아래 ProblemView로. 취소: 수정이면 상세로, 등록이면 닫는다(변경이 있으면 묻는다).
 */
function DeviceForm({
  editing,
  initial,
  devices,
  types,
  logTypeOptions,
  logTypesUnavailable,
  onDirty,
  onPanel,
  onClose,
  onSaved,
}: DevicePanelProps & { readonly editing: Device | null; readonly initial: DeviceDraft }) {
  const [draft, setDraft] = useState(initial);
  const [tried, setTried] = useState(false);
  const [saving, setSaving] = useState(false);
  const [serverProblems, setServerProblems] = useState<readonly DraftProblem[]>([]);
  const [saveError, setSaveError] = useState<unknown>(null);
  const abort = useRef<AbortController | null>(null);
  useEffect(() => () => abort.current?.abort(), []);
  const dirty = JSON.stringify(draft) !== JSON.stringify(initial);
  useEffect(() => onDirty(dirty), [dirty, onDirty]);
  const problems = draftFieldProblems(draft, devices, editing?.id ?? null);
  const errors: Partial<Record<DeviceField, readonly string[]>> = groupByField([...(tried ? problems : []), ...serverProblems]);
  const set = (patch: Partial<DeviceDraft>): void => {
    setDraft((current) => ({ ...current, ...patch }));
    // 고친 뒤에는 지난 server 거절이 맞지 않을 수 있다. 다음 저장에서 다시 받는다.
    setServerProblems([]);
  };
  const typeDefault = types.find((type) => type.code === draft.deviceTypeCode)?.default_log_type_id ?? null;
  const cancel = (): void => (editing === null ? onClose() : onPanel({ kind: 'view', deviceId: editing.id }));

  const submit = async (): Promise<void> => {
    setTried(true);
    if (problems.length > 0 || saving) return;
    const spec: DeviceSpec = specFromDraft(draft);
    abort.current?.abort();
    const controller = new AbortController();
    abort.current = controller;
    setSaving(true);
    setSaveError(null);
    setServerProblems([]);
    try {
      const saved = editing === null ? await createDevice(spec, { signal: controller.signal }) : await updateDevice(editing.id, spec, { signal: controller.signal });
      if (!controller.signal.aborted) {
        onDirty(false);
        onSaved(saved);
      }
    } catch (cause) {
      if (controller.signal.aborted) return;
      const placed = placeProblems(cause, spec, devices);
      setServerProblems(placed.fields);
      setSaveError(placed.rest ? cause : null);
    } finally {
      if (!controller.signal.aborted) setSaving(false);
    }
  };

  return (
    <Flyout
      title={editing === null ? '장비 등록' : `장비 수정 · ${editing.name}`}
      label={editing === null ? '장비 등록' : '장비 수정'}
      onClose={onClose}
      subhead={editing === null ? undefined : <PanelCrumbs back={{ label: editing.name, onBack: cancel }} here="수정" />}
      footer={
        <>
          <Button variant="secondary" onClick={cancel}>
            취소
          </Button>
          <Button disabled={saving} onClick={() => void submit()}>
            {saving ? '저장 중…' : editing === null ? '등록' : '저장'}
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
        <h3 className="ds-section-title">누가 보내나 · 어떻게 알아보나</h3>
        <Field label="이름">
          <input className="ds-input" value={draft.name} maxLength={64} onChange={(event) => set({ name: event.target.value })} />
        </Field>
        <FieldError messages={errors.name} />
        <Field label="장비 유형">
          <select className="ds-select" value={draft.deviceTypeCode} onChange={(event) => set({ deviceTypeCode: Number(event.target.value) })}>
            {types.length === 0 && <option value={draft.deviceTypeCode}>{`유형 ${draft.deviceTypeCode}`}</option>}
            {types.map((type) => (
              <option key={type.code} value={type.code}>
                {type.display_name} ({type.name})
              </option>
            ))}
          </select>
        </Field>
        <FieldError messages={errors.deviceType} />
        <Field label="site" hint="사이트 번호(ADR-0002). 비우면 0(온프레미스 기본 사이트). 조직 대장이 생기기 전에는 번호로 적는다.">
          <input className="ds-input" inputMode="numeric" value={draft.siteText} maxLength={10} placeholder="0" onChange={(event) => set({ siteText: event.target.value })} />
        </Field>
        <FieldError messages={errors.site} />
        <Field label="식별 방법" hint="호스트 이름·헤더 장비 ID는 로그 안의 값이라 위조할 수 있다. 중계 서버·NAT 뒤 여러 장비가 한 IP로 보낼 때만 켠다(ingest-config.md §4.2).">
          <select className="ds-select" value={draft.identMode} onChange={(event) => set({ identMode: event.target.value as IdentMode })}>
            {IDENT_MODES.map((mode) => (
              <option key={mode} value={mode}>
                {IDENT_MODE_LABELS[mode]}
              </option>
            ))}
          </select>
        </Field>
        <FieldError messages={errors.identMode} />
        <Field label="출발지 IP" hint="쉼표·공백·줄바꿈으로 여럿. 한 IP는 장비 하나에만 속한다. CIDR은 받지 않는다(한 IP가 장비 하나를 가리켜야 한다).">
          <textarea className="ds-input" rows={2} value={draft.sourceIpsText} maxLength={2048} onChange={(event) => set({ sourceIpsText: event.target.value })} />
        </Field>
        <FieldError messages={errors.sourceIps} />
        {draft.identMode === 'hostname_first' && (
          <>
          <Field label="syslog 호스트 이름" hint="syslog 봉투의 HOSTNAME(RFC 3164·5424). 여럿이면 쉼표로. 대소문자를 가리지 않는다.">
            <input className="ds-input" value={draft.hostnamesText} maxLength={2048} onChange={(event) => set({ hostnamesText: event.target.value })} />
          </Field>
          <FieldError messages={errors.hostnames} />
          </>
        )}
        {draft.identMode === 'header_id_first' && (
          <>
          <Field label="로그 헤더 장비 ID" hint="장비가 로그 머리에 찍는 ID(예: 0215b3). 로그 유형이 장비 ID 칸을 지정해야 읽을 수 있다 — 그 형식이 생기기 전에는 저장만 되고 식별에 쓰이지 않는다.">
            <input className="ds-input" value={draft.headerIdsText} maxLength={2048} onChange={(event) => set({ headerIdsText: event.target.value })} />
          </Field>
          <FieldError messages={errors.headerIds} />
          </>
        )}
        {draft.identMode !== 'ip' && (
          <>
          <Field label="허용 출발지(IP·CIDR)" hint="호스트 이름·헤더 ID 식별을 이 출발지에서 온 로그에만 쓴다(위조 방지, IC-N5). 하나 이상 있어야 한다. 다른 장비와 겹쳐도 된다(중계 서버 하나 뒤 여러 장비).">
            <textarea className="ds-input" rows={2} value={draft.allowedSourcesText} maxLength={2048} onChange={(event) => set({ allowedSourcesText: event.target.value })} />
          </Field>
          <FieldError messages={errors.allowedSources} />
          </>
        )}

        <h3 className="ds-section-title">어떻게 해석하나</h3>
        <Field
          label="로그 유형"
          hint={`파서 + 매핑. 비우면 장비 유형의 기본값을 쓴다${typeDefault === null ? '(이 유형은 기본값이 없어 봉투만 읽고 본문은 원문으로 저장한다)' : `(${typeDefault})`}. 사용자 유형은 Log types에서 등록한다.`}
        >
          <select className="ds-select" value={draft.logTypeId} onChange={(event) => set({ logTypeId: event.target.value })}>
            <option value="">장비 유형 기본{typeDefault === null ? ' (없음)' : ` (${typeDefault})`}</option>
            {logTypeOptions.map((option) => (
              <option key={option.id} value={option.id}>
                {option.label}
              </option>
            ))}
            {draft.logTypeId !== '' && !logTypeOptions.some((option) => option.id === draft.logTypeId) && <option value={draft.logTypeId}>{draft.logTypeId}</option>}
          </select>
        </Field>
          <FieldError messages={errors.logType} />
        {logTypesUnavailable && <p className="ds-card__hint">사용자 로그 유형 목록을 읽지 못했다. 장비 유형 기본값만 고를 수 있다.</p>}

        <Field label="시간대" hint="시각에 시간대가 없는 형식(RFC 3164 등)을 이 시간대로 읽는다. 비우면 어플라이언스 시간대(IC-R8). IANA 이름(예: Asia/Seoul).">
          <input
            className="ds-input"
            value={draft.timezone}
            maxLength={64}
            placeholder="어플라이언스 시간대"
            list="device-timezones"
            onChange={(event) => set({ timezone: event.target.value })}
          />
        </Field>
        <FieldError messages={errors.timezone} />
        <datalist id="device-timezones">
          {COMMON_TIMEZONES.map((zone) => (
            <option key={zone} value={zone} />
          ))}
        </datalist>

        <div className="devices-configure">
          <Button variant="secondary" icon="send" disabled title="장비 커넥터(ADR-0004 logging.configure)가 생기면 쓸 수 있다">
            로그 전송 설정 적용
          </Button>
          <HelpTip label="로그 전송 설정 적용 도움말">
            장비 관리 API로 이 장비의 로그 전송 대상을 이 제품의 주소·포트로 바꾼다(ADR-0004 logging.configure). 장비 커넥터가 아직 없어 자리만 있다 — 지금은 장비 관리 화면에서 사람이 맞춘다.
          </HelpTip>
        </div>

        {tried && problems.length > 0 && (
          <p className="ds-card__hint ds-text-critical" role="status">
            고칠 칸 {problems.length}곳 — 각 칸 아래에 적었다.
          </p>
        )}
        {saveError !== null && <ProblemView error={saveError} />}
        <button type="submit" hidden tabIndex={-1} aria-hidden="true" />
      </form>
    </Flyout>
  );
}

/**
 * server 거절을 칸에 놓는다. 409 키 중복은 겹친 키의 칸, 422 등 `errors[].pointer`가 폼 칸이면 그 칸.
 * 놓지 못한 것이 있으면 `rest`(폼 아래 ProblemView로 그대로 보인다 — 요청 ID 등 원문을 잃지 않게).
 */
function placeProblems(cause: unknown, spec: DeviceSpec, devices: readonly Device[]): { readonly fields: readonly DraftProblem[]; readonly rest: boolean } {
  if (!(cause instanceof ApiError) || cause.items.length === 0) return { fields: [], rest: true };
  if (cause.problem?.type === 'urn:problem:device.registry.key-conflict') return { fields: keyConflictProblems(cause.items, spec, devices), rest: false };
  const fields: DraftProblem[] = [];
  let rest = false;
  for (const item of cause.items) {
    const field = fieldOfPointer(item.pointer);
    if (field === null) rest = true;
    else fields.push({ field, text: `${cause.problem?.title ?? '거절'}: ${item.reason}` });
  }
  return { fields, rest };
}

/**
 * HTTP 수집 토큰(IC-R17). **원문은 발급 응답에만 있다** — 이 컴포넌트의 상태(`issued`)에만 두고 이 단을 떠나면 버린다.
 * 로그·URL·저장소에 남기지 않는다(IC-N6). 장비당 활성 토큰은 2개(교체하는 동안 둘)다.
 */
function TokensPanel({ device, onChanged, onBack, onClose }: { readonly device: Device; readonly onChanged: () => void; readonly onBack: () => void; readonly onClose: () => void }) {
  const [label, setLabel] = useState('');
  const [issued, setIssued] = useState<IssuedDeviceToken | null>(null);
  const [copied, setCopied] = useState(false);
  const issue = useRequest(useCallback((signal: AbortSignal, id: number, name: string) => issueDeviceToken(id, name.length > 0 ? { label: name } : {}, { signal }), []));
  const revoke = useRequest(useCallback((signal: AbortSignal, id: number, tokenId: string) => revokeDeviceToken(id, tokenId, { signal }), []));
  const { data: issuedData, reset: resetIssue } = issue;
  // 응답을 받으면 원문을 이 컴포넌트 상태로 옮기고 요청 상태에서는 지운다 — 한 곳에만 둔다.
  useEffect(() => {
    if (issuedData !== null) {
      setIssued(issuedData);
      setCopied(false);
      setLabel('');
      resetIssue();
      onChanged();
    }
  }, [issuedData, resetIssue, onChanged]);

  const full = device.tokens.length >= DEVICE_TOKENS_MAX;
  const copy = async (token: string): Promise<void> => {
    try {
      await globalThis.navigator?.clipboard?.writeText(token);
      setCopied(true);
    } catch {
      // 클립보드 권한이 없으면 사용자가 칸을 골라 직접 복사한다. 실패를 알리기만 한다.
      setCopied(false);
    }
  };

  return (
    <Flyout
      title={`HTTP 수집 토큰 · ${device.name}`}
      label="HTTP 수집 토큰"
      onClose={onClose}
      subhead={<PanelCrumbs back={{ label: device.name, onBack }} here="HTTP 토큰" />}
      footer={
        <Button variant="secondary" onClick={onBack}>
          ‹ 상세로
        </Button>
      }
    >
      <div className="ingest-form">
        <p className="ds-card__hint">
          HTTP 수집(ingest.yaml)은 장비별 토큰이 있어야 받는다. 장비의 HTTP 송신 설정에 <code>Authorization: Bearer &lt;토큰&gt;</code>으로 넣는다. syslog(UDP·TCP) 장비에는 필요 없다.
          ingest가 새 리비전을 적용한 뒤(수 초)부터 통한다.
        </p>
        {issued !== null && (
          <div className="devices-token" role="status">
            <strong>새 토큰 — 지금만 볼 수 있다</strong>
            <p className="ds-card__hint">server는 해시만 저장한다. 이 창을 닫으면 다시 볼 수 없다. 잃어버리면 새로 발급하고 옛것을 폐기한다.</p>
            <div className="devices-token__row">
              <input className="ds-input devices-token__value" readOnly value={issued.token} aria-label="발급한 토큰 원문" onFocus={(event) => event.target.select()} />
              <Button variant="secondary" icon="copy" onClick={() => void copy(issued.token)}>
                {copied ? '복사함' : '복사'}
              </Button>
            </div>
          </div>
        )}
        <DataTable
          columns={[
            { key: 'id', label: '토큰' },
            { key: 'label', label: '이름' },
            { key: 'created', label: '발급' },
            { key: 'used', label: '마지막 사용' },
          ]}
          rows={device.tokens.map((token) => ({
            key: token.id,
            values: {
              id: token.id,
              label: token.label ?? null,
              created: formatTimestamp(token.created_at),
              used: token.last_used_at == null ? '쓴 적 없음' : formatTimestamp(token.last_used_at),
            },
          }))}
          rowActions={(row) => (
            <span className="ingest-rowactions">
              <Button variant="danger" disabled={revoke.pending} ariaLabel={`토큰 ${row.key} 폐기`} onClick={() => void revoke.run(device.id, row.key).then(onChanged)}>
                폐기
              </Button>
            </span>
          )}
          empty={<EmptyState title="활성 토큰이 없다" detail="HTTP로 보내는 장비만 토큰이 필요하다." />}
        />
        <Field label="새 토큰 이름(선택)" hint="사람이 구분하려고 붙이는 이름(예: 2026-12 교체). 비밀정보를 넣지 않는다.">
          <input className="ds-input" value={label} maxLength={64} onChange={(event) => setLabel(event.target.value)} />
        </Field>
        <div>
          <Button icon="plus" disabled={full || issue.pending} onClick={() => void issue.run(device.id, label.trim())} title={full ? `장비당 활성 토큰은 ${DEVICE_TOKENS_MAX}개까지다. 옛 토큰을 폐기한 뒤 발급한다.` : undefined}>
            {issue.pending ? '발급 중…' : '토큰 발급'}
          </Button>
        </div>
        {full && <p className="ds-card__hint">활성 토큰이 {DEVICE_TOKENS_MAX}개다. 옛 토큰을 폐기한 뒤 발급한다(교체하는 동안 둘까지).</p>}
        {issue.error !== null && <ProblemView error={issue.error} />}
        {revoke.error !== null && <ProblemView error={revoke.error} />}
      </div>
    </Flyout>
  );
}

/** 삭제 확인(패널 안 한 단). 행을 지우지 않고 "삭제됨"으로 남긴다(IC-R19). 무엇이 풀리는지 먼저 말한다. */
function DeletePanel({ device, onDeleted, onBack, onClose }: { readonly device: Device; readonly onDeleted: () => void; readonly onBack: () => void; readonly onClose: () => void }) {
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const confirm = async (): Promise<void> => {
    setPending(true);
    setError(null);
    try {
      await deleteDevice(device.id);
      onDeleted();
    } catch (cause) {
      setError(cause);
      setPending(false);
    }
  };
  return (
    <Flyout
      title={`장비 삭제 · ${device.name}`}
      label="장비 삭제"
      onClose={onClose}
      subhead={<PanelCrumbs back={{ label: device.name, onBack }} here="삭제" />}
      footer={
        <>
          <Button variant="secondary" onClick={onBack}>
            취소
          </Button>
          <Button variant="danger" disabled={pending} onClick={() => void confirm()}>
            {pending ? '삭제 중…' : '삭제'}
          </Button>
        </>
      }
    >
      <ul className="devices-problems">
        <li>장비를 &quot;삭제됨&quot;으로 남긴다. 저장된 로그와 검색 결과의 장비 이름은 그대로다.</li>
        <li>식별 키({describeMatch(device) || '없음'})가 풀린다 — 이 출발지의 이후 로그는 미등록이 된다.</li>
        <li>HTTP 토큰 {device.tokens.length}개를 모두 폐기한다.</li>
        <li>되돌릴 수 없다. 같은 키로 다시 등록하면 새 장비 번호가 된다.</li>
      </ul>
      {error !== null && <ProblemView error={error} />}
    </Flyout>
  );
}
