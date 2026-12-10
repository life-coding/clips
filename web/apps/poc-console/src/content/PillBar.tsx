/**
 * 필터 알약 줄(J16, docs/ui/security-boards-design.md §2.5, README §4.20). 알약이 있을 때만 보인다.
 *
 * - 알약 `필드 라벨 = 값`(빼기는 `≠`, 줄무늬 테두리), 값이 여럿이면 "CN 또는 RU". 📌 = 모든 보기에 고정, 끈 알약은 흐리게 + 취소선.
 * - 알약을 누르면 작은 메뉴: 반전 · 잠시 끄기/켜기 · 📌 모든 보기에 고정(보기 있는 화면만) · 지우기.
 * - 오른쪽: 되돌리기 ↶(`Ctrl+Z`), 모두 지우기(고정 알약은 남김).
 * - 키보드(`f`로 이 줄에 초점): `←` `→` 알약 사이, `Delete` 지우기, `Space` 끄기/켜기. 줄은 `role="toolbar"`라 초점은 알약 하나에만(로빙 tabindex).
 */
import { forwardRef, useImperativeHandle, useRef, useState } from 'react';
import { MenuList, Popover } from '@web/design-system';
import type { Pill } from './pills.ts';

export interface PillText {
  /** 필드·상수의 사람 이름. */
  readonly field: string;
  /** 값 이름들(사전 라벨). 상수 알약은 빈 배열. */
  readonly values: readonly string[];
}

export interface PillBarProps {
  readonly pills: readonly Pill[];
  readonly describe: (pill: Pill) => PillText;
  /** 보기 있는 화면(📌 고정이 뜻이 있다). */
  readonly pinnable: boolean;
  readonly canUndo: boolean;
  readonly onInvert: (index: number) => void;
  readonly onToggle: (index: number, flag: 'pinned' | 'disabled') => void;
  readonly onRemove: (index: number) => void;
  readonly onClear: () => void;
  readonly onUndo: () => void;
}

export interface PillBarHandle {
  /** `f` 키: 첫 알약(또는 되돌리기)에 초점. */
  readonly focus: () => void;
}

/** 알약 한 줄 글자(화면 낭독기·제목). */
export function pillSentence(pill: Pill, text: PillText): string {
  if (pill.kind === 'const') return `${pill.negate ? '제외: ' : ''}${text.field}`;
  return `${text.field} ${pill.op === 'eq' ? '=' : '≠'} ${text.values.join(' 또는 ')}`;
}

export const PillBar = forwardRef<PillBarHandle, PillBarProps>(function PillBar(props, ref) {
  const { pills, describe, pinnable, canUndo, onInvert, onToggle, onRemove, onClear, onUndo } = props;
  const [active, setActive] = useState(0);
  const [menuAt, setMenuAt] = useState<number | null>(null);
  const holder = useRef<HTMLDivElement | null>(null);
  const anchor = useRef<HTMLButtonElement | null>(null);

  const focusPill = (index: number): void => {
    const buttons = holder.current?.querySelectorAll<HTMLButtonElement>('.cb-pillchip');
    const target = buttons?.[Math.max(0, Math.min(index, (buttons?.length ?? 1) - 1))];
    target?.focus();
  };
  useImperativeHandle(ref, () => ({
    focus: () => {
      if (pills.length === 0) holder.current?.querySelector<HTMLButtonElement>('button')?.focus();
      else focusPill(Math.min(active, pills.length - 1));
    },
  }));

  if (pills.length === 0 && !canUndo) return null;
  const current = Math.min(active, Math.max(0, pills.length - 1));

  return (
    <div className="cb-pillbar" ref={holder}>
      <span className="cb-pillbar__title">필터</span>
      <div className="cb-pillbar__pills" role="toolbar" aria-label="화면 필터 알약">
        {pills.map((pill, index) => {
          const text = describe(pill);
          const sentence = pillSentence(pill, text);
          const negative = pill.kind === 'field' ? pill.op === 'ne' : pill.negate;
          return (
            <button
              key={`${pill.kind}:${pill.kind === 'field' ? `${pill.field}:${pill.op}` : pill.ref}`}
              ref={menuAt === index ? anchor : undefined}
              type="button"
              className={['cb-pillchip', negative ? 'cb-pillchip--not' : '', pill.disabled ? 'cb-pillchip--off' : '', pill.pinned ? 'cb-pillchip--pinned' : '']
                .filter((name) => name.length > 0)
                .join(' ')}
              tabIndex={index === current ? 0 : -1}
              aria-haspopup="dialog"
              aria-expanded={menuAt === index}
              aria-label={`${sentence}${pill.pinned ? ', 모든 보기에 고정' : ''}${pill.disabled ? ', 꺼짐' : ''}. 누르면 알약 메뉴`}
              title={sentence}
              onFocus={() => setActive(index)}
              onClick={(event) => {
                anchor.current = event.currentTarget;
                setMenuAt(menuAt === index ? null : index);
              }}
              onKeyDown={(event) => {
                if (event.key === 'ArrowRight' || event.key === 'ArrowLeft') {
                  event.preventDefault();
                  const next = (index + (event.key === 'ArrowRight' ? 1 : -1) + pills.length) % pills.length;
                  setActive(next);
                  focusPill(next);
                } else if (event.key === 'Delete' || event.key === 'Backspace') {
                  event.preventDefault();
                  onRemove(index);
                  setActive(Math.max(0, index - 1));
                  requestAnimationFrame(() => focusPill(Math.max(0, index - 1)));
                } else if (event.key === ' ') {
                  event.preventDefault();
                  onToggle(index, 'disabled');
                }
              }}
            >
              {pill.pinned && <span aria-hidden="true">📌 </span>}
              {pill.kind === 'const' ? (
                <>
                  {negative && <span className="cb-pillchip__op">≠ </span>}
                  <span className="cb-pillchip__field">{text.field}</span>
                </>
              ) : (
                <>
                  <span className="cb-pillchip__field">{text.field}</span>
                  <span className="cb-pillchip__op"> {negative ? '≠' : '='} </span>
                  <span className="cb-pillchip__value">{text.values.join(' 또는 ')}</span>
                </>
              )}
              <span
                className="cb-pillchip__x"
                aria-hidden="true"
                onClick={(event) => {
                  event.stopPropagation();
                  onRemove(index);
                }}
              >
                ✕
              </span>
            </button>
          );
        })}
      </div>
      <span className="cb-pillbar__tools">
        <button type="button" className="cb-linkbutton" disabled={!canUndo} onClick={onUndo} title="마지막 필터·기간 바꾸기를 되돌린다 (Ctrl+Z)">
          ↶ 되돌리기
        </button>
        {pills.some((pill) => !pill.pinned) && (
          <button type="button" className="cb-linkbutton" onClick={onClear} title="고정(📌)하지 않은 알약을 모두 지운다">
            모두 지우기
          </button>
        )}
      </span>
      {menuAt !== null && pills[menuAt] !== undefined && (
        <Popover open onClose={() => setMenuAt(null)} anchor={anchor} label="알약 메뉴">
          <MenuList
            items={[
              { key: 'invert', label: '반전 (= ↔ ≠)', onSelect: () => (onInvert(menuAt), setMenuAt(null)) },
              {
                key: 'toggle',
                label: pills[menuAt]?.disabled === true ? '다시 켜기' : '잠시 끄기',
                onSelect: () => (onToggle(menuAt, 'disabled'), setMenuAt(null)),
              },
              ...(pinnable
                ? [
                    {
                      key: 'pin',
                      label: pills[menuAt]?.pinned === true ? '📌 고정 풀기(지금 보기에만)' : '📌 모든 보기에 고정',
                      onSelect: () => (onToggle(menuAt, 'pinned'), setMenuAt(null)),
                    },
                  ]
                : []),
              { key: 'remove', label: '지우기', danger: true, onSelect: () => (onRemove(menuAt), setMenuAt(null)) },
            ]}
          />
        </Popover>
      )}
    </div>
  );
});
