/**
 * 표의 **열 상태**(순서 · 보임/숨김 · 정렬 · 너비 · 고정 · 묶기 · 거르기)를 들고, 표(`DataTable`)에 줄 `control`을 돌려준다.
 *
 * **모든 표가 이것을 쓴다**(사용자 결정 2026-12-17: "모든 Grid 테이블은 컬럼 이동·소트·표시/숨김이 기본").
 * 화면마다 따로 만들면 같은 기능이 화면마다 다르게 동작한다.
 *
 * 2026-12-29(사용자 결정): 열 보이기·숨기기는 도구 줄의 톱니가 아니라 **열 머리의 `⋮` 메뉴**에 둔다. 같은 메뉴에 정렬 · 이 열로 거르기 ·
 * 왼쪽에 고정 · 이 열로 묶기 · 옮기기가 있다(`ColumnMenu`). 그래서 `settings`는 이제 아무것도 그리지 않는다(`null`) —
 * 화면이 도구 줄에 두던 자리를 한 번에 비우려고 값만 남겼다.
 *
 * 순서·숨김·정렬·너비·고정·묶기는 `localStorage`에 화면별 열쇠로 남긴다 — 사람마다 보고 싶은 열이 다르고, 매번 다시 고르게 하면 안 된다.
 * **거르기는 남기지 않는다** — 다시 열었을 때 행이 조용히 빠져 있으면 "없다"고 오해한다.
 * (단계 2에서 사용자 설정이 생기면 거기로 옮긴다. `SS-Q5`와 같은 자리다.)
 */
import { useCallback, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import type { ColumnFilter, TableColumn, TableControl, TableSort } from './DataTable.tsx';

interface Stored {
  readonly order?: readonly string[];
  readonly hidden?: readonly string[];
  readonly sort?: TableSort | null;
  readonly widths?: Readonly<Record<string, number>>;
  readonly pinned?: readonly string[];
  readonly groupBy?: string | null;
}

/** 화면이 표마다 정하는 것. */
export interface TableColumnsOptions {
  /** "이 열로 묶기"를 열 메뉴에 둔다. 묶어 볼 뜻이 있는 목록에만 켠다(기본 끔). */
  readonly groupable?: boolean;
  /** 열 거르기를 끈다. 서버가 쪽을 나눠 주는 표는 받은 쪽만 걸러 틀린 결과를 보이므로 끈다(기본 켬). */
  readonly filterable?: boolean;
}

/**
 * 정한 순서에 지금 열을 맞춘다: 없어진 열은 빼고, 새로 생긴 열은 뒤에 붙인다. 통계 결과처럼 질의마다 열이 바뀌는 표가 있다 —
 * 처음 본 열만 들고 있으면 새 열이 보이지 않는다.
 */
function reconcile(order: readonly string[], keys: readonly string[]): readonly string[] {
  const kept = order.filter((key) => keys.includes(key));
  return kept.length === order.length && kept.length === keys.length ? order : [...kept, ...keys.filter((key) => !kept.includes(key))];
}

function read(key: string): Stored {
  try {
    const raw = window.localStorage.getItem(`clips.table.${key}`);
    return raw === null ? {} : (JSON.parse(raw) as Stored);
  } catch {
    // 저장값이 깨졌어도 화면은 떠야 한다. 기본값으로 간다.
    return {};
  }
}

export interface TableColumnsResult {
  /** 보이는 열만, 정한 순서로. `DataTable`의 `columns`에 그대로 준다. */
  readonly columns: readonly TableColumn[];
  readonly sort: TableSort | null;
  readonly onSortChange: (next: TableSort | null) => void;
  /** 열을 `before` 열 **앞**으로 옮긴다. `before`가 `null`이면 맨 뒤로. */
  readonly onReorder: (key: string, before: string | null) => void;
  /** 예전의 `⚙ 열 설정` 단추 자리. 이제 열 머리 메뉴가 그 일을 하므로 늘 `null`이다. */
  readonly settings: ReactNode;
  /** 표에 줄 열 상태와 바꾸개. `DataTable`의 `control`에 그대로 준다. */
  readonly control: TableControl;
}

export function useTableColumns(storageKey: string, all: readonly TableColumn[], options: TableColumnsOptions = {}): TableColumnsResult {
  const saved = useRef<Stored | null>(null);
  saved.current ??= read(storageKey);

  // 새 판에서 열이 늘면 저장값에 없다 — 뒤에 붙인다(사라지지 않게).
  const [storedOrder, setOrder] = useState<readonly string[]>(() => reconcile(saved.current?.order ?? [], all.map((column) => column.key)));
  const allKeys = useMemo(() => all.map((column) => column.key), [all]);
  const order = useMemo(() => reconcile(storedOrder, allKeys), [storedOrder, allKeys]);
  const keysRef = useRef(allKeys);
  keysRef.current = allKeys;
  // 저장값이 없으면(처음 보는 표) 열이 정한 기본 숨김을 따른다. 사람이 한 번이라도 바꿨으면 그 선택이 이긴다.
  const [hidden, setHidden] = useState<ReadonlySet<string>>(
    () => new Set(saved.current?.hidden ?? all.filter((column) => column.defaultHidden === true).map((column) => column.key)),
  );
  const [sort, setSort] = useState<TableSort | null>(saved.current?.sort ?? null);
  // 저장값은 사람이 고칠 수 있는 바깥 입력이다. 모르는 열·이상한 값은 버린다.
  const known = (key: string): boolean => all.some((column) => column.key === key);
  const [widths, setWidths] = useState<Readonly<Record<string, number>>>(() => {
    const kept: Record<string, number> = {};
    for (const [key, width] of Object.entries(saved.current?.widths ?? {})) {
      if (known(key) && typeof width === 'number' && Number.isFinite(width) && width >= 40 && width <= 2000) kept[key] = width;
    }
    return kept;
  });
  const [pinned, setPinned] = useState<readonly string[]>(() => (Array.isArray(saved.current?.pinned) ? saved.current.pinned.filter((key) => typeof key === 'string' && known(key)) : []));
  const [groupBy, setGroupBy] = useState<string | null>(() => {
    const stored = saved.current?.groupBy;
    return options.groupable === true && typeof stored === 'string' && known(stored) ? stored : null;
  });
  const [filters, setFilters] = useState<Readonly<Record<string, ColumnFilter>>>({});

  useEffect(() => {
    try {
      window.localStorage.setItem(`clips.table.${storageKey}`, JSON.stringify({ order, hidden: [...hidden], sort, widths, pinned, groupBy }));
    } catch {
      // 사생활 모드 등으로 저장이 막혀도 화면은 그대로 돈다.
    }
  }, [storageKey, order, hidden, sort, widths, pinned, groupBy]);

  const byKey = useMemo(() => new Map(all.map((column) => [column.key, column])), [all]);
  const columns = useMemo(
    () => order.map((key) => byKey.get(key)).filter((column): column is TableColumn => column !== undefined && !hidden.has(column.key)),
    [order, byKey, hidden],
  );

  const onReorder = useCallback((key: string, before: string | null) => {
    setOrder((stored) => {
      const current = reconcile(stored, keysRef.current);
      const rest = current.filter((entry) => entry !== key);
      const at = before === null ? rest.length : rest.indexOf(before);
      if (at < 0) return current;
      return [...rest.slice(0, at), key, ...rest.slice(at)];
    });
  }, []);

  const move = useCallback((key: string, delta: -1 | 1) => {
    setOrder((stored) => {
      const current = reconcile(stored, keysRef.current);
      const at = current.indexOf(key);
      const to = at + delta;
      if (at < 0 || to < 0 || to >= current.length) return current;
      const next = [...current];
      next[at] = current[to] as string;
      next[to] = key;
      return next;
    });
  }, []);

  const without = <T,>(record: Readonly<Record<string, T>>, key: string): Readonly<Record<string, T>> => {
    if (!(key in record)) return record;
    const { [key]: _dropped, ...rest } = record;
    return rest;
  };
  const defaults = useMemo(() => new Set(all.filter((column) => column.defaultHidden === true).map((column) => column.key)), [all]);
  const control: TableControl = {
    all: order.map((key) => byKey.get(key)).filter((column): column is TableColumn => column !== undefined),
    hidden,
    toggleHidden: (key) => {
      const hiding = !hidden.has(key);
      setHidden((current) => {
        const next = new Set(current);
        if (next.has(key)) next.delete(key);
        else next.add(key);
        return next;
      });
      // 숨긴 열이 보이지 않는 채로 행을 거르거나 묶고 있으면 왜 행이 빠졌는지 알 수 없다. 숨길 때 함께 푼다.
      if (hiding) {
        setFilters((current) => without(current, key));
        setGroupBy((current) => (current === key ? null : current));
        setPinned((current) => current.filter((entry) => entry !== key));
      }
    },
    move,
    widths,
    setWidth: (key, width) => setWidths((current) => (width === null ? without(current, key) : { ...current, [key]: width })),
    pinned,
    togglePinned: (key) => setPinned((current) => (current.includes(key) ? current.filter((entry) => entry !== key) : [...current, key])),
    filters,
    setFilter: (key, filter) => setFilters((current) => (filter === null ? without(current, key) : { ...current, [key]: filter })),
    clearFilters: () => setFilters({}),
    groupBy,
    setGroupBy,
    groupable: options.groupable === true,
    filterable: options.filterable !== false,
    reset: () => {
      setOrder(all.map((column) => column.key));
      setHidden(new Set(defaults));
      setWidths({});
      setPinned([]);
      setGroupBy(null);
      setFilters({});
      setSort(null);
    },
  };

  return { columns, sort, onSortChange: setSort, onReorder, settings: null, control };
}
