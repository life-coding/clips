/**
 * FX7: Report 유형 탭을 주소로 바로 연다(`#/report?tab=ddos`, 기간 없음). 보고서 프리셋이 기간을 적을 때 탭을 지우지 않는다.
 * fetch를 대역으로 둔다(AGENTS.md §6).
 */
import { render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ContentBoard, ContentBoardSummary, ContentWidget } from '@web/api-client';
import { ContentEnvContext, EMPTY_ENV, type ContentEnv } from '../content/environment.tsx';
import { ReportScreen } from '../content/screens.tsx';
import { forgetWidgetData } from '../content/useWidgetData.ts';

const COUNT: ContentWidget = {
  id: 'w.count',
  spec_ref: null,
  title: '이벤트 수',
  question: '얼마나',
  basis: 'raw',
  availability: { state: 'available', reasons: [] },
  source: { kind: 'stats', request: { version: 'v0', aggregation: { kind: 'count' } }, auto_interval: false, compare: 'none' },
  viz: { kind: 'stat', value: { column: 'count' } },
  drilldown: null,
  group: 'any',
  interaction: { defaults: { value: null, bucket: null, tile: null, row: null }, actions: [] },
};

function board(id: string, order: number, tab: string, label: string, codes: number[]): ContentBoard {
  return {
    pack_version: 'sha256:test',
    presentation: 'page',
    id,
    spec_ref: null,
    title: id,
    description: null,
    menu: { section: 'report', order, label, tab, tab_label: label },
    device_types: codes.map((code) => ({ code, name: `T${code}`, display_name: `유형${code}` })),
    enabled: true,
    disabled_reason: null,
    device_selector: false,
    time: { default_range: '7d', ranges: ['7d'], max_range: '31d' },
    refresh_s: 0,
    params: [],
    filter_fields: [],
    layout: { columns: 12, items: [{ widget: COUNT.id, x: 0, y: 0, w: 12, h: 2, refresh_s: 0 }] },
    widgets: { [COUNT.id]: COUNT },
  };
}

const BOARDS = [board('report.overview', 10, 'overview', '통합', []), board('report.ddos', 40, 'ddos', 'DDoS', [4])];
const summary = ({ id, title, description, menu, device_types, enabled, disabled_reason, presentation }: ContentBoard): ContentBoardSummary => ({
  id,
  title,
  description,
  menu,
  device_types,
  enabled,
  disabled_reason,
  presentation,
});
const ENV: ContentEnv = { ...EMPTY_ENV, boards: BOARDS.map(summary), listed: true, entitiesReady: true };

function serve(): void {
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string | URL | Request) => {
      const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
      const json = (value: unknown, code = 200): Response => new Response(JSON.stringify(value), { status: code, headers: { 'Content-Type': 'application/json', 'X-Request-Id': 't' } });
      const found = BOARDS.find((candidate) => url.pathname === `/api/v1/content/boards/${candidate.id}`);
      if (found !== undefined) return json(found);
      if (url.pathname === '/api/v1/stats/query') {
        const meta = { engine: 'clickhouse', engine_default_used: true, took_ms: 1, scanned_rows: 1, returned_rows: 1, truncated: false, request_id: 't', from_rollup: true, rollup_interval: '1m' };
        return json({ meta, result: { columns: [{ name: 'count', role: 'metric' }], rows: [[2]] } });
      }
      if (url.pathname === '/api/v1/devices/status') return json({ collected_at: '2026-12-25T00:00:00Z', stale_after_seconds: 300, history_available: true, devices: [], page: { has_more: false, next_cursor: null } });
      if (url.pathname === '/api/v1/dictionaries') return json({ dictionaries: [] });
      return json({ type: 'about:blank', title: 'nope', status: 404 }, 404);
    }),
  );
}

const hashQuery = (): URLSearchParams => new URLSearchParams(globalThis.location.hash.split('?')[1] ?? '');
const selectedTab = (): string | null | undefined =>
  within(screen.getByRole('tablist', { name: '보고서 탭' }))
    .getAllByRole('tab')
    .find((tab) => tab.getAttribute('aria-selected') === 'true')
    ?.textContent;

beforeEach(() => forgetWidgetData());
afterEach(() => {
  vi.unstubAllGlobals();
  globalThis.location.hash = '';
});

describe('Report 유형 탭 바로 열기', () => {
  it('처음부터 ?tab=ddos(기간 없음)로 열면 DDoS 탭에 기간이 적히고 tab=은 남는다', async () => {
    globalThis.location.hash = '#/report?tab=ddos';
    serve();
    render(
      <ContentEnvContext.Provider value={ENV}>
        <ReportScreen />
      </ContentEnvContext.Provider>,
    );
    await waitFor(() => expect(hashQuery().get('from')).not.toBeNull());
    expect(hashQuery().get('tab')).toBe('ddos');
    expect(selectedTab()).toContain('DDoS');
  });

  it('통합 보고서를 연 채 ?tab=ddos(기간 없음)로 가도 DDoS 탭이 열리고 tab=은 남는다', async () => {
    globalThis.location.hash = '#/report';
    serve();
    render(
      <ContentEnvContext.Provider value={ENV}>
        <ReportScreen />
      </ContentEnvContext.Provider>,
    );
    await waitFor(() => expect(hashQuery().get('from')).not.toBeNull());
    await screen.findByText('이벤트 수');
    globalThis.location.hash = '#/report?tab=ddos';
    await waitFor(() => expect(hashQuery().get('from')).not.toBeNull());
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(hashQuery().get('tab')).toBe('ddos');
    expect(selectedTab()).toContain('DDoS');
  });
});
