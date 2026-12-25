/**
 * J45: 장비 붙이기 — 장비 행 한 줄 진단(왜 안 들어오나 + 할 일), 장비(device_id) 조건 로그 링크, 등록한 패널 안에서 첫 로그 확인.
 * 가짜 API를 fetch 자리에 꽂는다 — 네트워크에 붙지 않는다(AGENTS.md §6).
 */
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { Candidate, ConfigRevisionSummary, Device, DeviceReceiveStatus, DeviceSpec, Listener, ModuleCounter, UnregisteredSource } from '@web/api-client';
import { DEVICES, DEVICE_STATUS, DEVICE_TYPES, LISTENERS, SNAPSHOT, UNREGISTERED, device } from './fixtures.ts';
import { DevicesPage } from '../pages/DevicesPage.tsx';
import { applyState, diagnoseDevice, likelySources, type DiagnosisInputs } from '../devices/diagnosis.ts';
import { deviceLogsHref } from '../devices/links.ts';
import { firstLogsRequest, listenerTarget } from '../devices/Onboarding.tsx';
import { parseState } from '../search/state.ts';

const LISTENING: Listener = LISTENERS.listeners[0]!;
const BROKEN: Listener = { ...LISTENING, id: 'tcp-6514', name: 'syslog-tls', protocol: 'tls', port: 6514, status: 'error', error: 'bind: address already in use' };

function config(applied: number, state: 'in_sync' | 'applying' | 'failed' = 'in_sync'): ConfigRevisionSummary {
  return { server_revision: Math.max(applied, 4), ingests: [{ process: 'ingest', state, applied: { applied_revision: applied, source: 'server' } }] };
}

const BASE: DiagnosisInputs = { listeners: [LISTENING], sources: [], candidates: [], modules: [], config: config(4) };

function status(patch: Partial<DeviceReceiveStatus> & Pick<DeviceReceiveStatus, 'state'>): DeviceReceiveStatus {
  return { device_id: 1, name: 'hq-fw-01', device_type_code: 1, eps: null, last_received_at: null, last_received_date: null, ...patch };
}

function candidate(patch: Partial<Candidate>): Candidate {
  return {
    id: 'c-1',
    status: 'new',
    listener: { protocol: 'udp', port: 514 },
    format: 'cef',
    format_confidence: 0.9,
    signature: 'CEF:0|X|Y|1',
    senders: ['10.10.0.1'],
    sender_count: 1,
    event_count: 120,
    first_seen: '2026-12-06T09:00:00Z',
    last_seen: '2026-12-06T09:40:00Z',
    suggested_name: null,
    log_type_id: null,
    device_id: 1,
    ...patch,
  } as Candidate;
}

function source(patch: Partial<UnregisteredSource> & Pick<UnregisteredSource, 'source_ip'>): UnregisteredSource {
  return { hostname: null, header_device_id: null, listener_id: 'udp-514', event_count: 50, first_seen: '2026-12-06T09:00:00Z', last_seen: '2026-12-06T09:41:00Z', guessed_device_type_code: null, ...patch };
}

describe('J45 장비 한 줄 진단 (diagnosis.ts)', () => {
  const fw = DEVICES[0]!;

  it('받는 중이면 정상 + EPS, 로그 유형 파싱 실패가 1% 이상이면 경고(유형 전체라고 적는다)', () => {
    expect(diagnoseDevice(fw, status({ state: 'receiving', eps: 1840.5 }), BASE)).toMatchObject({ tone: 'good', text: '정상 · 1,841 EPS' });
    const modules: ModuleCounter[] = [{ module_id: 101, log_type_id: 'xtg-syslog-csv-v1', events_total: 1000, parse_failed_total: 40 }];
    const warn = diagnoseDevice(fw, status({ state: 'receiving' }), { ...BASE, modules });
    expect(warn).toMatchObject({ tone: 'warning', text: '파싱 실패 40건' });
    expect(warn?.detail).toMatch(/로그 유형 xtg-syslog-csv-v1 전체/);
    // 드문 실패는 정상으로 두고 수만 붙인다(누적이라 0으로 돌아가지 않는다).
    const rare = diagnoseDevice(fw, status({ state: 'receiving' }), { ...BASE, modules: [{ ...modules[0]!, events_total: 100_000 }] });
    expect(rare).toMatchObject({ tone: 'good', text: '정상 · 파싱 실패 40건' });
  });

  it('이 장비의 처음 보는 로그 종류가 있으면 형식 불일치 + 로그 유형 등록 링크. 무시한 후보·다른 장비 후보는 세지 않는다', () => {
    const inputs = { ...BASE, candidates: [candidate({}), candidate({ id: 'c-2', status: 'ignored', event_count: 999 }), candidate({ id: 'c-3', device_id: 4 })] };
    const result = diagnoseDevice(fw, status({ state: 'receiving' }), inputs);
    expect(result).toMatchObject({ tone: 'warning', text: '형식 불일치 — 처음 보는 로그 120건', action: { kind: 'href', label: '로그 유형 등록', href: '#/system/ingestion/log-types' } });
  });

  it('안 들어올 때: 열린 리스너가 없으면 오류 이유, 하나만 고장이면 경고, 리스너를 못 읽었으면 건너뛴다', () => {
    const never = status({ state: 'never' });
    expect(diagnoseDevice(fw, never, { ...BASE, listeners: [BROKEN] })).toMatchObject({ tone: 'critical', text: '리스너 오류 — syslog-tls tls/6514', detail: 'bind: address already in use', action: { kind: 'href', label: '리스너' } });
    expect(diagnoseDevice(fw, never, { ...BASE, listeners: [] })).toMatchObject({ tone: 'critical', text: '열린 리스너 없음' });
    expect(diagnoseDevice(fw, never, { ...BASE, listeners: [LISTENING, BROKEN] })).toMatchObject({ tone: 'warning', text: '리스너 오류 — syslog-tls tls/6514' });
    expect(diagnoseDevice(fw, never, { ...BASE, listeners: null })?.text).toMatch(/아직 로그 없음/);
  });

  it('미등록 출발지가 이 장비 같으면(호스트 이름·유형) IP 불일치 + 출발지 IP 고치기. 짐작이라고 적는다', () => {
    const branch = DEVICES[1]!;
    const sources = [source({ source_ip: '10.20.0.9', hostname: 'BRANCH-FW-07' }), source({ source_ip: '10.20.0.10', guessed_device_type_code: 5 })];
    expect(likelySources(branch, sources).map((entry) => entry.source_ip)).toEqual(['10.20.0.9']);
    const result = diagnoseDevice(branch, status({ device_id: 4, state: 'never' }), { ...BASE, sources });
    expect(result).toMatchObject({ tone: 'warning', text: '미등록 출발지 10.20.0.9로 들어옴 — IP 불일치?', action: { kind: 'edit', label: '출발지 IP 고치기' } });
    expect(result?.detail).toMatch(/짐작\(호스트 이름이 같다\)/);
    // 장비가 이미 가진 IP는 짐작에서 뺀다.
    expect(likelySources(fw, [source({ source_ip: '10.10.0.1', hostname: 'hq-fw-01' })])).toEqual([]);
  });

  it('설정 반영: 실패는 가장 먼저, 반영 중·모름·끊김·없음은 이유와 할 일이 다르다', () => {
    expect(applyState(fw, config(3, 'failed'))).toBe('failed');
    expect(applyState(fw, config(3, 'applying'))).toBe('applying');
    expect(applyState(fw, config(4))).toBe('applied');
    expect(applyState(fw, null)).toBe('unknown');
    expect(diagnoseDevice(fw, status({ state: 'receiving' }), { ...BASE, config: config(3, 'failed') })).toMatchObject({ tone: 'critical', text: '설정 반영 실패 — 리비전 4', action: { label: '수신 상태' } });
    expect(diagnoseDevice(fw, status({ state: 'never' }), { ...BASE, config: config(3, 'applying') })).toMatchObject({ tone: 'neutral', text: '설정 반영 중' });
    expect(diagnoseDevice(fw, status({ state: 'unknown' }), BASE)?.text).toMatch(/^모름/);
    expect(diagnoseDevice(fw, status({ state: 'stale' }), BASE)).toMatchObject({ tone: 'warning', action: { kind: 'connect' } });
    expect(diagnoseDevice(fw, status({ state: 'never' }), BASE)).toMatchObject({ tone: 'neutral', action: { kind: 'connect', label: '보낼 곳' } });
    expect(diagnoseDevice(DEVICES[2]!, undefined, BASE)).toBeNull();
  });
});

describe('J45 장비 로그 링크·첫 로그 질의', () => {
  it('장비 로그 링크는 그 장비(device_id) 칩 + 받은 시각 최근 15분이다 — 장비 유형 범위가 아니다', () => {
    const now = Date.parse('2026-12-06T10:00:00Z');
    const href = deviceLogsHref(4, 900, now);
    expect(href.startsWith('#/search?')).toBe(true);
    const state = parseState(href.slice(href.indexOf('?') + 1));
    expect(state?.chips.map((chip) => [chip.field, chip.value, chip.enabled, chip.exclude])).toEqual([['device_id', 4, true, false]]);
    expect(state?.scope.deviceTypes).toEqual([]);
    expect(state?.timeRange).toMatchObject({ from: '2026-12-06T09:45:00.000Z', to: '2026-12-06T10:00:00.000Z', field: 'recv_time' });
  });

  it('첫 로그 질의: device_id 같음, recv_time 최근 15분 새것부터 5줄', () => {
    const body = firstLogsRequest(7, Date.parse('2026-12-06T10:00:00Z')) as { ir: Record<string, unknown> };
    expect(body.ir).toMatchObject({
      time_range: { from: '2026-12-06T09:45:00.000Z', field: 'recv_time' },
      filter: { op: 'eq', field: 'device_id', value: { type: 'int64', value: 7 } },
      sort: [{ field: 'recv_time', order: 'desc' }],
      limit: 5,
    });
  });

  it('보낼 곳: 모든 인터페이스면 브라우저가 붙은 주소, 아니면 바인드 주소', () => {
    expect(listenerTarget(LISTENING, 'appliance.local')).toBe('UDP appliance.local:514');
    expect(listenerTarget({ ...LISTENING, bind: '10.0.0.5' }, 'appliance.local')).toBe('UDP 10.0.0.5:514');
  });
});

interface Fake {
  devices: Device[];
  /** 장비 번호 → 검색이 돌려줄 원본 줄들. */
  logs: Map<number, string[]>;
  sources: UnregisteredSource[];
}

function installFake(): Fake {
  const fake: Fake = {
    devices: DEVICES.map((entry) => ({ ...entry })),
    logs: new Map([[1, ['<134>Dec  6 09:41:59 hq-fw-01 allow tcp 10.1.1.1:5555 -> 8.8.8.8:53']]]),
    sources: [source({ source_ip: '10.20.0.9', hostname: 'branch-fw-07' })],
  };
  const json = (code: number, body: unknown) =>
    new Response(JSON.stringify(body), { status: code, headers: { 'Content-Type': code >= 400 ? 'application/problem+json' : 'application/json', 'X-Request-Id': 'test-1' } });
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
      const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
      const method = init?.method ?? 'GET';
      const body = init?.body === undefined || init.body === null ? undefined : JSON.parse(String(init.body));
      const path = url.pathname;
      if (method === 'GET' && path === '/api/v1/devices') return json(200, { devices: fake.devices, page: { next_cursor: null, has_more: false }, revision: 5 });
      if (method === 'POST' && path === '/api/v1/devices') {
        const spec = body as DeviceSpec;
        const created = device({ id: 100 + fake.devices.length, name: spec.name, match: spec.match ?? {}, revision: 5 });
        fake.devices.push(created);
        return json(201, created);
      }
      if (method === 'GET' && path === '/api/v1/devices/unregistered') return json(200, { ...UNREGISTERED, sources: fake.sources, counters: { ...UNREGISTERED.counters, total: fake.sources.length } });
      if (method === 'GET' && path === '/api/v1/devices/status') return json(200, DEVICE_STATUS);
      if (method === 'GET' && path === '/api/v1/device-types') return json(200, { device_types: DEVICE_TYPES });
      if (method === 'GET' && path === '/api/v1/ops/listeners') return json(200, LISTENERS);
      if (method === 'GET' && path === '/api/v1/ops/pipeline') return json(200, { ...SNAPSHOT, config: config(5) });
      if (method === 'GET' && path === '/api/v1/ingest/candidates') {
        return json(200, { candidates: [], page: { next_cursor: null, has_more: false }, counters: { since: '2026-12-06T00:00:00Z', candidate_limit: 1000, candidates_evicted: 0 } });
      }
      if (method === 'POST' && path === '/api/v1/logs/search') {
        const id = (body as { ir: { filter: { value: { value: number } } } }).ir.filter.value.value;
        const rows = (fake.logs.get(id) ?? []).map((raw) => ({ fields: { recv_time: '2026-12-06T09:41:59Z', device_id: id }, raw }));
        return json(200, { rows, meta: { engine: 'clickhouse', took_ms: 1, returned_rows: rows.length, truncated: false }, page: { next_cursor: null, has_more: false } });
      }
      if (method === 'GET' && path === '/api/v1/ingest/log-types') return json(404, { type: 'urn:problem:common.not-found', title: '없다', status: 404 });
      throw new Error(`테스트가 모르는 요청이다: ${method} ${path}`);
    }),
  );
  return fake;
}

async function rowOf(text: string): Promise<HTMLElement> {
  // 글자로 찾고 표 이름으로 거른다(같은 이름이 옆 패널 제목에도 나온다). 역할 질의보다 가볍다 — 이 화면은 첫 렌더가 무겁다.
  return waitFor(
    () => {
      const cell = screen.queryAllByText(text).find((element) => element.closest('table')?.getAttribute('aria-label') === '등록 장비');
      if (cell === undefined) throw new Error(`등록 장비 표에 ${text}가 없다`);
      return cell.closest('tr') as HTMLElement;
    },
    { timeout: 5_000 },
  );
}

beforeEach(() => {
  globalThis.location.hash = '#/system/devices';
});

afterEach(() => {
  // 화면을 먼저 내린다 — 5초 폴링이 fetch 대역을 푼 뒤 실제 네트워크로 나가면 연결 끊김 상태가 다음 테스트로 샌다.
  cleanup();
  vi.unstubAllGlobals();
});

// 화면 테스트는 첫 렌더(표 + 요청 7개)가 느릴 때가 있고, 첫 로그 도착은 실제 주기(5초)를 기다린다.
describe('J45 System › Devices — 등록부터 첫 로그까지 한 화면', { timeout: 20_000 }, () => {
  it('장비 행에 한 줄 진단과 할 일, "로그"는 그 장비(device_id) 검색이다', async () => {
    installFake();
    render(<DevicesPage />);
    const hq = await rowOf('hq-fw-01');
    await waitFor(() => expect(within(hq).getByText('정상 · 1,841 EPS')).toBeTruthy());
    const logs = within(hq).getByRole('link', { name: '로그' }) as HTMLAnchorElement;
    const state = parseState(logs.getAttribute('href')!.split('?')[1]!);
    expect(state?.chips[0]).toMatchObject({ field: 'device_id', value: 1 });

    // branch-fw-07: 받은 적 없음 + 같은 호스트 이름의 미등록 출발지 → IP 불일치 → 출발지 IP 고치기 = 이 화면의 수정 패널.
    const branch = await rowOf('branch-fw-07');
    await waitFor(() => expect(within(branch).getByText('미등록 출발지 10.20.0.9로 들어옴 — IP 불일치?')).toBeTruthy());
    await act(async () => {
      within(branch).getByRole('button', { name: '출발지 IP 고치기' }).click();
    });
    expect(await screen.findByRole('complementary', { name: '장비 수정' })).toBeTruthy();
  });

  it('등록하면 같은 패널이 "로그 확인"으로 바뀌고: 설정 반영 → 보낼 곳 → 첫 로그 대기 → 도착하면 줄이 보인다', async () => {
    const fake = installFake();
    render(<DevicesPage />);
    await rowOf('hq-fw-01');
    await rowOf('hq-fw-01');
    const add = screen.getByRole('button', { name: '장비 등록' });
    await act(async () => {
      add.click();
    });
    const form = await screen.findByRole('complementary', { name: '장비 등록' });
    fireEvent.change(within(form).getByLabelText('이름'), { target: { value: 'edge-fw-02' } });
    fireEvent.change(within(form).getByLabelText('출발지 IP'), { target: { value: '10.30.0.1' } });
    await act(async () => {
      within(form).getByRole('button', { name: '등록' }).click();
    });

    const panel = await screen.findByRole('complementary', { name: '장비 상세: edge-fw-02' });
    const check = within(panel).getByRole('region', { name: '로그 확인' });
    await waitFor(() => expect(within(check).getByText('적용됨 · 리비전 5')).toBeTruthy());
    expect(within(check).getByText(/^UDP .*:514$/)).toBeTruthy();
    expect(within(check).getByText('출발지 10.30.0.1에서 보내야 이 장비로 식별된다')).toBeTruthy();
    await waitFor(() => expect(within(check).getByText(/기다리는 중/)).toBeTruthy());

    // 장비가 보내기 시작한다 → 5초 뒤 다시 읽으면 도착.
    const created = fake.devices[fake.devices.length - 1]!;
    fake.logs.set(created.id, ['<134>Dec  6 09:42:10 edge-fw-02 deny udp 10.30.0.1:1234 -> 1.1.1.1:53']);
    // 가짜 타이머는 RTL의 act 환경과 맞지 않는다 — 실제 주기(5초) 한 번을 기다린다.
    await waitFor(() => expect(within(check).getByText('도착 · 최근 1줄')).toBeTruthy(), { timeout: 8_000 });
    expect(within(check).getByText(/edge-fw-02 deny udp/)).toBeTruthy();
    const search = within(check).getByRole('link', { name: '이 장비 로그 검색' });
    expect(parseState(search.getAttribute('href')!.split('?')[1]!)?.chips[0]).toMatchObject({ field: 'device_id', value: created.id });
  });

  it('이미 받는 장비는 보낼 곳을 접고(주소 보기), 최근 줄을 바로 보인다', async () => {
    installFake();
    render(<DevicesPage />);
    // act 안에서 기다리면 React가 갱신을 미뤄 응답이 그려지지 않는다 — 행을 먼저 찾고 누른다.
    const hq = await rowOf('hq-fw-01');
    await waitFor(() => expect(within(hq).queryByText('정상 · 1,841 EPS')).not.toBeNull());
    await act(async () => {
      hq.click();
    });
    const panel = await screen.findByRole('complementary', { name: '장비 상세: hq-fw-01' });
    const check = within(panel).getByRole('region', { name: '로그 확인' });
    expect(within(check).getByRole('button', { name: '주소 보기' })).toBeTruthy();
    await waitFor(() => expect(within(check).getByText(/hq-fw-01 allow tcp/)).toBeTruthy());
  });
});
