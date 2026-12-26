/**
 * 로그 유형 등록 화면(J5): 로직(버퍼·샘플 상한·편집·해시)과 흐름(스트림 → 샘플 → 제안 표시 → 편집 → 미리보기 →
 * 저장 → 적용). 네트워크에 붙지 않는다(AGENTS.md §6). fetch와 EventSource를 테스트가 채운다.
 */
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type {
  LogSample,
  LogTypeDetail,
  MappingDocument,
  MappingSuggestion,
  MappingVersion,
  OcsfCatalog,
  PastedSuggestion,
  PreviewResponse,
} from '@web/api-client';
import { FakeEventSource } from './setup.ts';
import { OnboardingPage } from '../pages/OnboardingPage.tsx';
import {
  BUFFER_PER_CANDIDATE,
  acceptance,
  addToBuffer,
  draftSamplesFrom,
  issuesFor,
  parseDictText,
  previewSet,
  readView,
  setDisposition,
  setTargetPath,
  toggleSample,
  viewHref,
} from '../onboarding/model.ts';

// ---------- 고정값 ----------

function sample(id: string, raw: string, candidateId = 'cand-1'): LogSample {
  return {
    id,
    candidate_id: candidateId,
    received_at: '2026-12-03T10:00:00Z',
    sender_ip: '198.51.100.10',
    listener: { protocol: 'udp', port: 514 },
    raw,
    raw_truncated: false,
    size_bytes: raw.length,
  };
}

const CATALOG: OcsfCatalog = {
  ocsf_version: '1.10.0',
  classes: [
    {
      class_uid: 4001,
      name: 'Network Activity',
      category_uid: 4,
      category_name: 'Network Activity',
      activities: [{ id: 6, name: 'Traffic' }],
      attributes: [
        { path: 'time', flat_name: 'event_time', type: 'timestamp', requirement: 'required' },
        { path: 'src_endpoint.ip', flat_name: 'src_ip', type: 'ip', requirement: 'recommended' },
        { path: 'dst_endpoint.ip', flat_name: 'dst_ip', type: 'ip', requirement: 'recommended' },
      ],
    },
  ],
};

const MAPPING: MappingDocument = {
  ocsf_version: '1.10.0',
  format: 'cef',
  identification: { conditions: [{ kind: 'listener', field: null, value: 'udp:514' }], priority: 100 },
  source: { vendor_name: 'Examplenet', product_name: 'EdgeWall', log_name: null, event_code_from: null },
  event_class: { class_uid: 4001, activity: { mode: 'const', activity_id: 6, from: null, values: null } },
  fields: [
    { from: ['src'], disposition: 'promote', target_path: 'src_endpoint.ip', flat_name: 'src_ip', transform: 'copy' },
    { from: ['cs1'], disposition: 'unmapped', target_path: null, flat_name: null, transform: 'copy' },
  ],
  unlisted_fields: 'unmapped',
};

const SUGGESTION: MappingSuggestion = {
  candidate_id: 'cand-1',
  method: 'rules',
  ocsf_version: '1.10.0',
  detected_format: 'cef',
  format_confidence: 0.98,
  source_fields: [
    { name: 'src', shape: 'ipv4', sample_values: ['10.20.0.5'], present_ratio: 1 },
    { name: 'cs1', shape: 'text', sample_values: ['rule-1'], present_ratio: 1 },
  ],
  class_candidates: [{ class_uid: 4001, class_name: 'Network Activity', activity_id: 6, confidence: 0.95, level: 'high', reasons: [] }],
  field_suggestions: [
    { source: 'src', target_path: 'src_endpoint.ip', flat_name: 'src_ip', transform: 'copy', confidence: 0.95, level: 'high', reasons: [{ kind: 'name_alias', detail: "'src'는 별칭" }] },
    { source: 'cs1', target_path: null, flat_name: null, transform: 'copy', confidence: 0.3, level: 'low', reasons: [{ kind: 'value_shape', detail: '맞는 속성 없음' }] },
  ],
  mapping: MAPPING,
  sample_ids: ['s1'],
};

const PREVIEW: PreviewResponse = {
  evaluated_at: '2026-12-03T10:00:01Z',
  summary: { total: 2, ok: 1, partial: 1, failed: 0, not_identified: 0, mapped_field_ratio: 0.5 },
  field_stats: [],
  rows: [
    { sample_id: 's1', status: 'ok', input: { src: '10.20.0.5' }, output: { type_uid: 400106, src_ip: '10.20.0.5' }, unmapped: { cs1: 'rule-1' }, errors: [] },
    { sample_id: 's2', status: 'partial', input: { src: 'bad' }, output: { type_uid: 400106, 'raw.src': 'bad' }, unmapped: {}, errors: [{ field: 'src', reason: 'IP가 아니다' }] },
  ],
  issues: [],
};

function draftOf(mapping: MappingDocument, samples: LogSample[]): MappingVersion {
  return {
    log_type_id: 'custom-edgewall',
    version: 1,
    state: 'draft',
    revision: 1,
    based_on_version: null,
    mapping,
    samples,
    issues: [],
    created_at: '2026-12-03T10:00:02Z',
    created_by: 'admin.test',
    comment: null,
  };
}

// ---------- fetch 목 ----------

interface Call {
  readonly method: string;
  readonly url: string;
  readonly body: unknown;
}

type Reply = { readonly status?: number; readonly body: unknown } | ((body: unknown) => { readonly status?: number; readonly body: unknown });

function mockApi(routes: Record<string, Reply>): Call[] {
  const calls: Call[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
      const url = typeof input === 'string' ? input : input.toString();
      const method = init?.method ?? 'GET';
      const body = init?.body === undefined ? undefined : JSON.parse(String(init.body));
      calls.push({ method, url, body });
      const path = new URL(url, 'http://localhost').pathname;
      const reply = routes[`${method} ${path}`];
      if (reply === undefined) throw new Error(`테스트가 모르는 요청이다: ${method} ${path}`);
      const { status = 200, body: payload } = typeof reply === 'function' ? reply(body) : reply;
      return new Response(status === 204 ? null : JSON.stringify(payload), {
        status,
        headers: { 'Content-Type': status >= 400 ? 'application/problem+json' : 'application/json', 'X-Request-Id': 'test-1' },
      });
    }),
  );
  return calls;
}

beforeEach(() => {
  FakeEventSource.reset();
});

afterEach(() => {
  globalThis.location.hash = '';
});

// ---------- 로직 ----------

describe('버퍼와 샘플 상한', () => {
  it('후보별로 최근 것이 앞이고 상한을 넘으면 오래된 것을 버린다', () => {
    let buffer = addToBuffer(new Map(), [sample('a', 'x')]);
    buffer = addToBuffer(buffer, Array.from({ length: BUFFER_PER_CANDIDATE }, (_, at) => sample(`n${at}`, 'y')));
    const list = buffer.get('cand-1') ?? [];
    expect(list).toHaveLength(BUFFER_PER_CANDIDATE);
    expect(list.some((entry) => entry.id === 'a')).toBe(false);
  });

  it('샘플은 20건·64 KiB를 넘겨 고를 수 없다', () => {
    let selected: readonly LogSample[] = [];
    for (let at = 0; at < 20; at += 1) selected = toggleSample(selected, sample(`s${at}`, 'x')).selected;
    expect(toggleSample(selected, sample('s20', 'x')).rejected).toBe('count');
    const big = toggleSample(toggleSample([], sample('b1', 'x'.repeat(40_000))).selected, sample('b2', 'x'.repeat(30_000)));
    expect(big.rejected).toBe('bytes');
    expect(toggleSample(selected, sample('s0', 'x')).selected).toHaveLength(19);
  });

  it('미리보기 대상은 고른 샘플이 먼저이고 중복이 없다', () => {
    const chosen = [sample('a', '1')];
    expect(previewSet(chosen, [sample('b', '2'), sample('a', '1')], 10).map((entry) => entry.id)).toEqual(['a', 'b']);
  });
});

describe('매핑 편집', () => {
  it('승격은 카탈로그의 기존 필드 이름을 쓰고, 경로만 매핑은 장비 고유 이름을 지킨다 (ADR-0011 §5·§9-4)', () => {
    const eventClass = CATALOG.classes[0];
    const moved = setTargetPath(MAPPING, 1, 'dst_endpoint.ip', eventClass);
    expect(moved.fields[1]).toMatchObject({ disposition: 'promote', flat_name: 'dst_ip' });
    const pathOnly = setDisposition(MAPPING, 1, 'path_only', eventClass);
    expect(pathOnly.fields[1]).toMatchObject({ disposition: 'path_only', flat_name: 'cs1' });
    expect(setTargetPath(pathOnly, 1, 'src_endpoint.ip', eventClass).fields[1]).toMatchObject({ disposition: 'path_only', flat_name: 'cs1' });
    expect(setDisposition(MAPPING, 0, 'unmapped', eventClass).fields[0]?.flat_name).toBeNull();
  });

  it('사전 글자를 값 표로 바꾸고, 문제는 줄 위치로 고른다', () => {
    expect(parseDictText('allow=1, deny = 2, x=abc, broken')).toEqual({ allow: 1, deny: 2, x: 'abc' });
    const issues = [
      { pointer: '/fields/1/target_path', severity: 'error' as const, message: 'a' },
      { pointer: '/fields/10', severity: 'warning' as const, message: 'b' },
    ];
    expect(issuesFor(issues, 1).map((issue) => issue.message)).toEqual(['a']);
  });

  it('해시 상태를 검증하고 만든다', () => {
    expect(readView('#/system/ingestion/log-types?c=cand-1')).toEqual({ kind: 'candidate', candidateId: 'cand-1' });
    expect(readView('#/system/ingestion/log-types?c=<script>')).toEqual({ kind: 'list', tab: 'candidates' });
    expect(viewHref({ kind: 'logType', logTypeId: 'custom-a' })).toBe('#/system/ingestion/log-types?t=custom-a');
  });
});

// ---------- 화면 ----------

describe('목록', () => {
  it('미등록 후보를 카운터와 함께 보이고 매핑 만들기로 간다', async () => {
    globalThis.location.hash = '#/system/ingestion/log-types';
    mockApi({
      'GET /api/v1/ingest/candidates': {
        body: {
          candidates: [
            {
              id: 'cand-1', status: 'new', listener: { protocol: 'udp', port: 514 }, format: 'cef', format_confidence: 0.98,
              signature: 'CEF:0|Examplenet|EdgeWall|7.2', senders: ['198.51.100.10', '198.51.100.11'], sender_count: 2,
              event_count: 182340, first_seen: '2026-12-02T08:00:00Z', last_seen: '2026-12-03T10:00:00Z', suggested_name: null, log_type_id: null,
            },
          ],
          page: { next_cursor: null, has_more: false },
          counters: { since: '2026-12-03T09:00:00Z', candidate_limit: 1000, candidates_evicted: 0 },
        },
      },
      'GET /api/v1/ingest/log-types': { body: { log_types: [], page: { next_cursor: null, has_more: false } } },
    });
    render(<OnboardingPage />);
    await waitFor(() => expect(screen.getByText('CEF:0|Examplenet|EdgeWall|7.2')).toBeTruthy());
    expect(screen.getAllByText('182,340').length).toBeGreaterThan(0);
    expect(screen.getByText('매핑 만들기').getAttribute('href')).toBe('#/system/ingestion/log-types?c=cand-1');
    // 설명은 본문 문단이 아니라 도움말 아이콘에만 있다.
    expect(screen.getAllByRole('button', { name: / 도움말$/ }).length).toBeGreaterThan(0);
  });
});

describe('후보 작업대', () => {
  it('스트림 → 샘플 → 제안(낮은 확신도 강조) → 편집 → 미리보기 → 저장 → 적용', async () => {
    globalThis.location.hash = '#/system/ingestion/log-types?c=cand-1';
    let saved: { mapping: MappingDocument; samples: LogSample[] } | null = null;
    const calls = mockApi({
      'GET /api/v1/ingest/ocsf/classes': { body: CATALOG },
      'GET /api/v1/ingest/candidates/cand-1': {
        body: {
          id: 'cand-1', status: 'new', listener: { protocol: 'udp', port: 514 }, format: 'cef', format_confidence: 0.98,
          signature: 'CEF:0|Examplenet|EdgeWall|7.2', senders: ['198.51.100.10'], sender_count: 1, event_count: 10,
          first_seen: '2026-12-03T09:00:00Z', last_seen: '2026-12-03T10:00:00Z', suggested_name: 'Examplenet EdgeWall', log_type_id: null,
        },
      },
      'POST /api/v1/ingest/suggestion': { body: SUGGESTION },
      'POST /api/v1/ingest/mapping-preview': { body: PREVIEW },
      'POST /api/v1/ingest/log-types': (body) => {
        const request = body as { mapping: MappingDocument; samples: LogSample[] };
        saved = request;
        const detail: LogTypeDetail = {
          log_type: {
            id: 'custom-edgewall', display_name: 'Examplenet EdgeWall', origin: 'custom', module_id: null, source: request.mapping.source,
            class_uid: 4001, class_name: 'Network Activity', format: 'cef', active_version: null, draft_version: 1, updated_at: '2026-12-03T10:00:02Z',
          },
          active: null,
          draft: draftOf(request.mapping, request.samples),
        };
        return { status: 201, body: detail };
      },
      'GET /api/v1/ingest/log-types/custom-edgewall': () => ({
        body: {
          log_type: {
            id: 'custom-edgewall', display_name: 'Examplenet EdgeWall', origin: 'custom', module_id: null, source: MAPPING.source,
            class_uid: 4001, class_name: 'Network Activity', format: 'cef', active_version: null, draft_version: 1, updated_at: '2026-12-03T10:00:02Z',
          },
          active: null,
          draft: draftOf(saved?.mapping ?? MAPPING, saved?.samples ?? []),
        },
      }),
      'GET /api/v1/ingest/log-types/custom-edgewall/versions': {
        body: { log_type_id: 'custom-edgewall', versions: [{ version: 1, state: 'draft', created_at: '2026-12-03T10:00:02Z', created_by: 'admin.test', comment: null, issue_count: 0 }] },
      },
      'GET /api/v1/ingest/log-types/custom-edgewall/activations': { body: { log_type_id: 'custom-edgewall', activations: [] } },
      'POST /api/v1/ingest/log-types/custom-edgewall/activations': {
        status: 202,
        body: {
          id: 'act-1', log_type_id: 'custom-edgewall', version: 1, previous_version: null, kind: 'activate', status: 'pending',
          requested_at: '2026-12-03T10:00:03Z', applied_at: null, requested_by: 'admin.test', comment: null, detail: null,
        },
      },
    });

    render(<OnboardingPage />);
    const source = FakeEventSource.latest();
    expect(source?.url).toContain('/api/v1/ingest/unmatched/stream?candidate_id=cand-1');

    // 원본은 글자로만 그린다(HTML로 해석하지 않는다).
    await act(async () => {
      source?.emit('unmatched', {
        sent_at: '2026-12-03T10:00:00Z',
        events: [sample('s1', 'CEF:0|Examplenet|EdgeWall|7.2|100|ok|3|src=10.20.0.5 cs1=rule-1'), sample('s2', '<img src=x onerror=alert(1)>')],
        suppressed: 0,
      });
    });
    await waitFor(() => expect(screen.getByText('<img src=x onerror=alert(1)>')).toBeTruthy());
    expect(document.querySelector('img')).toBeNull();

    // 첫 원본을 샘플로 고른다.
    const live = screen.getAllByRole('button', { name: '샘플로 고르기' });
    fireEvent.click(live[live.length - 1]!); // 최근 것이 위 — 마지막 버튼이 s1
    await waitFor(() => expect(screen.getByText(/1\/20건/)).toBeTruthy());

    // 제안: 고른 샘플이 먼저 들어간다. 제안 직후 미리보기를 자동으로 돌린다.
    fireEvent.click(screen.getByRole('button', { name: '매핑 제안 받기' }));
    await waitFor(() => expect(screen.getByRole('list', { name: '필드 매핑' })).toBeTruthy());
    const suggestCall = calls.find((call) => call.url.endsWith('/api/v1/ingest/suggestion'));
    expect((suggestCall?.body as { samples: LogSample[] }).samples[0]?.id).toBe('s1');

    const lowRow = screen.getByRole('listitem', { name: '필드 cs1' });
    expect(lowRow.className).toContain('ob-field--low');
    expect(within(lowRow).getByText(/확인 필요 30%/)).toBeTruthy();
    const highRow = screen.getByRole('listitem', { name: '필드 src' });
    expect(highRow.className).not.toContain('ob-field--low');

    await waitFor(() => expect(screen.getByText('미리보기')).toBeTruthy());
    await waitFor(() => expect(calls.some((call) => call.url.endsWith('/api/v1/ingest/mapping-preview'))).toBe(true));
    await waitFor(() => expect(screen.getByText('IP가 아니다', { exact: false })).toBeTruthy());

    // 편집: 낮은 확신도 줄을 매핑으로 바꾸면 "수정됨"이 되고 강조가 풀린다.
    fireEvent.change(within(lowRow).getByLabelText('cs1 처리'), { target: { value: 'path_only' } });
    fireEvent.change(within(lowRow).getByLabelText('cs1 저장 이름'), { target: { value: 'dev.policy' } });
    await waitFor(() => expect(within(screen.getByRole('listitem', { name: '필드 cs1' })).getByText('수정됨')).toBeTruthy());
    expect(screen.getByRole('listitem', { name: '필드 cs1' }).className).not.toContain('ob-field--low');
    fireEvent.change(screen.getByDisplayValue('Examplenet'), { target: { value: 'Examplenet Inc' } });

    // 저장: 새 로그 유형(초안 1)과 고른 샘플을 함께 보낸다.
    fireEvent.click(screen.getByRole('button', { name: '초안 저장' }));
    await waitFor(() => expect(saved).not.toBeNull());
    expect(saved!.samples.map((entry) => entry.id)).toEqual(['s1']);
    expect(saved!.mapping.source.vendor_name).toBe('Examplenet Inc');
    expect(saved!.mapping.fields[1]).toMatchObject({ disposition: 'path_only', flat_name: 'dev.policy' });

    // 적용: 저장된 초안 버전을 적용 요청한다.
    const apply = screen.getByRole('button', { name: '적용' }) as HTMLButtonElement;
    await waitFor(() => expect(apply.disabled).toBe(false));
    fireEvent.click(apply);
    await waitFor(() => expect(calls.some((call) => call.method === 'POST' && call.url.endsWith('/activations'))).toBe(true));
    const activation = calls.find((call) => call.method === 'POST' && call.url.endsWith('/activations'));
    expect(activation?.body).toMatchObject({ version: 1 });
  });

  it('떠나면 스트림을 닫는다', () => {
    globalThis.location.hash = '#/system/ingestion/log-types?c=cand-1';
    mockApi({
      'GET /api/v1/ingest/ocsf/classes': { body: CATALOG },
      'GET /api/v1/ingest/candidates/cand-1': { status: 404, body: { type: 'urn:problem:common.not-found', title: '리소스가 없다', status: 404 } },
    });
    const view = render(<OnboardingPage />);
    const source = FakeEventSource.latest();
    view.unmount();
    expect(source?.closed).toBe(true);
  });
});

describe('읽기 관리자 작업대', () => {
  it('제안·미리보기·저장·적용·되돌리기 단추를 끄고 "보기만" 줄을 단다', async () => {
    globalThis.location.hash = '#/system/ingestion/log-types?t=custom-edgewall';
    const detail: LogTypeDetail = {
      log_type: {
        id: 'custom-edgewall', display_name: 'EdgeWall', origin: 'custom', module_id: null, source: MAPPING.source,
        class_uid: 4001, class_name: 'Network Activity', format: 'cef', active_version: 1, draft_version: 2, updated_at: '2026-12-03T10:00:02Z',
      },
      active: null,
      draft: draftOf(MAPPING, [sample('s1', 'CEF:0|x')]),
    };
    const calls = mockApi({
      'GET /api/v1/session': {
        body: { user: { id: 'u-103', login_id: 'view.soc', display_name: 'view.soc', kind: 'readonly' }, permissions: ['view'], must_change_password: false, kiosk: false, expires_at: '2026-12-21T22:00:00Z' },
      },
      'GET /api/v1/ingest/ocsf/classes': { body: CATALOG },
      'GET /api/v1/ingest/log-types/custom-edgewall': { body: detail },
      'GET /api/v1/ingest/log-types/custom-edgewall/versions': {
        body: { log_type_id: 'custom-edgewall', versions: [{ version: 1, state: 'inactive', created_at: '2026-12-03T10:00:00Z', created_by: 'a', comment: null }] },
      },
      'GET /api/v1/ingest/log-types/custom-edgewall/activations': { body: { log_type_id: 'custom-edgewall', activations: [] } },
    });
    render(<OnboardingPage />);
    await waitFor(() => expect(screen.getByRole('list', { name: '필드 매핑' })).toBeTruthy());
    await screen.findByText(/읽기 관리자 — 보기만/);
    for (const name of ['초안 저장', '적용', '미리보기 실행', 'v1로 되돌리기']) {
      const button = screen.getByRole('button', { name }) as HTMLButtonElement;
      expect(button.disabled, name).toBe(true);
      expect(button.title, name).toMatch(/읽기 관리자/);
    }
    expect(calls.every((call) => call.method === 'GET')).toBe(true);
  });
});

describe('저장 충돌', () => {
  it('409면 다시 불러오기를 보인다', async () => {
    globalThis.location.hash = '#/system/ingestion/log-types?t=custom-edgewall';
    const detail: LogTypeDetail = {
      log_type: {
        id: 'custom-edgewall', display_name: 'EdgeWall', origin: 'custom', module_id: null, source: MAPPING.source,
        class_uid: 4001, class_name: 'Network Activity', format: 'cef', active_version: null, draft_version: 1, updated_at: '2026-12-03T10:00:02Z',
      },
      active: null,
      draft: draftOf(MAPPING, [sample('s1', 'CEF:0|x')]),
    };
    mockApi({
      'GET /api/v1/ingest/ocsf/classes': { body: CATALOG },
      'GET /api/v1/ingest/log-types/custom-edgewall': { body: detail },
      'GET /api/v1/ingest/log-types/custom-edgewall/versions': { body: { log_type_id: 'custom-edgewall', versions: [] } },
      'GET /api/v1/ingest/log-types/custom-edgewall/activations': { body: { log_type_id: 'custom-edgewall', activations: [] } },
      'PUT /api/v1/ingest/log-types/custom-edgewall/draft': {
        status: 409,
        body: { type: 'urn:problem:common.conflict', title: '현재 상태와 충돌한다', status: 409, detail: '초안이 revision 2로 바뀌었다' },
      },
    });
    render(<OnboardingPage />);
    // 로그 유형 화면은 미등록 스트림을 열지 않는다.
    expect(FakeEventSource.latest()).toBeUndefined();
    await waitFor(() => expect(screen.getByRole('list', { name: '필드 매핑' })).toBeTruthy());
    fireEvent.click(screen.getByRole('button', { name: '초안 저장' }));
    await waitFor(() => expect(screen.getByRole('button', { name: '다시 불러오기' })).toBeTruthy());
  });
});

// ---------- 새 형식: 샘플 붙여넣기 (J44) ----------

const PASTED: PastedSuggestion = {
  split: {
    lines_total: 3, lines_used: 2, lines_empty: 0, lines_dropped: 0, lines_truncated: 0,
    header_line: 'src_ip,cs1', column_names: ['src_ip', 'cs1'], detected_envelope: 'none', csv_delimiter: ',',
  },
  samples: [
    { ...sample('paste-1', '10.20.0.5,rule-1', 'x'), candidate_id: null, sender_ip: '' },
    { ...sample('paste-2', '<img src=x onerror=alert(1)>,rule-2', 'x'), candidate_id: null, sender_ip: '' },
  ],
  suggestion: {
    ...SUGGESTION,
    candidate_id: null,
    detected_format: 'csv',
    field_suggestions: [
      { source: 'col_1', source_label: 'src_ip', disposition: 'promote', target_path: 'src_endpoint.ip', flat_name: 'src_ip', transform: 'copy', confidence: 0.9, level: 'high', reasons: [{ kind: 'name_match', detail: 'searchIndex이 필드 이름과 같다' }] },
      { source: 'col_2', source_label: 'cs1', disposition: 'unmapped', target_path: null, flat_name: null, transform: 'copy', confidence: 0.3, level: 'low', reasons: [{ kind: 'name_alias', detail: '규칙에 맞는 필드가 없다 — 뜻을 확인한다' }] },
    ],
    mapping: {
      ...MAPPING,
      format: 'csv',
      fields: [
        { from: ['col_1'], disposition: 'promote', target_path: 'src_endpoint.ip', flat_name: 'src_ip', transform: 'copy' },
        { from: ['col_2'], disposition: 'unmapped', target_path: null, flat_name: null, transform: 'copy' },
      ],
    },
    sample_ids: ['paste-1', 'paste-2'],
  },
};

describe('새 형식: 샘플 붙여넣기 (J44)', () => {
  it('수락률은 제안이 보낸 줄 중 고치지 않은 줄의 비율이다', () => {
    const mapping = PASTED.suggestion.mapping;
    expect(acceptance(PASTED.suggestion, mapping, new Set())).toEqual({ suggested: 1, accepted: 1, ratio: 1 });
    expect(acceptance(PASTED.suggestion, mapping, new Set([0]))).toEqual({ suggested: 1, accepted: 0, ratio: 0 });
    expect(acceptance(null, mapping, new Set()).ratio).toBeNull();
  });

  it('초안 샘플은 앞에서부터 20건까지', () => {
    const many = Array.from({ length: 30 }, (_, index) => sample(`p${index}`, `a=${index}`));
    expect(draftSamplesFrom(many).map((entry) => entry.id)).toEqual(many.slice(0, 20).map((entry) => entry.id));
  });

  it('해시로 새 형식 화면을 연다', () => {
    expect(readView('#/system/ingestion/log-types?new=paste')).toEqual({ kind: 'paste' });
    expect(viewHref({ kind: 'paste' })).toBe('#/system/ingestion/log-types?new=paste');
  });

  it('붙여넣기 → 칸 분할·제안(근거·낮은 확신도) → 미리보기 → 저장, 수락률 표시', async () => {
    globalThis.location.hash = '#/system/ingestion/log-types?new=paste';
    let saved: { mapping: MappingDocument; samples: LogSample[]; candidate_id: string | null } | null = null;
    const calls = mockApi({
      'GET /api/v1/ingest/ocsf/classes': { body: CATALOG },
      'POST /api/v1/ingest/sample-suggestion': { body: PASTED },
      'POST /api/v1/ingest/mapping-preview': { body: PREVIEW },
      'POST /api/v1/ingest/log-types': (body) => {
        saved = body as typeof saved;
        return { status: 400, body: { type: 'urn:problem:common.bad-request', title: '테스트', status: 400, request_id: 'test-1' } };
      },
    });
    render(<OnboardingPage />);
    // 스트림은 열지 않는다(미등록 후보가 아니다).
    expect(FakeEventSource.latest()?.url ?? '').not.toContain('candidate_id');

    const submit = screen.getByRole('button', { name: '칸 나누고 제안 받기' }) as HTMLButtonElement;
    expect(submit.disabled).toBe(true);
    fireEvent.change(screen.getByLabelText('붙여넣을 샘플 로그'), { target: { value: 'src_ip,cs1\n10.20.0.5,rule-1\n' } });
    fireEvent.change(screen.getByPlaceholderText('예: 방화벽 허용 로그'), { target: { value: '방화벽 허용 로그' } });
    fireEvent.click(submit);

    await waitFor(() => expect(screen.getByRole('list', { name: '필드 매핑' })).toBeTruthy());
    const request = calls.find((call) => call.url.endsWith('/api/v1/ingest/sample-suggestion'))?.body;
    expect(request).toMatchObject({ listener: { protocol: 'udp', port: 514 }, log_name: '방화벽 허용 로그', csv_header: 'auto', format: null });

    // 나눈 결과와 칸 이름(col_N 옆), 근거 한 줄, 낮은 확신도 강조.
    expect(screen.getByLabelText('나눈 결과').textContent).toContain('샘플 2 / 줄 3');
    const low = screen.getByRole('listitem', { name: '필드 col_2' });
    expect(low.className).toContain('ob-field--low');
    expect(within(low).getByText('규칙에 맞는 필드가 없다 — 뜻을 확인한다')).toBeTruthy();
    expect(within(low).getByText(/cs1/)).toBeTruthy();
    // 붙여넣은 원본도 글자로만 그린다.
    expect(document.querySelector('img')).toBeNull();

    // 미리보기는 붙여넣은 샘플로 바로 돈다.
    await waitFor(() => expect(calls.some((call) => call.url.endsWith('/api/v1/ingest/mapping-preview'))).toBe(true));
    const previewCall = calls.find((call) => call.url.endsWith('/api/v1/ingest/mapping-preview'));
    expect((previewCall?.body as { samples: LogSample[] }).samples.map((entry) => entry.id)).toEqual(['paste-1', 'paste-2']);

    // 수락률: 제안이 보낸 1줄 중 1줄 그대로 → 100%. 고치면 0%.
    expect(screen.getByText('제안 수락률')).toBeTruthy();
    expect(screen.getByText('1/1줄')).toBeTruthy();
    fireEvent.change(within(screen.getByRole('listitem', { name: '필드 col_1' })).getByLabelText('col_1 처리'), { target: { value: 'unmapped' } });
    await waitFor(() => expect(screen.getByText('0/1줄')).toBeTruthy());

    // 저장: 이름은 로그 이름에서, 샘플은 붙여넣은 줄, 후보 없음.
    // 로그 이름 칸과 저장 카드의 "이름" 칸 둘 다 같은 값이다(이름 기본값 = 로그 이름).
    expect(screen.getAllByDisplayValue('방화벽 허용 로그')).toHaveLength(2);
    fireEvent.click(screen.getByRole('button', { name: '초안 저장' }));
    await waitFor(() => expect(saved).not.toBeNull());
    expect(saved!.candidate_id).toBeNull();
    expect(saved!.samples.map((entry) => entry.id)).toEqual(['paste-1', 'paste-2']);
  });
});
