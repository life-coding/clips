/**
 * A27 새 위젯 골든(docs/spec/type-content.md §4.6, 작업 A27): 콘텐츠 팩의 새 위젯마다 목 저장소(가짜 값 — 스키마 사전·`example`에서 만든
 * 레코드, log-store.ts typeContentFields·buildTypeContentCounters)로 펼친 질의를 실제로 돌려, 그 위젯이 그릴 칸이 결과에 있고 행이 나오는지 본다.
 * 알람 원천(CC1)은 목 알람 목록을 콘솔과 같은 규칙으로 부른다. 네트워크에 의존하지 않는다.
 */
import { describe, expect, it } from 'vitest';
import type { ContentComponents } from '@web/api-client';
import { MockState } from '../state.ts';
import { runSearch, runStats } from '../query.ts';

type Widget = ContentComponents['schemas']['Widget'];

const NOW_MS = Date.parse('2026-12-01T00:00:00Z');
const RANGE = { from: '2026-11-30T00:00:00Z', to: '2026-12-01T00:00:00Z' };

/** 새 위젯 → 놓인 보드, 목 데이터에서 행이 나와야 하는가. */
const NEW_WIDGETS: ReadonlyArray<readonly [string, string, boolean]> = [
  ['fw.denied_then_allowed', 'analysis.firewall', true],
  ['fw.nat_lookup', 'analysis.firewall', true],
  ['fw.intel_hits_by_kind', 'monitor.firewall', true],
  ['fw.cnc_hosts', 'monitor.firewall', true],
  ['ips.category_trend', 'dashboard.ips', true],
  ['ips.high_sev_allowed', 'monitor.ips', true],
  ['ips.fp_candidates', 'analysis.ips', true],
  ['ips.outbound_sources', 'monitor.ips', true],
  ['ddos.top_targets', 'monitor.ddos', true],
  ['ddos.drop_by_defense', 'monitor.ddos', true],
  ['ddos.inbound_baseline', 'dashboard.ddos', true],
  ['ddos.port_status', 'monitor.ddos', true],
  ['security.high_severity_feed', 'monitor.overview', true],
  // FX8: Dashboard 유형 탭에서 공통 위젯을 뺀 자리를 채운 유형 고유 숫자(type-tabs T4).
  ['audit.vpn_tunnel_fail_count', 'dashboard.firewall', true],
  ['ips.unblocked_high_count', 'dashboard.ips', true],
  ['ddos.attacked_zones', 'dashboard.ddos', true],
];

/** 그리는 법이 결과에서 읽는 칸(꼬리표·단계 잇기처럼 화면이 만드는 칸은 뺀다). */
function drawnColumns(widget: Widget): string[] {
  const viz = widget.viz as Record<string, unknown>;
  const out: string[] = [];
  const tags = (viz['tags'] as { name?: string } | undefined)?.name;
  for (const col of (viz['columns'] as Array<{ column: string }> | undefined) ?? []) if (col.column !== tags) out.push(col.column);
  for (const key of ['category', 'series']) if (typeof viz[key] === 'string') out.push(viz[key] as string);
  for (const m of (viz['measures'] as Array<{ column: string }> | undefined) ?? []) out.push(m.column);
  // 숫자 타일은 value 칸을 읽는다(derive가 만든 칸은 화면이 계산한다).
  const value = (viz['value'] as { column?: string } | undefined)?.column;
  const derived = ((viz['derive'] as { columns?: Array<{ name: string }> } | undefined)?.columns ?? []).map((c) => c.name);
  if (value !== undefined && !derived.includes(value)) out.push(value);
  return out;
}

describe('A27 새 위젯 골든 — 목 데이터로 펼친 질의를 돌린다', () => {
  const state = new MockState({ processStatusOverrides: {}, refreshStore: false }, NOW_MS);
  const context = state.contentContext();

  for (const [id, boardId, needsRows] of NEW_WIDGETS) {
    it(`${id} (${boardId})`, () => {
      const board = state.content.get(boardId, context);
      const widget = board.widgets[id];
      expect(widget, `${boardId}에 ${id}가 없다`).toBeDefined();
      if (widget === undefined) return;
      expect(widget.availability.state).toBe('available');
      const source = widget.source;
      let columns: string[];
      let rows: unknown[][];
      if (source.kind === 'stats') {
        const ir = { ...source.request, time_range: { ...RANGE, field: 'event_time' } };
        const result = runStats({ ir }, state.eventsFor({ ir }), 'req').response.result;
        columns = result.columns.map((c: { name: string }) => c.name);
        rows = result.rows;
        for (const input of source.inputs ?? []) {
          const inputIr = { ...input.request, time_range: { ...RANGE, field: 'event_time' } };
          const aux = runStats({ ir: inputIr }, state.eventsFor({ ir: inputIr }), 'req').response.result;
          expect(aux.columns.length).toBeGreaterThan(0);
        }
      } else if (source.kind === 'search') {
        const ir = { ...source.request, time_range: { ...RANGE, field: 'event_time' }, page: { size: source.request['limit'] } };
        const result = runSearch({ ir }, state.eventsFor({ ir }), 'req').response;
        columns = (source.request['fields'] as string[] | undefined) ?? [];
        rows = result.rows.map((row: { fields: Record<string, unknown> }) => columns.map((c) => row.fields[c]));
      } else {
        throw new Error(`이 표는 IR 위젯만: ${source.kind}`);
      }
      const viz = widget.viz as Record<string, unknown>;
      if (viz['kind'] !== 'chain') {
        for (const column of drawnColumns(widget)) expect(columns, `${id}: 그릴 칸 ${column}이 결과에 없다`).toContain(column);
      }
      if (needsRows) expect(rows.length, `${id}: 목 데이터에서 행이 없다`).toBeGreaterThan(0);
    });
  }
});

describe('A27 알람 원천(CC1) — 목 알람 목록', () => {
  const state = new MockState({ processStatusOverrides: {}, refreshStore: false }, NOW_MS);
  const context = state.contentContext();

  it('통합 탭: 룰 없이 열린 알람 셋(new·acknowledged·assigned), 요청 하나', () => {
    const widget = state.content.get('monitor.overview', context).widgets['alerts.open_list'];
    expect(widget?.source).toEqual({
      kind: 'alerts',
      queries: [{ handling_state: ['new', 'acknowledged', 'assigned'] }],
      sort: 'severity',
      range: 'none',
      limit: 1000,
    });
  });

  it('유형 탭: 룰을 고르지 않는다 — 유형은 화면이 device_type_code로 넣는다(FC1, 사용자 룰 알람도 나오게)', () => {
    for (const [board, id] of [
      ['monitor.firewall', 'fw.open_alerts'],
      ['monitor.ips', 'ips.open_alerts'],
      ['monitor.ddos', 'ddos.open_alerts'],
    ] as const) {
      const widget = state.content.get(board, context).widgets[id];
      expect(widget?.source.kind).toBe('alerts');
      if (widget?.source.kind !== 'alerts') continue;
      expect(widget.source.queries.map((q) => q.rule_id)).toEqual([undefined]);
      expect(widget.drilldown?.target).toEqual({ screen: 'alerts' });
    }
  });
});
