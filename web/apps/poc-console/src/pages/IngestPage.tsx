/**
 * 화면 4. 수신 설정과 부하 (`/ingest`) — J1 산출물 §화면 4.
 *
 * **부하를 걸고 바로 옆 화면에서 결과를 보는 것**이 이 콘솔의 핵심 사용 방식이다. 그래서
 * 부하를 걸면 모니터링 화면으로 바로 넘어갈 수 있게 해 두었고, 이 화면에도 현재 EPS와
 * 단계별 처리율을 함께 띄운다.
 *
 * 장비 매핑에 관한 한계: **v0 명세에는 "출발지 IP → 장비·모듈 인식 결과" 목록이 없다.**
 * `/api/v1/ops/pipeline`의 `ingest`에는 장비 종류·모듈별 **집계**와 미등록 장비 **개수**만
 * 있다. 그래서 이 화면은 명세에 있는 것만 보여주고, 필요한 엔드포인트는 결과 절에서
 * F4에 제안했다. 명세에 없는 필드를 화면이 요구하게 만들지 않는다 (J1 완료 기준).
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
  getLoadgenState,
  instancesOf,
  isCollecting,
  listListeners,
  setLoadgenState,
  type Listener,
  type ListenerProtocol,
  type ListenerSpec,
  type LoadgenCommand,
  type LoadgenState,
  type PipelineSnapshot,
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
  PipelineFlow,
  ProblemView,
  StatTile,
  StatusBadge,
  type StatusTone,
  ToolbarSlot,
  type TableRow,
} from '@web/design-system';
import { PageTools } from '@web/shell';
import { useRequest } from '../hooks/useRequest.ts';
import { usePipelineStream } from '../hooks/usePipelineStream.ts';
import './ingest.css';

/** 리스너 추가 기본값. 목·실제 모두 syslog TCP가 흔하다. */
const NEW_LISTENER_DEFAULTS = { protocol: 'tcp' as ListenerProtocol, port: 1514, name: '' };

const PROTOCOLS: readonly ListenerProtocol[] = ['udp', 'tcp', 'tls', 'http'];

/** 부하 생성 기본 구성. 모듈 코드는 A 흐름의 PoC 대상 모듈이다. */
const DEFAULT_LOADGEN = {
  targetEps: 20_000,
  durationSeconds: 60,
  modules: '101:3, 102:1',
  targetHost: '127.0.0.1',
  targetPort: 514,
  targetProtocol: 'udp' as ListenerProtocol,
};

const LOADGEN_TONES: Record<LoadgenState['state'], StatusTone> = {
  stopped: 'neutral',
  running: 'good',
  finishing: 'warning',
  error: 'critical',
  unavailable: 'critical',
};

const LOADGEN_LABELS: Record<LoadgenState['state'], string> = {
  stopped: '멈춤',
  running: '생성 중',
  finishing: '마무리 중',
  error: '실패',
  unavailable: '생성기에 닿을 수 없음',
};

const LISTENER_TONES: Record<Listener['status'], StatusTone> = {
  listening: 'good',
  starting: 'warning',
  stopped: 'neutral',
  error: 'critical',
};

/** `101:3, 102:1` 형식을 `LoadgenModule[]`로 바꾼다. */
function parseModules(text: string): LoadgenCommand['modules'] {
  const modules = text
    .split(',')
    .map((part) => part.trim())
    .filter((part) => part.length > 0)
    .map((part) => {
      const [idText, weightText] = part.split(':');
      const moduleId = Number(idText);
      const weight = weightText === undefined ? 1 : Number(weightText);
      if (!Number.isInteger(moduleId) || moduleId < 0) {
        throw new Error(`모듈 코드가 정수가 아니다: ${part}`);
      }
      if (!Number.isFinite(weight) || weight <= 0) {
        throw new Error(`비율은 0보다 커야 한다: ${part}`);
      }
      return { module_id: moduleId, weight };
    });
  if (modules.length === 0) throw new Error('모듈 구성이 비었다. `101:3, 102:1` 처럼 적는다.');
  return modules;
}

export function IngestPage() {
  const { snapshot, state: streamState } = usePipelineStream();

  const listeners = useRequest(
    useCallback((signal: AbortSignal) => listListeners({ signal }), []),
  );
  const loadgen = useRequest(
    useCallback((signal: AbortSignal) => getLoadgenState({ signal }), []),
  );
  const command = useRequest(
    useCallback(
      (signal: AbortSignal, body: LoadgenCommand) => setLoadgenState(body, { signal }),
      [],
    ),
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
    void loadgen.run();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // 생성기 상태는 1초 주기 지표와 별개 엔드포인트다. 화면이 열려 있는 동안 주기적으로 받는다.
  useEffect(() => {
    const timer = setInterval(() => void loadgen.run(), 2000);
    // 타이머를 반드시 해제한다. 화면을 떠난 뒤에도 돌면 요청이 쌓인다.
    return () => clearInterval(timer);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const refreshAll = useCallback(() => {
    void listeners.run();
    void loadgen.run();
  }, [listeners, loadgen]);

  // 명령을 보낸 뒤에는 목록과 상태를 다시 읽는다.
  const sendCommand = useCallback(
    async (body: LoadgenCommand) => {
      await command.run(body);
      refreshAll();
    },
    [command, refreshAll],
  );

  const current = command.data ?? loadgen.data;
  const [adding, setAdding] = useState(false);

  const ingestInstances = instancesOf(snapshot, 'ingest');
  const collectStatus = listeners.data?.status;

  // 페이지 틀(J8): 머리말 동작(리스너 추가) → 도구 줄(스트림·목록 수집 상태) → 12열 본문.
  // 위 줄은 부하 제어 | 단계도, 아래 줄은 리스너 | 장비 매핑. 1600 아래에서는 한 줄씩.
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
            <Button variant="secondary" icon="refresh-cw" onClick={refreshAll}>
              새로 고침
            </Button>
          </ToolbarSlot>
        </>
      }
      status={
        loadgen.error !== null ||
        command.error !== null ||
        listeners.error !== null ||
        addListener.error !== null ||
        removeListener.error !== null ? (
          <>
            {loadgen.error !== null && <ProblemView error={loadgen.error} />}
            {command.error !== null && <ProblemView error={command.error} />}
            {listeners.error !== null && <ProblemView error={listeners.error} />}
            {addListener.error !== null && <ProblemView error={addListener.error} />}
            {removeListener.error !== null && <ProblemView error={removeListener.error} />}
          </>
        ) : undefined
      }
    >
      <PageTools>
        <a className="ds-button ds-button--empty" href="#/monitor">
          <Icon name="activity" size="sm" />
          모니터링에서 보기
        </a>
        <Button icon="plus" onClick={() => setAdding(true)}>
          리스너 추가
        </Button>
      </PageTools>
      <div className="ds-g12">
        <LoadgenPanel state={current} pending={command.pending} onSend={sendCommand} snapshot={snapshot} />
        <Card span={5} spanMd={12} title="부하가 파이프라인에 들어가는 모습" unit="events/s">
          <PipelineFlow snapshot={snapshot} />
        </Card>
        <ListenerPanel
          listeners={listeners.data?.listeners ?? []}
          onRemove={async (id, instance) => {
            await removeListener.run({ id, instance });
            void listeners.run();
          }}
          onAdd={() => setAdding(true)}
          pending={addListener.pending || removeListener.pending}
        />
        <DeviceMappingPanel snapshot={snapshot} />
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
    </Page>
  );
}

function LoadgenPanel({
  state,
  pending,
  onSend,
  snapshot,
}: {
  readonly state: LoadgenState | null;
  readonly pending: boolean;
  readonly onSend: (body: LoadgenCommand) => Promise<void>;
  readonly snapshot: PipelineSnapshot | null;
}) {
  const [targetEps, setTargetEps] = useState(DEFAULT_LOADGEN.targetEps);
  const [duration, setDuration] = useState<number | ''>(DEFAULT_LOADGEN.durationSeconds);
  const [modules, setModules] = useState(DEFAULT_LOADGEN.modules);
  const [host, setHost] = useState(DEFAULT_LOADGEN.targetHost);
  const [port, setPort] = useState(DEFAULT_LOADGEN.targetPort);
  const [protocol, setProtocol] = useState<ListenerProtocol>(DEFAULT_LOADGEN.targetProtocol);
  const [formError, setFormError] = useState<string | null>(null);

  const running = state?.state === 'running' || state?.state === 'finishing';
  const recvEps = snapshot?.stages?.find((entry) => entry.stage === 'recv')?.eps ?? null;

  const send = (action: LoadgenCommand['action']): void => {
    if (action === 'stop') {
      setFormError(null);
      void onSend({ action: 'stop' });
      return;
    }
    try {
      const parsed = parseModules(modules);
      setFormError(null);
      void onSend({
        action,
        target_eps: targetEps,
        modules: parsed,
        target: { protocol, host, port },
        ...(duration === '' ? {} : { duration_seconds: duration }),
      });
    } catch (cause) {
      setFormError(cause instanceof Error ? cause.message : String(cause));
    }
  };

  return (
    <Card
      span={7}
      title="부하 생성 (loggen 제어)"
      hint="PoC 전용 엔드포인트다. 돌고 있을 때 시작하면 설정만 바뀌고, 중지는 여러 번 눌러도 결과가 같다."
      actions={
        <StatusBadge
          tone={state === null ? 'neutral' : LOADGEN_TONES[state.state]}
          label={state === null ? '상태 모름' : LOADGEN_LABELS[state.state]}
          title={state?.error ?? undefined}
        />
      }
    >
      <div
        className="ds-grid ds-grid--tiles-3"
      >
        <StatTile
          label="목표 EPS"
          value={state?.target_eps == null ? null : formatNumber(state.target_eps)}
        />
        <StatTile
          label="실제 생성 EPS"
          value={state?.actual_eps == null ? null : formatNumber(state.actual_eps)}
        />
        <StatTile
          label="수신 단계 EPS"
          value={recvEps == null ? null : formatNumber(recvEps)}
        />
        <StatTile
          label="생성 누적"
          value={state?.generated_events_total == null ? null : formatNumber(state.generated_events_total)}
          hint={`${formatBytes(state?.generated_bytes_total)} · 전송 오류 ${formatNumber(state?.send_errors_total)}`}
        />
        <StatTile
          label="경과"
          value={state?.elapsed_seconds == null ? null : `${formatNumber(state.elapsed_seconds)}초`}
          hint={
            state?.duration_seconds == null
              ? 'stop까지 계속'
              : `${formatNumber(state.duration_seconds)}초까지`
          }
        />
        <StatTile
          label="시작 시각"
          value={state?.started_at == null ? null : formatTimestamp(state.started_at)}
        />
      </div>

      <div className="ds-row ds-stack-gap">
        <Field label="목표 EPS">
          <input
            className="ds-input"
            type="number"
            min={0}
            value={targetEps}
            onChange={(event) => setTargetEps(Math.max(0, Number(event.target.value) || 0))}
          />
        </Field>
        <Field label="지속 시간(초)" hint="비우면 중지할 때까지 계속한다.">
          <input
            className="ds-input"
            type="number"
            min={1}
            value={duration}
            onChange={(event) =>
              setDuration(event.target.value === '' ? '' : Math.max(1, Number(event.target.value)))
            }
          />
        </Field>
        <Field label="모듈 구성" hint="`모듈코드:비율`을 쉼표로 잇는다(예: 101:3, 102:1).">
          <input
            className="ds-input"
            value={modules}
            onChange={(event) => setModules(event.target.value)}
            style={{ minWidth: 180 }}
          />
        </Field>
        <Field label="대상 프로토콜">
          <select
            className="ds-select"
            value={protocol}
            onChange={(event) => setProtocol(event.target.value as ListenerProtocol)}
          >
            {PROTOCOLS.map((value) => (
              <option key={value} value={value}>
                {value}
              </option>
            ))}
          </select>
        </Field>
        <Field label="대상 호스트">
          <input
            className="ds-input"
            value={host}
            onChange={(event) => setHost(event.target.value)}
          />
        </Field>
        <Field label="대상 포트">
          <input
            className="ds-input"
            type="number"
            min={1}
            max={65535}
            value={port}
            onChange={(event) => setPort(Number(event.target.value) || 1)}
          />
        </Field>
      </div>

      <div className="ds-row ds-stack-gap">
        <Button onClick={() => send('start')} disabled={pending}>
          {running ? '설정으로 다시 시작' : '시작'}
        </Button>
        <Button variant="secondary" onClick={() => send('update')} disabled={pending || !running}>
          돌면서 바꾸기
        </Button>
        <Button variant="danger" onClick={() => send('stop')} disabled={pending}>
          정지
        </Button>
      </div>

      {formError !== null && (
        <p className="ds-card__hint ds-text-critical">
          {formError}
        </p>
      )}
      {state?.error != null && (
        <p className="ds-card__hint ds-text-critical">
          {state.error}
        </p>
      )}
    </Card>
  );
}

function ListenerPanel({
  listeners,
  onRemove,
  onAdd,
  pending,
}: {
  readonly listeners: readonly Listener[];
  readonly onRemove: (id: string, instance: string | undefined) => Promise<void>;
  readonly onAdd: () => void;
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
      span={7}
      title="수신 리스너"
      meta={`${formatNumber(listeners.length)}개`}
      hint="TLS 인증서는 설정에 두고 API로 보내지 않는다. tls_profile은 이름만 받는다. 추가·중지는 PoC 전용 엔드포인트다."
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

function DeviceMappingPanel({ snapshot }: { readonly snapshot: PipelineSnapshot | null }) {
  const ingest = snapshot?.ingest;

  return (
    <Card
      span={5}
      spanMd={12}
      title="장비 매핑"
      hint="v0 명세에는 출발지 IP별 인식 결과와 격리 목록 조회가 없어 집계와 개수만 보인다(J1 결과 절의 F4 변경 제안)."
    >
      <div
        className="ds-grid ds-grid--tiles-4"
      >
        <StatTile
          label="미등록 장비 수"
          value={formatNumber(ingest?.unregistered_devices)}
        />
        <StatTile
          label="격리 건수(누적)"
          value={formatNumber(ingest?.quarantined_events_total)}
        />
        <StatTile label="파싱 실패(누적)" value={formatNumber(ingest?.parse_failed_total)} />
        <StatTile label="일부만 매핑(누적)" value={formatNumber(ingest?.parse_partial_total)} />
      </div>

      <h3 className="ds-section-title">
        인식된 장비 종류 × 모듈 (상위 {ingest?.top_n_limit ?? NO_DATA}개)
      </h3>
      <DataTable
        columns={[
          { key: 'kind', label: '분류' },
          { key: 'code', label: '코드', numeric: true },
          { key: 'label', label: '라벨' },
          { key: 'eps', label: 'EPS', numeric: true },
          { key: 'events_total', label: '누적', numeric: true },
        ]}
        rows={[
          ...(ingest?.by_device_type ?? []).map((entry) => ({
            key: `device-${entry.device_type}`,
            values: {
              kind: '장비 종류',
              code: entry.device_type,
              // 라벨은 코드값 사전에서 온다. 없으면 null이고, 코드로만 식별한다.
              label: entry.label,
              eps: formatNumber(entry.eps),
              events_total: formatNumber(entry.events_total),
            },
          })),
          ...(ingest?.by_module ?? []).map((entry) => ({
            key: `module-${entry.module_id}`,
            values: {
              kind: '모듈',
              code: entry.module_id,
              label: entry.label,
              eps: formatNumber(entry.eps),
              events_total: formatNumber(entry.events_total),
            },
          })),
        ]}
        empty={<EmptyState title="분포 지표 없음" detail="ingest 프로세스의 수집 상태를 확인한다." />}
      />
    </Card>
  );
}
