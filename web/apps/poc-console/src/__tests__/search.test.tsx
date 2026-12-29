/**
 * 로그 검색 화면 (J2, docs/ui/search.md §5 PoC 열). 네트워크에 붙지 않는다 (AGENTS.md §6).
 *
 * 흐름 하나를 고정한다: 범위 선택 → 필드 → 값 → 칩 → 검색 → 히스토그램 → 상세.
 * 그리고 완료 기준의 두 규칙 — 숫자 `null`은 "—"(0이 아니다), 로그 값은 이스케이프해서 그린다.
 */
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import type { DeviceTypePresenceResponse, Dictionary } from '@web/api-client';
import { OTHER_LABEL, deviceTypeChips } from '../search/device-type-chips.ts';
import { StrictMode } from 'react';
import { afterEach, beforeEach, describe, expect, it, onTestFinished, vi } from 'vitest';
import type * as ToolsModule from '../tools.ts';

// 엔진 고르기·비교는 측정 플래그(VITE_ENGINE_TOOLS=1)에서만 보인다(J46, SS-D24). 비교 시험만 켠다.
const engineFlag = vi.hoisted(() => ({ on: false }));
vi.mock('../tools.ts', async (original) => ({ ...(await original<typeof ToolsModule>()), engineToolsEnabled: () => engineFlag.on }));
import { LUCENE_SEARCH_RESPONSE, SEARCH_RESPONSE } from './fixtures.ts';
import { SearchPage } from '../pages/SearchPage.tsx';
import { readContext, writeContext } from '../context/console-context.ts';
import { EMPTY_SCOPE } from '../search/query.ts';
import { resultRowClass } from '../search/ResultTable.tsx';
import { defaultState, hashQuery, parseState, serializeState } from '../search/state.ts';
import { MAX_TABS, addTab, createTab, saveTabs, singleTabModel } from '../search/tabs.ts';
import { resolveQuickRange } from '@web/design-system';

interface Recorded {
  readonly method: string;
  readonly path: string;
  readonly query: URLSearchParams;
  readonly body: Record<string, unknown> | undefined;
}

type Reply = { status?: number; body: unknown } | undefined;
type Override = (request: Recorded) => Reply;

const DICTIONARIES: Record<string, unknown> = {
  device_type: {
    name: 'device_type',
    version: 1,
    key_type: 'int64',
    entries: [
      { code: 1, label: 'NGFW', display_name: '방화벽', sort_order: 10 },
      { code: 4, label: 'DDOS', display_name: 'DDoS 방어', sort_order: 30 },
    ],
  },
  module_id: {
    name: 'module_id',
    version: 1,
    key_type: 'int64',
    entries: [
      { code: 2101, label: 'traffic_allow', display_name: '허용 로그', category: 'traffic', device_types: [1] },
      { code: 2201, label: 'security_ips', display_name: 'IPS 로그 (IPS)', category: 'threat', device_types: [1] },
      { code: 3170, label: 'Attack_Start', display_name: '공격 시작 로그', category: 'ddos', device_types: [4] },
    ],
  },
  severity: {
    name: 'severity',
    version: 1,
    key_type: 'int64',
    entries: [
      { code: 1, label: 'informational' },
      { code: 4, label: 'high' },
      { code: 5, label: 'critical' },
    ],
  },
};

const ALL_FIELDS = [
  { name: 'event_time', type: 'timestamp', tier: 'common', description: '이벤트 시각' },
  { name: 'recv_time', type: 'timestamp', tier: 'common' },
  { name: 'device_type', type: 'int32', tier: 'common', label_dictionary: 'device_type' },
  { name: 'module_id', type: 'int32', tier: 'common', label_dictionary: 'module_id' },
  { name: 'src_ip', type: 'ip', tier: 'common', description: '출발지 주소' },
  { name: 'action', type: 'string', tier: 'common' },
  { name: 'severity', type: 'int32', tier: 'common', label_dictionary: 'severity', description: '위험도' },
  { name: 'signature', type: 'string', tier: 'category', category: 'threat', aliases: ['attack_name'] },
  { name: 'url', type: 'string', tier: 'category', category: 'threat' },
  { name: 'policy', type: 'string', tier: 'category', category: 'traffic' },
  { name: 'ips_rule_no', type: 'int64', tier: 'device', aggregatable: false, description: '장비 규칙 번호' },
];

const THREAT_FIELDS = ALL_FIELDS.filter((f) => f.tier === 'common' || f.category === 'threat' || f.tier === 'device');

function preset(scope: URLSearchParams): unknown {
  const threat = scope.get('category') === 'threat' || scope.get('module_id') === '2201';
  return {
    schema_version: 1,
    scope: {
      category: threat ? 'threat' : null,
      device_type: null,
      module_id: scope.get('module_id') === null ? null : Number(scope.get('module_id')),
    },
    default_columns: threat
      ? ['event_time', 'src_ip', 'signature', 'severity', 'action']
      : ['event_time', 'device_type', 'src_ip', 'action'],
    popular_fields: threat ? ['src_ip', 'signature', 'severity'] : ['src_ip', 'action'],
    histogram_split: threat ? 'severity' : null,
    sources: { default_columns: 'common', popular_fields: 'common', histogram_split: 'common' },
  };
}

const STATS_META = {
  engine: 'clickhouse',
  engine_default_used: false,
  took_ms: 9,
  scanned_rows: 4100,
  returned_rows: 1,
  truncated: false,
  from_rollup: false,
  rollup_interval: null,
};

function aggregationOf(body: Record<string, unknown> | undefined): Record<string, unknown> {
  const ir = body?.['ir'] as Record<string, unknown> | undefined;
  return ((ir?.['aggregation'] ?? body?.['aggregation']) ?? {}) as Record<string, unknown>;
}

function timeRangeOf(body: Record<string, unknown> | undefined): { from: string; to: string } {
  const ir = body?.['ir'] as Record<string, unknown> | undefined;
  return (ir?.['time_range'] ?? body?.['time_range']) as { from: string; to: string };
}

/** 집계 종류별 응답. 빈 버킷은 행으로 보내지 않는다(spec/ir/README.md §3.8). */
function stats(body: Record<string, unknown> | undefined): unknown {
  const aggregation = aggregationOf(body);
  switch (aggregation['kind']) {
    case 'count':
      return { meta: STATS_META, result: { columns: [{ name: 'count', role: 'metric' }], rows: [[1234]] } };
    case 'group_by':
      return {
        meta: STATS_META,
        result: {
          columns: [
            { name: 'device_type', role: 'dimension' },
            { name: 'category', role: 'dimension' },
            { name: 'module_id', role: 'dimension' },
            { name: 'count', role: 'metric' },
          ],
          rows: [
            [1, 'threat', 2201, 700],
            [1, 'traffic', 2101, 500],
            [4, 'ddos', 3170, 34],
          ],
        },
      };
    case 'time_series': {
      const from = Date.parse(timeRangeOf(body).from);
      const first = Math.floor(from / 60_000) * 60_000;
      const at = (minutes: number): string => new Date(first + minutes * 60_000).toISOString();
      const split = Array.isArray(aggregation['group_by']);
      return {
        meta: STATS_META,
        result: split
          ? {
              columns: [
                { name: 'bucket_start', role: 'bucket' },
                { name: 'severity', role: 'dimension' },
                { name: 'count', role: 'metric' },
              ],
              rows: [
                [at(1), 4, 10],
                [at(1), 1, 3],
                [at(5), 5, 2],
              ],
            }
          : {
              columns: [
                { name: 'bucket_start', role: 'bucket' },
                { name: 'count', role: 'metric' },
              ],
              rows: [
                [at(1), 13],
                [at(5), 2],
              ],
            },
      };
    }
    case 'top_n':
      return {
        meta: STATS_META,
        result: {
          columns: [
            { name: String(aggregation['field']), role: 'dimension' },
            { name: 'count', role: 'metric' },
          ],
          rows: [
            [4, 617],
            [null, 100],
          ],
        },
      };
    default:
      throw new Error(`테스트가 모르는 집계다: ${String(aggregation['kind'])}`);
  }
}

const COMPARE = {
  results_match: false,
  mismatch_reason: '행 수가 다르다: clickhouse 2, lucene 1',
  compare_mode: 'rows',
  engines: [
    { engine: 'clickhouse', status: 'ok', took_ms: 12, scanned_rows: 125_000, returned_rows: 2, truncated: false, from_rollup: null, problem: null },
    { engine: 'lucene', status: 'ok', took_ms: 5, scanned_rows: null, returned_rows: 1, truncated: false, from_rollup: null, problem: null },
  ],
  request_id: 'test-1',
};

/**
 * 기간 안에 로그가 있는 장비 유형(H8 응답 모양). 방화벽(1)과 사전에 없는 폐기 코드(2)만 있다 — DDoS(4)는 사전에 있지만 로그가 없다.
 */
const DEVICE_TYPES_PRESENT = {
  covered: { from: '2026-12-01T00:00:00Z', to: '2026-12-02T00:00:00Z' },
  registry: 'none',
  items: [
    { device_type: 1, name: 'NGFW', display_name: '방화벽', origin: 'builtin', event_count: 1300, device_count: 3, registered: null },
    { device_type: 2, name: null, display_name: null, origin: null, event_count: 5, device_count: 1, registered: null },
  ],
};

function defaultReply(request: Recorded): Reply {
  const { method, path, query, body } = request;
  if (method === 'GET' && path === '/api/v1/dictionaries') {
    return {
      body: {
        dictionaries: Object.keys(DICTIONARIES).map((name) => ({ name, version: 1, key_type: 'int64', entry_count: 2 })),
      },
    };
  }
  const dictionary = /^\/api\/v1\/dictionaries\/([a-z_]+)$/.exec(path);
  if (method === 'GET' && dictionary !== null) return { body: DICTIONARIES[dictionary[1] ?? ''] };
  if (method === 'GET' && path === '/api/v1/logs/fields') {
    const scoped = query.has('category') || query.has('module_id');
    return {
      body: { schema_version: 1, fields: scoped ? THREAT_FIELDS : ALL_FIELDS, page: { has_more: false, next_cursor: null } },
    };
  }
  if (method === 'GET' && path === '/api/v1/logs/presets') return { body: preset(query) };
  if (method === 'GET' && path === '/api/v1/logs/device-types') return { body: DEVICE_TYPES_PRESENT };
  if (method === 'POST' && path === '/api/v1/logs/search') {
    return { body: body?.['engine'] === 'lucene' ? LUCENE_SEARCH_RESPONSE : SEARCH_RESPONSE };
  }
  if (method === 'POST' && path === '/api/v1/stats/query') return { body: stats(body) };
  if (method === 'POST' && path === '/api/v1/query/compare') return { body: COMPARE };
  return undefined;
}

let requests: Recorded[] = [];

/** 경로별 응답을 꽂는다. 모르는 요청은 테스트를 실패시킨다 — 조용히 넘기지 않는다. */
function mockApi(override?: Override): void {
  requests = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
      const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://localhost');
      const request: Recorded = {
        method: init?.method ?? 'GET',
        path: url.pathname,
        query: url.searchParams,
        body: init?.body === undefined ? undefined : (JSON.parse(String(init.body)) as Record<string, unknown>),
      };
      requests.push(request);
      const reply = override?.(request) ?? defaultReply(request);
      if (reply === undefined) throw new Error(`테스트가 모르는 요청이다: ${request.method} ${url.pathname}`);
      const status = reply.status ?? 200;
      return new Response(JSON.stringify(reply.body), {
        status,
        headers: {
          'Content-Type': status >= 400 ? 'application/problem+json' : 'application/json',
          'X-Request-Id': 'test-1',
        },
      });
    }),
  );
}

const searches = (): Recorded[] => requests.filter((r) => r.path === '/api/v1/logs/search');
const statsOf = (kind: string): Recorded[] =>
  requests.filter((r) => r.path === '/api/v1/stats/query' && aggregationOf(r.body)['kind'] === kind);
const lastDsl = (): string => String(searches().at(-1)?.body?.['dsl'] ?? '');

/** 질의 막대 맨 앞의 범위 고르기 팝오버를 연다(J8). 이미 열려 있으면 그대로 둔다. */
async function openScope(): Promise<void> {
  const picker = screen.getByRole('button', { name: /^범위:/ });
  if (picker.getAttribute('aria-expanded') !== 'true') {
    await act(async () => {
      picker.click();
    });
  }
  // 사전이 와야 범위 트리가 그려진다.
  await waitFor(() => expect(screen.getByRole('button', { name: /방화벽/ })).toBeTruthy());
}

/** 접힌 필드 묶음(빈 필드·메타 필드)을 모두 편다. */
async function expandAllGroups(): Promise<void> {
  await act(async () => {
    for (const toggle of document.querySelectorAll<HTMLButtonElement>('.disc-fieldgroup__toggle[aria-expanded="false"]')) {
      toggle.click();
    }
  });
}

/** 필터 알약을 눌러 동작 메뉴를 열고 그 안의 동작을 누른다. */
async function pillAction(chips: HTMLElement, pill: string, action: string): Promise<void> {
  await act(async () => {
    within(chips).getByRole('button', { name: `${pill} 메뉴` }).click();
  });
  await act(async () => {
    within(chips).getByRole('button', { name: `${pill} ${action}` }).click();
  });
}

async function openPage(): Promise<void> {
  render(<SearchPage />);
  await waitFor(() => expect(screen.getByText('엔진 ClickHouse')).toBeTruthy());
  await openScope();
  // 범위 팝오버를 닫아 둔다(테스트마다 필요할 때 다시 연다).
  await act(async () => {
    screen.getByRole('button', { name: /^범위:/ }).click();
  });
}

beforeEach(() => {
  globalThis.history.replaceState(null, '', '#/search');
});

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('검색 화면 — 기본 동작 (J1에서 이어진 것)', () => {
  it('열면 바로 검색하고, 응답 시간·저장소 시간·스캔 행 수·엔진·건수를 결과 위에 보여준다', async () => {
    mockApi();
    await openPage();
    expect(screen.getByText('12 ms')).toBeTruthy();
    expect(screen.getByText('125,000')).toBeTruthy();
    // store_took_ms가 없으면 "—"다. 0으로 적지 않는다.
    expect(screen.getByTitle('엔진이 저장소 안의 실행 시간을 주지 않았다 (0이 아니다)').textContent).toContain('—');
    await waitFor(() => expect(screen.getByText('1,234')).toBeTruthy());
  });

  it('StrictMode(개발 모드의 마운트 두 번)에서도 결과를 그린다', async () => {
    mockApi();
    render(
      <StrictMode>
        <SearchPage />
      </StrictMode>,
    );
    await waitFor(() => expect(screen.getByText('엔진 ClickHouse')).toBeTruthy());
    await waitFor(() => expect(screen.getByText('1,234')).toBeTruthy());
    await waitFor(() => expect(screen.getByRole('button', { name: '검색' })).toBeTruthy());
  });

  it('Lucene을 고르면 스캔 행 수가 "모른다"로 나온다', async () => {
    // 엔진 고르기·비교는 측정 플래그에서만 보인다(J46, SS-D24).
    engineFlag.on = true;
    onTestFinished(() => {
      engineFlag.on = false;
    });
    mockApi();
    await openPage();
    await act(async () => {
      screen.getByRole('button', { name: 'Lucene' }).click();
    });
    await waitFor(() => expect(screen.getByText('엔진 Lucene')).toBeTruthy());
    expect(screen.getByTitle('엔진이 이 값을 모른다 (0이 아니다)').textContent).toContain('—');
    expect(searches().at(-1)?.body?.['engine']).toBe('lucene');
  });

  it('비교 모드는 두 엔진 결과와 일치 여부를 나란히 보여준다', async () => {
    // 엔진 고르기·비교는 측정 플래그에서만 보인다(J46, SS-D24).
    engineFlag.on = true;
    onTestFinished(() => {
      engineFlag.on = false;
    });
    mockApi();
    await openPage();
    await act(async () => {
      screen.getByRole('button', { name: '양쪽 비교' }).click();
    });
    await waitFor(() => expect(screen.getByText('결과 불일치')).toBeTruthy());
    expect(screen.getByText(/Lucene \(가장 빠름\)/)).toBeTruthy();
  });

  it('로그 값을 HTML로 해석하지 않는다 (표와 상세 패널 모두)', async () => {
    mockApi();
    const { container } = render(<SearchPage />);
    await waitFor(() => expect(screen.getByText('엔진 ClickHouse')).toBeTruthy());
    // 상세 패널을 연다. 적대적 signature·url이 그 행에 있다.
    const firstRow = container.querySelectorAll('.search-results tbody tr')[0] as HTMLElement;
    await act(async () => {
      fireEvent.click(firstRow);
    });
    const detail = screen.getByRole('complementary', { name: '로그 상세' });
    expect(within(detail).getByText('<img src=x onerror=alert(1)>')).toBeTruthy();
    expect(container.querySelector('img')).toBeNull();
    expect(container.querySelector('a[href^="javascript:"]')).toBeNull();
  });

  it('DSL 파싱 오류는 서버가 준 열 위치를 보낸 DSL 위에 그대로 찍는다', async () => {
    mockApi((request) =>
      request.path === '/api/v1/logs/search' && String(request.body?.['dsl'] ?? '').length > 0
        ? {
            status: 400,
            body: {
              type: 'urn:problem:data.query.dsl-parse-error',
              title: '검색 DSL을 해석할 수 없다',
              status: 400,
              detail: 'AND 뒤에 조건이 없다',
              errors: [{ reason: '조건이 와야 한다', column: 15 }],
            },
          }
        : undefined,
    );
    await openPage();
    fireEvent.change(screen.getByPlaceholderText('10.1.2.3 · example.com · alice — 또는 action = deny AND dst_port = 445'), {
      target: { value: 'action = deny AND' },
    });
    const run = await screen.findByRole('button', { name: '검색' });
    await act(async () => {
      run.click();
    });
    await waitFor(() => expect(screen.getByText('검색 DSL을 해석할 수 없다')).toBeTruthy());
    expect(screen.getByText(/15번째 열/)).toBeTruthy();
    // 보낸 DSL은 사용자 입력을 괄호로 감싼 것이다. 캐럿은 그 전문 위에 찍힌다.
    expect(lastDsl()).toBe('(action = deny AND)');
    expect(document.querySelector('.ds-problem__caret')?.textContent).toContain('(action = deny AND)');
  });

  it('예제 질의(Q1~Q12)를 실으면 그 IR을 그대로 보낸다', async () => {
    mockApi();
    await openPage();
    await act(async () => {
      screen.getByRole('button', { name: '예제 질의' }).click();
    });
    await act(async () => {
      screen.getByRole('button', { name: /^Q12 session-trace$/ }).click();
    });
    await waitFor(() => expect(searches().at(-1)?.body?.['ir']).toBeDefined());
    // 고르면 메뉴가 닫힌다. 다시 열면 다른 예제도 그대로 있다.
    expect(screen.getByText('q12-session-trace')).toBeTruthy();
    await act(async () => {
      screen.getByRole('button', { name: '예제 질의' }).click();
    });
    expect(screen.getByRole('button', { name: /^Q1 recent-logs$/ })).toBeTruthy();
  });
});

describe('검색 화면 — 범위 → 필드 → 값 → 칩 → 검색 → 히스토그램 → 상세 (J2)', () => {
  it('한 바퀴 돈다', async () => {
    mockApi();
    await openPage();

    // ① 범위: 질의 막대 맨 앞 범위 팝오버. 장비 유형 칩 옆 건수(현재 기간), 모듈 트리에서 IPS 모듈을 고른다.
    await openScope();
    expect(screen.getByRole('button', { name: /방화벽/ }).textContent).toContain('1,200');
    await act(async () => {
      screen.getByRole('button', { name: 'threat 펼치기' }).click();
    });
    await act(async () => {
      screen.getByRole('button', { name: /2201 IPS 로그/ }).click();
    });
    await waitFor(() => expect(lastDsl()).toBe('module_id = "2201"'));
    // 프리셋·필드 목록을 그 범위로 받는다.
    expect(requests.some((r) => r.path === '/api/v1/logs/presets' && r.query.get('module_id') === '2201')).toBe(true);
    expect(
      requests.some(
        (r) => r.path === '/api/v1/logs/fields' && r.query.get('module_id') === '2201' && !r.query.has('category'),
      ),
    ).toBe(true);

    // ② 필드 목록: 모듈 하나라 카테고리·장비 고유 필드가 목록에 들어오고, 설명이 툴팁이다.
    await expandAllGroups();
    await waitFor(() => expect(screen.getAllByRole('button', { name: 'ips_rule_no' }).length).toBeGreaterThan(0));
    expect(screen.getAllByRole('button', { name: 'signature' }).length).toBeGreaterThan(0);
    const severityField = screen.getAllByRole('button', { name: 'severity' })[0] as HTMLElement;
    expect(severityField.title).toContain('위험도');

    // ③ 값 팝오버: top_n → 사전 라벨과 비율. 값 없음(null)은 "—"다. 위험도는 사전의 영문 라벨 대신 한국어 표(api-client severity.ts, J41).
    await act(async () => {
      severityField.click();
    });
    const popover = await screen.findByRole('dialog', { name: 'severity 값 분포' });
    await waitFor(() => expect(within(popover).getByText('높음')).toBeTruthy());
    expect(within(popover).getByText('50.0%')).toBeTruthy(); // 617 / 1234
    expect(statsOf('top_n').at(-1)?.body?.['dsl']).toBe('module_id = "2201"');

    // ④ 칩: 포함 → 질의에 AND로 붙는다. 제외로 뒤집고, 끄고, 지운다.
    await act(async () => {
      within(popover).getAllByRole('button', { name: 'severity 포함' })[0]?.click();
    });
    await waitFor(() => expect(lastDsl()).toBe('module_id = "2201" AND severity = "4"'));
    const chips = screen.getByLabelText('조건 칩');
    expect(within(chips).getByText('severity: 높음')).toBeTruthy();
    await pillAction(chips, 'severity: 높음', '제외로 뒤집기');
    await waitFor(() => expect(lastDsl()).toBe('module_id = "2201" AND NOT severity = "4"'));
    await pillAction(chips, 'NOT severity: 높음', '끄기');
    await waitFor(() => expect(lastDsl()).toBe('module_id = "2201"'));

    // ⑤ 히스토그램: 프리셋 분할(severity), 빈 버킷은 0으로 채워 막대가 기간 전체에 있다.
    await waitFor(() => expect(statsOf('time_series').some((r) => {
      const groupBy = aggregationOf(r.body)['group_by'];
      return Array.isArray(groupBy) && groupBy[0] === 'severity';
    })).toBe(true));
    const bars = await screen.findAllByTestId('histogram-bar');
    expect(bars.length).toBeGreaterThanOrEqual(60);
    // 막대를 누르면 그 구간으로 좁힌다(1분).
    await act(async () => {
      fireEvent.mouseDown(bars[1] as Element);
      fireEvent.mouseUp(bars[1] as Element);
    });
    await waitFor(() => {
      const range = searches().at(-1)?.body?.['time_range'] as { from: string; to: string };
      expect(Date.parse(range.to) - Date.parse(range.from)).toBeLessThanOrEqual(60_000);
    });

    // ⑥ 상세: 행을 누르면 공통 → 카테고리 → 장비 고유 → 원본.
    const row = document.querySelectorAll('.search-results tbody tr')[1] as HTMLElement;
    await act(async () => {
      fireEvent.click(row);
    });
    const detail = screen.getByRole('complementary', { name: '로그 상세' });
    expect(within(detail).getByText('공통')).toBeTruthy();
    expect(within(detail).getByText('원본 (raw)')).toBeTruthy();
    // signature가 null인 행이다. "—"로 그리고 0이나 빈칸으로 두지 않는다.
    expect(within(detail).getAllByTitle('값이 없다 (0이나 빈 문자열과 다르다)').length).toBeGreaterThan(0);
  });

  it('상태를 URL에 담고, 그 URL로 열면 같은 상태로 검색한다', async () => {
    mockApi();
    await openPage();
    await openScope();
    await act(async () => {
      screen.getByRole('button', { name: /방화벽/ }).click();
    });
    await waitFor(() => expect(lastDsl()).toBe('device_type = "1"'));
    const hash = globalThis.location.hash;
    expect(hash.startsWith('#/search?s=')).toBe(true);

    // 새로고침을 흉내 낸다: 화면을 내렸다가 같은 URL로 다시 연다.
    document.body.innerHTML = '';
    mockApi();
    render(<SearchPage />);
    await waitFor(() => expect(lastDsl()).toBe('device_type = "1"'));
  });

  it('스캔 상한 거절이면 "범위나 기간을 좁히세요"를 보여준다', async () => {
    mockApi((request) =>
      request.path === '/api/v1/stats/query' && aggregationOf(request.body)['kind'] === 'top_n'
        ? {
            status: 422,
            body: {
              type: 'urn:problem:data.query.limit-exceeded',
              title: '실행 상한을 넘었다',
              status: 422,
              detail: '스캔 행 수 상한(50000000)을 넘는다',
            },
          }
        : undefined,
    );
    await openPage();
    await act(async () => {
      (screen.getAllByRole('button', { name: 'src_ip' })[0] as HTMLElement).click();
    });
    await waitFor(() => expect(screen.getByText('범위나 기간을 좁히세요.')).toBeTruthy());
  });

  it('aggregatable=false 필드는 집계를 요청하지 않고 이유를 보여준다', async () => {
    mockApi();
    await openPage();
    await openScope();
    await act(async () => {
      screen.getByRole('button', { name: 'threat 펼치기' }).click();
    });
    await act(async () => {
      screen.getByRole('button', { name: /2201 IPS 로그/ }).click();
    });
    await waitFor(() => expect(lastDsl()).toBe('module_id = "2201"'));
    await expandAllGroups();
    const before = statsOf('top_n').length;
    await act(async () => {
      (await screen.findAllByRole('button', { name: 'ips_rule_no' }))[0]?.click();
    });
    expect(screen.getByText(/aggregatable=false/)).toBeTruthy();
    expect(statsOf('top_n').length).toBe(before);
  });

  it('같은 조건에서 같은 필드를 다시 눌러도 다시 집계하지 않는다', async () => {
    mockApi();
    await openPage();
    const field = (): HTMLElement => screen.getAllByRole('button', { name: 'action' })[0] as HTMLElement;
    await act(async () => field().click());
    await waitFor(() => expect(statsOf('top_n')).toHaveLength(1));
    await act(async () => field().click()); // 닫기
    await act(async () => field().click()); // 다시 열기
    expect(statsOf('top_n')).toHaveLength(1);
  });

  it('실행 중에 취소할 수 있다', async () => {
    let release: () => void = () => {};
    mockApi();
    const stubbed = globalThis.fetch;
    vi.stubGlobal(
      'fetch',
      vi.fn((input: string | URL | Request, init?: RequestInit) => {
        const path = new URL(String(input), 'http://localhost').pathname;
        if (path !== '/api/v1/logs/search') return stubbed(input, init);
        // 끝나지 않는 검색. 중단 신호가 오면 AbortError로 끝난다.
        return new Promise<Response>((_resolve, reject) => {
          release = () => reject(new DOMException('aborted', 'AbortError'));
          init?.signal?.addEventListener('abort', () => release());
        });
      }),
    );
    render(<SearchPage />);
    const cancel = await screen.findByRole('button', { name: '취소' });
    await act(async () => cancel.click());
    expect(screen.getByText(/실행을 취소했다/)).toBeTruthy();
  });
});

describe('검색 화면 — J4 (공유 기간·키보드·severity 띠)', () => {
  it('URL에 상태가 없으면 다른 화면이 고른 기간·범위로 시작한다 (P1)', async () => {
    const shared = { from: '2026-12-01T00:00:00.000Z', to: '2026-12-01T06:00:00.000Z', field: 'event_time' } as const;
    writeContext({ timeRange: shared, scope: { ...EMPTY_SCOPE, deviceTypes: [1] } });
    mockApi();
    // 범위가 이미 골라져 있어 범위 칩과 범위 단추가 같은 이름이다. openPage 대신 검색 요청을 기다린다.
    render(<SearchPage />);
    await waitFor(() => expect(searches().length).toBeGreaterThan(0));
    expect(searches().at(-1)?.body?.['time_range']).toEqual(shared);
    expect(lastDsl()).toContain('device_type = "1"');
  });

  it('검색 상태가 바뀌면 기간·범위를 공유 컨텍스트에 적는다', async () => {
    mockApi();
    await openPage();
    await openScope();
    await act(async () => {
      screen.getByRole('button', { name: /방화벽/ }).click();
    });
    await waitFor(() => expect(readContext()?.scope.deviceTypes).toEqual([1]));
  });

  it('/ 키로 DSL 칸에 들어가고, Esc로 행 상세를 닫는다', async () => {
    mockApi();
    await openPage();
    fireEvent.keyDown(document.body, { key: '/' });
    expect(document.activeElement?.tagName).toBe('TEXTAREA');

    await waitFor(() => expect(document.querySelector('.search-results tbody tr')).not.toBeNull());
    await act(async () => {
      (document.querySelector('.search-results tbody tr') as HTMLElement).click();
    });
    await waitFor(() => expect(document.querySelector('.search-detail')).not.toBeNull());
    (document.activeElement as HTMLElement | null)?.blur();
    await act(async () => {
      fireEvent.keyDown(document.body, { key: 'Escape' });
    });
    expect(document.querySelector('.search-detail')).toBeNull();
  });

  it('severity가 있는 행은 색 띠 클래스를 단다 (배지가 기호·라벨을 함께 그린다)', () => {
    expect(resultRowClass(5, false)).toBe('search-results__row--sev-critical');
    expect(resultRowClass(3, true)).toBe('search-results__row--sev-warning search-results__row--selected');
    expect(resultRowClass(undefined, false)).toBeUndefined();
  });
});

describe('검색 화면 — J8 (Discover 방식: 정렬·밀도·플라이아웃·필터 추가·표본)', () => {
  it('열 머리 메뉴로 정렬하면 서버 sort로 보내고 URL에 남긴다', async () => {
    mockApi();
    await openPage();
    await act(async () => {
      screen.getByRole('button', { name: 'src_ip 열 메뉴' }).click();
    });
    await act(async () => {
      screen.getByRole('button', { name: '오름차순 정렬' }).click();
    });
    await waitFor(() => expect(searches().at(-1)?.body?.['sort']).toEqual([{ field: 'src_ip', order: 'asc' }]));
    expect(parseState(hashQuery(globalThis.location.hash))?.sort).toEqual({ field: 'src_ip', order: 'asc' });
    // 정렬만 바꾸면 건수는 다시 세지 않는다(같은 조건).
    expect(statsOf('count')).toHaveLength(1);
  });

  it('결과 표의 열은 왼쪽 필드 목록과 한 상태다: 표에서 끄면 왼쪽에서도 빠지고, 왼쪽에서 넣으면 표에 생긴다. 거르기·묶기는 없다 (2026-12-29)', async () => {
    mockApi();
    await openPage();
    const results = screen.getByRole('table', { name: '검색 결과' });
    const heads = (): string[] => within(results).getAllByRole('columnheader').map((head) => (head.textContent ?? '').replace(/[⋮▲▼]/g, ''));
    expect(heads()).toEqual(['event_time', 'device_type', 'src_ip', 'action']);
    expect(screen.getAllByRole('button', { name: 'src_ip 컬럼 빼기' }).length).toBeGreaterThan(0);
    await act(async () => {
      screen.getByRole('button', { name: 'src_ip 열 메뉴' }).click();
    });
    const menu = within(screen.getByRole('dialog', { name: 'src_ip 열 메뉴' }));
    // 쓸 수 있는 것만: 정렬 · 옮기기 · 고정 · 열 보이기. 거르기·묶기는 검색 조건이 한다.
    expect(menu.queryByRole('button', { name: '이 열로 묶기' })).toBeNull();
    expect(menu.queryByText('거르기')).toBeNull();
    expect(menu.getByText('열 더하기는 왼쪽 필드 목록에서')).toBeTruthy();
    await act(async () => {
      menu.getByRole('button', { name: '앞으로 옮기기' }).click();
    });
    expect(heads()).toEqual(['event_time', 'src_ip', 'device_type', 'action']);
    await act(async () => {
      menu.getByLabelText('src_ip').click();
    });
    expect(heads()).toEqual(['event_time', 'device_type', 'action']);
    // 왼쪽 "선택한 필드"에서도 빠졌다 — 같은 상태다.
    expect(screen.queryAllByRole('button', { name: 'src_ip 컬럼 빼기' })).toHaveLength(0);
    await act(async () => {
      (screen.getAllByRole('button', { name: 'src_ip 컬럼 넣기' })[0] as HTMLElement).click();
    });
    expect(heads()).toEqual(['event_time', 'device_type', 'action', 'src_ip']);
    // 너비 손잡이가 있다(다른 표와 같다).
    expect(within(results).getByRole('separator', { name: 'src_ip 열 너비 조절' })).toBeTruthy();
  });

  it('행 밀도를 바꾸면 표 클래스가 바뀐다', async () => {
    mockApi();
    await openPage();
    await act(async () => {
      screen.getByRole('button', { name: '표시' }).click();
    });
    await act(async () => {
      screen.getByRole('button', { name: '촘촘' }).click();
    });
    expect(document.querySelector('.search-results')?.classList.contains('disc-grid--compact')).toBe(true);
  });

  it('문서 플라이아웃은 표·JSON 탭과 앞뒤 문서 이동이 있다', async () => {
    mockApi();
    await openPage();
    // 펼치기 단추 칸은 없앴다(2026-12-29 — 다른 목록 표처럼 행을 누르면 옆 패널이 열린다).
    const results = screen.getByRole('table', { name: '검색 결과' });
    await act(async () => {
      (within(results).getAllByRole('row')[1] as HTMLElement).click();
    });
    const detail = screen.getByRole('complementary', { name: '로그 상세' });
    expect(within(detail).getByText(/^1 \//)).toBeTruthy();
    await act(async () => {
      within(detail).getByRole('button', { name: '다음 문서' }).click();
    });
    expect(within(detail).getByText(/^2 \//)).toBeTruthy();
    await act(async () => {
      within(detail).getByRole('tab', { name: 'JSON' }).click();
    });
    const json = detail.querySelector('pre.ds-json')?.textContent ?? '';
    expect(JSON.parse(json)).toHaveProperty('fields');
  });

  it('필터 추가로 필드·연산자·값을 적어 알약을 만든다 (숫자 필드는 숫자로)', async () => {
    mockApi();
    await openPage();
    await act(async () => {
      screen.getByRole('button', { name: '필터 추가' }).click();
    });
    const dialog = screen.getByRole('dialog', { name: '필터 추가' });
    fireEvent.change(within(dialog).getByLabelText('필드'), { target: { value: 'dst_port' } });
    fireEvent.change(within(dialog).getByLabelText('연산자'), { target: { value: 'not' } });
    fireEvent.change(within(dialog).getByLabelText('값'), { target: { value: '445' } });
    await act(async () => {
      within(dialog).getByRole('button', { name: '추가' }).click();
    });
    await waitFor(() => expect(lastDsl()).toBe('NOT dst_port = "445"'));
    expect(within(screen.getByLabelText('조건 칩')).getByText('dst_port: 445')).toBeTruthy();
  });

  it('서버가 집계할 수 없는 필드는 받은 페이지에서 센다고 밝힌다', async () => {
    mockApi();
    await openPage();
    await openScope();
    await act(async () => {
      screen.getByRole('button', { name: 'threat 펼치기' }).click();
    });
    await act(async () => {
      screen.getByRole('button', { name: /2201 IPS 로그/ }).click();
    });
    await waitFor(() => expect(lastDsl()).toBe('module_id = "2201"'));
    await expandAllGroups();
    await act(async () => {
      (await screen.findAllByRole('button', { name: 'ips_rule_no' }))[0]?.click();
    });
    const popover = screen.getByRole('dialog', { name: 'ips_rule_no 값 분포' });
    expect(within(popover).getByText(/^이 페이지 \d+건 기준$/)).toBeTruthy();
  });
});

describe('검색 탭 (J8 범위 추가 2026-12-06)', () => {
  const PLACEHOLDER = '10.1.2.3 · example.com · alice — 또는 action = deny AND dst_port = 445';
  /** 보이는 탭 패널(숨은 패널은 역할 검색에서 빠진다). */
  const panel = (): HTMLElement => screen.getByRole('tabpanel');
  const tabs = (): HTMLElement[] => screen.getAllByRole('tab');
  const dslValue = (): string => (within(panel()).getByPlaceholderText(PLACEHOLDER) as HTMLTextAreaElement).value;
  async function newTab(): Promise<void> {
    await act(async () => {
      fireEvent.keyDown(document.body, { altKey: true, code: 'KeyT' });
    });
  }
  async function runDsl(dsl: string): Promise<void> {
    fireEvent.change(within(panel()).getByPlaceholderText(PLACEHOLDER), { target: { value: dsl } });
    await act(async () => {
      within(panel()).getByRole('button', { name: '검색' }).click();
    });
    await waitFor(() => expect(lastDsl()).toBe(`(${dsl})`));
  }

  it('탭마다 검색 상태가 따로이고, 결과가 있는 탭으로 돌아오면 다시 검색하지 않는다', async () => {
    mockApi();
    await openPage();
    await runDsl('action = deny');
    await newTab();
    await waitFor(() => expect(tabs()).toHaveLength(2));
    await waitFor(() => expect(lastDsl()).toBe(''));
    expect(dslValue()).toBe('');
    expect(tabs()[0]?.getAttribute('aria-label')).toContain('action:deny');

    const before = searches().length;
    await act(async () => {
      tabs()[0]?.click();
    });
    expect(tabs()[0]?.getAttribute('aria-selected')).toBe('true');
    expect(dslValue()).toBe('action = deny');
    expect(searches().length).toBe(before);
  });

  it('결과는 최근에 본 5개 탭만 들고, 밀려난 탭은 다시 열 때 다시 검색한다', async () => {
    mockApi();
    await openPage();
    for (let at = 0; at < 5; at += 1) await newTab();
    await waitFor(() => expect(tabs()).toHaveLength(6));
    expect(document.querySelectorAll('[role="tabpanel"]')).toHaveLength(5);
    const before = searches().length;
    await act(async () => {
      tabs()[0]?.click();
    });
    await waitFor(() => expect(searches().length).toBe(before + 1));
  });

  it('탭을 닫으면 그 탭의 진행 중 검색을 끊는다', async () => {
    mockApi();
    await openPage();
    const signals: AbortSignal[] = [];
    const stubbed = globalThis.fetch;
    vi.stubGlobal(
      'fetch',
      vi.fn((input: string | URL | Request, init?: RequestInit) => {
        const path = new URL(String(input), 'http://localhost').pathname;
        if (path !== '/api/v1/logs/search') return stubbed(input, init);
        if (init?.signal != null) signals.push(init.signal);
        // 끝나지 않는 검색. 끊기면 AbortError.
        return new Promise<Response>((_resolve, reject) => {
          init?.signal?.addEventListener('abort', () => reject(new DOMException('aborted', 'AbortError')));
        });
      }),
    );
    await newTab();
    await waitFor(() => expect(tabs()[1]?.getAttribute('aria-label')).toMatch(/검색 중/));
    expect(signals.length).toBeGreaterThan(0);
    await act(async () => {
      (screen.getAllByRole('button', { name: /탭 닫기$/ })[1] as HTMLElement).click();
    });
    expect(tabs()).toHaveLength(1);
    expect(signals.every((signal) => signal.aborted)).toBe(true);
  });

  it('탭(결과 없이)을 저장해 다시 열면 그대로 돌아오고, 다른 링크는 새 탭으로 더한다', async () => {
    mockApi();
    await openPage();
    await newTab();
    await waitFor(() => expect(tabs()).toHaveLength(2));
    await runDsl('src_ip = "192.0.2.1"');

    // 다른 화면에 갔다가 메뉴로 돌아온다(해시에 상태 없음).
    cleanup();
    globalThis.history.replaceState(null, '', '#/search');
    mockApi();
    render(<SearchPage />);
    await waitFor(() => expect(tabs()).toHaveLength(2));
    expect(tabs()[1]?.getAttribute('aria-selected')).toBe('true');
    expect(dslValue()).toBe('src_ip = "192.0.2.1"');

    // 남이 보낸 링크로 연다: 사용자의 탭을 덮지 않고 새 탭으로.
    cleanup();
    const link = serializeState({ ...defaultState({ from: '2026-12-01T00:00:00.000Z', to: '2026-12-01T01:00:00.000Z' }), dsl: 'action = drop' });
    globalThis.history.replaceState(null, '', `#/search?${link}`);
    mockApi();
    render(<SearchPage />);
    await waitFor(() => expect(tabs()).toHaveLength(3));
    expect(tabs()[2]?.getAttribute('aria-selected')).toBe('true');
    expect(dslValue()).toBe('action = drop');
  });

  it('뒤로·앞으로 가기로 이미 열린 검색 주소가 오면 그 탭으로 바꾸고 탭을 복제하지 않는다', async () => {
    mockApi();
    await openPage();
    await newTab();
    await waitFor(() => expect(tabs()).toHaveLength(2));
    await runDsl('src_ip = "192.0.2.1"');
    const second = globalThis.location.hash;
    await act(async () => {
      (tabs()[0] as HTMLElement).click();
    });
    await waitFor(() => expect(globalThis.location.hash).not.toBe(second));
    const first = globalThis.location.hash;
    for (const [hash, at] of [
      [second, 1],
      [first, 0],
      [second, 1],
      [first, 0],
    ] as const) {
      await act(async () => {
        globalThis.location.hash = hash;
        await new Promise((resolve) => setTimeout(resolve, 0));
      });
      await waitFor(() => expect(tabs()[at]?.getAttribute('aria-selected')).toBe('true'));
      expect(tabs()).toHaveLength(2);
    }
  });

  it(`탭은 ${MAX_TABS}개까지 열고, 넘으면 알린다`, async () => {
    // 저장된 탭 20개로 시작한다(하나씩 여는 것보다 빠르고, 저장에서 돌아오는 길도 함께 본다).
    let seeded = singleTabModel(createTab(defaultState(resolveQuickRange(3600, 'event_time'))));
    for (let at = 1; at < MAX_TABS; at += 1) {
      seeded = addTab(seeded, createTab({ ...defaultState(resolveQuickRange(3600, 'event_time')), dsl: `n = ${at}` })).model;
    }
    saveTabs(seeded);
    mockApi();
    render(<SearchPage />);
    await waitFor(() => expect(tabs()).toHaveLength(MAX_TABS));
    // 저장에서 돌아온 직후에는 지금 탭만 검색한다(저장된 탭 20개가 한꺼번에 질의하지 않는다).
    expect(document.querySelectorAll('[role="tabpanel"]')).toHaveLength(1);
    expect(searches()).toHaveLength(1);
    expect((screen.getByRole('button', { name: '새 검색 탭' }) as HTMLButtonElement).disabled).toBe(true);
    await newTab();
    expect(tabs()).toHaveLength(MAX_TABS);
    expect(screen.getByText(new RegExp(`탭은 ${MAX_TABS}개까지 열 수 있다`)).getAttribute("role")).toBe("status");
  });

  it('탭 메뉴로 복제·이름 바꾸기, Alt+W로 닫는다', async () => {
    mockApi();
    await openPage();
    await act(async () => {
      (screen.getAllByRole('button', { name: /탭 메뉴$/ })[0] as HTMLElement).click();
    });
    await act(async () => {
      screen.getByRole('button', { name: '복제' }).click();
    });
    expect(tabs()).toHaveLength(2);
    fireEvent.doubleClick(tabs()[1] as HTMLElement);
    const input = screen.getByLabelText('탭 이름');
    fireEvent.change(input, { target: { value: '야간 차단' } });
    fireEvent.keyDown(input, { key: 'Enter' });
    await waitFor(() => expect(tabs()[1]?.getAttribute('aria-label')).toBe('야간 차단'));
    await act(async () => {
      fireEvent.keyDown(document.body, { altKey: true, code: 'KeyW' });
    });
    expect(tabs()).toHaveLength(1);
  });
});

describe('검색 기간 — 상대 기간·공유 링크 (J8 결정 2026-12-06)', () => {
  const tabs = (): HTMLElement[] => screen.getAllByRole('tab');
  const sentRange = (): { from: string; to: string } =>
    searches().at(-1)?.body?.['time_range'] as { from: string; to: string };

  it('상대 기간은 URL·저장에 rel로만 남고, 읽을 때·새로 고칠 때 지금 기준으로 다시 푼다', () => {
    const old = { from: '2026-01-01T00:00:00.000Z', to: '2026-01-01T01:00:00.000Z', field: 'event_time' } as const;
    const relative = { ...defaultState(old), relative: 3600 };
    const query = serializeState(relative);
    expect(decodeURIComponent(query)).toContain('"rel":3600');
    expect(decodeURIComponent(query)).not.toContain('2026-01-01');
    const parsed = parseState(query);
    expect(parsed?.relative).toBe(3600);
    expect(Math.abs(Date.parse(parsed?.timeRange.to ?? '') - Date.now())).toBeLessThan(60_000);
    expect(Date.parse(parsed?.timeRange.to ?? '') - Date.parse(parsed?.timeRange.from ?? '')).toBe(3_600_000);
    // 절대 기간은 그대로 남는다.
    expect(parseState(serializeState(defaultState(old)))?.timeRange.from).toBe(old.from);
  });

  it('저장된 상대 기간 탭을 열면 옛 시각이 아니라 지금 기준으로 검색하고, 검색(새로 고침)도 다시 푼다', async () => {
    const stale = { from: '2026-01-01T00:00:00.000Z', to: '2026-01-01T01:00:00.000Z', field: 'event_time' } as const;
    saveTabs(singleTabModel(createTab({ ...defaultState(stale), relative: 3600 })));
    mockApi();
    render(<SearchPage />);
    await waitFor(() => expect(searches().length).toBeGreaterThan(0));
    const first = sentRange();
    expect(Math.abs(Date.parse(first.to) - Date.now())).toBeLessThan(60_000);
    expect(tabs()[0]?.getAttribute('aria-label')).toContain('최근 1시간');

    await new Promise((resolve) => setTimeout(resolve, 5));
    // 문서 검색이 끝나 실행 단추가 "검색"으로 돌아올 때까지 기다린다. 뒤따르는 건수·히스토그램이 아직 돌아도 단추는 "검색"이어야 한다(J13).
    const run = await within(screen.getByRole('tabpanel')).findByRole('button', { name: '검색' });
    const before = searches().length;
    await act(async () => {
      run.click();
    });
    // 누르면 반드시 새 검색이 나가고(취소로 바뀌어 있지 않다), 상대 기간을 지금 기준으로 다시 푼다.
    await waitFor(() => expect(searches().length).toBeGreaterThan(before));
    await waitFor(() => expect(Date.parse(sentRange().to)).toBeGreaterThan(Date.parse(first.to)));
  });

  it('공유는 기간을 절대 시각으로 굳힌 링크를 만들고, 그 링크는 받는 쪽에서 새 탭(절대 기간)으로 열린다', async () => {
    mockApi();
    await openPage();
    const used = sentRange();
    await act(async () => {
      screen.getByRole('button', { name: '공유' }).click();
    });
    const link = (screen.getByLabelText('기간을 고정한 공유 링크') as HTMLInputElement).value;
    const hash = link.slice(link.indexOf('#'));
    const frozen = parseState(hashQuery(hash));
    expect(frozen?.relative).toBeNull();
    expect(frozen?.timeRange.from).toBe(used.from);
    expect(frozen?.timeRange.to).toBe(used.to);

    // 받는 사람(이미 탭이 있는 사람)이 링크를 연다: 탭을 덮지 않고 새 탭, 굳힌 기간 그대로 검색한다.
    cleanup();
    globalThis.history.replaceState(null, '', hash);
    mockApi();
    render(<SearchPage />);
    await waitFor(() => expect(tabs()).toHaveLength(2));
    expect(tabs()[1]?.getAttribute('aria-selected')).toBe('true');
    expect(tabs()[1]?.getAttribute('aria-label')).not.toContain('최근');
    await waitFor(() => expect(sentRange()).toEqual({ ...used, field: 'event_time' }));
  });
});

describe('J9 — 장비 유형 필터: 기간 안에 로그가 있는 유형만', () => {
  it('요약에 있는 유형만 칩으로 보이고(사전에 있어도 로그가 없으면 숨김), 폐기 코드는 "(삭제된 유형)"으로 보인다', async () => {
    mockApi();
    await openPage();
    await openScope();
    const group = within(screen.getByRole('group', { name: '장비 유형' }));
    expect(group.getByRole('button', { name: /방화벽/ })).toBeTruthy();
    expect(group.queryByRole('button', { name: /DDoS/ })).toBeNull();
    expect(group.getByRole('button', { name: /\(삭제된 유형\) 2/ })).toBeTruthy();
    // 건수는 범위 트리(지금 기간 정확히)가 있으면 그 값 — 방화벽 700 + 500.
    expect(group.getByRole('button', { name: /방화벽/ }).textContent).toContain('1,200');
    // 요청은 기간(from·to)을 싣는다.
    const call = requests.find((r) => r.path === '/api/v1/logs/device-types');
    expect(call?.query.get('from')).not.toBeNull();
    expect(call?.query.get('to')).not.toBeNull();
  });

  it('고른 유형이 기간 안에 로그가 없어도 칩을 남겨 풀 수 있고, 범위 건수가 없으면 요약 건수를 ≈로 쓴다', () => {
    const dictionary = DICTIONARIES['device_type'] as Dictionary;
    const presence = DEVICE_TYPES_PRESENT as DeviceTypePresenceResponse;
    const chips = deviceTypeChips({ presence, presenceLoading: false, presenceFailed: false, dictionary, counts: null, selected: [4] });
    expect(chips.source).toBe('presence');
    expect(chips.chips.map((chip) => [chip.code, chip.label, chip.count, chip.approximate, chip.present])).toEqual([
      [1, '방화벽', 1300, true, true],
      [2, '(삭제된 유형) 2', 5, true, true],
      [4, 'DDoS 방어', 0, false, false],
    ]);
    expect(chips.chips[0]?.title).toMatch(/장비 3대/);
    // 0 = 미분류(OTHER).
    const other = deviceTypeChips({
      presence: { ...presence, items: [{ device_type: 0, name: 'OTHER', display_name: null, origin: null, event_count: 9, device_count: null, registered: null }] },
      presenceLoading: false,
      presenceFailed: false,
      dictionary,
      counts: null,
      selected: [],
    });
    expect(other.chips.map((chip) => chip.label)).toEqual([OTHER_LABEL]);
    // 받는 중에는 고른 칩만 남긴다.
    expect(
      deviceTypeChips({ presence: null, presenceLoading: true, presenceFailed: false, dictionary, counts: null, selected: [1] }).chips.map(
        (chip) => chip.code,
      ),
    ).toEqual([1]);
  });

  it('기간을 바꾸면 로그 있는 유형을 다시 받는다', async () => {
    mockApi();
    await openPage();
    await waitFor(() => expect(requests.filter((r) => r.path === '/api/v1/logs/device-types')).toHaveLength(1));
    const first = requests.find((r) => r.path === '/api/v1/logs/device-types');
    await openScope();
    await act(async () => {
      within(screen.getByRole('group', { name: '장비 유형' })).getByRole('button', { name: /방화벽/ }).click();
    });
    // 범위만 바꾸면(기간 그대로) 다시 받지 않는다.
    await waitFor(() => expect(lastDsl()).toBe('device_type = "1"'));
    expect(requests.filter((r) => r.path === '/api/v1/logs/device-types')).toHaveLength(1);
    expect(first?.query.get('from')).toMatch(/^\d{4}-/);
  });

  it('요약 요청이 실패하면 사전의 모든 유형으로 돌아가고 그렇다고 알린다', async () => {
    mockApi((request) =>
      request.path === '/api/v1/logs/device-types'
        ? { status: 503, body: { type: 'urn:problem:common.unavailable', title: '엔진 없음', status: 503 } }
        : undefined,
    );
    await openPage();
    await openScope();
    const group = within(screen.getByRole('group', { name: '장비 유형' }));
    await waitFor(() => expect(group.getByRole('button', { name: /DDoS/ })).toBeTruthy());
    expect(screen.getByText(/사전의 모든 유형을 보인다/)).toBeTruthy();
  });
});

describe('J13 — 실행 단추는 문서 검색이 끝나면 "검색"으로 남는다', () => {
  it('히스토그램이 아직 도는 동안에도 단추는 "취소"로 바뀌지 않고, 누르면 다시 검색한다', async () => {
    // 히스토그램 응답을 붙잡아 둔다(풀지 않는다) — 문서 검색은 끝났고 따라오는 요청만 도는 상태.
    mockApi();
    const answer = globalThis.fetch;
    vi.stubGlobal(
      'fetch',
      vi.fn((input: string | URL | Request, init?: RequestInit) => {
        const body = init?.body === undefined ? undefined : (JSON.parse(String(init.body)) as Record<string, unknown>);
        if (String(input).includes('/api/v1/stats/query') && aggregationOf(body)['kind'] === 'time_series') {
          return new Promise<Response>(() => undefined);
        }
        return answer(input, init);
      }),
    );
    await openPage();
    const panel = within(screen.getByRole('tabpanel'));
    const run = await panel.findByRole('button', { name: '검색' });
    expect(panel.queryByRole('button', { name: '취소' })).toBeNull();
    const before = searches().length;
    await act(async () => {
      run.click();
    });
    await waitFor(() => expect(searches().length).toBeGreaterThan(before));
  });
});

// --- J42: 문법 없이 쓰는 검색 — 자동완성·맨 값 알약·검색 기록(최근·저장)·진행 표시·옆 패널 앞뒤 로그·크기 어림 ---

const READONLY_SESSION = {
  expires_at: '2026-12-31T00:00:00Z',
  kiosk: false,
  must_change_password: false,
  permissions: ['view'],
  user: { id: 'u-read', login_id: 'reader', display_name: '읽기 관리자', kind: 'readonly' },
};

const SAVED = {
  id: '0f8fad5b-d9cb-469f-a165-70867728950e',
  name: '차단 많은 출발지',
  visibility: 'shared',
  dsl: 'action = deny',
  time: { relative_seconds: 86_400 },
  columns: null,
  view_state: null,
  owner: { user_id: 'u-admin', display_name: '관리자' },
  mine: false,
  created_at: '2026-12-24T00:00:00Z',
  updated_at: '2026-12-24T00:00:00Z',
};

function j42Reply(request: Recorded): Reply {
  if (request.method === 'GET' && request.path === '/api/v1/session') return { body: READONLY_SESSION };
  if (request.method === 'GET' && request.path === '/api/v1/logs/saved-searches') return { body: { items: [SAVED] } };
  if (request.method === 'POST' && request.path === '/api/v1/logs/saved-searches') {
    return { status: 201, body: { ...SAVED, id: '1b4e28ba-2fa1-11d2-883f-0016d3cca427', name: String(request.body?.['name']), visibility: request.body?.['visibility'], mine: true } };
  }
  if (request.method === 'POST' && request.path === '/api/v1/logs/suggest') {
    return {
      body: {
        field: request.body?.['field'],
        values: [
          { value: 'deny', count: 812 },
          { value: 'drop', count: 40 },
        ],
        complete: true,
        reason: null,
        covered: { from: '2026-12-01T00:00:00Z', to: '2026-12-02T00:00:00Z' },
        from_rollup: false,
      },
    };
  }
  if (request.method === 'POST' && request.path === '/api/v1/query/parse') {
    const dsl = String(request.body?.['dsl'] ?? '');
    return {
      body: {
        filter: null,
        bare_values: dsl.startsWith('10.1.2.3')
          ? [{ value: '10.1.2.3', shape: 'ipv4', line: 1, column: 1, length: 8, fields: ['src_ip', 'dst_ip'] }]
          : [],
      },
    };
  }
  if (request.method === 'POST' && request.path === '/api/v1/logs/export/estimate') {
    return { body: { estimated_bytes: 5 * 1024 * 1024, limit_bytes: 1024 * 1024 * 1024, exceeds_limit: false, range_clamped: false } };
  }
  return undefined;
}

describe('J42 검색 편의', () => {
  const input = (): HTMLTextAreaElement =>
    screen.getByPlaceholderText('10.1.2.3 · example.com · alice — 또는 action = deny AND dst_port = 445') as HTMLTextAreaElement;

  it('필드 이름을 치면 후보가 뜨고 Tab으로 "필드 = "까지 넣는다', async () => {
    mockApi(j42Reply);
    await openPage();
    await act(async () => {
      input().focus();
      fireEvent.change(input(), { target: { value: 'sig' } });
    });
    const list = screen.getByRole('listbox', { name: '필드 이름 후보' });
    expect(within(list).getByText('signature')).toBeTruthy();
    await act(async () => {
      fireEvent.keyDown(input(), { key: 'Tab' });
    });
    expect(input().value).toBe('signature = ');
    // 칸을 떠나면 목록을 닫는다 — 결과·필터를 가리지 않게.
    await act(async () => {
      fireEvent.change(input(), { target: { value: 'sig' } });
    });
    expect(screen.getByRole('listbox', { name: '필드 이름 후보' })).toBeTruthy();
    await act(async () => {
      input().blur();
    });
    expect(screen.queryByRole('listbox', { name: '필드 이름 후보' })).toBeNull();
  });

  it('연산자 뒤에서는 그 필드의 값 후보(건수 상위)를 묻고, 고르면 값을 넣는다', async () => {
    mockApi(j42Reply);
    await openPage();
    await act(async () => {
      input().focus();
      fireEvent.change(input(), { target: { value: 'action = d' } });
    });
    const list = await screen.findByRole('listbox', { name: '값 후보' }, { timeout: 2000 });
    const suggest = requests.filter((r) => r.path === '/api/v1/logs/suggest').at(-1);
    expect(suggest?.body?.['field']).toBe('action');
    expect(suggest?.body?.['prefix']).toBe('d');
    expect(suggest?.body?.['limit']).toBeLessThanOrEqual(20);
    expect(within(list).getByText('812')).toBeTruthy();
    await act(async () => {
      within(list).getByText('deny').closest('button')?.click();
    });
    expect(input().value).toBe('action = deny ');
  });

  it('필드 없이 값만 넣으면 "다음 필드에서 찾음" 알약이 뜨고, 하나를 누르면 그 필드로 고정한다', async () => {
    mockApi(j42Reply);
    await openPage();
    await act(async () => {
      fireEvent.change(input(), { target: { value: '10.1.2.3' } });
    });
    await screen.findByText('다음 필드에서 찾음:', undefined, { timeout: 2000 });
    await act(async () => {
      screen.getByRole('button', { name: 'dst_ip' }).click();
    });
    expect(input().value).toBe('dst_ip = 10.1.2.3');
  });

  it('검색 기록: 저장된 검색을 누르면 그 조건으로 바로 검색한다(클릭 2번), 읽기 관리자는 공유를 못 고른다', async () => {
    mockApi(j42Reply);
    await openPage();
    await act(async () => {
      screen.getByRole('button', { name: '검색 기록' }).click();
    });
    await screen.findByText('차단 많은 출발지');
    expect((screen.getByRole('checkbox', { name: '공유' }) as HTMLInputElement).disabled).toBe(true);
    expect(screen.getByText('읽기 관리자는 개인 검색만 저장한다(공유는 일반 관리자 이상).')).toBeTruthy();
    const before = searches().length;
    await act(async () => {
      screen.getByText('차단 많은 출발지').closest('button')?.click();
    });
    await waitFor(() => expect(searches().length).toBeGreaterThan(before));
    expect(lastDsl()).toBe('(action = deny)');
  });

  it('지금 검색을 저장하면 개인 검색으로, 범위·칩을 묶은 DSL과 화면 상태를 함께 보낸다', async () => {
    mockApi(j42Reply);
    await openPage();
    await act(async () => {
      fireEvent.change(input(), { target: { value: 'action = deny' } });
    });
    await act(async () => {
      screen.getByRole('button', { name: '검색 기록' }).click();
    });
    await act(async () => {
      fireEvent.change(screen.getByRole('textbox', { name: '저장할 이름' }), { target: { value: '내 검색' } });
    });
    await act(async () => {
      screen.getByRole('button', { name: '저장' }).click();
    });
    await screen.findByText('"내 검색"을(를) 내 검색으로 저장했다');
    const saved = requests.filter((r) => r.method === 'POST' && r.path === '/api/v1/logs/saved-searches').at(-1);
    expect(saved?.body?.['visibility']).toBe('private');
    expect(saved?.body?.['dsl']).toBe('(action = deny)');
    expect(typeof saved?.body?.['view_state']).toBe('string');
  });

  it('실행한 검색은 최근 검색에 쌓인다(브라우저)', async () => {
    mockApi(j42Reply);
    await openPage();
    await act(async () => {
      fireEvent.change(input(), { target: { value: 'action = allow' } });
    });
    await act(async () => {
      screen.getByRole('button', { name: '검색' }).click();
    });
    await act(async () => {
      screen.getByRole('button', { name: '검색 기록' }).click();
    });
    expect(screen.getAllByText('action = allow').length).toBeGreaterThan(0);
  });

  it('1초 넘게 도는 검색은 지난 시간과 취소를 보인다(G5 — 부분 결과는 만들지 않는다)', async () => {
    mockApi((request) => {
      if (request.path === '/api/v1/logs/search' && String(request.body?.['dsl'] ?? '').includes('slow')) {
        return { body: new Promise(() => undefined) };
      }
      return j42Reply(request);
    });
    vi.stubGlobal(
      'fetch',
      vi.fn(async (inputUrl: string | URL | Request, init?: RequestInit) => {
        const url = new URL(typeof inputUrl === 'string' ? inputUrl : inputUrl.toString(), 'http://localhost');
        const body = init?.body === undefined ? undefined : (JSON.parse(String(init.body)) as Record<string, unknown>);
        if (url.pathname === '/api/v1/logs/search' && String(body?.['dsl'] ?? '').includes('slow')) {
          // 끝나지 않는 검색 — 취소하면 끊긴다.
          return new Promise<Response>((_, reject) => init?.signal?.addEventListener('abort', () => reject(new DOMException('abort', 'AbortError'))));
        }
        const reply = j42Reply({ method: init?.method ?? 'GET', path: url.pathname, query: url.searchParams, body }) ?? defaultReply({ method: init?.method ?? 'GET', path: url.pathname, query: url.searchParams, body });
        if (reply === undefined) throw new Error(`모르는 요청: ${url.pathname}`);
        return new Response(JSON.stringify(reply.body), { status: reply.status ?? 200, headers: { 'Content-Type': 'application/json' } });
      }),
    );
    await openPage();
    await act(async () => {
      fireEvent.change(input(), { target: { value: 'user = slow' } });
    });
    await act(async () => {
      screen.getByRole('button', { name: '검색' }).click();
    });
    await screen.findByText(/검색 중 · 1초/, undefined, { timeout: 2500 });
    await act(async () => {
      within(screen.getByText(/검색 중 · 1초/).closest('.disc__progress') as HTMLElement).getByRole('button', { name: '취소' }).click();
    });
    expect(screen.getByText('실행을 취소했다. 받은 결과를 버렸다. 다시 보려면 검색을 누른다.')).toBeTruthy();
  });

  it('문서 상세의 "원본·앞뒤 로그"는 옆 패널에서 원본과 같은 장비 앞뒤 로그를 서버에 묻는다', async () => {
    const withDevice = {
      ...SEARCH_RESPONSE,
      rows: SEARCH_RESPONSE.rows.map((row, index) => ({ fields: { ...row.fields, device_id: 11 }, raw: index === 0 ? 'deny tcp 203.0.113.45 -> 445' : null })),
    };
    mockApi((request) => (request.path === '/api/v1/logs/search' && request.body?.['ir'] === undefined ? { body: withDevice } : j42Reply(request)));
    const { container } = render(<SearchPage />);
    await waitFor(() => expect(screen.getByText('엔진 ClickHouse')).toBeTruthy());
    await act(async () => {
      fireEvent.click(container.querySelectorAll('.search-results tbody tr')[0] as HTMLElement);
    });
    const before = searches().length;
    await act(async () => {
      screen.getByRole('button', { name: '원본·앞뒤 로그' }).click();
    });
    expect(screen.getByRole('complementary', { name: '옆 패널: 원본과 앞뒤 로그' })).toBeTruthy();
    expect(screen.queryByRole('complementary', { name: '로그 상세' })).toBeNull();
    expect(screen.getByText('deny tcp 203.0.113.45 -> 445')).toBeTruthy();
    // 앞·뒤 두 번, 같은 장비(device_id = 11) 조건으로 서버에 다시 묻는다 — 받은 페이지 안 이동이 아니다.
    await waitFor(() => expect(searches().length).toBeGreaterThanOrEqual(before + 2));
    const around = searches().slice(before).map((r) => JSON.stringify(r.body?.['ir'] ?? r.body));
    expect(around.every((text) => text.includes('device_id'))).toBe(true);
  });

  it('내보내기 팝오버는 시작 전에 서버 어림 크기("약 N MiB")를 보인다', async () => {
    mockApi(j42Reply);
    await openPage();
    await act(async () => {
      screen.getByRole('button', { name: '내보내기' }).click();
    });
    await screen.findByText('5.0 MiB');
    expect(requests.some((r) => r.path === '/api/v1/logs/export/estimate')).toBe(true);
  });
});
