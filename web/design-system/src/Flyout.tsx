/**
 * 플라이아웃과 탭(J8).
 *
 * 플라이아웃: 화면 오른쪽에서 덮어 여는 상세 패널. 검색의 문서 상세, 표 행 상세, 리스너 추가 같은 "옆에서 보는 일"이
 * 모두 이것을 쓴다. 본문 배치를 밀지 않고 위에 덮는다 — 표 폭이 바뀌지 않아 보던 줄을 잃지 않는다.
 *
 * - 페이지 머리줄(경로·화면 도구·공유 조건) **아래부터** 덮는다 — 알람 옆 패널과 같은 자리다(J38). 지금 조건을 가리지 않는다.
 * - 모달이 아니다(뒤 화면을 계속 쓸 수 있다). 그래서 `dialog`가 아니라 이름 붙은 `complementary`(aside)다.
 * - 열면 플라이아웃으로 포커스를 옮기고, 닫으면 연 자리로 돌린다.
 * - Esc로 닫는다. 팝오버가 먼저 Esc를 받아 멈추면(`defaultPrevented`) 닫지 않는다.
 *
 * 부작용: 열린 동안 창의 keydown을 구독한다.
 */
import { useEffect, useRef, type ReactNode } from 'react';
import { Icon, type IconName } from './icons.tsx';

export interface FlyoutProps {
  /** 머리줄 제목(보이는 글자). */
  readonly title: ReactNode;
  /** 보조 기술이 읽는 이름. */
  readonly label: string;
  readonly onClose: () => void;
  readonly children: ReactNode;
  /** 제목 아래 줄(문서 이동·메타 등). */
  readonly subhead?: ReactNode;
  /** 머리줄 아래 탭 줄. */
  readonly tabs?: ReactNode;
  /** 아래 고정 줄(저장·취소 버튼). */
  readonly footer?: ReactNode;
  /** 폭. `m`(기본) 560px, `s` 420px, `l` 720px(만들기 폼에 미리 보기까지 넣는 넓은 패널 — J34 새 전송). */
  readonly size?: 's' | 'm' | 'l';
  readonly className?: string;
}

export function Flyout({ title, label, onClose, children, subhead, tabs, footer, size = 'm', className }: FlyoutProps) {
  const root = useRef<HTMLElement | null>(null);
  const opener = useRef<Element | null>(null);

  useEffect(() => {
    opener.current = document.activeElement;
    root.current?.focus();
    return () => {
      // 연 자리가 아직 화면에 있으면 그리로 돌린다(키보드 사용자가 표의 같은 행으로 돌아오게).
      const back = opener.current;
      if (back instanceof HTMLElement && back.isConnected) back.focus();
    };
  }, []);

  useEffect(() => {
    const onKey = (event: KeyboardEvent): void => {
      if (event.key !== 'Escape' || event.defaultPrevented) return;
      onClose();
    };
    globalThis.addEventListener('keydown', onKey);
    return () => globalThis.removeEventListener('keydown', onKey);
  }, [onClose]);

  const classes = ['ds-flyout', `ds-flyout--${size}`];
  if (className !== undefined) classes.push(className);
  return (
    <aside ref={root} className={classes.join(' ')} aria-label={label} tabIndex={-1}>
      <header className="ds-flyout__head">
        <h2 className="ds-flyout__title">{title}</h2>
        <button type="button" className="ds-iconbutton" aria-label="닫기" title="닫기 (Esc)" onClick={onClose}>
          <Icon name="x" />
        </button>
      </header>
      {subhead !== undefined && <div className="ds-flyout__subhead">{subhead}</div>}
      {tabs !== undefined && <div className="ds-flyout__tabs">{tabs}</div>}
      <div className="ds-flyout__body">{children}</div>
      {footer !== undefined && <footer className="ds-flyout__foot">{footer}</footer>}
    </aside>
  );
}

export interface TabItem<T extends string> {
  readonly id: T;
  readonly label: ReactNode;
  readonly icon?: IconName;
}

export interface TabsProps<T extends string> {
  readonly tabs: readonly TabItem<T>[];
  readonly selected: T;
  readonly onSelect: (id: T) => void;
  /** 탭 묶음의 이름(보조 기술). */
  readonly label: string;
}

/**
 * 밑줄 탭. 지금 탭은 굵기와 밑줄로 함께 알린다(색만으로 알리지 않는다).
 * 좌우 화살표로 옮겨 다닌다(WAI-ARIA 탭 패턴의 자동 선택).
 */
export function Tabs<T extends string>({ tabs, selected, onSelect, label }: TabsProps<T>) {
  return (
    <div className="ds-tabs" role="tablist" aria-label={label}>
      {tabs.map((tab, at) => (
        <button
          key={tab.id}
          type="button"
          role="tab"
          className="ds-tabs__tab"
          aria-selected={tab.id === selected}
          tabIndex={tab.id === selected ? 0 : -1}
          onClick={() => onSelect(tab.id)}
          onKeyDown={(event) => {
            if (event.key !== 'ArrowRight' && event.key !== 'ArrowLeft') return;
            event.preventDefault();
            const step = event.key === 'ArrowRight' ? 1 : -1;
            const next = tabs[(at + step + tabs.length) % tabs.length];
            if (next === undefined) return;
            onSelect(next.id);
            const siblings = event.currentTarget.parentElement?.querySelectorAll<HTMLButtonElement>('[role="tab"]');
            siblings?.[(at + step + tabs.length) % tabs.length]?.focus();
          }}
        >
          {tab.icon !== undefined && <Icon name={tab.icon} size="sm" />}
          {tab.label}
        </button>
      ))}
    </div>
  );
}
