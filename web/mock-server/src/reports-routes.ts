/**
 * 보고서 경로 묶음(J40): reports.yaml 전부 + 보고서 작업 상태(jobs.yaml `getJob`, `job-report-N`) + 통지 채널 목록(alerting.yaml, 메일 서버 고르기).
 *
 * server.ts가 J34 묶음 다음에 부른다. 맞는 경로가 아니면 `null`. 권한은 reports.yaml §5 — 막는 것은 여기(목의 server)다.
 */
import type { AccessStore } from './access.ts';
import type { ReportStore } from './reports.ts';
import { badRequest } from './problems.ts';

export interface ReportRouteResult {
  readonly status: number;
  readonly body?: unknown;
  /** 파일 받기. `utf8Name`은 `filename*`로 준다(RP-N5). */
  readonly file?: { readonly contentType: string; readonly value: Uint8Array; readonly filename: string; readonly utf8Name: string };
}

const NAME = /^[a-z0-9]{1,64}$/;

function id(segment: string | undefined, what: string): string {
  const text = decodeURIComponent(segment ?? '');
  if (!NAME.test(text)) throw badRequest(`${what} 모양이 틀렸다.`, [{ pointer: `/${what}`, reason: '^[a-z0-9]{1,64}$' }]);
  return text;
}

export async function routeReports(
  reports: ReportStore,
  access: AccessStore,
  method: string,
  url: URL,
  readBody: () => Promise<unknown>,
  nowMs: number,
): Promise<ReportRouteResult | null> {
  const path = url.pathname;

  if (path === '/api/v1/notification-channels' && method === 'GET') {
    access.require('view', '통지 채널 조회');
    return { status: 200, body: reports.channels() };
  }
  const jobMatch = /^\/api\/v1\/jobs\/(job-report-[0-9]+)$/.exec(path);
  if (jobMatch !== null && method === 'GET') {
    access.require('view', '작업 상태');
    return { status: 200, body: reports.job(jobMatch[1] ?? '', nowMs) };
  }
  if (!path.startsWith('/api/v1/reports/')) return null;

  if (path === '/api/v1/reports/runs') {
    if (method === 'GET') {
      access.require('view', '보고서 이력');
      return { status: 200, body: reports.list(url.searchParams, nowMs) };
    }
    if (method === 'POST') {
      const me = access.require('change', '보고서 만들기');
      return { status: 202, body: reports.create(await readBody(), me.id, nowMs) };
    }
  }
  const runMatch = /^\/api\/v1\/reports\/runs\/([^/]+)(?:\/(retry|deliveries|files\/([^/]+)))?$/.exec(path);
  if (runMatch !== null) {
    const runId = id(runMatch[1], 'runId');
    const action = runMatch[2];
    if (action === undefined && method === 'GET') {
      access.require('view', '보고서 이력');
      return { status: 200, body: reports.get(runId, nowMs) };
    }
    if (action === 'retry' && method === 'POST') {
      const me = access.require('change', '보고서 다시 시도');
      return { status: 202, body: reports.retry(runId, me.id, nowMs) };
    }
    if (action === 'deliveries' && method === 'POST') {
      const me = access.require('change', '보고서 다시 보내기');
      return { status: 202, body: reports.deliver(runId, await readBody(), me.id, nowMs) };
    }
    if (action?.startsWith('files/') === true && method === 'GET') {
      access.require('export', '보고서 파일 받기');
      return { status: 200, file: reports.file(runId, decodeURIComponent(runMatch[3] ?? ''), nowMs) };
    }
  }

  if (path === '/api/v1/reports/schedules') {
    if (method === 'GET') {
      access.require('view', '보고서 예약 조회');
      return { status: 200, body: reports.listSchedules() };
    }
    if (method === 'POST') {
      const me = access.require('change', '보고서 예약');
      return { status: 201, body: reports.createSchedule(await readBody(), me, nowMs) };
    }
  }
  if (path === '/api/v1/reports/schedule-tests' && method === 'POST') {
    const me = access.require('change', '보고서 보내 보기');
    return { status: 202, body: reports.test(null, await readBody(), me.id, nowMs) };
  }
  const scheduleMatch = /^\/api\/v1\/reports\/schedules\/([^/]+)(\/test)?$/.exec(path);
  if (scheduleMatch !== null) {
    const scheduleId = id(scheduleMatch[1], 'scheduleId');
    if (scheduleMatch[2] === '/test' && method === 'POST') {
      const me = access.require('change', '보고서 보내 보기');
      return { status: 202, body: reports.test(scheduleId, undefined, me.id, nowMs) };
    }
    if (scheduleMatch[2] === undefined) {
      if (method === 'GET') {
        access.require('view', '보고서 예약 조회');
        return { status: 200, body: reports.getSchedule(scheduleId) };
      }
      if (method === 'PUT') {
        const me = access.require('change', '보고서 예약');
        return { status: 200, body: reports.updateSchedule(scheduleId, await readBody(), me.id, nowMs) };
      }
      if (method === 'DELETE') {
        const me = access.require('change', '보고서 예약');
        reports.deleteSchedule(scheduleId, me.id);
        return { status: 204 };
      }
    }
  }
  return null;
}
