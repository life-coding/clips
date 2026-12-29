/**
 * 값 표. 로그 행과 집계 결과가 모두 이것을 쓴다.
 *
 * **셀 값은 적대적 입력이다** (docs/coding-rules.md §3.2). 그래서:
 * - React의 기본 이스케이프만 쓴다. `dangerouslySetInnerHTML`은 쓰지 않는다.
 * - 제어문자·ANSI 이스케이프는 `sanitizeCell`이 눈에 보이는 기호로 바꾼다.
 * - 값으로 링크를 만들지 않는다. URL처럼 보여도 글자로만 보여준다.
 *   (허용 스킴 검사가 필요하면 `safeHttpUrl`을 쓴다.) 드릴다운 링크(`rowLink`)는 화면이 검증된 상태로
 *   만든 **같은 앱 안의 해시**만 받는다 — `#`으로 시작하지 않으면 그리지 않는다.
 */
import { useEffect, useRef, useState, type KeyboardEvent, type MouseEvent, type ReactNode } from 'react';
import { Flyout, Tabs } from './Flyout.tsx';
import { Icon } from './icons.tsx';
import { sanitizeCell } from './sanitize.ts';

/** 정렬 상태. `key`는 열 열쇠, `dir`은 오름/내림이다. */
export interface TableSort {
  readonly key: string;
  readonly dir: 'asc' | 'desc';
}

export interface TableColumn {
  /** 데이터의 키. 로그 행은 필드 이름, 집계 결과는 컬럼 이름이다. */
  readonly key: string;
  readonly label: string;
  /** 숫자 컬럼은 오른쪽 정렬하고 자릿수를 맞춘다. */
  readonly numeric?: boolean;
  /** 정렬할 수 없는 열(동작 칸 등). 기본은 정렬할 수 있다. */
  readonly unsortable?: boolean;
  /**
   * 처음에는 숨겨 두는 열(`useTableColumns`). 표는 가로 스크롤 없이 한눈에 보이는 열만 기본으로 두고,
   * 나머지는 행을 눌러 여는 옆 패널이나 ⚙ 열 설정에서 본다. 사람이 열 설정을 바꾼 뒤에는 그 선택을 따른다.
   */
  readonly defaultHidden?: boolean;
  /** 머리 칸 툴팁(열 뜻 한 줄). */
  readonly title?: string;
  /**
   * 칸을 직접 그린다(상태 배지 등). **정렬은 `values[key]`의 값으로** 한다 —
   * 그려진 모양이 아니라 값으로 정렬해야 결과가 예측된다.
   */
  readonly render?: (value: unknown, row: TableRow) => ReactNode;
}

export interface TableRow {
  readonly key: string;
  readonly values: Readonly<Record<string, unknown>>;
  /** 행을 펼쳤을 때 보여줄 전체 필드. 없으면 펼치기 버튼이 나오지 않는다. */
  readonly detail?: Readonly<Record<string, unknown>>;
}

/** 행에서 내려갈 곳(P2 드릴다운). */
export interface RowLink {
  /** 같은 앱 안의 해시(`#/search?...`). 다른 값은 무시한다. */
  readonly href: string;
  /** 링크 글자. 스크린 리더가 읽으므로 무엇으로 가는지 적는다. */
  readonly label: string;
}

export interface DataTableProps {
  readonly columns: readonly TableColumn[];
  readonly rows: readonly TableRow[];
  /** 행마다 드릴다운 링크를 끝 칸에 둔다. `null`을 돌려준 행은 링크가 없다. */
  readonly rowLink?: (row: TableRow) => RowLink | null;
  /** 행이 없을 때 보여줄 내용. */
  readonly empty: ReactNode;
  /** 행 끝의 동작(중지·무시 등). 버튼 이름에 대상을 적는다(같은 이름의 버튼이 행마다 있다). */
  /**
   * 행 동작 칸. `state.batchActive`가 참이면 **흐리게 만들고 못 누르게 한다** — 지금 누른 것이
   * 이 행인지 고른 것 전체인지 모호해지기 때문이다(Carbon data table 지침: 일괄 모드일 때
   * 행의 단일 동작과 오버플로 메뉴를 비활성화한다).
   */
  readonly rowActions?: (row: TableRow, state: { readonly batchActive: boolean }) => ReactNode;
  /**
   * 고르기(체크박스 열 + 머리 전체 고르기). **설정 목록에만 준다** — 여러 행에 같은 일을
   * 되풀이할 수 있는 목록이다(docs/ui/list-screen.md). 읽기만 하는 관측 목록·검색 결과에는 주지 않는다.
   *
   * 고른 키는 **지금 페이지가 아니라 거른 뒤 전체**를 기준으로 한다 — 페이지를 넘겨도 선택이 남는다.
   */
  readonly selection?: {
    readonly selected: ReadonlySet<string>;
    readonly onChange: (next: ReadonlySet<string>) => void;
  };
  /**
   * 한 쪽에 보일 행 수. 넘으면 아래에 쪽 넘김이 생긴다. 0이면 전부 한 쪽에 그린다.
   * 무한 스크롤은 쓰지 않는다(사용자 결정 2026-12-17) — 어디까지 봤는지 잃고, 일괄 고르기의
   * "전체"가 모호해지며, 주소로 그 자리를 공유할 수 없다.
   */
  readonly pageSize?: number;
  /** 정렬 상태와 바꾸개. `useTableColumns`가 준다. 없으면 정렬하지 않는다. */
  readonly sort?: TableSort | null;
  readonly onSortChange?: (next: TableSort | null) => void;
  /** 열을 `before` 앞으로 옮긴다(머리 끌어 옮기기). `useTableColumns`가 준다. */
  readonly onReorder?: (key: string, before: string | null) => void;
  /** 행을 **두 번 누르면** 부른다. 설정 목록에서 수정 창을 여는 길이다(2026-12-17). */
  readonly onRowActivate?: (row: TableRow) => void;
  /** 상세 플라이아웃 제목. 없으면 행 key. */
  readonly detailTitle?: (row: TableRow) => string;
  /**
   * 행 고르기(J38): 행을 **한 번 누르면**(또는 포커스한 행에서 Enter·Space) 부른다. 옆 패널에 상세를 여는 길이다.
   * 주면 행이 포커스를 받고 ↑↓로 옮겨 다닌다. 고른 행이 있을 때(`selectedKey`가 `null`이 아님) ↑↓는 고르기도 따라 옮긴다 —
   * 패널을 연 채로 다음 행을 본다(알람 설계 §2.4 이전·다음).
   * 행 안의 단추·링크·체크박스·입력을 누른 것은 고르기가 아니다.
   */
  readonly onRowSelect?: (row: TableRow) => void;
  /** 옆 패널에 열린 행. 그 행에 띠와 바탕을 그리고 `aria-current`를 단다(색만으로 알리지 않는다). */
  readonly selectedKey?: string | null;
  /** 행에 더할 클래스(화면별 상태 — 처리 끝남·새로 들어옴 등). */
  readonly rowClassName?: (row: TableRow) => string | undefined;
  /** 표의 이름(보조 기술). */
  readonly label?: string;
}

/** 행 안에서 누르면 행 고르기가 아닌 것(체크박스·`⋯`·링크·정렬 단추·메뉴). */
const INTERACTIVE = 'button, a, input, select, textarea, label, summary, [role="menu"], [role="menuitem"], [role="dialog"]';

/** 누른 곳이 행 안의 상호작용 요소인가. 행(`tr`) 자신은 아니다. */
function insideControl(target: EventTarget, row: Element): boolean {
  if (!(target instanceof Element)) return false;
  const hit = target.closest(INTERACTIVE);
  return hit !== null && hit !== row && row.contains(hit);
}

function Cell({ value, numeric }: { readonly value: unknown; readonly numeric?: boolean }) {
  const text = sanitizeCell(value);
  if (text === null) {
    // 명세에서 `null`은 "값이 없다"다. 빈 칸으로 두면 0과 섞인다.
    return (
      <td className={numeric === true ? 'td--numeric' : undefined}>
        <span className="ds-nodata">—</span>
      </td>
    );
  }
  return (
    <td className={numeric === true ? 'td--numeric' : undefined} title={text}>
      {text}
    </td>
  );
}

function LinkCell({ link }: { readonly link: RowLink | null }) {
  if (link === null || !link.href.startsWith('#')) return <td />;
  return (
    <td className="ds-table__linkcell">
      <a className="ds-table__link" href={link.href}>
        {link.label}
      </a>
    </td>
  );
}

export function DataTable({ columns, rows, empty, rowLink, rowActions, detailTitle, selection, pageSize = 0, sort = null, onSortChange, onReorder, onRowActivate, onRowSelect, selectedKey = null, rowClassName, label }: DataTableProps) {
  const [opened, setOpened] = useState<string | null>(null);
  const [page, setPage] = useState(0);
  const body = useRef<HTMLTableSectionElement | null>(null);

  const sorted = sortRows(rows, sort);
  const pages = pageSize > 0 ? Math.max(1, Math.ceil(sorted.length / pageSize)) : 1;
  // 거르기로 행이 줄면 보던 쪽이 사라질 수 있다. 그때는 마지막 쪽으로 당긴다.
  const current = Math.min(page, pages - 1);
  useEffect(() => {
    if (page !== current) setPage(current);
  }, [page, current]);
  const shown = pageSize > 0 ? sorted.slice(current * pageSize, current * pageSize + pageSize) : sorted;

  if (rows.length === 0) return <>{empty}</>;

  const expandable = rows.some((row) => row.detail !== undefined);
  const openRow = opened === null ? undefined : rows.find((row) => row.key === opened);
  const batchActive = selection !== undefined && selection.selected.size > 0;
  // 머리 체크박스는 **거른 뒤 전체**를 켜고 끈다(지금 쪽만이 아니다). 분모를 일괄 동작 바가 적는다.
  const allKeys = rows.map((row) => row.key);
  const allSelected = selection !== undefined && allKeys.length > 0 && allKeys.every((key) => selection.selected.has(key));
  const someSelected = selection !== undefined && !allSelected && allKeys.some((key) => selection.selected.has(key));
  // 탭 한 번으로 표에 들어온다(행마다 탭 자리를 두면 목록이 길 때 빠져나가기 어렵다). 고른 행이 이 쪽에 있으면 그 행, 없으면 첫 행.
  const tabKey = shown.some((row) => row.key === selectedKey) ? selectedKey : (shown[0]?.key ?? null);

  const onRowKey = (event: KeyboardEvent<HTMLTableRowElement>, index: number, row: TableRow): void => {
    if (onRowSelect === undefined || event.target !== event.currentTarget) return;
    if (event.key === 'Enter' || event.key === ' ') {
      event.preventDefault();
      onRowSelect(row);
    } else if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
      event.preventDefault();
      const nextIndex = Math.max(0, Math.min(shown.length - 1, index + (event.key === 'ArrowDown' ? 1 : -1)));
      const next = shown[nextIndex];
      body.current?.querySelectorAll<HTMLTableRowElement>(':scope > tr')[nextIndex]?.focus();
      if (next !== undefined && next !== row && selectedKey !== null) onRowSelect(next);
    }
  };
  const onRowClick = (event: MouseEvent<HTMLTableRowElement>, row: TableRow): void => {
    if (onRowSelect === undefined || insideControl(event.target, event.currentTarget)) return;
    onRowSelect(row);
  };

  return (
    <div className="ds-table-wrap">
      <table className="ds-table" aria-label={label}>
        <thead>
          <tr>
            {selection !== undefined && (
              <th scope="col" className="ds-table__control">
                <input
                  type="checkbox"
                  aria-label={allSelected ? '모두 고르기 해제' : '모두 고르기'}
                  checked={allSelected}
                  ref={(node) => {
                    if (node !== null) node.indeterminate = someSelected;
                  }}
                  onChange={() => selection.onChange(allSelected ? new Set() : new Set(allKeys))}
                />
              </th>
            )}
            {expandable && <th scope="col" className="ds-table__control" aria-label="상세" />}
            {columns.map((column) => {
              const sortable = onSortChange !== undefined && column.unsortable !== true;
              const active = sort?.key === column.key ? sort.dir : null;
              const classes = ['ds-table__th'];
              if (column.numeric === true) classes.push('th--numeric');
              if (onReorder !== undefined) classes.push('ds-table__th--movable');
              return (
                <th
                  key={column.key}
                  scope="col"
                  className={classes.join(' ')}
                  title={column.title}
                  aria-sort={active === null ? undefined : active === 'asc' ? 'ascending' : 'descending'}
                  draggable={onReorder !== undefined}
                  onDragStart={(event) => event.dataTransfer.setData('text/plain', column.key)}
                  onDragOver={(event) => {
                    if (onReorder !== undefined) event.preventDefault();
                  }}
                  onDrop={(event) => {
                    event.preventDefault();
                    const moved = event.dataTransfer.getData('text/plain');
                    if (moved !== '' && moved !== column.key) onReorder?.(moved, column.key);
                  }}
                >
                  {sortable ? (
                    <button
                      type="button"
                      className="ds-table__sort"
                      // 누를 때마다 오름 → 내림 → 없음으로 돈다. "없음"이 있어야 원래 차례로 돌아올 수 있다.
                      onClick={() => onSortChange(active === 'asc' ? { key: column.key, dir: 'desc' } : active === 'desc' ? null : { key: column.key, dir: 'asc' })}
                      title={active === 'asc' ? '내림차순으로' : active === 'desc' ? '정렬 풀기' : '오름차순으로'}
                    >
                      {column.label}
                      <span aria-hidden="true" className="ds-table__sortmark">
                        {active === 'desc' ? '▼' : '▲'}
                      </span>
                    </button>
                  ) : (
                    column.label
                  )}
                </th>
              );
            })}
            {rowActions !== undefined && <th scope="col" className="ds-table__actionshead" aria-label="동작" />}
            {rowLink !== undefined && <th scope="col" aria-label="이동" />}
          </tr>
        </thead>
        <tbody ref={body}>
          {shown.map((row, index) => (
            <tr
              key={row.key}
              className={
                [
                  row.key === opened ? 'ds-table__row--open' : '',
                  selection?.selected.has(row.key) === true ? 'ds-table__row--picked' : '',
                  onRowActivate !== undefined ? 'ds-table__row--activatable' : '',
                  onRowSelect !== undefined ? 'ds-table__row--selectable' : '',
                  row.key === selectedKey ? 'ds-table__row--selected' : '',
                  rowClassName?.(row) ?? '',
                ]
                  .filter((name) => name !== '')
                  .join(' ') || undefined
              }
              data-row-key={row.key}
              aria-current={row.key === selectedKey ? 'true' : undefined}
              tabIndex={onRowSelect === undefined ? undefined : row.key === tabKey ? 0 : -1}
              onClick={onRowSelect === undefined ? undefined : (event) => onRowClick(event, row)}
              onKeyDown={onRowSelect === undefined ? undefined : (event) => onRowKey(event, index, row)}
              onDoubleClick={onRowActivate === undefined ? undefined : () => onRowActivate(row)}
            >
              {selection !== undefined && (
                <td className="ds-table__control">
                  <input
                    type="checkbox"
                    aria-label={`${detailTitle?.(row) ?? row.key} 고르기`}
                    checked={selection.selected.has(row.key)}
                    onChange={() => {
                      const next = new Set(selection.selected);
                      if (next.has(row.key)) next.delete(row.key);
                      else next.add(row.key);
                      selection.onChange(next);
                    }}
                  />
                </td>
              )}
              {expandable && (
                <td className="ds-table__control">
                  {row.detail !== undefined && (
                    // Discover의 문서 펼치기처럼 상세는 오른쪽 플라이아웃으로 연다. 표 폭이 바뀌지 않는다.
                    <button
                      type="button"
                      className="ds-iconbutton ds-iconbutton--sm"
                      aria-label={`${detailTitle?.(row) ?? row.key} 상세 보기`}
                      aria-expanded={row.key === opened}
                      onClick={() => setOpened(row.key === opened ? null : row.key)}
                    >
                      <Icon name="maximize-2" size="sm" />
                    </button>
                  )}
                </td>
              )}
              {columns.map((column) =>
                column.render === undefined ? (
                  <Cell key={column.key} value={row.values[column.key]} numeric={column.numeric} />
                ) : (
                  <td key={column.key} className={column.numeric === true ? 'td--numeric' : undefined}>
                    {column.render(row.values[column.key], row)}
                  </td>
                ),
              )}
              {rowActions !== undefined && (
                <td className={batchActive ? 'ds-table__actions ds-table__actions--off' : 'ds-table__actions'} aria-disabled={batchActive}>
                  {rowActions(row, { batchActive })}
                </td>
              )}
              {rowLink !== undefined && <LinkCell link={rowLink(row)} />}
            </tr>
          ))}
        </tbody>
      </table>
      {pageSize > 0 && pages > 1 && (
        <nav className="ds-pager" aria-label="쪽 넘김">
          <span className="ds-pager__range">
            {(current * pageSize + 1).toLocaleString('ko-KR')}–{Math.min((current + 1) * pageSize, sorted.length).toLocaleString('ko-KR')} / {sorted.length.toLocaleString('ko-KR')}
          </span>
          <button type="button" className="ds-button ds-button--empty" disabled={current === 0} onClick={() => setPage(current - 1)}>
            이전
          </button>
          <span className="ds-pager__page">
            {current + 1} / {pages}
          </span>
          <button type="button" className="ds-button ds-button--empty" disabled={current >= pages - 1} onClick={() => setPage(current + 1)}>
            다음
          </button>
        </nav>
      )}
      {openRow?.detail !== undefined && (
        <RecordFlyout
          title={detailTitle?.(openRow) ?? openRow.key}
          record={openRow.detail}
          onClose={() => setOpened(null)}
        />
      )}
    </div>
  );
}

export interface RecordFlyoutProps {
  readonly title: string;
  readonly record: Readonly<Record<string, unknown>>;
  readonly onClose: () => void;
}

/**
 * 키·값 한 건을 표와 JSON 두 탭으로 보이는 플라이아웃. 값은 적대적 입력이라 다듬은 글자로만 그린다
 * (JSON 탭도 React 글자 노드다. 해석하지 않는다).
 */
export function RecordFlyout({ title, record, onClose }: RecordFlyoutProps) {
  const [tab, setTab] = useState<'table' | 'json'>('table');
  return (
    <Flyout
      title={sanitizeCell(title) ?? title}
      label={`${sanitizeCell(title) ?? title} 상세`}
      onClose={onClose}
      size="s"
      tabs={
        <Tabs
          label="상세 보기 방식"
          selected={tab}
          onSelect={setTab}
          tabs={[
            { id: 'table', label: '표', icon: 'table' },
            { id: 'json', label: 'JSON', icon: 'braces' },
          ]}
        />
      }
    >
      {tab === 'table' ? (
        <table className="ds-kvtable">
          <tbody>
            {Object.entries(record).map(([field, value]) => (
              <tr key={field}>
                <th scope="row">{sanitizeCell(field)}</th>
                <td>{sanitizeCell(value) ?? <span className="ds-nodata">—</span>}</td>
              </tr>
            ))}
          </tbody>
        </table>
      ) : (
        <pre className="ds-json">{JSON.stringify(record, null, 2)}</pre>
      )}
    </Flyout>
  );
}

/** 값 하나를 정렬용으로 바꾼다. 숫자는 숫자로, 나머지는 글로 본다. 빈 값은 늘 뒤로 보낸다. */
function sortKeyOf(value: unknown): { readonly empty: boolean; readonly num: number | null; readonly text: string } {
  if (value === null || value === undefined || value === '') return { empty: true, num: null, text: '' };
  if (typeof value === 'number') return { empty: false, num: value, text: String(value) };
  const text = String(value);
  const num = Number(text);
  return { empty: false, num: text.trim() !== '' && Number.isFinite(num) ? num : null, text };
}

/** 정렬. `sort`가 없으면 받은 차례 그대로다(원래 차례로 돌아올 수 있어야 한다). */
function sortRows(rows: readonly TableRow[], sort: TableSort | null): readonly TableRow[] {
  if (sort === null) return rows;
  const sign = sort.dir === 'asc' ? 1 : -1;
  return [...rows].sort((a, b) => {
    const left = sortKeyOf(a.values[sort.key]);
    const right = sortKeyOf(b.values[sort.key]);
    // 빈 값은 오름·내림과 무관하게 뒤로. "비어 있음"은 크기가 아니다.
    if (left.empty !== right.empty) return left.empty ? 1 : -1;
    if (left.empty) return 0;
    if (left.num !== null && right.num !== null) return (left.num - right.num) * sign;
    return left.text.localeCompare(right.text, 'ko') * sign;
  });
}
