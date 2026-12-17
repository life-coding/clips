/**
 * 목록 표의 행 동작 칸. **모든 목록 화면이 같은 자리에 같은 순서로** 둔다(사용자 결정 2026-12-16).
 *
 * ```
 *  … 데이터 칸들 …  │  [상태 배지]   [주 동작]   [⋯]
 *                     ^고정 폭        ^0~1개      ^나머지 전부
 * ```
 *
 * | 자리 | 무엇 | 규칙 |
 * |---|---|---|
 * | 1 | **상태 배지** | 누를 수 없다. 동작이 아니라 **읽는 값**이다. 늘 같은 자리라 눈이 훑을 때 세로로 줄이 맞는다 |
 * | 2 | **주 동작** | 그 화면에서 **가장 잦은 것 하나만**. 없으면 비운다 |
 * | 3 | **`⋯` 더보기** | 나머지 전부(수정·중지·삭제 …). 위험한 것은 맨 아래, 빨간 글자 |
 *
 * 왜 이렇게 묶나: 행마다 단추를 네댓 개 늘어놓으면 세 가지가 깨진다 —
 * ① 데이터 칸이 왼쪽으로 밀린다 ② 눈이 행마다 단추를 다시 읽어야 한다
 * ③ 화면마다 단추 수가 달라 같은 동작이 다른 자리에 온다.
 * `⋯`는 보안 화면이 이미 쓰는 방식이다(docs/ui/security-boards-design.md §2.3 전체 메뉴).
 *
 * 선택 체크박스와 목록 위 툴바(여러 행을 골라 한꺼번에)는 **일괄 작업이 있는 화면만** 둔다.
 * 리스너처럼 행이 몇 개뿐이고(상한 32) 동작이 행마다 다른 목록은 두 단계(고르기 → 누르기)가 더 느리다.
 */
import { useEffect, useId, useRef, useState, type ReactNode } from 'react';

export interface RowMenuItem {
  readonly key: string;
  readonly label: string;
  /** 되돌리기 어려운 것(삭제 등). 빨간 글자로, 목록 맨 아래에 모인다. */
  readonly danger?: boolean;
  readonly disabled?: boolean;
  /** 흐리게 만든 이유. 마우스를 올리면 보인다. */
  readonly title?: string;
  readonly onSelect: () => void;
}

export interface RowActionsProps {
  /** 1번 자리. 이 행의 상태 배지(`StatusBadge`). 상태가 없는 목록이면 비운다. */
  readonly status?: ReactNode;
  /** 2번 자리. 가장 잦은 동작 하나. 둘 이상 주지 않는다 — 나머지는 `menu`로 */
  readonly primary?: ReactNode;
  /** 3번 자리. `⋯` 안에 들어갈 것들. 비면 `⋯`를 그리지 않는다. */
  readonly menu?: readonly RowMenuItem[];
  /** `⋯` 단추의 접근성 이름(예: "tcp/514 동작"). 행마다 달라야 한다. */
  readonly menuLabel: string;
}

export function RowActions({ status, primary, menu, menuLabel }: RowActionsProps) {
  const items = [...(menu ?? [])].sort((a, b) => Number(a.danger ?? false) - Number(b.danger ?? false));
  return (
    <span className="ds-rowactions">
      <span className="ds-rowactions__status">{status}</span>
      <span className="ds-rowactions__primary">{primary}</span>
      <RowMenu label={menuLabel} items={items} />
    </span>
  );
}

function RowMenu({ label, items }: { readonly label: string; readonly items: readonly RowMenuItem[] }) {
  const [open, setOpen] = useState(false);
  const id = useId();
  const holder = useRef<HTMLSpanElement | null>(null);
  const button = useRef<HTMLButtonElement | null>(null);

  useEffect(() => {
    if (!open) return undefined;
    holder.current?.querySelector<HTMLButtonElement>('[role="menuitem"]:not([disabled])')?.focus();
    const onDown = (event: MouseEvent): void => {
      if (event.target instanceof Node && holder.current?.contains(event.target) !== true) setOpen(false);
    };
    const onKey = (event: KeyboardEvent): void => {
      if (event.key !== 'Escape') return;
      // 모달·플라이아웃이 이 Esc를 또 받지 않게 멈춘다(메뉴가 먼저 닫힌다).
      event.preventDefault();
      setOpen(false);
      button.current?.focus();
    };
    document.addEventListener('mousedown', onDown);
    document.addEventListener('keydown', onKey);
    return () => {
      document.removeEventListener('mousedown', onDown);
      document.removeEventListener('keydown', onKey);
    };
  }, [open]);

  if (items.length === 0) return <span className="ds-rowactions__menu" />;
  return (
    <span className="ds-rowactions__menu" ref={holder}>
      <button
        ref={button}
        type="button"
        className="ds-rowmenu__button"
        aria-label={label}
        aria-haspopup="menu"
        aria-expanded={open}
        aria-controls={id}
        onClick={() => setOpen((current) => !current)}
      >
        ⋯
      </button>
      {open && (
        <span className="ds-rowmenu__list" role="menu" id={id}>
          {items.map((item) => (
            <button
              key={item.key}
              type="button"
              role="menuitem"
              disabled={item.disabled === true}
              title={item.title}
              className={item.danger === true ? 'ds-rowmenu__item ds-rowmenu__item--danger' : 'ds-rowmenu__item'}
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
