/**
 * 가운데 모달. **설정을 만들고 고치는 폼**은 이것으로 연다.
 *
 * 왜 플라이아웃(오른쪽 패널)이 아닌가: 오른쪽 자리는 **개체 상세(읽기)**로 이미 정해져 있다
 * (docs/ui/security-boards-design.md §2.4, SC2-D21 (a) — "보던 화면을 흐리게·막지 않는다").
 * 같은 자리가 읽기와 쓰기를 둘 다 뜻하면 사용자가 둘을 구분할 수 없고, 저장하지 않은 입력이
 * 있는데 뒤 화면을 누를 수 있게 되어 입력이 조용히 날아간다. 그래서 **자리로 뜻을 가른다**:
 *
 * | 자리 | 뜻 | 막나 |
 * |---|---|---|
 * | 오른쪽 플라이아웃 | 읽기(개체 상세·조사) | 안 막는다 |
 * | **가운데 모달** | **쓰기(만들기·고치기)** | **막는다** |
 *
 * 막는 것이 목적이다 — 저장할지 버릴지를 정해야 다음으로 간다.
 *
 * 닫기는 ✕·Esc·배경 누르기다. 셋 다 `onClose`를 부르고, **저장하지 않은 입력이 있는지는
 * 부르는 쪽이 판단한다**(`onClose`에서 확인 창을 띄우거나 그냥 닫는다). 모달은 그 판단을 하지 않는다.
 */
import { useEffect, useId, useRef, type ReactNode } from 'react';

export interface ModalProps {
  /** 머리줄 제목. 무엇을 만들고 고치는지 적는다(예: "리스너 추가"). */
  readonly title: string;
  /** 제목 아래 한 줄 설명. 없으면 두지 않는다. */
  readonly subhead?: ReactNode;
  readonly onClose: () => void;
  readonly children: ReactNode;
  /** 바닥의 동작 줄(저장·취소). 오른쪽 정렬된다. */
  readonly footer?: ReactNode;
  /**
   * 폭. `s`는 칸이 적은 폼(리스너처럼 6칸 안쪽), `m`은 칸이 많은 폼(장비 등록).
   * 세로로 넘치면 본문만 스크롤한다 — 머리줄과 바닥 동작 줄은 늘 보인다.
   */
  readonly size?: 's' | 'm';
}

export function Modal({ title, subhead, onClose, children, footer, size = 's' }: ModalProps) {
  const id = useId();
  const dialog = useRef<HTMLDivElement | null>(null);
  const opener = useRef<Element | null>(null);

  useEffect(() => {
    opener.current = document.activeElement;
    dialog.current?.focus();
    return () => {
      // 닫으면 열었던 자리로 초점을 돌려준다(키보드만 쓰는 사람이 자리를 잃지 않게).
      const back = opener.current;
      if (back instanceof HTMLElement && back.isConnected) back.focus();
    };
  }, []);

  useEffect(() => {
    const onKey = (event: KeyboardEvent): void => {
      if (event.key !== 'Escape' || event.defaultPrevented) return;
      // 팝오버·메뉴가 먼저 Esc를 받아 멈추면(defaultPrevented) 모달은 닫지 않는다.
      onClose();
      return;
    };
    // 초점을 모달 안에 가둔다. 막는 창이므로 뒤 화면으로 탭이 빠지면 안 된다.
    const onTab = (event: KeyboardEvent): void => {
      if (event.key !== 'Tab' || dialog.current === null) return;
      const focusable = dialog.current.querySelectorAll<HTMLElement>(
        'a[href], button:not([disabled]), input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])',
      );
      if (focusable.length === 0) return;
      const first = focusable[0];
      const last = focusable[focusable.length - 1];
      if (first === undefined || last === undefined) return;
      const active = document.activeElement;
      if (!event.shiftKey && active === last) {
        event.preventDefault();
        first.focus();
      } else if (event.shiftKey && (active === first || active === dialog.current)) {
        event.preventDefault();
        last.focus();
      }
    };
    document.addEventListener('keydown', onKey);
    document.addEventListener('keydown', onTab);
    return () => {
      document.removeEventListener('keydown', onKey);
      document.removeEventListener('keydown', onTab);
    };
  }, [onClose]);

  return (
    <div
      className="ds-modal__backdrop"
      onMouseDown={(event) => {
        // 배경을 누르면 닫는다. 본문 안에서 시작한 드래그가 배경에서 끝나는 경우는 닫지 않는다.
        if (event.target === event.currentTarget) onClose();
      }}
    >
      <div
        ref={dialog}
        className={`ds-modal ds-modal--${size}`}
        role="dialog"
        aria-modal="true"
        aria-labelledby={id}
        tabIndex={-1}
      >
        <header className="ds-modal__head">
          <h2 className="ds-modal__title" id={id}>
            {title}
          </h2>
          <button type="button" className="ds-iconbutton" aria-label="닫기" title="닫기 (Esc)" onClick={onClose}>
            ✕
          </button>
        </header>
        {subhead !== undefined && <div className="ds-modal__subhead">{subhead}</div>}
        <div className="ds-modal__body">{children}</div>
        {footer !== undefined && <footer className="ds-modal__foot">{footer}</footer>}
      </div>
    </div>
  );
}
