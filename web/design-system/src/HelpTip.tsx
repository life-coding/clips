/**
 * 도움말 아이콘(ⓘ)과 그 설명(J6).
 *
 * 설명 문구를 화면에 늘 펼쳐 두면 관제 화면이 글로 덮인다. 꼭 필요한 설명만 이 아이콘 뒤에 숨긴다.
 * - 마우스를 올리거나 키보드 포커스가 오면 툴팁으로 보인다. 누르면(클릭·Enter·Space) 고정되어 popover처럼 남는다.
 * - Esc로 닫는다. 고정된 것은 바깥을 누르면 닫힌다(WCAG 1.4.13: 닫을 수 있고, 툴팁 위로 마우스를 옮겨도 남는다).
 * - 설명 요소는 늘 DOM에 있고 버튼의 `aria-describedby`가 가리킨다 — 보조 기술은 열지 않아도 설명을 읽는다.
 *
 * 위치는 `position: fixed`로 버튼 아래(모자라면 위)에 둔다. 표 패널처럼 넘침을 자르는 조상 안에서도 잘리지 않게.
 * 부작용: 열린 동안만 문서의 mousedown·scroll·resize를 구독하고, 닫히면 푼다.
 */
import { useCallback, useEffect, useId, useLayoutEffect, useRef, useState, type ReactNode } from 'react';
import { Icon } from './icons.tsx';

export interface HelpTipProps {
  /** 설명. 한두 문장으로 쓴다. 길면 문서 링크를 남긴다. */
  readonly children: ReactNode;
  /** 버튼의 이름(스크린 리더). 무엇에 대한 도움말인지 적는다. 기본은 "도움말". */
  readonly label?: string;
}

/** 화면 가장자리와 띄울 간격(px). 간격 토큰 space-2와 같다. */
const EDGE_GAP = 8;
/** 버튼과 설명 사이 간격(px). */
const ANCHOR_GAP = 6;

interface Position {
  readonly top: number;
  readonly left: number;
}

function placeBelowOrAbove(anchor: DOMRect, tip: DOMRect): Position {
  const viewportWidth = globalThis.innerWidth;
  const viewportHeight = globalThis.innerHeight;
  const centered = anchor.left + anchor.width / 2 - tip.width / 2;
  const left = Math.max(EDGE_GAP, Math.min(centered, viewportWidth - tip.width - EDGE_GAP));
  const below = anchor.bottom + ANCHOR_GAP;
  const top = below + tip.height > viewportHeight - EDGE_GAP ? anchor.top - ANCHOR_GAP - tip.height : below;
  return { top: Math.max(EDGE_GAP, top), left };
}

export function HelpTip({ children, label = '도움말' }: HelpTipProps) {
  const id = useId();
  const [hovered, setHovered] = useState(false);
  const [focused, setFocused] = useState(false);
  const [pinned, setPinned] = useState(false);
  // Esc로 닫으면 포커스·마우스가 그대로여도 다시 열리지 않게 막는다. 둘 다 떠나면 푼다.
  const [dismissed, setDismissed] = useState(false);
  const [position, setPosition] = useState<Position | null>(null);
  const root = useRef<HTMLSpanElement | null>(null);
  const button = useRef<HTMLButtonElement | null>(null);
  const tip = useRef<HTMLSpanElement | null>(null);

  const open = pinned || (!dismissed && (hovered || focused));

  const place = useCallback(() => {
    if (button.current === null || tip.current === null) return;
    setPosition(placeBelowOrAbove(button.current.getBoundingClientRect(), tip.current.getBoundingClientRect()));
  }, []);

  useLayoutEffect(() => {
    if (open) place();
    else setPosition(null);
  }, [open, place]);

  useEffect(() => {
    if (!open) return undefined;
    const onPointer = (event: MouseEvent): void => {
      if (root.current !== null && event.target instanceof Node && !root.current.contains(event.target)) {
        setPinned(false);
      }
    };
    document.addEventListener('mousedown', onPointer);
    // 스크롤하면 버튼이 움직인다. 고정 위치를 다시 잰다(capture: 패널 안 스크롤도 잡는다).
    globalThis.addEventListener('scroll', place, true);
    globalThis.addEventListener('resize', place);
    return () => {
      document.removeEventListener('mousedown', onPointer);
      globalThis.removeEventListener('scroll', place, true);
      globalThis.removeEventListener('resize', place);
    };
  }, [open, place]);

  const leave = (next: { hovered?: boolean; focused?: boolean }): void => {
    const nowHovered = next.hovered ?? hovered;
    const nowFocused = next.focused ?? focused;
    if (!nowHovered && !nowFocused) setDismissed(false);
  };

  return (
    <span
      className="ds-help"
      ref={root}
      onMouseEnter={() => setHovered(true)}
      onMouseLeave={() => {
        setHovered(false);
        leave({ hovered: false });
      }}
    >
      <button
        ref={button}
        type="button"
        className="ds-help__button"
        aria-label={label}
        aria-describedby={id}
        aria-expanded={pinned}
        onFocus={() => setFocused(true)}
        onBlur={() => {
          setFocused(false);
          setPinned(false);
          leave({ focused: false });
        }}
        onClick={() => {
          setDismissed(false);
          setPinned((current) => !current);
        }}
        onKeyDown={(event) => {
          if (event.key === 'Escape' && open) {
            // 패널·화면의 Esc 동작(상세 닫기 등)까지 번지지 않게 여기서 멈춘다.
            event.stopPropagation();
            setPinned(false);
            setDismissed(true);
          }
        }}
      >
        <Icon name="info" size="sm" />
      </button>
      <span
        ref={tip}
        id={id}
        role="tooltip"
        className={open ? 'ds-help__tip ds-help__tip--open' : 'ds-help__tip'}
        style={position === null ? undefined : { top: position.top, left: position.left }}
      >
        {children}
      </span>
    </span>
  );
}
