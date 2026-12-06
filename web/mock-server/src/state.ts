/**
 * 목 서버의 상태 (리스너, 부하 생성, 파이프라인 시뮬레이터, 로그 저장소).
 *
 * 전역 가변 상태를 만들지 않는다 (docs/coding-rules.md §2-7). 상태는 이 클래스 안에 있고
 * 서버 생성 시 주입한다.
 */
import type { OpsMetricsComponents } from '@web/api-client';
import {
  DEFAULT_STORE_OPTIONS,
  buildEvents,
  type MockEvent,
} from './log-store.ts';
import { PipelineSimulator, SNAPSHOT_WINDOW_SECONDS, type PipelineInput } from './pipeline.ts';
import { badRequest, conflict, loadgenUnavailable, notFound } from './problems.ts';

type Listener = OpsMetricsComponents['schemas']['Listener'];
type ListenerSpec = OpsMetricsComponents['schemas']['ListenerSpec'];
type ListenerProtocol = OpsMetricsComponents['schemas']['ListenerProtocol'];
type ListenerCounters = OpsMetricsComponents['schemas']['ListenerCounters'];
type LoadgenState = OpsMetricsComponents['schemas']['LoadgenState'];
type LoadgenCommand = OpsMetricsComponents['schemas']['LoadgenCommand'];
type LoadgenModule = OpsMetricsComponents['schemas']['LoadgenModule'];
type LoadgenTarget = OpsMetricsComponents['schemas']['LoadgenTarget'];
type CollectStatus = OpsMetricsComponents['schemas']['CollectStatus'];
type PipelineSnapshot = OpsMetricsComponents['schemas']['PipelineSnapshot'];

/** 생성기가 실제로 낼 수 있는 상한(EPS). 목표가 이보다 크면 actual_eps가 못 따라간다. */
const LOADGEN_MAX_EPS = 120_000;

/** 생성기 가동률. 목표에 100% 도달하지 않는 것이 실제에 가깝다. */
const LOADGEN_EFFICIENCY = 0.96;

/** 리스너 ID 패턴. ops-metrics.yaml의 `Listener.id`와 같다. */
const LISTENER_ID_PATTERN = /^[a-z0-9][a-z0-9_-]{0,63}$/;

const PROTOCOLS: readonly ListenerProtocol[] = ['udp', 'tcp', 'tls', 'http'];

export interface MockScenario {
  /** 특정 프로세스의 수집 상태를 강제한다. 화면의 "데이터 없음"을 확인할 때 쓴다. */
  readonly processStatusOverrides: Readonly<Record<string, CollectStatus>>;
  /**
   * ingest를 여러 개 띄운 구성(S4, 예: `['go', 'java']`). 비우면 ingest 하나이고 행에 `instance`가 없다.
   * 둘 이상이면 리스너 API가 `instance` 질의 인자를 요구한다(ops-metrics.yaml `ListenerInstance`).
   */
  readonly ingestInstances?: readonly string[];
}

export const DEFAULT_SCENARIO: MockScenario = { processStatusOverrides: {} };

/** 리스너를 가진 프로세스. 리스너 API의 행에 server가 채우는 값이다(S4). */
const LISTENER_PROCESS = 'ingest';

interface ListenerRecord {
  readonly listener: Listener;
  /** 리스너를 가진 ingest의 instance. ingest가 하나면 없다. */
  readonly instance: string | undefined;
  /** 이 리스너가 받은 누적 건수. 전체 수신량을 리스너 수로 나눠 배분한다. */
  readonly share: number;
}

export class MockState {
  readonly events: readonly MockEvent[];
  private readonly scenario: MockScenario;
  private readonly simulator: PipelineSimulator;
  private readonly listeners = new Map<string, ListenerRecord>();
  private loadgen: LoadgenState;
  private loadgenStartedAtMs: number | null = null;
  private lastModules: readonly LoadgenModule[] = [];
  private lastTarget: LoadgenTarget | null = null;
  private generatedEvents = 0;
  private generatedBytes = 0;
  private nextListenerSeq = 1;
  private readonly ingestInstances: readonly string[];

  constructor(scenario: MockScenario = DEFAULT_SCENARIO, nowMs: number = Date.now()) {
    this.scenario = scenario;
    // instance가 하나뿐이면 생략하는 것이 규칙 1이다. 둘 이상일 때만 구분한다.
    const instances = scenario.ingestInstances ?? [];
    this.ingestInstances = instances.length > 1 ? [...instances] : [];
    this.events = buildEvents({ ...DEFAULT_STORE_OPTIONS, nowMs });
    this.simulator = new PipelineSimulator(nowMs);
    this.loadgen = { state: 'stopped' };

    // 기본 리스너. deploy/compose의 PoC 구성을 흉내 낸다.
    // ingest가 여럿이면 차례로 나눠 맡긴다.
    const owner = (at: number): string | undefined => this.ingestInstances[at % this.ingestInstances.length];
    this.addListenerInternal({ name: 'syslog-udp', protocol: 'udp', port: 514, bind: '0.0.0.0', enabled: true }, nowMs, 0.7, owner(0));
    this.addListenerInternal({ name: 'syslog-tcp', protocol: 'tcp', port: 601, bind: '0.0.0.0', enabled: true }, nowMs, 0.2, owner(1));
    this.addListenerInternal({ name: 'ocsf-http', protocol: 'http', port: 8081, bind: '0.0.0.0', enabled: true }, nowMs, 0.1, owner(2));
  }

  // --- 리스너 ---------------------------------------------------------------

  listListeners(nowMs: number): readonly Listener[] {
    return [...this.listeners.values()].map((record) =>
      this.withCounters(record, nowMs),
    );
  }

  getListener(id: string, nowMs: number, instance?: string): Listener {
    const owner = this.resolveIngest(instance, false);
    const record = this.listeners.get(id);
    if (!record || (owner !== undefined && record.instance !== owner)) throw notFound(`리스너 ${id}가 없다.`);
    return this.withCounters(record, nowMs);
  }

  /**
   * 리스너를 다룰 ingest를 고른다 (ops-metrics.yaml `createListener` "대상 ingest 고르기").
   *
   * @param required 둘 이상인데 생략하면 거절할지. 추가는 대상을 정해야 하므로 `true`다.
   * @throws HttpProblem 수집하지 않는 이름이거나, 필요한데 생략했으면 `400`.
   */
  private resolveIngest(instance: string | undefined, required: boolean): string | undefined {
    if (instance === undefined) {
      if (required && this.ingestInstances.length > 1) {
        throw badRequest(
          `ingest가 둘 이상이다(${this.ingestInstances.join(', ')}). instance 질의 인자로 고른다.`,
        );
      }
      return undefined;
    }
    if (instance.length === 0 || instance.length > 64) throw badRequest('instance는 1~64자다.');
    if (!this.ingestInstances.includes(instance)) {
      // 입력을 그대로 되돌리지 않는다. 길이는 위에서 막았다.
      throw badRequest(`수집하지 않는 instance다: ${instance}`);
    }
    return instance;
  }

  /** @throws HttpProblem 같은 protocol·port 조합이 이미 있으면 `listener-port-in-use`. */
  createListener(spec: unknown, nowMs: number, instance?: string): Listener {
    const parsed = readListenerSpec(spec);
    const owner = this.resolveIngest(instance, true) ?? this.ingestInstances[0];
    for (const record of this.listeners.values()) {
      if (
        record.listener.protocol === parsed.protocol &&
        record.listener.port === parsed.port
      ) {
        throw conflict(
          'urn:problem:data.ops.listener-port-in-use',
          '그 포트에 이미 리스너가 있다',
          `${parsed.protocol}/${parsed.port}는 ${record.listener.id}가 쓰고 있다.`,
        );
      }
    }
    const id = this.addListenerInternal(parsed, nowMs, 0.05, owner);
    return this.getListener(id, nowMs);
  }

  /** 멱등이다. 없는 리스너를 지워도 오류가 아니다 (ops-metrics.yaml deleteListener). */
  deleteListener(id: string, instance?: string): void {
    const owner = this.resolveIngest(instance, false);
    const record = this.listeners.get(id);
    if (record && (owner === undefined || record.instance === owner)) this.listeners.delete(id);
  }

  /**
   * 테스트 로그 보내기(J10 결정 2a, **명세 없는 초안** — docs/plan/tasks/J10.md 남은 문제 1).
   *
   * 대상은 경로의 리스너 하나다. 호스트·포트를 받지 않는다 — 콘솔에서 아무 곳으로나 보내는 길을 만들지 않는다.
   * 상한(1,000건·100 EPS)은 화면도 막지만 서버 쪽이 다시 막아야 한다(coding-rules §3.3). 목은 받기만 하고 실제로 보내지 않는다.
   *
   * @throws HttpProblem 리스너가 없으면 `404`, 본문이 상한·형식을 벗어나면 `400`.
   */
  sendTestLogs(id: string, body: unknown, nowMs: number, instance?: string): TestLogsAccepted {
    this.getListener(id, nowMs, instance);
    const parsed = readTestLogsRequest(body);
    return {
      listener_id: id,
      count: parsed.count,
      eps: parsed.eps,
      estimated_seconds: Math.ceil(parsed.count / parsed.eps),
      ...(parsed.device_type === undefined ? {} : { device_type: parsed.device_type }),
    };
  }

  private addListenerInternal(
    spec: ListenerSpec,
    nowMs: number,
    share: number,
    instance: string | undefined,
  ): string {
    const id = `l-${spec.protocol}-${spec.port}-${this.nextListenerSeq}`;
    this.nextListenerSeq += 1;
    if (!LISTENER_ID_PATTERN.test(id)) {
      // 명세의 id 패턴을 깨는 값을 만들면 목이 명세를 어기는 것이다. 즉시 드러나게 둔다.
      throw badRequest(`만들어진 리스너 id가 명세 패턴을 벗어났다: ${id}`);
    }
    this.listeners.set(id, {
      share,
      instance,
      listener: {
        ...spec,
        id,
        // server가 채우는 칸(S4). ingest가 하나면 instance를 생략한다.
        process: LISTENER_PROCESS,
        ...(instance === undefined ? {} : { instance }),
        status: spec.enabled === false ? 'stopped' : 'listening',
        error: null,
        since: new Date(nowMs).toISOString(),
      },
    });
    return id;
  }

  private withCounters(record: ListenerRecord, nowMs: number): Listener {
    const counters = this.listenerCounters(record, nowMs);
    return { ...record.listener, counters };
  }

  private listenerCounters(record: ListenerRecord, _nowMs: number): ListenerCounters {
    const { listener, share } = record;
    const running = listener.status === 'listening';
    const eps = running ? this.currentEps() * share : 0;
    const total = Math.round(this.generatedEvents * share);
    return {
      id: listener.id,
      process: LISTENER_PROCESS,
      ...(record.instance === undefined ? {} : { instance: record.instance }),
      protocol: listener.protocol,
      port: listener.port,
      received_events_total: total,
      received_bytes_total: Math.round(this.generatedBytes * share),
      eps: Number(eps.toFixed(1)),
      bytes_per_sec: Number((eps * 420).toFixed(1)),
      // UDP가 아닌 리스너는 해당 없음이므로 null이다. 수집 실패와 다르다.
      udp_dropped_total: listener.protocol === 'udp' ? Math.round(total * 0.00008) : null,
      connections: listener.protocol === 'udp' ? null : running ? 24 : 0,
    };
  }

  // --- 부하 생성 ------------------------------------------------------------

  loadgenState(nowMs: number): LoadgenState {
    if (this.loadgen.state !== 'running' && this.loadgen.state !== 'finishing') {
      return this.loadgen;
    }
    const elapsed = this.loadgenStartedAtMs === null ? 0 : (nowMs - this.loadgenStartedAtMs) / 1000;
    const duration = this.loadgen.duration_seconds ?? null;
    const finished = duration !== null && elapsed >= duration;
    if (finished) {
      this.loadgen = { ...this.loadgen, state: 'stopped', actual_eps: 0, elapsed_seconds: duration };
      this.loadgenStartedAtMs = null;
      return this.loadgen;
    }
    return {
      ...this.loadgen,
      actual_eps: this.currentEps(),
      elapsed_seconds: Number(elapsed.toFixed(1)),
      generated_events_total: Math.round(this.generatedEvents),
      generated_bytes_total: Math.round(this.generatedBytes),
    };
  }

  /**
   * 부하 생성 명령을 적용한다. 응답은 적용 **후**의 상태다.
   *
   * @throws HttpProblem `update`인데 멈춰 있으면 400, 목표 EPS가 상한을 넘으면 503.
   */
  applyLoadgenCommand(raw: unknown, nowMs: number): LoadgenState {
    const command = readLoadgenCommand(raw);
    switch (command.action) {
      case 'stop':
        // 멈춰 있어도 그대로 200이다 (멱등).
        this.loadgen = { ...this.loadgen, state: 'stopped', actual_eps: 0 };
        this.loadgenStartedAtMs = null;
        return this.loadgen;

      case 'update':
        if (this.loadgen.state !== 'running' && this.loadgen.state !== 'finishing') {
          throw badRequest('update는 돌고 있는 생성기에만 쓸 수 있다 (ops-metrics.yaml).');
        }
        return this.startOrUpdate(command, nowMs, false);

      case 'start':
        return this.startOrUpdate(command, nowMs, true);

      default: {
        const exhaustive: never = command.action;
        throw badRequest(`모르는 action이다: ${String(exhaustive)}`);
      }
    }
  }

  private startOrUpdate(command: LoadgenCommand, nowMs: number, restart: boolean): LoadgenState {
    const targetEps = command.target_eps ?? this.loadgen.target_eps ?? 0;
    if (targetEps > LOADGEN_MAX_EPS) {
      throw loadgenUnavailable(
        `목표 ${targetEps} EPS는 목 생성기의 상한 ${LOADGEN_MAX_EPS} EPS를 넘는다.`,
      );
    }
    // modules를 생략하면 직전 구성을 쓴다 (ops-metrics.yaml LoadgenCommand.modules).
    const modules = command.modules ?? this.lastModules;
    if (modules.length === 0) {
      throw badRequest('첫 start에는 modules가 필요하다. 직전 구성이 없다.');
    }
    this.lastModules = modules;
    this.lastTarget = command.target ?? this.lastTarget;

    if (restart) {
      this.loadgenStartedAtMs = nowMs;
      this.generatedEvents = 0;
      this.generatedBytes = 0;
    }

    this.loadgen = {
      state: 'running',
      target_eps: targetEps,
      actual_eps: 0,
      modules: [...modules],
      target: this.lastTarget,
      generated_events_total: 0,
      generated_bytes_total: 0,
      send_errors_total: 0,
      started_at: new Date(this.loadgenStartedAtMs ?? nowMs).toISOString(),
      elapsed_seconds: 0,
      duration_seconds: command.duration_seconds ?? null,
      error: null,
    };
    return this.loadgenState(nowMs);
  }

  /** 지금 생성기가 실제로 보내는 EPS. 멈춰 있으면 0이다. */
  private currentEps(): number {
    if (this.loadgen.state !== 'running' && this.loadgen.state !== 'finishing') return 0;
    const target = this.loadgen.target_eps ?? 0;
    return Math.round(Math.min(target, LOADGEN_MAX_EPS) * LOADGEN_EFFICIENCY);
  }

  // --- 파이프라인 -----------------------------------------------------------

  /** 1초 분량을 흘리고 새 스냅샷을 만든다. SSE가 주기마다 부른다. */
  tickAndSnapshot(nowMs: number): PipelineSnapshot {
    const eps = this.currentEps();
    this.generatedEvents += eps * SNAPSHOT_WINDOW_SECONDS;
    this.generatedBytes += eps * SNAPSHOT_WINDOW_SECONDS * 420;
    const input = this.pipelineInput(nowMs, eps);
    this.simulator.tick(input);
    return this.simulator.snapshot(nowMs, input);
  }

  /** 지금 스냅샷만. 시뮬레이션을 진행시키지 않는다 (`GET /api/v1/ops/pipeline`). */
  snapshot(nowMs: number): PipelineSnapshot {
    return this.simulator.snapshot(nowMs, this.pipelineInput(nowMs, this.currentEps()));
  }

  private pipelineInput(nowMs: number, eps: number): PipelineInput {
    return {
      incomingEps: eps,
      listeners: [...this.listeners.values()].map((record) =>
        this.listenerCounters(record, nowMs),
      ),
      processStatusOverrides: this.scenario.processStatusOverrides,
      ingestInstances: this.ingestInstances,
    };
  }
}

// --- 요청 본문 읽기 --------------------------------------------------------

function readListenerSpec(raw: unknown): ListenerSpec {
  if (typeof raw !== 'object' || raw === null) throw badRequest('리스너 설정이 객체가 아니다.');
  const record = raw as Record<string, unknown>;
  const protocol = PROTOCOLS.find((candidate) => candidate === record['protocol']);
  if (protocol === undefined) {
    throw badRequest(`protocol은 ${PROTOCOLS.join('·')} 중 하나다.`);
  }
  const port = record['port'];
  if (typeof port !== 'number' || !Number.isInteger(port) || port < 1 || port > 65535) {
    throw badRequest('port는 1~65535의 정수다.');
  }
  const name = record['name'];
  const bind = record['bind'];
  const recvBuffer = record['recv_buffer_bytes'];
  const tlsProfile = record['tls_profile'];
  if (protocol !== 'tls' && typeof tlsProfile === 'string') {
    throw badRequest('tls_profile은 protocol이 tls일 때만 쓴다.');
  }
  return {
    protocol,
    port,
    ...(typeof name === 'string' ? { name } : {}),
    bind: typeof bind === 'string' ? bind : '0.0.0.0',
    ...(typeof tlsProfile === 'string' ? { tls_profile: tlsProfile } : {}),
    ...(typeof recvBuffer === 'number' ? { recv_buffer_bytes: recvBuffer } : {}),
    enabled: record['enabled'] !== false,
  };
}

function readLoadgenCommand(raw: unknown): LoadgenCommand {
  if (typeof raw !== 'object' || raw === null) throw badRequest('명령이 객체가 아니다.');
  const record = raw as Record<string, unknown>;
  const action = record['action'];
  if (action !== 'start' && action !== 'update' && action !== 'stop') {
    throw badRequest('action은 start·update·stop 중 하나다.');
  }
  const targetEps = record['target_eps'];
  if (targetEps !== undefined && (typeof targetEps !== 'number' || targetEps < 0)) {
    throw badRequest('target_eps는 0 이상의 정수다.');
  }
  const duration = record['duration_seconds'];
  if (duration !== undefined && duration !== null && (typeof duration !== 'number' || duration < 1)) {
    throw badRequest('duration_seconds는 1 이상이다.');
  }
  const modules = record['modules'] === undefined ? undefined : readModules(record['modules']);
  const target = record['target'] === undefined ? undefined : readTarget(record['target']);

  return {
    action,
    ...(typeof targetEps === 'number' ? { target_eps: targetEps } : {}),
    ...(modules === undefined ? {} : { modules: [...modules] }),
    ...(target === undefined ? {} : { target }),
    ...(typeof duration === 'number' ? { duration_seconds: duration } : {}),
  };
}

function readModules(raw: unknown): readonly LoadgenModule[] {
  if (!Array.isArray(raw) || raw.length === 0) {
    throw badRequest('modules는 하나 이상이어야 한다.');
  }
  return raw.map((entry) => {
    if (typeof entry !== 'object' || entry === null) throw badRequest('모듈 구성이 객체가 아니다.');
    const record = entry as Record<string, unknown>;
    const moduleId = record['module_id'];
    const weight = record['weight'];
    if (typeof moduleId !== 'number' || !Number.isInteger(moduleId) || moduleId < 0) {
      throw badRequest('module_id는 0 이상의 정수다.');
    }
    if (typeof weight !== 'number' || weight <= 0) {
      throw badRequest('weight는 0보다 커야 한다.');
    }
    const deviceType = record['device_type'];
    return {
      module_id: moduleId,
      weight,
      ...(typeof deviceType === 'number' ? { device_type: deviceType } : {}),
    };
  });
}

function readTarget(raw: unknown): LoadgenTarget {
  if (typeof raw !== 'object' || raw === null) throw badRequest('target이 객체가 아니다.');
  const record = raw as Record<string, unknown>;
  const protocol = PROTOCOLS.find((candidate) => candidate === record['protocol']);
  const host = record['host'];
  const port = record['port'];
  if (protocol === undefined) throw badRequest(`target.protocol은 ${PROTOCOLS.join('·')} 중 하나다.`);
  if (typeof host !== 'string' || host.length === 0) throw badRequest('target.host가 없다.');
  if (typeof port !== 'number' || !Number.isInteger(port) || port < 1 || port > 65535) {
    throw badRequest('target.port는 1~65535의 정수다.');
  }
  return { protocol, host, port };
}

// --- 테스트 로그 보내기 (J10 초안, 명세 없음) -----------------------------------

/** 한 번에 보낼 수 있는 최대 건수. 사용자 결정(2026-12-06): 자기 리스너로만, 최대 1,000건. */
export const TEST_LOGS_MAX_COUNT = 1000;
/** 최대 속도(EPS). 사용자 결정(2026-12-06): 100 EPS 이하 — 시험이지 부하가 아니다. */
export const TEST_LOGS_MAX_EPS = 100;
/** 장비 유형 이름 상한. 사전 이름(A8)은 짧다. 긴 값은 입력 실수거나 공격이다. */
const TEST_LOGS_DEVICE_TYPE_MAX = 32;

export interface TestLogsRequest {
  readonly count: number;
  readonly eps: number;
  readonly device_type?: string;
}

export interface TestLogsAccepted extends TestLogsRequest {
  readonly listener_id: string;
  readonly estimated_seconds: number;
}

function readTestLogsRequest(body: unknown): TestLogsRequest {
  if (typeof body !== 'object' || body === null || Array.isArray(body)) throw badRequest('본문은 객체여야 한다.');
  const record = body as Record<string, unknown>;
  const count = record['count'];
  const eps = record['eps'];
  const deviceType = record['device_type'];
  if (typeof count !== 'number' || !Number.isInteger(count) || count < 1 || count > TEST_LOGS_MAX_COUNT) {
    throw badRequest(`count는 1~${TEST_LOGS_MAX_COUNT} 정수다.`);
  }
  if (typeof eps !== 'number' || !Number.isInteger(eps) || eps < 1 || eps > TEST_LOGS_MAX_EPS) {
    throw badRequest(`eps는 1~${TEST_LOGS_MAX_EPS} 정수다.`);
  }
  if (deviceType !== undefined) {
    if (typeof deviceType !== 'string' || !/^[A-Z][A-Z0-9_]*$/.test(deviceType) || deviceType.length > TEST_LOGS_DEVICE_TYPE_MAX) {
      throw badRequest('device_type은 장비 유형 이름(대문자·숫자·밑줄)이다.');
    }
    return { count, eps, device_type: deviceType };
  }
  return { count, eps };
}
