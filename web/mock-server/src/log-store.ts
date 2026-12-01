/**
 * 목 로그 저장소.
 *
 * **"그럴듯한" 값이 아니라 명세의 제약을 지키는 값을 만든다** (J1 "목 데이터").
 * - 시각은 RFC 3339 UTC, 반열린 구간 `[from, to)`로 걸러진다 (common.yaml §3).
 * - 필드 이름은 `GET /api/v1/logs/fields`가 돌려주는 목록과 **같은 집합**이다.
 *   화면이 명세에 없는 필드를 쓰지 못하게 하려면 목도 그 집합만 내려야 한다.
 * - 난수는 씨앗 기반이라 같은 질의가 항상 같은 결과를 준다(커서 페이징·비교 모드 전제).
 */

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

const ACTIONS = ['allow', 'deny', 'drop', 'reset'] as const;
const CATEGORIES = ['traffic', 'threat', 'auth_vpn', 'system', 'ddos'] as const;
const PROTOS = ['tcp', 'udp', 'icmp'] as const;
const POLICIES = ['wan-to-dmz', 'lan-to-wan', 'vpn-in', 'deny-all'] as const;
const SIGNATURES = [
  'ET SCAN Possible SSH Scan',
  'SQL Injection Attempt',
  'EXPLOIT SMB RCE',
  'Credential Stuffing',
  'DNS Tunneling',
  'Port Sweep',
] as const;
const COUNTRIES = ['KR', 'CN', 'US', 'RU', 'JP', 'DE'] as const;
// 개인정보처럼 보이는 값을 넣지 않는다 (docs/coding-rules.md §3.5).
// 계정 이름은 사람 이름이 아니라 명백한 가짜 값이다.
const USERS = ['test-user-01', 'test-user-02', 'svc-scanner', 'svc-backup'] as const;
const URLS = [
  'https://portal.example.com/login',
  'https://portal.example.com/api/v1/session',
  'https://cdn.example.com/assets/app.js',
  'https://mail.example.com/login?next=/inbox',
] as const;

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
const DEVICE_TYPES = [
  { code: 1, label: 'XTG' },
  { code: 2, label: 'SecureGate' },
  { code: 3, label: 'WAF' },
] as const;
const MODULES = [
  { code: 101, label: 'traffic' },
  { code: 102, label: 'ips' },
  { code: 103, label: 'vpn' },
  { code: 104, label: 'system' },
  { code: 105, label: 'ddos' },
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

export function buildEvents(options: LogStoreOptions): readonly MockEvent[] {
  const r = makeRandom(options.seed);
  const spanMs = options.spanDays * 86400_000;
  const events: MockEvent[] = [];

  for (let i = 0; i < options.size; i += 1) {
    // 최신 쪽이 촘촘하도록 제곱 분포를 쓴다. 최근 1시간에도 반드시 로그가 있다.
    const frac = (i / options.size) ** 2;
    const eventMs = options.nowMs - Math.floor(frac * spanMs) - Math.floor(r() * 1000);
    const category = pick(CATEGORIES, r());
    const device = pick(DEVICE_TYPES, r());
    const module = pick(MODULES, r());
    const plantIp = i % 97 === 0;
    const plantSession = i % 211 === 0;

    const event: Record<string, FieldValue> = {
      event_time: new Date(eventMs).toISOString(),
      // 수신은 이벤트보다 조금 늦다. recv_time 기준 질의(Q11)도 결과가 나온다.
      recv_time: new Date(eventMs + 200 + Math.floor(r() * 1500)).toISOString(),
      device_id: 11 + Math.floor(r() * 6),
      device_type: device.code,
      module_id: module.code,
      category,
      action: pick(ACTIONS, r()),
      src_ip: plantIp ? PLANTED.srcIp : ipv4(r),
      src_port: 1024 + Math.floor(r() * 64000),
      dst_ip: ipv4(r),
      dst_port: pick([80, 443, 445, 22, 3389, 53], r()),
      proto: pick(PROTOS, r()),
      bytes: Math.floor(r() * 2_000_000),
      pkts: 1 + Math.floor(r() * 2000),
      policy: pick(POLICIES, r()),
      severity: 1 + Math.floor(r() * 8),
      src_country: pick(COUNTRIES, r()),
      session_id: plantSession ? PLANTED.sessionId : `s-${i.toString(16).padStart(8, '0')}`,
    };

    // 카테고리별 필드 (공통 모델 3계층: 모든 행이 같은 필드를 갖지 않는다).
    if (category === 'threat' || category === 'ddos') {
      event['signature'] = pick(SIGNATURES, r());
    }
    if (category === 'auth_vpn') {
      event['user'] = pick(USERS, r());
    }
    if (category === 'traffic' && r() < 0.4) {
      event['url'] = pick(URLS, r());
    }

    // 1000건마다 한 건은 적대적 값으로 둔다. 화면의 이스케이프를 확인하는 자리다.
    if (i % 1000 === 0) {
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

/** 목이 아는 필드와 타입. `GET /api/v1/logs/fields`의 원천이다. */
export const FIELD_CATALOG: readonly {
  name: string;
  type:
    | 'string'
    | 'int32'
    | 'int64'
    | 'double'
    | 'bool'
    | 'ip'
    | 'country'
    | 'timestamp'
    | 'string[]'
    | 'int64[]';
  tier: 'common' | 'category' | 'device';
  category?: string;
  aggregatable?: boolean;
  labelDictionary?: string;
}[] = [
  { name: 'event_time', type: 'timestamp', tier: 'common' },
  { name: 'recv_time', type: 'timestamp', tier: 'common' },
  { name: 'device_id', type: 'int64', tier: 'common' },
  { name: 'device_type', type: 'int32', tier: 'common', labelDictionary: 'device_type' },
  { name: 'module_id', type: 'int32', tier: 'common', labelDictionary: 'module' },
  { name: 'category', type: 'string', tier: 'common' },
  { name: 'action', type: 'string', tier: 'common' },
  { name: 'src_ip', type: 'ip', tier: 'common' },
  { name: 'src_port', type: 'int32', tier: 'common' },
  { name: 'dst_ip', type: 'ip', tier: 'common' },
  { name: 'dst_port', type: 'int32', tier: 'common' },
  { name: 'proto', type: 'string', tier: 'common' },
  { name: 'bytes', type: 'int64', tier: 'common' },
  { name: 'pkts', type: 'int64', tier: 'common' },
  { name: 'policy', type: 'string', tier: 'category', category: 'traffic' },
  { name: 'severity', type: 'int32', tier: 'common' },
  { name: 'src_country', type: 'country', tier: 'common' },
  { name: 'session_id', type: 'string', tier: 'common' },
  { name: 'signature', type: 'string', tier: 'category', category: 'threat' },
  { name: 'user', type: 'string', tier: 'category', category: 'auth_vpn' },
  { name: 'url', type: 'string', tier: 'category', category: 'traffic' },
];

export const KNOWN_FIELDS: ReadonlySet<string> = new Set(FIELD_CATALOG.map((f) => f.name));
