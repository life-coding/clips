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
import { useState, type ReactNode } from 'react';
import { Flyout, Tabs } from './Flyout.tsx';
import { Icon } from './icons.tsx';
import { sanitizeCell } from './sanitize.ts';

export interface TableColumn {
  /** 데이터의 키. 로그 행은 필드 이름, 집계 결과는 컬럼 이름이다. */
  readonly key: string;
  readonly label: string;
  /** 숫자 컬럼은 오른쪽 정렬하고 자릿수를 맞춘다. */
  readonly numeric?: boolean;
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
  readonly rowActions?: (row: TableRow) => ReactNode;
  /** 상세 플라이아웃 제목. 없으면 행 key. */
  readonly detailTitle?: (row: TableRow) => string;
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

export function DataTable({ columns, rows, empty, rowLink, rowActions, detailTitle }: DataTableProps) {
  const [opened, setOpened] = useState<string | null>(null);

  if (rows.length === 0) return <>{empty}</>;

  const expandable = rows.some((row) => row.detail !== undefined);
  const openRow = opened === null ? undefined : rows.find((row) => row.key === opened);

  return (
    <div className="ds-table-wrap">
      <table className="ds-table">
        <thead>
          <tr>
            {expandable && <th scope="col" className="ds-table__control" aria-label="상세" />}
            {columns.map((column) => (
              <th key={column.key} scope="col" className={column.numeric === true ? 'th--numeric' : undefined}>
                {column.label}
              </th>
            ))}
            {rowActions !== undefined && <th scope="col" className="ds-table__actionshead" aria-label="동작" />}
            {rowLink !== undefined && <th scope="col" aria-label="이동" />}
          </tr>
        </thead>
        <tbody>
          {rows.map((row) => (
            <tr key={row.key} className={row.key === opened ? 'ds-table__row--open' : undefined}>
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
              {columns.map((column) => (
                <Cell key={column.key} value={row.values[column.key]} numeric={column.numeric} />
              ))}
              {rowActions !== undefined && <td className="ds-table__actions">{rowActions(row)}</td>}
              {rowLink !== undefined && <LinkCell link={rowLink(row)} />}
            </tr>
          ))}
        </tbody>
      </table>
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
