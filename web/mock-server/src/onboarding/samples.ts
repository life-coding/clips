/**
 * 목의 미등록 로그 후보 4종과 가짜 원본.
 *
 * **실제 고객 로그가 아니다**(AGENTS.md §8). 제품·벤더 이름은 지어낸 것이고, 주소는 문서용 대역
 * (RFC 5737: 192.0.2.0/24, 198.51.100.0/24, 203.0.113.0/24)과 사설 대역만 쓴다. 사용자 이름은 `*.test`다.
 * 시드가 같으면 같은 원본이 나온다 — 테스트가 값으로 단정할 수 있다.
 */
import { createHash } from 'node:crypto';
import type { ListenerProtocol, LogSample } from '@web/api-client';

/**
 * 후보 ID. S5부터 server는 후보 키(장비, 로그 유형, 모듈 칸 값)에서 결정적인 32자 16진수를 만든다(ops-metrics.yaml
 * `CandidateCounter.candidate_id`). 목은 읽기 쉬운 이름에서 같은 모양을 만든다 — 테스트는 `seedId('cand-…')`로 부른다.
 */
export function seedId(name: string): string {
  return createHash('md5').update(name).digest('hex');
}

export interface CandidateSeed {
  readonly id: string;
  readonly listener: { readonly protocol: ListenerProtocol; readonly port: number };
  readonly senders: readonly string[];
  /** 이 후보를 보낸 등록 장비(S5 후보 키). 목 장비 대장의 씨앗 id다. */
  readonly deviceId: number;
  /** 이 줄을 거절한(맞는 모듈이 없던) 로그 유형(S5 후보 키). */
  readonly rejectedBy: string | null;
  /** 모듈을 가르는 칸에서 읽은 값(S5 후보 키). */
  readonly moduleValue: string | null;
  /** 격리 보관(최근 7일) 줄 수(목의 시작값). */
  readonly quarantinedLines: number;
  readonly suggestedName: string | null;
  /** 카운터 시작 시점의 건수(목이 그럴듯한 숫자로 시작하게). */
  readonly eventCount: number;
  /** 초당 들어오는 건수. 카운터와 스트림이 이 값으로 늘어난다. */
  readonly ratePerSec: number;
  /** 처음 본 시각이 "지금"보다 얼마나 앞인가(ms). */
  readonly firstSeenAgoMs: number;
  readonly lastSeenAgoMs: number;
  readonly make: (index: number, rand: () => number, atMs: number) => string;
}

/** 결정적 난수(mulberry32). 통계용 분포라 암호학적 난수가 필요 없다(docs/coding-rules.md §3.6). */
export function seededRandom(seed: number): () => number {
  let state = seed >>> 0;
  return () => {
    state = (state + 0x6d2b79f5) >>> 0;
    let t = state;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

const pick = <T,>(items: readonly T[], rand: () => number): T => items[Math.floor(rand() * items.length) % items.length] as T;
const int = (rand: () => number, min: number, max: number): number => min + Math.floor(rand() * (max - min + 1));

const MONTHS = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];

/** RFC 3164 머리 시각(`Dec  3 10:00:00`). */
function syslogTime(atMs: number): string {
  const d = new Date(atMs);
  const day = String(d.getUTCDate()).padStart(2, ' ');
  const hms = d.toISOString().slice(11, 19);
  return `${MONTHS[d.getUTCMonth()]} ${day} ${hms}`;
}

const HOURS_MS = 3_600_000;

export const CANDIDATE_SEEDS: readonly CandidateSeed[] = [
  {
    id: seedId('cand-cef-edgewall'),
    deviceId: 1,
    rejectedBy: 'xtg-syslog-csv-v1',
    moduleValue: 'CEF:0',
    quarantinedLines: 1240,
    ratePerSec: 5,
    listener: { protocol: 'udp', port: 514 },
    senders: ['198.51.100.10', '198.51.100.11'],
    suggestedName: 'Examplenet EdgeWall',
    eventCount: 182_340,
    firstSeenAgoMs: 26 * HOURS_MS,
    lastSeenAgoMs: 4_000,
    make: (index, rand, atMs) => {
      const deny = rand() < 0.3;
      const sig = deny ? '200' : '100';
      const name = deny ? 'Connection denied' : 'Connection allowed';
      const proto = pick(['TCP', 'UDP'], rand);
      const ext = [
        `rt=${atMs}`,
        `src=10.20.${int(rand, 0, 9)}.${int(rand, 2, 250)}`,
        `spt=${int(rand, 1024, 65000)}`,
        `dst=203.0.113.${int(rand, 2, 250)}`,
        `dpt=${pick([443, 80, 53, 22, 3389], rand)}`,
        `proto=${proto}`,
        `act=${deny ? 'deny' : 'allow'}`,
        `in=${int(rand, 40, 90_000)}`,
        `out=${int(rand, 40, 20_000)}`,
        `deviceDirection=${int(rand, 0, 1)}`,
        'cs1Label=policy',
        `cs1=rule-${int(rand, 1, 40)}`,
        `msg=${name} by rule`,
      ].join(' ');
      return `<134>${syslogTime(atMs)} edge-fw-0${(index % 2) + 1} CEF:0|Examplenet|EdgeWall|7.2|${sig}|${name}|${deny ? 5 : 3}|${ext}`;
    },
  },
  {
    id: seedId('cand-json-cloudaudit'),
    deviceId: 1,
    rejectedBy: 'xtg-syslog-csv-v1',
    moduleValue: null,
    quarantinedLines: 320,
    ratePerSec: 1,
    listener: { protocol: 'http', port: 8088 },
    senders: ['192.0.2.50'],
    suggestedName: null,
    eventCount: 9_412,
    firstSeenAgoMs: 72 * HOURS_MS,
    lastSeenAgoMs: 60_000,
    make: (index, rand, atMs) => {
      const operation = pick(['CreateUser', 'DeleteBucket', 'ListObjects', 'UpdatePolicy', 'GetObject'], rand);
      const failed = rand() < 0.1;
      const record: Record<string, unknown> = {
        eventTime: new Date(atMs).toISOString(),
        eventName: operation,
        eventSource: 'storage.example-cloud.test',
        region: pick(['region-1', 'region-2'], rand),
        sourceIPAddress: `203.0.113.${int(rand, 2, 250)}`,
        userIdentity: { type: 'User', userName: pick(['alice.test', 'bob.test', 'ci-bot.test'], rand) },
        requestId: `req-${String(index).padStart(6, '0')}`,
        readOnly: operation.startsWith('List') || operation.startsWith('Get'),
      };
      if (failed) record['errorCode'] = 'AccessDenied';
      return JSON.stringify(record);
    },
  },
  {
    id: seedId('cand-kv-vpn'),
    deviceId: 2,
    rejectedBy: 'aips-leef2-v1',
    moduleValue: 'vpn',
    quarantinedLines: 86,
    ratePerSec: 0.5,
    listener: { protocol: 'tcp', port: 1514 },
    senders: ['198.51.100.40'],
    suggestedName: null,
    eventCount: 3_120,
    firstSeenAgoMs: 8 * HOURS_MS,
    lastSeenAgoMs: 120_000,
    make: (_index, rand, atMs) => {
      const action = pick(['login', 'login', 'logout'], rand);
      const status = action === 'login' && rand() < 0.2 ? 'failure' : 'success';
      const time = new Date(atMs).toISOString().slice(0, 19).replace('T', ' ');
      return (
        `<134>${syslogTime(atMs)} vpn-gw-01 time="${time}" user=${pick(['carol.test', 'dave.test', 'erin.test'], rand)} ` +
        `srcip=198.51.100.${int(rand, 2, 250)} assigned_ip=10.8.0.${int(rand, 2, 250)} action=${action} status=${status} ` +
        `duration=${action === 'logout' ? int(rand, 60, 36_000) : 0}`
      );
    },
  },
  {
    id: seedId('cand-csv-unknown'),
    deviceId: 3,
    rejectedBy: 'dpx-csv-v3',
    moduleValue: '77',
    quarantinedLines: 0,
    ratePerSec: 0.2,
    listener: { protocol: 'udp', port: 5514 },
    senders: ['10.30.0.7'],
    suggestedName: null,
    eventCount: 640,
    firstSeenAgoMs: 3 * HOURS_MS,
    lastSeenAgoMs: 900_000,
    make: (_index, rand, atMs) =>
      [
        new Date(atMs).toISOString(),
        String(int(rand, 4000, 4999)),
        pick(['OK', 'OK', 'WARN', 'ERR'], rand),
        String(int(rand, 1, 32)),
        (rand() * 2).toFixed(2),
        pick(['ZONE-A', 'ZONE-B'], rand),
        '',
      ].join(','),
  },
];

/** 원본 한 건 상한. 명세 `LogSample.raw`의 maxLength와 같다. */
const MAX_RAW_CHARS = 8192;

/**
 * 스트림으로 보낼 원본 한 건을 만든다. **저장하지 않는다** — 구독자에게 보내고 버린다(log-onboarding.yaml §미등록 로그는 저장하지 않는다).
 */
export function makeEvent(seed: CandidateSeed, sequence: number, rand: () => number, atMs: number): LogSample {
  const raw = seed.make(sequence, rand, atMs);
  return {
    id: `${seed.id}-${atMs.toString(36)}-${sequence.toString(36)}`.slice(0, 64),
    candidate_id: seed.id,
    received_at: new Date(atMs).toISOString(),
    sender_ip: seed.senders[sequence % seed.senders.length] ?? '192.0.2.1',
    listener: { ...seed.listener },
    raw: raw.slice(0, MAX_RAW_CHARS),
    raw_truncated: raw.length > MAX_RAW_CHARS,
    size_bytes: Buffer.byteLength(raw),
  };
}
