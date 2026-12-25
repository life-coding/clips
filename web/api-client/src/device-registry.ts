/**
 * 장비 대장 API (spec/openapi/device-registry.yaml, S5).
 *
 * 장비 = **누가** 보내나. 장비는 리스너에 묶이지 않는다(docs/spec/ingest-config.md §4.1) — 리스너는 ops-metrics.ts,
 * 로그 유형은 log-onboarding.ts가 다룬다. 바꾸는 요청은 모두 server의 설정 리비전을 1 올리고, ingest 반영 여부는
 * ingest-config.ts의 `getConfigRevision`으로 본다.
 */
import { getJson, query, sendJson, type RequestOptions } from './http.js';
import type { components } from './generated/device-registry.js';

type Schemas = components['schemas'];

export type Device = Schemas['Device'];
export type DeviceSpec = Schemas['DeviceSpec'];
export type DeviceListResponse = Schemas['DeviceListResponse'];
export type IdentMode = Schemas['IdentMode'];
export type MatchKeys = Schemas['MatchKeys'];
export type DeviceToken = Schemas['DeviceToken'];
export type DeviceTokenRequest = Schemas['DeviceTokenRequest'];
export type IssuedDeviceToken = Schemas['IssuedDeviceToken'];
export type UnregisteredSource = Schemas['UnregisteredSource'];
export type UnregisteredListResponse = Schemas['UnregisteredListResponse'];
export type DeviceReceiveState = Schemas['DeviceReceiveState'];
export type DeviceReceiveStatus = Schemas['DeviceReceiveStatus'];
export type DeviceStatusListResponse = Schemas['DeviceStatusListResponse'];
export type DeviceOutageListResponse = Schemas['DeviceOutageListResponse'];
export type DeviceOutage = Schemas['DeviceOutage'];
export type DeviceType = Schemas['DeviceType'];
export type DeviceTypeListResponse = Schemas['DeviceTypeListResponse'];

/** 식별 방법의 닫힌 목록(`IdentMode`). 화면의 선택지 순서다. */
export const IDENT_MODES: readonly IdentMode[] = ['ip', 'hostname_first', 'header_id_first'];

/** 장비당 식별 키 + 허용 출발지 합계 상한(IC-N3). server가 `422 device.registry.too-many-keys`로 다시 막는다. */
export const DEVICE_MATCH_KEYS_MAX = 32;

/** 장비당 활성 HTTP 토큰 상한(교체하는 동안 둘). */
export const DEVICE_TOKENS_MAX = 2;

/** 장비 이름 상한(`DeviceSpec.name`). */
export const DEVICE_NAME_MAX = 64;

const BASE = '/api/v1/devices';
const enc = encodeURIComponent;

export interface DeviceFilter {
  /** 삭제된 장비("삭제됨")도 담는다. 기본은 뺀다. */
  readonly includeDeleted?: boolean;
  readonly deviceTypeCode?: number;
  readonly siteId?: number;
  /** 이름·식별 키에 이 글자가 들어간 장비(1~64자). */
  readonly q?: string;
  readonly cursor?: string;
  readonly limit?: number;
}

export function listDevices(filter: DeviceFilter = {}, options?: RequestOptions): Promise<DeviceListResponse> {
  return getJson(
    `${BASE}${query({
      include_deleted: filter.includeDeleted === true ? 'true' : undefined,
      device_type_code: filter.deviceTypeCode,
      site_id: filter.siteId,
      q: filter.q,
      cursor: filter.cursor,
      limit: filter.limit,
    })}`,
    options,
  );
}

/**
 * 장비를 등록한다. 성공하면 `201`과 `Device`다.
 *
 * @throws ApiError `409 device.registry.name-conflict`·`key-conflict`, `422 device.registry.*`(키 상한·식별 방법·모르는 참조·장비 수 상한).
 */
export function createDevice(body: DeviceSpec, options?: RequestOptions): Promise<Device> {
  return sendJson('POST', BASE, body, options);
}

/** 삭제된 장비도 돌려준다(`deleted_at`이 있다). */
export function getDevice(deviceId: number, options?: RequestOptions): Promise<Device> {
  return getJson(`${BASE}/${deviceId}`, options);
}

/**
 * 본문 전체로 바꿔 쓴다(빠진 선택 칸은 기본값). 토큰은 바꾸지 않는다.
 *
 * @throws ApiError 삭제된 장비면 `409 device.registry.deleted`, 검사 규칙은 등록과 같다.
 */
export function updateDevice(deviceId: number, body: DeviceSpec, options?: RequestOptions): Promise<Device> {
  return sendJson('PUT', `${BASE}/${deviceId}`, body, options);
}

/** "삭제됨"으로 표시한다(행을 지우지 않는다, IC-R19). 멱등이다 — 이미 삭제된 장비도 `204`. */
export function deleteDevice(deviceId: number, options?: RequestOptions): Promise<void> {
  return sendJson('DELETE', `${BASE}/${deviceId}`, undefined, options);
}

/**
 * HTTP 수집 토큰을 발급한다. **원문(`token`)은 이 응답에만 있다**(IC-N6) — 호출자는 원문을 화면 상태 밖(로그·URL·저장소)에
 * 남기지 않고, 화면을 닫으면 버린다.
 *
 * @throws ApiError 장비당 활성 토큰 2개를 넘으면 `422 device.registry.limit-exceeded`, 삭제된 장비면 `409 device.registry.deleted`.
 */
export function issueDeviceToken(
  deviceId: number,
  body: DeviceTokenRequest = {},
  options?: RequestOptions,
): Promise<IssuedDeviceToken> {
  return sendJson('POST', `${BASE}/${deviceId}/tokens`, body, options);
}

/** 멱등이다 — 없거나 이미 폐기한 토큰도 `204`. */
export function revokeDeviceToken(deviceId: number, tokenId: string, options?: RequestOptions): Promise<void> {
  return sendJson('DELETE', `${BASE}/${deviceId}/tokens/${enc(tokenId)}`, undefined, options);
}

export interface PageFilter {
  readonly cursor?: string;
  readonly limit?: number;
}

/** 미등록 출발지(IC-R5). server가 ingest 여럿의 표를 출발지 IP로 합치고, 지금 등록된 장비와 맞는 것은 뺀다. */
export function listUnregisteredSources(
  filter: PageFilter = {},
  options?: RequestOptions,
): Promise<UnregisteredListResponse> {
  return getJson(`${BASE}/unregistered${query({ cursor: filter.cursor, limit: filter.limit })}`, options);
}

/**
 * 장비별 마지막 수신·EPS·상태(IC-R10). 삭제된 장비는 담지 않는다.
 * `deviceTypeCodes`를 주면 그 유형 코드의 장비만(H37, 코드마다 `device_type_code`를 한 번씩). 비었거나 없으면 모든 유형.
 */
export function listDeviceReceiveStatus(
  filter: PageFilter & { readonly state?: DeviceReceiveState; readonly deviceTypeCodes?: readonly number[] } = {},
  options?: RequestOptions,
): Promise<DeviceStatusListResponse> {
  const search = new URLSearchParams();
  if (filter.cursor !== undefined) search.set('cursor', filter.cursor);
  if (filter.limit !== undefined) search.set('limit', String(filter.limit));
  if (filter.state !== undefined) search.set('state', filter.state);
  for (const code of filter.deviceTypeCodes ?? []) search.append('device_type_code', String(code));
  const qs = search.toString();
  return getJson(`${BASE}/status${qs.length > 0 ? `?${qs}` : ''}`, options);
}

/**
 * 기간 `[from, to)` 안 장비별 수신 끊긴 시간(H39, RP-R10). 끊긴 시간이 긴 장비부터. 요약(`summary`)은 `limit`과 무관하게 모든 장비를 센다.
 */
export function listDeviceOutages(
  filter: { readonly from: string; readonly to: string; readonly limit?: number; readonly deviceTypeCodes?: readonly number[] },
  options?: RequestOptions,
): Promise<DeviceOutageListResponse> {
  const search = new URLSearchParams();
  search.set('from', filter.from);
  search.set('to', filter.to);
  if (filter.limit !== undefined) search.set('limit', String(filter.limit));
  for (const code of filter.deviceTypeCodes ?? []) search.append('device_type_code', String(code));
  return getJson(`${BASE}/outages?${search.toString()}`, options);
}

/** 장비 유형(내장 1~999 + 사용자 정의 1000+). 페이징하지 않는다. */
export function listDeviceTypes(
  filter: { readonly includeRetired?: boolean } = {},
  options?: RequestOptions,
): Promise<DeviceTypeListResponse> {
  return getJson(
    `/api/v1/device-types${query({ include_retired: filter.includeRetired === true ? 'true' : undefined })}`,
    options,
  );
}
