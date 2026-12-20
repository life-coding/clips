/**
 * System › Devices (`/system/devices`, J10 → J11) — 관리 장비 등록. 장비 대장 API(device-registry.yaml, S5)에 붙는다.
 *
 * 연결 규칙(docs/ui/navigation.md §3, 수신 설정 명세 docs/spec/ingest-config.md): 장비(누가 보내나: 이름·장비 유형·site·식별 키·
 * 허용 출발지·시간대·토큰) ↔ 로그 유형(어떻게 해석하나: 장비가 고르고, 비우면 장비 유형의 기본값). **장비는 리스너에 묶이지 않는다**(§4.1).
 * ingest는 호스트 이름·헤더 장비 ID(장비별로 켠 경우, 허용 출발지 안에서만) → 출발지 IP(HTTP는 토큰) 순으로 장비를 식별하고,
 * 맞는 장비가 없으면 미등록으로 **저장하고**(`device_id = 0`) 미등록 출발지로 센다. 이 화면의 미등록 표에서 "이 장비 등록"으로 이어진다.
 *
 * 페이지 틀(J8): 머리말 주 동작 = 장비 등록(플라이아웃), 도구 줄 없음(질의·기간이 없다, 규칙 6), 타일 4칸 → 표 둘.
 * 바꾸는 요청은 server 리비전을 올리고, ingest 반영 여부는 System › Ingestion › Status의 "설정 리비전"에서 본다.
 * 수신 상태는 5초, 미등록 출발지는 10초마다 다시 읽는다(ops-metrics.yaml 권고 주기와 같다).
 */
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  ApiError,
  DEVICE_TOKENS_MAX,
  IDENT_MODES,
  createDevice,
  deleteDevice,
  formatNumber,
  formatTimestamp,
  issueDeviceToken,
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
  draftFromDevice,
  draftFromUnregistered,
  draftProblems,
  emptyDraft,
  keyConflictLines,
  specFromDraft,
  wantsUnregistered,
  type DeviceDraft,
} from '../devices/model.ts';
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

/** 열린 플라이아웃. 토큰 원문은 `issued`에만 있고 플라이아웃을 닫으면 버린다(IC-N6). */
type Panel =
  | { readonly kind: 'register'; readonly draft: DeviceDraft }
  | { readonly kind: 'edit'; readonly device: Device }
  | { readonly kind: 'tokens'; readonly deviceId: number }
  | { readonly kind: 'delete'; readonly device: Device };

export function DevicesPage() {
  const [includeDeleted, setIncludeDeleted] = useState(false);
  const [panel, setPanel] = useState<Panel | null>(null);
  // 화면을 열 때 한 번 읽는다. 해시가 바뀌면(같은 화면 안 링크) 화면이 다시 마운트되지 않으므로 처음 값으로 충분하다.
  const [unregisteredFirst] = useState(() => wantsUnregistered(globalThis.location?.hash ?? ''));

  const devices = useRequest(useCallback((signal: AbortSignal, deleted: boolean) => listDevices({ includeDeleted: deleted, limit: 1000 }, { signal }), []));
  const unregistered = useRequest(useCallback((signal: AbortSignal) => listUnregisteredSources({ limit: 1000 }, { signal }), []));
  const status = useRequest(useCallback((signal: AbortSignal) => listDeviceReceiveStatus({ limit: 1000 }, { signal }), []));
  const types = useRequest(useCallback((signal: AbortSignal) => listDeviceTypes({}, { signal }), []));
  const logTypes = useRequest(useCallback((signal: AbortSignal) => listLogTypes({ limit: 200 }, { signal }), []));
  const listeners = useRequest(useCallback((signal: AbortSignal) => listListeners({ signal }), []));

  const { run: runDevices } = devices;
  const { run: runUnregistered } = unregistered;
  const { run: runStatus } = status;
  const reloadAll = useCallback(() => {
    void runDevices(includeDeleted);
    void runUnregistered();
    void runStatus();
  }, [runDevices, runUnregistered, runStatus, includeDeleted]);

  useEffect(() => {
    void types.run();
    void logTypes.run();
    void listeners.run();
    // 참조 목록은 화면을 열 때 한 번이면 된다.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);
  useEffect(() => {
    reloadAll();
  }, [reloadAll]);
  useEffect(() => {
    const statusTimer = setInterval(() => void runStatus(), STATUS_POLL_MS);
    const sourcesTimer = setInterval(() => void runUnregistered(), UNREGISTERED_POLL_MS);
    return () => {
      clearInterval(statusTimer);
      clearInterval(sourcesTimer);
    };
  }, [runStatus, runUnregistered]);

  const deviceList = devices.data?.devices ?? [];
  const active = deviceList.filter((device) => device.deleted_at === null);
  const typeList = useMemo(() => types.data?.device_types ?? [], [types.data]);
  const statusById = new Map((status.data?.devices ?? []).map((row) => [row.device_id, row]));
  const sources = unregistered.data?.sources ?? [];
  const receiving = (status.data?.devices ?? []).filter((row) => row.state === 'receiving').length;
  const silent = (status.data?.devices ?? []).filter((row) => row.state === 'stale' || row.state === 'never').length;
  const unregisteredTotal = unregistered.data?.counters.total ?? null;
  const defaultType = typeList[0]?.code ?? 1;

  const logTypeOptions = useMemo(() => logTypeChoices(typeList, logTypes.data?.log_types ?? []), [typeList, logTypes.data]);

  const unregisteredCard = (
    <UnregisteredTable
      key="unregistered"
      sources={sources}
      counters={unregistered.data?.counters ?? null}
      listeners={listeners.data?.listeners ?? []}
      types={typeList}
      onRegister={(source) => setPanel({ kind: 'register', draft: draftFromUnregistered(source, defaultType) })}
    />
  );
  const deviceCard = (
    <DeviceTable
      key="devices"
      devices={deviceList}
      types={typeList}
      statusById={statusById}
      includeDeleted={includeDeleted}
      onIncludeDeleted={setIncludeDeleted}
      onAdd={() => setPanel({ kind: 'register', draft: emptyDraft(defaultType) })}
      onEdit={(device) => setPanel({ kind: 'edit', device })}
      onTokens={(device) => setPanel({ kind: 'tokens', deviceId: device.id })}
      onDelete={(device) => setPanel({ kind: 'delete', device })}
    />
  );
  const loadErrors = [devices.error, unregistered.error, status.error, types.error].filter((error) => error !== null);

  return (
    <Page status={loadErrors.length > 0 ? loadErrors.map((error, at) => <ProblemView key={at} error={error} />) : undefined}>
      <section className="ds-grid ds-grid--tiles-4" aria-label="장비 요약">
        <StatTile label="등록 장비" value={devices.data === null ? null : formatNumber(active.length)} />
        <StatTile label="수신 중" value={status.data === null ? null : formatNumber(receiving)} />
        <StatTile
          label="끊김·받은 적 없음"
          value={status.data === null ? null : formatNumber(silent)}
          tone={silent > 0 ? 'warning' : 'neutral'}
          toneLabel={silent > 0 ? '확인' : undefined}
        />
        <StatTile
          label="미등록 출발지"
          value={unregisteredTotal === null ? null : formatNumber(unregisteredTotal)}
          tone={unregisteredTotal !== null && unregisteredTotal > 0 ? 'warning' : 'neutral'}
          toneLabel={unregisteredTotal !== null && unregisteredTotal > 0 ? '등록 필요' : undefined}
        />
      </section>
      <div className="ds-g12">{unregisteredFirst ? [unregisteredCard, deviceCard] : [deviceCard, unregisteredCard]}</div>
      {(panel?.kind === 'register' || panel?.kind === 'edit') && (
        <DeviceFlyout
          key={panel.kind === 'edit' ? `edit-${panel.device.id}` : 'register'}
          editing={panel.kind === 'edit' ? panel.device : null}
          initial={panel.kind === 'edit' ? draftFromDevice(panel.device) : panel.draft}
          devices={active}
          types={typeList}
          logTypeOptions={logTypeOptions}
          logTypesUnavailable={logTypes.error !== null}
          onClose={() => setPanel(null)}
          onSaved={() => {
            // 등록하면 그 출발지가 미등록에서 빠진다(server가 뺀다) — 세 목록을 함께 다시 읽는다.
            reloadAll();
            setPanel(null);
          }}
        />
      )}
      {panel?.kind === 'tokens' && (
        <TokensFlyout
          device={deviceList.find((device) => device.id === panel.deviceId) ?? null}
          onChanged={() => void runDevices(includeDeleted)}
          onClose={() => setPanel(null)}
        />
      )}
      {panel?.kind === 'delete' && (
        <DeleteFlyout
          device={panel.device}
          onClose={() => setPanel(null)}
          onDeleted={() => {
            setPanel(null);
            reloadAll();
          }}
        />
      )}
    </Page>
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
  { key: 'name', label: '이름' },
  { key: 'type', label: '장비 유형' },
  { key: 'site', label: 'site', numeric: true },
  { key: 'ident', label: '식별 방법' },
  { key: 'match', label: '식별 키' },
  { key: 'log_type', label: '로그 유형' },
  { key: 'timezone', label: '시간대' },
  { key: 'last', label: '마지막 수신' },
];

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
  includeDeleted,
  onIncludeDeleted,
  onAdd,
  onEdit,
  onTokens,
  onDelete,
}: {
  readonly devices: readonly Device[];
  readonly types: readonly DeviceType[];
  readonly statusById: ReadonlyMap<number, DeviceReceiveStatus>;
  readonly includeDeleted: boolean;
  readonly onIncludeDeleted: (value: boolean) => void;
  readonly onAdd: () => void;
  readonly onEdit: (device: Device) => void;
  readonly onTokens: (device: Device) => void;
  readonly onDelete: (device: Device) => void;
}) {
  const cols = useTableColumns('devices', DEVICE_COLUMNS);
  const [filter, setFilter] = useState('');
  const byKey = new Map(devices.map((device) => [String(device.id), device]));
  const rows: readonly TableRow[] = devices.map((device) => {
    const receive = statusById.get(device.id);
    return {
      key: String(device.id),
      values: {
        state: device.deleted_at !== null ? '삭제됨' : receive === undefined ? '모름' : RECEIVE_STATE_LABELS[receive.state],
        state_code: device.deleted_at !== null ? 'deleted' : (receive?.state ?? 'unknown'),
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
      detail: {
        device_id: device.id,
        name: device.name,
        device_type_code: device.device_type_code,
        site_id: device.site_id,
        ident_mode: device.ident_mode,
        source_ips: (device.match.source_ips ?? []).join(', '),
        hostnames: (device.match.hostnames ?? []).join(', '),
        header_ids: (device.match.header_ids ?? []).join(', '),
        allowed_sources: (device.match.allowed_sources ?? []).join(', '),
        log_type_id: device.log_type_id ?? '(장비 유형 기본)',
        effective_log_type_id: device.effective_log_type_id ?? '(없음 — 봉투만 읽는다)',
        timezone: device.timezone ?? '(어플라이언스)',
        tokens: `${device.tokens.length}개`,
        revision: device.revision,
        created_at: formatTimestamp(device.created_at),
        deleted_at: device.deleted_at === null ? '' : formatTimestamp(device.deleted_at),
      },
    };
  });
  const shownRows = useMemo(
    () => rows.filter((row) => matchesFilter([row.values.name as string, row.values.type as string, row.values.match as string, row.values.log_type as string], filter)),
    [rows, filter],
  );

  return (
    <Card
      span={12}
      title="등록 장비"
      // 개수는 한 곳에서만 적는다(list-screen.md §3.2).
      meta={filter === '' ? `${formatNumber(rows.length)}대` : `${formatNumber(rows.length)}대 중 ${formatNumber(shownRows.length)}대`}
      hint="식별: 호스트 이름·헤더 장비 ID(켠 장비만, 허용 출발지 안에서) → 출발지 IP(HTTP는 토큰) 순(ingest-config.md §4.2). 장비는 리스너에 묶이지 않는다 — 어느 리스너로 보내도 같은 장비다. 삭제해도 저장된 로그와 검색의 장비 이름은 남는다."
      actions={
        <ListToolbar
          search={{ value: filter, onChange: setFilter, fields: '이름 · 장비 유형 · 식별 키 · 로그 유형', total: rows.length, shown: shownRows.length }}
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
            <Button icon="plus" onClick={onAdd}>
              장비 등록
            </Button>
          }
        />
      }
    >
      <DataTable
        columns={cols.columns}
        sort={cols.sort}
        onSortChange={cols.onSortChange}
        onReorder={cols.onReorder}
        onRowActivate={(row) => {
          const device = byKey.get(row.key);
          if (device !== undefined && device.deleted_at === null) onEdit(device);
        }}
        pageSize={LIST_PAGE_SIZE}
        rows={shownRows}
        detailTitle={(row) => `장비 ${String(row.values['name'])}`}
        rowActions={(row) => {
          const device = byKey.get(row.key);
          if (device === undefined) return null;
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
          <EmptyState icon="hard-drive" title="등록한 장비가 없다" detail="장비를 등록하면 로그가 장비 이름으로 묶이고 장비의 로그 유형·시간대로 읽힌다.">
            <Button icon="plus" variant="secondary" onClick={onAdd}>
              장비 등록
            </Button>
          </EmptyState>
        }
      />
    </Card>
  );
}

function UnregisteredTable({
  sources,
  counters,
  listeners,
  types,
  onRegister,
}: {
  readonly sources: readonly UnregisteredSource[];
  readonly counters: { readonly total: number; readonly ingests_reporting: number; readonly ingests_expected: number; readonly evicted_total: number } | null;
  readonly listeners: readonly Listener[];
  readonly types: readonly DeviceType[];
  readonly onRegister: (source: UnregisteredSource) => void;
}) {
  const byKey = new Map(sources.map((source) => [source.source_ip, source]));
  const partial = counters !== null && counters.ingests_reporting < counters.ingests_expected;
  return (
    <Card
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
        columns={[
          { key: 'ip', label: '출발지 IP' },
          { key: 'hostname', label: '호스트 이름' },
          { key: 'header', label: '헤더 장비 ID' },
          { key: 'listener', label: '받은 리스너' },
          { key: 'guess', label: '짐작한 유형' },
          { key: 'events', label: '건수', numeric: true },
          { key: 'first', label: '처음 수신' },
          { key: 'last', label: '마지막 수신' },
        ]}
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
            first: formatTimestamp(source.first_seen),
            last: formatTimestamp(source.last_seen),
          },
        }))}
        rowActions={(row) => {
          const source = byKey.get(row.key);
          if (source === undefined) return null;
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

/** 장비 등록·수정 플라이아웃(J8 규칙 8: 만들기는 오른쪽 플라이아웃). */
function DeviceFlyout({
  editing,
  initial,
  devices,
  types,
  logTypeOptions,
  logTypesUnavailable,
  onSaved,
  onClose,
}: {
  readonly editing: Device | null;
  readonly initial: DeviceDraft;
  readonly devices: readonly Device[];
  readonly types: readonly DeviceType[];
  readonly logTypeOptions: readonly { readonly id: string; readonly label: string }[];
  readonly logTypesUnavailable: boolean;
  readonly onSaved: (device: Device) => void;
  readonly onClose: () => void;
}) {
  const [draft, setDraft] = useState(initial);
  const [tried, setTried] = useState(false);
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState<{ readonly error: unknown; readonly spec: DeviceSpec } | null>(null);
  const abort = useRef<AbortController | null>(null);
  useEffect(() => () => abort.current?.abort(), []);
  const problems = draftProblems(draft, devices, editing?.id ?? null);
  const set = (patch: Partial<DeviceDraft>): void => setDraft((current) => ({ ...current, ...patch }));
  const title = editing === null ? '장비 등록' : `장비 수정 · ${editing.name}`;
  const typeDefault = types.find((type) => type.code === draft.deviceTypeCode)?.default_log_type_id ?? null;

  const submit = async (): Promise<void> => {
    setTried(true);
    if (problems.length > 0 || saving) return;
    const spec = specFromDraft(draft);
    abort.current?.abort();
    const controller = new AbortController();
    abort.current = controller;
    setSaving(true);
    setSaveError(null);
    try {
      const saved = editing === null ? await createDevice(spec, { signal: controller.signal }) : await updateDevice(editing.id, spec, { signal: controller.signal });
      if (!controller.signal.aborted) onSaved(saved);
    } catch (cause) {
      if (!controller.signal.aborted) setSaveError({ error: cause, spec });
    } finally {
      if (!controller.signal.aborted) setSaving(false);
    }
  };

  const conflict = saveError?.error instanceof ApiError && saveError.error.problem?.type === 'urn:problem:device.registry.key-conflict';

  return (
    <Flyout
      title={title}
      label={editing === null ? '장비 등록' : '장비 수정'}
      size="m"
      onClose={onClose}
      footer={
        <>
          <Button variant="secondary" onClick={onClose}>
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
        <Field label="site" hint="사이트 번호(ADR-0002). 비우면 0(온프레미스 기본 사이트). 조직 대장이 생기기 전에는 번호로 적는다.">
          <input className="ds-input" inputMode="numeric" value={draft.siteText} maxLength={10} placeholder="0" onChange={(event) => set({ siteText: event.target.value })} />
        </Field>
        <Field label="식별 방법" hint="호스트 이름·헤더 장비 ID는 로그 안의 값이라 위조할 수 있다. 중계 서버·NAT 뒤 여러 장비가 한 IP로 보낼 때만 켠다(ingest-config.md §4.2).">
          <select className="ds-select" value={draft.identMode} onChange={(event) => set({ identMode: event.target.value as IdentMode })}>
            {IDENT_MODES.map((mode) => (
              <option key={mode} value={mode}>
                {IDENT_MODE_LABELS[mode]}
              </option>
            ))}
          </select>
        </Field>
        <Field label="출발지 IP" hint="쉼표·공백·줄바꿈으로 여럿. 한 IP는 장비 하나에만 속한다. CIDR은 받지 않는다(한 IP가 장비 하나를 가리켜야 한다).">
          <textarea className="ds-input" rows={2} value={draft.sourceIpsText} maxLength={2048} onChange={(event) => set({ sourceIpsText: event.target.value })} />
        </Field>
        {draft.identMode === 'hostname_first' && (
          <Field label="syslog 호스트 이름" hint="syslog 봉투의 HOSTNAME(RFC 3164·5424). 여럿이면 쉼표로. 대소문자를 가리지 않는다.">
            <input className="ds-input" value={draft.hostnamesText} maxLength={2048} onChange={(event) => set({ hostnamesText: event.target.value })} />
          </Field>
        )}
        {draft.identMode === 'header_id_first' && (
          <Field label="로그 헤더 장비 ID" hint="장비가 로그 머리에 찍는 ID(예: 0215b3). 로그 유형이 장비 ID 칸을 지정해야 읽을 수 있다 — 그 형식이 생기기 전에는 저장만 되고 식별에 쓰이지 않는다.">
            <input className="ds-input" value={draft.headerIdsText} maxLength={2048} onChange={(event) => set({ headerIdsText: event.target.value })} />
          </Field>
        )}
        {draft.identMode !== 'ip' && (
          <Field label="허용 출발지(IP·CIDR)" hint="호스트 이름·헤더 ID 식별을 이 출발지에서 온 로그에만 쓴다(위조 방지, IC-N5). 하나 이상 있어야 한다. 다른 장비와 겹쳐도 된다(중계 서버 하나 뒤 여러 장비).">
            <textarea className="ds-input" rows={2} value={draft.allowedSourcesText} maxLength={2048} onChange={(event) => set({ allowedSourcesText: event.target.value })} />
          </Field>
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
          <ul className="ds-problem devices-problems" role="alert">
            {problems.map((problem) => (
              <li key={problem}>{problem}</li>
            ))}
          </ul>
        )}
        {saveError !== null && conflict && saveError.error instanceof ApiError && (
          <ul className="ds-problem devices-problems" role="alert">
            {keyConflictLines(saveError.error.items, saveError.spec, devices).map((line) => (
              <li key={line}>{line}</li>
            ))}
          </ul>
        )}
        {saveError !== null && !conflict && <ProblemView error={saveError.error} />}
        <button type="submit" hidden tabIndex={-1} aria-hidden="true" />
      </form>
    </Flyout>
  );
}

/**
 * HTTP 수집 토큰(IC-R17). **원문은 발급 응답에만 있다** — 이 컴포넌트의 상태(`issued`)에만 두고 닫으면 버린다.
 * 로그·URL·저장소에 남기지 않는다(IC-N6). 장비당 활성 토큰은 2개(교체하는 동안 둘)다.
 */
function TokensFlyout({ device, onChanged, onClose }: { readonly device: Device | null; readonly onChanged: () => void; readonly onClose: () => void }) {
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

  if (device === null) return null;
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
    <Flyout title={`HTTP 수집 토큰 · ${device.name}`} label="HTTP 수집 토큰" size="m" onClose={onClose} footer={<Button variant="secondary" onClick={onClose}>닫기</Button>}>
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

/** 삭제 확인. 행을 지우지 않고 "삭제됨"으로 남긴다(IC-R19). 무엇이 풀리는지 먼저 말한다. */
function DeleteFlyout({ device, onDeleted, onClose }: { readonly device: Device; readonly onDeleted: () => void; readonly onClose: () => void }) {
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
      size="s"
      onClose={onClose}
      footer={
        <>
          <Button variant="secondary" onClick={onClose}>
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
