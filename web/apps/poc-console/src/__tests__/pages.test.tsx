/**
 * 화면들의 동작을 고정한다. 네트워크에 붙지 않는다 (AGENTS.md §6).
 *
 * 확인하는 것은 J1 완료 기준의 항목들이다(J10에서 옛 모니터링은 파이프라인 전 구간 = System › 수신 상태,
 * 어플라이언스 상태 = Monitor › 시스템 상태으로 나뉘었다):
 * - Status가 1초 주기로 갱신되고, 끊기면 그 사실이 드러난다.
 * - 검색·통계의 엔진 선택과 비교 모드가 동작하고, 응답 시간·스캔 행 수가 보인다.
 * - 로그 값이 HTML로 해석되지 않는다.
 */
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { beforeEach, describe, expect, it, onTestFinished, vi } from 'vitest';
import type * as ToolsModule from '../tools.ts';

// 엔진 고르기·비교는 측정 플래그(VITE_ENGINE_TOOLS=1)에서만 보인다(J46, SS-D24). 비교 시험만 켠다.
const engineFlag = vi.hoisted(() => ({ on: false }));
vi.mock('../tools.ts', async (original) => ({ ...(await original<typeof ToolsModule>()), engineToolsEnabled: () => engineFlag.on }));
import type { PipelineSnapshot } from '@web/api-client';
import { FakeEventSource } from './setup.ts';
import { BLOCKED_SNAPSHOT, DEVICE_TYPES, LISTENERS, REVISION, SNAPSHOT, STATS_RESPONSE } from './fixtures.ts';
import { MonitorSystemPage } from '../pages/MonitorSystemPage.tsx';
import { StatsPage } from '../pages/StatsPage.tsx';
import { ListenersPage } from '../pages/ListenersPage.tsx';
import { IngestionStatusPage } from '../pages/IngestionStatusPage.tsx';
import { App } from '../App.tsx';
import { readContext, writeContext } from '../context/console-context.ts';
import { EMPTY_SCOPE } from '../search/query.ts';
import { hashQuery, parseState } from '../search/state.ts';

interface RouteHandler {
  readonly test: (url: string, method: string) => boolean;
  readonly reply: (body: unknown) => unknown;
}

/** 경로별 응답을 꽂는다. 등록하지 않은 경로는 테스트를 실패시킨다 — 조용히 넘기지 않는다. */
function mockFetch(handlers: readonly RouteHandler[]): void {
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
      const url = typeof input === 'string' ? input : input.toString();
      const method = init?.method ?? 'GET';
      const handler = handlers.find((entry) => entry.test(url, method));
      if (handler === undefined) {
        throw new Error(`테스트가 모르는 요청이다: ${method} ${url}`);
      }
      const body = init?.body === undefined ? undefined : JSON.parse(String(init.body));
      const payload = handler.reply(body);
      return new Response(JSON.stringify(payload), {
        status: 200,
        headers: { 'Content-Type': 'application/json', 'X-Request-Id': 'test-1' },
      });
    }),
  );
}

const route = (
  path: string,
  method: string,
  reply: (body: unknown) => unknown,
): RouteHandler => ({
  test: (url, m) => url.includes(path) && m === method,
  reply,
});

beforeEach(() => {
  FakeEventSource.reset();
});

describe('System › 수신 상태 — 파이프라인 전 구간 (옛 모니터링)', () => {
  it('스냅샷을 받아 그리고, SSE로 갱신한다', async () => {
    mockFetch([route('/api/v1/ops/pipeline', 'GET', () => SNAPSHOT)]);
    render(<IngestionStatusPage />);

    const source = FakeEventSource.latest();
    expect(source?.url).toContain('/api/v1/ops/pipeline/stream');

    await act(async () => {
      source?.emit('snapshot', SNAPSHOT);
    });
    await waitFor(() => expect(screen.getByText('실시간 연결됨')).toBeTruthy());
    // 수신 EPS 20,000이 단계도와 타일에 보인다.
    await waitFor(() => expect(screen.getAllByText(/20,000/).length).toBeGreaterThan(0));

    // 역압이 걸린 스냅샷이 오면 그 단계를 눈에 띄게 표시한다.
    await act(async () => {
      source?.emit('snapshot', BLOCKED_SNAPSHOT);
    });
    await waitFor(() => expect(screen.getByText('역압 — 막혔다')).toBeTruthy());
  });

  it('ingest가 둘이면(S4) instance를 고르게 하고 고른 쪽의 값만 그린다', async () => {
    // 실제 server가 ingest-go·ingest-java를 함께 모은 모양. 두 값을 합산하면 안 된다(S4 규칙 4).
    const two: PipelineSnapshot = {
      ...SNAPSHOT,
      processes: [
        { process: 'ingest', instance: 'go', status: 'ok', runtime: 'go' },
        { process: 'ingest', instance: 'java', status: 'ok', runtime: 'jvm' },
        ...SNAPSHOT.processes.filter((p) => p.process !== 'ingest'),
      ],
      stages: [
        { stage: 'recv', process: 'ingest', instance: 'go', eps: 11111 },
        { stage: 'recv', process: 'ingest', instance: 'java', eps: 22222 },
        ...(SNAPSHOT.stages ?? []).filter((s) => s.stage !== 'recv'),
      ],
    };
    mockFetch([route('/api/v1/ops/pipeline', 'GET', () => two)]);
    render(<IngestionStatusPage />);
    await act(async () => {
      FakeEventSource.latest()?.emit('snapshot', two);
    });
    await waitFor(() => expect(screen.getAllByText(/11,111/).length).toBeGreaterThan(0));
    expect(screen.queryAllByText(/22,222/)).toHaveLength(0);
    expect(screen.queryAllByText(/33,333/)).toHaveLength(0);

    fireEvent.change(screen.getByRole('combobox'), { target: { value: 'java' } });
    await waitFor(() => expect(screen.getAllByText(/22,222/).length).toBeGreaterThan(0));
    expect(screen.queryAllByText(/11,111/)).toHaveLength(0);
  });

  it('안 띄운 엔진은 Monitor › 시스템 상태에서 "구성에 없음"으로 알리고 끊김으로 세지 않는다', async () => {
    mockFetch([route('/api/v1/ops/pipeline', 'GET', () => SNAPSHOT)]);
    render(<MonitorSystemPage />);
    await act(async () => {
      FakeEventSource.latest()?.emit('snapshot', SNAPSHOT);
    });
    await waitFor(() => expect(screen.getAllByText('store-lucene: 구성에 없음').length).toBeGreaterThan(0));
    expect(screen.queryByText(/개 끊김/)).toBeNull();
  });

  it('스트림이 끊기면 데이터 없음을 보여준다 (마지막 값을 계속 그리지 않는다)', async () => {
    vi.useFakeTimers();
    try {
      mockFetch([route('/api/v1/ops/pipeline', 'GET', () => SNAPSHOT)]);
      render(<IngestionStatusPage />);
      const source = FakeEventSource.latest();
      act(() => {
        source?.emit('snapshot', SNAPSHOT);
      });
      expect(screen.getByText('실시간 연결됨')).toBeTruthy();

      // 3초 넘게 스냅샷이 없으면 stalled로 내려간다.
      act(() => {
        vi.advanceTimersByTime(3500);
      });
      expect(screen.getByText('실시간 값 멈춤')).toBeTruthy();
      expect(screen.getByText('지표가 들어오지 않는다')).toBeTruthy();
      // 단계도의 네 단계가 모두 데이터 없음이다.
      expect(screen.getAllByText('데이터 없음').length).toBeGreaterThanOrEqual(4);
    } finally {
      vi.useRealTimers();
    }
  });

  it('화면을 떠나면 SSE를 닫는다', async () => {
    mockFetch([route('/api/v1/ops/pipeline', 'GET', () => SNAPSHOT)]);
    const view = render(<IngestionStatusPage />);
    const source = FakeEventSource.latest();
    expect(source?.closed).toBe(false);
    view.unmount();
    expect(source?.closed).toBe(true);
  });
});

// 로그 검색 화면은 search.test.tsx에 있다(J2에서 화면이 바뀌었다).

describe('통계 화면', () => {
  const handlers = [
    route('/api/v1/stats/query', 'POST', () => STATS_RESPONSE),
    route('/api/v1/query/compare', 'POST', () => ({
      results_match: null,
      mismatch_reason: null,
      compare_mode: 'rows',
      engines: [
        {
          engine: 'clickhouse',
          status: 'ok',
          took_ms: 31,
          returned_rows: 3,
          from_rollup: true,
          problem: null,
        },
        {
          engine: 'lucene',
          status: 'unavailable',
          took_ms: null,
          returned_rows: null,
          from_rollup: null,
          problem: {
            type: 'urn:problem:data.query.engine-unavailable',
            title: '요청한 엔진을 쓸 수 없다',
            status: 503,
            detail: '엔진 "lucene"이 등록되지 않았다.',
          },
        },
      ],
    })),
  ];

  it('Top-N을 실행하면 롤업 사용 여부까지 보여준다', async () => {
    mockFetch(handlers);
    render(<StatsPage />);
    await act(async () => {
      screen.getByText('집계 실행').click();
    });
    await waitFor(() => expect(screen.getByText('롤업 1h')).toBeTruthy());
    expect(screen.getByText('31 ms')).toBeTruthy();
    expect(screen.getByText('900,000')).toBeTruthy();
    // 표·막대·타일에 차원 값이 있다(J43 빌더: 기본 = 출발지 IP 상위 10, 지난 기간 대비 켬).
    expect(screen.getAllByText('203.0.113.45').length).toBeGreaterThan(1);
    expect(screen.getByRole('columnheader', { name: /지난 기간/ })).toBeTruthy();
  });

  it('한쪽 엔진이 없으면 "비교 불가"로 알린다 (불일치와 다르다)', async () => {
    // 엔진 고르기·비교는 측정 플래그에서만 보인다(J46, SS-D24).
    engineFlag.on = true;
    onTestFinished(() => {
      engineFlag.on = false;
    });
    mockFetch(handlers);
    render(<StatsPage />);
    await act(async () => {
      screen.getByRole('button', { name: '양쪽 비교' }).click();
    });
    await act(async () => {
      screen.getByText('집계 실행').click();
    });
    await waitFor(() => expect(screen.getByText('비교 불가')).toBeTruthy());
    expect(screen.getByText('Lucene: 엔진이 등록되지 않았다')).toBeTruthy();
  });

  it('필요한 설정이 비면 요청을 보내지 않고 이유를 말한다', async () => {
    mockFetch(handlers);
    render(<StatsPage />);
    // 합계를 고르고 대상 필드를 비워 둔다.
    fireEvent.change(screen.getByLabelText('지표'), { target: { value: 'sum' } });
    await act(async () => {
      screen.getByText('집계 실행').click();
    });
    expect(screen.getByText('합계에는 대상 필드가 필요하다.')).toBeTruthy();
  });
});

describe('J10 — System › 리스너 (부하 패널 없음, 테스트 로그)', () => {
  it('리스너 목록을 보여주고 loadgen API를 부르지 않는다', async () => {
    // loadgen 경로를 등록하지 않았다. 화면이 부르면 mockFetch가 던져 테스트가 깨진다.
    mockFetch([
      route('/api/v1/ops/pipeline', 'GET', () => SNAPSHOT),
      route('/api/v1/ops/listeners', 'GET', () => LISTENERS),
    ]);
    render(<ListenersPage />);
    await waitFor(() => expect(screen.getByText('syslog-udp')).toBeTruthy());
    expect(screen.queryByText(/부하 생성/)).toBeNull();
    // loadgen 패널이 없다 — 부하는 System › 로그 생성기에서 건다(J10).
    expect(screen.queryByText(/EPS 목표|부하 시작/)).toBeNull();
    const calls = vi.mocked(fetch).mock.calls.map(([input]) => String(input));
    expect(calls.some((url) => url.includes('/loadgen'))).toBe(false);
  });

  it('행의 테스트 로그는 그 리스너로만 보내고, 상한을 넘으면 보내지 않는다', async () => {
    const sent: { url: string; body: unknown }[] = [];
    mockFetch([
      route('/api/v1/ops/pipeline', 'GET', () => SNAPSHOT),
      { test: (url, m) => url.includes('/test-logs') && m === 'POST', reply: (body) => {
        sent.push({ url: '', body });
        return { listener_id: 'l-1', count: 200, eps: 20, estimated_seconds: 10 };
      } },
      route('/api/v1/ops/listeners', 'GET', () => LISTENERS),
    ]);
    render(<ListenersPage />);
    await waitFor(() => expect(screen.getByText('syslog-udp')).toBeTruthy());
    const first = LISTENERS.listeners[0];
    await pickRowMenu(`${first?.protocol}/${first?.port} 동작`, '테스트 로그 보내기');
    const flyout = screen.getByRole('complementary', { name: '테스트 로그 보내기' });
    // 대상은 바꿀 수 없는 글이다. 호스트·포트 입력이 없다.
    expect(within(flyout).queryByLabelText(/호스트/)).toBeNull();
    expect(within(flyout).getByText(new RegExp(`${first?.protocol}/${first?.port}`))).toBeTruthy();

    // 상한을 넘으면 버튼이 꺼지고 이유를 말한다.
    fireEvent.change(within(flyout).getByLabelText(/^건수/), { target: { value: '5000' } });
    expect(within(flyout).getByRole('alert').textContent).toMatch(/1~1,000/);
    expect((within(flyout).getByRole('button', { name: '보내기' }) as HTMLButtonElement).disabled).toBe(true);
    fireEvent.change(within(flyout).getByLabelText(/^건수/), { target: { value: '200' } });
    fireEvent.change(within(flyout).getByLabelText(/^속도/), { target: { value: '101' } });
    expect(within(flyout).getByRole('alert').textContent).toMatch(/1~100 EPS/);
    fireEvent.change(within(flyout).getByLabelText(/^속도/), { target: { value: '20' } });

    await act(async () => {
      within(flyout).getByRole('button', { name: '보내기' }).click();
    });
    await waitFor(() => expect(sent).toHaveLength(1));
    expect(sent[0]?.body).toEqual({ count: 200, eps: 20 });
    const url = vi.mocked(fetch).mock.calls.map(([input]) => String(input)).find((entry) => entry.includes('/test-logs'));
    expect(url).toContain(`/api/v1/ops/listeners/${first?.id}/test-logs`);
    expect(await within(flyout).findByText(/200건을 20 EPS로 보내는 중이다/)).toBeTruthy();
  });
});

describe('J10 — System › 수신 상태 단계 상세', () => {
  async function open(snapshot: PipelineSnapshot): Promise<void> {
    mockFetch([route('/api/v1/ops/pipeline', 'GET', () => snapshot), route('/api/v1/ingest/config/revision', 'GET', () => REVISION)]);
    render(<IngestionStatusPage />);
    await act(async () => {
      FakeEventSource.latest()?.emit('snapshot', snapshot);
    });
    await waitFor(() => expect(screen.getByText('실시간 연결됨')).toBeTruthy());
  }

  it('정상이면 수신 상세(리스너별·장비 유형별)를 먼저 보이고, 단계를 누르면 그 단계의 상세로 바꾼다', async () => {
    globalThis.location.hash = '#/system/ingestion/status';
    await open(SNAPSHOT);
    expect(screen.getByRole('heading', { name: '상세 · 수신' })).toBeTruthy();
    expect(screen.getByText('리스너별')).toBeTruthy();
    expect(screen.getByRole('button', { name: /^수신 단계 상세/ }).getAttribute('aria-pressed')).toBe('true');

    act(() => screen.getByRole('button', { name: /^파싱 단계 상세/ }).click());
    expect(screen.getByRole('heading', { name: '상세 · 파싱' })).toBeTruthy();
    expect(screen.getByText('파싱 실패(누적)')).toBeTruthy();
    // S16: 형식 불일치는 옛 ingest(필드 없음)면 0이다.
    expect(screen.getByText('형식 불일치(누적)')).toBeTruthy();
    expect(screen.getByText('모듈별')).toBeTruthy();
    // 고른 단계는 링크에 남는다(공유·새로 고침).
    expect(globalThis.location.hash).toBe('#/system/ingestion/status?stage=parse');

    act(() => screen.getByRole('button', { name: /^Journal 단계 상세/ }).click());
    expect(screen.getByText('Journal 스트림')).toBeTruthy();
    expect(screen.getByText('소비자 지연')).toBeTruthy();
  });

  it('S5 지표: 수신 p99, 모듈별 실패·부분, 격리 사용량, 설정 리비전 실패 이유, DB 상태 (J11)', async () => {
    globalThis.location.hash = '#/system/ingestion/status';
    const s5: PipelineSnapshot = {
      ...SNAPSHOT,
      latency: { ...SNAPSHOT.latency, recv_p99_ms: 0.9 },
      ingest: {
        ...SNAPSHOT.ingest,
        by_module: [{ module_id: 101, label: 'traffic', log_type_id: 'xtg-syslog-csv-v1', events_total: 80_000, eps: 8000, parse_failed_total: 3, parse_partial_total: 7 }],
        quarantine: { bytes_used: 900 * 1024 ** 2, bytes_limit: 1024 ** 3, lines: 1646, files: 3, oldest_received_at: '2026-11-30T00:00:00Z', dropped_total: 2 },
      },
      config: { server_revision: 12, ingests: [{ process: 'ingest', state: 'failed' }] },
      databases: [
        { kind: 'postgresql', status: 'ok', latency_ms: 1.2, connections_in_use: 4, connections_max: 20 },
        { kind: 'clickhouse', status: 'unreachable', error: 'connection refused' },
      ],
    };
    await open(s5);
    expect(screen.getByText('수신 p99')).toBeTruthy();
    // 설정 리비전: server 12, ingest는 11에서 실패 — 이유를 그대로 보인다.
    await waitFor(() => expect(screen.getByText('log_types[0]: 매핑 컴파일 실패')).toBeTruthy());
    expect(screen.getByText(/server 12/)).toBeTruthy();
    expect(screen.getByText('실패', { selector: '.ds-badge, .ds-badge *' })).toBeTruthy();
    expect(screen.getByText('PostgreSQL (설정)')).toBeTruthy();
    expect(screen.getByText('연결 안 됨')).toBeTruthy();

    act(() => screen.getByRole('button', { name: /^파싱 단계 상세/ }).click());
    expect(screen.getByText('xtg-syslog-csv-v1')).toBeTruthy();
    expect(screen.getByRole('button', { name: '실패 열 메뉴' })).toBeTruthy();
    expect(screen.getByRole('button', { name: '일부만 열 메뉴' })).toBeTruthy();
    expect(screen.getByText('격리 보관')).toBeTruthy();
    expect(screen.getByText('곧 지움')).toBeTruthy();
    expect(screen.getByText('쓰기 밀려 버린 줄')).toBeTruthy();
  });

  it('장애가 나면 고르기 전에도 막힌 단계(저장)의 상세를 먼저 보인다', async () => {
    globalThis.location.hash = '#/system/ingestion/status';
    await open(BLOCKED_SNAPSHOT);
    expect(screen.getByRole('heading', { name: '상세 · 저장' })).toBeTruthy();
    expect(screen.getByText('insert p99')).toBeTruthy();
  });

  it('KPI에 처음부터 끝까지 지연·유실·미등록 장비·로그 종류가 있고, 미등록 장비는 장비 등록으로 내려간다', async () => {
    await open(SNAPSHOT);
    for (const label of ['수신→검색 가능 p95', '유실(누적)', '미등록 장비', '로그 종류']) {
      // 미등록 장비는 수신 상세에도 있다(J11).
      expect(screen.getAllByText(label).length).toBeGreaterThan(0);
    }
    expect(screen.getByRole('link', { name: '미등록 출발지 보기' }).getAttribute('href')).toBe('#/system/devices?unregistered=1');
    const links = screen.getAllByRole('link', { name: '로그' });
    expect(links.length).toBeGreaterThan(0);
    const scopes = links.map((link) => parseState(hashQuery(link.getAttribute('href') ?? ''))?.scope);
    // 행마다 장비 유형 하나 또는 모듈 하나를 범위로 싣는다.
    for (const scope of scopes) {
      expect((scope?.deviceTypes.length ?? 0) + (scope?.modules.length ?? 0)).toBe(1);
    }
  });
});

describe('J10 — Monitor › 시스템 상태 (어플라이언스 상태)', () => {
  it('프로세스·디스크·DB를 보이고, 파이프라인은 요약 카드 하나로 수신 상태에 보낸다', async () => {
    mockFetch([route('/api/v1/ops/pipeline', 'GET', () => BLOCKED_SNAPSHOT)]);
    render(<MonitorSystemPage />);
    await act(async () => {
      FakeEventSource.latest()?.emit('snapshot', BLOCKED_SNAPSHOT);
    });
    await waitFor(() => expect(screen.getByText('프로세스 생존 · 자원')).toBeTruthy());
    expect(screen.getByText('DB · 저장소')).toBeTruthy();
    expect(screen.getByText('디스크')).toBeTruthy();
    const summary = screen.getByRole('link', { name: /수신 파이프라인 상세/ });
    expect(summary.getAttribute('href')).toBe('#/system/ingestion/status');
    // 파이프라인 신호(역압)는 요약에만 있고, 시스템 이상 신호 목록에는 없다.
    expect(summary.textContent).toMatch(/역압/);
    expect(document.querySelector('.mon-signals')?.textContent ?? '').not.toMatch(/역압/);
    // 단계 상세(눌리는 단계도)는 이 화면에 없다.
    expect(screen.queryByRole('button', { name: /단계 상세/ })).toBeNull();
  });
});

/** 행 동작의 `⋯` 더보기를 열고 항목을 고른다(2026-12-16 목록 화면 패턴: 수정·중지·삭제는 더보기 안). */
async function pickRowMenu(menuLabel: string, item: string | RegExp): Promise<void> {
  await act(async () => {
    screen.getByRole('button', { name: menuLabel }).click();
  });
  await act(async () => {
    screen.getByRole('menuitem', { name: item }).click();
  });
}

describe('J8 → J36 — 수신 화면 리스너 추가(옆 패널)·행 동작', () => {
  it('목록 머리줄의 리스너 추가가 옆 패널을 열고, 추가하면 POST 후 닫는다', async () => {
    const created: unknown[] = [];
    mockFetch([
      route('/api/v1/ops/pipeline', 'GET', () => SNAPSHOT),
      route('/api/v1/ops/listeners', 'GET', () => LISTENERS),
      route('/api/v1/ops/listeners', 'POST', (body) => {
        created.push(body);
        return LISTENERS.listeners[0];
      }),
    ]);
    render(<ListenersPage />);
    await waitFor(() => expect(screen.getByText('syslog-udp')).toBeTruthy());
    // 행마다 `⋯` 더보기가 대상 이름을 단다. 수정·중지·삭제는 그 안에 있다.
    expect(screen.getAllByRole('button', { name: /동작$/ }).length).toBeGreaterThan(0);
    await act(async () => {
      screen.getAllByRole('button', { name: '리스너 추가' })[0]?.click();
    });
    const modal = screen.getByRole('complementary', { name: '리스너 추가' });
    fireEvent.change(within(modal).getByLabelText('포트'), { target: { value: '6514' } });
    await act(async () => {
      within(modal).getByRole('button', { name: '추가' }).click();
    });
    await waitFor(() => expect(created).toHaveLength(1));
    expect(created[0]).toMatchObject({ protocol: 'tcp', port: 6514 });
    await waitFor(() => expect(screen.queryByRole('complementary', { name: '리스너 추가' })).toBeNull());
    // 추가하면 같은 옆 패널이 그 리스너의 상세가 된다(J36).
    expect(await screen.findByRole('complementary', { name: `리스너 상세: ${LISTENERS.listeners[0]?.id}` })).toBeTruthy();
  });
});

describe('J11 — 리스너 저장(S5): 적용 대기 배지, 중지는 PUT enabled:false, http 리스너는 테스트 로그 불가', () => {
  it('pending은 "적용 대기", 중지는 본문 전체를 PUT하고, 수정 패널에 장비 유형 칸이 없다', async () => {
    const puts: { url: string; body: unknown }[] = [];
    const listeners = {
      ...LISTENERS,
      listeners: [
        { ...LISTENERS.listeners[0]!, status: 'pending' as const, revision: 12 },
        { id: 'http-8081', name: 'ocsf-http', protocol: 'http' as const, port: 8081, bind: '0.0.0.0', enabled: true, status: 'listening' as const },
      ],
    };
    mockFetch([
      route('/api/v1/ops/pipeline', 'GET', () => SNAPSHOT),
      route('/api/v1/device-types', 'GET', () => ({ device_types: DEVICE_TYPES })),
      { test: (url, m) => url.includes('/api/v1/ops/listeners/') && m === 'PUT', reply: (body) => {
        puts.push({ url: '', body });
        return { ...listeners.listeners[0], status: 'pending' };
      } },
      route('/api/v1/ops/listeners', 'GET', () => listeners),
    ]);
    render(<ListenersPage />);
    await waitFor(() => expect(screen.getByText('적용 대기')).toBeTruthy());
    // 테스트 로그는 `⋯` 안에 있다. udp(적용 대기)·http는 보낼 수 없어 항목이 흐려진다.
    for (const menuLabel of ['udp/514 동작', 'http/8081 동작']) {
      await act(async () => {
        screen.getByRole('button', { name: menuLabel }).click();
      });
      expect((screen.getByRole('menuitem', { name: '테스트 로그 보내기' }) as HTMLButtonElement).disabled).toBe(true);
      await act(async () => {
        screen.getByRole('button', { name: menuLabel }).click();
      });
    }

    await pickRowMenu('udp/514 동작', '중지');
    await waitFor(() => expect(puts).toHaveLength(1));
    expect(puts[0]?.body).toEqual({ protocol: 'udp', port: 514, name: 'syslog-udp', bind: '0.0.0.0', enabled: false });
    const url = vi.mocked(fetch).mock.calls.map(([input]) => String(input)).find((entry) => entry.includes('/api/v1/ops/listeners/udp-514'));
    expect(url).toBe('/api/v1/ops/listeners/udp-514');

    // 수정은 행을 **두 번 누르면** 열린다(2026-12-17). `⋯` 안에도 같은 항목이 있다.
    await act(async () => {
      fireEvent.doubleClick(screen.getByText('syslog-udp'));
    });
    const modal = screen.getByRole('complementary', { name: '리스너 수정' });
    expect(within(modal).queryByLabelText(/장비 유형/)).toBeNull();
    expect((within(modal).getByLabelText('포트') as HTMLInputElement).value).toBe('514');
    fireEvent.change(within(modal).getByLabelText('프로토콜'), { target: { value: 'tls' } });
    expect(within(modal).getByRole('alert').textContent).toMatch(/TLS 프로필/);
  });
});

describe('목록 화면 공통 패턴 — 고르기·일괄 동작·행 동작 비활성 (2026-12-17)', () => {
  it('행을 고르면 일괄 동작이 나오되 추가·새로 고침·검색은 자리를 지키고, 행 동작은 못 누른다', async () => {
    const puts: { readonly body: Record<string, unknown> }[] = [];
    mockFetch([
      route('/api/v1/ops/pipeline', 'GET', () => SNAPSHOT),
      {
        test: (url: string, method: string) => url.includes('/api/v1/ops/listeners/') && method === 'PUT',
        reply: (body: unknown) => {
          puts.push({ body: body as Record<string, unknown> });
          return { ...LISTENERS.listeners[0], status: 'pending' };
        },
      },
      route('/api/v1/ops/listeners', 'GET', () => LISTENERS),
    ]);
    render(<ListenersPage />);
    await waitFor(() => expect(screen.getByText('syslog-udp')).toBeTruthy());

    // 고르기 전: 추가 단추가 보이고 일괄 바는 없다.
    expect(screen.queryByRole('toolbar', { name: '고른 항목 동작' })).toBeNull();
    const first = LISTENERS.listeners[0];
    const rowBox = screen.getByRole('checkbox', { name: `리스너 ${first?.id} 고르기` });
    await act(async () => {
      fireEvent.click(rowBox);
    });

    // 고른 뒤: 일괄 동작이 나오고 **분모**를 적는다.
    const bar = screen.getByRole('toolbar', { name: '고른 항목 동작' });
    expect(bar.textContent).toMatch(/1개 선택/);
    expect(bar.textContent).toMatch(new RegExp(`${LISTENERS.listeners.length}개 중`));
    // 오른쪽 묶음은 자리를 지킨다(2026-12-17 결정) — 고른 채로도 새로 만들 수 있어야 한다.
    expect(screen.getByRole('button', { name: '리스너 추가' })).toBeTruthy();
    expect(screen.getByRole('button', { name: '목록 다시 읽기' })).toBeTruthy();
    expect(screen.getByRole('button', { name: '검색' })).toBeTruthy();
    // 하나만 골랐으므로 수정이 일괄 동작에 함께 나온다.
    expect(within(bar).getByRole('button', { name: '수정' })).toBeTruthy();

    // 행 동작(`⋯`)은 흐려져 못 누른다(Carbon 지침).
    const cell = screen.getByRole('button', { name: `${first?.protocol}/${first?.port} 동작` }).closest('td');
    expect(cell?.getAttribute('aria-disabled')).toBe('true');
    // 중지·시작은 단추 하나다 — 돌고 있으면 "중지", 모두 멈춰 있으면 "시작"(2026-12-17).
    expect(within(bar).queryByRole('button', { name: '시작' })).toBeNull();

    // 일괄 중지는 고른 것마다 PUT enabled:false를 보낸다.
    await act(async () => {
      within(bar).getByRole('button', { name: '중지' }).click();
    });
    await waitFor(() => expect(puts).toHaveLength(1));
    expect(puts[0]?.body).toMatchObject({ enabled: false });

    // 취소하면 일괄 동작이 사라진다.
    await act(async () => {
      within(screen.getByRole('toolbar', { name: '고른 항목 동작' })).getByRole('button', { name: '취소' }).click();
    });
    await waitFor(() => expect(screen.queryByRole('toolbar', { name: '고른 항목 동작' })).toBeNull());
    expect(screen.getByRole('button', { name: '리스너 추가' })).toBeTruthy();
  });
});

describe('목록 화면 공통 패턴 — 검색 아이콘 (2026-12-17)', () => {
  it('검색은 늘 아이콘으로 있고, 누르면 펴지며, 거르면 행이 줄고 몇 개 중 몇 개인지 적는다', async () => {
    const two = {
      ...LISTENERS,
      listeners: [
        LISTENERS.listeners[0]!,
        { ...LISTENERS.listeners[0]!, id: 'tcp-1514', name: 'syslog-tcp', protocol: 'tcp' as const, port: 1514 },
      ],
    };
    mockFetch([
      route('/api/v1/ops/pipeline', 'GET', () => SNAPSHOT),
      route('/api/v1/ops/listeners', 'GET', () => two),
    ]);
    render(<ListenersPage />);
    await waitFor(() => expect(screen.getByText('syslog-tcp')).toBeTruthy());

    // 행이 둘뿐이어도 검색 아이콘은 있다(행 수 임계로 숨기지 않는다).
    await act(async () => {
      screen.getByRole('button', { name: '검색' }).click();
    });
    await act(async () => {
      fireEvent.change(screen.getByRole('searchbox'), { target: { value: 'tcp' } });
    });
    // 거르면 그 행만 남고, 개수는 **한 곳에서만** 적는다(카드 머리).
    await waitFor(() => expect(screen.queryByText('syslog-udp')).toBeNull());
    expect(screen.getByText('2개 중 1개')).toBeTruthy();

    // ✕는 하나다: 글이 있으면 지우고, 비면 닫는다.
    await act(async () => {
      screen.getByRole('button', { name: '검색어 지우기' }).click();
    });
    await act(async () => {
      screen.getByRole('button', { name: '검색 닫기' }).click();
    });
    await waitFor(() => expect(screen.getByText('syslog-udp')).toBeTruthy());
  });
});

describe('목록 화면 공통 패턴 — 표 정렬·열 설정 (2026-12-17)', () => {
  it('머리를 누르면 정렬이 돌고, 열 설정으로 열을 숨기고 순서를 바꾼다', async () => {
    window.localStorage.clear();
    const three = {
      ...LISTENERS,
      listeners: [
        { ...LISTENERS.listeners[0]!, id: 'tcp-3', name: 'c', port: 3 },
        { ...LISTENERS.listeners[0]!, id: 'tcp-1', name: 'a', port: 1 },
        { ...LISTENERS.listeners[0]!, id: 'tcp-2', name: 'b', port: 2 },
      ],
    };
    mockFetch([
      route('/api/v1/ops/pipeline', 'GET', () => SNAPSHOT),
      route('/api/v1/ops/listeners', 'GET', () => three),
    ]);
    render(<ListenersPage />);
    await waitFor(() => expect(screen.getByText('c')).toBeTruthy());

    // 이름 칸의 자리는 열 설정으로 바뀔 수 있으니 머리에서 찾는다.
    const nameAt = [...document.querySelectorAll('thead th')].findIndex((th) => (th.textContent ?? '').startsWith('이름'));
    const names = (): readonly string[] =>
      [...document.querySelectorAll('tbody tr')].map((tr) => tr.querySelectorAll('td')[nameAt]?.textContent ?? '');
    // 받은 차례 그대로
    expect(names()).toEqual(['c', 'a', 'b']);

    // 이름 머리를 누르면 오름차순
    await act(async () => {
      screen.getByRole('button', { name: '이름' }).click();
    });
    expect(names()).toEqual(['a', 'b', 'c']);
    // 한 번 더 누르면 내림차순
    await act(async () => {
      screen.getByRole('button', { name: '이름' }).click();
    });
    expect(names()).toEqual(['c', 'b', 'a']);
    // 또 누르면 정렬이 풀려 원래 차례로 돌아온다
    await act(async () => {
      screen.getByRole('button', { name: '이름' }).click();
    });
    expect(names()).toEqual(['c', 'a', 'b']);

    // 열 머리의 ⋮ 메뉴로 '포트' 열을 숨긴다(2026-12-29: 열 보이기·숨기기는 도구 줄의 톱니가 아니라 열 안에 있다).
    expect(screen.queryByRole('button', { name: '열 설정' })).toBeNull();
    expect(screen.getByRole('columnheader', { name: /^포트/u })).toBeTruthy();
    await act(async () => {
      screen.getByRole('button', { name: '포트 열 메뉴' }).click();
    });
    await act(async () => {
      // "이 열 숨기기"를 따로 두지 않는다 — 열 보이기 목록에서 지금 열(색으로 표시)을 끈다.
      const menu = within(screen.getByRole('dialog', { name: '포트 열 메뉴' }));
      expect(menu.getByLabelText('포트').closest('label')?.getAttribute('aria-current')).toBe('true');
      menu.getByLabelText('포트').click();
    });
    await waitFor(() => expect(screen.queryByRole('columnheader', { name: /^포트/u })).toBeNull());
    // 다른 열의 메뉴에서 다시 켠다("열 보이기"에는 숨긴 열도 있다 — 바인드처럼 처음부터 숨긴 열도 여기서 켠다).
    await act(async () => {
      screen.getByRole('button', { name: '이름 열 메뉴' }).click();
    });
    await act(async () => {
      within(screen.getByRole('dialog', { name: '이름 열 메뉴' })).getByLabelText('포트').click();
    });
    await waitFor(() => expect(screen.getByRole('columnheader', { name: /^포트/u })).toBeTruthy());
  });
});

describe('J4 — Status 위계·드릴다운', () => {
  async function openMonitor(snapshot: PipelineSnapshot): Promise<void> {
    mockFetch([route('/api/v1/ops/pipeline', 'GET', () => snapshot), route('/api/v1/ingest/config/revision', 'GET', () => REVISION)]);
    render(<IngestionStatusPage />);
    await act(async () => {
      FakeEventSource.latest()?.emit('snapshot', snapshot);
    });
    await waitFor(() => expect(screen.getByText('실시간 연결됨')).toBeTruthy());
  }

  it('KPI에서 최근 15분 검색으로 내려간다 (P2)', async () => {
    await openMonitor(SNAPSHOT);
    const kpi = parseState(hashQuery(screen.getByRole('link', { name: '최근 15분 로그 보기' }).getAttribute('href') ?? ''));
    expect(kpi).not.toBeNull();
    expect(Date.parse(kpi?.timeRange.to ?? '') - Date.parse(kpi?.timeRange.from ?? '')).toBe(900_000);
  });

  it('역압이 걸리면 이상 신호 목록 맨 위에 "장애"로 올린다 (나쁜 것이 위로)', async () => {
    await openMonitor(BLOCKED_SNAPSHOT);
    const first = document.querySelector('.mon-signals li');
    expect(first?.textContent).toContain('장애');
    expect(first?.textContent).toMatch(/역압/);
  });
});

describe('J4 — 통계 드릴다운·키보드·공유 기간', () => {
  const statsOnly = [route('/api/v1/stats/query', 'POST', () => STATS_RESPONSE)];

  it('결과 행에서 차원 값을 조건으로 싣고 같은 기간의 검색으로 내려간다', async () => {
    mockFetch(statsOnly);
    render(<StatsPage />);
    await act(async () => {
      screen.getByText('집계 실행').click();
    });
    await waitFor(() => expect(screen.getAllByText('203.0.113.45').length).toBeGreaterThan(0));
    const link = screen.getAllByRole('link', { name: '근거 로그' })[0];
    const state = parseState(hashQuery(link?.getAttribute('href') ?? ''));
    expect(state?.chips.map((chip) => [chip.field, chip.value])).toEqual([['src_ip', '203.0.113.45']]);
    expect(state?.timeRange).toEqual(readContext()?.timeRange);
  });

  it('입력 칸에서 Enter로 집계를 실행한다', async () => {
    mockFetch(statsOnly);
    render(<StatsPage />);
    const field = screen.getByLabelText('기준 1');
    await act(async () => {
      fireEvent.submit(field.closest('form') as HTMLFormElement);
    });
    await waitFor(() => expect(screen.getAllByText('203.0.113.45').length).toBeGreaterThan(0));
  });

  it('다른 화면이 고른 기간으로 시작한다 (P1)', async () => {
    const shared = { from: '2026-12-01T00:00:00.000Z', to: '2026-12-02T00:00:00.000Z', field: 'event_time' } as const;
    writeContext({ timeRange: shared, scope: EMPTY_SCOPE });
    let sent: unknown = null;
    mockFetch([
      route('/api/v1/stats/query', 'POST', (body) => {
        // 지난 기간 대비가 켜져 있어 두 번 묻는다 — 처음이 지금 기간이다.
        sent ??= body;
        return STATS_RESPONSE;
      }),
    ]);
    render(<StatsPage />);
    await act(async () => {
      screen.getByText('집계 실행').click();
    });
    await waitFor(() => expect(sent).not.toBeNull());
    expect((sent as { time_range: unknown }).time_range).toEqual(shared);
  });
});

describe('J6 — 전역 바 알림 벨', () => {
  it('이상 신호를 어느 화면에서든 벨 배지와 목록으로 보인다 (옛 #/monitor는 수신 상태로 돌린다)', async () => {
    mockFetch([route('/api/v1/ops/pipeline', 'GET', () => BLOCKED_SNAPSHOT)]);
    globalThis.location.hash = '#/monitor';
    render(<App />);
    await waitFor(() => expect(globalThis.location.hash).toBe('#/system/ingestion/status'));
    expect(screen.getByRole('heading', { level: 1 }).textContent).toBe('수신 상태');
    // 첫 스냅샷 전에는 "확인 중"이다(0건 = 정상으로 보이지 않게).
    expect(screen.getByRole('button', { name: '알림: 확인 중' })).toBeTruthy();
    await act(async () => {
      for (const source of FakeEventSource.instances) source.emit('snapshot', BLOCKED_SNAPSHOT);
    });
    const bell = await screen.findByRole('button', { name: /^알림 \d+건$/ });
    act(() => bell.click());
    const panel = screen.getByRole('region', { name: '알림 목록' });
    expect(panel.textContent).toMatch(/역압/);
    // 가장 나쁜 신호(역압)가 파이프라인 것이라 수신 상태로 보낸다.
    expect(within(panel).getByRole('link', { name: '수신 상태에서 보기' }).getAttribute('href')).toBe('#/system/ingestion/status');
  });
});
