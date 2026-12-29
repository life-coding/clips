/**
 * 열 머리의 `⋮` 메뉴: 그 열에 할 수 있는 일을 한 곳에 모은다(사용자 결정 2026-12-29 — 열 보이기·숨기기를 도구 줄의 톱니가 아니라
 * 열 안에 둔다. Kendo 그리드의 열 메뉴와 같은 자리다).
 *
 * 짧게 그린다(사용자 피드백 2026-12-29: 줄마다 한 가지씩 늘어놓으니 복잡해 보였다):
 * - **한 줄 도구**: 정렬 ▲▼ · 옮기기 ←→ · 왼쪽 고정 · 묶기를 아이콘 단추로 한 줄에. 켜진 것은 눌린 모양이고, 다시 누르면 풀린다.
 *   무엇을 눌러도 메뉴는 열린 채다 — 결과를 보면서 이어서 고친다.
 * - **거르기**: 값이 많아도 목록이 길어지지 않는다 — 많이 나온 값부터 몇 개만 보이고, 찾는 칸에 글자를 넣어 좁힌다.
 *   넣은 글자가 들어 있는 행 전부로 거를 수도 있다.
 * - **열 보이기**: 전체 열 목록. 지금 메뉴를 연 열은 색으로 표시한다 — "이 열 숨기기"를 따로 두지 않는다(같은 일이 두 군데 있었다).
 *
 * 표 상자는 넘치면 스크롤이라 그 안에 띄우면 잘린다. 화면 기준 자리(fixed)에 띄우고, 화면 밖으로 나가지 않게 자리를 당긴다.
 * 값(거르기 목록)은 적대적 입력에서 온 글자다 — React 글자 노드로만 그린다.
 */
import { useEffect, useLayoutEffect, useRef, useState } from 'react';
import type { ColumnFilter, TableColumn, TableControl, TableSort } from './DataTable.tsx';

/** 거르기 목록에 한 번에 보이는 값의 수. 더 많으면 찾는 칸으로 좁힌다. */
export const VALUE_LIST_SIZE = 6;

/** 빈 값(`null`·빈 글)을 거르기 목록에 적는 이름. */
export const EMPTY_VALUE_LABEL = '(빈 값)';

/** 열의 값 하나와 그 값인 행의 수(거르기 전 전체 행에서). 빈 값은 빈 글(`''`)이다. */
export interface ValueCount {
  readonly value: string;
  readonly count: number;
}

export interface ColumnMenuProps {
  readonly column: TableColumn;
  readonly control: TableControl;
  /** 이 열의 값 종류와 건수, 많이 나온 값부터. */
  readonly values: readonly ValueCount[];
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
  }, [anchor.left, anchor.top, place.left, place.top]);

  useEffect(() => {
    const onDown = (event: MouseEvent): void => {
      if (!(event.target instanceof Element) || panel.current?.contains(event.target) === true) return;
      // 머리의 ⋮는 스스로 여닫는다. 여기서 먼저 닫으면 그 누름이 다시 열어 버린다.
      if (event.target.closest('.ds-table__menubutton') !== null) return;
      onClose();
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
    panel.current?.querySelector<HTMLElement>('button:not(:disabled), input')?.focus();
  }, []);

  const key = column.key;
  const sortable = onSortChange !== undefined && column.unsortable !== true;
  const active = sort?.key === key ? sort.dir : null;
  const pinned = control.pinned.includes(key);
  const grouped = control.groupBy === key;
  const shownCount = control.all.filter((entry) => !control.hidden.has(entry.key)).length;
  const at = control.all.findIndex((entry) => entry.key === key);
  // 메뉴는 무엇을 눌러도 열린 채로 둔다(사용자 결정 2026-12-29: 어떤 것은 닫히고 어떤 것은 남아 헷갈렸다).
  // 닫는 길은 셋뿐이다: 바깥을 누른다, Esc, 머리의 ⋮를 다시 누른다.
  const setSort = (dir: 'asc' | 'desc'): void => {
    // 켜진 방향을 다시 누르면 정렬을 푼다.
    onSortChange?.(active === dir ? null : { key, dir });
  };

  return (
    <div className="ds-colmenu" ref={panel} role="dialog" aria-label={`${column.label} 열 메뉴`} style={{ left: place.left, top: place.top }}>
      <div className="ds-colmenu__tools" role="group" aria-label={`${column.label} 열 도구`}>
        {sortable && (
          <span className="ds-colmenu__seg" role="group" aria-label="정렬">
            <button type="button" className="ds-colmenu__tool" aria-label="오름차순 정렬" title={active === 'asc' ? '정렬 풀기' : '오름차순 정렬'} aria-pressed={active === 'asc'} onClick={() => setSort('asc')}>
              <span aria-hidden="true">▲</span>
            </button>
            <button type="button" className="ds-colmenu__tool" aria-label="내림차순 정렬" title={active === 'desc' ? '정렬 풀기' : '내림차순 정렬'} aria-pressed={active === 'desc'} onClick={() => setSort('desc')}>
              <span aria-hidden="true">▼</span>
            </button>
          </span>
        )}
        <span className="ds-colmenu__seg" role="group" aria-label="옮기기">
          <button type="button" className="ds-colmenu__tool" aria-label="앞으로 옮기기" title="앞으로 옮기기" disabled={at <= 0} onClick={() => control.move(key, -1)}>
            <span aria-hidden="true">←</span>
          </button>
          <button type="button" className="ds-colmenu__tool" aria-label="뒤로 옮기기" title="뒤로 옮기기" disabled={at < 0 || at >= control.all.length - 1} onClick={() => control.move(key, 1)}>
            <span aria-hidden="true">→</span>
          </button>
        </span>
        <button
          type="button"
          className="ds-colmenu__tool ds-colmenu__tool--text"
          aria-label="왼쪽에 고정"
          title={pinned ? '고정 풀기' : '왼쪽에 고정 — 가로로 스크롤해도 남는다'}
          aria-pressed={pinned}
          onClick={() => control.togglePinned(key)}
        >
          고정
        </button>
        {control.groupable && (
          <button
            type="button"
            className="ds-colmenu__tool ds-colmenu__tool--text"
            aria-label="이 열로 묶기"
            title={grouped ? '묶기 풀기' : '이 열의 값으로 행을 묶는다'}
            aria-pressed={grouped}
            onClick={() => control.setGroupBy(grouped ? null : key)}
          >
            묶기
          </button>
        )}
      </div>

      {control.filterable && <FilterSection column={column} values={values} filter={control.filters[key]} onChange={(next) => control.setFilter(key, next)} />}

      <div className="ds-colmenu__group">
        <span className="ds-colmenu__title">
          열 보이기
          <button
            type="button"
            className="ds-colmenu__link"
            title="순서·숨김·너비·고정·묶기·거르기·정렬을 처음으로"
            onClick={control.reset}
          >
            기본값
          </button>
        </span>
        <ul className="ds-colmenu__list">
          {control.all.map((entry) => {
            const shown = !control.hidden.has(entry.key);
            const current = entry.key === key;
            return (
              <li key={entry.key}>
                {/* 지금 메뉴를 연 열은 색과 굵기로 표시한다. 끄면 이 열이 숨는다. 마지막 한 열까지 끄면 표가 빈다 — 하나는 남긴다. */}
                <label className={current ? 'ds-colmenu__check ds-colmenu__check--current' : 'ds-colmenu__check'} aria-current={current ? 'true' : undefined}>
                  <input type="checkbox" checked={shown} disabled={shown && shownCount <= 1} onChange={() => control.toggleHidden(entry.key)} />
                  {entry.label}
                </label>
              </li>
            );
          })}
        </ul>
        {control.columnsNote !== undefined && <span className="ds-colmenu__note">{control.columnsNote}</span>}
      </div>
    </div>
  );
}

/**
 * 이 열로 거르기. 값이 몇 개든 목록은 `VALUE_LIST_SIZE`줄을 넘지 않는다:
 * - 값이 적으면 전부 보인다(찾는 칸 없음).
 * - 많으면 많이 나온 값부터 보이고, 찾는 칸에 글자를 넣어 좁힌다. 고른 값은 좁힌 결과와 상관없이 맨 위에 남는다.
 * - 글자를 넣었으면 "그 글자가 들어 있는 행 전부"로 거를 수도 있다(값을 하나하나 고르지 않아도 된다).
 */
function FilterSection({
  column,
  values,
  filter,
  onChange,
}: {
  readonly column: TableColumn;
  readonly values: readonly ValueCount[];
  readonly filter: ColumnFilter | undefined;
  readonly onChange: (next: ColumnFilter | null) => void;
}) {
  const [query, setQuery] = useState(filter?.kind === 'text' ? filter.text : '');
  const picked = new Set(filter?.kind === 'values' ? filter.values : []);
  const many = values.length > VALUE_LIST_SIZE;
  const needle = query.trim().toLowerCase();
  const matching = needle === '' ? values : values.filter((entry) => (entry.value === '' ? EMPTY_VALUE_LABEL : entry.value).toLowerCase().includes(needle));
  // 고른 값을 먼저, 그다음 많이 나온 값. 목록 길이는 고정이다.
  const ordered = [...matching.filter((entry) => picked.has(entry.value)), ...matching.filter((entry) => !picked.has(entry.value))];
  const listed = ordered.slice(0, VALUE_LIST_SIZE);
  const rest = ordered.length - listed.length;
  const toggle = (value: string): void => {
    const next = new Set(picked);
    if (next.has(value)) next.delete(value);
    else next.add(value);
    onChange(next.size === 0 ? null : { kind: 'values', values: [...next] });
  };

  return (
    <div className="ds-colmenu__group">
      <span className="ds-colmenu__title">
        거르기
        {filter !== undefined && (
          <button
            type="button"
            className="ds-colmenu__link"
            onClick={() => {
              setQuery('');
              onChange(null);
            }}
          >
            풀기
          </button>
        )}
      </span>
      {many && (
        <input
          type="search"
          className="ds-colmenu__input"
          aria-label={`${column.label} 값 찾기`}
          placeholder={`값 찾기 (${values.length.toLocaleString('ko-KR')}가지)`}
          value={query}
          onChange={(event) => setQuery(event.target.value)}
          onKeyDown={(event) => {
            // Enter: 넣은 글자가 들어 있는 행 전부로 거른다.
            if (event.key === 'Enter' && query.trim() !== '') onChange({ kind: 'text', text: query.trim() });
          }}
        />
      )}
      <ul className="ds-colmenu__list">
        {listed.map((entry) => (
          <li key={entry.value}>
            <label className="ds-colmenu__check">
              <input type="checkbox" checked={picked.has(entry.value)} aria-label={entry.value === '' ? EMPTY_VALUE_LABEL : entry.value} onChange={() => toggle(entry.value)} />
              <span className="ds-colmenu__value">{entry.value === '' ? EMPTY_VALUE_LABEL : entry.value}</span>
              <span className="ds-colmenu__count" aria-label={`${entry.count.toLocaleString('ko-KR')}행`}>
                {entry.count.toLocaleString('ko-KR')}
              </span>
            </label>
          </li>
        ))}
      </ul>
      {many && matching.length === 0 && <span className="ds-colmenu__note">맞는 값이 없다</span>}
      {rest > 0 && <span className="ds-colmenu__note">외 {rest.toLocaleString('ko-KR')}가지 — 글자를 넣어 좁힌다</span>}
      {many && query.trim() !== '' && (
        <button type="button" className="ds-colmenu__item" aria-pressed={filter?.kind === 'text' && filter.text === query.trim()} onClick={() => onChange({ kind: 'text', text: query.trim() })}>
          “{query.trim()}”가 들어 있는 행 모두
        </button>
      )}
    </div>
  );
}
