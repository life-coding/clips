/**
 * 침해 확인 흐름(J31, docs/ui/core-flow.md §1 시나리오)을 목에서 재현하는 사건 하나.
 *
 * 외부 IP 하나가 방화벽(씨앗 장비 1)에서 대량 차단되고, 그 사이 웹 서버 443으로 **허용**된 기록이 섞이며, 같은 시간 IPS(씨앗 장비 2)가
 * 같은 출발지를 SQL Injection 시도로 잡는다. 허용 직후 같은 방화벽에 WAS → DB(3306) 줄이 있다 — 앞뒤 로그(CF-D9·D10)에서 눈에 띄어야 한다.
 *
 * - **시각은 목 프로세스가 뜬 때를 기준으로 고정**한다(`INCIDENT_START_MS`). 로그는 5분마다 지금 시각으로 다시 만들지만(state.ts),
 *   알람(alerts.ts)의 `first_at`과 근거 로그가 어긋나지 않게 사건은 움직이지 않는다. 사건은 시작 뒤 1시간 동안 이어지고 그 뒤 멈춘다.
 * - 값은 전부 가짜다: 출발지는 벤치마크 대역(RFC 2544 `198.18.0.0/15` — 무작위 로그가 만들지 않는 대역이라 "90일 안 처음 본 IP"가 참이다),
 *   내부 주소는 사설 대역(RFC 1918)이다. 실제 장비 형식을 흉내 내지 않은 `key=value` 원본 줄을 붙인다.
 * - 원본(`raw`)은 레코드 칸이 아니라 따로 둔다(`RAW_TEXT`) — 레코드 필드 집합은 스키마 필드 목록과 같아야 한다(log-store.ts).
 */
import { MAPPED_MODULES, type ModuleInfo } from './catalog.ts';
import type { FieldValue, MockEvent } from './log-store.ts';

/** 사건의 주인공들. 화면 시험·알람 목이 같은 값을 쓴다. */
export const INCIDENT = {
  srcIp: '198.18.0.45',
  /** 방화벽 hq-fw-01, IPS hq-ips-01 (registry.ts 씨앗 장비 번호). */
  fwDeviceId: 1,
  ipsDeviceId: 2,
  fwDeviceType: 1,
  ipsDeviceType: 5,
  web: '10.10.20.15',
  db: '192.168.50.10',
  signature: 'SQL Injection Attempt',
  /** 첫 허용이 차단 시작보다 이만큼 앞선다(처음 본 시각). */
  firstSeenLeadMs: 4 * 60_000 - 2_000,
  /** 큰 응답이 간 허용(차단 시작 뒤). 앞뒤 로그의 기준 줄이다. */
  keyAllowOffsetMs: 2 * 60_000 + 17_208,
  lengthMs: 60 * 60_000,
} as const;

/** 사건 시작(첫 차단) 시각: 목이 뜬 시각의 분 경계에서 6분 전. 프로세스 동안 바뀌지 않는다. */
export const INCIDENT_START_MS = Math.floor(Date.now() / 60_000) * 60_000 - 6 * 60_000;

/** 레코드 → 받은 줄 그대로(원본). 무작위 로그에는 없다(`raw = null`, 저장소가 원본을 보관하지 않는 경우). */
export const RAW_TEXT = new WeakMap<MockEvent, string>();

/** 차단 대상(내부 14곳) — 포트를 섞어 "어디로" 요약과 상위 3이 나오게. */
const DENY_TARGETS: readonly (readonly [string, number])[] = [
  ['10.10.20.15', 22], ['10.10.20.31', 22], ['10.10.20.44', 3389], ['10.10.20.15', 22], ['10.10.20.31', 443],
  ['10.10.20.52', 445], ['10.10.20.15', 3389], ['10.10.20.61', 22], ['10.10.20.31', 22], ['10.10.20.72', 23],
  ['10.10.20.44', 3389], ['10.10.20.83', 22], ['10.10.20.91', 445], ['10.10.20.15', 22], ['10.10.20.102', 21],
  ['10.10.20.110', 22], ['10.10.20.121', 8080], ['10.10.20.130', 22], ['10.10.20.141', 3306],
];

function moduleFor(category: string, deviceType: number): ModuleInfo | undefined {
  return MAPPED_MODULES.find((module) => module.category === category && module.deviceTypes.includes(deviceType));
}

const MONTHS = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'] as const;

/** syslog 머리(RFC 3164 모양, UTC). 장비 시간대는 목에서 따지지 않는다. */
function syslogHead(ms: number, host: string): string {
  const d = new Date(ms);
  const pad = (n: number): string => String(n).padStart(2, '0');
  return `<134>${MONTHS[d.getUTCMonth()]} ${String(d.getUTCDate()).padStart(2, ' ')} ${pad(d.getUTCHours())}:${pad(d.getUTCMinutes())}:${pad(d.getUTCSeconds())} ${host}`;
}

interface TrafficSpec {
  readonly atMs: number;
  readonly action: 'allow' | 'deny';
  readonly src: string;
  readonly srcPort: number;
  readonly dst: string;
  readonly dstPort: number;
  readonly policy: string;
  readonly bytes: number;
  readonly session: number;
  readonly zones: readonly [string, string];
}

/**
 * 사건 레코드를 만든다. `nowMs`(저장소를 만든 시각) 뒤의 레코드는 만들지 않는다 — 앞날의 로그가 섞이지 않게.
 * 시각이 고정이라 같은 `nowMs`면 같은 결과다(저장소 기억 `STORE_CACHE`와 맞는다). `afterMs`를 주면 그 뒤(초과)의 레코드만 만든다 —
 * 저장소를 만든 뒤 지금까지 새로 "들어온" 사건 로그를 덧붙일 때 쓴다(state.ts `events`).
 */
export function buildIncidentEvents(nowMs: number, afterMs = Number.NEGATIVE_INFINITY): MockEvent[] {
  const traffic = moduleFor('traffic', INCIDENT.fwDeviceType);
  const threat = moduleFor('threat', INCIDENT.ipsDeviceType);
  if (traffic === undefined || threat === undefined) return [];
  const start = INCIDENT_START_MS;
  const out: MockEvent[] = [];

  const push = (event: Record<string, FieldValue>, raw: string): void => {
    const at = Date.parse(String(event['event_time']));
    if (at > nowMs || at <= afterMs) return;
    out.push(event);
    RAW_TEXT.set(event, raw);
  };

  const fw = (spec: TrafficSpec): void => {
    const event: Record<string, FieldValue> = {
      event_time: new Date(spec.atMs).toISOString(),
      recv_time: new Date(spec.atMs + 300).toISOString(),
      device_id: INCIDENT.fwDeviceId,
      device_type: INCIDENT.fwDeviceType,
      module_id: traffic.code,
      category: 'traffic',
      site_id: 0,
      src_ip: spec.src,
      src_port: spec.srcPort,
      dst_ip: spec.dst,
      dst_port: spec.dstPort,
      proto: 6,
      bytes: spec.bytes,
      pkts: Math.max(1, Math.round(spec.bytes / 1400)),
      src_country: spec.src === INCIDENT.srcIp ? 'US' : 'KR',
      session_id: `fw-${spec.session}`,
      action: spec.action,
      policy: spec.policy,
      app: spec.dstPort === 443 ? 'HTTPS' : spec.dstPort === 22 ? 'SSH' : 'RDP',
      src_zone: spec.zones[0],
      dst_zone: spec.zones[1],
      duration_s: spec.action === 'allow' ? 9 : 0,
    };
    const raw =
      `${syslogHead(spec.atMs, 'hq-fw-01')} type=traffic action=${spec.action === 'allow' ? 'accept' : 'deny'} policy="${spec.policy}"` +
      ` srcip=${spec.src} srcport=${spec.srcPort} srcintf=${spec.zones[0]} dstip=${spec.dst} dstport=${spec.dstPort} dstintf=${spec.zones[1]}` +
      ` proto=6 sessionid=${spec.session} sentbyte=${Math.round(spec.bytes * 0.0035)} rcvdbyte=${spec.bytes}`;
    push(event, raw);
  };

  let session = 88_412_000;
  // 1. 허용: 차단 시작 4분 전 첫 허용(처음 본 시각) → 차단 중에도 443 허용이 섞인다. 키 줄은 큰 응답(1.2 MB).
  const keyAt = start + INCIDENT.keyAllowOffsetMs;
  for (let k = 0; k < 24; k += 1) {
    // 허용은 큰 응답 줄(키 줄)보다 앞에서 끝난다 — 키 줄이 가장 최근 허용이라 "드문 처분 먼저" 목록의 첫 줄이 된다(시안 흐름).
    const atMs = k === 0 ? start - INCIDENT.firstSeenLeadMs : start - 3 * 60_000 + k * 11_000 + (k % 3) * 211;
    if (Math.abs(atMs - keyAt) < 1_500) continue;
    fw({ atMs, action: 'allow', src: INCIDENT.srcIp, srcPort: 51_000 + k * 7, dst: INCIDENT.web, dstPort: 443, policy: 'wan-to-dmz', bytes: 3_000 + k * 517, session: session++, zones: ['untrust', 'dmz'] });
  }
  fw({ atMs: keyAt, action: 'allow', src: INCIDENT.srcIp, srcPort: 51_544, dst: INCIDENT.web, dstPort: 443, policy: 'wan-to-dmz', bytes: 1_203_339, session: 88_412_731, zones: ['untrust', 'dmz'] });
  // 2. 키 줄 앞뒤(같은 장비): 내부 사용자의 웹 접속, 허용 직후 WAS → DB 3306, 다른 출발지 차단.
  fw({ atMs: keyAt - 231, action: 'allow', src: '10.10.30.8', srcPort: 52_211, dst: INCIDENT.web, dstPort: 443, policy: 'lan-to-dmz', bytes: 18_220, session: session++, zones: ['trust', 'dmz'] });
  fw({ atMs: keyAt - 94, action: 'deny', src: '198.51.100.9', srcPort: 6_112, dst: '10.10.0.20', dstPort: 53, policy: 'deny-all', bytes: 0, session: session++, zones: ['untrust', 'trust'] });
  fw({ atMs: keyAt + 93, action: 'allow', src: INCIDENT.web, srcPort: 41_877, dst: INCIDENT.db, dstPort: 3306, policy: 'dmz-to-db', bytes: 1_188_004, session: session++, zones: ['dmz', 'trust'] });
  fw({ atMs: keyAt + 280, action: 'allow', src: '10.10.30.12', srcPort: 50_102, dst: INCIDENT.web, dstPort: 443, policy: 'lan-to-dmz', bytes: 9_310, session: session++, zones: ['trust', 'dmz'] });

  // 3. 차단: 시작부터 1시간, 0.38~0.53초 간격(분당 110~160건). 내부 14곳으로 흩어진다.
  const end = Math.min(nowMs, start + INCIDENT.lengthMs);
  for (let atMs = start, k = 0; atMs < end; k += 1) {
    const [dst, dstPort] = DENY_TARGETS[k % DENY_TARGETS.length] ?? ['10.10.20.15', 22];
    fw({ atMs, action: 'deny', src: INCIDENT.srcIp, srcPort: 38_820 + (k % 20_000), dst, dstPort, policy: 'deny-all', bytes: 0, session: session++, zones: ['untrust', 'dmz'] });
    atMs += 380 + ((k * 37) % 7) * 25;
  }

  // 4. IPS 탐지 37건: 시작 1분 30초 뒤부터 3분 반 동안, 같은 출발지 → 웹 서버 443.
  for (let k = 0; k < 37; k += 1) {
    const atMs = start + 90_000 + k * 5_700;
    const event: Record<string, FieldValue> = {
      event_time: new Date(atMs).toISOString(),
      recv_time: new Date(atMs + 400).toISOString(),
      device_id: INCIDENT.ipsDeviceId,
      device_type: INCIDENT.ipsDeviceType,
      module_id: threat.code,
      category: 'threat',
      site_id: 0,
      src_ip: INCIDENT.srcIp,
      src_port: 51_100 + k,
      dst_ip: INCIDENT.web,
      dst_port: 443,
      proto: 6,
      bytes: 1_400 + k * 13,
      pkts: 3,
      src_country: 'US',
      session_id: `ips-${7_700 + k}`,
      action: 'detect',
      signature: INCIDENT.signature,
      threat_category: 'exploit',
      severity: 5,
      url: '/login',
    };
    push(
      event,
      `${syslogHead(atMs, 'hq-ips-01')} type=threat action=detect sig="${INCIDENT.signature}" severity=high srcip=${INCIDENT.srcIp} srcport=${51_100 + k} dstip=${INCIDENT.web} dstport=443 url="/login"`,
    );
  }
  return out;
}
