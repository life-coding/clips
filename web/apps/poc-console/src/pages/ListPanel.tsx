/**
 * System 목록 화면(Devices·Listeners·Log types)의 "목록 + 오른쪽 상세" 틀(J36). 알람(J31)과 같은 옆 패널 규칙을 쓴다.
 *
 * - 행을 누르면 오른쪽 패널(design-system `Flyout`)에 상세가 열리고, 그 안에서 수정·저장·취소·새로 만들기를 한다.
 *   화면을 떠나지 않는다(사용자 피드백 2026-12-23).
 * - 1600px 이상이면 목록을 **밀고**(가려지는 칸이 없다), 그보다 좁으면 **겹친다**(CF-D4). 미는 폭은 `--flyout-width`.
 * - 패널 안에서 한 단계 더 들어가면(토큰·삭제·테스트 로그) 머리 아래 "‹ 뒤로"로 돌아온다(CF-D5).
 * - 읽기 관리자(`change` 권한 없음)에게는 추가·수정 단추를 숨긴다(access.md AC-R11·R12). 숨김은 편의이고 막는 것은 server다.
 *
 * design-system은 J35가 고치는 중이라 건드리지 않는다. `DataTable`에는 "한 번 누르기"와 "고른 행 표시"가 없어서,
 * 행마다 이름 칸에 표지(`data-lp-row`)를 그리고 표를 감싼 곳에서 누르기를 받아 그 표지로 행을 찾는다(`useRowClick`).
 */
import { useCallback, type MouseEvent, type ReactNode } from 'react';
import { useSessionState } from '../alerts/data.ts';
import './list-panel.css';

/**
 * 설정을 바꿀 수 있는가(굵은 권한 `change`). 세션을 읽는 동안·로그인이 없을 때는 숨긴다.
 * 세션 API가 없는 server(오류)면 보인다 — 알람 화면과 같은 규칙이다. 막는 것은 어차피 server다.
 */
export function useCanChange(): boolean {
  const session = useSessionState();
  if (session.status === 'ok') return session.session.permissions.includes('change');
  return session.status === 'error';
}

/** 저장하지 않은 변경이 있으면 버릴지 묻는다. 버려도 되면 `true`. */
export function confirmDiscard(dirty: boolean): boolean {
  if (!dirty) return true;
  return globalThis.confirm('저장하지 않은 변경이 있습니다. 버리고 닫을까요?');
}

/** 패널이 열리면 1600px 이상에서 목록을 민다. 화면 전체를 감싼다. */
export function ListPanelHost({ open, children }: { readonly open: boolean; readonly children: ReactNode }) {
  return <div className={open ? 'lp-host lp-host--open' : 'lp-host'}>{children}</div>;
}

/**
 * 행 표지 겸 이름 칸. 누르면 그 행을 연다(키보드로도 — 단추다). 고른 행은 `data-lp-selected`로 표에 띠를 그린다.
 * `text`는 장비가 보낸 값일 수 있다 — React가 글자로만 그린다.
 */
export function RowOpener({ rowKey, text, selected, label }: { readonly rowKey: string; readonly text: string; readonly selected: boolean; readonly label: string }) {
  return (
    <button type="button" className="lp-rowlink" data-lp-row={rowKey} data-lp-selected={selected ? 'true' : undefined} aria-label={label} aria-current={selected ? 'true' : undefined} title={text}>
      {text.length > 0 ? text : '—'}
    </button>
  );
}

/** 상호작용 요소를 누른 것이면 행 열기가 아니다(체크박스·`⋯`·링크·정렬 단추). */
const INTERACTIVE = 'button, a, input, select, textarea, label, [role="menu"], [role="menuitem"], [role="dialog"]';

/**
 * 표를 감싼 요소의 `onClick`. 누른 곳이 행 표지면 그 행, 행의 빈 곳이면 그 행의 표지를 찾아 `open(key)`를 부른다.
 * 다른 단추(체크박스·`⋯`)는 건드리지 않는다.
 */
export function useRowClick(open: (key: string) => void): (event: MouseEvent<HTMLElement>) => void {
  return useCallback(
    (event: MouseEvent<HTMLElement>) => {
      const target = event.target;
      if (!(target instanceof Element)) return;
      const marker = target.closest('[data-lp-row]');
      if (marker !== null) {
        open(marker.getAttribute('data-lp-row') ?? '');
        return;
      }
      if (target.closest(INTERACTIVE) !== null) return;
      const row = target.closest('tbody tr');
      const key = row?.querySelector('[data-lp-row]')?.getAttribute('data-lp-row');
      if (key != null) open(key);
    },
    [open],
  );
}

/** 패널 안 쌓기 줄(CF-D5): `‹ 앞 단계 / 지금`. 한 단계면 그리지 않는다. */
export function PanelCrumbs({ back, here }: { readonly back: { readonly label: string; readonly onBack: () => void } | null; readonly here: string }) {
  if (back === null) return null;
  return (
    <nav className="lp-crumbs" aria-label="패널 쌓기">
      <button type="button" onClick={back.onBack} title="뒤로">
        ‹ {back.label}
      </button>
      <span aria-hidden="true">/</span>
      <span className="lp-crumbs__here">{here}</span>
    </nav>
  );
}

/** 칸 바로 아래 오류 줄. 없으면 그리지 않는다. */
export function FieldError({ messages }: { readonly messages: readonly string[] | undefined }) {
  if (messages === undefined || messages.length === 0) return null;
  return (
    <ul className="lp-field-error" role="alert">
      {messages.map((message) => (
        <li key={message}>{message}</li>
      ))}
    </ul>
  );
}

/** 읽기 상세의 키·값 줄. 값은 글자로만 그린다. `null`·빈 값은 "—". */
export function DetailList({ items }: { readonly items: readonly { readonly label: string; readonly value: ReactNode }[] }) {
  return (
    <dl className="lp-dl">
      {items.map((item) => (
        <div key={item.label} className="lp-dl__row">
          <dt>{item.label}</dt>
          <dd>{item.value === null || item.value === undefined || item.value === '' ? <span className="ds-nodata">—</span> : item.value}</dd>
        </div>
      ))}
    </dl>
  );
}
