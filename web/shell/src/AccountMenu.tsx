/**
 * GNB 오른쪽 "이름 · 계정 종류 ▾" 내 계정 메뉴(J34, access-forwarding.md AF-D10).
 *
 * 권한과 상관없이 모두 쓰는 것(내 비밀번호 바꾸기·내 권한 보기·로그아웃)이라 System(설정) 아래가 아니라 여기에 둔다 — 읽기 관리자에게도
 * 같은 자리에 있다. shell은 계정이 어디서 오는지 모른다. 앱이 이름·종류·동작을 넘긴다.
 *
 * 접근성: 메뉴 단추 패턴(`aria-haspopup="menu"`). 안의 항목은 동작이라 `menuitem`이다. Esc·바깥 누르기로 닫는다(Popover).
 */
import { useRef, useState } from 'react';
import { Icon, Popover } from '@web/design-system';

export interface AccountMenuProps {
  /** 보이는 이름(표시 이름 또는 로그인 ID). */
  readonly name: string;
  /** 계정 종류 이름(최상위 관리자·일반 관리자·읽기 관리자). 개발 우회면 "개발 우회". */
  readonly kindLabel: string;
  /** 메뉴 머리의 한 줄(로그인 ID·권한 요약). */
  readonly detail?: string;
  readonly onChangePassword?: () => void;
  readonly onShowPermissions?: () => void;
  readonly onLogout?: () => void;
}

export function AccountMenu({ name, kindLabel, detail, onChangePassword, onShowPermissions, onLogout }: AccountMenuProps) {
  const [open, setOpen] = useState(false);
  const anchor = useRef<HTMLButtonElement | null>(null);
  const run = (action: (() => void) | undefined) => () => {
    setOpen(false);
    action?.();
  };
  return (
    <>
      <button
        ref={anchor}
        type="button"
        className="shell__account"
        aria-haspopup="menu"
        aria-expanded={open}
        aria-label={`내 계정: ${name} · ${kindLabel}`}
        onClick={() => setOpen((value) => !value)}
      >
        <Icon name="user" size="sm" />
        <span className="shell__account-name">{name}</span>
        <span className="shell__account-kind">{kindLabel}</span>
        <Icon name="chevron-down" size="sm" />
      </button>
      <Popover open={open} onClose={() => setOpen(false)} anchor={anchor} label="내 계정" align="end" className="shell__account-menu">
        <div className="shell__account-head">
          <strong>{name}</strong>
          <span>{detail ?? kindLabel}</span>
        </div>
        <div role="menu" aria-label="내 계정">
          {onChangePassword !== undefined && (
            <button type="button" role="menuitem" className="shell__account-item" onClick={run(onChangePassword)}>
              내 비밀번호 바꾸기
            </button>
          )}
          {onShowPermissions !== undefined && (
            <button type="button" role="menuitem" className="shell__account-item" onClick={run(onShowPermissions)}>
              내 권한 보기
            </button>
          )}
          {onLogout !== undefined && (
            <button type="button" role="menuitem" className="shell__account-item" onClick={run(onLogout)}>
              로그아웃
            </button>
          )}
        </div>
      </Popover>
    </>
  );
}
