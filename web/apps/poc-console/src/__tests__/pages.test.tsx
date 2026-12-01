/**
 * 화면 네 개의 동작을 고정한다. 네트워크에 붙지 않는다 (AGENTS.md §6).
 *
 * 확인하는 것은 J1 완료 기준의 항목들이다:
 * - 모니터링이 1초 주기로 갱신되고, 끊기면 그 사실이 드러난다.
 * - 검색·통계의 엔진 선택과 비교 모드가 동작하고, 응답 시간·스캔 행 수가 보인다.
 * - 로그 값이 HTML로 해석되지 않는다.
 */
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { FakeEventSource } from './setup.ts';
import {
  BLOCKED_SNAPSHOT,
  LISTENERS,
  LOADGEN_RUNNING,
  LOADGEN_STOPPED,
  LUCENE_SEARCH_RESPONSE,
  SEARCH_RESPONSE,
  SNAPSHOT,
  STATS_RESPONSE,
} from './fixtures.ts';
import { MonitorPage } from '../pages/MonitorPage.tsx';
import { SearchPage } from '../pages/SearchPage.tsx';
import { StatsPage } from '../pages/StatsPage.tsx';
import { IngestPage } from '../pages/IngestPage.tsx';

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

describe('모니터링 화면', () => {
  it('스냅샷을 받아 그리고, SSE로 갱신한다', async () => {
    mockFetch([route('/api/v1/ops/pipeline', 'GET', () => SNAPSHOT)]);
    render(<MonitorPage />);

    const source = FakeEventSource.latest();
    expect(source?.url).toContain('/api/v1/ops/pipeline/stream');

    await act(async () => {
      source?.emit('snapshot', SNAPSHOT);
    });
    await waitFor(() => expect(screen.getByText('수신 중 (1초 주기)')).toBeTruthy());
    // 수신 EPS 20,000이 단계도와 타일에 보인다.
    await waitFor(() => expect(screen.getAllByText(/20,000/).length).toBeGreaterThan(0));

    // 역압이 걸린 스냅샷이 오면 그 단계를 눈에 띄게 표시한다.
    await act(async () => {
      source?.emit('snapshot', BLOCKED_SNAPSHOT);
    });
    await waitFor(() => expect(screen.getByText('역압 — 막혔다')).toBeTruthy());
  });

  it('안 띄운 엔진은 "구성에 없음"으로 알리고 0으로 그리지 않는다', async () => {
    mockFetch([route('/api/v1/ops/pipeline', 'GET', () => SNAPSHOT)]);
    render(<MonitorPage />);
    await act(async () => {
      FakeEventSource.latest()?.emit('snapshot', SNAPSHOT);
    });
    await waitFor(() =>
      expect(screen.getByText('store-lucene: 구성에 없음')).toBeTruthy(),
    );
    expect(screen.getByText(/store-lucene\(구성에 없음\)의 지표는 비어 있다/)).toBeTruthy();
  });

  it('스트림이 끊기면 데이터 없음을 보여준다 (마지막 값을 계속 그리지 않는다)', async () => {
    vi.useFakeTimers();
    try {
      mockFetch([route('/api/v1/ops/pipeline', 'GET', () => SNAPSHOT)]);
      render(<MonitorPage />);
      const source = FakeEventSource.latest();
      act(() => {
        source?.emit('snapshot', SNAPSHOT);
      });
      expect(screen.getByText('수신 중 (1초 주기)')).toBeTruthy();

      // 3초 넘게 스냅샷이 없으면 stalled로 내려간다.
      act(() => {
        vi.advanceTimersByTime(3500);
      });
      expect(screen.getByText('데이터 없음 — 스냅샷이 끊겼다')).toBeTruthy();
      expect(screen.getByText('지표가 들어오지 않는다')).toBeTruthy();
      // 단계도의 네 단계가 모두 데이터 없음이다.
      expect(screen.getAllByText('데이터 없음').length).toBeGreaterThanOrEqual(4);
    } finally {
      vi.useRealTimers();
    }
  });

  it('화면을 떠나면 SSE를 닫는다', async () => {
    mockFetch([route('/api/v1/ops/pipeline', 'GET', () => SNAPSHOT)]);
    const view = render(<MonitorPage />);
    const source = FakeEventSource.latest();
    expect(source?.closed).toBe(false);
    view.unmount();
    expect(source?.closed).toBe(true);
  });
});

describe('로그 검색 화면', () => {
  const handlers = [
    route('/api/v1/logs/fields', 'GET', () => ({
      schema_version: 1,
      fields: [
        { name: 'event_time', type: 'timestamp', tier: 'common' },
        { name: 'src_ip', type: 'ip', tier: 'common' },
        { name: 'signature', type: 'string', tier: 'category', category: 'threat' },
      ],
      page: { has_more: false, next_cursor: null },
    })),
    route('/api/v1/logs/search', 'POST', (body) => {
      const request = body as { engine?: string };
      return request.engine === 'lucene' ? LUCENE_SEARCH_RESPONSE : SEARCH_RESPONSE;
    }),
    route('/api/v1/query/compare', 'POST', () => ({
      results_match: false,
      mismatch_reason: '행 수가 다르다: clickhouse 2, lucene 1',
      compare_mode: 'rows',
      engines: [
        {
          engine: 'clickhouse',
          status: 'ok',
          took_ms: 12,
          scanned_rows: 125_000,
          returned_rows: 2,
          truncated: false,
          from_rollup: null,
          problem: null,
        },
        {
          engine: 'lucene',
          status: 'ok',
          took_ms: 5,
          // Lucene은 스캔 행 수를 모른다.
          scanned_rows: null,
          returned_rows: 1,
          truncated: false,
          from_rollup: null,
          problem: null,
        },
      ],
      request_id: 'test-1',
    })),
  ];

  it('검색하면 응답 시간·스캔 행 수·엔진을 결과 위에 보여준다', async () => {
    mockFetch(handlers);
    const { getByText } = render(<SearchPage />);
    await act(async () => {
      getByText('검색').click();
    });
    await waitFor(() => expect(screen.getByText('엔진 ClickHouse')).toBeTruthy());
    expect(screen.getByText('12 ms')).toBeTruthy();
    expect(screen.getByText('125,000')).toBeTruthy();
  });

  it('Lucene을 고르면 스캔 행 수가 "모른다"로 나온다', async () => {
    mockFetch(handlers);
    render(<SearchPage />);
    await act(async () => {
      screen.getByRole('button', { name: 'Lucene' }).click();
    });
    await act(async () => {
      screen.getByText('검색').click();
    });
    await waitFor(() => expect(screen.getByText('엔진 Lucene')).toBeTruthy());
    // 스캔 행 자리에 "모른다" 설명이 붙는다. 0으로 적지 않는다.
    const scanned = screen.getByTitle('엔진이 이 값을 모른다 (0이 아니다)');
    expect(scanned.textContent).toContain('—');
  });

  it('비교 모드는 두 엔진 결과와 일치 여부를 나란히 보여준다', async () => {
    mockFetch(handlers);
    render(<SearchPage />);
    await act(async () => {
      screen.getByRole('button', { name: '양쪽 비교' }).click();
    });
    await act(async () => {
      screen.getByText('검색').click();
    });
    await waitFor(() => expect(screen.getByText('결과 불일치')).toBeTruthy());
    expect(screen.getByText('행 수가 다르다: clickhouse 2, lucene 1')).toBeTruthy();
    // 가장 빠른 엔진을 표시한다 — 이 응답에서는 lucene(5ms)이 clickhouse(12ms)보다 빠르다.
    expect(screen.getByText(/Lucene \(가장 빠름\)/)).toBeTruthy();
  });

  it('로그 값을 HTML로 해석하지 않는다', async () => {
    mockFetch(handlers);
    const { container, getByText } = render(<SearchPage />);
    await act(async () => {
      getByText('검색').click();
    });
    await waitFor(() => expect(screen.getByText('엔진 ClickHouse')).toBeTruthy());
    // 적대적 값이 태그로 만들어지지 않았다.
    expect(container.querySelector('img')).toBeNull();
    expect(screen.getByText('<img src=x onerror=alert(1)>')).toBeTruthy();
    // 로그의 URL로 링크를 만들지 않는다.
    expect(container.querySelector('a[href^="javascript:"]')).toBeNull();
  });

  it('DSL 파싱 오류의 열 위치를 그대로 보여준다', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: string | URL | Request) => {
        const url = typeof input === 'string' ? input : input.toString();
        if (url.includes('/logs/fields')) {
          return new Response(
            JSON.stringify({ fields: [], page: { has_more: false, next_cursor: null } }),
            { status: 200, headers: { 'Content-Type': 'application/json' } },
          );
        }
        return new Response(
          JSON.stringify({
            type: 'urn:problem:data.query.dsl-parse-error',
            title: '검색 DSL을 해석할 수 없다',
            status: 400,
            detail: 'AND 뒤에 조건이 없다',
            errors: [{ reason: '조건이 와야 한다', column: 18 }],
          }),
          { status: 400, headers: { 'Content-Type': 'application/problem+json' } },
        );
      }),
    );
    render(<SearchPage />);
    await act(async () => {
      screen.getByText('검색').click();
    });
    await waitFor(() => expect(screen.getByText('검색 DSL을 해석할 수 없다')).toBeTruthy());
    expect(screen.getByText(/18번째 열/)).toBeTruthy();
  });

  it('예제 질의 버튼이 Q1~Q12를 싣는다', () => {
    mockFetch(handlers);
    render(<SearchPage />);
    expect(screen.getByRole('button', { name: /^Q1 recent-logs$/ })).toBeTruthy();
    expect(screen.getByRole('button', { name: /^Q12 session-trace$/ })).toBeTruthy();
  });
});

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
    // 표에 차원과 지표가 모두 있다.
    expect(screen.getByText('203.0.113.45')).toBeTruthy();
  });

  it('한쪽 엔진이 없으면 "비교 불가"로 알린다 (불일치와 다르다)', async () => {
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
    const fieldInput = screen.getByLabelText('기준 필드');
    fireEvent.change(fieldInput, { target: { value: '' } });
    await act(async () => {
      screen.getByText('집계 실행').click();
    });
    expect(screen.getByText('Top-N에는 기준 필드가 필요하다.')).toBeTruthy();
  });
});

describe('수신·부하 화면', () => {
  it('리스너 목록과 부하 상태를 보여주고, 시작 명령을 보낸다', async () => {
    const sent: unknown[] = [];
    mockFetch([
      route('/api/v1/ops/pipeline', 'GET', () => SNAPSHOT),
      route('/api/v1/ops/listeners', 'GET', () => LISTENERS),
      route('/api/v1/ops/loadgen', 'GET', () => LOADGEN_STOPPED),
      route('/api/v1/ops/loadgen', 'PUT', (body) => {
        sent.push(body);
        return LOADGEN_RUNNING;
      }),
    ]);
    render(<IngestPage />);

    await waitFor(() => expect(screen.getByText('syslog-udp')).toBeTruthy());
    expect(screen.getByText('멈춤')).toBeTruthy();

    await act(async () => {
      screen.getByRole('button', { name: '시작' }).click();
    });
    await waitFor(() => expect(screen.getByText('생성 중')).toBeTruthy());
    expect(sent).toHaveLength(1);
    expect(sent[0]).toMatchObject({
      action: 'start',
      target_eps: 20_000,
      modules: [
        { module_id: 101, weight: 3 },
        { module_id: 102, weight: 1 },
      ],
      target: { protocol: 'udp', host: '127.0.0.1', port: 514 },
    });
  });

  it('모듈 구성이 잘못되면 보내지 않고 이유를 말한다', async () => {
    mockFetch([
      route('/api/v1/ops/pipeline', 'GET', () => SNAPSHOT),
      route('/api/v1/ops/listeners', 'GET', () => LISTENERS),
      route('/api/v1/ops/loadgen', 'GET', () => LOADGEN_STOPPED),
    ]);
    render(<IngestPage />);
    const modules = screen.getByLabelText(/모듈 구성/);
    fireEvent.change(modules, { target: { value: 'abc' } });
    await act(async () => {
      screen.getByRole('button', { name: '시작' }).click();
    });
    expect(screen.getByText(/모듈 코드가 정수가 아니다/)).toBeTruthy();
  });

  it('장비 매핑은 명세에 있는 집계만 보여주고 한계를 적는다', async () => {
    mockFetch([
      route('/api/v1/ops/pipeline', 'GET', () => SNAPSHOT),
      route('/api/v1/ops/listeners', 'GET', () => LISTENERS),
      route('/api/v1/ops/loadgen', 'GET', () => LOADGEN_STOPPED),
    ]);
    render(<IngestPage />);
    await waitFor(() => expect(screen.getByText('장비 매핑')).toBeTruthy());
    expect(
      screen.getByText(/출발지 IP → 장비·모듈 인식 결과' 목록과 격리 목록 조회가 없다/),
    ).toBeTruthy();
  });
});
