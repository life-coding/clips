/** H39 목(일별 저장 사용량·장비 끊긴 시간)이 명세를 지키는지 본다. 네트워크에 붙지 않는다. */
import { describe, expect, it } from 'vitest';
import { buildSpecValidators } from '../spec-schemas.ts';
import { MockState } from '../state.ts';
import { deviceOutages, storageDaily } from '../storage-outages.ts';

const spec = buildSpecValidators();
const NOW_MS = Date.parse('2026-12-26T06:00:00Z');

describe('H39 목', () => {
  it('일별 저장 사용량이 StorageDailyUsage를 지키고 오늘을 평균에서 뺀다', () => {
    const body = storageDaily(new URLSearchParams(), NOW_MS);
    const validate = spec.validator('ops-metrics.yaml', 'StorageDailyUsage');
    expect(validate(body), spec.explain(validate)).toBe(true);
    expect(body?.days).toHaveLength(30);
    expect(body?.days.at(-1)?.day).toBe('2026-12-26');
    expect(storageDaily(new URLSearchParams({ days: '0' }), NOW_MS)).toBeNull();
  });

  it('장비 끊긴 시간이 DeviceOutageListResponse를 지킨다', () => {
    const state = new MockState(undefined, NOW_MS);
    const devices = state.registry.status(new URLSearchParams({ limit: '1000' }), NOW_MS).devices;
    const body = deviceOutages(
      new URLSearchParams({ from: '2026-12-25T00:00:00Z', to: '2026-12-26T00:00:00Z' }),
      devices,
      NOW_MS,
    );
    const validate = spec.validator('device-registry.yaml', 'DeviceOutageListResponse');
    expect(validate(body), spec.explain(validate)).toBe(true);
    expect(body?.summary.devices).toBe(body?.devices.length);
    expect(deviceOutages(new URLSearchParams({ from: 'x', to: 'y' }), devices, NOW_MS)).toBeNull();
  });
});
