/**
 * 장비 ID → 장비 이름(R3-11). 위젯 표·범례·검색 결과에서 장비를 번호(1·3·4) 대신 대장 이름(hq-fw-01)으로 보여,
 * 알람·Monitor Devices(이름으로 보인다)와 맞춰 볼 수 있게 한다. 값(조건·드릴다운)은 그대로 번호다 — 이름은 보이는 글자만.
 *
 * 이름은 장비 대장의 값이라 화면마다 따로 읽지 않고 앱에서 한 번 읽어 나눠 쓴다. 장비를 등록·이름 바꾸면 바뀌므로
 * {@link NAMES_TTL_MS}가 지나면 다시 읽는다. 실패하면 빈 사전 — 번호 그대로 그린다(이름은 보조 정보다).
 */
import { createContext, useEffect, useState } from 'react';
import { BACKGROUND_HEADERS, listDeviceReceiveStatus } from '@web/api-client';

/** 다시 읽는 간격. 장비 이름은 드물게 바뀐다 — 보드 갱신(5~60초)마다 묻지 않는다. */
export const NAMES_TTL_MS = 5 * 60_000;

/** 한 번에 읽는 장비 상한(장비 상태 API 상한과 같다). 넘는 장비는 번호로 보인다. */
const LIMIT = 1000;

let cache: { readonly at: number; readonly names: Promise<ReadonlyMap<string, string>> } | null = null;

/** 장비 ID(글자) → 이름. 키를 글자로 두는 것은 결과 칸 값이 수·글자 어느 쪽으로 와도 같게 찾기 위해서다. */
export function loadDeviceNames(nowMs: number = Date.now()): Promise<ReadonlyMap<string, string>> {
  if (cache !== null && nowMs - cache.at < NAMES_TTL_MS) return cache.names;
  const names = listDeviceReceiveStatus({ limit: LIMIT }, { headers: BACKGROUND_HEADERS })
    .then((response) => new Map(response.devices.map((device) => [String(device.device_id), device.name] as const)))
    .catch(() => {
      cache = null;
      return new Map<string, string>();
    });
  cache = { at: nowMs, names };
  return names;
}

/** 시험용 — 캐시를 비운다. */
export function forgetDeviceNames(): void {
  cache = null;
}

/** 검색 화면이 한 번 읽어 결과 칸(`FieldValue`)에 나눠 주는 장비 이름. 없으면 빈 사전 — 번호 그대로. */
export const DeviceNamesContext = createContext<ReadonlyMap<string, string>>(new Map());

/** 장비 이름을 읽어 상태로 둔다(읽기 전·실패는 빈 사전). */
export function useDeviceNames(): ReadonlyMap<string, string> {
  const [names, setNames] = useState<ReadonlyMap<string, string>>(new Map());
  useEffect(() => {
    let alive = true;
    void loadDeviceNames().then((loaded) => {
      if (alive) setNames(loaded);
    });
    return () => {
      alive = false;
    };
  }, []);
  return names;
}

/** 장비 칸인가. 결과 칸 이름 `device_id`만 — 장비 지식이 아니라 공통 필드(ADR-0002)다. */
export function isDeviceColumn(column: string): boolean {
  return column === 'device_id';
}
