/**
 * J10 메뉴 구조 개편: 옛 경로 리다이렉트(앱), Log generator 바로가기 조건, Dashboard·Report 빈 상태,
 * Monitor › Devices(장비 단위 수신, J11). System › Devices 화면은 devices.test.tsx가 본다.
 * 네트워크에 붙지 않는다(AGENTS.md §6).
 */
import { render, screen, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { FakeEventSource } from './setup.ts';
import { BLOCKED_SNAPSHOT, DEVICE_STATUS, DEVICE_TYPES, LISTENERS, SNAPSHOT, UNREGISTERED } from './fixtures.ts';
import { App } from '../App.tsx';
import { MonitorDevicesPage } from '../pages/MonitorDevicesPage.tsx';
import { DEV_LOGGEN_URL, resolveLoggenUrl } from '../tools.ts';
import { lastReceived, receptionRows, summarize } from '../monitor/device-reception.ts';
import { lossTotals, readStageParam, withStageParam, worstStage } from '../monitor/pipeline-view.ts';
import { collectSignals, signalsFor } from '../monitor/signals.ts';
import { diskDaysLeft } from '../monitor/system-view.ts';
import { TEST_LOGS_MAX_COUNT, TEST_LOGS_MAX_EPS, testLogsBlocked, testLogsProblem } from '../ingestion/test-logs.ts';

/** 경로별 JSON 응답. 등록하지 않은 경로는 던진다 — 화면이 모르는 API를 부르면 드러난다. */
function mockFetch(routes: Readonly<Record<string, unknown>>): void {
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
      const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
      const key = `${init?.method ?? 'GET'} ${url.pathname}`;
      if (!(key in routes)) throw new Error(`테스트가 모르는 요청이다: ${key}`);
      return new Response(JSON.stringify(routes[key]), {
        status: 200,
        headers: { 'Content-Type': 'application/json', 'X-Request-Id': 'test-1' },
      });
    }),
  );
}

beforeEach(() => {
  FakeEventSource.reset();
});

describe('옛 경로 리다이렉트 (앱)', () => {
  it('옛 #/ingest 는 Listeners로 바뀌고 제목도 새 화면이다', async () => {
    mockFetch({ 'GET /api/v1/ops/pipeline': SNAPSHOT, 'GET /api/v1/ops/listeners': LISTENERS });
    globalThis.location.hash = '#/ingest';
    render(<App />);
    await waitFor(() => expect(globalThis.location.hash).toBe('#/system/ingestion/listeners'));
    expect(screen.getByRole('heading', { level: 1 }).textContent).toBe('Listeners');
  });

  it('해시가 없으면 기본 화면(Dashboard)이고 빈 상태에서 볼 수 있는 화면으로 이어진다', async () => {
    mockFetch({ 'GET /api/v1/ops/pipeline': SNAPSHOT });
    globalThis.location.hash = '';
    render(<App />);
    await waitFor(() => expect(globalThis.location.hash).toBe('#/dashboard'));
    expect(screen.getByText('보안 장비 대시보드는 준비 중이다')).toBeTruthy();
    expect(screen.getByRole('link', { name: '장비 수신 상태' }).getAttribute('href')).toBe('#/monitor/devices');
  });

  it('Report는 빈 상태와 한 줄 설명을 보인다', async () => {
    mockFetch({ 'GET /api/v1/ops/pipeline': SNAPSHOT });
    globalThis.location.hash = '#/report';
    render(<App />);
    expect(await screen.findByText('보고서는 준비 중이다')).toBeTruthy();
    expect(screen.getByText(/정기·요청 보고서/)).toBeTruthy();
  });
});

describe('Log generator 바로가기 조건 (tools.ts)', () => {
  it('제품 빌드에 설정이 없으면 숨기고, 개발 빌드는 loggen serve 기본 주소를 쓴다', () => {
    expect(resolveLoggenUrl({ DEV: false })).toBeNull();
    expect(resolveLoggenUrl({ DEV: true })).toBe(DEV_LOGGEN_URL);
  });

  it('설정 주소가 있으면 제품 빌드에서도 보이고, http(s)가 아니거나 주소가 아니면 버린다', () => {
    expect(resolveLoggenUrl({ DEV: false, VITE_LOGGEN_URL: 'https://loggen.lab:8090' })).toBe('https://loggen.lab:8090/');
    expect(resolveLoggenUrl({ DEV: true, VITE_LOGGEN_URL: 'javascript:alert(1)' })).toBeNull();
    expect(resolveLoggenUrl({ DEV: false, VITE_LOGGEN_URL: 'not a url' })).toBeNull();
    expect(resolveLoggenUrl({ DEV: true, VITE_LOGGEN_URL: '   ' })).toBe(DEV_LOGGEN_URL);
  });
});

describe('테스트 로그 상한 (ingestion/test-logs.ts)', () => {
  it('건수 1~1,000, 속도 1~100 EPS 정수만 받는다', () => {
    expect(TEST_LOGS_MAX_COUNT).toBe(1000);
    expect(TEST_LOGS_MAX_EPS).toBe(100);
    expect(testLogsProblem({ count: 1000, eps: 100 })).toBeNull();
    expect(testLogsProblem({ count: 1001, eps: 10 })).toMatch(/건수/);
    expect(testLogsProblem({ count: 0, eps: 10 })).toMatch(/건수/);
    expect(testLogsProblem({ count: 10, eps: 101 })).toMatch(/속도/);
    expect(testLogsProblem({ count: 10, eps: 1.5 })).toMatch(/속도/);
  });

  it('udp·tcp이고 받는 중인 리스너에만 보낸다(ops-metrics.yaml sendListenerTestLogs)', () => {
    expect(testLogsBlocked({ protocol: 'udp', status: 'listening' })).toBeNull();
    expect(testLogsBlocked({ protocol: 'http', status: 'listening' })).toMatch(/http/);
    expect(testLogsBlocked({ protocol: 'tls', status: 'listening' })).toMatch(/tls/);
    expect(testLogsBlocked({ protocol: 'tcp', status: 'pending' })).toMatch(/받고 있는/);
    expect(testLogsBlocked({ protocol: 'tcp', status: 'listening', enabled: false })).toMatch(/받고 있는/);
  });
});

describe('Monitor › Devices — 장비 단위 수신 (J11, IC-R10)', () => {
  it('끊긴 장비가 위로, 그다음 모름·받은 적 없음·수신 중. 요약은 아는 EPS만 더한다', () => {
    const rows = receptionRows(DEVICE_STATUS.devices);
    expect(rows.map((row) => row.name)).toEqual(['dc-ddos-01', 'branch-fw-07', 'hq-fw-01']);
    expect(summarize(rows)).toEqual({ receiving: 1, stale: 1, never: 1, unknown: 0, eps: 1840.5 });
    expect(summarize([]).eps).toBeNull();
  });

  it('마지막 수신: server 메모리 시각 → 일 요약 날짜 → 없음', () => {
    const [stale, never, receiving] = receptionRows(DEVICE_STATUS.devices);
    expect(lastReceived(receiving!, (iso) => `T${iso}`)).toBe('T2026-12-06T09:41:59Z');
    expect(lastReceived(stale!, (iso) => iso)).toBe('2026-12-05 (일 요약)');
    expect(lastReceived(never!, (iso) => iso)).toBeNull();
  });

  it('화면은 server의 장비별 상태를 그리고, 미등록 장비에서 장비 등록으로 가는 링크를 보인다', async () => {
    mockFetch({
      'GET /api/v1/devices/status': DEVICE_STATUS,
      'GET /api/v1/devices/unregistered': UNREGISTERED,
      'GET /api/v1/device-types': { device_types: DEVICE_TYPES },
    });
    render(<MonitorDevicesPage />);
    await waitFor(() => expect(screen.getByText('hq-fw-01')).toBeTruthy());
    expect(screen.getAllByText('끊김').length).toBeGreaterThan(0);
    expect(screen.getAllByText('받은 적 없음').length).toBeGreaterThan(1); // 표의 상태 + 요약 타일(FX8 — 끊김과 따로 센다)
    expect(screen.getByText('2026-12-05 (일 요약)')).toBeTruthy();
    expect(screen.getAllByText('방화벽 (NGFW)', { selector: 'td' })).toHaveLength(2);
    expect(screen.getByRole('link', { name: '미등록 출발지 보기' }).getAttribute('href')).toBe('#/system/devices?unregistered=1');
    expect(screen.getAllByRole('link', { name: '로그' })[0]?.getAttribute('href')).toMatch(/^#\/search\?/);
  });

  it('등록한 장비가 없으면 장비 등록으로 이끈다', async () => {
    mockFetch({
      'GET /api/v1/devices/status': { ...DEVICE_STATUS, devices: [] },
      'GET /api/v1/devices/unregistered': UNREGISTERED,
      'GET /api/v1/device-types': { device_types: DEVICE_TYPES },
    });
    render(<MonitorDevicesPage />);
    expect(await screen.findByText('등록한 장비가 없다')).toBeTruthy();
  });
});

describe('J10 수정 — 파이프라인은 Status 한 화면, 어플라이언스는 Monitor › System', () => {
  it('#/system/health 는 Monitor › System으로 돌린다', async () => {
    mockFetch({ 'GET /api/v1/ops/pipeline': SNAPSHOT });
    globalThis.location.hash = '#/system/health';
    render(<App />);
    await waitFor(() => expect(globalThis.location.hash).toBe('#/monitor/system'));
    expect(screen.getByRole('heading', { level: 1 }).textContent).toBe('System');
    expect([...document.querySelectorAll('.shell__crumb')].map((crumb) => crumb.textContent)).toEqual(['Monitor']);
  });

  it('?stage= 는 아는 단계만 읽고, 다른 질의 값을 지키며 바꾼다', () => {
    expect(readStageParam('#/system/ingestion/status?stage=parse')).toBe('parse');
    expect(readStageParam('#/system/ingestion/status?stage=<x>')).toBeNull();
    expect(withStageParam('#/system/ingestion/status?a=1', 'store_insert')).toBe('#/system/ingestion/status?a=1&stage=store_insert');
  });

  it('가장 나쁜 단계: 역압 > 저장 적체 > 큐, 정상이면 null', () => {
    expect(worstStage(SNAPSHOT)).toBeNull();
    expect(worstStage(BLOCKED_SNAPSHOT)).toBe('store_insert');
    expect(worstStage(null)).toBeNull();
  });

  it('유실 합계는 아는 값만 더하고, 모두 모르면 null(0과 다르다)', () => {
    expect(lossTotals(SNAPSHOT).udpDropped).toBe(11);
    expect(lossTotals({ ...SNAPSHOT, ingest: { ...SNAPSHOT.ingest, listeners: [] } }).udpDropped).toBeNull();
  });

  it('디스크 여유(예상)는 (전체−사용)÷일 사용량, 하나라도 모르면 null', () => {
    const io = { disk_total_bytes: 1000, disk_used_bytes: 400, daily_bytes_estimate: 100 };
    expect(diskDaysLeft({ ...SNAPSHOT, io })).toBe(6);
    expect(diskDaysLeft({ ...SNAPSHOT, io: { ...io, daily_bytes_estimate: 0 } })).toBeNull();
    expect(diskDaysLeft({ ...SNAPSHOT, io: { disk_total_bytes: 1000 } })).toBeNull();
  });

  it('신호는 화면별로 나뉘고, 스트림 끊김은 두 화면 모두에 남는다', () => {
    const blocked = collectSignals(BLOCKED_SNAPSHOT, 'live');
    expect(signalsFor(blocked, 'pipeline').some((signal) => signal.key.startsWith('bp:'))).toBe(true);
    expect(signalsFor(blocked, 'system').some((signal) => signal.key.startsWith('bp:'))).toBe(false);
    const down = collectSignals(null, 'stalled');
    expect(signalsFor(down, 'pipeline').map((signal) => signal.key)).toEqual(['stream']);
    expect(signalsFor(down, 'system').map((signal) => signal.key)).toEqual(['stream']);
  });
});
