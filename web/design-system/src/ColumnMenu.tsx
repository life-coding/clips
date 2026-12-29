/**
 * 열 머리의 `⋮` 메뉴: 그 열에 할 수 있는 일을 한 곳에 모은다(사용자 결정 2026-12-29 — 열 보이기·숨기기를 도구 줄의 톱니가 아니라
 * 열 안에 둔다. Kendo 그리드의 열 메뉴와 같은 자리다).
 *
 * 들어 있는 것: 정렬 · 이 열로 거르기 · 왼쪽에 고정 · 이 열로 묶기(표가 허락할 때) · 앞뒤로 옮기기 · 숨기기 · 열 보이기(전체 열 목록) · 기본값으로.
 *
 * 표 상자는 넘치면 스크롤이라 그 안에 띄우면 잘린다. 화면 기준 자리(fixed)에 띄우고, 화면 밖으로 나가지 않게 자리를 당긴다.
 * 값(거르기 목록)은 적대적 입력에서 온 글자다 — React 글자 노드로만 그린다.
 */
import { useEffect, useLayoutEffect, useRef, useState } from 'react';
import type { ColumnFilter, TableColumn, TableControl, TableSort } from './DataTable.tsx';

/** 값 종류가 이보다 적으면 값을 골라 거르고(체크박스), 많으면 글자로 거른다. */
export const VALUE_FILTER_MAX = 12;

/** 빈 값(`null`·빈 글)을 거르기 목록에 적는 이름. */
export const EMPTY_VALUE_LABEL = '(빈 값)';

export interface ColumnMenuProps {
  readonly column: TableColumn;
  readonly control: TableControl;
  /** 이 열의 값 종류(거르기 전 전체 행에서). 빈 값은 빈 글(`''`)이다. */
  readonly values: readonly string[];
  readonly sort: TableSort | null;
  readonly onSortChange?: (next: TableSort | null) => void;
  /** 메뉴를 띄울 자리(머리 단추의 화면 좌표). */
  readonly anchor: { readonly left: number; readonly top: number };
  readonly onClose: () => void;
}

export function ColumnMenu({ column, control, values, sort, onSortChange, anchor, onClose }: ColumnMenuProps) {
  const panel = useRef<HTMLDivElement | null>(null);
  const [place, setPlace] = useState(anchor);

  // 화면 오른쪽·아래로 넘치면 안으로 당긴다.
  useLayoutEffect(() => {
    const box = panel.current?.getBoundingClientRect();
    if (box === undefined) return;
    const left = Math.max(8, Math.min(anchor.left, globalThis.innerWidth - box.width - 8));
    const top = Math.max(8, Math.min(anchor.top, globalThis.innerHeight - box.height - 8));
    if (left !== place.left || top !== place.top) setPlace({ left, top });
  }, [anchor, place.left, place.top]);

  useEffect(() => {
    const onDown = (event: MouseEvent): void => {
      if (event.target instanceof Node && panel.current?.contains(event.target) !== true) onClose();
    };
    const onKey = (event: KeyboardEvent): void => {
      if (event.key !== 'Escape') return;
      event.preventDefault();
      onClose();
    };
    document.addEventListener('mousedown', onDown);
    document.addEventListener('keydown', onKey);
    return () => {
      document.removeEventListener('mousedown', onDown);
      document.removeEventListener('keydown', onKey);
    };
  }, [onClose]);

  // 열자마자 메뉴 안으로 포커스를 옮긴다(키보드로 연 사람이 이어서 쓴다).
  useEffect(() => {
    panel.current?.querySelector<HTMLElement>('button, input')?.focus();
  }, []);

  const key = column.key;
  const sortable = onSortChange !== undefined && column.unsortable !== true;
  const active = sort?.key === key ? sort.dir : null;
  const pinned = control.pinned.includes(key);
  const grouped = control.groupBy === key;
  const filter = control.filters[key];
  const shownCount = control.all.filter((entry) => !control.hidden.has(entry.key)).length;
  const at = control.all.findIndex((entry) => entry.key === key);
  const act = (run: () => void) => (): void => {
    run();
    onClose();
  };

  return (
    <div className="ds-colmenu" ref={panel} role="dialog" aria-label={`${column.label} 열 메뉴`} style={{ left: place.left, top: place.top }}>
      {sortable && (
        <div className="ds-colmenu__group">
          <button type="button" className="ds-colmenu__item" aria-pressed={active === 'asc'} onClick={act(() => onSortChange({ key, dir: 'asc' }))}>
            <span aria-hidden="true">▲</span> 오름차순 정렬
          </button>
          <button type="button" className="ds-colmenu__item" aria-pressed={active === 'desc'} onClick={act(() => onSortChange({ key, dir: 'desc' }))}>
            <span aria-hidden="true">▼</span> 내림차순 정렬
          </button>
          {active !== null && (
            <button type="button" className="ds-colmenu__item" onClick={act(() => onSortChange(null))}>
              정렬 풀기
            </button>
          )}
        </div>
      )}

      {control.filterable && (
        <div className="ds-colmenu__group">
          <span className="ds-colmenu__title">
            이 열로 거르기
            {filter !== undefined && (
              <button type="button" className="ds-colmenu__link" onClick={() => control.setFilter(key, null)}>
                풀기
              </button>
            )}
          </span>
          {values.length <= VALUE_FILTER_MAX ? (
            <ValueFilter values={values} filter={filter} onChange={(next) => control.setFilter(key, next)} />
          ) : (
            <input
              type="search"
              className="ds-colmenu__input"
              aria-label={`${column.label}에 들어 있는 글자`}
              placeholder="들어 있는 글자"
              value={filter?.kind === 'text' ? filter.text : ''}
              onChange={(event) => control.setFilter(key, event.target.value === '' ? null : { kind: 'text', text: event.target.value })}
            />
          )}
        </div>
      )}

      <div className="ds-colmenu__group">
        <button type="button" className="ds-colmenu__item" onClick={act(() => control.togglePinned(key))}>
          {pinned ? '고정 풀기' : '왼쪽에 고정'}
        </button>
        {control.groupable && (
          <button type="button" className="ds-colmenu__item" onClick={act(() => control.setGroupBy(grouped ? null : key))}>
            {grouped ? '묶기 풀기' : '이 열로 묶기'}
          </button>
        )}
        <button type="button" className="ds-colmenu__item" disabled={at <= 0} onClick={() => control.move(key, -1)}>
          앞으로 옮기기
        </button>
        <button type="button" className="ds-colmenu__item" disabled={at < 0 || at >= control.all.length - 1} onClick={() => control.move(key, 1)}>
          뒤로 옮기기
        </button>
        {/* 마지막 한 열까지 숨기면 표가 빈다. 하나는 남긴다. */}
        <button type="button" className="ds-colmenu__item" disabled={shownCount <= 1} onClick={act(() => control.toggleHidden(key))}>
          이 열 숨기기
        </button>
      </div>

      <div className="ds-colmenu__group">
        <span className="ds-colmenu__title">열 보이기</span>
        <ul className="ds-colmenu__list">
          {control.all.map((entry) => {
            const shown = !control.hidden.has(entry.key);
            return (
              <li key={entry.key}>
                <label className="ds-colmenu__check">
                  <input type="checkbox" checked={shown} disabled={shown && shownCount <= 1} onChange={() => control.toggleHidden(entry.key)} />
                  {entry.label}
                </label>
              </li>
            );
          })}
        </ul>
        <button type="button" className="ds-colmenu__item" onClick={act(control.reset)}>
          기본값으로 되돌리기
        </button>
      </div>
    </div>
  );
}

/** 값을 골라 거르기: 고른 값만 남긴다. 하나도 고르지 않았으면 거르지 않는다(전부 보인다). */
function ValueFilter({
  values,
  filter,
  onChange,
}: {
  readonly values: readonly string[];
  readonly filter: ColumnFilter | undefined;
  readonly onChange: (next: ColumnFilter | null) => void;
}) {
  const picked = new Set(filter?.kind === 'values' ? filter.values : []);
  return (
    <ul className="ds-colmenu__list">
      {values.map((value) => (
        <li key={value}>
          <label className="ds-colmenu__check">
            <input
              type="checkbox"
              checked={picked.has(value)}
              onChange={() => {
                const next = new Set(picked);
                if (next.has(value)) next.delete(value);
                else next.add(value);
                onChange(next.size === 0 ? null : { kind: 'values', values: [...next] });
              }}
            />
            {value === '' ? EMPTY_VALUE_LABEL : value}
          </label>
        </li>
      ))}
    </ul>
  );
}
