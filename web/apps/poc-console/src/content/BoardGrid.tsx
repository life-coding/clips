/**
 * 화면 격자(J14 → J16): 배치의 자리마다 위젯 하나. 보안 화면(BoardScreen)과 옆 패널(EntityDrawer)이 함께 쓴다.
 *
 * 자리마다 조건을 완성한다(README §4.2): 화면 공통(장비·인자) + 7번 보기 유형(`global`이 아닌 자리) + 8번 이 자리에 붙는 켜진 알약.
 * 붙지 않는 알약은 카드 머리에 "‹라벨›로 거르지 않음"(§4.20). 보기 범위 칩: 유형 보기의 `global` 자리는 "전체", 공통 틀 위젯은 "‹유형›으로 거름"(§1.5).
 */
import { useCallback, useEffect, useState } from 'react';
import {
  getDictionary,
  listAllLogFields,
  listDictionaries,
  type ContentBoard,
  type ContentBoardView,
  type ContentFilterField,
  type ContentLayoutItem,
  type Dictionary,
} from '@web/api-client';
import { CrosshairProvider } from '@web/design-system';
import type { DrillAction } from './drilldown.ts';
import type { DynamicConditions, BoardUrlState, IrNode, ResultRow } from './model.ts';
import { slotPills, type ConstTable, type Pill } from './pills.ts';
import type { QueryQueue } from './queue.ts';
import { PLAIN_LABELER, makeLabeler, shortTitle, type Labeler } from './shape.ts';
import { loadDeviceNames } from './device-names.ts';
import { tabTypeCodes, tabTypeLabel, viewTypeCodes, viewTypeNode } from './views.ts';
import { WidgetView, type WidgetViewProps } from './WidgetView.tsx';

/** 코드값 사전 — 앱에서 한 번 읽어 나눠 쓴다(값 → 표시 이름). 실패하면 값 그대로 그린다(사전은 보조 정보다). */
let dictionaryCache: Promise<ReadonlyMap<string, Dictionary>> | null = null;
function loadDictionaries(): Promise<ReadonlyMap<string, Dictionary>> {
  dictionaryCache ??= listDictionaries()
    .then(async (list) => {
      const loaded = await Promise.all(list.dictionaries.map((summary) => getDictionary(summary.name).catch(() => null)));
      return new Map(loaded.filter((entry): entry is Dictionary => entry !== null).map((entry) => [entry.name, entry]));
    })
    .catch(() => {
      dictionaryCache = null;
      return new Map<string, Dictionary>();
    });
  return dictionaryCache;
}

/**
 * 필드 이름 → 짧은 사람 이름(필드 목록 `description`의 첫 마디, 예 `src_zone` → "출발지 Zone"). 행렬 축·표 머리·알약에 쓴다(J14-5).
 * 실패하면 필드 이름 그대로 그린다.
 */
let fieldTitleCache: Promise<ReadonlyMap<string, string>> | null = null;
function loadFieldTitles(): Promise<ReadonlyMap<string, string>> {
  fieldTitleCache ??= listAllLogFields()
    .then((response) => {
      const titles = new Map<string, string>();
      for (const field of response.fields) {
        const title = shortTitle(field.description);
        if (title !== null) titles.set(field.name, title);
      }
      return titles;
    })
    .catch(() => {
      fieldTitleCache = null;
      return new Map<string, string>();
    });
  return fieldTitleCache;
}

/** 값·필드 이름표(사전·필드 목록을 읽은 뒤 바뀐다). */
export function useLabeler(): Labeler {
  const [labeler, setLabeler] = useState(PLAIN_LABELER);
  useEffect(() => {
    let alive = true;
    void Promise.all([loadDictionaries(), loadFieldTitles(), loadDeviceNames()]).then(([dictionaries, titles, devices]) => {
      if (alive) setLabeler(makeLabeler(dictionaries, titles, devices));
    });
    return () => {
      alive = false;
    };
  }, []);
  return labeler;
}

/**
 * 화면의 "데이터 기준 시각"(§5: 카드마다 두지 않고 화면 위 한 곳, J14-3). 자리들이 받은 시각 가운데 **가장 오래된 것** —
 * 화면 전체가 적어도 그 시각까지의 데이터라는 뜻이다. 자리가 떠나면 빠진다.
 */
export function useAsOf(): { readonly oldest: number | null; readonly report: (slot: string, at: number | null) => void } {
  const [slots, setSlots] = useState<ReadonlyMap<string, number>>(new Map());
  const report = useCallback((slot: string, at: number | null) => {
    setSlots((current) => {
      if (at === null ? !current.has(slot) : current.get(slot) === at) return current;
      const next = new Map(current);
      if (at === null) next.delete(slot);
      else next.set(slot, at);
      return next;
    });
  }, []);
  const oldest = slots.size === 0 ? null : Math.min(...slots.values());
  return { oldest, report };
}

export interface BoardGridProps {
  readonly board: ContentBoard;
  readonly items: readonly ContentLayoutItem[];
  readonly view: ContentBoardView | null;
  readonly state: BoardUrlState;
  readonly conditions: DynamicConditions;
  readonly pills: readonly Pill[];
  readonly fields: ReadonlyMap<string, ContentFilterField>;
  readonly constants: ConstTable;
  readonly describeField: (field: string) => string;
  readonly blocked: boolean;
  readonly queue: QueryQueue;
  readonly labeler: Labeler;
  readonly boardTitles: ReadonlyMap<string, string>;
  readonly reloadToken: number;
  readonly onDrill: (action: DrillAction) => void;
  readonly onFetched: (slot: string, fetchedAt: number | null) => void;
  readonly makeInteractor?: WidgetViewProps['makeInteractor'];
  readonly expanded: { readonly slot: string; readonly row: ResultRow } | null;
  readonly onCollapse: () => void;
  /** 보고서(J24): 표를 "더 보기" 없이 모두 펼친다(인쇄에 상위 N 전부). */
  readonly expandTables?: boolean;
}

/** 자리 열쇠(같은 위젯이 두 자리에 있을 수 있다). */
export function slotKey(item: Pick<ContentLayoutItem, 'widget' | 'x' | 'y'>): string {
  return `${item.widget}@${item.x},${item.y}`;
}

export function BoardGrid(props: BoardGridProps) {
  const { board, items, view, conditions, pills, fields, constants, describeField, blocked } = props;
  // 장비 유형 보기 또는 장비 유형 탭 보드(J39): 공통 틀 위젯에 "‹유형›으로 거름"을 단다.
  const typeNames = view?.group === 'device_type' ? view.label : tabTypeLabel(board);
  const tabCodes = view === null ? tabTypeCodes(board) : null;
  // J23: 같은 격자의 시계열은 십자선을 맞춘다(한 그림에 올리면 다른 그림도 같은 시각에 옅은 선).
  return (
    <CrosshairProvider>
    <div className={blocked ? 'cb-grid cb-grid--blocked' : 'cb-grid'} aria-hidden={blocked ? true : undefined}>
      {items.map((item, at) => {
        const widget = board.widgets[item.widget];
        if (widget === undefined) return null;
        const typeNode = viewTypeNode(view, item);
        const { nodes, skipped } = slotPills(pills, item.filter_fields, fields, constants);
        const extra: IrNode[] = [...(typeNode === null ? [] : [typeNode]), ...nodes];
        // S11 보조 질의(§4.21): 질의마다 자기 알약 필드(input_fields[id]). 없으면(S11 전 server) 알약·인자를 붙이지 않는다.
        const inputPills: Record<string, readonly IrNode[]> = {};
        const inputParamFields: Record<string, Readonly<Record<string, readonly string[]>>> = {};
        for (const [id, fieldsOf] of Object.entries(item.input_fields ?? {})) {
          inputPills[id] = slotPills(pills, fieldsOf.filter_fields, fields, constants).nodes;
          inputParamFields[id] = fieldsOf.param_fields;
        }
        const notes: string[] = [];
        if (typeNames !== null && item.global === true) notes.push('전체');
        else if (typeNames !== null && widget.group === 'any') notes.push(`${typeNames}으로 거름`);
        for (const pill of skipped) {
          const label = pill.kind === 'field' ? describeField(pill.field) : (constants.get(pill.ref)?.title ?? pill.ref);
          const text = `${label}로 거르지 않음`;
          if (!notes.includes(text)) notes.push(text);
        }
        const slot = slotKey(item);
        return (
          <WidgetView
            key={`${item.widget}:${at}`}
            widget={widget}
            item={item}
            board={board}
            state={props.state}
            conditions={conditions}
            extra={extra}
            slot={{ typeNode, typeCodes: viewTypeCodes(view, item) ?? tabCodes, inputPills, inputParamFields }}
            {...(view?.group === 'device_type'
              ? { viewTypeCodes: view.device_types.map((type) => type.code) }
              : tabCodes !== null
                ? { viewTypeCodes: tabCodes }
                : {})}
            scopeNotes={notes}
            blocked={blocked}
            queue={props.queue}
            labeler={props.labeler}
            boardTitles={props.boardTitles}
            reloadToken={props.reloadToken}
            onDrill={props.onDrill}
            onFetched={props.onFetched}
            {...(props.makeInteractor === undefined ? {} : { makeInteractor: props.makeInteractor })}
            expandedRow={props.expanded?.slot === slot ? props.expanded.row : null}
            onCollapse={props.onCollapse}
            {...(props.expandTables === true ? { expandTables: true } : {})}
          />
        );
      })}
    </div>
    </CrosshairProvider>
  );
}
