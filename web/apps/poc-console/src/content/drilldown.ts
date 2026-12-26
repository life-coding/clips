/**
 * 위젯 드릴다운(J14, SC-R5 · spec/content/README.md §4.4). 누른 행·막대·점 → 갈 곳의 주소.
 *
 * | 대상 | 주소 |
 * |---|---|
 * | `{board}` | `#/board/<id>?range|from,to&p.<to>=<값>` — 누른 칸 값을 대상 화면의 인자로 |
 * | `search` | `#/search?s=` — `pass`는 `field = 값` 조건 칩, `drilldown.filter`(펼친 IR)는 DSL로 적어 함께 |
 * | `log_detail` | 화면 안에서 누른 로그 한 건을 연다(주소 없음) |
 * | `monitor.devices` | `#/monitor/devices`(누른 행에 장비 번호 `device_id`가 있으면 `?device=<번호>` — 그 장비의 옆 패널, J43 MO-K3) |
 * | `alerts` | `#/monitor/alerts`(누른 행이 알람이면 `?alert=<id>`, README §4.35) |
 *
 * 기간: `time: board`면 지금 화면 기간(상대면 상대 그대로), `clicked_bucket`이면 누른 버킷 `[시작, 시작 + 간격)`.
 *
 * J14 결정(README §4.4가 정하지 않은 것 — docs/plan/tasks/J14.md "결정"): Search로 갈 때 **화면의 동적 조건**(장비 고르개로 고른 한 대,
 * 화면 인자)도 함께 들고 간다. 화면에서 본 숫자와 검색 결과가 같은 범위여야 하기 때문이다(SC-R10 "화면 단위 공통 필터"). 위젯의
 * 정적 조건(카테고리·장비 유형)은 콘텐츠가 `drilldown.filter`로 고른 것만 간다 — 그것이 §4.4의 계약이다.
 */
import type { ContentBoard, ContentDrilldown } from '@web/api-client';
import { PATHS } from '@web/shell';
import { newChipId, serializeState, defaultState, type SearchState } from '../search/state.ts';
import type { ConditionChip } from '../search/query.ts';
import { quoteDslValue, isValidFieldName } from '../search/query.ts';
import {
  boardHref,
  paramNode,
  type BoardRange,
  type BoardUrlState,
  type DynamicConditions,
  type IrNode,
  type ResolvedRange,
  type ResultRow,
} from './model.ts';

export type DrillAction =
  | { readonly kind: 'href'; readonly href: string }
  | { readonly kind: 'log'; readonly row: ResultRow }
  /** 알람 행 — 보드에서는 옆 패널로 요약을 연다(R3-24, 화면을 떠나지 않는다). `href`는 새 탭·패널의 "알람 화면에서 열기"용. */
  | { readonly kind: 'alert'; readonly id: string; readonly row: ResultRow; readonly href: string };

export interface DrillContext {
  readonly board: Pick<ContentBoard, 'params'>;
  readonly state: BoardUrlState;
  readonly range: ResolvedRange;
  readonly conditions: DynamicConditions;
  /** 누른 시계열 버킷. 시계열 위젯에서만. */
  readonly bucket?: { readonly startMs: number; readonly spanMs: number };
}

type Scalar = string | number | boolean;

function scalar(value: unknown): Scalar | null {
  return typeof value === 'string' || typeof value === 'number' || typeof value === 'boolean' ? value : null;
}

/** IR 리터럴 노드 값 → DSL 따옴표 글자. 모양이 아니면 `null`. */
function literalDsl(raw: unknown): string | null {
  if (typeof raw !== 'object' || raw === null) return null;
  const value = scalar((raw as Record<string, unknown>)['value']);
  return value === null ? null : quoteDslValue(value);
}

const COMPARE: Readonly<Record<string, string>> = { eq: '=', ne: '!=', lt: '<', lte: '<=', gt: '>', gte: '>=' };

const TEXT_OPS = new Set(['contains', 'starts_with', 'ends_with']);
const PATTERN_OPS = new Set(['wildcard', 'regex']);

/**
 * 문자열 연산 노드 → 연산자 표기(spec/dsl §9: `field contains "…"`, `field wildcard "…"`). 짧은 표기(`f : *x*`)·`/…/`는 쓰지 않는다 —
 * 값이 구조를 바꾸지 않게 늘 따옴표 글이다. 무늬의 `\`·`"`는 따옴표 규칙(§4.2)대로 앞에 `\`를 붙여, 서버가 따옴표를 풀면 원래 무늬가 된다.
 * DSL은 대소문자를 가리는 표기가 없고(§3, D1) 따옴표 안에 줄바꿈을 넣을 수 없어 그런 노드는 `null`이다.
 */
function textDsl(field: string, op: string, text: unknown, caseSensitive: unknown): string | null {
  if (typeof text !== 'string' || text.length === 0 || text.includes('\n') || caseSensitive === true) return null;
  return `${field} ${op} ${quoteDslValue(text)}`;
}

/**
 * 펼친 IR 필터 노드 → 검색 DSL v1 조각(spec/dsl/README.md, 검색 화면이 칩을 적는 것과 같은 따옴표 규칙).
 * 비교·`in`·`exists`·묶음과 문자열 연산(`contains`·`starts_with`·`ends_with`·`wildcard`·`regex` — 연산자 표기)을 옮긴다.
 * 옮기지 못하는 노드가 하나라도 있으면 `null` — 조건 일부만 들고 가면 화면과 다른 결과를 "같은 조건"이라고 보이게 된다.
 */
export function irToDsl(node: unknown, depth = 0): string | null {
  if (depth > 16 || typeof node !== 'object' || node === null) return null;
  const record = node as Record<string, unknown>;
  const op = record['op'];
  const field = record['field'];
  if (typeof op !== 'string') return null;
  if (op === 'and' || op === 'or') {
    const parts = (Array.isArray(record['nodes']) ? record['nodes'] : []).map((child) => irToDsl(child, depth + 1));
    if (parts.length === 0 || parts.some((part) => part === null)) return null;
    return parts.length === 1 ? parts[0] ?? null : `(${parts.join(op === 'and' ? ' AND ' : ' OR ')})`;
  }
  if (op === 'not') {
    const inner = irToDsl(record['node'], depth + 1);
    return inner === null ? null : `NOT (${inner})`;
  }
  if (typeof field !== 'string' || !isValidFieldName(field)) return null;
  if (op === 'exists') return `_exists_ : ${field}`;
  if (op === 'in') {
    const values = (Array.isArray(record['values']) ? record['values'] : []).map(literalDsl);
    if (values.length === 0 || values.some((value) => value === null)) return null;
    return `${field} IN (${values.join(', ')})`;
  }
  if (TEXT_OPS.has(op)) return textDsl(field, op, record['value'], record['case_sensitive']);
  if (PATTERN_OPS.has(op)) return textDsl(field, op, record['pattern'], record['case_sensitive']);
  const symbol = COMPARE[op];
  const value = literalDsl(record['value']);
  return symbol === undefined || value === null ? null : `${field} ${symbol} ${value}`;
}

function chip(field: string, value: Scalar): ConditionChip {
  return { id: newChipId(), field, value, exclude: false, enabled: true };
}

function searchRange(drilldown: Pick<ContentDrilldown, 'time'>, context: DrillContext): { state: SearchState } {
  if (drilldown.time === 'clicked_bucket' && context.bucket !== undefined) {
    const from = new Date(context.bucket.startMs).toISOString();
    const to = new Date(context.bucket.startMs + context.bucket.spanMs).toISOString();
    return { state: defaultState({ from, to, field: 'event_time' }, null) };
  }
  const relative = context.state.range.kind === 'relative' ? Math.round((context.range.toMs - context.range.fromMs) / 1000) : null;
  return {
    state: defaultState(
      { from: new Date(context.range.fromMs).toISOString(), to: new Date(context.range.toMs).toISOString(), field: 'event_time' },
      relative,
    ),
  };
}

/**
 * Search 주소. 들고 갈 조건을 옮기지 못하면 `dropped`가 참이다(화면이 알린다).
 * `extra`는 이 자리에 붙는 필터 알약 조건(J16, README §4.18 `search`: "이 자리에 붙는 알약 + 화면 기간 + 누른 행").
 */
export function searchHref(
  drilldown: Pick<ContentDrilldown, 'pass' | 'filter' | 'time'>,
  row: ResultRow,
  context: DrillContext,
  extra: readonly unknown[] = [],
): { readonly href: string; readonly dropped: boolean } {
  const { state } = searchRange(drilldown, context);
  const chips: ConditionChip[] = [];
  for (const pass of drilldown.pass) {
    const value = scalar(row[pass.column]);
    if (value !== null && isValidFieldName(pass.to)) chips.push(chip(pass.to, value));
  }
  if (context.conditions.device !== null) chips.push(chip('device_id', context.conditions.device));
  const fragments: string[] = [];
  let dropped = false;
  const nodes: unknown[] = [drilldown.filter, ...context.board.params.flatMap((param) => {
    const literal = context.conditions.params.get(param.name);
    const node = literal === undefined ? null : paramNode(param, literal);
    return node === null ? [] : [node];
  }), ...extra];
  for (const node of nodes) {
    if (node === null || node === undefined) continue;
    const dsl = irToDsl(node);
    if (dsl === null) dropped = true;
    else fragments.push(dsl);
  }
  const next: SearchState = { ...state, chips, dsl: fragments.join(' AND ') };
  return { href: `#${PATHS.search}?${serializeState(next)}`, dropped };
}

function boardRange(drilldown: ContentDrilldown, context: DrillContext): BoardRange {
  if (drilldown.time === 'clicked_bucket' && context.bucket !== undefined) {
    return { kind: 'absolute', fromMs: context.bucket.startMs, toMs: context.bucket.startMs + context.bucket.spanMs };
  }
  return context.state.range;
}

/**
 * 누른 행 → 갈 곳. 드릴다운이 없거나, 대상 화면 인자로 넘길 값이 행에 없으면 `null`(누를 수 없게 그린다).
 */
export function drillAction(chosen: ContentDrilldown | null, row: ResultRow, context: DrillContext): DrillAction | null {
  if (chosen === null) return null;
  const drilldown = routeFor(chosen, row);
  const target = drilldown.target;
  if ('board' in target) {
    const params: Record<string, string> = {};
    for (const pass of drilldown.pass) {
      const value = scalar(row[pass.column]);
      if (value === null) return null;
      params[pass.to] = String(value);
    }
    // 대상 화면의 장비는 고르지 않는다 — 장비 유형이 다를 수 있다. 기간만 들고 간다.
    // 대상이 보기 있는 화면이면(S11-IA `target.view`) 보기를 `view=`로 적는다 — 화면 경로가 탭(`tab=`)·고르개(`view=`)로 바꾼다.
    const href = boardHref(target.board, { range: boardRange(drilldown, context), device: null, params });
    return { kind: 'href', href: target.view === undefined ? href : `${href}&view=${encodeURIComponent(target.view)}` };
  }
  switch (target.screen) {
    case 'search':
      return { kind: 'href', href: searchHref(drilldown, row, context).href };
    case 'log_detail':
      return { kind: 'log', row };
    case 'monitor.devices': {
      // 장비 행(끊긴 장비 목록·장비 건강 표)이면 그 장비의 옆 패널을 바로 연다 — 통합 화면에서 원인까지 클릭 2번(MO-K3).
      const id = scalar(row['device_id']);
      const device = typeof id === 'number' ? id : typeof id === 'string' && /^[0-9]{1,18}$/.test(id) ? Number(id) : null;
      return { kind: 'href', href: `#${PATHS.monitorDevices}${device !== null && Number.isSafeInteger(device) ? `?device=${device}` : ''}` };
    }
    case 'alerts': {
      // 알람 원천(README §4.35): 누른 행이 알람이면 보드 안 옆 패널로 요약을 연다(R3-24 — 개체 값처럼 화면을 떠나지 않는다).
      // 숫자·막대면 알람 목록으로 간다.
      const id = row['id'];
      if (typeof id === 'string' && id.length > 0) {
        return { kind: 'alert', id, row, href: `#${PATHS.monitorAlerts}?alert=${encodeURIComponent(id)}` };
      }
      return { kind: 'href', href: `#${PATHS.monitorAlerts}` };
    }
    default: {
      const exhaustive: never = target.screen;
      return exhaustive;
    }
  }
}

/**
 * 값별 대상(`routes`, README §4.14, S10): 누른 행의 `column` 값이 처음 맞는 `cases[]`의 대상·넘길 값·조건으로 바꾼다. 비교는
 * `row_filter`와 같다(수는 수로, 글자는 그대로). 맞는 것이 없거나 `routes`가 없으면(S10 이전 server) 기본 대상 그대로.
 */
export function routeFor(drilldown: ContentDrilldown, row: ResultRow): ContentDrilldown {
  const routes = drilldown.routes;
  if (routes === undefined) return drilldown;
  const value = row[routes.column];
  const hit = routes.cases.find((entry) => entry.in.some((candidate) => (typeof candidate === 'number' ? value === candidate : typeof value === 'string' && value === candidate)));
  return hit === undefined ? drilldown : { ...drilldown, target: hit.target, pass: hit.pass, filter: hit.filter };
}

/** 드릴다운 대상의 사람이 읽는 이름(툴팁·접근성). */
export function drillLabel(drilldown: ContentDrilldown | null, boardTitles: ReadonlyMap<string, string>): string | null {
  if (drilldown === null) return null;
  const target = drilldown.target;
  if ('board' in target) return `${boardTitles.get(target.board) ?? target.board} 화면으로`;
  switch (target.screen) {
    case 'search':
      return '로그 검색으로';
    case 'log_detail':
      return '로그 상세 보기';
    case 'monitor.devices':
      return 'Monitor › Devices로';
    case 'alerts':
      return 'Alerts 화면으로';
    default: {
      const exhaustive: never = target.screen;
      return exhaustive;
    }
  }
}

export type { IrNode };
