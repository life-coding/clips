/**
 * 장비 대장·리비전·격리분 클라이언트(S5)의 경로와 질의 인자. fetch를 바꿔 끼운다 — 네트워크에 붙지 않는다 (AGENTS.md §6).
 */
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  createDevice,
  deleteDevice,
  issueDeviceToken,
  listDeviceReceiveStatus,
  listDeviceTypes,
  listDevices,
  listUnregisteredSources,
  revokeDeviceToken,
  updateDevice,
} from '../device-registry.js';
import { getConfigRevision } from '../ingest-config.js';
import { getCandidateQuarantine, reprocessCandidateQuarantine } from '../log-onboarding.js';

afterEach(() => {
  vi.unstubAllGlobals();
});

function recordCalls(): string[] {
  const calls: string[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string, init?: RequestInit) => {
      calls.push(`${init?.method ?? 'GET'} ${input}`);
      return init?.method === 'DELETE'
        ? new Response(null, { status: 204 })
        : new Response('{}', { status: 200, headers: { 'content-type': 'application/json' } });
    }),
  );
  return calls;
}

describe('장비 대장 (device-registry.yaml)', () => {
  it('목록의 선택 인자는 준 것만 보낸다 — include_deleted=false는 생략', async () => {
    const calls = recordCalls();
    await listDevices();
    await listDevices({ includeDeleted: true, q: 'fw 1', deviceTypeCode: 1 });
    await listDevices({ includeDeleted: false });
    expect(calls).toEqual([
      'GET /api/v1/devices',
      'GET /api/v1/devices?include_deleted=true&device_type_code=1&q=fw+1',
      'GET /api/v1/devices',
    ]);
  });

  it('등록·수정·삭제·토큰 발급·폐기의 메서드와 경로', async () => {
    const calls = recordCalls();
    const spec = { name: 'fw', device_type_code: 1 };
    await createDevice(spec);
    await updateDevice(7, spec);
    await deleteDevice(7);
    await issueDeviceToken(7);
    await revokeDeviceToken(7, 'tok/1');
    expect(calls).toEqual([
      'POST /api/v1/devices',
      'PUT /api/v1/devices/7',
      'DELETE /api/v1/devices/7',
      'POST /api/v1/devices/7/tokens',
      'DELETE /api/v1/devices/7/tokens/tok%2F1',
    ]);
  });

  it('미등록·수신 상태·장비 유형·리비전·격리분 경로', async () => {
    const calls = recordCalls();
    await listUnregisteredSources({ limit: 50 });
    await listDeviceReceiveStatus({ state: 'stale' });
    await listDeviceReceiveStatus({ limit: 20, state: 'stale', deviceTypeCodes: [1, 5] });
    await listDeviceTypes();
    await getConfigRevision();
    await getCandidateQuarantine('ab', { cursor: 'c1', limit: 20 });
    await reprocessCandidateQuarantine('ab');
    expect(calls).toEqual([
      'GET /api/v1/devices/unregistered?limit=50',
      'GET /api/v1/devices/status?state=stale',
      'GET /api/v1/devices/status?limit=20&state=stale&device_type_code=1&device_type_code=5',
      'GET /api/v1/device-types',
      'GET /api/v1/ingest/config/revision',
      'GET /api/v1/ingest/candidates/ab/quarantine?cursor=c1&limit=20',
      'POST /api/v1/ingest/candidates/ab/reprocess',
    ]);
  });
});
