/**
 * 계정·감사·전송 목(J34)이 access.yaml·audit.yaml·forwarding.yaml을 지키는지 — 응답 모양, 거절(권한·상한·범위 연산), 세션 상황.
 * 네트워크에 의존하지 않는다(AGENTS.md §6). 비밀번호 모양 상수를 두지 않는다 — 입력은 그때그때 만든다.
 */
import { describe, expect, it } from 'vitest';
import { buildSpecValidators, type SpecFile } from '../spec-schemas.ts';
import { AccessStore, type SessionMode } from '../access.ts';
import { routeJ34, type J34Stores } from '../access-routes.ts';
import { AuditStore, csvCell } from '../audit.ts';
import { ForwardingStore, type ForwardingMode } from '../forwarding.ts';
import { HttpProblem } from '../problems.ts';
import { MockState } from '../state.ts';

const spec = buildSpecValidators();
const NOW_MS = Date.parse('2026-12-01T00:00:00Z');

function check(file: SpecFile, schema: string, value: unknown): void {
  const validate = spec.validator(file, schema);
  expect(validate(value), `${file}#${schema}: ${spec.explain(validate)}`).toBe(true);
}

function stores(mode: SessionMode = 'superadmin', forwarding: ForwardingMode = 'normal'): J34Stores {
  const state = new MockState(undefined, NOW_MS);
  const audit = new AuditStore(() => NOW_MS, NOW_MS);
  const access = new AccessStore(NOW_MS, mode, (entry) => audit.record(entry));
  return { access, audit, forwarding: new ForwardingStore(NOW_MS, forwarding, () => state.events) };
}

async function call(s: J34Stores, method: string, path: string, body?: unknown): Promise<{ status: number; body?: unknown; problem?: HttpProblem }> {
  try {
    const result = await routeJ34(s, method, new URL(path, 'http://mock'), async () => body, NOW_MS);
    if (result === null) throw new Error(`경로가 없다: ${method} ${path}`);
    return { status: result.status, body: result.body };
  } catch (cause) {
    if (cause instanceof HttpProblem) return { status: cause.status, problem: cause };
    throw cause;
  }
}

let seq = 0;
const fresh = (): string => `Qw7-${Date.now().toString(36)}x${(seq += 1)}`;

describe('세션·로그인 (access.yaml)', () => {
  it('admin은 바로 세션이 있고, none은 401 → 로그인하면 세션이 생긴다', async () => {
    const admin = stores('admin');
    const session = await call(admin, 'GET', '/api/v1/session');
    check('access.yaml', 'SessionInfo', session.body);
    const none = stores('none');
    expect((await call(none, 'GET', '/api/v1/session')).status).toBe(401);
    const login = await call(none, 'POST', '/api/v1/session', { login_id: 'admin', password: fresh() });
    expect(login.status).toBe(200);
    check('access.yaml', 'SessionInfo', login.body);
    // 첫 테스트가 목 로그를 만들고 스키마를 컴파일한다 — 다른 패키지 테스트와 함께 돌면 5초를 넘을 수 있다.
  }, 30_000);

  it('없는 ID·비활성은 같은 401, 잠긴 계정은 403 account-locked', async () => {
    const s = stores('none');
    expect((await call(s, 'POST', '/api/v1/session', { login_id: 'nobody', password: fresh() })).problem?.type).toBe('urn:problem:platform.iam.invalid-credentials');
    expect((await call(s, 'POST', '/api/v1/session', { login_id: 'old.ops', password: fresh() })).problem?.type).toBe('urn:problem:platform.iam.invalid-credentials');
    expect((await call(s, 'POST', '/api/v1/session', { login_id: 'lee.soc', password: fresh() })).problem?.type).toBe('urn:problem:platform.iam.account-locked');
  });

  it('첫 로그인(first)은 비밀번호를 바꾸기 전엔 다른 경로가 403 password-change-required', async () => {
    const s = stores('first');
    expect(((await call(s, 'GET', '/api/v1/session')).body as { must_change_password: boolean }).must_change_password).toBe(true);
    expect((await call(s, 'GET', '/api/v1/forwarding/rules')).problem?.type).toBe('urn:problem:common.password-change-required');
    const weak = await call(s, 'PUT', '/api/v1/session/password', { current_password: fresh(), new_password: 'aaaa' });
    expect(weak.problem?.type).toBe('urn:problem:platform.iam.password-policy');
    const changed = await call(s, 'PUT', '/api/v1/session/password', { current_password: fresh(), new_password: fresh() });
    expect(changed.status).toBe(200);
    expect((await call(s, 'GET', '/api/v1/forwarding/rules')).status).toBe(200);
  });
});

describe('계정 관리·보안 정책 (최상위 관리자)', () => {
  it('목록·상세·추가(임시 비밀번호 한 번)·종류 바꾸기·비활성화가 명세 모양이고 감사에 남는다', async () => {
    const s = stores();
    const list = await call(s, 'GET', '/api/v1/users');
    check('access.yaml', 'UserListResponse', list.body);
    const created = await call(s, 'POST', '/api/v1/users', { login_id: 'Park.Ops', display_name: 'park.ops', kind: 'admin' });
    expect(created.status).toBe(201);
    check('access.yaml', 'UserWithTemporaryPassword', created.body);
    const user = (created.body as { user: { id: string; login_id: string } }).user;
    expect(user.login_id).toBe('park.ops');
    expect((await call(s, 'POST', '/api/v1/users', { login_id: 'old.ops', display_name: 'x', kind: 'admin' })).problem?.type).toBe('urn:problem:platform.iam.login-id-taken');
    check('access.yaml', 'UserDetail', (await call(s, 'GET', `/api/v1/users/${user.id}`)).body);
    check('access.yaml', 'User', (await call(s, 'PATCH', `/api/v1/users/${user.id}`, { kind: 'readonly' })).body);
    expect((await call(s, 'PATCH', '/api/v1/users/u-100', { state: 'disabled' })).problem?.type).toBe('urn:problem:platform.iam.superadmin-immutable');
    check('access.yaml', 'UserWithTemporaryPassword', (await call(s, 'POST', `/api/v1/users/${user.id}/password-reset`)).body);
    check('access.yaml', 'KioskSessionIssued', (await call(s, 'POST', `/api/v1/users/${user.id}/kiosk-sessions`, {})).body);
    const audit = await call(s, 'GET', '/api/v1/audit-events?from=2026-11-30T00:00:00Z&to=2026-12-02T00:00:00Z&actions=platform:user:*');
    check('audit.yaml', 'AuditEventListResponse', audit.body);
    const events = (audit.body as { events: { change?: { masked_fields?: string[] } | null; outcome: string }[] }).events;
    expect(events.some((event) => event.change?.masked_fields?.includes('password') === true)).toBe(true);
    // 거절된 변경도 실패로 남는다.
    expect(events.some((event) => event.outcome === 'failure')).toBe(true);
  });

  it('일반 관리자는 계정·정책이 403, 정책 범위 밖은 400', async () => {
    expect((await call(stores('admin'), 'GET', '/api/v1/users')).status).toBe(403);
    expect((await call(stores('admin'), 'GET', '/api/v1/settings/security')).status).toBe(403);
    const s = stores();
    const settings = (await call(s, 'GET', '/api/v1/settings/security')).body as Record<string, Record<string, unknown>>;
    check('access.yaml', 'SecuritySettings', settings);
    const bad = await call(s, 'PUT', '/api/v1/settings/security', { ...settings, session: { idle_minutes: 5, max_hours: 12 } });
    expect(bad.status).toBe(400);
    const { updated_at: _ignored, ...body } = settings;
    const ok = await call(s, 'PUT', '/api/v1/settings/security', { ...body, lockout: { threshold: 5, duration_minutes: null } });
    check('access.yaml', 'SecuritySettings', ok.body);
  });
});

describe('감사 CSV·무결성 검사 (audit.yaml)', () => {
  it('작업은 Job 모양이고, 끝나면 결과를 싣는다. CSV는 수식 주입을 막는다', async () => {
    const s = stores();
    const range = { from: '2026-11-28T00:00:00Z', to: '2026-12-02T00:00:00Z' };
    const exportJob = await call(s, 'POST', '/api/v1/audit-events/exports', range);
    expect(exportJob.status).toBe(202);
    check('jobs.yaml', 'Job', exportJob.body);
    const verify = await call(s, 'POST', '/api/v1/audit-events/verifications', range);
    check('jobs.yaml', 'Job', verify.body);
    const result = (verify.body as { result: unknown; state: string }).state === 'succeeded' ? (verify.body as { result: unknown }).result : null;
    // 목은 1.5초 뒤 끝난다 — 같은 시각에서는 아직 도는 중이다.
    expect(result).toBeNull();
    expect((await call(stores('readonly'), 'POST', '/api/v1/audit-events/exports', range)).status).toBe(403);
    expect(csvCell('=HYPERLINK("x")')).toBe(`"'=HYPERLINK(""x"")"`);
    expect(csvCell('@SUM')).toBe("'@SUM");
  });

  it('대상 종류(resource_type, P4)로 거른다 — 정확히 같은 것만', async () => {
    const s = stores();
    const range = 'from=2026-11-28T00:00:00Z&to=2026-12-02T00:00:00Z';
    const devices = await call(s, 'GET', `/api/v1/audit-events?${range}&resource_type=device`);
    expect(devices.status).toBe(200);
    check('audit.yaml', 'AuditEventListResponse', devices.body);
    const types = (devices.body as { events: { target: { resource_type: string } | null }[] }).events.map((event) => event.target?.resource_type);
    expect(types.length).toBeGreaterThan(0);
    expect(new Set(types)).toEqual(new Set(['device']));
    const none = await call(s, 'GET', `/api/v1/audit-events?${range}&resource_type=dev`);
    expect((none.body as { events: unknown[] }).events).toHaveLength(0);
  });
});

describe('전송 규칙 (forwarding.yaml)', () => {
  it('목록·상태·미리 보기·테스트가 명세 모양이다', async () => {
    const s = stores('admin');
    check('forwarding.yaml', 'ForwardRuleListResponse', (await call(s, 'GET', '/api/v1/forwarding/rules')).body);
    check('forwarding.yaml', 'ForwardingStatus', (await call(s, 'GET', '/api/v1/forwarding/status')).body);
    const rule = { dest: { host: '10.0.5.20', port: 514, protocol: 'tcp' }, scope: { op: 'in', field: 'device_type', values: [{ type: 'int32', value: 1 }] }, format: { kind: 'syslog', syslog: { rfc: '5424', facility: 16 } } };
    const preview = await call(s, 'POST', '/api/v1/forwarding/preview', { rule });
    check('forwarding.yaml', 'ForwardPreviewResult', preview.body);
    const test = await call(s, 'POST', '/api/v1/forwarding/test', { rule });
    check('forwarding.yaml', 'ForwardTestResult', test.body);
    expect((await call(s, 'POST', '/api/v1/forwarding/test', { rule })).status).toBe(429);
    const dns = await call(s, 'POST', '/api/v1/forwarding/test', { rule: { ...rule, dest: { host: 'siem.invalid', port: 514 } } });
    expect((dns.body as { category: string }).category).toBe('dns');
  });

  it('만들기·고치기·끄기·지우기, 켜진 규칙 상한 8, 정규식 범위는 422', async () => {
    const s = stores('admin');
    const created = await call(s, 'POST', '/api/v1/forwarding/rules', { dest: { host: '10.0.5.21' } });
    expect(created.status).toBe(201);
    check('forwarding.yaml', 'ForwardRule', created.body);
    const id = (created.body as { rule_id: number; name: string }).rule_id;
    expect((created.body as { name: string }).name).toBe('10.0.5.21 전송');
    check('forwarding.yaml', 'ForwardRule', (await call(s, 'PUT', `/api/v1/forwarding/rules/${id}`, { dest: { host: '10.0.5.21', port: 1514 } })).body);
    check('forwarding.yaml', 'ForwardRule', (await call(s, 'POST', `/api/v1/forwarding/rules/${id}/disable`)).body);
    expect((await call(s, 'DELETE', `/api/v1/forwarding/rules/${id}`)).status).toBe(204);
    const regex = await call(s, 'POST', '/api/v1/forwarding/rules', { dest: { host: '10.0.5.22' }, scope: { op: 'regex', field: 'msg', pattern: 'x' } });
    expect(regex.problem?.type).toBe('urn:problem:data.forwarding.unsupported-filter');
    // 씨앗 4개 중 켜진 3개 + 5개 = 8 → 다음은 상한.
    for (let at = 0; at < 5; at += 1) expect((await call(s, 'POST', '/api/v1/forwarding/rules', { dest: { host: `10.0.7.${at + 1}` } })).status).toBe(201);
    expect((await call(s, 'POST', '/api/v1/forwarding/rules', { dest: { host: '10.0.7.99' } })).problem?.type).toBe('urn:problem:data.forwarding.rule-limit');
    expect((await call(s, 'POST', '/api/v1/forwarding/rules', { dest: { host: '10.0.7.99' }, enabled: false })).status).toBe(201);
  });

  it('읽기 관리자는 조회만, forwarder가 없으면 미리 보기 503·상태 지표 null', async () => {
    const readonly = stores('readonly');
    expect((await call(readonly, 'GET', '/api/v1/forwarding/status')).status).toBe(200);
    expect((await call(readonly, 'POST', '/api/v1/forwarding/rules', { dest: { host: '10.0.5.20' } })).status).toBe(403);
    const down = stores('admin', 'down');
    const status = await call(down, 'GET', '/api/v1/forwarding/status');
    check('forwarding.yaml', 'ForwardingStatus', status.body);
    expect((status.body as { rules: { metrics: unknown }[] }).rules.every((row) => row.metrics === null)).toBe(true);
    expect((await call(down, 'POST', '/api/v1/forwarding/preview', { rule: { dest: { host: '10.0.5.20' } } })).problem?.type).toBe('urn:problem:data.forwarding.forwarder-unavailable');
    const empty = stores('admin', 'empty');
    expect(((await call(empty, 'GET', '/api/v1/forwarding/rules')).body as { rules: unknown[] }).rules).toHaveLength(0);
  });
});
