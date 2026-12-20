/**
 * 실제 server(bootstrap) 대조 (작업 J3).
 *
 * 콘솔 화면이 보내는 요청을 **실제 server에 그대로 보내고** 응답을 `spec/openapi`로 검증한다.
 * 목의 적합성 테스트(spec-conformance)는 목이 명세를 지키는지만 본다 — 실제 server와 목이
 * 같은 명세를 같은 뜻으로 읽는지는 여기서만 드러난다.
 *
 * `REAL_SERVER_URL`이 없으면 통째로 건너뛴다. 단위 테스트는 네트워크에 의존하지 않는다
 * (AGENTS.md §6). 돌리는 법은 web/README.md §6.
 *
 *   REAL_SERVER_URL=http://127.0.0.1:8080 pnpm --filter @web/mock-server test real-server
 *
 * 대상 server의 저장소에는 **최근 2시간 안의** 데이터가 조금 있어야 한다. 부하를 걸지 않는다.
 * 콘텐츠 스모크만 돌리려면 `-t 콘텐츠`(J21 — 위젯 원천 질의를 하나씩 순서대로 보낸다). 필수 인자 화면은 데이터에서 고른 견본 값으로
 * 화면과 같은 인자 조건을 붙인다(J25, B8 제안) — 견본이 없으면 그 화면 위젯은 건너뛰고 표에 적는다.
 */
import { afterAll, describe, expect, it } from 'vitest';
import { IR_EXAMPLES } from '@web/api-client';
import { buildSpecValidators, type SpecFile } from '../spec-schemas.ts';

const BASE = process.env['REAL_SERVER_URL']?.replace(/\/+$/, '') ?? '';
const spec = buildSpecValidators();
const NOW = Date.now();
const TIME_RANGE = {
  field: 'event_time',
  from: new Date(NOW - 2 * 3600_000).toISOString(),
  to: new Date(NOW).toISOString(),
} as const;
/** 요청 하나의 시간 상한. 작은 데이터라 길 이유가 없다. */
const TIMEOUT_MS = 10_000;

interface Row {
  readonly endpoint: string;
  readonly status: number;
  readonly verdict: string;
}
const rows: Row[] = [];

async function call(
  method: string,
  path: string,
  body?: unknown,
): Promise<{ status: number; json: unknown; contentType: string }> {
  const response = await fetch(`${BASE}${path}`, {
    method,
    headers: body === undefined ? {} : { 'content-type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
    signal: AbortSignal.timeout(TIMEOUT_MS),
  });
  const text = await response.text();
  let json: unknown = null;
  try {
    json = text.length > 0 ? JSON.parse(text) : null;
  } catch {
    json = text.slice(0, 200);
  }
  return { status: response.status, json, contentType: response.headers.get('content-type') ?? '' };
}

/** 성공이면 `schema`로, 실패면 Problem으로 검증하고 표에 남긴다. */
async function expectSchema(
  label: string,
  method: string,
  path: string,
  file: SpecFile,
  schema: string,
  body?: unknown,
): Promise<unknown> {
  const { status, json, contentType } = await call(method, path, body);
  const ok = status >= 200 && status < 300;
  const [checkFile, checkSchema] = ok ? [file, schema] : (['common.yaml', 'Problem'] as const);
  const validate = spec.validator(checkFile, checkSchema);
  const valid = validate(json);
  const problemType =
    !ok && typeof json === 'object' && json !== null ? String((json as { type?: unknown }).type) : '';
  const verdict = valid
    ? `${checkSchema} 맞음${problemType ? ` (${problemType})` : ''}`
    : `${checkSchema} 어긋남: ${spec.explain(validate).slice(0, 300)}`;
  rows.push({ endpoint: `${label} — ${method} ${path.split('?')[0]}`, status, verdict });
  if (!ok) expect.soft(contentType, `${label}: Problem은 application/problem+json`).toContain('problem+json');
  expect.soft(valid, `${label}: ${verdict}`).toBe(true);
  return json;
}

interface SmokeParam {
  readonly name: string;
  readonly type: string;
  readonly fields: readonly string[];
  readonly required?: boolean;
}
interface SmokeItem {
  readonly widget: string;
  readonly param_fields?: Readonly<Record<string, readonly string[]>>;
}
interface SmokeBoard {
  readonly params?: readonly SmokeParam[];
  readonly layout?: { readonly items?: readonly SmokeItem[] };
  readonly views?: readonly { readonly layout?: { readonly items?: readonly SmokeItem[] } }[];
  readonly widgets?: Record<
    string,
    {
      availability?: { state?: string };
      source?: { kind?: string; request?: Record<string, unknown>; bind?: readonly { param: string; field: string }[] };
    }
  >;
}
interface IrLiteralValue {
  readonly type: string;
  readonly value: string | number;
}

/** 위젯 → 자리의 인자 필드(server가 펼친 `param_fields`, 처음 나온 자리). 보기가 있으면 보기 자리까지. */
function slotParamFields(board: SmokeBoard): Map<string, Readonly<Record<string, readonly string[]>>> {
  const out = new Map<string, Readonly<Record<string, readonly string[]>>>();
  const items = [...(board.layout?.items ?? []), ...(board.views ?? []).flatMap((view) => view.layout?.items ?? [])];
  for (const item of items) if (!out.has(item.widget) && item.param_fields !== undefined) out.set(item.widget, item.param_fields);
  return out;
}

/** 화면과 같은 인자 조건(README §4.10·§4.21): 자리의 인자 필드마다 `eq`(여럿이면 `or`), `bind`는 그 필드에 `eq`. */
function paramNodes(fields: Readonly<Record<string, readonly string[]>>, bind: readonly { param: string; field: string }[], params: ReadonlyMap<string, IrLiteralValue>): unknown[] {
  const nodes: unknown[] = [];
  for (const [name, names] of Object.entries(fields)) {
    const value = params.get(name);
    if (value === undefined || names.length === 0) continue;
    const eqs = names.map((field) => ({ op: 'eq', field, value }));
    nodes.push(eqs.length === 1 ? eqs[0] : { op: 'or', nodes: eqs });
  }
  for (const entry of bind) {
    const value = params.get(entry.param);
    if (value !== undefined) nodes.push({ op: 'eq', field: entry.field, value });
  }
  return nodes;
}

function andOf(nodes: readonly unknown[]): unknown {
  const kept = nodes.filter((node) => node !== undefined && node !== null);
  return kept.length === 0 ? undefined : kept.length === 1 ? kept[0] : { op: 'and', nodes: kept };
}

/**
 * 인자의 견본 값(J25): 인자 필드를 차례로 보고, 그 기간 레코드에서 가장 많은 값(`top_n` 1). 레코드 필드가 아니면(원천 칸) 다음 필드.
 * 같은 (필드 목록, 타입)은 한 번만 묻는다.
 */
async function sampleValue(param: SmokeParam, cache: Map<string, unknown>): Promise<IrLiteralValue | null> {
  const key = `${param.type}:${param.fields.join(',')}`;
  if (cache.has(key)) return cache.get(key) as IrLiteralValue | null;
  let found: IrLiteralValue | null = null;
  for (const field of param.fields) {
    const { status, json } = await call('POST', '/api/v1/stats/query', { ir: { version: 'v0', time_range: TIME_RANGE, aggregation: { kind: 'top_n', field, limit: 5 } } });
    if (status !== 200) continue;
    const values = ((json as { result?: { rows?: unknown[][] } }).result?.rows ?? []).map((row) => row[0]).filter((value) => value !== null && value !== '' && value !== '0.0.0.0');
    const value = values[0];
    if (typeof value === 'string' || typeof value === 'number') {
      found = { type: param.type, value: param.type === 'int64' ? Number(value) : value };
      break;
    }
  }
  cache.set(key, found);
  rows.push({ endpoint: `견본 인자 ${param.name}(${param.fields.join('·')})`, status: found === null ? 0 : 200, verdict: found === null ? '데이터에 값 없음' : `${String(found.value)}` });
  return found;
}

describe.skipIf(BASE === '')('실제 server 대조 (J3)', () => {
  afterAll(() => {
    // 결과 표는 J3.md 결과 절에 옮긴다.
    console.log(rows.map((r) => `| ${r.endpoint} | ${r.status} | ${r.verdict} |`).join('\n'));
  });

  it('사전·필드·프리셋 (검색 화면 진입)', async () => {
    const list = (await expectSchema('사전 목록', 'GET', '/api/v1/dictionaries', 'data-query.yaml', 'DictionaryListResponse')) as {
      dictionaries?: { name: string }[];
    };
    for (const name of ['device_type', 'module_id', 'severity']) {
      await expectSchema(`사전 ${name}`, 'GET', `/api/v1/dictionaries/${name}`, 'data-query.yaml', 'Dictionary');
    }
    expect.soft(list.dictionaries?.length ?? 0).toBeGreaterThan(0);
    await expectSchema('필드(전체)', 'GET', '/api/v1/logs/fields?limit=1000', 'data-query.yaml', 'FieldListResponse');
    await expectSchema('필드(traffic)', 'GET', '/api/v1/logs/fields?category=traffic&limit=1000', 'data-query.yaml', 'FieldListResponse');
    await expectSchema('프리셋(기본)', 'GET', '/api/v1/logs/presets', 'data-query.yaml', 'SearchPreset');
    await expectSchema('프리셋(traffic)', 'GET', '/api/v1/logs/presets?category=traffic', 'data-query.yaml', 'SearchPreset');
  });

  it('검색 화면: 문서·건수·히스토그램·범위 트리·필드 Top-N', async () => {
    const first = (await expectSchema('검색 DSL', 'POST', '/api/v1/logs/search', 'data-query.yaml', 'SearchResponse', {
      dsl: '',
      time_range: TIME_RANGE,
      limit: 50,
    })) as { page?: { next_cursor?: string | null }; rows?: unknown[] };
    expect.soft(first.rows?.length ?? 0, '대조용 데이터가 있어야 한다').toBeGreaterThan(0);
    const cursor = first.page?.next_cursor;
    if (typeof cursor === 'string') {
      await expectSchema('검색 다음 쪽', 'POST', '/api/v1/logs/search', 'data-query.yaml', 'SearchResponse', {
        dsl: '',
        time_range: TIME_RANGE,
        limit: 50,
        cursor,
      });
    }
    await expectSchema('검색 칩 조건', 'POST', '/api/v1/logs/search', 'data-query.yaml', 'SearchResponse', {
      dsl: 'action = "deny" AND dst_port = 443',
      time_range: TIME_RANGE,
      limit: 50,
      engine: 'clickhouse',
    });
    const parseError = (await expectSchema('DSL 오류', 'POST', '/api/v1/logs/search', 'data-query.yaml', 'SearchResponse', {
      dsl: 'action = = deny',
      time_range: TIME_RANGE,
      limit: 50,
    })) as { type?: string };
    expect.soft(parseError.type).toBe('urn:problem:data.query.dsl-parse-error');
    const noRange = (await expectSchema('시간 범위 없음', 'POST', '/api/v1/logs/search', 'data-query.yaml', 'SearchResponse', {
      dsl: '',
      limit: 50,
    })) as { type?: string };
    expect.soft(noRange.type).toBe('urn:problem:data.query.time-range-required');

    const aggregations: [string, Record<string, unknown>][] = [
      ['건수', { kind: 'count' }],
      ['히스토그램', { kind: 'time_series', interval: '1m', metrics: [{ op: 'count' }] }],
      ['히스토그램 분할', { kind: 'time_series', interval: '1m', metrics: [{ op: 'count' }], group_by: ['action'], limit: 10 }],
      ['범위 트리', { kind: 'group_by', fields: ['device_type', 'category', 'module_id'], metrics: [{ op: 'count' }], limit: 1000 }],
      ['필드 Top-N', { kind: 'top_n', field: 'src_ip', limit: 10 }],
    ];
    for (const [label, aggregation] of aggregations) {
      await expectSchema(label, 'POST', '/api/v1/stats/query', 'data-query.yaml', 'StatsResponse', {
        time_range: TIME_RANGE,
        aggregation,
      });
    }
  });

  it('통계 화면: 예제 질의 Q1~Q12 (기간만 바꿈)', async () => {
    for (const example of IR_EXAMPLES) {
      const ir: Record<string, unknown> = { ...example.ir, time_range: TIME_RANGE };
      delete ir['$comment'];
      delete ir['page'];
      if (example.kind === 'search') {
        await expectSchema(example.querySetId, 'POST', '/api/v1/logs/search', 'data-query.yaml', 'SearchResponse', { ir });
      } else {
        await expectSchema(example.querySetId, 'POST', '/api/v1/stats/query', 'data-query.yaml', 'StatsResponse', { ir });
      }
    }
    // 실제 데이터가 있는 server에서는 예제 20여 개가 기본 5초를 넘는다(B7) — 콘텐츠 스모크처럼 넉넉히 둔다.
  }, 120_000);

  it('콘텐츠 스모크 (J21·J25): 화면 목록·화면마다 Board, 쓸 수 있는 위젯의 원천 질의 — 필수 인자는 데이터의 견본 값으로 화면과 같은 조건을 붙인다', async () => {
    const list = (await expectSchema('콘텐츠 화면 목록', 'GET', '/api/v1/content/boards', 'content.yaml', 'BoardListResponse')) as {
      items?: { id: string }[];
    };
    expect.soft(list.items?.length ?? 0, '팩이 화면을 내야 한다').toBeGreaterThan(0);
    const samples = new Map<string, unknown>();
    for (const { id } of list.items ?? []) {
      const board = (await expectSchema(`화면 ${id}`, 'GET', `/api/v1/content/boards/${encodeURIComponent(id)}`, 'content.yaml', 'Board')) as SmokeBoard;
      // J25(B8 제안): 필수 인자 화면은 화면이 늘 인자 조건을 붙여 보낸다 — 인자 없이 보내면 화면에 없는 질의(전체 훑기)를 재게 된다.
      const params = new Map<string, IrLiteralValue>();
      for (const param of board.params ?? []) {
        if (param.required !== true) continue;
        const literal = await sampleValue(param, samples);
        if (literal !== null) params.set(param.name, literal);
      }
      const missing = (board.params ?? []).filter((param) => param.required === true && !params.has(param.name)).map((param) => param.name);
      const slots = slotParamFields(board);
      for (const [widgetId, widget] of Object.entries(board.widgets ?? {})) {
        const source = widget.source;
        if (widget.availability?.state === 'unavailable' || source?.request === undefined) continue;
        if (missing.length > 0) {
          // 데이터에 견본이 없으면 인자 없이 보내지 않는다(화면이 보내지 않는 질의다).
          rows.push({ endpoint: `위젯 ${widgetId} — 인자 ${missing.join(',')} 견본 없음`, status: 0, verdict: '건너뜀' });
          continue;
        }
        const nodes = paramNodes(slots.get(widgetId) ?? {}, source.bind ?? [], params);
        const filter = andOf([source.request['filter'], ...nodes]);
        const ir = { ...source.request, ...(filter === undefined ? {} : { filter }), time_range: TIME_RANGE };
        const label = `위젯 ${widgetId}${nodes.length > 0 ? ` (인자 ${[...params].map(([name, value]) => `${name}=${String(value.value)}`).join(',')})` : ''}`;
        if (source.kind === 'stats') {
          await expectSchema(label, 'POST', '/api/v1/stats/query', 'data-query.yaml', 'StatsResponse', { ir });
        } else if (source.kind === 'search') {
          await expectSchema(label, 'POST', '/api/v1/logs/search', 'data-query.yaml', 'SearchResponse', { ir });
        }
      }
    }
  }, 300_000);

  it('양쪽 비교', async () => {
    await expectSchema('비교(통계)', 'POST', '/api/v1/query/compare', 'data-query.yaml', 'CompareResponse', {
      kind: 'stats',
      engines: ['clickhouse', 'lucene'],
      request: { time_range: TIME_RANGE, aggregation: { kind: 'count' } },
      compare_mode: 'rows',
    });
    await expectSchema('비교(검색)', 'POST', '/api/v1/query/compare', 'data-query.yaml', 'CompareResponse', {
      kind: 'search',
      engines: ['clickhouse', 'lucene'],
      request: { dsl: '', time_range: TIME_RANGE, limit: 20 },
      compare_mode: 'row_count',
    });
  });

  it('모니터링·수신 설정·부하 생성', async () => {
    await expectSchema('파이프라인', 'GET', '/api/v1/ops/pipeline', 'ops-metrics.yaml', 'PipelineSnapshot');
    await expectSchema('리스너 목록', 'GET', '/api/v1/ops/listeners', 'ops-metrics.yaml', 'ListenerListResponse');
    await expectSchema('부하 생성 상태', 'GET', '/api/v1/ops/loadgen', 'ops-metrics.yaml', 'LoadgenState');

    // SSE: 첫 프레임 하나만 읽고 끊는다.
    const controller = new AbortController();
    const response = await fetch(`${BASE}/api/v1/ops/pipeline/stream`, {
      headers: { accept: 'text/event-stream' },
      signal: controller.signal,
    });
    const reader = response.body!.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    const deadline = Date.now() + TIMEOUT_MS;
    while (!buffer.includes('\n\n') && Date.now() < deadline) {
      const { value, done } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });
    }
    controller.abort();
    const frame = buffer.split('\n\n')[0] ?? '';
    const data = frame
      .split('\n')
      .filter((line) => line.startsWith('data:'))
      .map((line) => line.slice(5).trimStart())
      .join('\n');
    const validate = spec.validator('ops-metrics.yaml', 'PipelineSnapshot');
    const valid = data.length > 0 && validate(JSON.parse(data));
    rows.push({
      endpoint: '파이프라인 SSE 첫 프레임 — GET /api/v1/ops/pipeline/stream',
      status: response.status,
      verdict: valid ? 'PipelineSnapshot 맞음' : `어긋남: ${spec.explain(validate).slice(0, 300)}`,
    });
    expect.soft(response.headers.get('content-type') ?? '').toContain('text/event-stream');
    expect.soft(valid).toBe(true);
  });
});
