/**
 * S13 화면 글자(J20, spec/ir/README.md §3.2·§3.3, docs/plan/tasks/S13.md "J"):
 *
 * - 근사 지표: `percentile`(기본 `approximate: true`) 칸의 이름 뒤에 " (근사)"를 붙이고, 머리에 "근사" 칩을 둔다.
 *   `distinct_count`도 기본 근사지만 S13 목록 밖이라 카드 글자는 바꾸지 않는다(통계 화면만 표시 — J20 남은 문제).
 *   어느 칸이 근사인지는 위젯 질의(`source.request`·`source.inputs[].request`)의 `aggregation.metrics`로 안다 —
 *   결과가 오기 전에도(표 머리·고르개 글자) 같은 글자여야 해서 응답의 `columns[].approximate`를 기다리지 않는다.
 * - 공격 시계열: 원천 `attacks`의 `time_series`는 공격을 **시작한 버킷 하나**에만 센다(§3.3) — 이름 없는 `count` 값은 "시작한 공격 수"로 적는다.
 *   "진행 중인 공격 수"로 읽히지 않게 하려는 것이다.
 *
 * 콘텐츠가 적은 `label`은 지우지 않는다(근사 표시는 그 뒤에 붙인다).
 */
import type { ContentWidget, Viz } from '@web/api-client';

export const APPROX_SUFFIX = ' (근사)';
export const APPROX_TITLE = '근사(±1% 순위)';
export const ATTACK_STARTS_LABEL = '시작한 공격 수';

interface QueryFacts {
  readonly approx: ReadonlySet<string>;
  readonly attackSeries: boolean;
}

const MAIN = 'main';

function metricName(metric: Record<string, unknown>): string | null {
  if (typeof metric['alias'] === 'string') return metric['alias'];
  const op = metric['op'];
  const field = metric['field'];
  if (op === 'percentile' && typeof field === 'string' && typeof metric['p'] === 'number') return `p${metric['p']}_${field}`;
  return null;
}

function factsOf(request: Record<string, unknown> | undefined): QueryFacts {
  const aggregation = request?.['aggregation'];
  if (typeof aggregation !== 'object' || aggregation === null) return { approx: new Set(), attackSeries: false };
  const agg = aggregation as Record<string, unknown>;
  const approx = new Set<string>();
  const metrics = Array.isArray(agg['metrics']) ? (agg['metrics'] as unknown[]) : [];
  for (const raw of metrics) {
    if (typeof raw !== 'object' || raw === null) continue;
    const metric = raw as Record<string, unknown>;
    if (metric['op'] === 'percentile' && metric['approximate'] !== false) {
      const name = metricName(metric);
      if (name !== null) approx.add(name);
    }
  }
  return { approx, attackSeries: request?.['source'] === 'attacks' && agg['kind'] === 'time_series' };
}

/** 질의 id(`main` = 원천) → 근사 칸·공격 시계열 여부. */
export function widgetQueryFacts(widget: ContentWidget): ReadonlyMap<string, QueryFacts> {
  const out = new Map<string, QueryFacts>();
  if (widget.source.kind === 'device_status' || widget.source.kind === 'alerts' || widget.source.kind === 'device_outages' || widget.source.kind === 'alert_summary') return out;
  out.set(MAIN, factsOf(widget.source.request));
  if (widget.source.kind === 'stats') {
    for (const input of widget.source.inputs ?? []) out.set(input.id, factsOf(input.request));
  }
  return out;
}

/** 위젯 전체에 근사 칸이 하나라도 있나(머리 칩). */
export function hasApproximate(facts: ReadonlyMap<string, QueryFacts>): boolean {
  return [...facts.values()].some((fact) => fact.approx.size > 0);
}

/**
 * 그림 설정의 칸 글자를 S13 규칙으로 고친 새 설정. 바꿀 것이 없으면 같은 객체를 돌려준다.
 * `{column, label?}` 모양(Measure·TableColumn)만 고친다. `input`을 가진 객체(층·행 추이 등) 아래는 그 질의의 사실로 본다.
 */
export function relabelViz<T extends Viz>(viz: T, facts: ReadonlyMap<string, QueryFacts>): T {
  if (facts.size === 0 || ![...facts.values()].some((fact) => fact.approx.size > 0 || fact.attackSeries)) return viz;
  const walk = (node: unknown, query: string): unknown => {
    if (Array.isArray(node)) {
      let changed = false;
      const next = node.map((item) => {
        const out = walk(item, query);
        if (out !== item) changed = true;
        return out;
      });
      return changed ? next : node;
    }
    if (typeof node !== 'object' || node === null) return node;
    const record = node as Record<string, unknown>;
    const here = typeof record['input'] === 'string' ? record['input'] : query;
    const fact = facts.get(here);
    let result: Record<string, unknown> = record;
    if (typeof record['column'] === 'string' && fact !== undefined) {
      const column = record['column'];
      const label = typeof record['label'] === 'string' ? record['label'] : undefined;
      if (fact.approx.has(column) && !(label ?? '').endsWith(APPROX_SUFFIX)) result = { ...record, label: `${label ?? column}${APPROX_SUFFIX}` };
      else if (fact.attackSeries && column === 'count' && label === undefined) result = { ...record, label: ATTACK_STARTS_LABEL };
    }
    for (const [key, value] of Object.entries(record)) {
      if (typeof value !== 'object' || value === null) continue;
      const out = walk(value, here);
      if (out !== value) {
        if (result === record) result = { ...record };
        result[key] = out;
      }
    }
    return result;
  };
  return walk(viz, MAIN) as T;
}
