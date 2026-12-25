/**
 * 목 로그 저장소.
 *
 * **"그럴듯한" 값이 아니라 명세의 제약을 지키는 값을 만든다** (J1 "목 데이터").
 * - 시각은 RFC 3339 UTC, 반열린 구간 `[from, to)`로 걸러진다 (common.yaml §3).
 * - 필드 이름은 `GET /api/v1/logs/fields`가 돌려주는 목록(스키마 `field-index.json`)과 **같은 집합**이다.
 *   화면이 명세에 없는 필드를 쓰지 못하게 하려면 목도 그 집합만 내려야 한다.
 * - 장비 유형·모듈·카테고리는 스키마 사전의 값이다. 레코드마다 그 카테고리의 필드만 있다(3계층).
 * - 난수는 씨앗 기반이라 같은 질의가 항상 같은 결과를 준다(커서 페이징·비교 모드 전제).
 */
import { ENTITY_FIELDS } from './entities.ts';
import { ATTACK_FIELDS } from './attacks.ts';
import { buildIncidentEvents } from './incident.ts';
import {
  CATALOG_FIELDS,
  FIELDS_BY_NAME,
  MAPPED_MODULES,
  MODULES,
  type CatalogField,
  type ModuleInfo,
} from './catalog.ts';

export type FieldValue = string | number | boolean | null;
export type MockEvent = Readonly<Record<string, FieldValue>>;

/** 결정적 난수 (mulberry32). 같은 씨앗이면 같은 수열이다. */
function makeRandom(seed: number): () => number {
  let a = seed >>> 0;
  return () => {
    a = (a + 0x6d2b79f5) >>> 0;
    let t = a;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

const TRAFFIC_ACTIONS = ['allow', 'deny', 'drop'] as const;
const THREAT_ACTIONS = ['detect', 'deny', 'allow', 'reset'] as const;
/** IANA 프로토콜 번호 (공통 모델 `proto`는 코드값이다 — 미결정 I5의 결정). TCP·UDP·ICMP. */
const PROTOS = [6, 17, 1] as const;
const POLICIES = ['wan-to-dmz', 'lan-to-wan', 'vpn-in', 'deny-all'] as const;
const APPS = ['HTTPS', 'DNS', 'SSH', 'SMB', 'RDP'] as const;
const ZONES = ['trust', 'untrust', 'dmz'] as const;
const SIGNATURES = [
  'ET SCAN Possible SSH Scan',
  'SQL Injection Attempt',
  'EXPLOIT SMB RCE',
  'Credential Stuffing',
  'DNS Tunneling',
  'Port Sweep',
] as const;
const THREAT_CATEGORIES = ['scan', 'exploit', 'malware', 'policy'] as const;
const COUNTRIES = ['KR', 'CN', 'US', 'RU', 'JP', 'DE'] as const;
// 개인정보처럼 보이는 값을 넣지 않는다 (docs/coding-rules.md §3.5).
// 계정 이름은 사람 이름이 아니라 명백한 가짜 값이다.
const USERS = ['test-user-01', 'test-user-02', 'svc-scanner', 'svc-backup'] as const;
/** threat 카테고리 `url`은 v0에서 호스트를 뺀 경로+쿼리다 (field-index.json `url` 설명). */
const URLS = ['/login', '/api/v1/session', '/assets/app.js', '/login?next=/inbox'] as const;

/**
 * 적대적 입력 재현값.
 *
 * 보안 장비 로그에는 공격자가 넣은 문자열이 그대로 들어온다 (docs/coding-rules.md §3.2
 * "웹 출력"). 화면이 이것을 HTML로 해석하거나 링크로 만들면 그 자리가 취약점이 된다.
 * 목에 일부러 섞어서 **콘솔이 이스케이프하는지 눈으로 확인할 수 있게** 한다.
 */
export const HOSTILE_VALUES = {
  url: 'javascript:alert(document.cookie)',
  signature: '<img src=x onerror=alert(1)>',
  // 제어문자와 ANSI 이스케이프. 표에 넣기 전에 치워야 한다.
  user: 'svc-\u0007\u001b[31mred\u001b[0m\u0000',
} as const;

function pick<T>(items: readonly T[], r: number): T {
  return items[Math.min(items.length - 1, Math.floor(r * items.length))] as T;
}

/**
 * 문서화된 예약 대역만 쓴다 (RFC 5737, docs/coding-rules.md §3.5).
 * 실제로 존재하는 주소를 목 데이터에 넣지 않는다.
 */
const RESERVED_PREFIXES = ['192.0.2', '198.51.100', '203.0.113'] as const;

function ipv4(r: () => number): string {
  return `${pick(RESERVED_PREFIXES, r())}.${1 + Math.floor(r() * 254)}`;
}

/**
 * 장비 유형 코드 → 그 유형의 등록 장비 id. 목 장비 대장(registry.ts)의 씨앗 장비(hq-fw-01=1, hq-ips-01=2, dc-ddos-01=3,
 * branch-fw-07=4)와 맞춘다 — 콘텐츠 화면의 장비 고르개(`device_id` 조건)로 골랐을 때 결과가 나와야 한다.
 * 대장에 없는 유형의 로그는 미등록 장비가 아니라 11번부터의 id를 쓴다(예전 목과 같다).
 */
const SEEDED_DEVICE_IDS: Readonly<Record<number, readonly number[]>> = { 1: [1, 4], 5: [2], 4: [3] };
/** DDoS 방어 장비 유형 코드(dictionaries device_type `DDOS`). 공격 일정·카운터 레코드의 장비 유형이다. */
const DDOS_DEVICE_TYPE = 4;

function deviceIdFor(deviceType: number, r: () => number): number {
  const ids = SEEDED_DEVICE_IDS[deviceType];
  return ids === undefined ? 11 + Math.floor(r() * 6) : pick(ids, r());
}

export interface LogStoreOptions {
  /** 만들 이벤트 수. */
  readonly size: number;
  /** 가장 최근 이벤트의 시각(ms). 기본은 지금. */
  readonly nowMs: number;
  /** 덮는 기간(일). 예제 질의의 30일 범위를 덮어야 한다. */
  readonly spanDays: number;
  readonly seed: number;
}

export const DEFAULT_STORE_OPTIONS: Omit<LogStoreOptions, 'nowMs'> = {
  size: 30000,
  spanDays: 32,
  seed: 20261201,
};

/** 예제 질의(Q3·Q12)가 결과를 내도록 일부러 심는 값. */
export const PLANTED = {
  srcIp: '203.0.113.45',
  sessionId: '0f3a9c21-7b64-4e88-9a0d-5c1e2f7b8a44',
} as const;

/** 장비 고유 칸을 모듈마다 몇 개 채울지. 필드 패널의 "장비 고유" 그룹과 상세 패널이 보이게 하는 만큼이다. */
const DEVICE_FIELDS_PER_MODULE = 4;

/** 모듈 label → 그 모듈의 장비 고유 필드(이름 순 앞에서 몇 개). 장비 이름을 코드에 적지 않고 스키마에서 얻는다. */
function deviceFieldsOf(module: ModuleInfo): readonly CatalogField[] {
  return CATALOG_FIELDS.filter(
    (field) => field.descriptor.tier === 'device' && field.modules.includes(module.label),
  ).slice(0, DEVICE_FIELDS_PER_MODULE);
}

/** 타입에 맞는 장비 고유 칸 값. 내용은 의미가 없고 타입만 맞춘다. */
function deviceValue(field: CatalogField, r: () => number): FieldValue {
  const type = field.types[0] ?? 'string';
  switch (type) {
    case 'int32':
    case 'int64':
      return Math.floor(r() * 1000);
    case 'double':
      return Number((r() * 100).toFixed(2));
    case 'bool':
      return r() < 0.5;
    case 'ip':
      return ipv4(r);
    case 'country':
      return pick(COUNTRIES, r());
    case 'timestamp':
      return new Date(Date.UTC(2026, 10, 1)).toISOString();
    case 'string':
    case 'string[]':
    case 'int64[]':
      // 목록 타입도 목에서는 글자 하나로 둔다. 목록 값 렌더링은 목이 다루지 않는다.
      return `v-${Math.floor(r() * 8)}`;
    default: {
      const exhaustive: never = type;
      return String(exhaustive);
    }
  }
}

function categoryFields(category: string, r: () => number, event: Record<string, FieldValue>): void {
  switch (category) {
    case 'traffic':
      event['action'] = pick(TRAFFIC_ACTIONS, r());
      event['policy'] = pick(POLICIES, r());
      event['app'] = pick(APPS, r());
      event['src_zone'] = pick(ZONES, r());
      event['dst_zone'] = pick(ZONES, r());
      event['duration_s'] = Math.floor(r() * 600);
      return;
    case 'threat':
      event['action'] = pick(THREAT_ACTIONS, r());
      event['signature'] = pick(SIGNATURES, r());
      event['threat_category'] = pick(THREAT_CATEGORIES, r());
      // 위험도는 OCSF 눈금 1~6 (severity 사전). 0(unknown)은 장비가 주지 않았을 때다.
      event['severity'] = 1 + Math.floor(r() * 6);
      if (r() < 0.4) event['url'] = pick(URLS, r());
      // 탐지 로그의 존은 DDoS 방어 장비만 보낸다(A12 `threat_zone`). 다른 장비의 탐지 로그에는 칸이 없다.
      if (event['device_type'] === DDOS_DEVICE_TYPE) event['threat_zone'] = pick(ZONES, r());
      return;
    case 'ddos':
      // ddos 카테고리 레코드는 공격 일정(buildAttackEvents)에서 따로 만든다. 무작위 공격 ID를 흩으면 공격 하나가 32일에 걸쳐
      // 보여 타임라인(M-DD1)이 의미를 잃는다. 여기 오는 일은 없다(buildEvents가 ddos 모듈을 고르지 않는다).
      return;
    default:
      // 카테고리 필드를 모르는 카테고리. 공통 필드만 둔다.
      return;
  }
}

/**
 * A27 유형 탭 위젯(docs/spec/type-content.md §4.6)이 목에서도 그려지게 하는 칸 — NAT(F22), 위협 정보 일치 종류(F14), 탐지 방향·사용자(I8).
 * 기존 위젯의 값이 바뀌지 않도록 **따로 씨앗을 쓴 난수**로만 채운다(같은 질의 같은 결과 — 다른 목 테스트의 기대값 유지).
 * 주소는 문서용 대역(RFC 5737), 이름은 명백한 가짜 값이다(docs/coding-rules.md §3.5).
 */
const INTEL_KINDS = ['cnc', 'malicious_site', 'dns', 'web_category', 'blacklist'] as const;
function typeContentFields(category: string, r: () => number, event: Record<string, FieldValue>): void {
  if (category === 'traffic') {
    if (r() < 0.25) {
      event['nat_src_ip'] = `198.51.100.${1 + Math.floor(r() * 20)}`;
      event['nat_src_port'] = 30000 + Math.floor(r() * 20000);
      event['nat_type'] = 'snat';
      event['src_hostname'] = `host-${Math.floor(r() * 40).toString().padStart(2, '0')}`;
    }
    if (event['action'] !== 'allow' && r() < 0.05) event['threat_intel_type'] = 'blacklist';
  } else if (category === 'threat') {
    if (r() < 0.12) event['threat_intel_type'] = pick(INTEL_KINDS, r());
    const roll = r();
    event['direction'] = roll < 0.25 ? 'outbound' : roll < 0.9 ? 'inbound' : 'unknown';
    if (event['direction'] === 'outbound' && r() < 0.6) event['src_user_full_name'] = pick(USERS, r());
  }
}

/** 적대적 값을 심을 모듈. threat 카테고리여야 `url`·`signature`가 그 범위의 필드다. */
function hostileModule(): ModuleInfo {
  return MAPPED_MODULES.find((module) => module.category === 'threat') ?? (MAPPED_MODULES[0] as ModuleInfo);
}

/**
 * 목 이벤트를 만든다.
 *
 * 장비 유형·모듈·카테고리는 **스키마 사전에서** 고른다(`catalog.ts`의 `MAPPED_MODULES`). 모듈이 정해지면 카테고리와
 * 장비 유형이 따라오므로 범위 트리(장비 유형 → 카테고리 → 모듈)의 건수가 사전과 맞는다.
 */
export function buildEvents(options: LogStoreOptions): readonly MockEvent[] {
  const r = makeRandom(options.seed);
  const typeR = makeRandom(options.seed ^ 0xa27);
  const spanMs = options.spanDays * 86400_000;
  const events: MockEvent[] = [];
  const hostile = hostileModule();
  // ddos는 공격 일정(buildAttackEvents), metrics(카운터, A11)는 buildCounterEvents가 따로 만든다 — 무작위 로그에 섞지 않는다.
  const attacks = attackSchedule(options);
  const randomModules = MAPPED_MODULES.filter((module) => module.category !== 'ddos' && module.category !== 'metrics');

  for (let i = 0; i < options.size; i += 1) {
    // 최신 쪽이 촘촘하도록 제곱 분포를 쓴다. 최근 1시간에도 반드시 로그가 있다.
    const frac = (i / options.size) ** 2;
    const eventMs = options.nowMs - Math.floor(frac * spanMs) - Math.floor(r() * 1000);
    const plantHostile = i % 1000 === 0;
    const module = plantHostile ? hostile : pick(randomModules, r());
    const deviceType = pick(module.deviceTypes, r());
    const plantIp = i % 97 === 0;
    const plantSession = i % 211 === 0;

    const event: Record<string, FieldValue> = {
      event_time: new Date(eventMs).toISOString(),
      // 수신은 이벤트보다 조금 늦다. recv_time 기준 질의(Q11)도 결과가 나온다.
      recv_time: new Date(eventMs + 200 + Math.floor(r() * 1500)).toISOString(),
      device_id: deviceIdFor(deviceType, r),
      device_type: deviceType,
      module_id: module.code,
      category: module.category,
      site_id: 0,
      src_ip: plantIp ? PLANTED.srcIp : ipv4(r),
      src_port: 1024 + Math.floor(r() * 64000),
      dst_ip: ipv4(r),
      dst_port: pick([80, 443, 445, 22, 3389, 53], r()),
      proto: pick(PROTOS, r()),
      bytes: Math.floor(r() * 2_000_000),
      pkts: 1 + Math.floor(r() * 2000),
      src_country: pick(COUNTRIES, r()),
      session_id: plantSession ? PLANTED.sessionId : `s-${i.toString(16).padStart(8, '0')}`,
    };
    if (r() < 0.3) event['user'] = pick(USERS, r());
    categoryFields(module.category ?? '', r, event);
    typeContentFields(module.category ?? '', typeR, event);
    // DDoS 장비의 탐지 로그는 그때 걸린 공격을 가리킨다(A12 `threat_attack_id`, S9 `threat_rate`) — 공격 상세(A-DD1)의 탐지 쪽 위젯과
    // 공격 행의 최고 속도가 목에서도 이어지게. 그 시각에 걸린 공격이 없으면 칸을 두지 않는다.
    if (module.category === 'threat' && deviceType === DDOS_DEVICE_TYPE) {
      const active = attacks.filter((candidate) => candidate.startMs <= eventMs && (candidate.endMs ?? options.nowMs) >= eventMs);
      const attack = active.length === 0 ? undefined : pick(active, r());
      if (attack !== undefined) {
        event['threat_attack_id'] = attack.attackId;
        event['threat_rate'] = Math.round(attack.peakRate * (0.5 + 0.5 * r()));
        event['threat_zone'] = attack.zone;
      }
    }
    for (const field of deviceFieldsOf(module)) {
      if (r() < 0.8) event[field.descriptor.name] = deviceValue(field, r);
    }

    // 1000건마다 한 건은 적대적 값으로 둔다. 화면의 이스케이프를 확인하는 자리다.
    if (plantHostile) {
      event['url'] = HOSTILE_VALUES.url;
      event['signature'] = HOSTILE_VALUES.signature;
      event['user'] = HOSTILE_VALUES.user;
    }

    events.push(event);
  }

  events.push(...buildAttackEvents(options));
  events.push(...plantNewcomers(events, options));
  // J31: 침해 확인 흐름의 사건 하나(incident.ts). 알람 목(alerts.ts)의 근거 로그가 여기서 나온다.
  events.push(...buildIncidentEvents(options.nowMs));

  // event_time 내림차순. 기본 정렬이 최신순이다 (data-query.yaml SearchRequestDsl.sort).
  return events.sort(
    (a, b) => Date.parse(String(b['event_time'])) - Date.parse(String(a['event_time'])),
  );
}

/**
 * S12 화면(J19)을 목에서 볼 수 있게 심는 "새로 나타난" 출발지 둘 — 최근 3시간에만 있다(그 전 30일에는 없다).
 * - `PLANTED_NEW.scanner`: 방화벽 차단 로그로 목적지 2곳·포트 30개(포트 스캔), 위협 로그에 처음 보는 공격명(`PLANTED_NEW.signature`).
 * - `PLANTED_NEW.sweeper`: 목적지 30곳·포트 1개(호스트 훑기).
 * 목 IP·포트 묶음이 작아(문서용 대역 3개, 포트 6개) 그대로는 "처음 본 것"·스캔 꼬리표가 늘 비기 때문이다. 다른 위젯의 수는 거의 바뀌지 않는다(80건).
 */
export const PLANTED_NEW = { scanner: '198.18.0.66', sweeper: '198.18.0.77', signature: 'MOCK New Exploit Kit' } as const;

function plantNewcomers(events: readonly MockEvent[], options: LogStoreOptions): MockEvent[] {
  const traffic = events.find((event) => event['category'] === 'traffic');
  const threat = events.find((event) => event['category'] === 'threat');
  if (traffic === undefined || threat === undefined) return [];
  const out: MockEvent[] = [];
  const at = (index: number): string => new Date(options.nowMs - 3 * 3_600_000 + index * 4 * 60_000).toISOString();
  for (let index = 0; index < 30; index += 1) {
    out.push({ ...traffic, event_time: at(index), recv_time: at(index), src_ip: PLANTED_NEW.scanner, dst_ip: `192.0.2.${index % 2 === 0 ? 10 : 11}`, dst_port: 1000 + index, action: 'deny' });
    out.push({ ...traffic, event_time: at(index), recv_time: at(index), src_ip: PLANTED_NEW.sweeper, dst_ip: `192.0.2.${100 + index}`, dst_port: 445, action: 'deny' });
  }
  for (let index = 0; index < 20; index += 1) {
    out.push({ ...threat, event_time: at(index), recv_time: at(index), src_ip: PLANTED_NEW.scanner, signature: PLANTED_NEW.signature, severity: 5, action: 'detect' });
  }
  return out;
}

/** 목이 아는 필드 이름(별칭 제외). 원천은 `schema/model/field-index.json`이다(`catalog.ts`). */
/**
 * 목이 아는 필드: 레코드 필드 + `attacks` 원천 필드(S8). 목은 질의의 원천마다 따로 검사하지 않는다 — 원천에 없는 필드를 쓰면
 * 결과 칸이 비는 것으로 드러난다(실제 server는 원천별로 거절한다, IR 4.13).
 */
// 원천 attacks(S8)·entities(S12)의 칸도 목 집계가 안다(sources.json).
export const KNOWN_FIELDS: ReadonlySet<string> = new Set([...FIELDS_BY_NAME.keys(), ...ATTACK_FIELDS, ...ENTITY_FIELDS]);

// --- DDoS 공격 일정과 카운터 레코드 (J14: 보안 콘텐츠 화면을 server·F11 전에 볼 수 있게) -------------------------

/** 공격 하나. `endMs`가 `null`이면 아직 끝나지 않았다(종료 로그가 없다). */
export interface MockAttack {
  readonly attackId: string;
  readonly zone: string;
  readonly startMs: number;
  readonly endMs: number | null;
  readonly peakRate: number;
}

/** 공격 사이 평균 간격. 32일에 200개 남짓 — 공격 이력(A-DD3) 30일 표가 차고, 1시간 화면에도 한둘은 걸린다. */
const ATTACK_GAP_MS = 3 * 3600_000;
/** 마지막 몇 시간 안에 시작한 공격 일부는 진행 중으로 둔다(M-DD2·타임라인의 열린 막대를 볼 수 있게). */
const OPEN_ATTACK_WINDOW_MS = 2 * 3600_000;

/**
 * 공격 일정. 씨앗이 같으면 같은 일정이다. 최근 2시간에는 반드시 공격 둘(하나는 진행 중)을 둔다 — 화면을 열자마자
 * 타임라인·진행 중 표가 비어 보이지 않게.
 */
export function attackSchedule(options: LogStoreOptions): readonly MockAttack[] {
  const r = makeRandom(options.seed ^ 0x5eed);
  const attacks: MockAttack[] = [];
  const oldest = options.nowMs - options.spanDays * 86400_000;
  let at = oldest + Math.floor(r() * ATTACK_GAP_MS);
  let n = 0;
  const push = (startMs: number, durationMs: number, open: boolean): void => {
    n += 1;
    const endMs = open ? null : Math.min(options.nowMs - 1000, startMs + durationMs);
    attacks.push({
      attackId: `atk-${(0x1000 + n).toString(16)}`,
      zone: pick(ZONES, r()),
      startMs,
      endMs,
      peakRate: 20_000 + Math.floor(r() * 400_000),
    });
  };
  while (at < options.nowMs - OPEN_ATTACK_WINDOW_MS) {
    push(at, (5 + Math.floor(r() * 85)) * 60_000, false);
    at += Math.floor(ATTACK_GAP_MS * (0.3 + 1.4 * r()));
  }
  push(options.nowMs - 55 * 60_000, 25 * 60_000, false);
  push(options.nowMs - 38 * 60_000, 0, true);
  push(options.nowMs - 12 * 60_000, 0, true);
  return attacks;
}

/** 공격 보고 간격. 장비는 공격이 이어지는 동안 같은 공격을 몇 번 더 알린다(속도 표본). */
const ATTACK_REPORT_MS = 10 * 60_000;

/**
 * 공격 일정 → ddos 카테고리 레코드. 시작 알림(`attack_phase = start`, 진행 중 10분마다 한 번 더)과 끝난 공격의 종료 알림 하나.
 * 진행 중 판정(`distinct_count(attack_phase) = 1`, README §4.8)이 목에서도 맞게 그 밖의 단계 값은 쓰지 않는다.
 */
function buildAttackEvents(options: LogStoreOptions): MockEvent[] {
  const r = makeRandom(options.seed ^ 0xa77ac);
  const module = MAPPED_MODULES.find((candidate) => candidate.category === 'ddos');
  if (module === undefined) return [];
  const events: MockEvent[] = [];
  for (const attack of attackSchedule(options)) {
    const until = attack.endMs ?? options.nowMs;
    for (let t = attack.startMs, k = 0; t < until && k < 24; t += ATTACK_REPORT_MS, k += 1) {
      events.push(attackEvent(attack, 'start', t, module, r, k === 0 ? 0.5 : 0.6 + 0.4 * r(), k));
    }
    if (attack.endMs !== null) events.push(attackEvent(attack, 'end', attack.endMs, module, r, 0.1, 99));
  }
  return events;
}

function attackEvent(attack: MockAttack, phase: string, atMs: number, module: ModuleInfo, r: () => number, rateShare: number, seq: number): MockEvent {
  return {
    // 레코드마다 다른 세션 값 — 검색 페이징 검사가 세션으로 행을 가린다.
    session_id: `${attack.attackId}-${seq}`,
    event_time: new Date(atMs).toISOString(),
    recv_time: new Date(atMs + 300).toISOString(),
    device_id: deviceIdFor(DDOS_DEVICE_TYPE, r),
    device_type: DDOS_DEVICE_TYPE,
    module_id: module.code,
    category: 'ddos',
    site_id: 1,
    src_ip: ipv4(r),
    dst_ip: ipv4(r),
    proto: pick(PROTOS, r()),
    src_country: pick(COUNTRIES, r()),
    attack_id: attack.attackId,
    attack_phase: phase,
    zone: attack.zone,
    rate: Math.round(attack.peakRate * rateShare),
  };
}

/** 카운터 레코드 구간(1분). 장비가 1분마다 보내는 통계 로그를 흉내 낸다. */
const COUNTER_STEP_MS = 60_000;
/** 카운터는 최근 이틀만 만든다. DDoS 화면의 최대 기간이 24시간이고(monitor.ddos), 행 수가 빨리 커진다(분당 14행). */
const COUNTER_SPAN_MS = 2 * 86400_000;
const COUNTER_PROTOS = [6, 17, 1, 58] as const;
/** 기준선용 카운터 이력(J18): 최근 이틀 앞 8일은 1분, 그 앞 4주는 1시간 간격. */
const COUNTER_HISTORY_SPAN_MS = 28 * 86400_000;
/** 최근 이틀 앞 1분 간격 이력(지난주 선이 1분 화면과 맞게). */
const COUNTER_FINE_HISTORY_MS = 8 * 86400_000;
const COUNTER_HISTORY_STEP_MS = 3_600_000;
const DIRECTIONS = ['inbound', 'outbound'] as const;

/** 모듈 라벨 → 사전의 모듈(코드·장비 유형). A11 카운터 모듈은 사전에서 찾는다 — 없으면(옛 사전) 그 레코드를 만들지 않는다. */
function metricsModule(label: string): ModuleInfo | undefined {
  return MODULES.find((candidate) => candidate.label === label && candidate.category === 'metrics');
}

/**
 * `metrics` 카테고리 카운터 레코드(A11 매핑·펼친 모양, spec/journal/expand.md). 최근 이틀, 1분마다.
 *
 * | 모듈 | 장비 | 행 |
 * |---|---|---|
 * | bridgePort | DDoS | 합계 행(`summary = true`, `stat_ip_version = all`): 방향 × 프로토콜 × 결과(rx·tx·drop). 존 행(`summary = false`): 존 × 방향(rx) |
 * | dpxStatus · stat_system · Aips_System_Resource | DDoS · 방화벽 · IPS | 장비 자원(`cpu_usage`·`memory_usage`, %) |
 * | Aips_Interface | IPS | 결과(rx·detect·drop)별 바이트·패킷 |
 *
 * F11 전에는 실제 저장이 없으므로 목만의 값이다. 진행 중 공격이 있는 존·시각에 인바운드·차단이 오른다.
 */
export function buildCounterEvents(options: LogStoreOptions): readonly MockEvent[] {
  const r = makeRandom(options.seed ^ 0xc0ffee);
  const attacks = attackSchedule(options);
  const bridge = metricsModule('bridgePort');
  const resources = [
    { module: metricsModule('dpxStatus'), deviceType: DDOS_DEVICE_TYPE },
    { module: metricsModule('stat_system'), deviceType: 1 },
    { module: metricsModule('Aips_System_Resource'), deviceType: 5 },
  ];
  const ipsInterface = metricsModule('Aips_Interface');
  const events: MockEvent[] = [];
  const end = Math.floor(options.nowMs / COUNTER_STEP_MS) * COUNTER_STEP_MS;
  for (let t = end - COUNTER_SPAN_MS; t < end; t += COUNTER_STEP_MS) {
    const daily = 1 + 0.35 * Math.sin((t / 86400_000) * 2 * Math.PI);
    const active = attacks.filter((attack) => attack.startMs <= t && (attack.endMs ?? options.nowMs) > t);
    const base = (direction: string, zone: string | null): number => {
      const surge = direction === 'inbound' ? active.filter((attack) => zone === null || attack.zone === zone).length : 0;
      return daily * (direction === 'inbound' ? 1 : 0.55) * (1 + surge * 0.8) * (0.85 + 0.3 * r());
    };
    const record = (module: ModuleInfo, deviceType: number, extra: Record<string, FieldValue>): MockEvent => ({
      event_time: new Date(t).toISOString(),
      recv_time: new Date(t + 500).toISOString(),
      device_id: deviceIdFor(deviceType, r),
      device_type: deviceType,
      module_id: module.code,
      category: 'metrics',
      site_id: deviceType === DDOS_DEVICE_TYPE ? 1 : 0,
      ...extra,
    });
    if (bridge !== undefined) {
      for (const direction of DIRECTIONS) {
        const dropShare = direction === 'inbound' ? Math.min(0.6, 0.05 + active.length * 0.18) : 0.01;
        COUNTER_PROTOS.forEach((proto, at) => {
          const share = [0.62, 0.27, 0.08, 0.03][at] ?? 0.01;
          const rx = Math.round(base(direction, null) * share * 6.0e9);
          const parts: readonly [string, number][] = [
            ['rx', rx],
            ['drop', Math.round(rx * dropShare)],
            ['tx', Math.round(rx * (1 - dropShare))],
          ];
          for (const [outcome, bytes] of parts) {
            events.push(record(bridge, DDOS_DEVICE_TYPE, { summary: true, stat_ip_version: 'all', outcome, stat_direction: direction, proto, bytes, pkts: Math.round(bytes / 720) }));
          }
        });
        for (const zone of ZONES) {
          const bytes = Math.round(base(direction, zone) * 2.0e9);
          events.push(record(bridge, DDOS_DEVICE_TYPE, { summary: false, outcome: 'rx', stat_direction: direction, stat_zone: zone, bytes, pkts: Math.round(bytes / 720) }));
        }
      }
    }
    for (const { module, deviceType } of resources) {
      if (module === undefined) continue;
      const load = deviceType === DDOS_DEVICE_TYPE ? active.length * 12 : 0;
      // 자원 레코드는 장비마다 1분에 한 줄이다(장비별 선이 끊기지 않게).
      (SEEDED_DEVICE_IDS[deviceType] ?? []).forEach((deviceId, at) => {
        events.push({
          ...record(module, deviceType, { cpu_usage: Math.min(100, Math.round(25 + 15 * daily + load + at * 9 + 10 * r())), memory_usage: Math.round(48 + at * 6 + 8 * r()) }),
          device_id: deviceId,
        });
      });
    }
    if (ipsInterface !== undefined) {
      const rx = Math.round(daily * 1.5e9 * (0.85 + 0.3 * r()));
      for (const [outcome, bytes] of [['rx', rx], ['detect', Math.round(rx * 0.004)], ['drop', Math.round(rx * 0.002)]] as const) {
        events.push(record(ipsInterface, 5, { outcome, bytes, pkts: Math.round(bytes / 720) }));
      }
    }
  }
  // J18: 그보다 앞은 합계 행만(1분 값 × 간격 분) — 기준선(지난 4주 같은 요일·시, README §4.22)이 카운터 위젯에도
  // 표본을 갖게. 1분 행으로 만들면 행 수가 너무 커진다. 존·자원·IPS 행은 만들지 않는다(최근 이틀 화면만 쓴다).
  // 지난주 같은 시각(지난주 선)은 1분 화면과 견주므로, 최근 이틀 앞 8일은 1분 간격으로 만든다 — 시 칸만 있으면 지난주 선이 60분마다 솟는다.
  if (bridge !== undefined) {
    const minuteStart = end - COUNTER_SPAN_MS - COUNTER_FINE_HISTORY_MS;
    const hourEnd = Math.floor(minuteStart / COUNTER_HISTORY_STEP_MS) * COUNTER_HISTORY_STEP_MS;
    const steps: [number, number][] = [];
    for (let t = hourEnd - COUNTER_HISTORY_SPAN_MS; t < hourEnd; t += COUNTER_HISTORY_STEP_MS) steps.push([t, 60]);
    for (let t = hourEnd; t < end - COUNTER_SPAN_MS; t += COUNTER_STEP_MS) steps.push([t, 1]);
    for (const [t, minutes] of steps) {
      const daily = 1 + 0.35 * Math.sin((t / 86400_000) * 2 * Math.PI);
      for (const direction of DIRECTIONS) {
        const rx = Math.round(daily * (direction === 'inbound' ? 1 : 0.55) * (0.85 + 0.3 * r()) * 6.0e9 * minutes);
        for (const [outcome, bytes] of [['rx', rx], ['drop', Math.round(rx * 0.05)], ['tx', Math.round(rx * 0.95)]] as const) {
          events.push({
            event_time: new Date(t).toISOString(),
            recv_time: new Date(t + 500).toISOString(),
            device_id: deviceIdFor(DDOS_DEVICE_TYPE, r),
            device_type: DDOS_DEVICE_TYPE,
            module_id: bridge.code,
            category: 'metrics',
            site_id: 1,
            summary: true,
            stat_ip_version: 'all',
            outcome,
            stat_direction: direction,
            proto: 6,
            bytes,
            pkts: Math.round(bytes / 720),
          });
        }
      }
    }
  }
  events.push(...buildTypeContentCounters(options, attacks));
  return events.sort((a, b) => Date.parse(String(b['event_time'])) - Date.parse(String(a['event_time'])));
}

/** DDoS 방어 기능 상태 모듈(A18 PR 2 — `filter_status`를 매핑한 11개). 사전에 없는 라벨은 건너뛴다. */
const DEFENSE_MODULES = [
  'Threshold-based_Protection_DDoS_Status', 'Threshold-based_Protection_DoS_Status', 'Threshold-based_Protection_DrDoS_Status',
  'Threshold-based_Protection_Scan_Status', 'Threshold-based_Protection_Anomaly_Status', 'GeoIP_Filter_Status', 'TCP_Session_Limit',
  'Anti-Spoofing_Protection_DNS_Status', 'Anti-Spoofing_Protection_DNS_NXDomain_Status', 'Anti-Spoofing_Protection_UDP_Status',
  'Signature-based_Protection_Status',
] as const;
/** 방어 기능·포트 상태 행 간격. 1분이면 행이 너무 많다(11 모듈 × 이틀). */
const TYPE_COUNTER_STEP_MS = 5 * 60_000;

/**
 * A27(DD7·DD18): 방어 기능별 차단량(`filter_status`·`outcome = drop`)과 포트 링크·Bypass 상태(physicalPort 장비 고유 칸). 최근 이틀, 5분마다.
 * 진행 중 공격이 있을 때 앞의 세 기능(임계 DDoS·DoS·GeoIP)의 차단이 오른다. 포트 하나는 최근 40분 동안 링크가 내려가고 Bypass로 바뀐다
 * (DD18 "장비가 스스로 빠진 상태"가 목에서 보이게). 따로 씨앗을 쓴다 — 다른 카운터 값은 그대로다.
 */
function buildTypeContentCounters(options: LogStoreOptions, attacks: readonly MockAttack[]): MockEvent[] {
  const r = makeRandom(options.seed ^ 0xdd7);
  const defenses = DEFENSE_MODULES.map((label) => metricsModule(label)).filter((m): m is ModuleInfo => m !== undefined);
  const port = metricsModule('physicalPort');
  const ddosDevices = SEEDED_DEVICE_IDS[DDOS_DEVICE_TYPE] ?? [];
  const out: MockEvent[] = [];
  const end = Math.floor(options.nowMs / TYPE_COUNTER_STEP_MS) * TYPE_COUNTER_STEP_MS;
  for (let t = end - COUNTER_SPAN_MS; t < end; t += TYPE_COUNTER_STEP_MS) {
    const active = attacks.filter((attack) => attack.startMs <= t && (attack.endMs ?? options.nowMs) > t).length;
    const base = (module: ModuleInfo, deviceId: number, extra: Record<string, FieldValue>): MockEvent => ({
      event_time: new Date(t).toISOString(),
      recv_time: new Date(t + 500).toISOString(),
      device_id: deviceId,
      device_type: DDOS_DEVICE_TYPE,
      module_id: module.code,
      category: 'metrics',
      site_id: 1,
      ...extra,
    });
    for (const deviceId of ddosDevices) {
      defenses.forEach((module, at) => {
        const surge = at < 3 ? active * (3 - at) : 0;
        const bytes = Math.round((0.2 + surge) * 4.0e7 * (0.7 + 0.6 * r()));
        out.push(base(module, deviceId, { filter_status: surge > 0 ? 'blocking' : 'idle', outcome: 'drop', bytes, pkts: Math.round(bytes / 640) }));
      });
      if (port !== undefined) {
        for (let p = 1; p <= 4; p += 1) {
          const down = p === 4 && options.nowMs - t <= 40 * 60_000;
          out.push(base(port, deviceId, {
            interface_name: `port${p}`,
            nif_status: down ? 0 : 1,
            bypass: down ? '1' : '0',
            rx_error_pkts: down ? 40 + Math.floor(r() * 20) : Math.floor(r() * 2),
            rx_drop_pkts: Math.floor(r() * (down ? 500 : 5)),
          }));
        }
      }
    }
  }
  return out;
}

/**
 * 질의가 읽을 저장소를 고른다. 카운터는 다른 테이블에 저장된다(F11 `metrics` 원본) — 조건이 `category = metrics`를 맨 위
 * `and`에서 고정할 때만 카운터를 읽고, 그 밖에는 로그만 읽는다. 그래서 Dashboard 추이 같은 전체 질의에 카운터가 섞이지 않는다.
 */
export function pinsCategory(filter: unknown, category: string): boolean {
  if (typeof filter !== 'object' || filter === null) return false;
  const node = filter as Record<string, unknown>;
  if (node['op'] === 'and' && Array.isArray(node['nodes'])) {
    return node['nodes'].some((child) => pinsCategory(child, category));
  }
  const value = node['value'];
  return (
    node['op'] === 'eq' &&
    node['field'] === 'category' &&
    typeof value === 'object' &&
    value !== null &&
    (value as Record<string, unknown>)['value'] === category
  );
}
