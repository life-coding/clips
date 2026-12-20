/**
 * 화면별 도구(상태 배지·화면 동작 버튼)를 머리말의 정해진 자리에 꽂는다(J4 표준 패널 문법의 화면판).
 *
 * 화면 위에 도구 줄을 따로 두면 1080 화면에서 한 줄(약 40px)을 잃는다. 머리말의 `shell__pagetools` 자리로
 * 옮겨 그린다. 그 자리가 없으면(화면만 따로 그리는 테스트 등) 제자리에 그린다 — 도구가 사라지지 않게.
 */
import { useEffect, useState, type ReactNode } from 'react';
import { createPortal } from 'react-dom';

/** 머리말의 자리 id. AppShell이 이 id로 빈 요소를 둔다. */
export const PAGE_TOOLS_SLOT_ID = 'shell-page-tools';

export function PageTools({ children }: { readonly children: ReactNode }) {
  const [slot, setSlot] = useState<HTMLElement | null>(null);
  useEffect(() => {
    // 자리 요소는 shell이 커밋된 뒤에 생기므로 effect에서 찾는다.
    setSlot(document.getElementById(PAGE_TOOLS_SLOT_ID));
  }, []);
  if (slot === null) return <div className="shell__pagetools-inline">{children}</div>;
  return createPortal(children, slot);
}
