/**
 * 계정·감사·전송 경로 묶음(J34): access.yaml · audit.yaml · forwarding.yaml(콘솔이 쓰는 것만) + 감사 작업 상태(jobs.yaml `getJob`).
 *
 * server.ts가 다른 경로보다 먼저 부른다. 맞는 경로가 아니면 `null`이다. 바꾸는 요청은 감사(audit.ts)에 남는다 — 실패(거절)도
 * 남긴다(실패한 변경도 결과 "실패"와 오류 코드로 남는다, access-forwarding.md §1.5).
 */
import type { AccessStore } from './access.ts';
import type { AuditStore } from './audit.ts';
import type { ForwardingStore } from './forwarding.ts';
import { HttpProblem, badRequest } from './problems.ts';

export interface J34Stores {
  readonly access: AccessStore;
  readonly audit: AuditStore;
  readonly forwarding: ForwardingStore;
}

export interface RouteResult {
  readonly status: number;
  readonly body?: unknown;
  /** 본문이 JSON이 아닐 때(CSV). */
  readonly text?: { readonly contentType: string; readonly value: string; readonly filename?: string };
  readonly headers?: Readonly<Record<string, string>>;
}

const NO_STORE = { 'Cache-Control': 'no-store' } as const;

function readRuleId(segment: string | undefined): number {
  const text = decodeURIComponent(segment ?? '');
  const id = /^[1-9][0-9]{0,15}$/.test(text) ? Number(text) : Number.NaN;
  if (!Number.isSafeInteger(id)) throw badRequest('ruleId는 1 이상 정수다.', [{ pointer: '/ruleId', reason: '1 이상 정수' }]);
  return id;
}

/** 바꾸는 요청을 돌리고, 거절되면 감사에 실패로 남긴 뒤 다시 던진다. */
function audited<T>(stores: J34Stores, action: string, target: { resource_type: string; resource_id: string; name: string }, run: () => T): T {
  try {
    return run();
  } catch (cause) {
    const me = stores.access.currentUser();
    if (cause instanceof HttpProblem && me !== null && (cause.status === 403 || cause.status === 422 || cause.status === 409)) {
      stores.audit.record({
        action,
        actorId: me.id,
        target,
        outcome: cause.status === 403 ? 'denied' : 'failure',
        reason: `${cause.type.replace('urn:problem:', '')} — ${cause.detail ?? cause.problemTitle}`,
      });
    }
    throw cause;
  }
}

export async function routeJ34(stores: J34Stores, method: string, url: URL, readBody: () => Promise<unknown>, nowMs: number): Promise<RouteResult | null> {
  const path = url.pathname;
  const { access, audit, forwarding } = stores;

  // --- 세션 ---
  if (path === '/api/v1/session') {
    if (method === 'GET') return { status: 200, body: access.session(nowMs) };
    if (method === 'POST') return { status: 200, body: access.login(await readBody(), nowMs) };
    if (method === 'DELETE') {
      access.logout();
      return { status: 204 };
    }
  }
  if (path === '/api/v1/session/password' && method === 'PUT') {
    return { status: 200, body: access.changePassword(await readBody(), nowMs) };
  }

  // --- 계정 ---
  if (path === '/api/v1/users') {
    if (method === 'GET') return { status: 200, body: access.list(url.searchParams) };
    if (method === 'POST') {
      const body = await readBody();
      const loginId = typeof body === 'object' && body !== null ? String((body as Record<string, unknown>)['login_id'] ?? '') : '';
      const created = audited(stores, 'platform:user:manage', { resource_type: 'user', resource_id: '-', name: loginId.slice(0, 64) }, () => access.create(body, nowMs));
      return { status: 201, body: created, headers: NO_STORE };
    }
  }
  const userMatch = /^\/api\/v1\/users\/([^/]+)(?:\/(password-reset|unlock|sessions|kiosk-sessions))?$/.exec(path);
  if (userMatch !== null) {
    const userId = decodeURIComponent(userMatch[1] ?? '');
    const action = userMatch[2];
    const target = { resource_type: 'user', resource_id: userId, name: userId };
    if (action === undefined && method === 'GET') return { status: 200, body: access.detail(userId) };
    if (action === undefined && method === 'PATCH') {
      const body = await readBody();
      return { status: 200, body: audited(stores, 'platform:user:manage', target, () => access.patch(userId, body, nowMs)) };
    }
    if (action === 'password-reset' && method === 'POST') return { status: 200, body: audited(stores, 'platform:user:manage', target, () => access.resetPassword(userId, nowMs)), headers: NO_STORE };
    if (action === 'unlock' && method === 'POST') return { status: 200, body: access.unlock(userId, nowMs) };
    if (action === 'sessions' && method === 'DELETE') {
      access.revokeSessions(userId);
      return { status: 204 };
    }
    if (action === 'kiosk-sessions' && method === 'POST') {
      const body = await readBody();
      return { status: 201, body: audited(stores, 'platform:user:manage', target, () => access.issueKiosk(userId, body, nowMs)), headers: NO_STORE };
    }
  }

  // --- 보안 정책 ---
  if (path === '/api/v1/settings/security') {
    if (method === 'GET') return { status: 200, body: access.getSettings() };
    if (method === 'PUT') return { status: 200, body: access.putSettings(await readBody(), nowMs) };
  }

  // --- 감사 ---
  if (path === '/api/v1/audit-events' && method === 'GET') {
    access.require('view', '감사 조회');
    return { status: 200, body: audit.list(url.searchParams) };
  }
  if (path === '/api/v1/audit-events/exports' && method === 'POST') {
    const me = access.require('export', '감사 CSV');
    return { status: 202, body: audit.createExport(await readBody(), me.id, nowMs) };
  }
  const downloadMatch = /^\/api\/v1\/audit-events\/exports\/([^/]+)\/download$/.exec(path);
  if (downloadMatch !== null && method === 'GET') {
    const me = access.require('export', '감사 CSV');
    const csv = audit.download(decodeURIComponent(downloadMatch[1] ?? ''), me.id, nowMs);
    return { status: 200, text: { contentType: 'text/csv; charset=utf-8', value: csv, filename: 'audit-events.csv' } };
  }
  if (path === '/api/v1/audit-events/verifications' && method === 'POST') {
    const me = access.require('view', '무결성 검사');
    return { status: 202, body: audit.createVerification(await readBody(), me.id, nowMs) };
  }
  const jobMatch = /^\/api\/v1\/jobs\/(job-audit-[0-9]+)$/.exec(path);
  if (jobMatch !== null && method === 'GET') {
    const me = access.require('view', '작업 상태');
    return { status: 200, body: audit.job(jobMatch[1] ?? '', me.id, nowMs) };
  }

  // --- 전송 ---
  if (path === '/api/v1/forwarding/rules') {
    if (method === 'GET') {
      access.require('view', '전송 규칙 조회');
      return { status: 200, body: forwarding.list() };
    }
    if (method === 'POST') {
      const body = await readBody();
      const draftName = typeof body === 'object' && body !== null ? String((body as Record<string, unknown>)['name'] ?? '새 전송') : '새 전송';
      const created = audited(stores, 'forwarding:rule:write', { resource_type: 'rule', resource_id: '-', name: draftName.slice(0, 128) }, () => {
        const me = access.require('change', '전송 규칙 만들기');
        access.assertAudit();
        return forwarding.create(body, me.id, nowMs);
      });
      audit.record({ action: 'forwarding:rule:write', actorId: access.currentUser()?.id ?? null, target: { resource_type: 'rule', resource_id: String(created.rule_id), name: created.name ?? '' }, before: null, after: ruleAudit(created) });
      return { status: 201, body: created, headers: { Location: `/api/v1/forwarding/rules/${created.rule_id}` } };
    }
  }
  const ruleMatch = /^\/api\/v1\/forwarding\/rules\/([^/]+)(?:\/(enable|disable))?$/.exec(path);
  if (ruleMatch !== null) {
    const ruleId = readRuleId(ruleMatch[1]);
    const toggle = ruleMatch[2];
    if (toggle === undefined && method === 'GET') {
      access.require('view', '전송 규칙 조회');
      return { status: 200, body: forwarding.get(ruleId) };
    }
    const target = { resource_type: 'rule', resource_id: String(ruleId), name: String(ruleId) };
    const write = <T>(what: string, run: (actorId: string) => T): T =>
      audited(stores, 'forwarding:rule:write', target, () => {
        const me = access.require('change', what);
        access.assertAudit();
        return run(me.id);
      });
    if (toggle === undefined && method === 'PUT') {
      const body = await readBody();
      const before = forwarding.get(ruleId);
      const updated = write('전송 규칙 고치기', (actorId) => forwarding.update(ruleId, body, actorId, nowMs));
      audit.record({ action: 'forwarding:rule:write', actorId: access.currentUser()?.id ?? null, target: { ...target, name: updated.name ?? '' }, before: ruleAudit(before), after: ruleAudit(updated) });
      return { status: 200, body: updated };
    }
    if (toggle === undefined && method === 'DELETE') {
      const before = forwarding.get(ruleId);
      write('전송 규칙 지우기', () => forwarding.remove(ruleId));
      audit.record({ action: 'forwarding:rule:write', actorId: access.currentUser()?.id ?? null, target: { ...target, name: before.name ?? '' }, before: ruleAudit(before), after: null });
      return { status: 204 };
    }
    if (toggle !== undefined && method === 'POST') {
      const enabled = toggle === 'enable';
      const before = forwarding.get(ruleId);
      const updated = write(enabled ? '켜기' : '끄기', (actorId) => forwarding.setEnabled(ruleId, enabled, actorId, nowMs));
      if (before.enabled !== updated.enabled) {
        audit.record({ action: 'forwarding:rule:write', actorId: access.currentUser()?.id ?? null, target: { ...target, name: updated.name ?? '' }, before: { enabled: before.enabled }, after: { enabled: updated.enabled } });
      }
      return { status: 200, body: updated };
    }
  }
  if (path === '/api/v1/forwarding/preview' && method === 'POST') {
    access.require('change', '전송 미리 보기');
    return { status: 200, body: forwarding.preview(await readBody()) };
  }
  if (path === '/api/v1/forwarding/test' && method === 'POST') {
    const me = access.require('change', '테스트 전송');
    const body = await readBody();
    const result = forwarding.test(body, me.id, nowMs);
    const rule = typeof body === 'object' && body !== null ? ((body as Record<string, unknown>)['rule'] as Record<string, unknown> | undefined) : undefined;
    const dest = (rule?.['dest'] ?? {}) as Record<string, unknown>;
    audit.record({
      action: 'forwarding:rule:test',
      actorId: me.id,
      target: { resource_type: 'rule', resource_id: '-', name: String(rule?.['name'] ?? '초안').slice(0, 128) },
      before: null,
      after: { dest: `${String(dest['host'] ?? '')}:${String(dest['port'] ?? '')}/${String(dest['protocol'] ?? 'tcp')}`, result: result.result, category: result.category ?? null },
    });
    return { status: 200, body: result };
  }
  if (path === '/api/v1/forwarding/status' && method === 'GET') {
    access.require('view', '전송 상태');
    return { status: 200, body: forwarding.status(nowMs) };
  }
  return null;
}

/** 감사 전후에 남길 규칙 요약. TLS 키는 남기지 않는다(forwarding.yaml "보안"). */
function ruleAudit(rule: { name?: string; enabled?: boolean; dest: { host: string; port?: number; protocol?: string }; format?: { kind: string }; scope?: Record<string, unknown> | null }): Record<string, unknown> {
  return {
    name: rule.name ?? null,
    enabled: rule.enabled ?? true,
    dest: `${rule.dest.host}:${rule.dest.port ?? ''}/${rule.dest.protocol ?? 'tcp'}`,
    format: rule.format?.kind ?? 'raw',
    scope: rule.scope === null || rule.scope === undefined ? '전체' : JSON.stringify(rule.scope).slice(0, 512),
  };
}
