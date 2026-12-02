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
import {
  CATALOG_FIELDS,
  FIELDS_BY_NAME,
  MAPPED_MODULES,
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

/**
 * 모니터링 화면(ops 스냅샷)의 수신 분포가 쓰는 표. 검색 쪽 목 데이터는 스키마 사전(`catalog.ts`)을 쓴다.
 * TODO(J2 후속): ops 스냅샷도 스키마 사전으로 바꾼다. 모니터링 화면은 J2 범위 밖이라 두었다.
 */
const DEVICE_TYPES = [
  { code: 1, label: 'XTG' },
  { code: 2, label: 'NGFW_C' },
  { code: 4, label: 'DPX' },
] as const;
const MODULES = [
  { code: 2101, label: 'traffic_allow' },
  { code: 2102, label: 'traffic_deny' },
  { code: 2201, label: 'security_ips' },
  { code: 3020, label: 'dpxIps' },
  { code: 3170, label: 'Attack_Start' },
] as const;

export const DEVICE_TYPE_DICTIONARY = DEVICE_TYPES;
export const MODULE_DICTIONARY = MODULES;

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
      return;
    case 'ddos':
      // v0의 ddos 모듈은 severity를 채우지 않는다(search-presets.json ddos의 $comment). 그래서 넣지 않는다.
      event['attack_id'] = `atk-${Math.floor(r() * 40).toString(16).padStart(4, '0')}`;
      event['attack_phase'] = pick(['start', 'end'] as const, r());
      event['zone'] = pick(ZONES, r());
      event['rate'] = Math.floor(r() * 100_000);
      return;
    default:
      // 카테고리 필드를 모르는 카테고리. 공통 필드만 둔다.
      return;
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
  const spanMs = options.spanDays * 86400_000;
  const events: MockEvent[] = [];
  const hostile = hostileModule();

  for (let i = 0; i < options.size; i += 1) {
    // 최신 쪽이 촘촘하도록 제곱 분포를 쓴다. 최근 1시간에도 반드시 로그가 있다.
    const frac = (i / options.size) ** 2;
    const eventMs = options.nowMs - Math.floor(frac * spanMs) - Math.floor(r() * 1000);
    const plantHostile = i % 1000 === 0;
    const module = plantHostile ? hostile : pick(MAPPED_MODULES, r());
    const deviceType = pick(module.deviceTypes, r());
    const plantIp = i % 97 === 0;
    const plantSession = i % 211 === 0;

    const event: Record<string, FieldValue> = {
      event_time: new Date(eventMs).toISOString(),
      // 수신은 이벤트보다 조금 늦다. recv_time 기준 질의(Q11)도 결과가 나온다.
      recv_time: new Date(eventMs + 200 + Math.floor(r() * 1500)).toISOString(),
      device_id: 11 + Math.floor(r() * 6),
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

  // event_time 내림차순. 기본 정렬이 최신순이다 (data-query.yaml SearchRequestDsl.sort).
  return events.sort(
    (a, b) => Date.parse(String(b['event_time'])) - Date.parse(String(a['event_time'])),
  );
}

/** 목이 아는 필드 이름(별칭 제외). 원천은 `schema/model/field-index.json`이다(`catalog.ts`). */
export const KNOWN_FIELDS: ReadonlySet<string> = new Set(FIELDS_BY_NAME.keys());
