/**
 * 팝오버(J8). 기간 고르기·범위 고르기·필터 알약 메뉴·열 고르기·정렬·필드 상위 값이 모두 이것 하나를 쓴다 —
 * 어느 화면에서 열어도 위치·닫는 법·모양이 같게.
 *
 * - 기준 요소(anchor) 아래에 붙고, 아래 자리가 모자라면 위로 올린다. `side="right"`면 오른쪽에 붙는다(필드 목록).
 * - `position: fixed`라 넘침을 자르는 패널·표 안에서도 잘리지 않는다. 열린 동안 스크롤·창 크기를 따라 다시 잰다.
 * - Esc와 바깥 누르기로 닫는다. Esc로 닫으면 포커스를 기준 요소로 돌린다(키보드 사용자가 자리를 잃지 않게).
 *   Esc는 여기서 멈춘다 — 같은 Esc로 뒤의 플라이아웃까지 닫히지 않게(문서 bubble 단계에서 멈추면 창의 Esc 처리는 받지 않는다).
 * - 포털을 쓰지 않는다. DOM은 기준 요소 곁에 남아 보조 기술·테스트가 같은 자리에서 찾는다.
 *
 * 부작용: 열린 동안만 문서의 mousedown·keydown·scroll·resize를 구독하고, 닫히면 푼다.
 */
import {
  useCallback,
  useEffect,
  useLayoutEffect,
  useRef,
  useState,
  type ReactNode,
  type RefObject,
} from 'react';
import { Icon, type IconName } from './icons.tsx';

/** 화면 가장자리와 띄울 간격(px). 간격 토큰 space-2와 같다. */
const EDGE_GAP = 8;
/** 기준 요소와 팝오버 사이 간격(px). */
const ANCHOR_GAP = 4;

export interface PopoverProps {
  readonly open: boolean;
  readonly onClose: () => void;
  /** 위치 기준. 닫을 때 포커스가 돌아갈 자리이기도 하다. */
  readonly anchor: RefObject<HTMLElement | null>;
  /** 보조 기술이 읽는 이름(예: "severity 값 분포"). */
  readonly label: string;
  readonly children: ReactNode;
  /** 기준 요소의 어느 끝에 맞출지. 기본은 왼쪽(`start`). */
  readonly align?: 'start' | 'end';
  /** `bottom`(기본)은 아래, `right`는 오른쪽(좌측 목록에서 여는 팝오버). */
  readonly side?: 'bottom' | 'right';
  /** 폭(px). 없으면 내용에 맞춘다(최대폭은 CSS가 묶는다). */
  readonly width?: number;
  readonly className?: string;
}

interface Position {
  readonly top: number;
  readonly left: number;
}

function place(anchor: DOMRect, panel: DOMRect, side: 'bottom' | 'right', align: 'start' | 'end'): Position {
  const viewportWidth = globalThis.innerWidth;
  const viewportHeight = globalThis.innerHeight;
  const clampLeft = (left: number): number =>
    Math.max(EDGE_GAP, Math.min(left, viewportWidth - panel.width - EDGE_GAP));
  const clampTop = (top: number): number =>
    Math.max(EDGE_GAP, Math.min(top, viewportHeight - panel.height - EDGE_GAP));
  if (side === 'right') {
    const right = anchor.right + ANCHOR_GAP;
    const left = right + panel.width > viewportWidth - EDGE_GAP ? anchor.left - ANCHOR_GAP - panel.width : right;
    return { top: clampTop(anchor.top), left: clampLeft(left) };
  }
  const left = align === 'end' ? anchor.right - panel.width : anchor.left;
  const below = anchor.bottom + ANCHOR_GAP;
  const top = below + panel.height > viewportHeight - EDGE_GAP ? anchor.top - ANCHOR_GAP - panel.height : below;
  return { top: Math.max(EDGE_GAP, top), left: clampLeft(left) };
}

export function Popover({
  open,
  onClose,
  anchor,
  label,
  children,
  align = 'start',
  side = 'bottom',
  width,
  className,
}: PopoverProps) {
  const panel = useRef<HTMLDivElement | null>(null);
  const [position, setPosition] = useState<Position | null>(null);

  const measure = useCallback(() => {
    if (anchor.current === null || panel.current === null) return;
    setPosition(place(anchor.current.getBoundingClientRect(), panel.current.getBoundingClientRect(), side, align));
  }, [anchor, side, align]);

  useLayoutEffect(() => {
    if (open) measure();
    else setPosition(null);
  }, [open, measure]);

  useEffect(() => {
    if (!open) return undefined;
    const onPointer = (event: MouseEvent): void => {
      const target = event.target;
      if (!(target instanceof Node)) return;
      if (panel.current?.contains(target) === true || anchor.current?.contains(target) === true) return;
      onClose();
    };
    const onKey = (event: KeyboardEvent): void => {
      if (event.key !== 'Escape') return;
      // 뒤의 플라이아웃·화면 Esc 처리까지 번지지 않게 멈춘다.
      event.preventDefault();
      event.stopPropagation();
      onClose();
      anchor.current?.focus();
    };
    document.addEventListener('mousedown', onPointer);
    document.addEventListener('keydown', onKey);
    globalThis.addEventListener('scroll', measure, true);
    globalThis.addEventListener('resize', measure);
    return () => {
      document.removeEventListener('mousedown', onPointer);
      document.removeEventListener('keydown', onKey);
      globalThis.removeEventListener('scroll', measure, true);
      globalThis.removeEventListener('resize', measure);
    };
  }, [open, onClose, anchor, measure]);

  if (!open) return null;
  const classes = ['ds-popover'];
  if (className !== undefined) classes.push(className);
  return (
    <div
      ref={panel}
      role="dialog"
      aria-label={label}
      className={classes.join(' ')}
      style={{
        top: position?.top ?? 0,
        left: position?.left ?? 0,
        // 첫 측정 전에는 보이지 않게 둔다(왼쪽 위에서 번쩍이지 않게).
        visibility: position === null ? 'hidden' : 'visible',
        ...(width === undefined ? {} : { width }),
      }}
    >
      {children}
    </div>
  );
}

/** 팝오버 열림 상태와 기준 요소. 버튼 하나로 여닫는 흔한 모양을 줄인다. */
export function usePopover<T extends HTMLElement = HTMLButtonElement>() {
  const anchor = useRef<T | null>(null);
  const [open, setOpen] = useState(false);
  const close = useCallback(() => setOpen(false), []);
  const toggle = useCallback(() => setOpen((current) => !current), []);
  return { anchor, open, setOpen, close, toggle };
}

export interface PopoverButtonProps {
  /** 버튼에 보이는 글자. 아이콘만 쓰면 비우고 `ariaLabel`을 준다. */
  readonly label?: ReactNode;
  readonly icon?: IconName;
  /** 글자가 없거나 글자만으로 뜻이 모자랄 때의 이름. */
  readonly ariaLabel?: string;
  readonly title?: string;
  /** 팝오버의 접근성 이름. */
  readonly panelLabel: string;
  /** 버튼 모양. 기본은 도구 막대의 비어 있는 버튼(`ds-button ds-button--empty`). */
  readonly buttonClassName?: string;
  readonly disabled?: boolean;
  readonly align?: 'start' | 'end';
  readonly width?: number;
  /** 열린 팝오버 내용. `close`로 고른 뒤 닫는다. */
  readonly children: (close: () => void) => ReactNode;
}

/** 버튼 + 팝오버. 도구 막대의 "열", "정렬", "표시", "열기" 같은 메뉴 버튼이 쓴다. */
export function PopoverButton({
  label,
  icon,
  ariaLabel,
  title,
  panelLabel,
  buttonClassName = 'ds-button ds-button--empty',
  disabled = false,
  align = 'start',
  width,
  children,
}: PopoverButtonProps) {
  const popover = usePopover();
  return (
    <>
      <button
        ref={popover.anchor}
        type="button"
        className={buttonClassName}
        aria-label={ariaLabel}
        aria-haspopup="dialog"
        aria-expanded={popover.open}
        title={title}
        disabled={disabled}
        onClick={popover.toggle}
      >
        {icon !== undefined && <Icon name={icon} size="sm" />}
        {label}
        <Icon name="chevron-down" size="sm" className="ds-button__caret" />
      </button>
      <Popover
        open={popover.open}
        onClose={popover.close}
        anchor={popover.anchor}
        label={panelLabel}
        align={align}
        width={width}
      >
        {children(popover.close)}
      </Popover>
    </>
  );
}

export interface MenuItem {
  readonly key: string;
  readonly label: string;
  readonly icon?: IconName;
  /** 보조 기술용 이름. 없으면 `label`. 같은 메뉴가 여러 대상에 열릴 때 대상까지 적는다. */
  readonly ariaLabel?: string;
  readonly onSelect: () => void;
  readonly disabled?: boolean;
  readonly danger?: boolean;
  readonly pressed?: boolean;
}

/** 팝오버 안의 동작 목록. 행 하나가 버튼 하나다. */
export function MenuList({ items }: { readonly items: readonly MenuItem[] }) {
  return (
    <ul className="ds-menu">
      {items.map((item) => (
        <li key={item.key}>
          <button
            type="button"
            className={item.danger === true ? 'ds-menu__item ds-menu__item--danger' : 'ds-menu__item'}
            aria-label={item.ariaLabel}
            aria-pressed={item.pressed}
            disabled={item.disabled}
            onClick={item.onSelect}
          >
            {item.icon !== undefined ? <Icon name={item.icon} size="sm" /> : <span className="ds-menu__pad" />}
            {item.label}
          </button>
        </li>
      ))}
    </ul>
  );
}
