/**
 * 알람 설정 경로(J41): 룰 목록·만들기·고치기·지우기·덮어쓰기, 미리보기 작업(`job-alertpreview-*`), 통지 채널·시험 발송, 유지보수 창.
 * 알람 목록·처리(J31)는 server.ts에 그대로 있다. 맞는 경로가 아니면 `null`.
 */
import { badRequest } from './problems.ts';
import type { AlertSettingsStore } from './alert-settings.ts';

export interface RouteResult {
  readonly status: number;
  /** 없으면 `204`. */
  readonly body?: unknown;
}

const RULE = /^\/api\/v1\/alert-rules\/([^/]+)(\/override)?$/;
const CHANNEL = /^\/api\/v1\/notification-channels\/([^/]+)(\/test)?$/;
const WINDOW = /^\/api\/v1\/maintenance-windows\/([^/]+)$/;
const JOB = /^\/api\/v1\/jobs\/(job-alertpreview-[0-9]{1,9})$/;

function windowId(text: string): number {
  if (!/^[1-9][0-9]{0,15}$/.test(text)) throw badRequest('windowId는 1 이상 정수다.', [{ pointer: '/windowId', reason: '1 이상 정수' }]);
  return Number(text);
}

export async function routeAlertSettings(store: AlertSettingsStore, method: string, url: URL, readBody: () => Promise<unknown>, nowMs: number): Promise<RouteResult | null> {
  const path = url.pathname;
  if (path === '/api/v1/alert-rules') {
    if (method === 'GET') return { status: 200, body: store.listRules(url.searchParams) };
    if (method === 'POST') return { status: 201, body: store.createRule(await readBody(), nowMs) };
    return null;
  }
  if (path === '/api/v1/alert-rules/preview' && method === 'POST') return { status: 202, body: store.startPreview(await readBody(), nowMs) };
  const rule = RULE.exec(path);
  if (rule !== null) {
    const id = decodeURIComponent(rule[1] ?? '');
    if (rule[2] === undefined) {
      if (method === 'GET') return { status: 200, body: store.rule(id) };
      if (method === 'PUT') return { status: 200, body: store.updateRule(id, await readBody(), nowMs) };
      if (method === 'DELETE') {
        store.deleteRule(id);
        return { status: 204 };
      }
    } else {
      if (method === 'PUT') return { status: 200, body: store.putOverride(id, await readBody()) };
      if (method === 'DELETE') return { status: 200, body: store.deleteOverride(id) };
    }
    return null;
  }
  const job = JOB.exec(path);
  if (job !== null) {
    if (method === 'GET') return { status: 200, body: store.job(job[1] ?? '', nowMs) };
    if (method === 'DELETE') return { status: 200, body: store.cancelJob(job[1] ?? '', nowMs) };
    return null;
  }
  if (path === '/api/v1/notification-channels') {
    if (method === 'GET') return { status: 200, body: store.listChannels() };
    if (method === 'POST') return { status: 201, body: store.createChannel(await readBody(), nowMs) };
    return null;
  }
  const channel = CHANNEL.exec(path);
  if (channel !== null) {
    const id = decodeURIComponent(channel[1] ?? '');
    if (channel[2] !== undefined) return method === 'POST' ? { status: 200, body: store.testChannel(id, nowMs) } : null;
    if (method === 'GET') return { status: 200, body: store.channel(id) };
    if (method === 'PUT') return { status: 200, body: store.updateChannel(id, await readBody(), nowMs) };
    if (method === 'DELETE') {
      store.deleteChannel(id);
      return { status: 204 };
    }
    return null;
  }
  if (path === '/api/v1/maintenance-windows') {
    if (method === 'GET') return { status: 200, body: store.listWindows(url.searchParams, nowMs) };
    if (method === 'POST') return { status: 201, body: store.createWindow(await readBody(), nowMs) };
    return null;
  }
  const window = WINDOW.exec(path);
  if (window !== null) {
    const id = windowId(decodeURIComponent(window[1] ?? ''));
    if (method === 'GET') return { status: 200, body: store.window(id, nowMs) };
    if (method === 'PUT') return { status: 200, body: store.updateWindow(id, await readBody(), nowMs) };
    if (method === 'DELETE') {
      store.deleteWindow(id);
      return { status: 204 };
    }
  }
  return null;
}
