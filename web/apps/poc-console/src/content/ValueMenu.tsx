/**
 * 값 메뉴(J16, docs/ui/security-boards-design.md §2.3·§2.6) — 오른쪽 누르기·`⋯`·`Shift+F10`·메뉴 키로 여는 전체 메뉴.
 *
 * - `role="menu"`, 열리면 첫 항목에 초점, `↑` `↓` `Home` `End`로 옮기고 `Enter`로 고르고 `Esc`로 닫는다. 닫히면 연 자리로 초점이 돌아간다.
 * - 누른 곳(마우스 좌표) 또는 초점 요소 아래에 붙는다(`position: fixed`, 화면 밖으로 나가지 않게 당긴다).
 * - 바깥을 누르거나 스크롤하면 닫는다(메뉴가 가리키던 값이 자리를 옮겼을 수 있다).
 */
import { useEffect, useLayoutEffect, useRef, useState } from 'react';

export interface ValueMenuItem {
  readonly key: string;
  readonly label: string;
  /** 오른쪽 작은 글씨(단축키 안내). */
  readonly hint?: string;
  readonly disabled?: boolean;
  readonly onSelect: () => void;
}

export interface ValueMenuProps {
  /** 메뉴 이름(화면 낭독기). 예 "출발지 203.0.113.45 동작". */
  readonly label: string;
  readonly x: number;
  readonly y: number;
  readonly items: readonly ValueMenuItem[];
  readonly onClose: () => void;
  /** 닫을 때 초점을 돌려줄 요소. */
  readonly returnFocus: HTMLElement | null;
}

const EDGE = 8;

export function ValueMenu({ label, x, y, items, onClose, returnFocus }: ValueMenuProps) {
  const panel = useRef<HTMLDivElement | null>(null);
  const [place, setPlace] = useState<{ left: number; top: number } | null>(null);

  useLayoutEffect(() => {
    const box = panel.current?.getBoundingClientRect();
    const width = box?.width ?? 220;
    const height = box?.height ?? 200;
    setPlace({
      left: Math.max(EDGE, Math.min(x, globalThis.innerWidth - width - EDGE)),
      top: Math.max(EDGE, Math.min(y, globalThis.innerHeight - height - EDGE)),
    });
  }, [x, y]);

  useEffect(() => {
    panel.current?.querySelector<HTMLButtonElement>('[role="menuitem"]:not([disabled])')?.focus();
    const close = (): void => {
      onClose();
      returnFocus?.focus();
    };
    const onDown = (event: MouseEvent): void => {
      if (event.target instanceof Node && panel.current?.contains(event.target) === true) return;
      onClose();
    };
    const onScroll = (event: Event): void => {
      if (event.target instanceof Node && panel.current?.contains(event.target) === true) return;
      onClose();
    };
    const onKey = (event: KeyboardEvent): void => {
      if (event.key !== 'Escape') return;
      // 메뉴 → 옆 패널 → 알약 순으로 닫는다(§2.6). 메뉴에서 멈춰 뒤의 처리기가 같은 Esc를 받지 않게.
      event.preventDefault();
      event.stopImmediatePropagation();
      close();
    };
    document.addEventListener('mousedown', onDown);
    document.addEventListener('keydown', onKey, true);
    globalThis.addEventListener('scroll', onScroll, true);
    return () => {
      document.removeEventListener('mousedown', onDown);
      document.removeEventListener('keydown', onKey, true);
      globalThis.removeEventListener('scroll', onScroll, true);
    };
  }, [onClose, returnFocus]);

  const move = (delta: number | 'home' | 'end'): void => {
    const buttons = [...(panel.current?.querySelectorAll<HTMLButtonElement>('[role="menuitem"]:not([disabled])') ?? [])];
    if (buttons.length === 0) return;
    const at = buttons.indexOf(document.activeElement as HTMLButtonElement);
    const next = delta === 'home' ? 0 : delta === 'end' ? buttons.length - 1 : (at + delta + buttons.length) % buttons.length;
    buttons[next]?.focus();
  };

  return (
    <div
      ref={panel}
      className="cb-menu"
      role="menu"
      aria-label={label}
      style={{ left: place?.left ?? x, top: place?.top ?? y, visibility: place === null ? 'hidden' : 'visible' }}
      onKeyDown={(event) => {
        if (event.key === 'ArrowDown') move(1);
        else if (event.key === 'ArrowUp') move(-1);
        else if (event.key === 'Home') move('home');
        else if (event.key === 'End') move('end');
        else if (event.key === 'Tab') onClose();
        else return;
        if (event.key !== 'Tab') event.preventDefault();
      }}
    >
      {items.map((item) => (
        <button
          key={item.key}
          type="button"
          role="menuitem"
          className="cb-menu__item"
          disabled={item.disabled}
          onClick={() => {
            onClose();
            // 초점을 먼저 돌려 둔다 — 동작이 옆 패널을 열면 패널이 초점을 가져가고, 닫으면 이 자리로 돌아온다.
            if (returnFocus?.isConnected === true) returnFocus.focus();
            item.onSelect();
          }}
        >
          <span>{item.label}</span>
          {item.hint !== undefined && <kbd className="cb-menu__hint">{item.hint}</kbd>}
        </button>
      ))}
    </div>
  );
}
