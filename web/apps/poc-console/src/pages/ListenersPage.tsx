/**
 * System › Ingestion › Listeners (`/system/ingestion/listeners`, J10 → J11. 옛 `/ingest`) — 수신 리스너 관리.
 *
 * 리스너 = **어디로** 받나(프로토콜·바인드·포트). 장비 유형·로그 형식은 갖지 않는다(S5, ingest-config.md §4.1 — 장비가 로그 유형을 고른다).
 * S5부터 리스너는 **저장된다**(server PostgreSQL → 설정 스냅샷 → ingest): 추가·수정은 `pending`으로 시작해 ingest가 그 리비전을
 * 적용하면 `listening`(또는 `error`와 이유)이 된다. 중지는 `enabled: false` 수정, 삭제는 저장된 설정에서 뺀다.
 *
 * 행마다 **테스트 로그 보내기**(IC-R16): 그 리스너로만, 최대 1,000건, 100 EPS 이하, udp·tcp만. 큰 부하는 System › Tools › Log generator로 건다.
 * 수신 지표(EPS·장비 유형·모듈·파싱 실패)는 System › Ingestion › Status에 있다.
 *
 * 페이지 틀(J8): 머리말 동작(수신 상태 · 리스너 추가) → 도구 줄(스트림·목록 수집 상태 · 새로 고침) → 리스너 표.
 */
import { useCallback, useEffect, useState } from 'react';
import {
  COLLECT_STATUS_LABELS,
  NO_DATA,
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
} from '@web/api-client';
import {
  Button,
  Card,
  DataTable,
  EmptyState,
  Field,
  Flyout,
  Icon,
  Page,
  ProblemView,
  StatusBadge,
  type StatusTone,
  ToolbarSlot,
  type TableRow,
} from '@web/design-system';
import { PATHS, PageTools } from '@web/shell';
import { useRequest } from '../hooks/useRequest.ts';
import { usePipelineStream } from '../hooks/usePipelineStream.ts';
import { TEST_LOGS_DEFAULTS, TEST_LOGS_MAX_COUNT, TEST_LOGS_MAX_EPS, testLogsBlocked, testLogsProblem } from '../ingestion/test-logs.ts';
import './listeners.css';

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

  /** `null`이면 닫힘, `'new'`면 추가, 리스너면 그것을 수정. */
  const [editing, setEditing] = useState<Listener | 'new' | null>(null);
  const [testing, setTesting] = useState<Listener | null>(null);

  const ingestInstances = instancesOf(snapshot, 'ingest');
  const collectStatus = listeners.data?.status;

  return (
    <Page
      toolbar={
        <>
          <ToolbarSlot>
            <StatusBadge
              tone={streamState === 'live' ? 'good' : streamState === 'connecting' ? 'warning' : 'critical'}
              label={`지표 스트림: ${streamState}`}
            />
            <StatusBadge
              tone={collectStatus === undefined ? 'neutral' : isCollecting(collectStatus) ? 'good' : 'critical'}
              label={collectStatus === undefined ? '리스너 목록: 모름' : `리스너 목록: ${COLLECT_STATUS_LABELS[collectStatus]}`}
              title={collectStatus !== undefined && !isCollecting(collectStatus) ? '목록이 비어 있거나 오래된 값이다' : undefined}
            />
            <span className="ds-text-muted">{formatTimestamp(listeners.data?.collected_at)} 기준</span>
          </ToolbarSlot>
          <ToolbarSlot end>
            <Button variant="secondary" icon="refresh-cw" onClick={() => void listeners.run()}>
              새로 고침
            </Button>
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
        <Button icon="plus" onClick={() => setEditing('new')}>
          리스너 추가
        </Button>
      </PageTools>
      <div className="ds-g12">
        <ListenerPanel
          listeners={listeners.data?.listeners ?? []}
          onRemove={async (id) => {
            await removeListener.run(id);
            void listeners.run();
          }}
          onToggle={async (listener) => {
            await save.run({ id: listener.id, spec: { ...specOf(listener), enabled: listener.enabled === false } });
            void listeners.run();
          }}
          onAdd={() => setEditing('new')}
          onEdit={setEditing}
          onTest={setTesting}
          pending={save.pending || removeListener.pending}
        />
      </div>
      {editing !== null && (
        <ListenerFlyout
          editing={editing === 'new' ? null : editing}
          instances={ingestInstances}
          onClose={() => setEditing(null)}
          onSaved={() => {
            setEditing(null);
            void listeners.run();
          }}
        />
      )}
      {testing !== null && (
        <TestLogsFlyout
          listener={testing}
          deviceTypes={deviceTypes.data?.device_types ?? []}
          onSent={() => void listeners.run()}
          onClose={() => setTesting(null)}
        />
      )}
    </Page>
  );
}

function ListenerPanel({
  listeners,
  onRemove,
  onToggle,
  onAdd,
  onEdit,
  onTest,
  pending,
}: {
  readonly listeners: readonly Listener[];
  readonly onRemove: (id: string) => Promise<void>;
  /** 중지(`enabled: false`)·시작(`enabled: true`). 저장된 설정을 바꾼다. */
  readonly onToggle: (listener: Listener) => Promise<void>;
  readonly onAdd: () => void;
  readonly onEdit: (listener: Listener) => void;
  /** 테스트 로그 플라이아웃을 연다. 대상은 그 행의 리스너 하나다. */
  readonly onTest: (listener: Listener) => void;
  readonly pending: boolean;
}) {
  // S5: 리스너는 server에 저장된 하나다. 여러 ingest가 열면 `instances[]`에 ingest별 상태가 있다.
  const byKey = new Map(listeners.map((listener) => [listener.id, listener]));
  const rows: readonly TableRow[] = listeners.map((listener) => ({
    key: listener.id,
    values: {
      id: listener.id,
      name: listener.name ?? null,
      protocol: listener.protocol,
      port: listener.port,
      bind: listener.bind ?? null,
      instance: listener.instances === undefined ? null : listener.instances.map((entry) => `${entry.instance ?? entry.process}:${entry.status}`).join(', '),
      eps: formatNumber(listener.counters?.eps),
      received: formatNumber(listener.counters?.received_events_total),
      // server는 연 시각을 ingest별(`instances[].since`)로만 줄 수 있다. 맨 위 값이 없으면 가장 이른 ingest의 값을 보인다.
      since: firstSince(listener),
      error: listener.error ?? null,
    },
    detail: {
      id: listener.id,
      revision: listener.revision ?? NO_DATA,
      target_instance: listener.target_instance ?? '모든 ingest',
      tls_profile: listener.tls_profile ?? NO_DATA,
      recv_buffer_bytes: listener.recv_buffer_bytes ?? NO_DATA,
      enabled: String(listener.enabled ?? true),
      received_bytes_total: formatBytes(listener.counters?.received_bytes_total),
      bytes_per_sec: formatBytesPerSec(listener.counters?.bytes_per_sec),
      udp_dropped_total:
        listener.counters?.udp_dropped_total == null
          ? '해당 없음 (UDP 아님)'
          : formatNumber(listener.counters.udp_dropped_total),
      connections:
        listener.counters?.connections == null
          ? '해당 없음 (UDP)'
          : formatNumber(listener.counters.connections),
    },
  }));

  return (
    <Card
      span={12}
      title="수신 리스너"
      meta={`${formatNumber(listeners.length)}개`}
      hint="리스너는 포트·프로토콜만 갖는다 — 누가 보내는지(장비)와 어떻게 읽는지(로그 유형)는 System › Devices에서 정한다. 저장하면 ingest가 몇 초 안에 반영한다(적용 대기 → 수신 중). TLS 인증서는 설정에 두고 API로 보내지 않는다. tls_profile은 이름만 받는다."
    >
      <DataTable
        columns={[
          { key: 'id', label: 'ID' },
          { key: 'name', label: '이름' },
          { key: 'protocol', label: '프로토콜' },
          { key: 'port', label: '포트', numeric: true },
          { key: 'bind', label: '바인드' },
          { key: 'instance', label: 'ingest' },
          { key: 'eps', label: 'EPS', numeric: true },
          { key: 'received', label: '수신 건수', numeric: true },
          { key: 'since', label: '시작' },
          { key: 'error', label: '오류' },
        ]}
        rows={rows}
        detailTitle={(row) => `리스너 ${row.key}`}
        rowActions={(row) => {
          const listener = byKey.get(row.key);
          if (listener === undefined) return null;
          const label = `${listener.protocol}/${listener.port}`;
          const blocked = testLogsBlocked(listener);
          const stopped = listener.enabled === false;
          return (
            <span className="ingest-rowactions">
              <StatusBadge tone={LISTENER_TONES[listener.status]} label={LISTENER_STATUS_LABELS[listener.status]} title={listener.error ?? undefined} />
              <Button
                variant="secondary"
                icon="send"
                disabled={blocked !== null}
                ariaLabel={`${label}로 테스트 로그 보내기`}
                onClick={() => onTest(listener)}
                title={blocked ?? `이 리스너로만 보낸다(최대 ${TEST_LOGS_MAX_COUNT.toLocaleString('ko-KR')}건, ${TEST_LOGS_MAX_EPS} EPS 이하)`}
              >
                테스트 로그
              </Button>
              <Button variant="secondary" icon="pencil" ariaLabel={`${label} 수정`} onClick={() => onEdit(listener)}>
                수정
              </Button>
              <Button
                variant="secondary"
                icon={stopped ? 'play' : 'pause'}
                disabled={pending}
                ariaLabel={`${label} ${stopped ? '시작' : '중지'}`}
                onClick={() => void onToggle(listener)}
                title={stopped ? '다시 받는다' : '설정은 남기고 받기를 멈춘다. 이미 받은 레코드는 남는다.'}
              >
                {stopped ? '시작' : '중지'}
              </Button>
              <Button
                variant="danger"
                disabled={pending}
                ariaLabel={`${label} 삭제`}
                onClick={() => void onRemove(listener.id)}
                title="저장된 설정에서 뺀다. 이미 받은 레코드는 남는다. 잠시 멈추려면 중지를 쓴다."
              >
                삭제
              </Button>
            </span>
          );
        }}
        empty={
          <EmptyState icon="radio" title="리스너가 없다" detail="리스너를 추가하면 장비 로그를 받는다.">
            <Button icon="plus" variant="secondary" onClick={onAdd}>
              리스너 추가
            </Button>
          </EmptyState>
        }
      />
    </Card>
  );
}

/**
 * 리스너 추가·수정 플라이아웃(J8: 만들기는 오른쪽 플라이아웃에서). 장비 유형 칸이 없다 — 리스너는 문일 뿐이다(S5, §4.1).
 * 수정은 본문 전체로 바꿔 쓴다. 저장은 비동기다: 응답은 보통 `pending`이고 목록에서 `listening`으로 바뀐다.
 */
function ListenerFlyout({
  editing,
  instances,
  onSaved,
  onClose,
}: {
  readonly editing: Listener | null;
  /** ingest가 둘 이상일 때만 값이 있다. 비어 있으면 `target_instance`를 보내지 않는다. */
  readonly instances: readonly string[];
  readonly onSaved: () => void;
  readonly onClose: () => void;
}) {
  const [protocol, setProtocol] = useState<ListenerProtocol>(editing?.protocol ?? NEW_LISTENER_DEFAULTS.protocol);
  const [port, setPort] = useState(editing?.port ?? NEW_LISTENER_DEFAULTS.port);
  const [name, setName] = useState(editing?.name ?? NEW_LISTENER_DEFAULTS.name);
  const [bind, setBind] = useState(editing?.bind ?? '0.0.0.0');
  const [tlsProfile, setTlsProfile] = useState(editing?.tls_profile ?? '');
  const [target, setTarget] = useState(editing?.target_instance ?? '');
  const [enabled, setEnabled] = useState(editing?.enabled ?? true);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const problem = protocol === 'tls' && tlsProfile.trim().length === 0 ? 'tls 리스너에는 TLS 프로필 이름이 필요하다.' : null;

  const submit = async (): Promise<void> => {
    if (problem !== null || pending) return;
    const spec: ListenerSpec = {
      protocol,
      port,
      ...(name.trim().length > 0 ? { name: name.trim() } : {}),
      bind: bind.trim().length > 0 ? bind.trim() : '0.0.0.0',
      ...(protocol === 'tls' ? { tls_profile: tlsProfile.trim() } : {}),
      ...(editing?.recv_buffer_bytes == null ? {} : { recv_buffer_bytes: editing.recv_buffer_bytes }),
      ...(target === '' ? {} : { target_instance: target }),
      enabled,
    };
    setPending(true);
    setError(null);
    try {
      if (editing === null) await createListener(spec);
      else await updateListener(editing.id, spec);
      onSaved();
    } catch (cause) {
      setError(cause);
      setPending(false);
    }
  };
  return (
    <Flyout
      title={editing === null ? '리스너 추가' : `리스너 수정 · ${editing.id}`}
      label={editing === null ? '리스너 추가' : '리스너 수정'}
      size="s"
      onClose={onClose}
      footer={
        <>
          <Button variant="secondary" onClick={onClose}>
            취소
          </Button>
          <Button disabled={pending || problem !== null} onClick={() => void submit()}>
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
          <select className="ds-select" value={protocol} onChange={(event) => setProtocol(event.target.value as ListenerProtocol)}>
            {PROTOCOLS.map((value) => (
              <option key={value} value={value}>
                {value}
              </option>
            ))}
          </select>
        </Field>
        <Field label="포트">
          <input
            className="ds-input"
            type="number"
            min={1}
            max={65535}
            value={port}
            onChange={(event) => setPort(Math.min(65535, Math.max(1, Number(event.target.value) || 1)))}
          />
        </Field>
        <Field label="바인드" hint="받을 주소. 0.0.0.0은 모든 인터페이스. 없는 주소면 저장은 되지만 ingest가 열지 못해 오류가 된다.">
          <input className="ds-input" value={bind} maxLength={45} onChange={(event) => setBind(event.target.value)} />
        </Field>
        {protocol === 'tls' && (
          <Field label="TLS 프로필" hint="ingest 설정에 둔 인증서 프로필의 이름. 인증서 자체는 화면으로 보내지 않는다(단계 2에서 화면).">
            <input className="ds-input" value={tlsProfile} maxLength={64} onChange={(event) => setTlsProfile(event.target.value)} />
          </Field>
        )}
        {instances.length > 0 && (
          <Field label="ingest instance" hint="비우면 모든 ingest가 연다.">
            <select className="ds-select" value={target} onChange={(event) => setTarget(event.target.value)}>
              <option value="">모든 ingest</option>
              {instances.map((value) => (
                <option key={value} value={value}>
                  {value}
                </option>
              ))}
            </select>
          </Field>
        )}
        <Field label="이름" hint="비우면 서버가 만든다.">
          <input className="ds-input" value={name} maxLength={64} onChange={(event) => setName(event.target.value)} />
        </Field>
        <label className="devices-toggle">
          <input type="checkbox" checked={enabled} onChange={(event) => setEnabled(event.target.checked)} />
          받기(끄면 설정만 남기고 멈춘다)
        </label>
        {problem !== null && (
          <p className="ds-card__hint ds-text-critical" role="alert">
            {problem}
          </p>
        )}
        {error !== null && <ProblemView error={error} />}
        <button type="submit" hidden tabIndex={-1} aria-hidden="true" />
      </form>
    </Flyout>
  );
}

/**
 * 테스트 로그 보내기 플라이아웃(IC-R16). 대상은 고른 리스너 하나로 고정이다 — 호스트·포트 입력이 없다.
 * 상한은 입력 칸(min·max)과 `testLogsProblem`이 막고, server가 다시 막는다.
 */
function TestLogsFlyout({
  listener,
  deviceTypes,
  onSent,
  onClose,
}: {
  readonly listener: Listener;
  readonly deviceTypes: readonly DeviceType[];
  readonly onSent: () => void;
  readonly onClose: () => void;
}) {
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
  const submit = (): void => {
    if (problem === null) void send.run(request).then(onSent);
  };

  return (
    <Flyout
      title="테스트 로그 보내기"
      label="테스트 로그 보내기"
      size="s"
      onClose={onClose}
      footer={
        <>
          <Button variant="secondary" onClick={onClose}>
            닫기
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
        <Field label="대상 리스너" hint="이 리스너로만 보낸다. 다른 주소로는 보낼 수 없다 — 큰 부하는 System › Tools의 Log generator로 건다.">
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
        {problem !== null && (
          <p className="ds-card__hint ds-text-critical" role="alert">
            {problem}
          </p>
        )}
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
