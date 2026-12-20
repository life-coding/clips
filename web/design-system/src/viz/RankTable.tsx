/**
 * 순위 표·목록 부품(J14 `top_table`·`list`, 그리고 차트의 "표로 보기"). 행 하나가 드릴다운 단추다.
 *
 * - 칸 값은 부르는 쪽이 글자로 만들어 넘긴다. 로그에서 온 값은 `sanitizeCell`로 제어문자를 치운 글자로만 그린다(SC-N5,
 *   `dangerouslySetInnerHTML` 없음).
 * - `bar` 칸은 값 크기만큼 옅은 막대를 칸 바탕에 깐다(순위 표의 건수). 숫자 글자는 그대로 남는다.
 * - `highlight`: 새로 나타난 행(list `highlight_new`)은 왼쪽 막대 + "새" 표시로 알린다(색만이 아니다).
 * - 위험도 같은 순서형 칸은 부르는 쪽이 `tone`을 주면 점+라벨로 그린다.
 */
import type { ReactNode } from 'react';
import { sanitizeCell } from '../sanitize.ts';
import { onActivate, pickFromKey, pickHandlers, VizEmpty, type PickIntent } from './shared.tsx';
import { Sparkline } from './Sparkline.tsx';

export interface RankColumn {
  readonly key: string;
  readonly label: string;
  /** 오른쪽 맞춤 숫자 칸. */
  readonly numeric?: boolean;
  /** 칸 바탕에 값 크기 막대를 깐다. `numeric`이어야 뜻이 있다. */
  readonly bar?: boolean;
}

export type CellTone = 'neutral' | 'good' | 'warning' | 'serious' | 'critical';

export interface RankCell {
  /** 보일 글자. `null`이면 "–"(값 없음). */
  readonly text: string | null;
  /** 막대·정렬용 수. */
  readonly value?: number | null;
  readonly tone?: CellTone;
  /** J15: 글자 대신 칩(위험 점수 이유 "고위험 3 +30"). */
  readonly chips?: readonly string[];
  /** J19: 칩마다 색(행 꼬리표 `tone`). 글자가 뜻을 주고 색은 덧붙인다. 없으면 중립. */
  readonly chipTones?: readonly ('neutral' | 'info' | 'warning' | 'critical')[];
  /** J15: 행 추이 작은 선(96×20). 값이 없으면 빈 칸. */
  readonly spark?: readonly (number | null)[] | null;
}

export interface RankRow {
  readonly key: string;
  readonly cells: readonly RankCell[];
  /** 새로 나타난 행(목록 강조). */
  readonly fresh?: boolean;
}

export interface RankTableProps {
  readonly columns: readonly RankColumn[];
  readonly rows: readonly RankRow[];
  readonly label: string;
  /** `alert`: 경고 띠 모양(D12). 기본은 보통 표. */
  readonly tone?: 'neutral' | 'alert';
  readonly empty?: ReactNode;
  readonly onPick?: (rowKey: string) => void;
  /**
   * 칸 하나를 누름(J16 누르기 모델): 그냥·Ctrl·오른쪽 누르기, 행에 초점이 있을 때의 키(`Enter`·`Shift+F10`·`-`·`i`, 칸 = `null`).
   * 주면 `onPick` 대신 이것을 쓴다.
   */
  readonly onCellPick?: (rowKey: string, columnKey: string | null, pick: PickIntent) => void;
  /** 칸 안 끝에 붙일 것(마우스를 올리거나 초점이 오면 보이는 ＋ − ⓘ 아이콘). */
  readonly cellExtra?: (rowKey: string, columnKey: string) => ReactNode;
  /**
   * 행 초점에서 `↑` `↓`로 옆 행으로 옮겼다(J17, 짝 문서 §2.6 "표 행 사이 이동, 옆 패널이 열려 있으면 패널도 따라감").
   * 초점은 부품이 옮기고, 부르는 쪽은 그 행을 받는다.
   */
  readonly onRowStep?: (rowKey: string) => void;
}

export function RankTable({ columns, rows, label, tone = 'neutral', empty, onPick, onCellPick, cellExtra, onRowStep }: RankTableProps) {
  if (rows.length === 0) return <>{empty ?? <VizEmpty text="행이 없다" />}</>;
  const maxima = columns.map((column, at) =>
    column.bar === true ? Math.max(0, ...rows.map((row) => row.cells[at]?.value ?? 0)) : 0,
  );
  return (
    <div className={`ds-viz ds-viz--table${tone === 'alert' ? ' ds-viz--alert' : ''}`}>
      <table className="ds-viz__table" aria-label={label}>
        <thead>
          <tr>
            {columns.map((column) => (
              <th key={column.key} scope="col" className={column.numeric === true ? 'ds-viz__num' : undefined}>
                {column.label}
              </th>
            ))}
          </tr>
        </thead>
        <tbody>
          {rows.map((row) => (
            <tr
              key={row.key}
              className={[onPick === undefined && onCellPick === undefined ? '' : 'ds-viz__row--link', row.fresh === true ? 'ds-viz__row--fresh' : ''].join(' ').trim() || undefined}
              tabIndex={onPick === undefined && onCellPick === undefined ? undefined : 0}
              onClick={onPick === undefined || onCellPick !== undefined ? undefined : () => onPick(row.key)}
              onKeyDown={
                onCellPick !== undefined
                  ? (event) => {
                      if (event.target !== event.currentTarget) return;
                      if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
                        const sibling = (event.key === 'ArrowDown' ? event.currentTarget.nextElementSibling : event.currentTarget.previousElementSibling) as HTMLElement | null;
                        const at = rows.findIndex((candidate) => candidate.key === row.key) + (event.key === 'ArrowDown' ? 1 : -1);
                        const next = rows[at];
                        if (sibling === null || next === undefined) return;
                        event.preventDefault();
                        sibling.focus();
                        onRowStep?.(next.key);
                        return;
                      }
                      const pick = pickFromKey(event);
                      if (pick === null) return;
                      event.preventDefault();
                      onCellPick(row.key, null, pick);
                    }
                  : onActivate(onPick === undefined ? undefined : () => onPick(row.key))
              }
            >
              {columns.map((column, at) => {
                const cell = row.cells[at] ?? { text: null };
                const text = cell.text === null ? null : sanitizeCell(cell.text);
                const share = column.bar === true && (maxima[at] ?? 0) > 0 ? ((cell.value ?? 0) / (maxima[at] ?? 1)) * 100 : null;
                return (
                  <td
                    key={column.key}
                    className={column.numeric === true ? 'ds-viz__num' : undefined}
                    title={text ?? undefined}
                    {...(onCellPick === undefined ? {} : pickHandlers((pick) => onCellPick(row.key, column.key, pick), false))}
                  >
                    {share !== null && <span className="ds-viz__cellbar" style={{ width: `${share}%` }} aria-hidden="true" />}
                    {at === 0 && row.fresh === true && <span className="ds-viz__fresh">새</span>}
                    {cell.tone !== undefined && cell.tone !== 'neutral' && (
                      <span className={`ds-badge__dot ds-viz__dot ds-viz__dot--${cell.tone}`} aria-hidden="true" />
                    )}
                    {cell.chips !== undefined ? (
                      <span className="ds-viz__chips">
                        {cell.chips.map((chip, chipAt) => (
                          <span key={chip} className={`ds-viz__chip ds-viz__chip--${cell.chipTones?.[chipAt] ?? 'neutral'}`}>
                            {sanitizeCell(chip)}
                          </span>
                        ))}
                      </span>
                    ) : cell.spark !== undefined ? (
                      cell.spark === null ? null : <Sparkline values={cell.spark} label={`${column.label} 추이`} />
                    ) : (
                      <span className="ds-viz__celltext">{text ?? '–'}</span>
                    )}
                    {cellExtra?.(row.key, column.key)}
                  </td>
                );
              })}
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}
