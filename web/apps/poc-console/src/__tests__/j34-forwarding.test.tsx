/**
 * J34 System › Forwarding(access-forwarding.md ⑥⑦). 네트워크에 붙지 않는다(AGENTS.md §6).
 *
 * 고정하는 것: 목록·상태(끊김·보류 %·잃은 구간), 넓은 옆 패널 하나에서 만들기(템플릿 syslog TCP 514가 골라진 채 → 주소 → 장비 유형 → 미리 보기 자동 →
 * 테스트 → 저장, 화면 이동 0), 테스트 없이도 저장(AF-D5), forwarder 응답 없음, 읽기 관리자는 보기만, 범위 IR 조립.
 */
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ForwardRule, ForwardingStatus } from '@web/api-client';
import { ForwardingPage, panelFromHash } from '../forwarding/ForwardingPage.tsx';
import { blockReason, checkHost, draftOf, emptyDraft, scopeOf, specOf, worstState } from '../forwarding/model.ts';
import { App } from '../App.tsx';
import { SNAPSHOT } from './fixtures.ts';

interface Reply {
  readonly status: number;
  readonly body?: unknown;
}

const RULES: ForwardRule[] = [
  { rule_id: 3, tenant_id: 0, name: 'SIEM 전체 전송', enabled: true, stream: 'received', dest: { host: '10.0.5.20', port: 514, protocol: 'tcp' }, scope: null, format: { kind: 'raw' } },
  {
    rule_id: 7,
    tenant_id: 0,
    name: 'DDoS → SOC',
    enabled: true,
    stream: 'received',
    dest: { host: 'soc.example.com', port: 6514, protocol: 'tls' },
    scope: { op: 'in', field: 'device_type', values: [{ type: 'int32', value: 4 }] },
    format: { kind: 'syslog', syslog: { rfc: '5424', facility: 16 } },
  },
];

function status(now: number, down = false): ForwardingStatus {
  const metric = (ruleId: number, state: 'sending' | 'reconnecting') => ({
    rule_id: ruleId,
    state,
    eps: state === 'sending' ? 9_120 : 0,
    bytes_per_sec: state === 'sending' ? 3_700_000 : 0,
    e2e_latency_p95_ms: state === 'sending' ? 820 : null,
    lag_records: state === 'sending' ? 0 : 760_000,
    lag_seconds: state === 'sending' ? 0 : 240,
    hold_ratio: state === 'sending' ? 0 : 0.02,
    gaps_total: state === 'sending' ? 0 : 1,
    gaps:
      state === 'sending'
        ? []
        : [{ from_offset: 1, to_offset: 11_400_001, records: 11_400_000, from_time: '2026-12-24T01:00:02Z', to_time: '2026-12-24T01:58:40Z', detected_at: '2026-12-24T06:00:00Z', generation: null }],
    disconnected_since: state === 'sending' ? null : new Date(now - 4 * 60_000).toISOString(),
  });
  return {
    server_revision: 41,
    forwarders: [{ process: 'forwarder', applied_revision: down ? null : 41, state: down ? 'unknown' : 'in_sync' }],
    rules: RULES.map((rule) => ({
      rule_id: rule.rule_id,
      enabled: rule.enabled ?? true,
      collect_status: down ? 'unreachable' : 'ok',
      metrics: down ? null : metric(rule.rule_id, rule.rule_id === 7 ? 'reconnecting' : 'sending'),
    })),
  };
}

const TYPES = { device_types: [{ code: 1, name: 'NGFW', display_name: '방화벽', origin: 'builtin', retired: false, default_log_type_id: null, revision: null }, { code: 4, name: 'DDOS', display_name: 'DDoS 방어', origin: 'builtin', retired: false, default_log_type_id: null, revision: null }] };

function mockFetch(handler: (method: string, path: string, body: unknown) => Reply | undefined): ReturnType<typeof vi.fn> {
  const fn = vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
    const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
    const method = init?.method ?? 'GET';
    const body = init?.body === undefined ? undefined : JSON.parse(String(init.body));
    const reply = handler(method, url.pathname, body);
    if (reply === undefined) throw new Error(`테스트가 모르는 요청이다: ${method} ${url.pathname}`);
    return new Response(JSON.stringify(reply.body ?? {}), { status: reply.status, headers: { 'Content-Type': reply.status >= 400 ? 'application/problem+json' : 'application/json', 'X-Request-Id': 'test-1' } });
  });
  vi.stubGlobal('fetch', fn);
  return fn;
}

function common(method: string, path: string, down = false): Reply | undefined {
  const k = `${method} ${path}`;
  if (k === 'GET /api/v1/forwarding/rules') return { status: 200, body: { max_enabled_rules: 8, rules: RULES } };
  if (k === 'GET /api/v1/forwarding/status') return { status: 200, body: status(Date.now(), down) };
  if (k === 'GET /api/v1/device-types') return { status: 200, body: TYPES };
  if (k === 'GET /api/v1/devices') return { status: 200, body: { devices: [], page: { has_more: false, next_cursor: null } } };
  return undefined;
}

beforeEach(() => {
  globalThis.location.hash = '#/system/forwarding';
});
afterEach(() => {
  vi.unstubAllGlobals();
});

describe('System › Forwarding — 목록·상태 (⑥)', () => {
  it('숫자 띠와 규칙 표: 다시 연결 중·보류 %·잃은 구간이 보이고, 행을 누르면 옆 패널에 무슨 일·할 일', async () => {
    mockFetch((method, path) => common(method, path));
    render(<ForwardingPage />);
    expect(await screen.findByText('2 / 8')).toBeTruthy();
    const table = await screen.findByRole('table', { name: '전송 규칙' });
    await waitFor(() => expect(within(table).getByText(/다시 연결 중 · 4분/)).toBeTruthy());
    expect(within(table).getByText('2%')).toBeTruthy();
    expect(within(table).getByText(/1개 · 약 1,140만 건/)).toBeTruthy();
    expect(within(table).getByText('장비 유형: DDOS')).toBeTruthy();
    fireEvent.click(within(table).getByText('DDoS → SOC'));
    const panel = screen.getByRole('complementary', { name: '전송 규칙: DDoS → SOC' });
    expect(within(panel).getByText(/soc\.example\.com:6514\(TLS\)에 연결할 수 없다 — 4분째/)).toBeTruthy();
    expect(within(panel).getByRole('link', { name: '검색에서 열기' }).getAttribute('href')).toMatch(/^#\/search\?/);
  });

  it('forwarder가 답하지 않으면 0이 아니라 데이터 없음과 안내다', async () => {
    mockFetch((method, path) => common(method, path, true));
    render(<ForwardingPage />);
    expect(await screen.findByText(/지표를 기다리는 중 — forwarder가 답하지 않는다/)).toBeTruthy();
    const table = await screen.findByRole('table', { name: '전송 규칙' });
    expect(within(table).getAllByText('데이터 없음').length).toBe(2);
  });

  it('규칙이 없으면 템플릿 카드가 첫 클릭이다', async () => {
    mockFetch((method, path) => (`${method} ${path}` === 'GET /api/v1/forwarding/rules' ? { status: 200, body: { max_enabled_rules: 8, rules: [] } } : `${method} ${path}` === 'GET /api/v1/forwarding/status' ? { status: 200, body: { server_revision: 0, forwarders: [], rules: [] } } : common(method, path)));
    render(<ForwardingPage />);
    expect(await screen.findByText('아직 보내는 곳이 없다')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: /syslog TLS 6514/ }));
    const panel = screen.getByRole('complementary', { name: '새 전송' });
    expect(within(panel).getByRole('radio', { name: /syslog TLS 6514/ }).getAttribute('aria-checked')).toBe('true');
  });
});

describe('새 전송 — 넓은 옆 패널 하나 (⑦, FW-K1)', () => {
  it('템플릿이 골라진 채 열리고, 주소 → 장비 유형 → NGFW → 테스트 → 저장이 화면 이동 없이 끝난다', async () => {
    const calls: { method: string; path: string; body: unknown }[] = [];
    mockFetch((method, path, body) => {
      calls.push({ method, path, body });
      if (method === 'POST' && path === '/api/v1/forwarding/preview') {
        return { status: 200, body: { scanned_seconds: 60, scanned_records: 720_000, matched_records: 191_000, estimated_eps: 3_180, estimated_bytes_per_sec: 1_300_000, samples: [{ message: '<script>x</script> act=deny', size_bytes: 30, truncated: false }], notices: ['source_is_appliance', 'lf_sanitizes'] } };
      }
      if (method === 'POST' && path === '/api/v1/forwarding/test') return { status: 200, body: { attempted_at: '2026-12-25T00:00:00Z', result: 'ok', category: null, latency_ms: 12, messages_sent: 4 } };
      if (method === 'POST' && path === '/api/v1/forwarding/rules') {
        const created = { ...(body as ForwardRule), rule_id: 10, tenant_id: 0, name: '10.0.5.20 전송' };
        return { status: 201, body: created };
      }
      return common(method, path);
    });
    render(<ForwardingPage />);
    await screen.findByRole('table', { name: '전송 규칙' });
    const hashBefore = globalThis.location.hash;
    fireEvent.click(screen.getByRole('button', { name: '새 전송' }));
    const panel = screen.getByRole('complementary', { name: '새 전송' });
    expect(within(panel).getByRole('radio', { name: /syslog TCP 514/ }).getAttribute('aria-checked')).toBe('true');
    expect(within(panel).getByText('주소를 넣으면 저장할 수 있다')).toBeTruthy();
    fireEvent.change(within(panel).getByLabelText('주소'), { target: { value: '10.0.5.20' } });
    fireEvent.click(within(panel).getByRole('button', { name: '장비 유형' }));
    fireEvent.click(within(panel).getByRole('button', { name: /NGFW/ }));
    // 미리 보기는 0.5초 모아 자동으로 온다(AF-D6). 원문은 글자로만 보인다.
    expect(await within(panel).findByText(/일치 191,000건 · 예상 약 3,180 EPS · 1\.3 MB\/s/, undefined, { timeout: 2_000 })).toBeTruthy();
    expect(within(panel).getByText(/<script>x<\/script> act=deny/)).toBeTruthy();
    expect(panel.querySelector('script')).toBeNull();
    expect(within(panel).getByText(/출발지가 이 어플라이언스로 보인다/)).toBeTruthy();
    const previewBody = calls.filter((call) => call.path === '/api/v1/forwarding/preview').at(-1)?.body as { rule: { scope: unknown; dest: { port: number } } };
    expect(previewBody.rule.scope).toEqual({ op: 'in', field: 'device_type', values: [{ type: 'int32', value: 1 }] });
    expect(previewBody.rule.dest.port).toBe(514);
    fireEvent.click(within(panel).getByRole('button', { name: '테스트 전송' }));
    expect(await within(panel).findByText(/✓ 연결 성공, 4건 보냄 \(12 ms\)/)).toBeTruthy();
    fireEvent.click(within(panel).getByRole('button', { name: '저장하고 보내기 시작' }));
    const saved = await screen.findByText(/저장했다 — 지금부터의 장비 유형: NGFW 로그를 10\.0\.5\.20:514\(TCP\)로 보낸다/);
    // 클릭 수: 새 전송(1) + 주소 칸은 change로 넣어 누르지 않았다 → 장비 유형·NGFW·테스트·저장 = 5. 실제 사람 흐름은 주소 칸 누르기를 더해 6.
    expect(saved.textContent).toMatch(/클릭 5 · 걸린 시간 0:0\d \/ 2:00/);
    expect(screen.queryByRole('complementary', { name: '새 전송' })).toBeNull();
    expect(globalThis.location.hash.split('?')[0]).toBe(hashBefore.split('?')[0]);
  });

  it('테스트 없이도 저장할 수 있다(AF-D5)', async () => {
    mockFetch((method, path, body) => {
      if (method === 'POST' && path === '/api/v1/forwarding/preview') return { status: 503, body: { type: 'urn:problem:data.forwarding.forwarder-unavailable', title: 'forwarder가 응답하지 않는다', status: 503 } };
      if (method === 'POST' && path === '/api/v1/forwarding/rules') return { status: 201, body: { ...(body as ForwardRule), rule_id: 11, tenant_id: 0, name: '192.168.50.9 전송' } };
      return common(method, path);
    });
    render(<ForwardingPage />);
    await screen.findByRole('table', { name: '전송 규칙' });
    fireEvent.click(screen.getByRole('button', { name: '새 전송' }));
    const panel = screen.getByRole('complementary', { name: '새 전송' });
    fireEvent.change(within(panel).getByLabelText('주소'), { target: { value: '192.168.50.9' } });
    expect(within(panel).getByText('테스트 없이도 저장할 수 있다')).toBeTruthy();
    expect(await within(panel).findByText(/forwarder가 응답하지 않아 미리 보기·테스트를 할 수 없다/, undefined, { timeout: 2_000 })).toBeTruthy();
    fireEvent.click(within(panel).getByRole('button', { name: '저장하고 보내기 시작' }));
    expect(await screen.findByText(/테스트 전송 없이 저장/)).toBeTruthy();
  });
});

describe('읽기 관리자 — 보기만 (§1.2)', () => {
  it('새 전송·켜기/끄기·고치기·지우기가 없다', async () => {
    mockFetch((method, path) => {
      if (method === 'GET' && path === '/api/v1/session') {
        return { status: 200, body: { user: { id: 'u-103', login_id: 'view.soc', display_name: 'view.soc', email: null, kind: 'readonly' }, permissions: ['view'], must_change_password: false, kiosk: false, expires_at: '2099-01-01T00:00:00Z' } };
      }
      if (method === 'GET' && path === '/api/v1/ops/pipeline') return { status: 200, body: SNAPSHOT };
      if (method === 'GET' && path === '/api/v1/alerts') return { status: 200, body: { alerts: [], page: { has_more: false, next_cursor: null } } };
      return common(method, path);
    });
    render(<App authBypass={false} />);
    const table = await screen.findByRole('table', { name: '전송 규칙' });
    expect(screen.queryByRole('button', { name: '새 전송' })).toBeNull();
    expect(screen.getByText('읽기 관리자 — 보기만')).toBeTruthy();
    fireEvent.click(within(table).getByText('SIEM 전체 전송'));
    const panel = screen.getByRole('complementary', { name: '전송 규칙: SIEM 전체 전송' });
    expect(within(panel).queryByRole('button', { name: '고치기' })).toBeNull();
    expect(within(panel).queryByRole('button', { name: '끄기' })).toBeNull();
  });
});

describe('규칙 (forwarding/model.ts)', () => {
  it('주소 모양: IP 자리 0~255, 포트 1~65535, 공백·/ 금지, 이름은 다시 풀이', () => {
    expect(checkHost('10.0.5.20', '514').ok).toBe(true);
    expect(checkHost('10.0.5.256', '514').message).toBe('IP의 각 자리는 0~255');
    expect(checkHost('10.0.5', '514').message).toMatch(/IP 모양/);
    expect(checkHost('siem/x', '514').message).toMatch(/공백·\//);
    expect(checkHost('10.0.5.20', '70000').message).toBe('포트는 1~65535');
    expect(checkHost('siem.example.com', '514')).toEqual({ ok: true, message: '이름은 보낼 때마다 다시 풀이한다' });
  });

  it('기본 초안은 syslog TCP 514·원본 그대로·전체, 주소가 없으면 막힌 이유를 말한다', () => {
    const draft = emptyDraft();
    expect([draft.template, draft.protocol, draft.port, draft.format, draft.scopeKind]).toEqual(['tcp', 'tcp', '514', 'raw', 'all']);
    expect(blockReason(draft)).toBe('주소를 넣으면 저장할 수 있다');
    expect(blockReason({ ...draft, host: '10.0.5.20', scopeKind: 'device_type' })).toBe('장비 유형을 하나 이상 고른다');
    expect(blockReason({ ...draft, host: '10.0.5.20' })).toBeNull();
  });

  it('범위 IR과 본문: 장비 유형·장비는 in, 전체는 null, 기본 고급 칸은 보내지 않는다', () => {
    const draft = { ...emptyDraft('json'), host: '10.0.6.30', scopeKind: 'device' as const, deviceIds: [1, 2] };
    expect(scopeOf(draft)).toEqual({ op: 'in', field: 'device_id', values: [{ type: 'int64', value: 1 }, { type: 'int64', value: 2 }] });
    const spec = specOf(draft);
    expect(spec.format).toEqual({ kind: 'json', json: { include_raw: false } });
    expect(spec.advanced).toBeUndefined();
    expect(spec.name).toBeUndefined();
    // 저장된 규칙 → 고치기 초안 → 같은 범위.
    const back = draftOf({ ...spec, rule_id: 1, tenant_id: 0 } as ForwardRule);
    expect(back === null ? null : scopeOf(back)).toEqual(scopeOf(draft));
    // 화면이 만들 수 없는 조건식은 고치지 않는다.
    expect(draftOf({ ...spec, scope: { op: 'eq', field: 'action', value: { type: 'string', value: 'deny' } }, rule_id: 1, tenant_id: 0 } as ForwardRule)).toBeNull();
  });

  it('가장 나쁜 상태와 주소 패널 인자', () => {
    expect(worstState(['sending', 'catching_up', 'paused'])).toBe('catching_up');
    expect(worstState(['sending', 'reconnecting', 'error'])).toBe('reconnecting');
    expect(panelFromHash('#/system/forwarding?peek=rule:7')).toEqual({ kind: 'view', ruleId: 7 });
    expect(panelFromHash('#/system/forwarding?new=1')).toEqual({ kind: 'new', template: 'tcp' });
    expect(panelFromHash('#/system/forwarding?peek=rule:abc')).toBeNull();
  });
});
