/**
 * J10 메뉴 구조 개편: 옛 경로 리다이렉트(앱), Log generator 바로가기 조건, Dashboard·Report 빈 상태,
 * Monitor › Devices(장비 유형 단위 수신), System › Devices(장비 등록 목 화면)와 그 모델.
 * 네트워크에 붙지 않는다(AGENTS.md §6).
 */
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { PipelineSnapshot } from '@web/api-client';
import { FakeEventSource } from './setup.ts';
import { LISTENERS, SNAPSHOT } from './fixtures.ts';
import { App } from '../App.tsx';
import { DevicesPage } from '../pages/DevicesPage.tsx';
import { MonitorDevicesPage } from '../pages/MonitorDevicesPage.tsx';
import { DEV_LOGGEN_URL, resolveLoggenUrl } from '../tools.ts';
import { receptionRows, receptionState, updateLastSeen } from '../monitor/device-reception.ts';
import {
  MOCK_DEVICES,
  MOCK_UNREGISTERED,
  deviceFromDraft,
  draftFromUnregistered,
  draftProblems,
  emptyDraft,
  remainingUnregistered,
  wantsUnregistered,
} from '../devices/model.ts';
import { TEST_LOGS_MAX_COUNT, TEST_LOGS_MAX_EPS, sendTestLogs, testLogsProblem } from '../ingestion/test-logs.ts';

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

  it('상한을 넘는 값은 요청을 보내지 않고 거절한다', async () => {
    const fetchSpy = vi.fn();
    vi.stubGlobal('fetch', fetchSpy);
    await expect(sendTestLogs('l-1', { count: 5000, eps: 10 })).rejects.toThrow(/건수/);
    expect(fetchSpy).not.toHaveBeenCalled();
  });
});

describe('Monitor › Devices — 장비 유형 단위 수신', () => {
  const at = (iso: string, eps: number, total: number): PipelineSnapshot => ({
    ...SNAPSHOT,
    collected_at: iso,
    ingest: { ...SNAPSHOT.ingest, by_device_type: [{ device_type: 1, label: 'NGFW', eps, events_total: total }] },
  });

  it('EPS > 0을 본 마지막 시각을 기억하고, 0이 되면 끊김으로 위에 올린다', () => {
    const first = updateLastSeen(new Map(), at('2026-12-06T09:00:00Z', 50, 100));
    expect(first.get(1)).toBe('2026-12-06T09:00:00Z');
    const second = updateLastSeen(first, at('2026-12-06T09:00:05Z', 0, 100));
    // 끊긴 뒤에도 마지막으로 받은 시각을 지킨다.
    expect(second.get(1)).toBe('2026-12-06T09:00:00Z');
    expect(receptionState(0, 100)).toBe('stopped');
    expect(receptionState(null, 100)).toBe('unknown');
    expect(receptionState(3, 100)).toBe('receiving');

    const mixed: PipelineSnapshot = {
      ...SNAPSHOT,
      ingest: {
        ...SNAPSHOT.ingest,
        by_device_type: [
          { device_type: 5, label: 'IPS', eps: 10, events_total: 10 },
          { device_type: 4, label: 'DDOS', eps: 0, events_total: 40 },
          { device_type: 1, label: 'NGFW', eps: 90, events_total: 900 },
        ],
      },
    };
    expect(receptionRows(mixed, new Map()).map((row) => row.label)).toEqual(['DDOS', 'NGFW', 'IPS']);
  });

  it('화면은 유형별 EPS와 상태, 미등록 장비에서 장비 등록으로 가는 링크를 보인다', async () => {
    mockFetch({ 'GET /api/v1/ops/pipeline': SNAPSHOT });
    render(<MonitorDevicesPage />);
    await act(async () => {
      FakeEventSource.latest()?.emit('snapshot', SNAPSHOT);
    });
    await waitFor(() => expect(screen.getByText('NGFW')).toBeTruthy());
    expect(screen.getByText('수신 중')).toBeTruthy();
    expect(screen.getByRole('link', { name: '미등록 출발지 보기' }).getAttribute('href')).toBe('#/system/devices?unregistered=1');
    expect(screen.getByRole('link', { name: '로그' }).getAttribute('href')).toMatch(/^#\/search\?/);
  });

  it('보안 장비 로그가 없으면 무엇이 들어올지 한 줄로 알린다', async () => {
    const none: PipelineSnapshot = { ...SNAPSHOT, ingest: { ...SNAPSHOT.ingest, by_device_type: [] } };
    mockFetch({ 'GET /api/v1/ops/pipeline': none });
    render(<MonitorDevicesPage />);
    await act(async () => {
      FakeEventSource.latest()?.emit('snapshot', none);
    });
    expect(await screen.findByText('들어오는 보안 장비 로그가 없다')).toBeTruthy();
  });
});

describe('System › Devices 모델 (목)', () => {
  it('출발지 IP나 헤더 장비 ID 중 하나는 있어야 하고, 다른 장비와 겹치면 막는다', () => {
    const blank = { ...emptyDraft('IPS'), name: 'new-ips' };
    expect(draftProblems(blank, MOCK_DEVICES).join(' ')).toMatch(/하나는 있어야/);
    expect(draftProblems({ ...blank, sourceIpsText: '10.10.0.1' }, MOCK_DEVICES).join(' ')).toMatch(/이미 hq-fw-01의 출발지/);
    expect(draftProblems({ ...blank, headerDeviceId: '0215b3' }, MOCK_DEVICES).join(' ')).toMatch(/이미 hq-fw-01의 것/);
    expect(draftProblems({ ...blank, sourceIpsText: '999.1.1.1' }, MOCK_DEVICES).join(' ')).toMatch(/IP 주소가 아니다/);
    expect(draftProblems({ ...blank, headerDeviceId: '<script>' }, MOCK_DEVICES).join(' ')).toMatch(/영숫자/);
    expect(draftProblems({ ...blank, name: 'hq-fw-01', sourceIpsText: '10.9.9.9' }, MOCK_DEVICES).join(' ')).toMatch(/같은 이름/);
    expect(draftProblems({ ...blank, sourceIpsText: '10.9.9.9, fe80::1' }, MOCK_DEVICES)).toEqual([]);
  });

  it('장비 유형이 로그 유형 기본값을 주고, 미등록 출발지에서 값을 채운다', () => {
    expect(emptyDraft('DDOS').logTypeId).toBe('ddos-default');
    const source = MOCK_UNREGISTERED[0];
    expect(source).toBeDefined();
    if (source === undefined) return;
    const draft = draftFromUnregistered(source);
    expect(draft).toMatchObject({ sourceIpsText: source.sourceIp, listenerId: source.listenerId, deviceType: 'NGFW' });
    const device = deviceFromDraft({ ...draft, name: 'hq-fw-02' }, 1);
    expect(remainingUnregistered(MOCK_UNREGISTERED, device).map((entry) => entry.sourceIp)).not.toContain(source.sourceIp);
  });

  it('?unregistered=1 만 미등록 우선으로 읽는다', () => {
    expect(wantsUnregistered('#/system/devices?unregistered=1')).toBe(true);
    expect(wantsUnregistered('#/system/devices?unregistered=yes')).toBe(false);
    expect(wantsUnregistered('#/system/devices')).toBe(false);
  });
});

describe('System › Devices 화면 (목)', () => {
  it('미등록 출발지에서 "이 장비 등록"을 누르면 값이 채워진 플라이아웃이 열리고, 등록하면 표에 들어가고 미등록에서 빠진다', async () => {
    mockFetch({ 'GET /api/v1/ops/listeners': LISTENERS });
    globalThis.location.hash = '#/system/devices';
    render(<DevicesPage />);
    expect(screen.getByText('hq-fw-01')).toBeTruthy();
    const source = MOCK_UNREGISTERED[0];
    await act(async () => {
      screen.getByRole('button', { name: `${source?.sourceIp} 장비 등록` }).click();
    });
    const flyout = screen.getByRole('complementary', { name: '장비 등록' });
    expect((within(flyout).getByLabelText('출발지 IP') as HTMLTextAreaElement).value).toBe(source?.sourceIp);
    // 로그 전송 설정 적용은 자리만 있다(ADR-0004 logging.configure).
    expect((within(flyout).getByRole('button', { name: '로그 전송 설정 적용' }) as HTMLButtonElement).disabled).toBe(true);

    // 이름 없이 등록하면 막고 이유를 말한다.
    await act(async () => {
      within(flyout).getByRole('button', { name: '등록' }).click();
    });
    expect(within(flyout).getByRole('alert').textContent).toMatch(/이름은/);

    fireEvent.change(within(flyout).getByLabelText('이름'), { target: { value: 'hq-fw-02' } });
    // 장비 유형을 바꾸면 로그 유형 기본값도 따라간다(직접 고르기 전까지).
    fireEvent.change(within(flyout).getByLabelText('장비 유형'), { target: { value: 'IPS' } });
    expect((within(flyout).getByLabelText('로그 유형') as HTMLSelectElement).value).toBe('ips-default');
    await act(async () => {
      within(flyout).getByRole('button', { name: '등록' }).click();
    });
    expect(screen.queryByRole('complementary', { name: '장비 등록' })).toBeNull();
    expect(screen.getByText('hq-fw-02')).toBeTruthy();
    expect(screen.queryByRole('button', { name: `${source?.sourceIp} 장비 등록` })).toBeNull();
  });
});
