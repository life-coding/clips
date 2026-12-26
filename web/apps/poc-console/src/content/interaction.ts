/**
 * 누르기 모델(J16, spec/content/README.md §4.18, content.yaml `WidgetInteraction`, SC2-D19) — 순수 규칙.
 *
 * 화면은 server가 푼 `interaction`(누르는 곳마다 기본 동작 + 메뉴 동작)만 보고 누르기를 그린다. 필드 이름·개체 종류·장비 유형을
 * 코드가 알 필요가 없다(ADR-0009). `interaction`이 없는 응답(S11-IA 이전 server)은 이 파일을 쓰지 않고 v1처럼 `drilldown`으로 이동한다.
 *
 * 누른 자리(`ClickTarget`) + 위젯 동작 → 메뉴 항목(`PlannedAction`) 목록. 실행(알약 더하기·옆 패널·이동)은 화면(BoardPage)이 한다.
 */
import type { ContentAction, ContentActionKind, ContentBoard, ContentEntity, ContentFilterField, ContentWidget } from '@web/api-client';
import { drillAction, searchHref, type DrillContext } from './drilldown.ts';
import type { IrNode, ResultRow } from './model.ts';
import { pillValueOf } from './pills.ts';

/** 누르는 곳(content.yaml `WidgetInteraction.defaults`의 키). */
export type Place = 'value' | 'bucket' | 'tile' | 'row';

export interface ClickTarget {
  readonly place: Place;
  /** 누른 행(집계 행·검색 행·막대의 범주·계열 값). */
  readonly row: ResultRow;
  /** 누른 칸(표의 칸, 막대의 범주 칸). 모르면 `null` — 행의 필드 칸을 모두 쓴다. */
  readonly column: string | null;
  /** 시계열 버킷(누른 칸 `[start, start + span)`). */
  readonly bucket?: { readonly startMs: number; readonly spanMs: number };
  /** 표의 보이는 행(J23) — 옆 패널 안 표에서 연 개체를 `↑` `↓`로 앞뒤 행의 개체로 넘길 때. */
  readonly siblings?: readonly ResultRow[];
}

/** 알약 하나(필드 = 값). 상수 알약은 `ref`. */
export type PillDraft =
  | { readonly kind: 'field'; readonly field: string; readonly value: string }
  | { readonly kind: 'const'; readonly ref: string };

/** 메뉴 항목 하나 — 실행에 필요한 것을 미리 풀어 둔다(메뉴가 열린 뒤 데이터가 바뀌어도 누른 값 그대로). */
export type PlannedAction =
  | { readonly kind: 'filter' | 'exclude'; readonly label: string; readonly pills: readonly PillDraft[] }
  | { readonly kind: 'peek'; readonly label: string; readonly entity: string; readonly value: string; readonly drawer: string; readonly field: string }
  | {
      readonly kind: 'search' | 'open';
      readonly label: string;
      readonly href: string | null;
      readonly log?: ResultRow;
      /** 알람 행(R3-24): 그냥 누르면 옆 패널, 새 탭이면 `href`(알람 화면). */
      readonly alert?: { readonly id: string; readonly row: ResultRow };
    }
  | { readonly kind: 'time_zoom'; readonly label: string; readonly fromMs: number; readonly toMs: number }
  | { readonly kind: 'expand'; readonly label: string; readonly row: ResultRow };

/** 메뉴 기본 문구(짝 문서 §2.3). 콘텐츠 `label`이 있으면 그것. */
export const ACTION_TEXT: Readonly<Record<ContentActionKind, string>> = {
  filter: '이 값만 보기',
  exclude: '이 값 빼기',
  peek: '상세 보기',
  search: '검색에서 열기',
  open: '화면으로 이동',
  time_zoom: '이 구간으로 기간 좁히기',
  expand: '행 펼치기',
};

export interface PlanContext {
  readonly widget: ContentWidget;
  readonly fields: ReadonlyMap<string, ContentFilterField>;
  readonly entities: ReadonlyMap<string, ContentEntity>;
  /** 이 자리에 붙는 켜진 알약 조건(검색으로 들고 간다). */
  readonly pillNodes: readonly IrNode[];
  readonly drill: DrillContext | null;
  /** 이동 동작의 대상 화면 주소를 보기 있는 화면 경로로 바꾼다(`#/board/monitor.security?view=` → `#/monitor/security?tab=`). */
  readonly rewriteHref?: (href: string) => string;
}

/** 이 칸의 값으로 알약을 만들 수 있는가(알약 필드이고 값이 스칼라). */
function fieldValue(context: PlanContext, column: string, row: ResultRow): string | null {
  if (!context.fields.has(column)) return null;
  return pillValueOf(row[column]);
}

/** 거르기·빼기에 쓸 칸: 누른 칸이 동작 칸이면 그것 하나, 아니면 행에 값이 있는 동작 칸 — 표는 첫 칸, 막대·행렬은 모두(두 값 함께). */
function filterColumns(action: ContentAction, target: ClickTarget, context: PlanContext): string[] {
  const candidates = action.columns.length > 0 ? action.columns : [...context.fields.keys()];
  const usable = candidates.filter((column) => fieldValue(context, column, target.row) !== null);
  if (target.column !== null) {
    if (usable.includes(target.column)) return [target.column];
    // 표의 수 칸(건수)을 눌렀으면 그 행의 첫 필드 칸으로 거른다.
    return usable.slice(0, 1);
  }
  return usable;
}

function peekPlan(action: ContentAction, target: ClickTarget, context: PlanContext): PlannedAction | null {
  // 누른 칸이 필드 칸이 아니면(건수 같은 수 칸) 그 행의 첫 개체 칸 — 표의 수를 눌러도 그 행의 개체가 열린다.
  const clicked = target.column !== null && context.fields.has(target.column) ? target.column : null;
  const column = action.column ?? clicked ?? Object.keys(target.row).find((name) => context.fields.get(name)?.entity != null) ?? null;
  if (column === null) return null;
  const entity = action.entity ?? context.fields.get(column)?.entity ?? null;
  if (entity === null) return null;
  const value = pillValueOf(target.row[column]);
  if (value === null) return null;
  const drawer = action.drawer ?? context.entities.get(entity)?.drawer ?? null;
  if (drawer === null) return null;
  const title = context.entities.get(entity)?.title ?? entity;
  return { kind: 'peek', label: action.label ?? `${ACTION_TEXT.peek} (${title})`, entity, value, drawer, field: column };
}

/**
 * 누른 자리에서 쓸 수 있는 동작들(메뉴 순서 = `actions` 순서). 그 자리에서 뜻이 없는 동작(값이 없는 거르기, 버킷이 아닌 곳의 기간 좁히기,
 * 대상 인자가 빠진 이동)은 빠진다.
 */
export function planActions(target: ClickTarget, context: PlanContext): PlannedAction[] {
  const interaction = context.widget.interaction;
  if (interaction === undefined) return [];
  const rewrite = context.rewriteHref ?? ((href: string) => href);
  const plans: PlannedAction[] = [];
  for (const action of interaction.actions) {
    const label = action.label ?? ACTION_TEXT[action.kind];
    switch (action.kind) {
      case 'filter':
      case 'exclude': {
        if (target.place === 'tile') {
          if (action.kind !== 'filter' || action.conditions.length === 0) break;
          const pills = action.conditions.flatMap((condition): PillDraft[] => tilePills(condition.const_ref, condition.filter));
          if (pills.length > 0) plans.push({ kind: action.kind, label, pills });
          break;
        }
        const pills = filterColumns(action, target, context).flatMap((column): PillDraft[] => {
          const value = fieldValue(context, column, target.row);
          return value === null ? [] : [{ kind: 'field', field: column, value }];
        });
        if (pills.length > 0) plans.push({ kind: action.kind, label, pills });
        break;
      }
      case 'peek': {
        const plan = peekPlan(action, target, context);
        if (plan !== null) plans.push(plan);
        break;
      }
      case 'search': {
        if (context.drill === null) break;
        const drill = target.bucket === undefined ? context.drill : { ...context.drill, bucket: target.bucket };
        const drilldown = context.widget.drilldown;
        const searching =
          drilldown !== null && 'screen' in drilldown.target && drilldown.target.screen === 'search'
            ? drilldown
            : {
                target: { screen: 'search' as const },
                pass: action.columns.filter((column) => pillValueOf(target.row[column]) !== null).map((column) => ({ column, to: column })),
                filter: null,
                time: target.bucket === undefined ? ('board' as const) : ('clicked_bucket' as const),
              };
        plans.push({ kind: 'search', label, href: searchHref(searching, target.row, drill, context.pillNodes).href });
        break;
      }
      case 'open': {
        if (context.drill === null) break;
        const drill = target.bucket === undefined ? context.drill : { ...context.drill, bucket: target.bucket };
        const result = drillAction(context.widget.drilldown, target.row, drill);
        if (result === null) break;
        plans.push(
          result.kind === 'log'
            ? { kind: 'open', label, href: null, log: result.row }
            : result.kind === 'alert'
              ? { kind: 'open', label, href: result.href, alert: { id: result.id, row: result.row } }
              : { kind: 'open', label, href: rewrite(result.href) },
        );
        break;
      }
      case 'time_zoom':
        if (target.bucket !== undefined) {
          plans.push({ kind: 'time_zoom', label, fromMs: target.bucket.startMs, toMs: target.bucket.startMs + target.bucket.spanMs });
        }
        break;
      case 'expand':
        if (target.place === 'row' || context.widget.source.kind === 'search') plans.push({ kind: 'expand', label, row: target.row });
        break;
      default: {
        const exhaustive: never = action.kind;
        void exhaustive;
      }
    }
  }
  return plans;
}

/** 타일 조건 하나 → 알약: 상수면 상수 알약, `eq`·`in` 노드면 필드 알약. 그 밖(풀 수 없음)은 버린다. */
function tilePills(ref: string | null, filter: Record<string, unknown>): PillDraft[] {
  if (ref !== null) return [{ kind: 'const', ref }];
  const field = filter['field'];
  if (typeof field !== 'string') return [];
  const literals = filter['op'] === 'eq' ? [filter['value']] : filter['op'] === 'in' && Array.isArray(filter['values']) ? filter['values'] : [];
  return literals.flatMap((literal): PillDraft[] => {
    const value = typeof literal === 'object' && literal !== null ? pillValueOf((literal as Record<string, unknown>)['value']) : null;
    return value === null ? [] : [{ kind: 'field', field, value }];
  });
}

/** 그 자리의 기본 동작(그냥 누르기). 없으면 `null` — 메뉴만 연다. 기본 동작이 그 자리에서 뜻이 없으면(값 없음) 역시 `null`. */
export function defaultPlan(target: ClickTarget, context: PlanContext, plans: readonly PlannedAction[] = planActions(target, context)): PlannedAction | null {
  const kind = context.widget.interaction?.defaults[target.place] ?? null;
  if (kind === null) return null;
  if (kind === 'peek' && target.place === 'value' && isCategoryColumn(target.column, context)) {
    // README §4.18(G7·SS-D22): 개체 값은 옆 패널, 범주 값(장비 유형·심각도·국가)은 거르기. 콘텐츠는 위젯마다 기본 하나라 칸 구분은 화면이 한다.
    return plans.find((plan) => plan.kind === 'filter') ?? null;
  }
  return plans.find((plan) => plan.kind === kind) ?? null;
}

/** 범주 칸: 알약이 되는 필드 칸인데 개체 사전에 없는 것(장비 유형·심각도·국가·조치). 칸을 모르면(막대 조각 등) 범주로 보지 않는다. */
export function isCategoryColumn(column: string | null, context: Pick<PlanContext, 'fields'>): boolean {
  if (column === null) return false;
  const field = context.fields.get(column);
  return field !== undefined && field.entity == null;
}

/** 이동하는 동작(새 탭으로 열 수 있는 것) 중 첫 것: `open` → `search` 순(Ctrl/가운데 누르기). */
export function firstNavigation(plans: readonly PlannedAction[]): (PlannedAction & { readonly href: string }) | null {
  const found = [...plans.filter((plan) => plan.kind === 'open'), ...plans.filter((plan) => plan.kind === 'search')].find(
    (plan) => 'href' in plan && typeof plan.href === 'string',
  );
  return (found as (PlannedAction & { readonly href: string }) | undefined) ?? null;
}

/** 마우스를 올리면 보이는 아이콘(＋ − ⓘ): 그 칸에서 쓸 수 있는 거르기·빼기·옆 패널. */
export function hoverPlans(plans: readonly PlannedAction[]): { readonly filter?: PlannedAction; readonly exclude?: PlannedAction; readonly peek?: PlannedAction } {
  const pick = (kind: PlannedAction['kind']) => plans.find((plan) => plan.kind === kind);
  const filter = pick('filter');
  const exclude = pick('exclude');
  const peek = pick('peek');
  return { ...(filter === undefined ? {} : { filter }), ...(exclude === undefined ? {} : { exclude }), ...(peek === undefined ? {} : { peek }) };
}

/** 위젯이 새 누르기 모델을 쓰는가(server가 `interaction`을 준 경우). */
export function usesInteraction(widget: Pick<ContentWidget, 'interaction'>): boolean {
  return widget.interaction !== undefined;
}

/** 이 위젯에 쓸 수 있는 개체 종류 표. */
export function entityTable(entities: readonly ContentEntity[]): ReadonlyMap<string, ContentEntity> {
  return new Map(entities.map((entity) => [entity.kind, entity]));
}

export type { ContentBoard };
