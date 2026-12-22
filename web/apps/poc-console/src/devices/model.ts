/**
 * System › Devices(관리 장비 등록) 화면의 모델 — 장비 대장 API(spec/openapi/device-registry.yaml, S5)에 붙는다(J11).
 *
 * 설계는 docs/ui/navigation.md §3, 규칙은 수신 설정 명세 docs/spec/ingest-config.md: 장비 = **누가** 보내나(이름·장비 유형·site·
 * 식별 키·허용 출발지·로그 유형·시간대·토큰). **장비는 리스너에 묶이지 않는다**(§4.1) — 어느 리스너로 보내도 같은 장비다.
 *
 * 화면 검사(`draftProblems`)는 편의다. server가 같은 규칙을 다시 본다(이름·키 중복 409, 키 상한·식별 방법·모르는 참조 422) —
 * docs/coding-rules.md §3.3. 그래서 여기서는 **이미 읽은 목록으로 알 수 있는 것**만 미리 막는다.
 */
import {
  DEVICE_MATCH_KEYS_MAX,
  DEVICE_NAME_MAX,
  type Device,
  type DeviceReceiveState,
  type DeviceSpec,
  type DeviceType,
  type IdentMode,
  type UnregisteredSource,
} from '@web/api-client';
import { PATHS } from '@web/shell';

export const IDENT_MODE_LABELS: Record<IdentMode, string> = {
  ip: '출발지 IP만',
  hostname_first: 'syslog 호스트 이름 우선, 없으면 IP',
  header_id_first: '헤더 장비 ID 우선, 없으면 IP',
};

/** 장비별 수신 상태(device-registry.yaml `DeviceReceiveState`)의 화면 글. `unknown`은 "끊김"이 아니다 — 지표를 못 받는 중이다. */
export const RECEIVE_STATE_LABELS: Record<DeviceReceiveState, string> = {
  receiving: '수신 중',
  stale: '끊김',
  never: '받은 적 없음',
  unknown: '모름',
};

/** 미등록 출발지 목록으로 바로 가는 링크(Ingestion › Status·Monitor › Devices의 "미등록 장비" 타일). */
export const UNREGISTERED_HREF = `#${PATHS.devices}?unregistered=1`;

/** 해시에 `unregistered=1`이 있으면 미등록 출발지를 먼저 보인다. 다른 값은 무시한다(사용자가 고칠 수 있는 값이다). */
export function wantsUnregistered(hash: string): boolean {
  const at = hash.indexOf('?');
  return new URLSearchParams(at < 0 ? '' : hash.slice(at + 1)).get('unregistered') === '1';
}

/** 장비 유형 코드 → `방화벽 (NGFW)`. 목록에 없으면(폐기·사용자 정의를 아직 못 읽음) 코드를 그대로 보인다. */
export function deviceTypeLabel(types: readonly DeviceType[], code: number | null | undefined): string {
  if (code == null) return '';
  const found = types.find((type) => type.code === code);
  return found === undefined ? `유형 ${code}` : `${found.display_name} (${found.name})`;
}

// --- 등록 입력 --------------------------------------------------------------

/** syslog HOSTNAME·헤더 장비 ID 글자 규칙(device-registry.yaml: 출력 가능한 ASCII, 공백 없음). */
const PRINTABLE = /^[!-~]+$/;
const HOSTNAME_MAX = 255;
const HEADER_ID_MAX = 128;
const IPV4 = /^(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}$/;
/** IPv6는 모양만 본다(16진·콜론, IPv4-mapped의 점, 길이 상한 — 명세 `IpAddress`와 같다). 정확한 해석·정규화는 server가 한다. */
const IPV6 = /^[0-9A-Fa-f:.]{2,39}$/;
/** IANA 시간대 이름 상한·모양(`DeviceSpec.timezone`). */
const TIMEZONE_MAX = 64;
const TIMEZONE = /^[A-Za-z][A-Za-z0-9_+-]*(\/[A-Za-z0-9_+-]+)*$/;
const SITE_MAX = 4294967295;

export interface DeviceDraft {
  readonly name: string;
  readonly deviceTypeCode: number;
  /** site 번호 글(ADR-0002). 비우면 0(온프레미스 기본 사이트). */
  readonly siteText: string;
  readonly identMode: IdentMode;
  /** 쉼표·공백·줄바꿈으로 나눈 출발지 IP 글. */
  readonly sourceIpsText: string;
  /** 쉼표·공백·줄바꿈으로 나눈 syslog 호스트 이름 글. `hostname_first`일 때만 보낸다. */
  readonly hostnamesText: string;
  /** 쉼표·공백·줄바꿈으로 나눈 헤더 장비 ID 글. `header_id_first`일 때만 보낸다. */
  readonly headerIdsText: string;
  /** 쉼표·공백·줄바꿈으로 나눈 허용 출발지(IP·CIDR) 글. 호스트 이름·헤더 ID 식별일 때만 보낸다. */
  readonly allowedSourcesText: string;
  /** 로그 유형 ID. 빈 글이면 장비 유형의 기본 로그 유형(`log_type_id: null`, IC-R6). */
  readonly logTypeId: string;
  /** IANA 시간대. 빈 글이면 어플라이언스 시간대. */
  readonly timezone: string;
  readonly enabled: boolean;
}

export function emptyDraft(deviceTypeCode = 1): DeviceDraft {
  return {
    name: '',
    deviceTypeCode,
    siteText: '',
    identMode: 'ip',
    sourceIpsText: '',
    hostnamesText: '',
    headerIdsText: '',
    allowedSourcesText: '',
    logTypeId: '',
    timezone: '',
    enabled: true,
  };
}

/** 수정 플라이아웃의 처음 값. */
export function draftFromDevice(device: Device): DeviceDraft {
  return {
    name: device.name,
    deviceTypeCode: device.device_type_code,
    siteText: device.site_id === 0 ? '' : String(device.site_id),
    identMode: device.ident_mode,
    sourceIpsText: (device.match.source_ips ?? []).join(', '),
    hostnamesText: (device.match.hostnames ?? []).join(', '),
    headerIdsText: (device.match.header_ids ?? []).join(', '),
    allowedSourcesText: (device.match.allowed_sources ?? []).join(', '),
    logTypeId: device.log_type_id ?? '',
    timezone: device.timezone ?? '',
    enabled: device.enabled,
  };
}

/**
 * 미등록 출발지에서 "이 장비 등록"을 누르면 채워 둘 값(IC-R5). 호스트 이름이 보였으면 그 식별 방법을 제안하지 않는다 —
 * 중계 서버 뒤인지 화면은 모른다. 출발지 IP로 맞추는 것이 기본이고, 호스트 이름은 칸에만 채워 둔다(고르면 바로 쓰게).
 * 짐작한 장비 유형(`guessed_device_type_code`)은 제안일 뿐이라 있을 때만 쓴다.
 */
export function draftFromUnregistered(source: UnregisteredSource, fallbackTypeCode = 1): DeviceDraft {
  const base = emptyDraft(source.guessed_device_type_code ?? fallbackTypeCode);
  return {
    ...base,
    sourceIpsText: source.source_ip,
    hostnamesText: source.hostname ?? '',
    headerIdsText: source.header_device_id ?? '',
    // 호스트 이름 식별을 고르면 그 출발지만 받게 처음 값을 둔다(IC-N5).
    allowedSourcesText: source.source_ip,
  };
}

/** 쉼표·공백·줄바꿈으로 나눈다. 같은 값(대소문자 무시)은 하나로 — server도 장비 안의 중복은 합친다. */
export function splitList(text: string): readonly string[] {
  const out: string[] = [];
  for (const part of text.split(/[\s,]+/)) {
    if (part.length > 0 && !out.some((value) => value.toLowerCase() === part.toLowerCase())) out.push(part);
  }
  return out;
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

/** IANA 시간대 이름인가. 모양을 보고, 브라우저가 아는 이름만 받는다(Intl이 모르는 이름을 주면 RangeError). */
export function isTimezone(value: string): boolean {
  if (value.length === 0 || value.length > TIMEZONE_MAX || !TIMEZONE.test(value)) return false;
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

/** 이 식별 방법이 실제로 보내는 키(고른 식별 방법에 쓰지 않는 키는 버린다 — 쓰지 않는 키가 다른 장비의 등록을 막지 않게). */
function keysFor(draft: DeviceDraft): { ips: readonly string[]; hostnames: readonly string[]; headerIds: readonly string[]; allowed: readonly string[] } {
  return {
    ips: splitList(draft.sourceIpsText),
    hostnames: draft.identMode === 'hostname_first' ? splitList(draft.hostnamesText) : [],
    headerIds: draft.identMode === 'header_id_first' ? splitList(draft.headerIdsText) : [],
    allowed: draft.identMode === 'ip' ? [] : splitList(draft.allowedSourcesText),
  };
}

/** 폼 칸. 오류를 그 칸 바로 아래에 보이려고 쓴다(J36). */
export type DeviceField = 'name' | 'deviceType' | 'site' | 'identMode' | 'sourceIps' | 'hostnames' | 'headerIds' | 'allowedSources' | 'logType' | 'timezone';

export interface DraftProblem {
  readonly field: DeviceField;
  readonly text: string;
}

/**
 * 등록·수정 값 검사. 문제가 없으면 빈 목록.
 *
 * @param existing 지금 읽은 장비(삭제되지 않은 것). 이름·키 중복을 미리 본다 — 목록 밖의 장비는 server가 409로 막는다.
 * @param selfId 수정이면 그 장비. 자기 키와는 겹쳐도 된다.
 */
export function draftFieldProblems(draft: DeviceDraft, existing: readonly Device[], selfId: number | null = null): readonly DraftProblem[] {
  const out: DraftProblem[] = [];
  const problems = { push: (field: DeviceField, text: string): void => void out.push({ field, text }) };
  const others = existing.filter((device) => device.id !== selfId && device.deleted_at === null);
  const name = draft.name.trim();
  if (name.length === 0 || name.length > DEVICE_NAME_MAX) problems.push('name', `이름은 1~${DEVICE_NAME_MAX}자다.`);
  else if (others.some((device) => device.name === name)) problems.push('name', `같은 이름의 장비가 있다: ${name}`);

  const site = draft.siteText.trim();
  if (site.length > 0 && (!/^\d{1,10}$/.test(site) || Number(site) > SITE_MAX)) problems.push('site', 'site는 0 이상 정수다.');

  const { ips, hostnames, headerIds, allowed } = keysFor(draft);
  if (draft.identMode === 'hostname_first' && hostnames.length === 0) problems.push('hostnames', '식별 방법이 호스트 이름이면 syslog 호스트 이름이 있어야 한다.');
  if (draft.identMode === 'header_id_first' && headerIds.length === 0) problems.push('headerIds', '식별 방법이 헤더 장비 ID이면 헤더 장비 ID가 있어야 한다.');
  if (draft.identMode !== 'ip' && allowed.length === 0) {
    // IC-N5: 호스트 이름·헤더 ID는 로그 안의 값이라 위조할 수 있다. 받아 줄 출발지를 정해야 한다.
    problems.push('allowedSources', '호스트 이름·헤더 장비 ID로 식별하려면 허용 출발지가 있어야 한다.');
  }

  const total = ips.length + hostnames.length + headerIds.length + allowed.length;
  if (total > DEVICE_MATCH_KEYS_MAX) {
    problems.push('sourceIps', `식별 키와 허용 출발지는 합쳐 ${DEVICE_MATCH_KEYS_MAX}개까지다(지금 ${total}개).`);
    return out;
  }
  const badIps = ips.filter((ip) => !isIp(ip));
  if (badIps.length > 0) problems.push('sourceIps', firstBad('IP 주소가 아니다', badIps));
  const badAllowed = allowed.filter((entry) => !isIpOrCidr(entry));
  if (badAllowed.length > 0) problems.push('allowedSources', firstBad('허용 출발지가 IP·CIDR가 아니다', badAllowed));
  const badHosts = hostnames.filter((value) => !PRINTABLE.test(value) || value.length > HOSTNAME_MAX);
  if (badHosts.length > 0) problems.push('hostnames', firstBad(`syslog 호스트 이름은 공백 없는 ASCII 1~${HOSTNAME_MAX}자다`, badHosts));
  const badIds = headerIds.filter((value) => !PRINTABLE.test(value) || value.length > HEADER_ID_MAX);
  if (badIds.length > 0) problems.push('headerIds', firstBad(`헤더 장비 ID는 공백 없는 ASCII 1~${HEADER_ID_MAX}자다`, badIds));

  // 한 키는 장비 하나에만 속한다(§4.2 규칙 2). 호스트 이름·헤더 ID는 대소문자 무시.
  const ownerOf = (kind: 'source_ips' | 'hostnames' | 'header_ids', value: string): Device | undefined =>
    others.find((device) => (device.match[kind] ?? []).some((other) => other.toLowerCase() === value.toLowerCase()));
  for (const ip of ips) {
    const owner = ownerOf('source_ips', ip);
    if (owner !== undefined) problems.push('sourceIps', `${ip}는 이미 ${owner.name}의 출발지다.`);
  }
  for (const host of hostnames) {
    const owner = ownerOf('hostnames', host);
    if (owner !== undefined) problems.push('hostnames', `호스트 이름 ${host}는 이미 ${owner.name}의 것이다.`);
  }
  for (const id of headerIds) {
    const owner = ownerOf('header_ids', id);
    if (owner !== undefined) problems.push('headerIds', `헤더 장비 ID ${id}는 이미 ${owner.name}의 것이다.`);
  }
  const timezone = draft.timezone.trim();
  if (timezone.length > 0 && !isTimezone(timezone)) problems.push('timezone', '시간대는 IANA 이름이다(예: Asia/Seoul, UTC).');
  return out;
}

/** 등록·수정 값 검사(줄만). 문제가 없으면 빈 목록. 칸별로 보이려면 `draftFieldProblems`. */
export function draftProblems(draft: DeviceDraft, existing: readonly Device[], selfId: number | null = null): readonly string[] {
  return draftFieldProblems(draft, existing, selfId).map((problem) => problem.text);
}

/** 문제들을 칸별로 묶는다. */
export function groupByField(problems: readonly DraftProblem[]): Partial<Record<DeviceField, readonly string[]>> {
  const out: Partial<Record<DeviceField, string[]>> = {};
  for (const problem of problems) (out[problem.field] ??= []).push(problem.text);
  return out;
}

/**
 * server가 준 JSON Pointer(`/name`, `/match/source_ips/0`)를 폼 칸으로. 모르는 위치면 `null`(패널 아래 공통 오류로 보인다).
 */
export function fieldOfPointer(pointer: string | undefined): DeviceField | null {
  if (pointer === undefined) return null;
  const head = /^\/(name|site_id|ident_mode|device_type_code|log_type_id|timezone|match)(?:\/(source_ips|hostnames|header_ids|allowed_sources))?/.exec(pointer);
  if (head === null) return null;
  switch (head[2] ?? head[1]) {
    case 'name':
      return 'name';
    case 'site_id':
      return 'site';
    case 'ident_mode':
      return 'identMode';
    case 'device_type_code':
      return 'deviceType';
    case 'log_type_id':
      return 'logType';
    case 'timezone':
      return 'timezone';
    case 'hostnames':
      return 'hostnames';
    case 'header_ids':
      return 'headerIds';
    case 'allowed_sources':
      return 'allowedSources';
    default:
      return 'sourceIps';
  }
}

/** 검사를 통과한 값으로 요청 본문을 만든다. 빈 배열·빈 칸은 보내지 않는다(빠진 선택 칸은 server 기본값). */
export function specFromDraft(draft: DeviceDraft): DeviceSpec {
  const { ips, hostnames, headerIds, allowed } = keysFor(draft);
  const site = draft.siteText.trim();
  const timezone = draft.timezone.trim();
  return {
    name: draft.name.trim(),
    device_type_code: draft.deviceTypeCode,
    site_id: site.length === 0 ? 0 : Number(site),
    ident_mode: draft.identMode,
    match: {
      ...(ips.length > 0 ? { source_ips: [...ips] } : {}),
      ...(hostnames.length > 0 ? { hostnames: [...hostnames] } : {}),
      ...(headerIds.length > 0 ? { header_ids: [...headerIds] } : {}),
      ...(allowed.length > 0 ? { allowed_sources: [...allowed] } : {}),
    },
    log_type_id: draft.logTypeId === '' ? null : draft.logTypeId,
    timezone: timezone.length === 0 ? null : timezone,
    enabled: draft.enabled,
  };
}

/** 장비의 식별 키를 한 줄로(표 "식별 키" 칸). 쓰는 키만 — 식별 방법이 쓰지 않는 키는 보이지 않는다. */
export function describeMatch(device: Pick<Device, 'ident_mode' | 'match'>): string {
  const parts: string[] = [];
  if (device.ident_mode === 'hostname_first') parts.push(...(device.match.hostnames ?? []).map((name) => `호스트 ${name}`));
  if (device.ident_mode === 'header_id_first') parts.push(...(device.match.header_ids ?? []).map((id) => `ID ${id}`));
  parts.push(...(device.match.source_ips ?? []));
  return parts.join(', ');
}

/**
 * server의 키 중복 거절(`409 device.registry.key-conflict`)을 사람이 읽는 줄로. `errors[].pointer`는 이 요청의 위치
 * (`/match/source_ips/0`), `reason`은 그 키를 가진 장비의 `id`다. 모르는 장비면 번호를 그대로 보인다.
 */
export function keyConflictLines(
  items: readonly { readonly pointer?: string; readonly reason: string }[],
  spec: DeviceSpec,
  devices: readonly Device[],
): readonly string[] {
  return items.map((item) => {
    const match = /^\/match\/(source_ips|hostnames|header_ids)\/(\d+)$/.exec(item.pointer ?? '');
    const value = match === null ? null : spec.match?.[match[1] as 'source_ips' | 'hostnames' | 'header_ids']?.[Number(match[2])];
    const owner = devices.find((device) => String(device.id) === item.reason);
    return `${value ?? item.pointer ?? '키'}는 이미 ${owner?.name ?? `장비 ${item.reason}`}의 것이다.`;
  });
}

/** `keyConflictLines`의 칸별 판 — 겹친 키를 그 키를 적은 칸 아래에 보인다(J36). */
export function keyConflictProblems(
  items: readonly { readonly pointer?: string; readonly reason: string }[],
  spec: DeviceSpec,
  devices: readonly Device[],
): readonly DraftProblem[] {
  const lines = keyConflictLines(items, spec, devices);
  return items.map((item, at) => ({ field: fieldOfPointer(item.pointer) ?? 'sourceIps', text: lines[at] ?? '' }));
}
