/**
 * 카드 머리의 `⋯` 메뉴(docs/ui/security-boards-design.md §5: "표로 보기"는 늘 보이는 단추가 아니라 이 안으로, J14-4).
 *
 * 단추를 누르면 아래에 항목 목록이 열린다. Esc·바깥 누르기·항목 고르기로 닫힌다. 열리면 첫 항목에 포커스, 닫히면 단추로 돌아온다.
 */
import { useEffect, useId, useRef, useState } from 'react';

export interface CardMenuItem {
  readonly key: string;
  readonly label: string;
  readonly onSelect: () => void;
}

export interface CardMenuProps {
  /** 단추의 접근성 이름(예 "상위 공격 메뉴"). */
  readonly label: string;
  readonly items: readonly CardMenuItem[];
}

export function CardMenu({ label, items }: CardMenuProps) {
  const [open, setOpen] = useState(false);
  const id = useId();
  const holder = useRef<HTMLSpanElement | null>(null);
  const button = useRef<HTMLButtonElement | null>(null);

  useEffect(() => {
    if (!open) return undefined;
    holder.current?.querySelector<HTMLButtonElement>('[role="menuitem"]')?.focus();
    const onDown = (event: MouseEvent): void => {
      if (event.target instanceof Node && holder.current?.contains(event.target) !== true) setOpen(false);
    };
    const onKey = (event: KeyboardEvent): void => {
      if (event.key === 'Escape') {
        setOpen(false);
        button.current?.focus();
      }
    };
    document.addEventListener('mousedown', onDown);
    document.addEventListener('keydown', onKey);
    // 열려 있는 동안만 듣는다.
    return () => {
      document.removeEventListener('mousedown', onDown);
      document.removeEventListener('keydown', onKey);
    };
  }, [open]);

  if (items.length === 0) return null;
  return (
    <span className="ds-cardmenu" ref={holder}>
      <button
        ref={button}
        type="button"
        className="ds-cardmenu__button"
        aria-label={label}
        aria-haspopup="menu"
        aria-expanded={open}
        aria-controls={id}
        onClick={() => setOpen((current) => !current)}
      >
        ⋯
      </button>
      {open && (
        <span className="ds-cardmenu__list" role="menu" id={id}>
          {items.map((item) => (
            <button
              key={item.key}
              type="button"
              role="menuitem"
              className="ds-cardmenu__item"
              onClick={() => {
                setOpen(false);
                button.current?.focus();
                item.onSelect();
              }}
            >
              {item.label}
            </button>
          ))}
        </span>
      )}
    </span>
  );
}
