/**
 * System › Devices(관리 장비 등록) 화면의 모델 — **목 데이터** (J10).
 *
 * 설계는 docs/ui/navigation.md §3(장비 ↔ 리스너 ↔ 로그 유형). 장비 모델은 ADR-0004 §1(식별·로그 매칭·능력)과
 * 수신 설정 명세 docs/spec/ingest-config.md(PR #130) IC-R3·§4.2(식별 방법·키)·IC-R8(시간대)·IC-N5(허용 출발지)를 따른다.
 * **장비는 리스너에 묶이지 않는다**(같은 명세 §4.1) — 어느 리스너로 보내도 같은 장비다.
 * 백엔드(device-registry)가 없어서 목록은 브라우저 메모리에만 있고 새로 고치면 처음으로 돌아간다.
 * TODO(J10): device-registry API(단계 2)가 생기면 이 파일의 목 데이터를 API 호출로 바꾼다 — J10 남은 문제 2.
 *
 * 장비 유형 표는 A8 사전(`device_type`, 사전 v4)의 이름·코드·표시 이름을 옮겼다. 데이터 엔진에는 장비별 분기가 없다(ADR-0009) —
 * 이 표는 화면의 목 데이터일 뿐이고, 실제 값은 사전 조회 API에서 온다(등록 API와 함께 바꾼다).
 */
import { PATHS } from '@web/shell';

export type DeviceTypeName = 'NGFW' | 'IPS' | 'DDOS' | 'ATP' | 'EPP' | 'SYSTEM';

export interface DeviceTypeInfo {
  readonly name: DeviceTypeName;
  /** 사전 코드(A8). 저장된 레코드의 `device_type` 값이다. */
  readonly code: number;
  readonly label: string;
  /** 이 유형의 장비를 등록할 때 처음 고르는 로그 유형(장비 유형이 기본값을 준다, navigation.md §3.2). */
  readonly defaultLogType: string;
}

/** A8 사전 순서(sort_order) 그대로. */
export const DEVICE_TYPES: readonly DeviceTypeInfo[] = [
  { name: 'NGFW', code: 1, label: '방화벽', defaultLogType: 'ngfw-default' },
  { name: 'IPS', code: 5, label: '침입방지', defaultLogType: 'ips-default' },
  { name: 'DDOS', code: 4, label: 'DDoS 방어', defaultLogType: 'ddos-default' },
  { name: 'ATP', code: 8, label: '지능형 위협 대응', defaultLogType: 'atp-default' },
  { name: 'EPP', code: 9, label: '엔드포인트 보호', defaultLogType: 'epp-default' },
  { name: 'SYSTEM', code: 7, label: '시스템', defaultLogType: 'system-default' },
];

export function deviceType(name: DeviceTypeName): DeviceTypeInfo {
  const found = DEVICE_TYPES.find((entry) => entry.name === name);
  if (found === undefined) throw new Error(`모르는 장비 유형: ${name}`);
  return found;
}

export interface LogTypeOption {
  readonly id: string;
  readonly label: string;
  /** 기본 제공 유형이면 그 장비 유형. 사용자가 등록한 유형(J5)이면 `null`. */
  readonly deviceType: DeviceTypeName | null;
}

/** 고를 수 있는 로그 유형(목): 장비 유형별 기본 + J5에서 등록한 사용자 유형 자리. */
export const LOG_TYPE_OPTIONS: readonly LogTypeOption[] = [
  ...DEVICE_TYPES.map((type) => ({ id: type.defaultLogType, label: `${type.label} 기본 (${type.name})`, deviceType: type.name })),
  { id: 'custom-edgewall', label: 'EdgeWall syslog (사용자 등록)', deviceType: null },
];

export function logTypeLabel(id: string): string {
  return LOG_TYPE_OPTIONS.find((option) => option.id === id)?.label ?? id;
}

export type ReceptionStatus = 'receiving' | 'silent' | 'never';

/**
 * 장비 식별 방법(ingest-config.md §4.2 규칙 1). `ip` = 출발지 IP만(기본), `hostname_first` = syslog 호스트 이름 먼저, 없으면 IP,
 * `header_id_first` = 로그 헤더 장비 ID 먼저, 없으면 IP. 호스트 이름·헤더 ID는 위조할 수 있어 장비별로 켠다(IC-N5).
 */
export type IdentMode = 'ip' | 'hostname_first' | 'header_id_first';

export const IDENT_MODE_LABELS: Record<IdentMode, string> = {
  ip: '출발지 IP만',
  hostname_first: 'syslog 호스트 이름 우선, 없으면 IP',
  header_id_first: '헤더 장비 ID 우선, 없으면 IP',
};

export interface ManagedDevice {
  readonly id: string;
  readonly name: string;
  readonly deviceType: DeviceTypeName;
  readonly site: string;
  readonly identMode: IdentMode;
  /** 식별 키: 출발지 IP 목록(ADR-0004 §1). NAT·중계 뒤 여러 장비면 비우고 호스트 이름·헤더 장비 ID로 가른다. */
  readonly sourceIps: readonly string[];
  /** 식별 키: syslog 봉투의 HOSTNAME(RFC 3164·5424). `hostname_first`일 때만 쓴다. */
  readonly syslogHostname: string | null;
  /** 식별 키: 로그 헤더의 장비 ID(예: `0215b3`). `header_id_first`일 때만 쓴다. */
  readonly headerDeviceId: string | null;
  /** 호스트 이름·헤더 ID 식별을 받아 줄 출발지(IP·CIDR). 비우면 어디서 와도 받는다(IC-N5). */
  readonly allowedSources: readonly string[];
  readonly logTypeId: string;
  /** IANA 시간대(예: `Asia/Seoul`). `null`이면 어플라이언스 시간대(IC-R8). */
  readonly timezone: string | null;
  readonly status: ReceptionStatus;
  readonly lastReceivedAt: string | null;
  /** 장비가 `logging.configure` 능력을 가졌는가(ADR-0004 §2). 커넥터가 없어 지금은 자리만. */
  readonly canConfigureLogging: boolean;
}

export interface UnregisteredSource {
  readonly sourceIp: string;
  /** syslog 봉투의 HOSTNAME. 없으면 `null`. */
  readonly hostname: string | null;
  readonly headerDeviceId: string | null;
  /** 이 출발지의 로그가 들어온 리스너(표시용 — 장비는 리스너에 묶이지 않는다). */
  readonly listenerId: string;
  readonly events: number;
  readonly lastSeenAt: string;
  /** 로그 모양으로 짐작한 장비 유형. 짐작하지 못하면 `null`. */
  readonly guessedType: DeviceTypeName | null;
}

/** 목 리스너 id는 목 서버의 기본 리스너(`l-udp-514-1` 등)와 같게 맞췄다 — 미등록 출발지의 "받은 리스너"가 실제 목록과 이어 보이게. */
export const MOCK_DEVICES: readonly ManagedDevice[] = [
  {
    id: 'dev-0001',
    name: 'hq-fw-01',
    deviceType: 'NGFW',
    site: '본사',
    identMode: 'header_id_first',
    sourceIps: ['10.10.0.1', '10.10.0.2'],
    syslogHostname: null,
    headerDeviceId: '0215b3',
    allowedSources: ['10.10.0.0/24'],
    logTypeId: 'ngfw-default',
    timezone: 'Asia/Seoul',
    status: 'receiving',
    lastReceivedAt: '2026-12-06T09:41:58Z',
    canConfigureLogging: true,
  },
  {
    id: 'dev-0002',
    name: 'hq-ips-01',
    deviceType: 'IPS',
    site: '본사',
    identMode: 'ip',
    sourceIps: ['10.10.0.21'],
    syslogHostname: null,
    headerDeviceId: null,
    allowedSources: [],
    logTypeId: 'ips-default',
    timezone: null,
    status: 'receiving',
    lastReceivedAt: '2026-12-06T09:41:57Z',
    canConfigureLogging: true,
  },
  {
    id: 'dev-0003',
    name: 'dc-ddos-01',
    deviceType: 'DDOS',
    site: 'IDC',
    identMode: 'ip',
    sourceIps: ['172.16.5.10'],
    syslogHostname: null,
    headerDeviceId: null,
    allowedSources: [],
    logTypeId: 'ddos-default',
    timezone: 'UTC',
    status: 'silent',
    lastReceivedAt: '2026-12-06T07:12:03Z',
    canConfigureLogging: false,
  },
  {
    id: 'dev-0004',
    name: 'branch-fw-07',
    deviceType: 'NGFW',
    site: '부산 지점',
    identMode: 'hostname_first',
    sourceIps: [],
    syslogHostname: 'branch-fw-07',
    headerDeviceId: null,
    allowedSources: ['192.168.0.0/16'],
    logTypeId: 'custom-edgewall',
    timezone: 'Asia/Seoul',
    status: 'never',
    lastReceivedAt: null,
    canConfigureLogging: false,
  },
];

export const MOCK_UNREGISTERED: readonly UnregisteredSource[] = [
  {
    sourceIp: '10.10.0.31',
    hostname: null,
    headerDeviceId: null,
    listenerId: 'l-udp-514-1',
    events: 18_204,
    lastSeenAt: '2026-12-06T09:41:55Z',
    guessedType: 'NGFW',
  },
  {
    sourceIp: '192.168.40.7',
    hostname: 'relay-01',
    headerDeviceId: '07c2d0',
    listenerId: 'l-tcp-601-2',
    events: 412,
    lastSeenAt: '2026-12-06T09:38:10Z',
    guessedType: null,
  },
];

/** 미등록 출발지 목록으로 바로 가는 링크(Ingestion › Status·Monitor › Devices의 "미등록 장비" 타일). */
export const UNREGISTERED_HREF = `#${PATHS.devices}?unregistered=1`;

/** 해시에 `unregistered=1`이 있으면 미등록 출발지를 먼저 보인다. 다른 값은 무시한다(사용자가 고칠 수 있는 값이다). */
export function wantsUnregistered(hash: string): boolean {
  const at = hash.indexOf('?');
  return new URLSearchParams(at < 0 ? '' : hash.slice(at + 1)).get('unregistered') === '1';
}

// --- 등록 입력 --------------------------------------------------------------

/** 이름 상한. 표·메뉴에 들어가는 이름이라 짧게 둔다. */
export const DEVICE_NAME_MAX = 64;
/** 장비 하나의 식별 키(출발지 IP·허용 출발지) 수 상한. ingest-config.md IC-N3 "장비당 식별 키 32개". 붙여 넣기 폭탄도 막는다. */
export const SOURCE_IPS_MAX = 32;
/** 로그 헤더 장비 ID 모양. 장비가 찍는 짧은 16진·영숫자 ID(예: `0215b3`). */
const HEADER_DEVICE_ID = /^[0-9A-Za-z_-]{1,32}$/;
/** syslog HOSTNAME 모양(RFC 5424 §6.2.4: 출력 가능한 ASCII 1~255자). 화면은 흔한 호스트 이름 문자만 받는다. */
const SYSLOG_HOSTNAME = /^[0-9A-Za-z][0-9A-Za-z._-]{0,254}$/;
const IPV4 = /^(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}$/;
/** IPv6는 모양만 본다(16진·콜론, 길이 상한). 정확한 해석은 서버가 한다. */
const IPV6 = /^[0-9A-Fa-f:]{2,39}$/;
/** IANA 시간대 이름 상한(가장 긴 것이 30자 남짓). */
const TIMEZONE_MAX = 64;

export interface DeviceDraft {
  readonly name: string;
  readonly deviceType: DeviceTypeName;
  readonly site: string;
  readonly identMode: IdentMode;
  /** 쉼표·공백·줄바꿈으로 나눈 출발지 IP 글. */
  readonly sourceIpsText: string;
  readonly syslogHostname: string;
  readonly headerDeviceId: string;
  /** 쉼표·공백·줄바꿈으로 나눈 허용 출발지(IP·CIDR) 글. */
  readonly allowedSourcesText: string;
  readonly logTypeId: string;
  /** IANA 시간대. 빈 글이면 어플라이언스 시간대. */
  readonly timezone: string;
}

export function emptyDraft(type: DeviceTypeName = 'NGFW'): DeviceDraft {
  return {
    name: '',
    deviceType: type,
    site: '',
    identMode: 'ip',
    sourceIpsText: '',
    syslogHostname: '',
    headerDeviceId: '',
    allowedSourcesText: '',
    logTypeId: deviceType(type).defaultLogType,
    timezone: '',
  };
}

/** 미등록 출발지에서 "이 장비 등록"을 누르면 채워 둘 값. 호스트 이름·헤더 ID가 보였으면 그 식별 방법을 제안한다(중계·NAT 뒤일 수 있다). */
export function draftFromUnregistered(source: UnregisteredSource): DeviceDraft {
  const base = emptyDraft(source.guessedType ?? 'NGFW');
  return {
    ...base,
    identMode: source.headerDeviceId !== null ? 'header_id_first' : source.hostname !== null ? 'hostname_first' : 'ip',
    sourceIpsText: source.sourceIp,
    syslogHostname: source.hostname ?? '',
    headerDeviceId: source.headerDeviceId ?? '',
  };
}

export function splitSourceIps(text: string): readonly string[] {
  return [...new Set(text.split(/[\s,]+/).filter((part) => part.length > 0))];
}

function isIp(value: string): boolean {
  return IPV4.test(value) || (value.includes(':') && IPV6.test(value));
}

/** IP 또는 CIDR(`10.0.0.0/8`, `fe80::/10`). 접두 길이는 IPv4 0~32, IPv6 0~128. */
function isIpOrCidr(value: string): boolean {
  const at = value.indexOf('/');
  if (at < 0) return isIp(value);
  const ip = value.slice(0, at);
  const bits = value.slice(at + 1);
  if (!/^\d{1,3}$/.test(bits) || !isIp(ip)) return false;
  return Number(bits) <= (ip.includes(':') ? 128 : 32);
}

/** IANA 시간대 이름인가. 브라우저가 아는 이름만 받는다(Intl이 모르는 이름을 주면 RangeError). */
export function isTimezone(value: string): boolean {
  if (value.length === 0 || value.length > TIMEZONE_MAX) return false;
  try {
    new Intl.DateTimeFormat('en-US', { timeZone: value });
    return true;
  } catch {
    // 모르는 시간대 이름이다. 검사 결과로 돌려준다(오류로 올리지 않는다).
    return false;
  }
}

/** 첫 값만(길이를 줄여) 보이고 나머지는 개수로 — 잘못된 값을 그대로 다 되돌리지 않는다. */
function firstBad(label: string, bad: readonly string[]): string {
  return `${label}: ${bad[0]?.slice(0, 45) ?? ''}${bad.length > 1 ? ` 외 ${bad.length - 1}개` : ''}`;
}

/**
 * 등록 값 검사. 문제가 없으면 빈 목록.
 *
 * 매칭 규칙(ingest-config.md §4.2): 고른 식별 방법의 키가 있어야 한다(`ip`면 출발지 IP, `hostname_first`면 호스트 이름,
 * `header_id_first`면 헤더 장비 ID). 한 키는 장비 하나에만 속한다 — 둘이 가지면 ingest가 고를 수 없다(호스트 이름·헤더 ID는 대소문자 무시).
 */
export function draftProblems(draft: DeviceDraft, existing: readonly ManagedDevice[]): readonly string[] {
  const problems: string[] = [];
  const name = draft.name.trim();
  if (name.length === 0 || name.length > DEVICE_NAME_MAX) problems.push(`이름은 1~${DEVICE_NAME_MAX}자다.`);
  else if (existing.some((device) => device.name === name)) problems.push(`같은 이름의 장비가 있다: ${name}`);

  const ips = splitSourceIps(draft.sourceIpsText);
  const allowed = splitSourceIps(draft.allowedSourcesText);
  const hostname = draft.syslogHostname.trim();
  const headerId = draft.headerDeviceId.trim();

  if (draft.identMode === 'ip' && ips.length === 0) problems.push('식별 방법이 "출발지 IP만"이면 출발지 IP가 있어야 한다.');
  if (draft.identMode === 'hostname_first' && hostname.length === 0) problems.push('식별 방법이 호스트 이름이면 syslog 호스트 이름이 있어야 한다.');
  if (draft.identMode === 'header_id_first' && headerId.length === 0) problems.push('식별 방법이 헤더 장비 ID이면 헤더 장비 ID가 있어야 한다.');

  if (ips.length + allowed.length > SOURCE_IPS_MAX) problems.push(`출발지 IP와 허용 출발지는 합쳐 ${SOURCE_IPS_MAX}개까지다.`);
  else {
    const badIps = ips.filter((ip) => !isIp(ip));
    if (badIps.length > 0) problems.push(firstBad('IP 주소가 아니다', badIps));
    const badAllowed = allowed.filter((entry) => !isIpOrCidr(entry));
    if (badAllowed.length > 0) problems.push(firstBad('허용 출발지가 IP·CIDR가 아니다', badAllowed));
    for (const ip of ips) {
      const owner = existing.find((device) => device.sourceIps.includes(ip));
      if (owner !== undefined) problems.push(`${ip}는 이미 ${owner.name}의 출발지다.`);
    }
  }
  if (hostname.length > 0) {
    if (!SYSLOG_HOSTNAME.test(hostname)) problems.push('syslog 호스트 이름은 영숫자·.·_·- 1~255자다.');
    else {
      const owner = existing.find((device) => device.syslogHostname?.toLowerCase() === hostname.toLowerCase());
      if (owner !== undefined) problems.push(`호스트 이름 ${hostname}는 이미 ${owner.name}의 것이다.`);
    }
  }
  if (headerId.length > 0) {
    if (!HEADER_DEVICE_ID.test(headerId)) problems.push('헤더 장비 ID는 영숫자·_·- 1~32자다.');
    else {
      const owner = existing.find((device) => device.headerDeviceId?.toLowerCase() === headerId.toLowerCase());
      if (owner !== undefined) problems.push(`헤더 장비 ID ${headerId}는 이미 ${owner.name}의 것이다.`);
    }
  }
  const timezone = draft.timezone.trim();
  if (timezone.length > 0 && !isTimezone(timezone)) problems.push('시간대는 IANA 이름이다(예: Asia/Seoul, UTC).');
  if (!LOG_TYPE_OPTIONS.some((option) => option.id === draft.logTypeId)) problems.push('로그 유형을 고른다.');
  return problems;
}

/** 검사를 통과한 값으로 장비를 만든다. id는 목 순번이다(실제로는 서버가 정한다). 고른 식별 방법에 쓰지 않는 키는 버린다. */
export function deviceFromDraft(draft: DeviceDraft, seq: number): ManagedDevice {
  const hostname = draft.syslogHostname.trim();
  const headerId = draft.headerDeviceId.trim();
  const timezone = draft.timezone.trim();
  const usesNamedKey = draft.identMode !== 'ip';
  return {
    id: `dev-new-${seq}`,
    name: draft.name.trim(),
    deviceType: draft.deviceType,
    site: draft.site.trim(),
    identMode: draft.identMode,
    sourceIps: splitSourceIps(draft.sourceIpsText),
    syslogHostname: draft.identMode === 'hostname_first' && hostname.length > 0 ? hostname : null,
    headerDeviceId: draft.identMode === 'header_id_first' && headerId.length > 0 ? headerId : null,
    allowedSources: usesNamedKey ? splitSourceIps(draft.allowedSourcesText) : [],
    logTypeId: draft.logTypeId,
    timezone: timezone.length === 0 ? null : timezone,
    status: 'never',
    lastReceivedAt: null,
    canConfigureLogging: false,
  };
}

/** 새 장비가 덮는 미등록 출발지(같은 출발지 IP·호스트 이름·헤더 장비 ID)를 뺀다 — 등록하면 그 출발지는 더 이상 미등록이 아니다. */
export function remainingUnregistered(
  sources: readonly UnregisteredSource[],
  device: ManagedDevice,
): readonly UnregisteredSource[] {
  const same = (a: string | null, b: string | null) => a !== null && b !== null && a.toLowerCase() === b.toLowerCase();
  return sources.filter(
    (source) =>
      !device.sourceIps.includes(source.sourceIp) &&
      !same(source.hostname, device.syslogHostname) &&
      !same(source.headerDeviceId, device.headerDeviceId),
  );
}

/** 장비의 식별 키를 한 줄로(표 "로그 매칭" 칸). */
export function describeMatch(device: ManagedDevice): string {
  const parts: string[] = [];
  if (device.syslogHostname !== null) parts.push(`호스트 ${device.syslogHostname}`);
  if (device.headerDeviceId !== null) parts.push(`ID ${device.headerDeviceId}`);
  parts.push(...device.sourceIps);
  return parts.join(', ');
}
