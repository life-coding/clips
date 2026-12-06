/**
 * System › Devices(관리 장비 등록) 화면의 모델 — **목 데이터** (J10).
 *
 * 설계는 docs/ui/navigation.md §3(장비 ↔ 리스너 ↔ 로그 유형). 장비 모델은 ADR-0004 §1(식별·로그 매칭·능력)을 따른다.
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

export interface ManagedDevice {
  readonly id: string;
  readonly name: string;
  readonly deviceType: DeviceTypeName;
  readonly site: string;
  /** 로그 매칭: 출발지 IP 목록(ADR-0004 §1). NAT 뒤 여러 장비면 비우고 헤더 장비 ID로 가른다. */
  readonly sourceIps: readonly string[];
  /** 로그 매칭: 로그 헤더의 장비 ID(예: `0215b3`). 없으면 `null`. */
  readonly headerDeviceId: string | null;
  /** 이 장비의 로그를 받는 리스너. 정하지 않았으면 `null`(어느 리스너로 와도 받는다). */
  readonly listenerId: string | null;
  readonly logTypeId: string;
  readonly status: ReceptionStatus;
  readonly lastReceivedAt: string | null;
  /** 장비가 `logging.configure` 능력을 가졌는가(ADR-0004 §2). 커넥터가 없어 지금은 자리만. */
  readonly canConfigureLogging: boolean;
}

export interface UnregisteredSource {
  readonly sourceIp: string;
  readonly headerDeviceId: string | null;
  /** 이 출발지의 로그가 들어온 리스너. */
  readonly listenerId: string;
  readonly events: number;
  readonly lastSeenAt: string;
  /** 로그 모양으로 짐작한 장비 유형. 짐작하지 못하면 `null`. */
  readonly guessedType: DeviceTypeName | null;
}

/** 목 리스너 id는 목 서버의 기본 리스너(`l-udp-514-1` 등)와 같게 맞췄다 — 화면에서 실제 리스너 목록과 이어 보이게. */
export const MOCK_DEVICES: readonly ManagedDevice[] = [
  {
    id: 'dev-0001',
    name: 'hq-fw-01',
    deviceType: 'NGFW',
    site: '본사',
    sourceIps: ['10.10.0.1', '10.10.0.2'],
    headerDeviceId: '0215b3',
    listenerId: 'l-udp-514-1',
    logTypeId: 'ngfw-default',
    status: 'receiving',
    lastReceivedAt: '2026-12-06T09:41:58Z',
    canConfigureLogging: true,
  },
  {
    id: 'dev-0002',
    name: 'hq-ips-01',
    deviceType: 'IPS',
    site: '본사',
    sourceIps: ['10.10.0.21'],
    headerDeviceId: null,
    listenerId: 'l-tcp-601-2',
    logTypeId: 'ips-default',
    status: 'receiving',
    lastReceivedAt: '2026-12-06T09:41:57Z',
    canConfigureLogging: true,
  },
  {
    id: 'dev-0003',
    name: 'dc-ddos-01',
    deviceType: 'DDOS',
    site: 'IDC',
    sourceIps: ['172.16.5.10'],
    headerDeviceId: null,
    listenerId: 'l-udp-514-1',
    logTypeId: 'ddos-default',
    status: 'silent',
    lastReceivedAt: '2026-12-06T07:12:03Z',
    canConfigureLogging: false,
  },
  {
    id: 'dev-0004',
    name: 'branch-fw-07',
    deviceType: 'NGFW',
    site: '부산 지점',
    sourceIps: [],
    headerDeviceId: '03a9f1',
    listenerId: null,
    logTypeId: 'custom-edgewall',
    status: 'never',
    lastReceivedAt: null,
    canConfigureLogging: false,
  },
];

export const MOCK_UNREGISTERED: readonly UnregisteredSource[] = [
  {
    sourceIp: '10.10.0.31',
    headerDeviceId: null,
    listenerId: 'l-udp-514-1',
    events: 18_204,
    lastSeenAt: '2026-12-06T09:41:55Z',
    guessedType: 'NGFW',
  },
  {
    sourceIp: '192.168.40.7',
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
/** 장비 하나에 둘 수 있는 출발지 IP 수 상한. 이중화·관리 포트를 넉넉히 덮는 값이다. 붙여 넣기 폭탄을 막는다. */
export const SOURCE_IPS_MAX = 32;
/** 로그 헤더 장비 ID 모양. 장비가 찍는 짧은 16진·영숫자 ID(예: `0215b3`). */
const HEADER_DEVICE_ID = /^[0-9A-Za-z_-]{1,32}$/;
const IPV4 = /^(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}$/;
/** IPv6는 모양만 본다(16진·콜론, 길이 상한). 정확한 해석은 서버가 한다. */
const IPV6 = /^[0-9A-Fa-f:]{2,39}$/;

export interface DeviceDraft {
  readonly name: string;
  readonly deviceType: DeviceTypeName;
  readonly site: string;
  /** 쉼표·공백·줄바꿈으로 나눈 출발지 IP 글. */
  readonly sourceIpsText: string;
  readonly headerDeviceId: string;
  readonly listenerId: string;
  readonly logTypeId: string;
}

export function emptyDraft(type: DeviceTypeName = 'NGFW'): DeviceDraft {
  return {
    name: '',
    deviceType: type,
    site: '',
    sourceIpsText: '',
    headerDeviceId: '',
    listenerId: '',
    logTypeId: deviceType(type).defaultLogType,
  };
}

/** 미등록 출발지에서 "이 장비 등록"을 누르면 채워 둘 값. */
export function draftFromUnregistered(source: UnregisteredSource): DeviceDraft {
  const base = emptyDraft(source.guessedType ?? 'NGFW');
  return {
    ...base,
    sourceIpsText: source.sourceIp,
    headerDeviceId: source.headerDeviceId ?? '',
    listenerId: source.listenerId,
  };
}

export function splitSourceIps(text: string): readonly string[] {
  return [...new Set(text.split(/[\s,]+/).filter((part) => part.length > 0))];
}

function isIp(value: string): boolean {
  return IPV4.test(value) || (value.includes(':') && IPV6.test(value));
}

/**
 * 등록 값 검사. 문제가 없으면 빈 목록.
 *
 * 매칭 규칙(navigation.md §3.3): 출발지 IP나 헤더 장비 ID 중 하나는 있어야 한다. 같은 출발지 IP·헤더 장비 ID를 두 장비가 가지면
 * ingest가 어느 장비인지 정할 수 없으므로 막는다.
 */
export function draftProblems(draft: DeviceDraft, existing: readonly ManagedDevice[]): readonly string[] {
  const problems: string[] = [];
  const name = draft.name.trim();
  if (name.length === 0 || name.length > DEVICE_NAME_MAX) problems.push(`이름은 1~${DEVICE_NAME_MAX}자다.`);
  else if (existing.some((device) => device.name === name)) problems.push(`같은 이름의 장비가 있다: ${name}`);

  const ips = splitSourceIps(draft.sourceIpsText);
  const headerId = draft.headerDeviceId.trim();
  if (ips.length === 0 && headerId.length === 0) problems.push('출발지 IP나 로그 헤더 장비 ID 중 하나는 있어야 로그를 이 장비로 맞출 수 있다.');
  if (ips.length > SOURCE_IPS_MAX) problems.push(`출발지 IP는 ${SOURCE_IPS_MAX}개까지다.`);
  else {
    const bad = ips.filter((ip) => !isIp(ip));
    // 잘못된 값을 그대로 다 되돌리지 않는다 — 개수와 첫 값만(길이는 위에서 묶였다).
    if (bad.length > 0) problems.push(`IP 주소가 아니다: ${bad[0]?.slice(0, 45) ?? ''}${bad.length > 1 ? ` 외 ${bad.length - 1}개` : ''}`);
    for (const ip of ips) {
      const owner = existing.find((device) => device.sourceIps.includes(ip));
      if (owner !== undefined) problems.push(`${ip}는 이미 ${owner.name}의 출발지다.`);
    }
  }
  if (headerId.length > 0) {
    if (!HEADER_DEVICE_ID.test(headerId)) problems.push('헤더 장비 ID는 영숫자·_·- 1~32자다.');
    else {
      const owner = existing.find((device) => device.headerDeviceId === headerId);
      if (owner !== undefined) problems.push(`헤더 장비 ID ${headerId}는 이미 ${owner.name}의 것이다.`);
    }
  }
  if (!LOG_TYPE_OPTIONS.some((option) => option.id === draft.logTypeId)) problems.push('로그 유형을 고른다.');
  return problems;
}

/** 검사를 통과한 값으로 장비를 만든다. id는 목 순번이다(실제로는 서버가 정한다). */
export function deviceFromDraft(draft: DeviceDraft, seq: number): ManagedDevice {
  const headerId = draft.headerDeviceId.trim();
  return {
    id: `dev-new-${seq}`,
    name: draft.name.trim(),
    deviceType: draft.deviceType,
    site: draft.site.trim(),
    sourceIps: splitSourceIps(draft.sourceIpsText),
    headerDeviceId: headerId.length === 0 ? null : headerId,
    listenerId: draft.listenerId.length === 0 ? null : draft.listenerId,
    logTypeId: draft.logTypeId,
    status: 'never',
    lastReceivedAt: null,
    canConfigureLogging: false,
  };
}

/** 새 장비가 덮는 미등록 출발지(같은 출발지 IP나 헤더 장비 ID)를 뺀다 — 등록하면 그 출발지는 더 이상 미등록이 아니다. */
export function remainingUnregistered(
  sources: readonly UnregisteredSource[],
  device: ManagedDevice,
): readonly UnregisteredSource[] {
  return sources.filter(
    (source) =>
      !device.sourceIps.includes(source.sourceIp) &&
      (source.headerDeviceId === null || source.headerDeviceId !== device.headerDeviceId),
  );
}
