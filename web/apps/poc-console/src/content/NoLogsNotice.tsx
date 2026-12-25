/**
 * T7 뒷부분(docs/ui/type-tabs.md, J39 남은 문제 → FC1): 장비 유형 탭에서 그 유형의 장비는 등록돼 있는데 **어느 장비도 로그를 받은 적이
 * 없으면** "로그 없음 — 수신 설정으로" 안내를 탭 줄 아래에 둔다. 장비가 없으면 탭 자체가 숨으므로(T7 앞부분) 여기 오지 않는다.
 *
 * 판정은 server의 장비 수신 상태(`GET /api/v1/devices/status?device_type_code=…`)다: 돌려받은 장비가 하나 이상이고 모두 `never`(받은 적 없음)일
 * 때만. `unknown`(ingest 지표를 못 받는다)이나 `stale`(받은 적은 있다)은 "로그 없음"이 아니다. 조회가 실패하면 안내를 그리지 않는다 —
 * 모르는 것을 "없다"로 말하지 않는다.
 */
import { useEffect, useState } from 'react';
import { listDeviceReceiveStatus, type DeviceReceiveStatus } from '@web/api-client';
import { PATHS } from '@web/shell';

/** 한 번에 볼 장비 수(devices/status `Limit` 최대). 넘으면 첫 쪽만 본다 — 첫 쪽에 받은 장비가 있으면 "로그 없음"이 아니다. */
const STATUS_LIMIT = 1000;

/** 장비 목록 → "등록됐지만 로그를 받은 적 없음"인가. */
export function noLogsYet(devices: readonly Pick<DeviceReceiveStatus, 'state'>[], hasMore: boolean): boolean {
  return devices.length > 0 && !hasMore && devices.every((device) => device.state === 'never');
}

export function NoLogsNotice({ codes, label }: { readonly codes: readonly number[]; readonly label: string }) {
  const [empty, setEmpty] = useState(false);
  const key = codes.join(',');
  useEffect(() => {
    setEmpty(false);
    if (key.length === 0) return undefined;
    const controller = new AbortController();
    listDeviceReceiveStatus({ limit: STATUS_LIMIT, deviceTypeCodes: key.split(',').map(Number) }, { signal: controller.signal }).then(
      (response) => {
        if (!controller.signal.aborted) setEmpty(noLogsYet(response.devices, response.page.has_more));
      },
      // 판정할 수 없다 — 안내를 그리지 않는다(위 머리 주석).
      () => undefined,
    );
    return () => controller.abort();
  }, [key]);
  if (!empty) return null;
  return (
    <p className="cb-nologs" role="status">
      {label} 장비는 등록됐지만 아직 받은 로그가 없다 — <a href={`#${PATHS.listeners}`}>수신 설정으로</a>
    </p>
  );
}
