/**
 * System › Ingestion › Listeners (`/system/ingestion/listeners`, J10. 옛 `/ingest`) — 수신 리스너 관리.
 *
 * J10에서 부하 생성(loggen 제어) 패널을 없앴다(사용자 결정 2026-12-06). 대신 행마다 **테스트 로그 보내기**가 있다:
 * 그 리스너로만, 최대 1,000건, 100 EPS 이하(`ingestion/test-logs.ts`). 큰 부하는 System › Tools › Log generator(단독 loggen, B3)로 건다.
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
import { DEVICE_TYPES } from '../devices/model.ts';
import {
  TEST_LOGS_DEFAULTS,
  TEST_LOGS_MAX_COUNT,
  TEST_LOGS_MAX_EPS,
  sendTestLogs,
  testLogsProblem,
  type TestLogsAccepted,
  type TestLogsRequest,
} from '../ingestion/test-logs.ts';
import './listeners.css';

/** 리스너 추가 기본값. 목·실제 모두 syslog TCP가 흔하다. */
const NEW_LISTENER_DEFAULTS = { protocol: 'tcp' as ListenerProtocol, port: 1514, name: '' };

const PROTOCOLS: readonly ListenerProtocol[] = ['udp', 'tcp', 'tls', 'http'];

const LISTENER_TONES: Record<Listener['status'], StatusTone> = {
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
  const addListener = useRequest(
    useCallback(
      (signal: AbortSignal, target: { spec: ListenerSpec; instance: string | undefined }) =>
        createListener(target.spec, { signal }, target.instance),
      [],
    ),
  );
  const removeListener = useRequest(
    useCallback(
      (signal: AbortSignal, target: { id: string; instance: string | undefined }) =>
        deleteListener(target.id, { signal }, target.instance),
      [],
    ),
  );

  useEffect(() => {
    void listeners.run();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const [adding, setAdding] = useState(false);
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
        listeners.error !== null || addListener.error !== null || removeListener.error !== null ? (
          <>
            {listeners.error !== null && <ProblemView error={listeners.error} />}
            {addListener.error !== null && <ProblemView error={addListener.error} />}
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
        <Button icon="plus" onClick={() => setAdding(true)}>
          리스너 추가
        </Button>
      </PageTools>
      <div className="ds-g12">
        <ListenerPanel
          listeners={listeners.data?.listeners ?? []}
          onRemove={async (id, instance) => {
            await removeListener.run({ id, instance });
            void listeners.run();
          }}
          onAdd={() => setAdding(true)}
          onTest={setTesting}
          pending={addListener.pending || removeListener.pending}
        />
      </div>
      {adding && (
        <AddListenerFlyout
          instances={ingestInstances}
          pending={addListener.pending}
          onClose={() => setAdding(false)}
          onAdd={async (spec, instance) => {
            await addListener.run({ spec, instance });
            void listeners.run();
            setAdding(false);
          }}
        />
      )}
      {testing !== null && <TestLogsFlyout listener={testing} onClose={() => setTesting(null)} />}
    </Page>
  );
}

function ListenerPanel({
  listeners,
  onRemove,
  onAdd,
  onTest,
  pending,
}: {
  readonly listeners: readonly Listener[];
  readonly onRemove: (id: string, instance: string | undefined) => Promise<void>;
  readonly onAdd: () => void;
  /** 테스트 로그 플라이아웃을 연다. 대상은 그 행의 리스너 하나다. */
  readonly onTest: (listener: Listener) => void;
  readonly pending: boolean;
}) {
  // 같은 id가 ingest-go와 ingest-java에 함께 있을 수 있다(S4). 행은 (instance, id)로 구분한다.
  const byKey = new Map(listeners.map((listener) => [`${listener.instance ?? ''}/${listener.id}`, listener]));
  const rows: readonly TableRow[] = listeners.map((listener) => ({
    key: `${listener.instance ?? ''}/${listener.id}`,
    values: {
      id: listener.id,
      instance: listener.instance ?? null,
      name: listener.name ?? null,
      protocol: listener.protocol,
      port: listener.port,
      bind: listener.bind ?? null,
      status: listener.status,
      since: listener.since == null ? null : formatTimestamp(listener.since),
      received: formatNumber(listener.counters?.received_events_total),
      eps: formatNumber(listener.counters?.eps),
      error: listener.error ?? null,
    },
    detail: {
      id: listener.id,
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
      hint="TLS 인증서는 설정에 두고 API로 보내지 않는다. tls_profile은 이름만 받는다. 추가·중지는 PoC 전용 엔드포인트다. 테스트 로그는 받고 있는 리스너로만 보낸다."
    >
      <DataTable
        columns={[
          { key: 'id', label: 'ID' },
          { key: 'instance', label: 'instance' },
          { key: 'name', label: '이름' },
          { key: 'protocol', label: '프로토콜' },
          { key: 'port', label: '포트', numeric: true },
          { key: 'bind', label: '바인드' },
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
          const label = `${listener.instance == null ? '' : `${listener.instance} `}${listener.protocol}/${listener.port}`;
          return (
            <span className="ingest-rowactions">
              <StatusBadge tone={LISTENER_TONES[listener.status]} label={listener.status} title={listener.error ?? undefined} />
              <Button
                variant="secondary"
                icon="send"
                disabled={listener.status !== 'listening'}
                ariaLabel={`${label}로 테스트 로그 보내기`}
                onClick={() => onTest(listener)}
                title={
                  listener.status === 'listening'
                    ? `이 리스너로만 보낸다(최대 ${TEST_LOGS_MAX_COUNT.toLocaleString('ko-KR')}건, ${TEST_LOGS_MAX_EPS} EPS 이하)`
                    : '받고 있는 리스너에만 보낼 수 있다'
                }
              >
                테스트 로그
              </Button>
              <Button
                variant="danger"
                disabled={pending}
                ariaLabel={`${label} 중지`}
                onClick={() => void onRemove(listener.id, listener.instance)}
                title="중지하고 목록에서 뺀다. 이미 받은 레코드는 남는다."
              >
                중지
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

/** 리스너 추가 플라이아웃(J8: 만들기는 오른쪽 플라이아웃에서. 본문 패널에 입력 칸을 늘어놓지 않는다). */
function AddListenerFlyout({
  instances,
  pending,
  onAdd,
  onClose,
}: {
  /** ingest가 둘 이상일 때만 값이 있다. 비어 있으면 `instance`를 보내지 않는다. */
  readonly instances: readonly string[];
  readonly pending: boolean;
  readonly onAdd: (spec: ListenerSpec, instance: string | undefined) => Promise<void>;
  readonly onClose: () => void;
}) {
  const [picked, setPicked] = useState<string | null>(null);
  const target = picked !== null && instances.includes(picked) ? picked : instances[0];
  const [protocol, setProtocol] = useState<ListenerProtocol>(NEW_LISTENER_DEFAULTS.protocol);
  const [port, setPort] = useState(NEW_LISTENER_DEFAULTS.port);
  const [name, setName] = useState(NEW_LISTENER_DEFAULTS.name);
  const submit = (): void => {
    void onAdd({ protocol, port, ...(name.length > 0 ? { name } : {}) }, target);
  };
  return (
    <Flyout
      title="리스너 추가"
      label="리스너 추가"
      size="s"
      onClose={onClose}
      footer={
        <>
          <Button variant="secondary" onClick={onClose}>
            취소
          </Button>
          <Button disabled={pending} onClick={submit}>
            {pending ? '추가 중…' : '추가'}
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
        {instances.length > 0 && (
          <Field label="ingest instance">
            <select className="ds-select" value={target} onChange={(event) => setPicked(event.target.value)}>
              {instances.map((value) => (
                <option key={value} value={value}>
                  {value}
                </option>
              ))}
            </select>
          </Field>
        )}
        <Field label="이름" hint="비우면 서버가 만든다.">
          <input className="ds-input" value={name} maxLength={128} onChange={(event) => setName(event.target.value)} />
        </Field>
        <button type="submit" hidden tabIndex={-1} aria-hidden="true" />
      </form>
    </Flyout>
  );
}

/**
 * 테스트 로그 보내기 플라이아웃(J10 결정 2a). 대상은 고른 리스너 하나로 고정이다 — 호스트·포트 입력이 없다.
 * 상한은 입력 칸(min·max)과 `testLogsProblem`이 막고, 서버가 다시 막는다.
 */
function TestLogsFlyout({ listener, onClose }: { readonly listener: Listener; readonly onClose: () => void }) {
  const [count, setCount] = useState<number>(TEST_LOGS_DEFAULTS.count);
  const [eps, setEps] = useState<number>(TEST_LOGS_DEFAULTS.eps);
  const [deviceType, setDeviceType] = useState('');
  const send = useRequest(
    useCallback(
      (signal: AbortSignal, request: TestLogsRequest) => sendTestLogs(listener.id, request, { signal }, listener.instance),
      [listener.id, listener.instance],
    ),
  );
  const request: TestLogsRequest = { count, eps, ...(deviceType === '' ? {} : { device_type: deviceType }) };
  const problem = testLogsProblem(request);
  const accepted: TestLogsAccepted | null = send.data;
  const target = `${listener.instance == null ? '' : `${listener.instance} · `}${listener.name ?? listener.id} · ${listener.protocol}/${listener.port}`;
  const submit = (): void => {
    if (problem === null) void send.run(request);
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
        <Field label="로그 모양(장비 유형)" hint="비우면 서버가 리스너의 기본 유형을 쓴다.">
          <select className="ds-select" value={deviceType} onChange={(event) => setDeviceType(event.target.value)}>
            <option value="">리스너 기본</option>
            {DEVICE_TYPES.map((type) => (
              <option key={type.name} value={type.name}>
                {type.label} ({type.name})
              </option>
            ))}
          </select>
        </Field>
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
