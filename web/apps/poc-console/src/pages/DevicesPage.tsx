/**
 * System › Devices (`/system/devices`, J10) — 관리 장비 등록. **화면 설계와 목 데이터만** 있다(백엔드 device-registry 없음).
 *
 * 연결 규칙(docs/ui/navigation.md §3, 수신 설정 명세 docs/spec/ingest-config.md): 장비(누가 보내나: 이름·장비 유형·site·식별 키·시간대) ↔
 * 로그 유형(어떻게 해석하나: 파서 + 매핑, 장비 유형이 기본값). **장비는 리스너(어디로 받나: 포트·프로토콜)에 묶이지 않는다.**
 * ingest는 호스트 이름·헤더 장비 ID(장비별로 켠 경우) → 출발지 IP 순으로 장비를 식별하고,
 * 맞는 장비가 없으면 "미등록 장비"로 센다. 이 화면의 "미등록 출발지" 표에서 "이 장비 등록"으로 이어진다.
 *
 * 페이지 틀(J8): 머리말 주 동작 = 장비 등록(플라이아웃), 도구 줄 없음(질의·기간이 없다, 규칙 6), 타일 4칸 → 표 둘.
 * 리스너 목록만 실제 API(`/api/v1/ops/listeners`)를 쓴다(미등록 출발지의 "받은 리스너" 이름 표시용). 나머지는 `devices/model.ts`의 목이고 새로 고치면 사라진다.
 */
import { useCallback, useEffect, useState } from 'react';
import { formatNumber, formatTimestamp, listListeners, type Listener } from '@web/api-client';
import {
  Button,
  Card,
  DataTable,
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
import { PageTools } from '@web/shell';
import { useRequest } from '../hooks/useRequest.ts';
import {
  DEVICE_TYPES,
  LOG_TYPE_OPTIONS,
  MOCK_DEVICES,
  MOCK_UNREGISTERED,
  deviceFromDraft,
  deviceType,
  draftFromUnregistered,
  draftProblems,
  emptyDraft,
  logTypeLabel,
  remainingUnregistered,
  wantsUnregistered,
  IDENT_MODE_LABELS,
  describeMatch,
  type DeviceDraft,
  type DeviceTypeName,
  type IdentMode,
  type ManagedDevice,
  type ReceptionStatus,
  type UnregisteredSource,
} from '../devices/model.ts';
import './listeners.css';

/** 시간대 칸의 제안 목록(입력은 자유 — IANA 이름이면 받는다). */
const COMMON_TIMEZONES = ['Asia/Seoul', 'UTC', 'Asia/Tokyo', 'America/New_York', 'Europe/London'];

const RECEPTION: Record<ReceptionStatus, { readonly tone: StatusTone; readonly label: string }> = {
  receiving: { tone: 'good', label: '수신 중' },
  silent: { tone: 'warning', label: '끊김' },
  never: { tone: 'neutral', label: '받은 적 없음' },
};

export function DevicesPage() {
  const [devices, setDevices] = useState<readonly ManagedDevice[]>(MOCK_DEVICES);
  const [unregistered, setUnregistered] = useState<readonly UnregisteredSource[]>(MOCK_UNREGISTERED);
  const [draft, setDraft] = useState<DeviceDraft | null>(null);
  const [seq, setSeq] = useState(1);
  // 화면을 열 때 한 번 읽는다. 해시가 바뀌면(같은 화면 안 링크) 화면이 다시 마운트되지 않으므로 처음 값으로 충분하다.
  const [unregisteredFirst] = useState(() => wantsUnregistered(globalThis.location?.hash ?? ''));

  const listeners = useRequest(useCallback((signal: AbortSignal) => listListeners({ signal }), []));
  useEffect(() => {
    void listeners.run();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);
  const listenerList = listeners.data?.listeners ?? [];

  const receiving = devices.filter((device) => device.status === 'receiving').length;
  const silent = devices.filter((device) => device.status !== 'receiving').length;

  const unregisteredCard = (
    <UnregisteredTable
      key="unregistered"
      sources={unregistered}
      listeners={listenerList}
      onRegister={(source) => setDraft(draftFromUnregistered(source))}
    />
  );
  const deviceCard = (
    <DeviceTable key="devices" devices={devices} onAdd={() => setDraft(emptyDraft())} />
  );

  return (
    <Page status={listeners.error !== null ? <ProblemView error={listeners.error} /> : undefined}>
      <PageTools>
        <StatusBadge
          tone="neutral"
          label="목 데이터"
          title="장비 대장 백엔드(device-registry)가 아직 없다. 등록은 이 화면에만 남고 새로 고치면 사라진다."
        />
        <Button icon="plus" onClick={() => setDraft(emptyDraft())}>
          장비 등록
        </Button>
      </PageTools>
      <section className="ds-grid ds-grid--tiles-4" aria-label="장비 요약">
        <StatTile label="등록 장비" value={formatNumber(devices.length)} />
        <StatTile label="수신 중" value={formatNumber(receiving)} />
        <StatTile
          label="끊김·받은 적 없음"
          value={formatNumber(silent)}
          tone={silent > 0 ? 'warning' : 'neutral'}
          toneLabel={silent > 0 ? '확인' : undefined}
        />
        <StatTile
          label="미등록 출발지"
          value={formatNumber(unregistered.length)}
          tone={unregistered.length > 0 ? 'warning' : 'neutral'}
          toneLabel={unregistered.length > 0 ? '등록 필요' : undefined}
        />
      </section>
      <div className="ds-g12">{unregisteredFirst ? [unregisteredCard, deviceCard] : [deviceCard, unregisteredCard]}</div>
      {draft !== null && (
        <RegisterFlyout
          initial={draft}
          devices={devices}
          onClose={() => setDraft(null)}
          onSave={(saved) => {
            const device = deviceFromDraft(saved, seq);
            setSeq(seq + 1);
            setDevices([...devices, device]);
            setUnregistered(remainingUnregistered(unregistered, device));
            setDraft(null);
          }}
        />
      )}
    </Page>
  );
}

/** 리스너 id를 사람이 읽는 이름으로. 목록에 없으면(지운 리스너, 목 id) id 그대로 둔다. */
function listenerName(id: string | null, listeners: readonly Listener[]): string | null {
  if (id === null) return null;
  const found = listeners.find((listener) => listener.id === id);
  return found === undefined ? id : `${found.name ?? found.id} (${found.protocol}/${found.port})`;
}

function DeviceTable({
  devices,
  onAdd,
}: {
  readonly devices: readonly ManagedDevice[];
  readonly onAdd: () => void;
}) {
  const byKey = new Map(devices.map((device) => [device.id, device]));
  const rows: readonly TableRow[] = devices.map((device) => ({
    key: device.id,
    values: {
      name: device.name,
      type: `${deviceType(device.deviceType).label} (${device.deviceType})`,
      site: device.site.length === 0 ? null : device.site,
      ident: IDENT_MODE_LABELS[device.identMode],
      match: describeMatch(device),
      log_type: logTypeLabel(device.logTypeId),
      timezone: device.timezone ?? '어플라이언스',
      last: device.lastReceivedAt === null ? null : formatTimestamp(device.lastReceivedAt),
    },
    detail: {
      device_id: device.id,
      name: device.name,
      device_type: device.deviceType,
      site: device.site,
      source_ips: device.sourceIps.join(', '),
      ident_mode: device.identMode,
      syslog_hostname: device.syslogHostname ?? '',
      header_device_id: device.headerDeviceId ?? '',
      allowed_sources: device.allowedSources.join(', '),
      log_type: device.logTypeId,
      timezone: device.timezone ?? '',
      logging_configure: device.canConfigureLogging ? '지원' : '지원 안 함',
    },
  }));
  return (
    <Card
      span={12}
      title="등록 장비"
      meta={`${formatNumber(devices.length)}대`}
      hint="식별: 호스트 이름·헤더 장비 ID(켠 장비만) → 출발지 IP 순(ingest-config.md §4.2). 장비는 리스너에 묶이지 않는다 — 어느 리스너로 보내도 같은 장비다."
    >
      <DataTable
        columns={[
          { key: 'name', label: '이름' },
          { key: 'type', label: '장비 유형' },
          { key: 'site', label: 'site' },
          { key: 'ident', label: '식별 방법' },
          { key: 'match', label: '식별 키' },
          { key: 'log_type', label: '로그 유형' },
          { key: 'timezone', label: '시간대' },
          { key: 'last', label: '마지막 수신' },
        ]}
        rows={rows}
        detailTitle={(row) => `장비 ${String(row.values['name'])}`}
        rowActions={(row) => {
          const device = byKey.get(row.key);
          if (device === undefined) return null;
          const status = RECEPTION[device.status];
          return (
            <span className="ingest-rowactions">
              <StatusBadge tone={status.tone} label={status.label} />
            </span>
          );
        }}
        empty={
          <EmptyState icon="hard-drive" title="등록한 장비가 없다" detail="장비를 등록하면 로그가 장비 이름으로 묶인다.">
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
  listeners,
  onRegister,
}: {
  readonly sources: readonly UnregisteredSource[];
  readonly listeners: readonly Listener[];
  readonly onRegister: (source: UnregisteredSource) => void;
}) {
  const byKey = new Map(sources.map((source) => [source.sourceIp, source]));
  return (
    <Card
      span={12}
      title="미등록 출발지"
      meta={`${formatNumber(sources.length)}곳`}
      hint="등록된 장비의 출발지 IP·헤더 장비 ID와 맞지 않는 로그를 보낸 곳이다. ingest가 미등록 장비로 센다."
    >
      <DataTable
        columns={[
          { key: 'ip', label: '출발지 IP' },
          { key: 'hostname', label: '호스트 이름' },
          { key: 'header', label: '헤더 장비 ID' },
          { key: 'listener', label: '받은 리스너' },
          { key: 'guess', label: '짐작한 유형' },
          { key: 'events', label: '건수', numeric: true },
          { key: 'last', label: '마지막 수신' },
        ]}
        rows={sources.map((source) => ({
          key: source.sourceIp,
          values: {
            ip: source.sourceIp,
            hostname: source.hostname,
            header: source.headerDeviceId,
            listener: listenerName(source.listenerId, listeners),
            guess: source.guessedType === null ? null : deviceType(source.guessedType).label,
            events: formatNumber(source.events),
            last: formatTimestamp(source.lastSeenAt),
          },
        }))}
        rowActions={(row) => {
          const source = byKey.get(row.key);
          if (source === undefined) return null;
          return (
            <span className="ingest-rowactions">
              <Button variant="secondary" icon="plus" ariaLabel={`${source.sourceIp} 장비 등록`} onClick={() => onRegister(source)}>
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

/** 장비 등록 플라이아웃(J8 규칙 8: 만들기는 오른쪽 플라이아웃). */
function RegisterFlyout({
  initial,
  devices,
  onSave,
  onClose,
}: {
  readonly initial: DeviceDraft;
  readonly devices: readonly ManagedDevice[];
  readonly onSave: (draft: DeviceDraft) => void;
  readonly onClose: () => void;
}) {
  const [draft, setDraft] = useState(initial);
  // 사용자가 로그 유형을 직접 고르기 전까지는 장비 유형이 기본값을 정한다(navigation.md §3.2).
  const [logTypeTouched, setLogTypeTouched] = useState(false);
  const [tried, setTried] = useState(false);
  const problems = draftProblems(draft, devices);
  const set = (patch: Partial<DeviceDraft>): void => setDraft((current) => ({ ...current, ...patch }));

  const submit = (): void => {
    setTried(true);
    if (problems.length === 0) onSave(draft);
  };

  return (
    <Flyout
      title="장비 등록"
      label="장비 등록"
      size="m"
      onClose={onClose}
      footer={
        <>
          <Button variant="secondary" onClick={onClose}>
            취소
          </Button>
          <Button onClick={submit}>등록</Button>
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
        <h3 className="ds-section-title">누가 보내나 · 어떻게 알아보나</h3>
        <Field label="이름">
          <input className="ds-input" value={draft.name} maxLength={64} onChange={(event) => set({ name: event.target.value })} />
        </Field>
        <Field label="장비 유형">
          <select
            className="ds-select"
            value={draft.deviceType}
            onChange={(event) => {
              const type = event.target.value as DeviceTypeName;
              set(logTypeTouched ? { deviceType: type } : { deviceType: type, logTypeId: deviceType(type).defaultLogType });
            }}
          >
            {DEVICE_TYPES.map((type) => (
              <option key={type.name} value={type.name}>
                {type.label} ({type.name})
              </option>
            ))}
          </select>
        </Field>
        <Field label="site">
          <input className="ds-input" value={draft.site} maxLength={64} onChange={(event) => set({ site: event.target.value })} />
        </Field>
        <Field label="식별 방법" hint="호스트 이름·헤더 장비 ID는 로그 안의 값이라 위조할 수 있다. 중계 서버·NAT 뒤 여러 장비가 한 IP로 보낼 때만 켠다(ingest-config.md §4.2).">
          <select className="ds-select" value={draft.identMode} onChange={(event) => set({ identMode: event.target.value as IdentMode })}>
            {(Object.keys(IDENT_MODE_LABELS) as IdentMode[]).map((mode) => (
              <option key={mode} value={mode}>
                {IDENT_MODE_LABELS[mode]}
              </option>
            ))}
          </select>
        </Field>
        <Field label="출발지 IP" hint="쉼표·공백·줄바꿈으로 여럿. 한 IP는 장비 하나에만 속한다.">
          <textarea
            className="ds-input"
            rows={2}
            value={draft.sourceIpsText}
            maxLength={2048}
            onChange={(event) => set({ sourceIpsText: event.target.value })}
          />
        </Field>
        {draft.identMode === 'hostname_first' && (
          <Field label="syslog 호스트 이름" hint="syslog 봉투의 HOSTNAME(RFC 3164·5424). 대소문자를 가리지 않는다.">
            <input
              className="ds-input"
              value={draft.syslogHostname}
              maxLength={255}
              onChange={(event) => set({ syslogHostname: event.target.value })}
            />
          </Field>
        )}
        {draft.identMode === 'header_id_first' && (
          <Field label="로그 헤더 장비 ID" hint="장비가 로그 머리에 찍는 ID(예: 0215b3). 로그 유형이 장비 ID 칸을 지정해야 읽을 수 있다.">
            <input
              className="ds-input"
              value={draft.headerDeviceId}
              maxLength={32}
              onChange={(event) => set({ headerDeviceId: event.target.value })}
            />
          </Field>
        )}
        {draft.identMode !== 'ip' && (
          <Field label="허용 출발지(IP·CIDR)" hint="호스트 이름·헤더 ID 식별을 이 출발지에서 온 로그에만 쓴다(위조 방지, IC-N5). 비우면 어디서 와도 받는다.">
            <textarea
              className="ds-input"
              rows={2}
              value={draft.allowedSourcesText}
              maxLength={2048}
              onChange={(event) => set({ allowedSourcesText: event.target.value })}
            />
          </Field>
        )}

        <h3 className="ds-section-title">어떻게 해석하나</h3>
        <Field label="로그 유형" hint="파서 + 매핑. 장비 유형을 고르면 그 유형의 기본값이 들어간다. 사용자 유형은 Log types에서 등록한다.">
          <select
            className="ds-select"
            value={draft.logTypeId}
            onChange={(event) => {
              setLogTypeTouched(true);
              set({ logTypeId: event.target.value });
            }}
          >
            {LOG_TYPE_OPTIONS.map((option) => (
              <option key={option.id} value={option.id}>
                {option.label}
              </option>
            ))}
          </select>
        </Field>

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
            장비 관리 API로 이 장비의 로그 전송 대상을 고른 리스너 주소로 바꾼다(ADR-0004 logging.configure). 장비 커넥터가 아직 없어 자리만 있다.
          </HelpTip>
        </div>

        {tried && problems.length > 0 && (
          <ul className="ds-problem devices-problems" role="alert">
            {problems.map((problem) => (
              <li key={problem}>{problem}</li>
            ))}
          </ul>
        )}
        <button type="submit" hidden tabIndex={-1} aria-hidden="true" />
      </form>
    </Flyout>
  );
}
