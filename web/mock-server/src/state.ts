/**
 * 목 서버의 상태 (리스너, 부하 생성, 파이프라인 시뮬레이터, 로그 저장소).
 *
 * 전역 가변 상태를 만들지 않는다 (docs/coding-rules.md §2-7). 상태는 이 클래스 안에 있고
 * 서버 생성 시 주입한다.
 */
import type { OpsMetricsComponents } from '@web/api-client';
import { buildIncidentEvents } from './incident.ts';
import {
  DEFAULT_STORE_OPTIONS,
  buildCounterEvents,
  buildEvents,
  pinsCategory,
  type MockEvent,
} from './log-store.ts';
import { ContentCatalog, type ContentContext } from './content.ts';
import { PipelineSimulator, SNAPSHOT_WINDOW_SECONDS, type PipelineInput } from './pipeline.ts';
import { HttpProblem, badRequest, conflict, loadgenUnavailable, notFound } from './problems.ts';
import { ConfigRevision, DEVICE_TYPES, DeviceRegistry } from './registry.ts';
import type { SessionMode } from './access.ts';
import type { ForwardingMode } from './forwarding.ts';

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
type TestLogsRequest = OpsMetricsComponents['schemas']['TestLogsRequest'];
type TestLogsAccepted = OpsMetricsComponents['schemas']['TestLogsAccepted'];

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
  /** `false`면 목 로그를 지금 시각으로 다시 만들지 않는다(테스트). 기본은 5분마다 다시 만든다. */
  readonly refreshStore?: boolean;
  /**
   * 지금 못 하는 콘텐츠 기능(spec/content/README.md §4.5 `requires` 값·`ir.metric.<op>`). 그 기능을 쓰는 위젯은
   * `availability: unavailable`로 나간다. 예: `store.category.metrics`(F11 전 실제 상태).
   */
  readonly contentUnavailable?: readonly string[];
  /**
   * 로그인 세션 상황(J31 → J34, access.ts): `superadmin`(기본 — 최상위 관리자로 늘 로그인, lead 결정 2026-12-25), `admin`(일반 관리자), `readonly`(읽기 관리자),
   * `first`(최상위 관리자 첫 로그인 — 비밀번호 변경 강제), `none`(세션 없음 → 로그인 화면).
   */
  readonly session?: SessionMode;
  /** 전송 상황(J34, `MOCK_FORWARDING`): `normal` 씨앗 규칙 4개, `empty` 규칙 없음, `down` forwarder 응답 없음. */
  readonly forwarding?: ForwardingMode;
  /** 감사 무결성 검사가 끊김을 알린다(J34, `MOCK_AUDIT_BROKEN=1`). */
  readonly auditBroken?: boolean;
}

export const DEFAULT_SCENARIO: MockScenario = { processStatusOverrides: {} };

/** 리스너를 가진 프로세스. 리스너 API의 행에 server가 채우는 값이다(S4). */
const LISTENER_PROCESS = 'ingest';

interface ListenerRecord {
  /** 저장된 설정(S5: server가 PostgreSQL에 저장하는 값). */
  spec: ListenerSpec;
  readonly id: string;
  /** 이 설정을 저장한 리비전. ingest(목)가 이 리비전을 적용하기 전에는 `pending`이다. */
  revision: number;
  /** 지금 설정으로 연 시각(`since`). */
  sinceMs: number;
  /** 이 리스너가 받은 누적 건수. 전체 수신량을 리스너 수로 나눠 배분한다. */
  readonly share: number;
  /** 진행 중인 테스트 로그가 끝나는 시각. 그 전에는 새 요청을 `409 test-logs-busy`로 거절한다. */
  testLogsUntilMs: number;
}

/**
 * 목 로그를 다시 만드는 주기. 로그는 시작 시각 기준으로 만들어지므로 목을 오래 띄워 두면 "최근 1시간"이 빈다(콘텐츠 화면의
 * Monitor는 1시간이 기본이다). 같은 씨앗으로 지금 시각에 다시 만든다 — 다시 만들면 그전 검색 커서는 이어지지 않는다(`invalid-cursor`).
 */
const STORE_REFRESH_MS = 5 * 60_000;

/** 만든 자료 기억(시각 → 자료). {@link MockState.buildStore}. */
const STORE_CACHE = new Map<number, { readonly builtAtMs: number; readonly events: readonly MockEvent[]; readonly counters: readonly MockEvent[] }>();
const STORE_CACHE_MAX = 4;

export class MockState {
  private store: { readonly builtAtMs: number; readonly events: readonly MockEvent[]; readonly counters: readonly MockEvent[] };
  /** 테스트가 시각을 고정하려고 끈다. */
  private readonly refreshStore: boolean;
  private readonly scenario: MockScenario;
  private readonly simulator: PipelineSimulator;
  private readonly listeners = new Map<string, ListenerRecord>();
  private loadgen: LoadgenState;
  private loadgenStartedAtMs: number | null = null;
  private lastModules: readonly LoadgenModule[] = [];
  private lastTarget: LoadgenTarget | null = null;
  private generatedEvents = 0;
  private generatedBytes = 0;
  private readonly ingestInstances: readonly string[];
  /** 장비·리스너·로그 유형 공통 리비전(IC-D11). */
  readonly revision: ConfigRevision;
  readonly registry: DeviceRegistry;
  /** 콘텐츠 팩(schema/gen/json/content-pack.json)과 펼치기. */
  readonly content = new ContentCatalog();

  /**
   * @param knownLogType 사용자 로그 유형이 있는가(log-onboarding 목). 장비 등록의 `log_type_id` 검사에 쓴다.
   */
  private static buildStore(nowMs: number): MockState['store'] {
    // 같은 시각·같은 씨앗이면 같은 자료다(결정적) — 이미 만든 것을 나눠 쓴다. 로그·카운터는 읽기만 하므로 공유해도 된다.
    // 테스트가 상태를 여러 번 만들 때 매번 수만 행을 다시 만들지 않게 한다(J20 — CI에서 5초를 넘긴 시험).
    const cached = STORE_CACHE.get(nowMs);
    if (cached !== undefined) return cached;
    const options = { ...DEFAULT_STORE_OPTIONS, nowMs };
    const store = { builtAtMs: nowMs, events: buildEvents(options), counters: buildCounterEvents(options) };
    STORE_CACHE.set(nowMs, store);
    // 오래 띄운 목은 5분마다 새 시각으로 만든다 — 몇 개만 남긴다.
    while (STORE_CACHE.size > STORE_CACHE_MAX) {
      const oldest = STORE_CACHE.keys().next().value;
      if (oldest === undefined) break;
      STORE_CACHE.delete(oldest);
    }
    return store;
  }

  /** 새로 만드는 시각 = 5분 격자. */
  private static refreshTime(nowMs: number): number {
    return Math.floor(nowMs / STORE_REFRESH_MS) * STORE_REFRESH_MS;
  }

  private current(): MockState['store'] {
    const nowMs = Date.now();
    // 새로 만드는 시각을 5분 격자에 맞춘다 — 같은 5분 안의 상태(테스트의 여러 MockState)가 같은 자료를 함께 쓴다(J20: ms마다 다른 시각이면 기억에 걸리지 않아 상태마다 수 초씩 다시 만들었다).
    if (this.refreshStore && nowMs - this.store.builtAtMs > STORE_REFRESH_MS) this.store = MockState.buildStore(MockState.refreshTime(nowMs));
    return this.store;
  }

  /** 목 로그(event_time 내림차순). 카운터(`metrics`)는 담지 않는다 — {@link eventsFor}. */
  get events(): readonly MockEvent[] {
    return this.withLiveIncident(this.current());
  }

  /** 저장소를 만든 뒤 들어온 사건 로그(초 단위 기억). {@link withLiveIncident}. */
  private live: { readonly key: string; readonly events: readonly MockEvent[] } | null = null;

  /**
   * J31: 진행 중 사건(incident.ts)은 저장소를 다시 만드는 5분을 기다리지 않고 **초마다** 들어온다 — 알람 목록의 건수·마지막 시각이
   * 실시간으로 오르고 근거 로그 검색과 같은 수를 보이게. 새 레코드는 저장소의 어떤 레코드보다 새로우므로 앞에 붙이면 내림차순이 유지된다.
   * 테스트(시각 고정, `refreshStore: false`)에서는 붙이지 않는다.
   */
  private withLiveIncident(store: MockState['store']): readonly MockEvent[] {
    if (!this.refreshStore) return store.events;
    const nowMs = Math.floor(Date.now() / 1000) * 1000;
    if (nowMs <= store.builtAtMs) return store.events;
    const key = `${store.builtAtMs}:${nowMs}`;
    if (this.live?.key !== key) {
      const extra = buildIncidentEvents(nowMs, store.builtAtMs).sort(
        (a, b) => Date.parse(String(b['event_time'])) - Date.parse(String(a['event_time'])),
      );
      this.live = { key, events: extra.length === 0 ? store.events : [...extra, ...store.events] };
    }
    return this.live.events;
  }

  /**
   * 요청 본문이 읽을 저장소. IR 조건이 `category = metrics`를 고정하면 카운터 레코드, 아니면 로그다(log-store.ts `pinsCategory`).
   */
  eventsFor(body: unknown): readonly MockEvent[] {
    const ir = typeof body === 'object' && body !== null ? (body as Record<string, unknown>)['ir'] : undefined;
    const filter = typeof ir === 'object' && ir !== null ? (ir as Record<string, unknown>)['filter'] : undefined;
    const store = this.current();
    return pinsCategory(filter, 'metrics') ? store.counters : this.withLiveIncident(store);
  }

  /** 콘텐츠 펼치기의 테넌트 사정(content.ts): 등록 장비 유형과 못 하는 기능. */
  contentContext(): ContentContext {
    return {
      registeredTypeCodes: this.registry.activeTypeCodes(),
      unavailable: new Set(this.scenario.contentUnavailable ?? []),
    };
  }

  constructor(
    scenario: MockScenario = DEFAULT_SCENARIO,
    nowMs: number = Date.now(),
    knownLogType: (id: string) => boolean = () => false,
  ) {
    this.scenario = scenario;
    // instance가 하나뿐이면 생략하는 것이 규칙 1이다. 둘 이상일 때만 구분한다.
    const instances = scenario.ingestInstances ?? [];
    this.ingestInstances = instances.length > 1 ? [...instances] : [];
    this.revision = new ConfigRevision(nowMs);
    this.registry = new DeviceRegistry(this.revision, knownLogType, nowMs);
    this.refreshStore = scenario.refreshStore !== false;
    // 첫 읽기에서 곧 다시 만들 자료라면(시각이 5분 넘게 지났고 새로 만들기가 켜짐) 처음부터 그 시각으로 만든다 — 같은 자료를 두 번 만들지 않는다.
    this.store = MockState.buildStore(this.refreshStore && Date.now() - nowMs > STORE_REFRESH_MS ? MockState.refreshTime(Date.now()) : nowMs);
    this.simulator = new PipelineSimulator(nowMs);
    this.loadgen = { state: 'stopped' };

    // 기본 리스너. deploy/compose의 PoC 구성을 흉내 낸다. target_instance가 없으니 ingest가 여럿이면 모두가 연다.
    // 씨앗 리스너(IC-D10: DB가 비었을 때 ingest 설정 파일에서 한 번 들어온 값). 이미 적용된 리비전이다.
    const seeded = this.revision.current;
    this.addListenerInternal({ name: 'syslog-udp', protocol: 'udp', port: 514, bind: '0.0.0.0', enabled: true }, nowMs, 0.7, seeded);
    this.addListenerInternal({ name: 'syslog-tcp', protocol: 'tcp', port: 601, bind: '0.0.0.0', enabled: true }, nowMs, 0.2, seeded);
    this.addListenerInternal({ name: 'ocsf-http', protocol: 'http', port: 8081, bind: '0.0.0.0', enabled: true }, nowMs, 0.1, seeded);
  }

  // --- 리스너 ---------------------------------------------------------------

  listListeners(nowMs: number): readonly Listener[] {
    return [...this.listeners.values()].map((record) => this.view(record, nowMs));
  }

  /** @throws HttpProblem 저장되지 않은 id면 `404`. */
  getListener(id: string, nowMs: number): Listener {
    return this.view(this.listenerRecord(id), nowMs);
  }

  private listenerRecord(id: string): ListenerRecord {
    const record = this.listeners.get(id);
    if (record === undefined) throw notFound(`리스너 ${id}가 없다.`);
    return record;
  }

  /**
   * 리스너를 저장한다(S5). 리비전을 올리고 `pending`으로 돌려준다 — ingest(목)가 그 리비전을 적용하면 `listening`이 된다.
   *
   * @throws HttpProblem 같은 protocol·port면 `409 listener-port-in-use`, 상한·tls 프로필 없음이면 `422 listener-rejected`.
   */
  createListener(spec: unknown, nowMs: number): Listener {
    const parsed = this.checkListenerSpec(readListenerSpec(spec), null);
    if (this.listeners.size >= LISTENERS_MAX) throw listenerRejected(`리스너는 ${LISTENERS_MAX}개까지다.`);
    const id = this.addListenerInternal(parsed, nowMs, 0.05, this.revision.bump(nowMs));
    return this.getListener(id, nowMs);
  }

  /** 본문 전체로 바꿔 쓴다. 바뀌면 그 리스너만 닫고 다시 연다(목: 새 리비전 적용 전까지 `pending`). */
  updateListener(id: string, spec: unknown, nowMs: number): Listener {
    const record = this.listenerRecord(id);
    record.spec = this.checkListenerSpec(readListenerSpec(spec), id);
    record.revision = this.revision.bump(nowMs);
    record.sinceMs = nowMs + 1500;
    return this.getListener(id, nowMs);
  }

  /** 멱등이다. 없는 리스너를 지워도 오류가 아니다. */
  deleteListener(id: string, nowMs: number): void {
    if (this.listeners.delete(id)) this.revision.bump(nowMs);
  }

  private checkListenerSpec(spec: ListenerSpec, selfId: string | null): ListenerSpec {
    for (const record of this.listeners.values()) {
      if (record.id !== selfId && record.spec.protocol === spec.protocol && record.spec.port === spec.port) {
        throw conflict(
          'urn:problem:data.ops.listener-port-in-use',
          '그 포트에 이미 리스너가 있다',
          `${spec.protocol}/${spec.port}는 ${record.id}가 쓰고 있다.`,
        );
      }
    }
    if (spec.protocol === 'tls' && (spec.tls_profile ?? null) === null) throw listenerRejected('tls 리스너에는 tls_profile이 필요하다.');
    const target = spec.target_instance ?? null;
    if (target !== null && !this.ingestInstances.includes(target)) {
      throw listenerRejected(`수집하지 않는 ingest instance다: ${target}`);
    }
    return spec;
  }

  /**
   * 테스트 로그 보내기(IC-R16, ops-metrics.yaml `sendListenerTestLogs`). 목은 실제로 보내지 않고 받은 것으로 센다.
   * 보낸 곳은 server 호스트라 등록 장비가 아니면 미등록 출발지에 잡힌다.
   *
   * @throws HttpProblem 리스너가 없으면 `404`, 상한·형식을 벗어나면 `400`, 진행 중이면 `409 test-logs-busy`,
   *   꺼졌거나 열리지 않았거나 tls·http·모르는 장비 유형이면 `422 test-logs-rejected`.
   */
  sendTestLogs(id: string, body: unknown, nowMs: number): TestLogsAccepted {
    const record = this.listenerRecord(id);
    const request = readTestLogsRequest(body);
    const listener = this.view(record, nowMs);
    if (listener.protocol === 'tls' || listener.protocol === 'http') {
      throw testLogsRejected(`${listener.protocol} 리스너에는 보낼 수 없다(udp·tcp만).`);
    }
    if (listener.enabled === false || listener.status !== 'listening') throw testLogsRejected(`리스너가 받고 있지 않다(${listener.status}).`);
    if (request.device_type_code !== undefined && !DEVICE_TYPES.some((type) => type.code === request.device_type_code)) {
      throw testLogsRejected(`모르는 장비 유형 코드다: ${request.device_type_code}`);
    }
    if (record.testLogsUntilMs > nowMs) {
      throw conflict('urn:problem:data.ops.test-logs-busy', '테스트 로그를 보내는 중이다', `${id}로 보내는 중이다. 끝난 뒤 다시 보낸다.`);
    }
    const count = request.count ?? 100;
    const eps = request.eps ?? 10;
    const seconds = Math.ceil(count / eps);
    record.testLogsUntilMs = nowMs + seconds * 1000;
    this.registry.recordTestLogs(id, count, nowMs);
    return { listener_id: id, count, eps, estimated_seconds: seconds, started_at: new Date(nowMs).toISOString() };
  }

  private addListenerInternal(spec: ListenerSpec, nowMs: number, share: number, revision: number): string {
    // id 권고 형식 `<protocol>-<port>`, 겹치면 `-2`처럼 붙인다(ops-metrics.yaml createListener).
    const base = `${spec.protocol}-${spec.port}`;
    let id = base;
    for (let n = 2; this.listeners.has(id); n += 1) id = `${base}-${n}`;
    if (!LISTENER_ID_PATTERN.test(id)) {
      throw badRequest(`만들어진 리스너 id가 명세 패턴을 벗어났다: ${id}`);
    }
    this.listeners.set(id, { id, spec, revision, sinceMs: nowMs, share, testLogsUntilMs: 0 });
    return id;
  }

  /** 리스너를 열 ingest들. `target_instance`가 없으면 모두가 연다. ingest가 하나면 `[undefined]`. */
  private ownersOf(spec: ListenerSpec): readonly (string | undefined)[] {
    if (this.ingestInstances.length === 0) return [undefined];
    const target = spec.target_instance ?? null;
    return target === null ? this.ingestInstances : [target];
  }

  private statusOf(record: ListenerRecord, nowMs: number): Listener['status'] {
    if (record.revision > this.revision.applied(nowMs)) return 'pending';
    if (record.spec.enabled === false) return 'stopped';
    return 'listening';
  }

  private view(record: ListenerRecord, nowMs: number): Listener {
    const status = this.statusOf(record, nowMs);
    const counters = this.listenerCounters(record, nowMs);
    const owners = this.ownersOf(record.spec);
    const since = status === 'listening' ? new Date(Math.min(record.sinceMs, nowMs)).toISOString() : null;
    return {
      ...record.spec,
      id: record.id,
      process: LISTENER_PROCESS,
      revision: record.revision,
      status,
      error: null,
      since,
      counters,
      ...(owners.length > 1 || owners[0] !== undefined
        ? {
            instances: owners.map((instance) => ({
              process: LISTENER_PROCESS,
              ...(instance === undefined ? {} : { instance }),
              status,
              error: null,
              since,
              counters: { ...counters, ...(instance === undefined ? {} : { instance }) },
            })),
          }
        : {}),
    };
  }

  private listenerCounters(record: ListenerRecord, _nowMs: number): ListenerCounters {
    const { spec: listener, share } = record;
    const running = this.statusOf(record, _nowMs) === 'listening';
    const eps = running ? this.currentEps() * share : 0;
    const total = Math.round(this.generatedEvents * share);
    return {
      id: record.id,
      process: LISTENER_PROCESS,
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

  /** `GET /api/v1/ingest/config/revision`. */
  configRevision(nowMs: number) {
    return this.revision.status(nowMs, this.ingestInstances);
  }

  /** 1초 분량을 흘리고 새 스냅샷을 만든다. SSE가 주기마다 부른다. */
  tickAndSnapshot(nowMs: number): PipelineSnapshot {
    const eps = this.currentEps();
    this.generatedEvents += eps * SNAPSHOT_WINDOW_SECONDS;
    this.generatedBytes += eps * SNAPSHOT_WINDOW_SECONDS * 420;
    const input = this.pipelineInput(nowMs, eps);
    this.simulator.tick(input);
    return this.decorate(this.simulator.snapshot(nowMs, input), nowMs);
  }

  /** 지금 스냅샷만. 시뮬레이션을 진행시키지 않는다 (`GET /api/v1/ops/pipeline`). */
  snapshot(nowMs: number): PipelineSnapshot {
    return this.decorate(this.simulator.snapshot(nowMs, this.pipelineInput(nowMs, this.currentEps())), nowMs);
  }

  /**
   * S5가 더한 지표를 붙인다(ops-metrics.yaml, IC-R11·R15): 모듈별 실패·부분, 수신 지연, 격리 사용량, 설정 리비전, DB 상태,
   * 그리고 장비 대장 목에서 센 미등록 출발지 수. 시뮬레이터(부하·적체)와 따로 두어 그 계산을 건드리지 않는다.
   */
  private decorate(snapshot: PipelineSnapshot, nowMs: number): PipelineSnapshot {
    const ingest = snapshot.ingest;
    const collecting = snapshot.processes.some((entry) => entry.process === 'ingest' && entry.status === 'ok');
    const failed = ingest?.parse_failed_total ?? 0;
    const partial = ingest?.parse_partial_total ?? 0;
    // 실패·부분은 몇 모듈에 몰린다(실제로도 펌웨어가 바뀐 모듈 하나가 대부분이다). 비율은 목의 값이다.
    const failShares = [0.7, 0.2, 0.1];
    const applied = this.revision.applied(nowMs);
    const server = this.revision.current;
    const ingests = this.ingestInstances.length === 0 ? [undefined] : this.ingestInstances;
    const checkedAt = new Date(nowMs - 2000).toISOString();
    return {
      ...snapshot,
      ...(ingest === undefined
        ? {}
        : {
            ingest: {
              ...ingest,
              unregistered_devices: collecting ? this.registry.unregisteredCount(nowMs) : null,
              by_module: ingest.by_module?.map((entry, at) => ({
                ...entry,
                origin: 'content' as const,
                parse_failed_total: Math.round(failed * (failShares[at] ?? 0)),
                parse_partial_total: Math.round(partial * (failShares[(at + 1) % 4] ?? 0)),
              })),
              quarantine: {
                bytes_used: 412 * 1024 ** 2,
                bytes_limit: 1024 ** 3,
                lines: 1646,
                files: 3,
                oldest_received_at: new Date(nowMs - 6.5 * 86_400_000).toISOString(),
                retention_seconds: 7 * 86_400,
                written_lines_total: 1646,
                deleted_lines_total: 0,
                deleted_bytes_total: 0,
                dropped_total: 0,
                reprocessed_lines_total: 0,
              },
            },
          }),
      ...(snapshot.latency === undefined ? {} : { latency: { ...snapshot.latency, recv_p99_ms: collecting ? 0.9 : null } }),
      config: {
        server_revision: server,
        ingests: ingests.map((instance) => ({
          process: 'ingest',
          ...(instance === undefined ? {} : { instance }),
          state: applied >= server ? ('in_sync' as const) : ('applying' as const),
          applied: {
            applied_revision: applied,
            applied_at: new Date(nowMs - 1000).toISOString(),
            source: 'server' as const,
            last_attempted_revision: applied,
            last_result: 'applied' as const,
            last_error: null,
            server_reachable: true,
          },
        })),
      },
      databases: [
        { kind: 'postgresql', status: 'ok', checked_at: checkedAt, latency_ms: 1.2, connections_in_use: 4, connections_max: 20, error: null },
        { kind: 'clickhouse', status: 'ok', checked_at: checkedAt, latency_ms: 3.8, connections_in_use: 6, connections_max: 64, error: null },
      ],
    };
  }

  private pipelineInput(nowMs: number, eps: number): PipelineInput {
    return {
      incomingEps: eps,
      // ingest가 여럿이면 리스너를 연 ingest마다 한 행(S4 규칙 4: 합산하지 않는다). 목은 수신량을 나누지 않고 같은 값을 둔다.
      listeners: [...this.listeners.values()].flatMap((record) =>
        this.ownersOf(record.spec).map((instance) => ({
          ...this.listenerCounters(record, nowMs),
          ...(instance === undefined ? {} : { instance }),
        })),
      ),
      processStatusOverrides: this.scenario.processStatusOverrides,
      ingestInstances: this.ingestInstances,
    };
  }
}

// --- 요청 본문 읽기 --------------------------------------------------------

const LISTENER_SPEC_KEYS = new Set(['name', 'protocol', 'bind', 'port', 'tls_profile', 'recv_buffer_bytes', 'enabled', 'target_instance']);

/** `ListenerSpec`을 읽는다. S5에서 뺀 `device_type`·`format_version`을 포함해 모르는 칸은 `400`이다(additionalProperties: false). */
function readListenerSpec(raw: unknown): ListenerSpec {
  if (typeof raw !== 'object' || raw === null || Array.isArray(raw)) throw badRequest('리스너 설정이 객체가 아니다.');
  const record = raw as Record<string, unknown>;
  const extra = Object.keys(record).find((key) => !LISTENER_SPEC_KEYS.has(key));
  if (extra !== undefined) throw badRequest(`모르는 칸: ${extra}`, [{ pointer: `/${extra}`, reason: '명세에 없는 칸' }]);
  const protocol = PROTOCOLS.find((candidate) => candidate === record['protocol']);
  if (protocol === undefined) {
    throw badRequest(`protocol은 ${PROTOCOLS.join('·')} 중 하나다.`);
  }
  const port = record['port'];
  if (typeof port !== 'number' || !Number.isInteger(port) || port < 1 || port > 65535) {
    throw badRequest('port는 1~65535의 정수다.');
  }
  const name = record['name'];
  if (name !== undefined && (typeof name !== 'string' || name.length < 1 || name.length > 64)) throw badRequest('name은 1~64자다.');
  const bind = record['bind'];
  const recvBuffer = record['recv_buffer_bytes'];
  const tlsProfile = record['tls_profile'];
  if (protocol !== 'tls' && typeof tlsProfile === 'string') {
    throw badRequest('tls_profile은 protocol이 tls일 때만 쓴다.');
  }
  const target = record['target_instance'];
  if (target !== undefined && target !== null && (typeof target !== 'string' || target.length < 1 || target.length > 64)) {
    throw badRequest('target_instance는 1~64자다.');
  }
  return {
    protocol,
    port,
    ...(typeof name === 'string' ? { name } : {}),
    bind: typeof bind === 'string' ? bind : '0.0.0.0',
    ...(typeof tlsProfile === 'string' ? { tls_profile: tlsProfile } : {}),
    ...(typeof recvBuffer === 'number' ? { recv_buffer_bytes: recvBuffer } : {}),
    ...(typeof target === 'string' ? { target_instance: target } : {}),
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

// --- 리스너 저장·테스트 로그 (S5) ---------------------------------------------

/** 리스너 수 상한(ingest-config.yaml "상한", `data.ingest.listeners.max` 기본 32). */
const LISTENERS_MAX = 32;
/** 테스트 로그 상한(ops-metrics.yaml `TestLogsRequest`). 화면도 막지만 server가 다시 막는다(coding-rules §3.3). */
export const TEST_LOGS_MAX_COUNT = 1000;
export const TEST_LOGS_MAX_EPS = 100;
const TEST_LOGS_KEYS = new Set(['count', 'eps', 'device_type_code']);

function listenerRejected(detail: string): HttpProblem {
  return new HttpProblem(422, 'urn:problem:data.ingest.listener-rejected', '리스너를 저장할 수 없다', detail);
}

function testLogsRejected(detail: string): HttpProblem {
  return new HttpProblem(422, 'urn:problem:data.ops.test-logs-rejected', '테스트 로그를 보낼 수 없다', detail);
}

function readTestLogsRequest(body: unknown): TestLogsRequest {
  if (typeof body !== 'object' || body === null || Array.isArray(body)) throw badRequest('본문은 객체여야 한다.');
  const record = body as Record<string, unknown>;
  const extra = Object.keys(record).find((key) => !TEST_LOGS_KEYS.has(key));
  if (extra !== undefined) throw badRequest(`모르는 칸: ${extra}`, [{ pointer: `/${extra}`, reason: '명세에 없는 칸' }]);
  const count = record['count'] ?? 100;
  const eps = record['eps'] ?? 10;
  const code = record['device_type_code'];
  if (typeof count !== 'number' || !Number.isInteger(count) || count < 1 || count > TEST_LOGS_MAX_COUNT) {
    throw badRequest(`count는 1~${TEST_LOGS_MAX_COUNT} 정수다.`, [{ pointer: '/count', reason: `1~${TEST_LOGS_MAX_COUNT}` }]);
  }
  if (typeof eps !== 'number' || !Number.isInteger(eps) || eps < 1 || eps > TEST_LOGS_MAX_EPS) {
    throw badRequest(`eps는 1~${TEST_LOGS_MAX_EPS} 정수다.`, [{ pointer: '/eps', reason: `1~${TEST_LOGS_MAX_EPS}` }]);
  }
  if (code !== undefined && (typeof code !== 'number' || !Number.isInteger(code) || code < 1 || code > 4294967295)) {
    throw badRequest('device_type_code는 1 이상 정수다.', [{ pointer: '/device_type_code', reason: '1 이상 정수' }]);
  }
  return { count, eps, ...(code === undefined ? {} : { device_type_code: code as number }) };
}
