/**
 * 알람 설정 목(J41)이 alerting.yaml을 지키는지 — 룰(기본 룰 13개·덮어쓰기·사용자 룰·종류 판정), 7일 미리보기 작업,
 * 채널(비밀 값은 응답·감사에 없다, 쓰는 룰이 있으면 못 지운다, 시험 발송 간격), 유지보수 창, 읽기 관리자.
 * 네트워크에 의존하지 않는다(AGENTS.md §6).
 */
import { describe, expect, it } from 'vitest';
import { buildSpecValidators, type SpecFile } from '../spec-schemas.ts';
import { AlertSettingsStore, decideKind, type SettingsUser } from '../alert-settings.ts';
import type { AuditEntry } from '../audit.ts';
import { HttpProblem } from '../problems.ts';
import { INCIDENT_START_MS, buildIncidentEvents } from '../incident.ts';

const spec = buildSpecValidators();

function check(file: SpecFile, schema: string, value: unknown): void {
  const validate = spec.validator(file, schema);
  expect(validate(value), `${file}#${schema}: ${spec.explain(validate)}`).toBe(true);
}

const NOW_MS = INCIDENT_START_MS + 5 * 60_000;
const events = buildIncidentEvents(NOW_MS);
const ADMIN: SettingsUser = { id: 'u-101', display_name: 'kim.sec' };

function setup(kind: 'admin' | 'readonly' = 'admin'): { store: AlertSettingsStore; audit: AuditEntry[] } {
  const audit: AuditEntry[] = [];
  const store = new AlertSettingsStore(NOW_MS - 60_000, {
    currentUser: () => ADMIN,
    require: (permission, what) => {
      if (kind === 'readonly' && permission === 'change') throw new HttpProblem(403, 'urn:problem:common.forbidden', '권한이 없다', `${what}은(는) 일반 관리자 이상만 한다.`);
      return ADMIN;
    },
    audit: (entry) => audit.push(entry),
    events: () => events,
  });
  return { store, audit };
}

function problemOf(run: () => unknown): HttpProblem {
  try {
    run();
  } catch (cause) {
    if (cause instanceof HttpProblem) return cause;
    throw cause;
  }
  throw new Error('문제가 나지 않았다');
}

const SSH_RULE = {
  title: 'SSH 거부',
  applies_to: ['NGFW'],
  scope: 'device',
  filter: { op: 'eq', field: 'action', value: { type: 'string', value: 'deny' } },
  threshold: { window: '5m', count_gte: 1 },
  group_by: ['src_ip'],
  severity: 'medium',
  channels: ['ch-mail-soc'],
};

describe('룰 (alerting.yaml alert-rules)', () => {
  it('기본 룰은 생성물 13개 그대로 + 사용자 룰, 응답이 명세에 맞는다', () => {
    const { store } = setup();
    const list = store.listRules(new URLSearchParams());
    check('alerting.yaml', 'AlertRuleListResponse', list);
    expect(list.rules.filter((rule) => rule.origin === 'builtin').length).toBeGreaterThanOrEqual(13);
    expect(list.rules.some((rule) => rule.origin === 'user')).toBe(true);
    // 덮어쓴 기본 룰은 적용 값 + override 칸을 같이 보인다.
    const fw = store.rule('fw.mass_block_same_src');
    expect(fw.threshold?.count_gte).toBe(500);
    expect(fw.override?.threshold?.count_gte).toBe(500);
    expect(store.listRules(new URLSearchParams('origin=user')).rules.every((rule) => rule.origin === 'user')).toBe(true);
  });

  it('사용자 룰 만들기 → server가 종류를 정한다(정규식이면 주기, 이유를 준다)', () => {
    const { store, audit } = setup();
    const realtime = store.createRule(SSH_RULE, NOW_MS);
    check('alerting.yaml', 'AlertRule', realtime);
    expect(realtime.kind).toBe('realtime');
    expect(realtime.kind_reasons).toEqual([]);
    const periodic = store.createRule({ ...SSH_RULE, filter: { op: 'regex', field: 'signature', pattern: 'ET .*', case_sensitive: false }, threshold: { window: '30m', count_gte: 5 } }, NOW_MS);
    expect(periodic.kind).toBe('periodic');
    expect(periodic.kind_reasons).toEqual(expect.arrayContaining(['regex', 'window_too_long']));
    expect(periodic.evaluate_every).toBe('30s');
    expect(audit.filter((entry) => entry.action === 'alerts:rule:write')).toHaveLength(2);
    expect(decideKind({ filter: { op: 'wildcard', field: 'url', pattern: 'login*' }, threshold: { window: '1m', count_gte: 1 }, group_by: [] }).kind).toBe('realtime');
    expect(decideKind({ filter: { op: 'wildcard', field: 'url', pattern: '*a*b' }, threshold: { window: '1m', count_gte: 1 }, group_by: ['a', 'b', 'c'] }).reasons).toEqual(['wildcard_form', 'too_many_group_keys']);
  });

  it('거절: 없는 채널·빈 이름은 422(pointer), 기본 룰 PUT·DELETE는 409 builtin-rule, 사용자 룰 덮어쓰기는 409 user-rule', () => {
    const { store } = setup();
    const bad = problemOf(() => store.createRule({ ...SSH_RULE, title: '', channels: ['ch-none'] }, NOW_MS));
    expect(bad.status).toBe(422);
    expect(bad.type).toBe('urn:problem:data.alerting.rule-rejected');
    expect(bad.items?.map((item) => item.pointer)).toEqual(expect.arrayContaining(['/title', '/channels/0']));
    expect(problemOf(() => store.updateRule('fw.mass_block_same_src', SSH_RULE, NOW_MS)).type).toBe('urn:problem:data.alerting.builtin-rule');
    expect(problemOf(() => store.deleteRule('sys.disk_low')).type).toBe('urn:problem:data.alerting.builtin-rule');
    expect(problemOf(() => store.putOverride('user.1000', { enabled: false })).type).toBe('urn:problem:data.alerting.user-rule');
  });

  it('덮어쓰기: 끄기 → 상태 disabled, 지우기 → 기본값. 장애 룰에 건수 임계는 422', () => {
    const { store } = setup();
    const off = store.putOverride('sys.disk_low', { enabled: false });
    check('alerting.yaml', 'AlertRule', off);
    expect(off.enabled).toBe(false);
    expect(off.status.state).toBe('disabled');
    const back = store.deleteOverride('sys.disk_low');
    expect(back.enabled).toBe(true);
    expect(back.override).toBeNull();
    expect(problemOf(() => store.putOverride('sys.disk_low', { threshold: { window: '1m', count_gte: 1 } })).status).toBe(422);
  });

  it('고치기는 뜻이 바뀔 때만 판을 올린다', () => {
    const { store } = setup();
    const made = store.createRule(SSH_RULE, NOW_MS);
    expect(store.updateRule(made.id, { ...SSH_RULE, title: '이름만' }, NOW_MS).rule_version).toBe(1);
    expect(store.updateRule(made.id, { ...SSH_RULE, threshold: { window: '5m', count_gte: 9 } }, NOW_MS).rule_version).toBe(2);
  });
});

describe('7일 미리보기 (작업 alerting.preview)', () => {
  it('작업 → 진행 → 결과가 AlertRulePreviewResult, 억제 창으로 묶인 수 ≤ 임계 넘은 수', () => {
    const { store } = setup();
    const job = store.startPreview({ rule: SSH_RULE }, NOW_MS) as { id: string; state: string };
    check('jobs.yaml', 'Job', job);
    expect(job.state).toBe('running');
    const done = store.job(job.id, NOW_MS + 2_000) as { state: string; result: Record<string, unknown> };
    check('jobs.yaml', 'Job', done);
    expect(done.state).toBe('succeeded');
    check('alerting.yaml', 'AlertRulePreviewResult', done.result);
    expect(done.result['extrapolated']).toBe(false);
    expect((done.result['per_day'] as unknown[]).length).toBe(7);
    expect(Number(done.result['notifications_total'])).toBeLessThanOrEqual(Number(done.result['firings_total']));
  });

  it('정규식 초안은 60초를 넘는다고 보고 24시간 × 7로 환산한다(AL-D26). 취소하면 cancelled', () => {
    const { store } = setup();
    const job = store.startPreview({ rule: { ...SSH_RULE, filter: { op: 'regex', field: 'signature', pattern: 'ET .*', case_sensitive: false } } }, NOW_MS) as { id: string };
    const done = store.job(job.id, NOW_MS + 2_000) as { result: Record<string, unknown> };
    expect(done.result['extrapolated']).toBe(true);
    expect(done.result['kind']).toBe('periodic');
    const other = store.startPreview({ rule: SSH_RULE }, NOW_MS) as { id: string };
    expect((store.cancelJob(other.id, NOW_MS + 100) as { state: string }).state).toBe('cancelled');
  });

  it('틀린 초안은 /rule 아래 pointer로 거절, days는 7만', () => {
    const { store } = setup();
    const bad = problemOf(() => store.startPreview({ rule: { ...SSH_RULE, severity: 'loud' } }, NOW_MS));
    expect(bad.items?.[0]?.pointer).toBe('/rule/severity');
    expect(problemOf(() => store.startPreview({ rule: SSH_RULE, days: 30 }, NOW_MS)).status).toBe(400);
  });
});

describe('채널 (notification-channels)', () => {
  it('만들기·고치기: 비밀 값은 응답에 없고 "저장됨"만, 감사에는 이름만(masked)', () => {
    const { store, audit } = setup();
    const fake = 'x'.repeat(40);
    const made = store.createChannel({ name: '사내 메신저 2', channel_type: 'webhook', webhook: { url: 'https://10.0.9.9/hook', signing_secret: fake, headers: { Authorization: 'dummy' } } }, NOW_MS);
    check('alerting.yaml', 'NotificationChannel', made);
    expect(JSON.stringify(made)).not.toContain(fake);
    expect(made.webhook?.signing_secret_set).toBe(true);
    expect(made.webhook?.header_names).toEqual(['Authorization']);
    const entry = audit.at(-1);
    expect(entry?.masked).toEqual(expect.arrayContaining(['webhook.signing_secret', 'webhook.headers']));
    expect(JSON.stringify(entry)).not.toContain(fake);
    // 고칠 때 비밀 값을 생략하면 그대로다.
    const renamed = store.updateChannel(made.id, { name: '이름만 바꿈', channel_type: 'webhook', webhook: { url: 'https://10.0.9.9/hook' } }, NOW_MS);
    expect(renamed.webhook?.signing_secret_set).toBe(true);
    expect(renamed.webhook?.header_names).toEqual(['Authorization']);
    check('alerting.yaml', 'NotificationChannelListResponse', store.listChannels());
  });

  it('거절: 루프백·http(허용 안 함)·서명 키 없음·메일 주소 모양·같은 이름·종류 바꾸기', () => {
    const { store } = setup();
    const loop = problemOf(() => store.createChannel({ name: 'a', channel_type: 'webhook', webhook: { url: 'https://127.0.0.1/x', signing_secret: 'y'.repeat(32) } }, NOW_MS));
    expect(loop.type).toBe('urn:problem:data.alerting.channel-rejected');
    expect(problemOf(() => store.createChannel({ name: 'a', channel_type: 'webhook', webhook: { url: 'http://10.0.0.1/x', signing_secret: 'y'.repeat(32) } }, NOW_MS)).status).toBe(422);
    expect(problemOf(() => store.createChannel({ name: 'a', channel_type: 'webhook', webhook: { url: 'https://10.0.0.1/x' } }, NOW_MS)).items?.[0]?.pointer).toBe('/webhook/signing_secret');
    expect(problemOf(() => store.createChannel({ name: 'a', channel_type: 'email', email: { smtp_host: 'mx', smtp_port: 25, starttls: false, from_address: 'nope', recipients: ['a@example.com'] } }, NOW_MS)).items?.[0]?.pointer).toBe('/email/from_address');
    expect(problemOf(() => store.createChannel({ name: '사내 메일', channel_type: 'email', email: { smtp_host: 'mx', smtp_port: 25, starttls: false, from_address: 'a@example.com', recipients: ['a@example.com'] } }, NOW_MS)).status).toBe(409);
    expect(problemOf(() => store.updateChannel('ch-mail-soc', { name: '사내 메일', channel_type: 'webhook', webhook: { url: 'https://10.0.0.1/x' } }, NOW_MS)).status).toBe(422);
    expect(problemOf(() => store.createChannel({ name: 'c', channel_type: 'console' }, NOW_MS)).status).toBe(422);
  });

  it('룰이 쓰는 채널은 409 channel-in-use(쓰는 룰을 담는다), 시험 발송은 결과를 주고 5초에 한 번', () => {
    const { store } = setup();
    const inUse = problemOf(() => store.deleteChannel('ch-mail-soc'));
    expect(inUse.type).toBe('urn:problem:data.alerting.channel-in-use');
    expect((inUse.items ?? []).length).toBeGreaterThan(0);
    const result = store.testChannel('ch-mail-soc', NOW_MS);
    check('alerting.yaml', 'ChannelTestResult', result);
    expect(result.result).toBe('delivered');
    expect(problemOf(() => store.testChannel('ch-mail-soc', NOW_MS + 1_000)).status).toBe(429);
    const unused = store.createChannel({ name: '지울 메일', channel_type: 'email', email: { smtp_host: 'mail.invalid', smtp_port: 25, starttls: true, from_address: 'a@example.com', recipients: ['b@example.com'] } }, NOW_MS);
    expect(store.testChannel(unused.id, NOW_MS).category).toBe('dns');
    store.deleteChannel(unused.id);
    expect(problemOf(() => store.channel(unused.id)).status).toBe(404);
  });
});

describe('유지보수 창 (maintenance-windows)', () => {
  it('목록은 끝나지 않은 창만(기본), include_ended면 지난 창도. 만들기·고치기·지우기', () => {
    const { store, audit } = setup();
    const open = store.listWindows(new URLSearchParams(), NOW_MS);
    check('alerting.yaml', 'MaintenanceWindowListResponse', open);
    expect(open.windows.every((window) => window.state !== 'ended')).toBe(true);
    expect(store.listWindows(new URLSearchParams('include_ended=true'), NOW_MS).windows.some((window) => window.state === 'ended')).toBe(true);
    const made = store.createWindow({ scope_type: 'device', scope_id: '1', starts_at: new Date(NOW_MS - 60_000).toISOString(), ends_at: new Date(NOW_MS + 3_600_000).toISOString(), reason: '교체' }, NOW_MS);
    check('alerting.yaml', 'MaintenanceWindow', made);
    expect(made.state).toBe('active');
    const moved = store.updateWindow(made.id, { starts_at: new Date(NOW_MS + 3_600_000).toISOString(), ends_at: new Date(NOW_MS + 7_200_000).toISOString() }, NOW_MS);
    expect(moved.state).toBe('scheduled');
    expect(moved.scope_type).toBeNull();
    store.deleteWindow(made.id);
    expect(audit.filter((entry) => entry.action === 'alerts:maintenance:write')).toHaveLength(3);
  });

  it('거절: 끝 ≤ 시작, 대상 짝이 안 맞음 → 422 maintenance-rejected', () => {
    const { store } = setup();
    const at = new Date(NOW_MS).toISOString();
    expect(problemOf(() => store.createWindow({ starts_at: at, ends_at: at }, NOW_MS)).type).toBe('urn:problem:data.alerting.maintenance-rejected');
    expect(problemOf(() => store.createWindow({ scope_type: 'device', starts_at: at, ends_at: new Date(NOW_MS + 1).toISOString() }, NOW_MS)).items?.[0]?.pointer).toBe('/scope_id');
  });
});

describe('읽기 관리자', () => {
  it('보기는 되고 바꾸기는 403', () => {
    const { store } = setup('readonly');
    expect(store.listRules(new URLSearchParams()).rules.length).toBeGreaterThan(0);
    expect(store.listChannels().channels.length).toBeGreaterThan(0);
    expect(problemOf(() => store.createRule(SSH_RULE, NOW_MS)).status).toBe(403);
    expect(problemOf(() => store.putOverride('sys.disk_low', { enabled: false })).status).toBe(403);
    expect(problemOf(() => store.testChannel('ch-mail-soc', NOW_MS)).status).toBe(403);
    expect(problemOf(() => store.createWindow({}, NOW_MS)).status).toBe(403);
  });
});
