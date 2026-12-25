/**
 * System 목록 화면(Devices·Listeners·Log types)의 "목록 + 오른쪽 상세" 틀(J36). 알람(J31)과 같은 옆 패널 규칙을 쓴다.
 *
 * - 행을 누르면 오른쪽 패널(design-system `Flyout`)에 상세가 열리고, 그 안에서 수정·저장·취소·새로 만들기를 한다.
 *   화면을 떠나지 않는다(사용자 피드백 2026-12-23).
 * - 1600px 이상이면 목록을 **밀고**(가려지는 칸이 없다), 그보다 좁으면 **겹친다**(CF-D4). 미는 폭은 `--flyout-width`.
 * - 패널 안에서 한 단계 더 들어가면(토큰·삭제·테스트 로그) 머리 아래 "‹ 뒤로"로 돌아온다(CF-D5).
 * - 읽기 관리자(`change` 권한 없음)에게는 추가·수정 단추를 숨긴다(access.md AC-R11·R12). 숨김은 편의이고 막는 것은 server다.
 *
 * 행 한 번 누르기·↑↓·Enter와 고른 행 띠는 design-system `DataTable`의 `onRowSelect`·`selectedKey`가 한다(J38 — J36의 우회를 걷었다).
 */
import { type ReactNode } from 'react';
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

/** 패널이 열리면 1600px 이상에서 목록을 민다. 화면 전체를 감싼다. `wide`는 넓은 패널(720px, J34 새 전송)만큼 민다. */
export function ListPanelHost({ open, wide = false, children }: { readonly open: boolean; readonly wide?: boolean; readonly children: ReactNode }) {
  const classes = ['lp-host'];
  if (open) classes.push('lp-host--open');
  if (open && wide) classes.push('lp-host--wide');
  return <div className={classes.join(' ')}>{children}</div>;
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
