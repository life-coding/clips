/**
 * 값 표. 로그 행과 집계 결과가 모두 이것을 쓴다.
 *
 * **셀 값은 적대적 입력이다** (docs/coding-rules.md §3.2). 그래서:
 * - React의 기본 이스케이프만 쓴다. `dangerouslySetInnerHTML`은 쓰지 않는다.
 * - 제어문자·ANSI 이스케이프는 `sanitizeCell`이 눈에 보이는 기호로 바꾼다.
 * - 값으로 링크를 만들지 않는다. URL처럼 보여도 글자로만 보여준다.
 *   (허용 스킴 검사가 필요하면 `safeHttpUrl`을 쓴다 — 지금 화면에는 링크가 없다.)
 */
import { Fragment, useState, type ReactNode } from 'react';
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

export interface DataTableProps {
  readonly columns: readonly TableColumn[];
  readonly rows: readonly TableRow[];
  /** 행이 없을 때 보여줄 내용. */
  readonly empty: ReactNode;
}

function Cell({ value, numeric }: { readonly value: unknown; readonly numeric?: boolean }) {
  const text = sanitizeCell(value);
  if (text === null) {
    // 명세에서 `null`은 "값이 없다"다. 빈 칸으로 두면 0과 섞인다.
    return (
      <td className={numeric === true ? 'ds-table td--numeric' : undefined}>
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

export function DataTable({ columns, rows, empty }: DataTableProps) {
  const [expanded, setExpanded] = useState<ReadonlySet<string>>(() => new Set());

  if (rows.length === 0) return <>{empty}</>;

  const toggle = (key: string): void => {
    setExpanded((current) => {
      const next = new Set(current);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return next;
    });
  };

  const expandable = rows.some((row) => row.detail !== undefined);

  return (
    <div className="ds-table-wrap">
      <table className="ds-table">
        <thead>
          <tr>
            {expandable && <th scope="col" aria-label="펼치기" />}
            {columns.map((column) => (
              <th key={column.key} scope="col">
                {column.label}
              </th>
            ))}
          </tr>
        </thead>
        <tbody>
          {rows.map((row) => {
            const open = expanded.has(row.key);
            return (
              <Fragment key={row.key}>
                <tr>
                  {expandable && (
                    <td>
                      {row.detail !== undefined && (
                        <button
                          type="button"
                          className="ds-table__expand"
                          aria-expanded={open}
                          onClick={() => toggle(row.key)}
                        >
                          {open ? '접기' : '펼치기'}
                        </button>
                      )}
                    </td>
                  )}
                  {columns.map((column) => (
                    <Cell
                      key={column.key}
                      value={row.values[column.key]}
                      numeric={column.numeric}
                    />
                  ))}
                </tr>
                {open && row.detail !== undefined && (
                  <tr className="ds-table__detail">
                    <td colSpan={columns.length + (expandable ? 1 : 0)}>
                      <dl>
                        {Object.entries(row.detail).map(([field, value]) => (
                          <div key={field} style={{ display: 'contents' }}>
                            <dt>{sanitizeCell(field)}</dt>
                            <dd>{sanitizeCell(value) ?? '—'}</dd>
                          </div>
                        ))}
                      </dl>
                    </td>
                  </tr>
                )}
              </Fragment>
            );
          })}
        </tbody>
      </table>
    </div>
  );
}
