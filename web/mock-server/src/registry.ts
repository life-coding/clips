/**
 * 장비 대장·설정 리비전 목 (spec/openapi/device-registry.yaml, ingest-config.yaml `getConfigRevision`, S5).
 *
 * server(H9)와 같은 규칙으로 거절한다: 이름 중복 `409 name-conflict`, 식별 키 중복 `409 key-conflict`(호스트 이름·헤더 ID는 대소문자
 * 무시), 키 32개 `422 too-many-keys`, 식별 방법에 필요한 키 `422 ident-mode-incomplete`, 모르는 장비 유형·로그 유형·시간대
 * `422 unknown-reference`, 장비 10,000대·토큰 2개 `422 limit-exceeded`, 삭제된 장비 `409 deleted`. 사이트는 범위만 본다(H9와 같다 —
 * 조직 대장이 없다).
 *
 * ingest는 없다. 바꾸는 요청마다 리비전을 올리고, "ingest"가 `APPLY_DELAY_MS` 뒤에 그 리비전을 적용한 것으로 친다 — 화면의
 * `pending` → `listening`, 리비전 `applying` → `in_sync`를 실제처럼 볼 수 있게. 메모리에만 있고 목을 다시 띄우면 처음으로 돌아간다.
 */
import { createHash, randomBytes } from 'node:crypto';
import { readdirSync, readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import type { DeviceRegistryComponents, IngestConfigComponents } from '@web/api-client';
import { dictionary } from './catalog.ts';
import { HttpProblem, badRequest, notFound, type ProblemItem } from './problems.ts';

type Device = DeviceRegistryComponents['schemas']['Device'];
type DeviceSpec = DeviceRegistryComponents['schemas']['DeviceSpec'];
type DeviceListResponse = DeviceRegistryComponents['schemas']['DeviceListResponse'];
type DeviceTokenView = DeviceRegistryComponents['schemas']['DeviceToken'];
type IssuedTokenBody = DeviceRegistryComponents['schemas']['IssuedDeviceToken'];
type IdentMode = DeviceRegistryComponents['schemas']['IdentMode'];
type MatchKeys = DeviceRegistryComponents['schemas']['MatchKeys'];
type UnregisteredSource = DeviceRegistryComponents['schemas']['UnregisteredSource'];
type UnregisteredListResponse = DeviceRegistryComponents['schemas']['UnregisteredListResponse'];
type DeviceReceiveStatus = DeviceRegistryComponents['schemas']['DeviceReceiveStatus'];
type DeviceStatusListResponse = DeviceRegistryComponents['schemas']['DeviceStatusListResponse'];
type DeviceType = DeviceRegistryComponents['schemas']['DeviceType'];
type DeviceTypeListResponse = DeviceRegistryComponents['schemas']['DeviceTypeListResponse'];
type ConfigRevisionStatus = IngestConfigComponents['schemas']['ConfigRevisionStatus'];

/** "ingest"가 새 리비전을 적용하기까지 걸리는 시간(목). 명세의 반영 목표는 5초(IC-N8)다. */
export const APPLY_DELAY_MS = 1500;
/** 콘텐츠 바닥(`schema_version`). 리비전은 그 + 1부터다(IC-D12). */
export const CONTENT_SCHEMA_VERSION = 3;
/** `receiving`과 `stale`을 가르는 기준(device-registry.yaml 기본 300초). */
const STALE_AFTER_SECONDS = 300;
const MAX_DEVICES = 10_000;
const MAX_MATCH_KEYS = 32;
const MAX_TOKENS = 2;
const UNREGISTERED_LIMIT_PER_INGEST = 65_536;
const DEFAULT_LIMIT = 100;
const MAX_LIMIT = 1000;
const IDENT_MODES: readonly IdentMode[] = ['ip', 'hostname_first', 'header_id_first'];
const IPV4 = /^(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}$/;
const IPV6 = /^[0-9A-Fa-f:]{2,39}$/;
const PRINTABLE = /^[!-~]+$/;
const TIMEZONE = /^[A-Za-z][A-Za-z0-9_+-]*(\/[A-Za-z0-9_+-]+)*$/;
const LOG_TYPE_REF = /^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$/;
const DEVICE_SPEC_KEYS = new Set(['name', 'device_type_code', 'site_id', 'ident_mode', 'match', 'log_type_id', 'timezone', 'enabled']);
const MATCH_KEYS = ['source_ips', 'hostnames', 'header_ids', 'allowed_sources'] as const;

const iso = (ms: number): string => new Date(ms).toISOString();

// --- 설정 리비전 --------------------------------------------------------------

/**
 * 전역 리비전 하나(IC-D11). 바꾸는 요청마다 1 올리고 만든 시각을 남긴다. ingest(목)는 `APPLY_DELAY_MS`가 지난 리비전까지 적용한 것으로 본다.
 */
export class ConfigRevision {
  private readonly history: { readonly revision: number; readonly atMs: number }[];

  constructor(nowMs: number) {
    this.history = [{ revision: CONTENT_SCHEMA_VERSION + 1, atMs: nowMs - APPLY_DELAY_MS }];
  }

  get current(): number {
    return this.history[this.history.length - 1]!.revision;
  }

  /** 리비전을 올리고 새 값을 돌려준다. 이력은 최근 64개만 남긴다(명세: 최근 N개). */
  bump(nowMs: number): number {
    const next = this.current + 1;
    this.history.push({ revision: next, atMs: nowMs });
    if (this.history.length > 64) this.history.shift();
    return next;
  }

  /** ingest(목)가 지금 적용한 리비전. */
  applied(nowMs: number): number {
    let applied = this.history[0]!.revision;
    for (const entry of this.history) if (entry.atMs + APPLY_DELAY_MS <= nowMs) applied = entry.revision;
    return applied;
  }

  updatedAt(): number {
    return this.history[this.history.length - 1]!.atMs;
  }

  /** `GET /api/v1/ingest/config/revision`. */
  status(nowMs: number, instances: readonly string[]): ConfigRevisionStatus {
    const applied = this.applied(nowMs);
    const state = applied >= this.current ? 'in_sync' : 'applying';
    const names = instances.length === 0 ? [undefined] : instances;
    return {
      server_revision: this.current,
      content_schema_version: CONTENT_SCHEMA_VERSION,
      updated_at: iso(this.updatedAt()),
      ingests: names.map((instance) => ({
        process: 'ingest',
        ...(instance === undefined ? {} : { instance }),
        state,
        applied_revision: applied,
        source: 'server',
        last_attempted_revision: applied,
        last_error: null,
        last_report_at: iso(nowMs - 1000),
        last_poll_at: iso(nowMs - 500),
      })),
    };
  }
}

// --- 장비 유형 (콘텐츠) ---------------------------------------------------------

const here = dirname(fileURLToPath(import.meta.url));

/** 콘텐츠의 파서 정의에서 (로그 유형 id, 장비 유형 이름들)을 읽는다 — server(H9 `ContentPack`)와 같은 출처다. */
function loadParsers(): readonly { readonly id: string; readonly deviceTypes: readonly string[] }[] {
  const dir = resolve(here, '../../../schema/parsers');
  return readdirSync(dir)
    .filter((file) => file.endsWith('.json') && file !== 'parse-rules.json')
    .sort()
    .map((file) => {
      const parsed = JSON.parse(readFileSync(resolve(dir, file), 'utf8')) as {
        id?: unknown;
        select?: { device_types?: unknown };
      };
      const types = Array.isArray(parsed.select?.device_types) ? parsed.select.device_types.filter((t): t is string => typeof t === 'string') : [];
      return { id: String(parsed.id), deviceTypes: types };
    })
    .filter((parser) => LOG_TYPE_REF.test(parser.id));
}

const PARSERS = loadParsers();
/** 콘텐츠 로그 유형 id(파서 정의 `id`). */
export const BUILTIN_LOG_TYPE_IDS: readonly string[] = PARSERS.map((parser) => parser.id);

/** 내장 장비 유형. 기본 로그 유형 = 그 유형을 선택 키로 가진 첫 파서 정의(IC-R6 2단계, H9와 같다). */
export const DEVICE_TYPES: readonly DeviceType[] = (dictionary('device_type')?.entries ?? []).map((entry) => {
  const name = String(entry.label);
  return {
    code: Number(entry.code),
    name,
    display_name: entry.display_name ?? name,
    origin: 'builtin',
    retired: false,
    default_log_type_id: PARSERS.find((parser) => parser.deviceTypes.includes(name))?.id ?? null,
    revision: null,
  };
});

// --- 장비 ---------------------------------------------------------------------

interface DeviceRecord {
  device: Omit<Device, 'tokens'>;
  tokens: (DeviceTokenView & { readonly hash: string })[];
}

/** 미등록 출발지 씨앗. `rate`는 초당 줄 수(목이 건수를 늘린다). */
interface SourceSeed {
  readonly source_ip: string;
  readonly hostname: string | null;
  readonly listener_id: string | null;
  readonly base: number;
  readonly rate: number;
  readonly firstAgoMs: number;
  readonly lastAgoMs: number;
}

const SOURCE_SEEDS: readonly SourceSeed[] = [
  { source_ip: '10.10.0.31', hostname: null, listener_id: 'udp-514', base: 18_204, rate: 12, firstAgoMs: 3 * 3600_000, lastAgoMs: 2_000 },
  { source_ip: '192.168.40.7', hostname: 'relay-01', listener_id: 'tcp-601', base: 412, rate: 0.5, firstAgoMs: 5 * 3600_000, lastAgoMs: 60_000 },
  { source_ip: '172.16.9.44', hostname: 'ips-branch-3', listener_id: 'udp-514', base: 3_021, rate: 2, firstAgoMs: 26 * 3600_000, lastAgoMs: 9_000 },
];

/** 씨앗 장비의 수신 상태(목). 새로 등록한 장비는 미등록 출발지에서 왔으면 `receiving`, 아니면 `never`다. */
interface ReceiveSeed {
  readonly eps: number | null;
  readonly lastAgoMs: number | null;
  readonly lastDateAgoDays: number | null;
  /** 평소 간격으로 배운 끊김 기준(초, 알람과 같은 문턱 — device-registry.yaml "끊김 기준"). 없으면 기본 기준. */
  readonly staleAfterSeconds?: number;
}

export class DeviceRegistry {
  private readonly records = new Map<number, DeviceRecord>();
  private readonly receive = new Map<number, ReceiveSeed>();
  /** 등록 화면 밖에서 생긴 미등록 출발지(테스트 로그 등). 키 = 출발지 IP. */
  private readonly extraSources = new Map<string, UnregisteredSource>();
  private nextId = 1;
  private nextToken = 1;
  private readonly startedAt: number;

  /**
   * @param revision 리스너·로그 유형과 함께 쓰는 전역 리비전
   * @param knownLogType 사용자 로그 유형(log-onboarding 목)에 있는가. 콘텐츠 로그 유형은 이 클래스가 안다.
   */
  private readonly revision: ConfigRevision;
  private readonly knownLogType: (id: string) => boolean;

  constructor(revision: ConfigRevision, knownLogType: (id: string) => boolean, nowMs: number) {
    this.revision = revision;
    this.knownLogType = knownLogType;
    this.startedAt = nowMs;
    const seeds: readonly [DeviceSpec, ReceiveSeed][] = [
      [
        { name: 'hq-fw-01', device_type_code: 1, ident_mode: 'ip', match: { source_ips: ['10.10.0.1', '10.10.0.2'] }, timezone: 'Asia/Seoul' },
        { eps: 1840.5, lastAgoMs: 1000, lastDateAgoDays: 0 },
      ],
      [
        { name: 'hq-ips-01', device_type_code: 5, ident_mode: 'ip', match: { source_ips: ['10.10.0.21'] } },
        // 학습한 장비 — 평소 간격이 길어 기준이 기본(300초)보다 길다.
        { eps: 212.3, lastAgoMs: 2000, lastDateAgoDays: 0, staleAfterSeconds: 900 },
      ],
      [
        { name: 'dc-ddos-01', device_type_code: 4, site_id: 1, ident_mode: 'ip', match: { source_ips: ['172.16.5.10'] }, timezone: 'UTC' },
        { eps: 0, lastAgoMs: 2 * 3600_000, lastDateAgoDays: 0 },
      ],
      [
        {
          name: 'branch-fw-07',
          device_type_code: 1,
          site_id: 2,
          ident_mode: 'hostname_first',
          match: { hostnames: ['branch-fw-07'], allowed_sources: ['192.168.0.0/16'] },
          timezone: 'Asia/Seoul',
        },
        { eps: null, lastAgoMs: null, lastDateAgoDays: null },
      ],
    ];
    for (const [spec, receive] of seeds) {
      const device = this.insert(this.validate(spec, null), nowMs - 86_400_000, this.revision.current);
      this.receive.set(device.id, receive);
    }
  }

  // --- 조회 ---

  list(params: URLSearchParams): DeviceListResponse {
    const includeDeleted = readBool(params, 'include_deleted');
    const typeCode = readInt(params, 'device_type_code', 1, 4294967295);
    const siteId = readInt(params, 'site_id', 0, 4294967295);
    const q = params.get('q');
    if (q !== null && (q.length < 1 || q.length > 64)) throw badRequest('q는 1~64자다.', [{ pointer: '/q', reason: '1~64자' }]);
    const needle = q?.toLowerCase() ?? null;
    const all = [...this.records.values()]
      .map((record) => this.view(record))
      .filter((device) => includeDeleted || device.deleted_at === null)
      .filter((device) => typeCode === null || device.device_type_code === typeCode)
      .filter((device) => siteId === null || device.site_id === siteId)
      .filter((device) => needle === null || device.name.toLowerCase().includes(needle) || allKeys(device.match).some((key) => key.toLowerCase().includes(needle)))
      .sort((a, b) => a.name.localeCompare(b.name) || a.id - b.id);
    const { slice, page } = paginate(all, params);
    return { devices: slice, page, revision: this.revision.current };
  }

  get(id: number): Device {
    return this.view(this.record(id));
  }

  // --- 바꾸기 ---

  /** @throws HttpProblem 검사 규칙(파일 머리 주석)을 어기면. */
  create(body: unknown, nowMs: number): Device {
    const active = [...this.records.values()].filter((record) => record.device.deleted_at === null).length;
    const spec = this.validate(body, null);
    if (active >= MAX_DEVICES) throw limitExceeded(`장비는 ${MAX_DEVICES.toLocaleString('en-US')}대까지다.`);
    const device = this.insert(spec, nowMs, this.revision.bump(nowMs));
    // 미등록 출발지에서 등록했으면 그 출발지의 로그가 이제 이 장비로 들어온다(목: 출발지의 속도를 이어받는다).
    const fromSource = this.unregisteredAll(nowMs).find((source) => this.covers(device, source));
    this.receive.set(device.id, {
      eps: fromSource === undefined ? null : seedOf(fromSource.source_ip)?.rate ?? 1,
      lastAgoMs: fromSource === undefined ? null : 1000,
      lastDateAgoDays: fromSource === undefined ? null : 0,
    });
    if (fromSource !== undefined) this.extraSources.delete(fromSource.source_ip);
    return this.get(device.id);
  }

  update(id: number, body: unknown, nowMs: number): Device {
    const record = this.record(id);
    if (record.device.deleted_at !== null) throw deletedDevice(id);
    const spec = this.validate(body, id);
    record.device = { ...record.device, ...this.fields(spec), updated_at: iso(nowMs), revision: this.revision.bump(nowMs) };
    return this.get(id);
  }

  /** 멱등. 키·이름이 풀리고 토큰을 모두 폐기한다(IC-R19). */
  remove(id: number, nowMs: number): void {
    const record = this.record(id);
    if (record.device.deleted_at !== null) return;
    record.device = { ...record.device, deleted_at: iso(nowMs), updated_at: iso(nowMs), revision: this.revision.bump(nowMs) };
    record.tokens = [];
  }

  /** 원문은 이 응답에만 있다. 목도 해시만 남긴다(IC-N6). */
  issueToken(id: number, body: unknown, nowMs: number): IssuedTokenBody {
    const record = this.record(id);
    if (record.device.deleted_at !== null) throw deletedDevice(id);
    if (body !== undefined && (typeof body !== 'object' || body === null || Array.isArray(body))) throw badRequest('본문은 객체다.');
    const extra = body === undefined ? [] : Object.keys(body).filter((key) => key !== 'label');
    if (extra.length > 0) throw badRequest(`모르는 칸: ${extra[0]}`, [{ pointer: `/${extra[0]}`, reason: '명세에 없는 칸' }]);
    const rawLabel = (body as { label?: unknown } | undefined)?.label;
    if (rawLabel !== undefined && (typeof rawLabel !== 'string' || rawLabel.length > 64)) throw badRequest('label은 64자 이하 글이다.', [{ pointer: '/label', reason: '64자 이하' }]);
    if (record.tokens.length >= MAX_TOKENS) throw limitExceeded(`장비당 활성 토큰은 ${MAX_TOKENS}개까지다. 옛 토큰을 폐기한 뒤 발급한다.`);
    const raw = randomBytes(32).toString('base64url');
    const tokenId = `tok-${this.nextToken++}`;
    const label = typeof rawLabel === 'string' && rawLabel.length > 0 ? rawLabel : null;
    const revision = this.revision.bump(nowMs);
    record.tokens.push({ id: tokenId, label, created_at: iso(nowMs), last_used_at: null, hash: createHash('sha256').update(raw).digest('hex') });
    record.device = { ...record.device, revision };
    return { id: tokenId, device_id: id, token: raw, label, created_at: iso(nowMs), revision };
  }

  /** 멱등. 없는 토큰도 `204`다. */
  revokeToken(id: number, tokenId: string, nowMs: number): void {
    const record = this.record(id);
    const before = record.tokens.length;
    record.tokens = record.tokens.filter((token) => token.id !== tokenId);
    if (record.tokens.length !== before) record.device = { ...record.device, revision: this.revision.bump(nowMs) };
  }

  // --- 미등록·수신 상태 ---

  unregistered(params: URLSearchParams, nowMs: number): UnregisteredListResponse {
    const all = this.unregisteredAll(nowMs);
    const { slice, page } = paginate(all, params);
    return {
      sources: slice,
      page,
      counters: {
        total: all.length,
        limit_per_ingest: UNREGISTERED_LIMIT_PER_INGEST,
        evicted_total: 0,
        ingests_reporting: 1,
        ingests_expected: 1,
      },
    };
  }

  /** 미등록 출발지 수(스냅샷의 `ingest.unregistered_devices`). */
  unregisteredCount(nowMs: number): number {
    return this.unregisteredAll(nowMs).length;
  }

  /** 테스트 로그(server 호스트에서 보낸다)는 등록 장비의 출발지가 아니면 미등록으로 센다(ops-metrics.yaml `sendListenerTestLogs`). */
  recordTestLogs(listenerId: string, count: number, nowMs: number): void {
    const ip = '127.0.0.1';
    if (this.active().some((device) => (device.match.source_ips ?? []).includes(ip))) return;
    const before = this.extraSources.get(ip);
    this.extraSources.set(ip, {
      source_ip: ip,
      hostname: 'server',
      header_device_id: null,
      listener_id: listenerId,
      event_count: (before?.event_count ?? 0) + count,
      first_seen: before?.first_seen ?? iso(nowMs),
      last_seen: iso(nowMs),
      guessed_device_type_code: null,
    });
  }

  /** 삭제되지 않은 장비의 유형 코드. 콘텐츠 화면의 `enabled`(SC-D4)가 쓴다. */
  activeTypeCodes(): ReadonlySet<number> {
    return new Set(this.active().map((device) => device.device_type_code));
  }

  status(params: URLSearchParams, nowMs: number): DeviceStatusListResponse {
    const wanted = params.get('state');
    if (wanted !== null && !['receiving', 'stale', 'never', 'unknown'].includes(wanted)) {
      throw badRequest('state는 receiving·stale·never·unknown 중 하나다.', [{ pointer: '/state', reason: '모르는 값' }]);
    }
    // H37: 보기의 유형만(여러 번 줄 수 있다). 비었으면 모든 유형.
    const rawTypes = params.getAll('device_type_code');
    const types = new Set(rawTypes.map(Number));
    if (rawTypes.length > 16 || [...types].some((code) => !Number.isInteger(code) || code < 1 || code > 4_294_967_295)) {
      throw badRequest('device_type_code는 1 이상의 정수, 16개까지다.', [{ pointer: '/device_type_code', reason: '틀린 값' }]);
    }
    const rows: DeviceReceiveStatus[] = this.active()
      .filter((device) => types.size === 0 || types.has(device.device_type_code))
      .sort((a, b) => a.id - b.id)
      .map((device) => {
        const seed = this.receive.get(device.id) ?? { eps: null, lastAgoMs: null, lastDateAgoDays: null };
        const last = seed.lastAgoMs === null ? null : nowMs - seed.lastAgoMs;
        const date = seed.lastDateAgoDays === null ? null : iso(nowMs - seed.lastDateAgoDays * 86_400_000).slice(0, 10);
        const staleAfter = Math.max(STALE_AFTER_SECONDS, seed.staleAfterSeconds ?? STALE_AFTER_SECONDS);
        const state: DeviceReceiveStatus['state'] =
          last !== null && nowMs - last <= staleAfter * 1000 ? 'receiving' : last !== null || date !== null ? 'stale' : 'never';
        // 수신 중인 장비의 EPS를 조금씩 흔든다 — 화면이 갱신되는 것을 볼 수 있게.
        const eps = seed.eps === null ? null : state === 'receiving' ? round1(seed.eps * (0.9 + 0.2 * wave(nowMs, device.id))) : 0;
        return {
          device_id: device.id,
          name: device.name,
          device_type_code: device.device_type_code,
          state,
          eps,
          last_received_at: last === null ? null : iso(last),
          last_received_date: date,
          stale_after_seconds: staleAfter,
        };
      })
      .filter((row) => wanted === null || row.state === wanted);
    const { slice, page } = paginate(rows, params);
    return { collected_at: iso(nowMs), stale_after_seconds: STALE_AFTER_SECONDS, history_available: true, devices: slice, page };
  }

  deviceTypes(params: URLSearchParams): DeviceTypeListResponse {
    readBool(params, 'include_retired');
    return { device_types: [...DEVICE_TYPES] };
  }

  // --- 안쪽 ---

  private active(): Device[] {
    return [...this.records.values()].filter((record) => record.device.deleted_at === null).map((record) => this.view(record));
  }

  private unregisteredAll(nowMs: number): UnregisteredSource[] {
    const elapsed = Math.max(0, (nowMs - this.startedAt) / 1000);
    const seeded: UnregisteredSource[] = SOURCE_SEEDS.map((seed) => ({
      source_ip: seed.source_ip,
      hostname: seed.hostname,
      header_device_id: null,
      listener_id: seed.listener_id,
      event_count: Math.round(seed.base + seed.rate * elapsed),
      first_seen: iso(this.startedAt - seed.firstAgoMs),
      last_seen: iso(nowMs - Math.min(seed.lastAgoMs, 1000 / seed.rate)),
      guessed_device_type_code: null,
    }));
    const devices = this.active();
    return [...seeded, ...this.extraSources.values()]
      .filter((source) => !devices.some((device) => this.covers(device, source)))
      .sort((a, b) => b.last_seen.localeCompare(a.last_seen));
  }

  /** 이 장비가 그 출발지를 덮는가(§4.2): 출발지 IP가 같거나, 호스트 이름 식별을 켰고 이름이 같고 허용 출발지 안이다. */
  private covers(device: Pick<Device, 'ident_mode' | 'match'>, source: UnregisteredSource): boolean {
    if ((device.match.source_ips ?? []).includes(source.source_ip)) return true;
    if (device.ident_mode !== 'hostname_first' || source.hostname === null) return false;
    const named = (device.match.hostnames ?? []).some((name) => name.toLowerCase() === source.hostname?.toLowerCase());
    return named && (device.match.allowed_sources ?? []).some((range) => inRange(source.source_ip, range));
  }

  private record(id: number): DeviceRecord {
    const found = this.records.get(id);
    if (found === undefined) throw notFound(`장비 ${id}가 없다.`);
    return found;
  }

  private view(record: DeviceRecord): Device {
    return { ...record.device, tokens: record.tokens.map(({ hash: _hash, ...token }) => token) };
  }

  private insert(spec: NormalizedSpec, nowMs: number, revision: number): Device {
    const id = this.nextId++;
    this.records.set(id, {
      device: { id, tenant_id: 0, ...this.fields(spec), deleted_at: null, created_at: iso(nowMs), updated_at: iso(nowMs), revision },
      tokens: [],
    });
    return this.get(id);
  }

  private fields(spec: NormalizedSpec): Omit<Device, 'id' | 'tenant_id' | 'tokens' | 'deleted_at' | 'created_at' | 'updated_at' | 'revision'> {
    const type = DEVICE_TYPES.find((entry) => entry.code === spec.device_type_code);
    return {
      site_id: spec.site_id,
      name: spec.name,
      device_type_code: spec.device_type_code,
      device_type_name: type?.name ?? null,
      ident_mode: spec.ident_mode,
      match: spec.match,
      log_type_id: spec.log_type_id,
      effective_log_type_id: spec.log_type_id ?? type?.default_log_type_id ?? null,
      timezone: spec.timezone,
      enabled: spec.enabled,
    };
  }

  /**
   * 본문을 검사하고 정규화한다(H9 `NormalizedSpec`과 같은 순서: 모양 → 상한·식별 방법 → 참조 → 중복).
   *
   * @param selfId 수정이면 그 장비(자기 키와는 겹쳐도 된다)
   */
  private validate(body: unknown, selfId: number | null): NormalizedSpec {
    if (typeof body !== 'object' || body === null || Array.isArray(body)) throw badRequest('본문은 객체다.');
    const raw = body as Record<string, unknown>;
    const shape: ProblemItem[] = [];
    for (const key of Object.keys(raw)) if (!DEVICE_SPEC_KEYS.has(key)) shape.push({ pointer: `/${key}`, reason: '명세에 없는 칸' });
    const name = typeof raw['name'] === 'string' ? raw['name'].trim() : '';
    if (name.length < 1 || name.length > 64) shape.push({ pointer: '/name', reason: '앞뒤 공백을 지운 뒤 1~64자' });
    const code = raw['device_type_code'];
    if (typeof code !== 'number' || !Number.isInteger(code) || code < 1 || code > 4294967295) shape.push({ pointer: '/device_type_code', reason: '1 이상 정수' });
    const site = raw['site_id'] ?? 0;
    if (typeof site !== 'number' || !Number.isInteger(site) || site < 0 || site > 4294967295) shape.push({ pointer: '/site_id', reason: '0 이상 정수' });
    const mode = raw['ident_mode'] ?? 'ip';
    if (!IDENT_MODES.includes(mode as IdentMode)) shape.push({ pointer: '/ident_mode', reason: IDENT_MODES.join('·') });
    const logType = raw['log_type_id'] ?? null;
    if (logType !== null && (typeof logType !== 'string' || !LOG_TYPE_REF.test(logType))) shape.push({ pointer: '/log_type_id', reason: '로그 유형 ID 모양' });
    const timezone = raw['timezone'] ?? null;
    if (timezone !== null && (typeof timezone !== 'string' || timezone.length > 64 || !TIMEZONE.test(timezone))) shape.push({ pointer: '/timezone', reason: 'IANA 시간대 이름 모양' });
    const enabled = raw['enabled'] ?? true;
    if (typeof enabled !== 'boolean') shape.push({ pointer: '/enabled', reason: 'true·false' });
    const match = readMatch(raw['match'], shape);
    if (shape.length > 0) throw badRequest('본문이 DeviceSpec과 다르다.', shape);

    const spec: NormalizedSpec = {
      name,
      device_type_code: code as number,
      site_id: site as number,
      ident_mode: mode as IdentMode,
      match,
      log_type_id: logType as string | null,
      timezone: timezone as string | null,
      enabled: enabled as boolean,
    };
    if (allKeys(match).length > MAX_MATCH_KEYS) {
      throw new HttpProblem(422, 'urn:problem:device.registry.too-many-keys', '식별 키가 너무 많다', `식별 키와 허용 출발지는 합쳐 ${MAX_MATCH_KEYS}개까지다.`);
    }
    const needs: Record<IdentMode, readonly (keyof MatchKeys)[]> = { ip: [], hostname_first: ['hostnames', 'allowed_sources'], header_id_first: ['header_ids', 'allowed_sources'] };
    const missing = needs[spec.ident_mode].filter((key) => (match[key] ?? []).length === 0);
    if (missing.length > 0) {
      throw new HttpProblem(
        422,
        'urn:problem:device.registry.ident-mode-incomplete',
        '식별 방법에 필요한 키가 없다',
        `식별 방법 ${spec.ident_mode}에는 ${missing.join('·')}가 1개 이상 필요하다(IC-N5).`,
        missing.map((key) => ({ pointer: `/match/${key}`, reason: '1개 이상' })),
      );
    }
    const unknown: ProblemItem[] = [];
    if (!DEVICE_TYPES.some((type) => type.code === spec.device_type_code && type.retired !== true)) unknown.push({ field: 'device_type_code', reason: '없거나 폐기된 장비 유형이다' });
    if (spec.log_type_id !== null && !BUILTIN_LOG_TYPE_IDS.includes(spec.log_type_id) && !this.knownLogType(spec.log_type_id)) unknown.push({ field: 'log_type_id', reason: '없는 로그 유형이다' });
    if (spec.timezone !== null && !knownTimezone(spec.timezone)) unknown.push({ field: 'timezone', reason: '모르는 시간대다' });
    if (unknown.length > 0) {
      throw new HttpProblem(422, 'urn:problem:device.registry.unknown-reference', '모르는 참조가 있다', unknown.map((item) => item.field).join(', '), unknown);
    }
    const others = this.active().filter((device) => device.id !== selfId);
    const sameName = others.find((device) => device.name === spec.name);
    if (sameName !== undefined) {
      throw new HttpProblem(409, 'urn:problem:device.registry.name-conflict', '같은 이름의 장비가 있다', `"${spec.name}"은 장비 ${sameName.id}의 이름이다.`);
    }
    const conflicts: ProblemItem[] = [];
    for (const kind of ['source_ips', 'hostnames', 'header_ids'] as const) {
      (match[kind] ?? []).forEach((value, at) => {
        const owner = others.find((device) => (device.match[kind] ?? []).some((other) => other.toLowerCase() === value.toLowerCase()));
        if (owner !== undefined) conflicts.push({ pointer: `/match/${kind}/${at}`, reason: String(owner.id) });
      });
    }
    if (conflicts.length > 0) {
      throw new HttpProblem(409, 'urn:problem:device.registry.key-conflict', '다른 장비가 가진 식별 키다', `${conflicts.length}개 키가 겹친다.`, conflicts);
    }
    return spec;
  }
}

interface NormalizedSpec {
  readonly name: string;
  readonly device_type_code: number;
  readonly site_id: number;
  readonly ident_mode: IdentMode;
  readonly match: MatchKeys;
  readonly log_type_id: string | null;
  readonly timezone: string | null;
  readonly enabled: boolean;
}

/** `match`를 읽는다. 같은 장비 안의 중복은 하나로 합친다(명세: 오류가 아니다). 모양이 틀리면 `shape`에 쌓는다. */
function readMatch(raw: unknown, shape: ProblemItem[]): MatchKeys {
  if (raw === undefined || raw === null) return {};
  if (typeof raw !== 'object' || Array.isArray(raw)) {
    shape.push({ pointer: '/match', reason: '객체' });
    return {};
  }
  const record = raw as Record<string, unknown>;
  const out: Record<string, string[]> = {};
  for (const key of Object.keys(record)) if (!(MATCH_KEYS as readonly string[]).includes(key)) shape.push({ pointer: `/match/${key}`, reason: '명세에 없는 칸' });
  for (const key of MATCH_KEYS) {
    const list = record[key];
    if (list === undefined) continue;
    if (!Array.isArray(list) || list.length > MAX_MATCH_KEYS) {
      shape.push({ pointer: `/match/${key}`, reason: `${MAX_MATCH_KEYS}개 이하 배열` });
      continue;
    }
    const values: string[] = [];
    list.forEach((item, at) => {
      const ok =
        typeof item === 'string' &&
        (key === 'source_ips' ? isIp(item) : key === 'allowed_sources' ? isIpOrCidr(item) : PRINTABLE.test(item) && item.length <= (key === 'hostnames' ? 255 : 128));
      if (!ok) shape.push({ pointer: `/match/${key}/${at}`, reason: key === 'source_ips' ? 'IP 주소' : key === 'allowed_sources' ? 'IP·CIDR' : '출력 가능한 ASCII' });
      else if (!values.some((value) => value.toLowerCase() === item.toLowerCase())) values.push(item);
    });
    out[key] = values;
  }
  return out as MatchKeys;
}

function allKeys(match: MatchKeys): readonly string[] {
  return MATCH_KEYS.flatMap((key) => match[key] ?? []);
}

function isIp(value: string): boolean {
  return IPV4.test(value) || (value.includes(':') && IPV6.test(value));
}

function isIpOrCidr(value: string): boolean {
  const at = value.indexOf('/');
  if (at < 0) return isIp(value);
  const bits = value.slice(at + 1);
  const ip = value.slice(0, at);
  return /^\d{1,3}$/.test(bits) && isIp(ip) && Number(bits) <= (ip.includes(':') ? 128 : 32);
}

/** IPv4가 범위(IP 또는 CIDR) 안인가. 목은 IPv6 범위를 같은 글자일 때만 맞춘다. */
function inRange(ip: string, range: string): boolean {
  const [base, bitsText] = range.split('/');
  if (bitsText === undefined) return ip === base;
  if (!IPV4.test(ip) || base === undefined || !IPV4.test(base)) return false;
  const bits = Number(bitsText);
  const toInt = (text: string): number => text.split('.').reduce((acc, part) => acc * 256 + Number(part), 0);
  const mask = bits === 0 ? 0 : 2 ** 32 - 2 ** (32 - bits);
  return (toInt(ip) & mask) >>> 0 === (toInt(base) & mask) >>> 0;
}

function knownTimezone(name: string): boolean {
  try {
    new Intl.DateTimeFormat('en-US', { timeZone: name });
    return true;
  } catch {
    // 모르는 이름이다. 검사 결과로 돌려준다.
    return false;
  }
}

function seedOf(ip: string): SourceSeed | undefined {
  return SOURCE_SEEDS.find((seed) => seed.source_ip === ip);
}

function round1(value: number): number {
  return Math.round(value * 10) / 10;
}

/** 0~1 사이로 천천히 흔들리는 값. 장비마다 위상을 달리한다. */
function wave(nowMs: number, phase: number): number {
  return (Math.sin(nowMs / 7000 + phase) + 1) / 2;
}

function readBool(params: URLSearchParams, name: string): boolean {
  const value = params.get(name);
  if (value === null || value === 'false') return false;
  if (value === 'true') return true;
  throw badRequest(`${name}은 true·false다.`, [{ pointer: `/${name}`, reason: 'true·false' }]);
}

function readInt(params: URLSearchParams, name: string, min: number, max: number): number | null {
  const value = params.get(name);
  if (value === null) return null;
  const parsed = Number(value);
  if (!Number.isInteger(parsed) || parsed < min || parsed > max) throw badRequest(`${name}은 ${min}~${max} 정수다.`, [{ pointer: `/${name}`, reason: '범위 밖' }]);
  return parsed;
}

/** 오프셋 커서(목). 실제 server의 커서는 불투명하다 — 화면도 그대로 되돌려 보내기만 한다. */
function paginate<T>(rows: readonly T[], params: URLSearchParams): { readonly slice: T[]; readonly page: { next_cursor: string | null; has_more: boolean } } {
  const limit = readInt(params, 'limit', 1, MAX_LIMIT) ?? DEFAULT_LIMIT;
  const cursor = params.get('cursor');
  const offset = cursor === null ? 0 : Number.parseInt(cursor.replace(/^o/, ''), 10);
  if (!Number.isInteger(offset) || offset < 0) throw new HttpProblem(400, 'urn:problem:common.invalid-cursor', '커서가 유효하지 않다');
  const slice = rows.slice(offset, offset + limit);
  const more = offset + limit < rows.length;
  return { slice, page: { next_cursor: more ? `o${offset + limit}` : null, has_more: more } };
}

function limitExceeded(detail: string): HttpProblem {
  return new HttpProblem(422, 'urn:problem:device.registry.limit-exceeded', '상한을 넘었다', detail);
}

function deletedDevice(id: number): HttpProblem {
  return new HttpProblem(409, 'urn:problem:device.registry.deleted', '삭제된 장비다', `장비 ${id}는 삭제됐다. 고치거나 토큰을 발급할 수 없다.`);
}
