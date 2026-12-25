/**
 * J41 System › 알람 룰·알림 채널·유지보수, 검색의 "이 검색으로 → 알람 룰 만들기". 네트워크에 붙지 않는다(AGENTS.md §6).
 *
 * 고정하는 것: 규칙(DSL → IR은 server `POST /api/v1/query/parse` — 여기서는 목 파서가 답한다(FC1)·조건 줄·칸 단위 기본값 되돌리기·실시간/주기 판정·덮어쓰기 본문·비밀 값은 바꿀 때만), 룰 목록 + 오른쪽 상세(기본 룰은 덮어쓰기만),
 * 검색 조건으로 룰 패널이 그 자리에서 열리고 7일 미리보기(진행 → 결과·환산)를 돌린 뒤 IR로 저장, 채널(메일 채널 없음 안내 → 만들기,
 * 시험 발송, 비밀 값 다시 안 보임), 유지보수 창 만들기(UTC로 보냄), 읽기 관리자는 보기만, 심각도 한국어(A27 보고).
 */
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiError, severityLabel, type AlertRule, type NotificationChannel } from '@web/api-client';
import { parseMockDsl } from '../../../../mock-server/src/dsl.ts';
import { HttpProblem } from '../../../../mock-server/src/problems.ts';
import {
  channelDraftOf,
  channelSpecOf,
  conditionOfError,
  conditionOfParse,
  differsFromDefaults,
  isEmptyOverride,
  resetOverrideField,
  emptyChannelDraft,
  estimateKind,
  irToRows,
  overrideDraftOf,
  overrideSpecOf,
  rowsToDsl,
  ruleDraftErrors,
  ruleSpecOf,
  emptyRuleDraft,
  windowSpecOf,
  NEW_EMAIL_CHANNEL_HREF,
} from '../alerting/model.ts';
import { RulesPage, rulePanelFromHash } from '../alerting/RulesPage.tsx';
import { ChannelsPage, channelPanelFromHash } from '../alerting/ChannelsPage.tsx';
import { MaintenancePage } from '../alerting/MaintenancePage.tsx';
import { SearchRuleMenu } from '../alerting/SearchRuleMenu.tsx';
import { NoMailChannel } from '../alerting/NoMailChannel.tsx';
import { makeLabeler } from '../content/shape.ts';
import { App } from '../App.tsx';
import { SNAPSHOT } from './fixtures.ts';

interface Reply {
  readonly status: number;
  readonly body?: unknown;
}

interface Call {
  readonly method: string;
  readonly path: string;
  readonly body: unknown;
}

const TYPES: Record<string, string> = { action: 'string', dst_port: 'int32', src_ip: 'ip', signature: 'string', url: 'string', severity: 'int32' };

const FIELDS = {
  fields: Object.entries(TYPES).map(([name, type]) => ({ name, type, tier: 'common', searchable: true })),
  page: { has_more: false, next_cursor: null },
};

const DEVICE_TYPES = { device_types: [{ code: 1, name: 'NGFW', display_name: '방화벽', origin: 'builtin', retired: false, default_log_type_id: null, revision: null }] };

function rule(partial: Partial<AlertRule> & Pick<AlertRule, 'id' | 'title'>): AlertRule {
  return {
    origin: 'builtin',
    kind: 'realtime',
    kind_reasons: [],
    rule_version: 1,
    help: null,
    description: null,
    applies_to: '*',
    scope: 'device',
    filter: { op: 'eq', field: 'action', value: { type: 'string', value: 'deny' } } as AlertRule['filter'],
    threshold: { window: '1m', count_gte: 1000 },
    group_by: ['src_ip'],
    clear_filter: null,
    aggregation: null,
    condition: null,
    evaluate_every: null,
    health: null,
    suppress: '15m',
    severity: 'high',
    auto_resolve: false,
    channels: [],
    enabled: true,
    override: null,
    status: { state: 'ok', keys_tracked: 3, key_limit: 10_000, message: null, last_fired_at: null },
    created_at: null,
    created_by: null,
    updated_at: null,
    updated_by: null,
    ...partial,
  };
}

const RULES: AlertRule[] = [
  rule({ id: 'fw.mass_block_same_src', title: '방화벽: 같은 출발지 대량 차단', applies_to: ['NGFW'], channels: ['ch-mail-soc'], threshold: { window: '1m', count_gte: 500 }, override: { channels: ['ch-mail-soc'], threshold: { window: '1m', count_gte: 500 } } }),
  rule({ id: 'sys.disk_low', title: '디스크 부족', kind: 'health', filter: null, threshold: null, group_by: [], scope: 'process', severity: 'medium', auto_resolve: true, health: { check: 'disk.usage' } as AlertRule['health'] }),
  rule({ id: 'user.1000', title: 'SSH 거부 몰림', origin: 'user', threshold: { window: '5m', count_gte: 50 }, severity: 'medium', channels: ['ch-mail-soc'] }),
];

const MAIL: NotificationChannel = {
  id: 'ch-mail-soc',
  name: '사내 메일',
  channel_type: 'email',
  enabled: true,
  email: { smtp_host: 'smtp.example.com', smtp_port: 587, starttls: true, username: 'relay-user', password_set: true, from_address: 'noreply@example.com', recipients: ['soc@example.com'] },
  last_test: null,
  created_at: null,
  updated_at: null,
};
const HOOK: NotificationChannel = { id: 'ch-webhook-chat', name: '메신저 Webhook', channel_type: 'webhook', enabled: true, webhook: { url: 'https://chat.example.com/hooks/soc', allow_http: false, header_names: ['Authorization'], signing_secret_set: true }, last_test: null };

const PREVIEW_RESULT = {
  notifications_total: 14,
  firings_total: 40,
  approximate: true,
  extrapolated: true,
  evaluated_range: { from: '2026-12-24T00:00:00Z', to: '2026-12-25T00:00:00Z', field: 'recv_time' },
  kind: 'realtime',
  kind_reasons: [],
  per_day: ['19', '20', '21', '22', '23', '24', '25'].map((d) => ({ date: `2026-12-${d}`, notifications: 2 })),
  top_keys: [{ group_values: [{ field: 'src_ip', value: '203.0.113.45' }], notifications: 7 }],
  examples: [{ at: '2026-12-24T03:00:00Z', group_values: [{ field: 'src_ip', value: '203.0.113.45' }], count: 77 }],
  from_rollup: false,
  took_ms: 62_000,
};

function mockFetch(handler: (method: string, path: string, body: unknown, search: URLSearchParams) => Reply | undefined): Call[] {
  const calls: Call[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
      const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
      const method = init?.method ?? 'GET';
      const body = init?.body === undefined ? undefined : JSON.parse(String(init.body));
      calls.push({ method, path: url.pathname, body });
      const reply = method === 'POST' && url.pathname === '/api/v1/query/parse' ? parseReply(body) : handler(method, url.pathname, body, url.searchParams);
      if (reply === undefined) throw new Error(`테스트가 모르는 요청이다: ${method} ${url.pathname}`);
      if (reply.status === 204) return new Response(null, { status: 204, headers: { 'X-Request-Id': 'test-1' } });
      return new Response(JSON.stringify(reply.body ?? {}), { status: reply.status, headers: { 'Content-Type': reply.status >= 400 ? 'application/problem+json' : 'application/json', 'X-Request-Id': 'test-1' } });
    }),
  );
  return calls;
}

/** DSL 해석(FC1): server 대신 목 파서(같은 문법 규칙 — spec/dsl)가 답한다. */
function parseReply(body: unknown): Reply {
  try {
    return { status: 200, body: { filter: parseMockDsl(String((body as { dsl?: unknown }).dsl ?? '')) } };
  } catch (cause) {
    if (cause instanceof HttpProblem) return { status: cause.status, body: cause.toBody('test-1') };
    throw cause;
  }
}

/** 화면이 받는 parse 결과와 같은 조건 상태(테스트용 — 목 파서를 바로 부른다). */
function parsed(dsl: string) {
  try {
    return conditionOfParse(parseMockDsl(dsl));
  } catch (cause) {
    if (cause instanceof HttpProblem) return conditionOfError(new ApiError(cause.status, cause.toBody('t'), 't'));
    throw cause;
  }
}

function common(method: string, path: string, channels: readonly NotificationChannel[] = [MAIL, HOOK]): Reply | undefined {
  const k = `${method} ${path}`;
  if (k === 'GET /api/v1/alert-rules') return { status: 200, body: { rules: RULES, page: { has_more: false, next_cursor: null } } };
  if (k === 'GET /api/v1/notification-channels') return { status: 200, body: { channels } };
  if (k === 'GET /api/v1/device-types') return { status: 200, body: DEVICE_TYPES };
  if (k === 'GET /api/v1/logs/fields') return { status: 200, body: FIELDS };
  if (k === 'GET /api/v1/devices') return { status: 200, body: { devices: [{ id: 4, name: 'branch-fw-07', deleted_at: null }], page: { has_more: false, next_cursor: null } } };
  return undefined;
}

beforeEach(() => {
  globalThis.location.hash = '#/system/alerting/rules';
});
afterEach(() => {
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

describe('규칙 (alerting/model.ts)', () => {
  it('parse 결과 → 조건: null은 조건 없음, 400은 server 문장과 열, 닿지 않으면 "확인할 수 없다"', () => {
    expect(conditionOfParse(null)).toEqual({ kind: 'empty' });
    expect(conditionOfParse({ op: 'exists', field: 'url' })).toEqual({ kind: 'ok', filter: { op: 'exists', field: 'url' } });
    const problem = { type: 'urn:problem:data.query.dsl-parse-error', title: 'x', status: 400, detail: 'AND 뒤에 조건이 없다', errors: [{ column: 15, reason: '조건이 와야 한다' }] };
    expect(conditionOfError(new ApiError(400, problem, 'r'))).toEqual({ kind: 'error', message: '조건이 와야 한다', column: 15 });
    expect(conditionOfError(new ApiError(400, { ...problem, errors: [] }, 'r'))).toEqual({ kind: 'error', message: 'AND 뒤에 조건이 없다', column: null });
    expect(conditionOfError(new TypeError('fetch failed'))).toMatchObject({ kind: 'error', column: null, message: expect.stringContaining('확인할 수 없다') });
    // 해석 중에는 저장을 막는다.
    expect(ruleDraftErrors(emptyRuleDraft({ title: 'x' }), { kind: 'checking' })['condition']?.[0]).toMatch(/확인하는 중/);
    expect(parsed('action = deny dst_port = 22')).toMatchObject({ kind: 'error' });
    expect(parsed('  ')).toEqual({ kind: 'empty' });
  });

  it('조건 줄 ↔ DSL: AND로 이은 단순 비교만 줄이 된다. 값은 따옴표로', () => {
    const check = parsed('action IN ("deny", "drop") AND dst_port = 22');
    const rows = check.kind === 'ok' ? irToRows(check.filter) : null;
    expect(rows).toEqual([
      { field: 'action', op: 'in', value: 'deny, drop' },
      { field: 'dst_port', op: 'eq', value: '22' },
    ]);
    expect(rowsToDsl(rows ?? [])).toBe('action IN ("deny", "drop") AND dst_port = "22"');
    expect(rowsToDsl([{ field: 'url', op: 'contains', value: 'a"b' }, { field: '', op: 'eq', value: 'x' }, { field: 'src_ip', op: 'exists', value: '' }])).toBe('url contains "a\\"b" AND _exists_ : src_ip');
    const or = parsed('action = deny OR action = drop');
    expect(or.kind === 'ok' ? irToRows(or.filter) : 'x').toBeNull();
  });

  it('실시간/주기 안내: 정규식·일반 와일드카드·창 15분 초과·묶음 키 3개 이상이면 주기', () => {
    expect(estimateKind({ op: 'eq', field: 'action' }, '5m', ['src_ip']).kind).toBe('realtime');
    expect(estimateKind({ op: 'wildcard', field: 'url', pattern: 'login*' }, '15m', []).kind).toBe('realtime');
    expect(estimateKind({ op: 'and', nodes: [{ op: 'regex', field: 'url', pattern: 'a' }, { op: 'wildcard', field: 'url', pattern: '*a?' }] }, '30m', ['a', 'b', 'c']).reasons).toEqual(['regex', 'wildcard_form', 'window_too_long', 'too_many_group_keys']);
  });

  it('룰 본문: 조건이 없으면 저장하지 않는다. 모든 유형이면 applies_to "*"', () => {
    const empty = emptyRuleDraft({ title: 'x' });
    expect(ruleDraftErrors(empty, parsed(''))['condition']?.[0]).toMatch(/조건을 하나 이상/);
    const draft = emptyRuleDraft({ title: ' SSH ', dsl: 'dst_port = 22', countGte: '50', groupBy: ['src_ip'] });
    const spec = ruleSpecOf(draft, parsed(draft.dsl));
    expect(spec).toMatchObject({ title: 'SSH', applies_to: '*', threshold: { window: '5m', count_gte: 50 }, group_by: ['src_ip'], filter: { op: 'eq', field: 'dst_port', value: { type: 'int64', value: 22 } } });
    expect(ruleDraftErrors({ ...draft, countGte: '0' }, parsed(draft.dsl))['threshold']).toBeDefined();
  });

  it('덮어쓰기 본문: 있던 덮어쓰기는 다시 보내고 바꾼 칸을 더한다(전체 바꾸기)', () => {
    const fw = RULES[0] as AlertRule;
    const draft = { ...overrideDraftOf(fw), enabled: false, suppress: '1h' };
    expect(overrideSpecOf(draft, fw)).toEqual({ channels: ['ch-mail-soc'], threshold: { window: '1m', count_gte: 500 }, enabled: false, suppress: '1h' });
    expect(overrideSpecOf(overrideDraftOf(RULES[1] as AlertRule), RULES[1] as AlertRule)).toEqual({});
  });

  it('칸 단위 되돌리기(FC1): defaults가 있으면 기본값과 다른 칸만 싣고, 되돌린 칸은 빠지고, 다 되돌리면 빈 본문(지우기)', () => {
    const fw = { ...(RULES[0] as AlertRule), defaults: { enabled: true, threshold: { window: '1m', count_gte: 100 }, suppress: '15m', channels: [], health_params: null, health_levels: null } };
    const draft = { ...overrideDraftOf(fw), suppress: '1h' };
    expect(differsFromDefaults(draft, fw)).toEqual({ enabled: false, threshold: true, suppress: true, channels: true });
    expect(overrideSpecOf(draft, fw)).toEqual({ channels: ['ch-mail-soc'], threshold: { window: '1m', count_gte: 500 }, suppress: '1h' });
    const noThreshold = resetOverrideField(draft, fw, 'threshold');
    expect(noThreshold.countGte).toBe('100');
    expect(overrideSpecOf(noThreshold, fw)).toEqual({ channels: ['ch-mail-soc'], suppress: '1h' });
    const all = (['threshold', 'suppress', 'channels', 'enabled'] as const).reduce((current, field) => resetOverrideField(current, fw, field), draft);
    expect(isEmptyOverride(overrideSpecOf(all, fw))).toBe(true);
    // 옛 server(defaults 없음)는 칸 단위 되돌리기가 없다.
    expect(differsFromDefaults(draft, RULES[0] as AlertRule)).toEqual({ enabled: false, threshold: false, suppress: false, channels: false });
  });

  it('채널 본문: 비밀 값은 "바꾸기"를 눌렀을 때만 싣는다(생략 = 그대로)', () => {
    const kept = channelSpecOf(channelDraftOf(MAIL));
    expect(kept.email).not.toHaveProperty('password');
    expect(channelSpecOf({ ...channelDraftOf(MAIL), password: '' }).email?.password).toBe('');
    const hook = channelSpecOf(channelDraftOf(HOOK));
    expect(hook.webhook).not.toHaveProperty('signing_secret');
    expect(hook.webhook).not.toHaveProperty('headers');
    const fresh = channelSpecOf({ ...emptyChannelDraft('email'), name: 'm', smtpHost: 'mx', fromAddress: 'a@example.com', recipients: 'a@example.com, b@example.com\nc@example.com' });
    expect(fresh.email?.recipients).toEqual(['a@example.com', 'b@example.com', 'c@example.com']);
  });

  it('유지보수 창 본문: 전체면 대상 없음, 시각은 UTC', () => {
    const spec = windowSpecOf({ scope: 'tenant', scopeId: 'ignored', startsAt: '2026-12-26T01:00', endsAt: '2026-12-26T03:00', reason: ' ' });
    expect(spec.scope_type).toBeNull();
    expect(spec.scope_id).toBeNull();
    expect(spec.reason).toBeNull();
    expect(spec.ends_at).toMatch(/Z$/);
    expect(Date.parse(spec.ends_at) - Date.parse(spec.starts_at)).toBe(2 * 3_600_000);
  });

  it('주소: ?rule=·?new=1, 채널 ?new=email, 모르는 값은 무시', () => {
    expect(rulePanelFromHash('#/system/alerting/rules?rule=fw.mass_block_same_src')).toEqual({ kind: 'view', ruleId: 'fw.mass_block_same_src' });
    expect(rulePanelFromHash('#/system/alerting/rules?rule=../x')).toBeNull();
    expect(channelPanelFromHash(NEW_EMAIL_CHANNEL_HREF)).toEqual({ kind: 'new', type: 'email' });
  });
});

describe('심각도 한국어 (A27 보고 — 한 곳의 표)', () => {
  it('알람 이름(high)과 로그 번호(4)가 같은 글자, 위젯 라벨도', () => {
    expect(severityLabel('high')).toBe('높음');
    expect(severityLabel(4)).toBe('높음');
    expect(severityLabel('critical')).toBe('심각');
    expect(severityLabel('nope')).toBeNull();
    const labeler = makeLabeler(new Map([['severity', { name: 'severity', key_type: 'int64', entries: [{ code: 4, label: 'high' }] } as never]]));
    expect(labeler.label('severity', 'high')).toBe('높음');
    expect(labeler.label('severity', 4)).toBe('높음');
    expect(labeler.tone('severity', 'critical')).toBe('critical');
    // 같은 알람 위젯의 처리 상태도 영문 열거 값이 아니라 알람 화면과 같은 말로.
    expect(labeler.label('handling_state', 'assigned')).toBe('담당');
    expect(labeler.label('condition_state', 'active')).toBe('진행 중');
  });
});

describe('System › 알람 룰 — 목록 + 오른쪽 상세', () => {
  it('기본·사용자 룰, 종류·임계·채널. 기본 룰 고치기는 덮어쓰기(켜기·끄기·임계·억제·채널)만, PUT override', async () => {
    const calls = mockFetch((method, path, body) => {
      if (method === 'PUT' && path === '/api/v1/alert-rules/fw.mass_block_same_src/override') return { status: 200, body: { ...RULES[0], ...(body as object), suppress: '1h', override: body } };
      return common(method, path);
    });
    render(<RulesPage />);
    const table = await screen.findByRole('table', { name: '알람 룰' });
    await waitFor(() => expect(within(table).getByText('방화벽: 같은 출발지 대량 차단')).toBeTruthy());
    expect(within(table).getByText('기본 · 덮어씀')).toBeTruthy();
    expect(within(table).getAllByText('실시간(5초)').length).toBeGreaterThan(0);
    expect(within(table).getByText('1분 동안 500건 이상')).toBeTruthy();
    expect(within(table).getAllByText('높음').length).toBeGreaterThan(0);
    fireEvent.click(within(table).getByText('방화벽: 같은 출발지 대량 차단'));
    const panel = screen.getByRole('complementary', { name: '알람 룰: 방화벽: 같은 출발지 대량 차단' });
    expect(within(panel).queryByRole('button', { name: '지우기…' })).toBeNull();
    expect(within(panel).getByRole('button', { name: '기본값으로 되돌리기' })).toBeTruthy();
    fireEvent.click(within(panel).getByRole('button', { name: '고치기' }));
    const editor = screen.getByRole('complementary', { name: '기본 룰 덮어쓰기: 방화벽: 같은 출발지 대량 차단' });
    fireEvent.change(within(editor).getByRole('combobox', { name: '억제 창' }), { target: { value: '1h' } });
    fireEvent.click(within(editor).getByRole('button', { name: '저장' }));
    await waitFor(() => expect(calls.some((call) => call.method === 'PUT')).toBe(true));
    expect(calls.find((call) => call.method === 'PUT')?.body).toEqual({ channels: ['ch-mail-soc'], threshold: { window: '1m', count_gte: 500 }, suppress: '1h' });
    expect(await screen.findByText(/덮어썼다/)).toBeTruthy();
  });

  it('사용자 룰은 지우기(확인 뒤 DELETE), 켜기·끄기는 PUT 전체(조건 IR 그대로)', async () => {
    const calls = mockFetch((method, path, body) => {
      if (method === 'PUT' && path === '/api/v1/alert-rules/user.1000') return { status: 200, body: { ...RULES[2], ...(body as object) } };
      if (method === 'DELETE' && path === '/api/v1/alert-rules/user.1000') return { status: 204 };
      return common(method, path);
    });
    globalThis.location.hash = '#/system/alerting/rules?rule=user.1000';
    render(<RulesPage />);
    const panel = await screen.findByRole('complementary', { name: '알람 룰: SSH 거부 몰림' });
    fireEvent.click(within(panel).getByRole('button', { name: '끄기' }));
    await waitFor(() => expect(calls.some((call) => call.method === 'PUT')).toBe(true));
    expect(calls.find((call) => call.method === 'PUT')?.body).toMatchObject({ enabled: false, filter: RULES[2]?.filter, threshold: { window: '5m', count_gte: 50 } });
    const again = await screen.findByRole('complementary', { name: '알람 룰: SSH 거부 몰림' });
    fireEvent.click(within(again).getByRole('button', { name: '지우기…' }));
    fireEvent.click(within(again).getByRole('button', { name: '지우기' }));
    await waitFor(() => expect(calls.some((call) => call.method === 'DELETE')).toBe(true));
  });
});

describe('검색에서 룰 만들기 (이 검색으로 → 알람 룰 만들기)', () => {
  it('그 자리에서 룰 패널이 검색 조건으로 열리고, 7일 미리보기(진행 → 환산 결과) 뒤 IR로 저장한다', async () => {
    let polls = 0;
    const calls = mockFetch((method, path, body) => {
      if (method === 'POST' && path === '/api/v1/alert-rules/preview') return { status: 202, body: { id: 'job-1', kind: 'alerting.preview', state: 'running', created_at: '2026-12-25T00:00:00Z', progress: { done: 1, total: 4, unit: 'rows' } } };
      if (method === 'GET' && path === '/api/v1/jobs/job-1') {
        polls += 1;
        return polls < 2
          ? { status: 200, body: { id: 'job-1', kind: 'alerting.preview', state: 'running', created_at: '2026-12-25T00:00:00Z', progress: { done: 2, total: 4, unit: 'rows' } } }
          : { status: 200, body: { id: 'job-1', kind: 'alerting.preview', state: 'succeeded', created_at: '2026-12-25T00:00:00Z', result: PREVIEW_RESULT } };
      }
      if (method === 'POST' && path === '/api/v1/alert-rules') return { status: 201, body: rule({ ...(body as AlertRule), id: 'user.1001', origin: 'user' }) };
      return common(method, path);
    });
    render(<SearchRuleMenu dsl='(action IN ("deny", "drop")) AND dst_port = "22"' deviceTypes={['NGFW']} />);
    fireEvent.click(screen.getByRole('button', { name: /이 검색으로/ }));
    fireEvent.click(screen.getByRole('button', { name: '이 검색 조건으로 알람 룰 만들기' }));
    const panel = await screen.findByRole('complementary', { name: '새 알람 룰' });
    expect(within(panel).getByText(/검색 조건으로/)).toBeTruthy();
    // 조건 줄로 펴진다(괄호 AND도 펴서). 장비 유형은 범위의 NGFW. 필드 칸은 필드 목록(datalist)이 붙어 combobox다.
    await waitFor(() => expect((within(panel).getByRole('combobox', { name: '조건 1 필드' }) as HTMLInputElement).value).toBe('action'));
    expect((within(panel).getByRole('textbox', { name: '조건 2 값' }) as HTMLInputElement).value).toBe('22');
    await waitFor(() => expect(within(panel).getByRole('button', { name: '방화벽' }).getAttribute('aria-pressed')).toBe('true'));
    expect(within(panel).getByText('저장하면 실시간(5초)')).toBeTruthy();
    fireEvent.change(within(panel).getByRole('textbox', { name: '건수 임계' }), { target: { value: '50' } });
    fireEvent.change(within(panel).getByRole('combobox', { name: '묶음 키 더하기' }), { target: { value: 'src_ip' } });
    fireEvent.click(within(panel).getByRole('button', { name: '더하기' }));

    fireEvent.click(within(panel).getByRole('button', { name: '7일 미리보기' }));
    expect(await within(panel).findByRole('progressbar', { name: '미리보기 진행' })).toBeTruthy();
    expect(await within(panel).findByText('14번', {}, { timeout: 4000 })).toBeTruthy();
    expect(within(panel).getByText('환산')).toBeTruthy();
    expect(within(panel).getByText(/24시간.*7일로 환산/)).toBeTruthy();
    expect(within(panel).getAllByText('src_ip=203.0.113.45').length).toBe(2); // 가장 많이 걸린 키 + 처음 몇 건
    const sent = calls.find((call) => call.path === '/api/v1/alert-rules/preview')?.body as { rule: Record<string, unknown>; days: number };
    expect(sent.days).toBe(7);
    expect(sent.rule['applies_to']).toEqual(['NGFW']);

    fireEvent.click(within(panel).getByRole('button', { name: '룰 만들기' }));
    await waitFor(() => expect(calls.some((call) => call.method === 'POST' && call.path === '/api/v1/alert-rules')).toBe(true));
    const created = calls.find((call) => call.method === 'POST' && call.path === '/api/v1/alert-rules')?.body as Record<string, unknown>;
    expect(created['filter']).toEqual({
      op: 'and',
      nodes: [
        { op: 'in', field: 'action', values: [{ type: 'string', value: 'deny' }, { type: 'string', value: 'drop' }] },
        { op: 'eq', field: 'dst_port', value: { type: 'int64', value: 22 } },
      ],
    });
    expect(created['threshold']).toEqual({ window: '5m', count_gte: 50 });
    expect(created['group_by']).toEqual(['src_ip']);
    expect(await screen.findByRole('link', { name: '알람 룰에서 보기' })).toBeTruthy();
    expect(screen.queryByRole('complementary', { name: '새 알람 룰' })).toBeNull();
  });

  it('조건이 없으면 메뉴 항목을 누를 수 없다', () => {
    mockFetch((method, path) => common(method, path));
    render(<SearchRuleMenu dsl="" deviceTypes={[]} />);
    fireEvent.click(screen.getByRole('button', { name: /이 검색으로/ }));
    expect((screen.getByRole('button', { name: /알람 룰 만들기 — 조건이 없다/ }) as HTMLButtonElement).disabled).toBe(true);
  });
});

describe('System › 알림 채널', () => {
  it('메일 채널이 없으면 안내 → 만들기 패널, 비밀번호 칸은 type=password, 만들면 시험 발송으로 확인', async () => {
    const created: NotificationChannel = { ...MAIL, id: 'ch-email-1', name: '보안팀 메일', email: { ...MAIL.email!, password_set: false } };
    const calls = mockFetch((method, path) => {
      if (method === 'POST' && path === '/api/v1/notification-channels') return { status: 201, body: created };
      if (method === 'POST' && path === '/api/v1/notification-channels/ch-email-1/test') return { status: 200, body: { result: 'failed', category: 'auth_failed', status_code: 535, latency_ms: 210, attempted_at: '2026-12-25T00:00:00Z', message: null } };
      return common(method, path, calls.some((call) => call.method === 'POST') ? [HOOK, created] : [HOOK]);
    });
    globalThis.location.hash = '#/system/alerting/channels';
    render(<ChannelsPage />);
    expect(await screen.findByText(/메일 채널이 없다/)).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: '메일 채널 만들기' }));
    const editor = screen.getByRole('complementary', { name: '새 메일 채널' });
    const inputs = within(editor).getAllByRole('textbox');
    fireEvent.change(inputs[0] as HTMLElement, { target: { value: '보안팀 메일' } });
    fireEvent.change(within(editor).getByPlaceholderText(/smtp.example.com/), { target: { value: '10.0.1.25' } });
    fireEvent.change(within(editor).getByPlaceholderText('예: alerts@example.com'), { target: { value: 'alerts@example.com' } });
    fireEvent.change(within(editor).getByPlaceholderText('soc@example.com'), { target: { value: 'soc@example.com' } });
    expect(editor.querySelector('input[type="password"]')).not.toBeNull();
    fireEvent.click(within(editor).getByRole('button', { name: '만들기' }));
    await waitFor(() => expect(calls.some((call) => call.method === 'POST' && call.path === '/api/v1/notification-channels')).toBe(true));
    const body = calls.find((call) => call.method === 'POST')?.body as { email: Record<string, unknown> };
    expect(body.email).toMatchObject({ smtp_host: '10.0.1.25', smtp_port: 587, from_address: 'alerts@example.com', recipients: ['soc@example.com'] });
    const panel = await screen.findByRole('complementary', { name: '알림 채널: 보안팀 메일' });
    fireEvent.click(within(panel).getByRole('button', { name: '시험 발송' }));
    expect(await within(panel).findByText(/인증에 실패했다/)).toBeTruthy();
  });

  it('고치기: 서명 키·헤더 값은 "저장됨"으로만 보이고, 바꾸기를 누르지 않으면 보내지 않는다', async () => {
    const calls = mockFetch((method, path, body) => {
      if (method === 'PUT' && path === '/api/v1/notification-channels/ch-webhook-chat') return { status: 200, body: { ...HOOK, ...(body as object) } };
      return common(method, path);
    });
    globalThis.location.hash = '#/system/alerting/channels?channel=ch-webhook-chat';
    render(<ChannelsPage />);
    const panel = await screen.findByRole('complementary', { name: '알림 채널: 메신저 Webhook' });
    expect(within(panel).getByText('저장됨(다시 보이지 않는다)')).toBeTruthy();
    fireEvent.click(within(panel).getByRole('button', { name: '고치기' }));
    const editor = screen.getByRole('complementary', { name: '알림 채널 고치기: 메신저 Webhook' });
    expect(within(editor).getAllByText(/저장됨 — 다시 보이지 않는다|값은 다시 보이지 않는다/).length).toBeGreaterThan(0);
    fireEvent.click(within(editor).getByRole('button', { name: '저장' }));
    await waitFor(() => expect(calls.some((call) => call.method === 'PUT')).toBe(true));
    const sent = calls.find((call) => call.method === 'PUT')?.body as { webhook: Record<string, unknown> };
    expect(sent.webhook).toEqual({ url: 'https://chat.example.com/hooks/soc', allow_http: false });
  });

  it('룰이 쓰는 채널은 지우기 거절(409)을 사람 말로', async () => {
    mockFetch((method, path) => {
      if (method === 'DELETE') return { status: 409, body: { type: 'urn:problem:data.alerting.channel-in-use', title: '룰이 쓰는 채널은 지울 수 없다', status: 409 } };
      return common(method, path);
    });
    globalThis.location.hash = '#/system/alerting/channels?channel=ch-mail-soc';
    render(<ChannelsPage />);
    const panel = await screen.findByRole('complementary', { name: '알림 채널: 사내 메일' });
    await waitFor(() => expect(within(panel).getByRole('link', { name: 'SSH 거부 몰림' })).toBeTruthy());
    fireEvent.click(within(panel).getByRole('button', { name: '지우기…' }));
    fireEvent.click(within(panel).getByRole('button', { name: '지우기' }));
    expect(await within(panel).findByText(/룰이 이 채널로 보내고 있어 지우지 않았다/)).toBeTruthy();
  });
});

describe('보고서(J40) "메일 서버가 없다" → 채널 화면', () => {
  it('안내 옆 링크가 새 메일 채널 패널을 바로 연다', () => {
    render(<NoMailChannel />);
    expect(screen.getByRole('link', { name: /메일 채널 만들기/ }).getAttribute('href')).toBe('#/system/alerting/channels?new=email');
  });
});

describe('System › 유지보수', () => {
  it('새 창: 장비를 골라 시작·끝, 만들면 UTC로 보낸다', async () => {
    const calls = mockFetch((method, path, body) => {
      if (method === 'GET' && path === '/api/v1/maintenance-windows') return { status: 200, body: { windows: [], page: { has_more: false, next_cursor: null } } };
      if (method === 'POST' && path === '/api/v1/maintenance-windows') return { status: 201, body: { id: 9, ...(body as object), state: 'scheduled', created_at: '2026-12-25T00:00:00Z', created_by: { kind: 'user', id: 'u-101', display_name: 'kim.sec' }, updated_at: null } };
      return common(method, path);
    });
    globalThis.location.hash = '#/system/alerting/maintenance?new=1';
    render(<MaintenancePage />);
    const editor = await screen.findByRole('complementary', { name: '새 유지보수 창' });
    await waitFor(() => expect(within(editor).getByRole('option', { name: 'branch-fw-07 (#4)' })).toBeTruthy());
    fireEvent.change(within(editor).getByRole('combobox'), { target: { value: '4' } });
    fireEvent.change(within(editor).getByPlaceholderText('예: 방화벽 교체'), { target: { value: '펌웨어 올리기' } });
    fireEvent.click(within(editor).getByRole('button', { name: '만들기' }));
    await waitFor(() => expect(calls.some((call) => call.method === 'POST')).toBe(true));
    const body = calls.find((call) => call.method === 'POST')?.body as Record<string, string>;
    expect(body['scope_type']).toBe('device');
    expect(body['scope_id']).toBe('4');
    expect(body['reason']).toBe('펌웨어 올리기');
    expect(Date.parse(body['ends_at'] ?? '') - Date.parse(body['starts_at'] ?? '')).toBe(2 * 3_600_000);
    expect(await screen.findByText(/만들었다 — 장비 branch-fw-07/)).toBeTruthy();
  });
});

describe('읽기 관리자 — 보기만', () => {
  it('새 룰·켜기/끄기·고치기가 없다(메뉴로 들어와도)', async () => {
    mockFetch((method, path) => {
      if (method === 'GET' && path === '/api/v1/session') {
        return { status: 200, body: { user: { id: 'u-103', login_id: 'view.soc', display_name: 'view.soc', email: null, kind: 'readonly' }, permissions: ['view'], must_change_password: false, kiosk: false, expires_at: '2099-01-01T00:00:00Z' } };
      }
      if (method === 'GET' && path === '/api/v1/ops/pipeline') return { status: 200, body: SNAPSHOT };
      if (method === 'GET' && path === '/api/v1/alerts') return { status: 200, body: { alerts: [], page: { has_more: false, next_cursor: null } } };
      return common(method, path);
    });
    await act(async () => {
      render(<App authBypass={false} />);
    });
    const table = await screen.findByRole('table', { name: '알람 룰' });
    expect(screen.queryByRole('button', { name: '새 룰' })).toBeNull();
    expect(screen.getByText('읽기 관리자 — 보기만')).toBeTruthy();
    await waitFor(() => expect(within(table).getByText('SSH 거부 몰림')).toBeTruthy());
    fireEvent.click(within(table).getByText('SSH 거부 몰림'));
    const panel = screen.getByRole('complementary', { name: '알람 룰: SSH 거부 몰림' });
    expect(within(panel).queryByRole('button', { name: '고치기' })).toBeNull();
    expect(within(panel).queryByRole('button', { name: '끄기' })).toBeNull();
  });
});
