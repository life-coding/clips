/**
 * 알람 목(J31)이 alerting.yaml·access.yaml을 지키는지 — 응답 모양, 처리 상태 전이 표, 세션 상황(401·403).
 * 네트워크에 의존하지 않는다 (AGENTS.md §6).
 */
import { describe, expect, it } from 'vitest';
import { buildSpecValidators, type SpecFile } from '../spec-schemas.ts';
import { AlertStore } from '../alerts.ts';
import { HttpProblem } from '../problems.ts';
import { INCIDENT, INCIDENT_START_MS, buildIncidentEvents, RAW_TEXT } from '../incident.ts';

const spec = buildSpecValidators();

function check(file: SpecFile, schema: string, value: unknown): void {
  const validate = spec.validator(file, schema);
  expect(validate(value), `${file}#${schema}: ${spec.explain(validate)}`).toBe(true);
}

/** 사건이 5분 지난 시각. */
const NOW_MS = INCIDENT_START_MS + 5 * 60_000;
const events = buildIncidentEvents(NOW_MS);

function store(mode: 'admin' | 'readonly' | 'none' = 'admin'): AlertStore {
  return new AlertStore(NOW_MS - 60_000, () => events, mode);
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

describe('알람 목록·상세 (alerting.yaml)', () => {
  it('목록·상세·룰 응답이 명세를 지킨다', () => {
    const alerts = store();
    const list = alerts.list(new URLSearchParams(), NOW_MS);
    check('alerting.yaml', 'AlertListResponse', list);
    for (const alert of list.alerts) {
      check('alerting.yaml', 'AlertDetail', alerts.detail(alert.id, NOW_MS));
      check('alerting.yaml', 'AlertRule', alerts.rule(alert.rule_id));
    }
  });

  it('진행 중 사건 알람의 건수는 근거 로그에서 센다 — 차단만, 같은 출발지', () => {
    const alert = store().detail('A-1042', NOW_MS);
    const denies = events.filter((event) => event['src_ip'] === INCIDENT.srcIp && event['action'] === 'deny' && event['device_id'] === INCIDENT.fwDeviceId && Date.parse(String(event['recv_time'])) <= NOW_MS);
    expect(alert.count).toBe(denies.length);
    expect(alert.fire_count).toBeGreaterThan(1);
    expect(alert.evidence.time_range.field).toBe('recv_time');
  });

  it('주의 문장(S30): 같은 출발지 허용을 근거 구간에서 세고, 질문이 없는 룰은 null', () => {
    const alerts = store();
    const fw = alerts.detail('A-1042', NOW_MS);
    const from = Date.parse(fw.first_at);
    const to = Date.parse(fw.last_at) + 1000;
    const allows = events.filter((event) => {
      const recv = Date.parse(String(event['recv_time']));
      return event['src_ip'] === INCIDENT.srcIp && event['action'] === 'allow' && event['device_id'] === INCIDENT.fwDeviceId && recv >= from && recv < to;
    });
    expect(allows.length).toBeGreaterThan(0);
    expect(fw.caution?.count).toBe(allows.length);
    expect(fw.caution?.text).toBe(`차단 알람인데 같은 출발지에서 허용된 로그 ${allows.length.toLocaleString('en-US')}건이 섞여 있다`);
    expect(alerts.detail('A-1039', NOW_MS).caution).toBeNull();
  });

  it('기본 정렬은 심각도 → 마지막 시각, 거르기는 처리 상태·담당(me)', () => {
    const alerts = store();
    const all = alerts.list(new URLSearchParams(), NOW_MS).alerts;
    expect(all[0]?.severity).toBe('critical');
    const open = alerts.list(new URLSearchParams('handling_state=new&handling_state=acknowledged'), NOW_MS).alerts;
    expect(open.every((alert) => alert.handling_state === 'new' || alert.handling_state === 'acknowledged')).toBe(true);
    const mine = alerts.list(new URLSearchParams('assignee=me'), NOW_MS).alerts;
    expect(mine.every((alert) => alert.assignee?.id === 'u-101')).toBe(true);
  });

  it('대상 거르기(scope_type·scope_id, J43 장비 상세의 최근 알람)', () => {
    const alerts = store();
    const all = alerts.list(new URLSearchParams(), NOW_MS).alerts;
    const target = all.find((alert) => alert.scope_type === 'device');
    expect(target).toBeDefined();
    const one = alerts.list(new URLSearchParams(`scope_type=device&scope_id=${target?.scope_id ?? ''}`), NOW_MS).alerts;
    expect(one.length).toBeGreaterThan(0);
    expect(one.every((alert) => alert.scope_type === 'device' && alert.scope_id === target?.scope_id)).toBe(true);
    expect(alerts.list(new URLSearchParams('scope_type=device&scope_id=999999'), NOW_MS).alerts).toEqual([]);
    expect(() => alerts.list(new URLSearchParams('scope_type=planet'), NOW_MS)).toThrow(/scope_type/);
  });

  it('새 알람은 목이 뜨고 조금 뒤에 나타난다(맨 위 삽입을 보이려고)', () => {
    const alerts = new AlertStore(NOW_MS, () => events);
    expect(alerts.list(new URLSearchParams(), NOW_MS).alerts.some((alert) => alert.id === 'A-1044')).toBe(false);
    expect(alerts.list(new URLSearchParams(), NOW_MS + 21_000).alerts.some((alert) => alert.id === 'A-1044')).toBe(true);
  });

  it('사건 레코드에는 원본 줄이 있다', () => {
    expect(events.every((event) => typeof RAW_TEXT.get(event) === 'string')).toBe(true);
  });
});

describe('기간 알람 요약 (alerting.yaml summarizeAlerts, FX12)', () => {
  it('명세 모양이고, 목록의 알람으로 센 값과 같다 — 생김·해결·끝에 남음·평균', () => {
    const alerts = store();
    const from = new Date(NOW_MS - 7 * 86_400_000).toISOString();
    const to = new Date(NOW_MS + 60_000).toISOString();
    const summary = alerts.summary(new URLSearchParams({ from, to }), NOW_MS);
    check('alerting.yaml', 'AlertPeriodSummary', summary);
    const list = alerts.list(new URLSearchParams({ limit: '1000' }), NOW_MS).alerts;
    const inRange = (at: string) => Date.parse(at) >= Date.parse(from) && Date.parse(at) < Date.parse(to);
    expect(summary.raised).toBe(list.filter((alert) => inRange(alert.first_at)).length);
    const resolved = list.filter((alert) => alert.resolution != null && inRange(alert.resolution.at));
    expect(summary.resolved).toBe(resolved.length);
    expect(summary.resolved).toBeGreaterThan(0);
    expect(summary.open_at_end).toBe(list.filter((alert) => alert.resolution == null).length);
    expect(summary.mean_resolve_seconds).not.toBeNull();
  });

  it('기간은 필수, 거꾸로·400일 초과·모르는 kind는 400', () => {
    const alerts = store();
    const at = new Date(NOW_MS).toISOString();
    expect(problemOf(() => alerts.summary(new URLSearchParams(), NOW_MS)).status).toBe(400);
    expect(problemOf(() => alerts.summary(new URLSearchParams({ from: at, to: at }), NOW_MS)).status).toBe(400);
    expect(problemOf(() => alerts.summary(new URLSearchParams({ from: at, to: new Date(NOW_MS + 401 * 86_400_000).toISOString() }), NOW_MS)).status).toBe(400);
    expect(problemOf(() => alerts.summary(new URLSearchParams({ from: at, to: new Date(NOW_MS + 1000).toISOString(), kind: 'huge' }), NOW_MS)).status).toBe(400);
  });
});

describe('처리 상태 전이 (alerting.yaml "상태 모델")', () => {
  it('확인 → 담당 → 해결 → 다시 열기, 활동이 쌓인다', () => {
    const alerts = store();
    check('alerting.yaml', 'Alert', alerts.transition('A-1042', 'ack', {}, NOW_MS).body);
    const assigned = alerts.transition('A-1042', 'assign', { assignee: 'me' }, NOW_MS).body as { handling_state: string; assignee: { id: string } };
    expect(assigned.handling_state).toBe('assigned');
    expect(assigned.assignee.id).toBe('u-101');
    const memo = alerts.transition('A-1042', 'memos', { text: '허용 기록 확인' }, NOW_MS);
    expect(memo.status).toBe(201);
    check('alerting.yaml', 'AlertActivity', memo.body);
    alerts.transition('A-1042', 'resolve', { reason: 'fixed', memo: '차단 정책 추가' }, NOW_MS);
    const detail = alerts.detail('A-1042', NOW_MS);
    expect(detail.handling_state).toBe('resolved');
    expect(detail.resolution?.reason).toBe('fixed');
    expect(detail.activities.map((activity) => activity.kind).slice(0, 4)).toEqual(['state', 'memo', 'assign', 'state']);
    alerts.transition('A-1042', 'reopen', {}, NOW_MS);
    expect(alerts.detail('A-1042', NOW_MS).reopen_count).toBe(1);
  });

  it('이미 그 상태면 200이고 활동을 남기지 않는다, 표에 없는 전이는 409', () => {
    const alerts = store();
    alerts.transition('A-1042', 'ack', {}, NOW_MS);
    const before = alerts.detail('A-1042', NOW_MS).activities_total;
    expect(alerts.transition('A-1042', 'ack', {}, NOW_MS).status).toBe(200);
    expect(alerts.detail('A-1042', NOW_MS).activities_total).toBe(before);
    const conflict = problemOf(() => alerts.transition('A-1036', 'ack', {}, NOW_MS));
    expect(conflict.status).toBe(409);
    expect(conflict.type).toBe('urn:problem:data.alerting.invalid-transition');
  });

  it('auto 사유·읽기 관리자 담당은 거절한다', () => {
    const alerts = store();
    expect(problemOf(() => alerts.transition('A-1042', 'resolve', { reason: 'auto' }, NOW_MS)).status).toBe(400);
    expect(problemOf(() => alerts.transition('A-1042', 'assign', { assignee: 'u-103' }, NOW_MS)).status).toBe(422);
  });
});

describe('세션 상황 (access.yaml)', () => {
  it('일반 관리자 세션은 명세 모양이고 change가 있다', () => {
    const session = store().session(NOW_MS);
    check('access.yaml', 'SessionInfo', session);
    expect(session.permissions).toContain('change');
  });

  it('읽기 관리자는 보기만 — 처리 요청은 403', () => {
    const alerts = store('readonly');
    expect(alerts.session(NOW_MS).permissions).toEqual(['view']);
    expect(alerts.list(new URLSearchParams(), NOW_MS).alerts.length).toBeGreaterThan(0);
    const forbidden = problemOf(() => alerts.transition('A-1042', 'ack', {}, NOW_MS));
    expect(forbidden.status).toBe(403);
  });

  it('세션이 없으면 세션·알람 경로가 401', () => {
    const alerts = store('none');
    expect(problemOf(() => alerts.session(NOW_MS)).status).toBe(401);
    expect(problemOf(() => alerts.list(new URLSearchParams(), NOW_MS)).type).toBe('urn:problem:common.unauthorized');
  });
});
