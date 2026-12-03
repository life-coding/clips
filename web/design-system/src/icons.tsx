/**
 * 콘솔 아이콘 세트(J6). Lucide(https://lucide.dev, ISC) 아이콘 몇 개의 SVG 모양만 옮겨 왔다.
 * 라이선스 고지는 같은 폴더의 `LICENSE-lucide.txt`에 있다(ISC는 복사본에 고지를 남기라고 요구한다).
 *
 * `lucide-react` 의존성을 들이지 않은 이유: 쓰는 아이콘이 스무 개 남짓이고, J4가 정한 "새 의존성 없음"을
 * 지킬 수 있다. 아이콘을 더 많이 쓰게 되면(단계 2 design-system) 패키지로 바꾼다.
 *
 * 크기·선 두께는 토큰(`--icon-size`, `--icon-size-sm`, `--icon-stroke`)이 정한다 — 메뉴·알림 벨·HelpTip·접기 버튼이
 * 같은 세트, 같은 두께로 보이게. 아이콘은 장식이다(`aria-hidden`). 뜻은 옆 글자나 버튼의 aria-label이 전한다.
 */
import type { ReactElement } from 'react';

/** Lucide 원본의 24×24 격자에 그린 모양. 원본 그대로 옮겼다. */
const SHAPES = {
  activity: [<path key="a" d="M22 12h-4l-3 9L9 3l-3 9H2" />],
  search: [<circle key="a" cx="11" cy="11" r="8" />, <path key="b" d="m21 21-4.3-4.3" />],
  'chart-column': [
    <path key="a" d="M3 3v18h18" />,
    <path key="b" d="M18 17V9" />,
    <path key="c" d="M13 17V5" />,
    <path key="d" d="M8 17v-3" />,
  ],
  inbox: [
    <polyline key="a" points="22 12 16 12 14 15 10 15 8 12 2 12" />,
    <path
      key="b"
      d="M5.45 5.11 2 12v6a2 2 0 0 0 2 2h16a2 2 0 0 0 2-2v-6l-3.45-6.89A2 2 0 0 0 16.76 4H7.24a2 2 0 0 0-1.79 1.11z"
    />,
  ],
  radio: [
    <path key="a" d="M4.9 19.1C1 15.2 1 8.8 4.9 4.9" />,
    <path key="b" d="M7.8 16.2c-2.3-2.3-2.3-6.1 0-8.5" />,
    <circle key="c" cx="12" cy="12" r="2" />,
    <path key="d" d="M16.2 7.8c2.3 2.3 2.3 6.1 0 8.5" />,
    <path key="e" d="M19.1 4.9C23 8.8 23 15.1 19.1 19" />,
  ],
  'list-plus': [
    <path key="a" d="M11 12H3" />,
    <path key="b" d="M16 6H3" />,
    <path key="c" d="M16 18H3" />,
    <path key="d" d="M18 9v6" />,
    <path key="e" d="M21 12h-6" />,
  ],
  bell: [
    <path key="a" d="M6 8a6 6 0 0 1 12 0c0 7 3 9 3 9H3s3-2 3-9" />,
    <path key="b" d="M10.3 21a1.94 1.94 0 0 0 3.4 0" />,
  ],
  info: [<circle key="a" cx="12" cy="12" r="10" />, <path key="b" d="M12 16v-4" />, <path key="c" d="M12 8h.01" />],
  'panel-left-close': [
    <rect key="a" width="18" height="18" x="3" y="3" rx="2" />,
    <path key="b" d="M9 3v18" />,
    <path key="c" d="m16 15-3-3 3-3" />,
  ],
  'panel-left-open': [
    <rect key="a" width="18" height="18" x="3" y="3" rx="2" />,
    <path key="b" d="M9 3v18" />,
    <path key="c" d="m14 9 3 3-3 3" />,
  ],
  maximize: [
    <path key="a" d="M8 3H5a2 2 0 0 0-2 2v3" />,
    <path key="b" d="M21 8V5a2 2 0 0 0-2-2h-3" />,
    <path key="c" d="M3 16v3a2 2 0 0 0 2 2h3" />,
    <path key="d" d="M16 21h3a2 2 0 0 0 2-2v-3" />,
  ],
  minimize: [
    <path key="a" d="M8 3v3a2 2 0 0 1-2 2H3" />,
    <path key="b" d="M21 8h-3a2 2 0 0 1-2-2V3" />,
    <path key="c" d="M3 16h3a2 2 0 0 1 2 2v3" />,
    <path key="d" d="M16 21v-3a2 2 0 0 1 2-2h3" />,
  ],
  sun: [
    <circle key="a" cx="12" cy="12" r="4" />,
    <path key="b" d="M12 2v2" />,
    <path key="c" d="M12 20v2" />,
    <path key="d" d="m4.93 4.93 1.41 1.41" />,
    <path key="e" d="m17.66 17.66 1.41 1.41" />,
    <path key="f" d="M2 12h2" />,
    <path key="g" d="M20 12h2" />,
    <path key="h" d="m6.34 17.66-1.41 1.41" />,
    <path key="i" d="m19.07 4.93-1.41 1.41" />,
  ],
  moon: [<path key="a" d="M12 3a6 6 0 0 0 9 9 9 9 0 1 1-9-9Z" />],
  monitor: [
    <rect key="a" width="20" height="14" x="2" y="3" rx="2" />,
    <line key="b" x1="8" x2="16" y1="21" y2="21" />,
    <line key="c" x1="12" x2="12" y1="17" y2="21" />,
  ],
  user: [<circle key="a" cx="12" cy="8" r="5" />, <path key="b" d="M20 21a8 8 0 0 0-16 0" />],
  clock: [<circle key="a" cx="12" cy="12" r="10" />, <polyline key="b" points="12 6 12 12 16 14" />],
  'arrow-right': [<path key="a" d="M5 12h14" />, <path key="b" d="m12 5 7 7-7 7" />],
  // J5(로그 등록 화면): 되돌아가기·추가·지우기·일시정지·이어 받기. 모양은 Lucide 원본 그대로.
  'arrow-left': [<path key="a" d="m12 19-7-7 7-7" />, <path key="b" d="M19 12H5" />],
  plus: [<path key="a" d="M5 12h14" />, <path key="b" d="M12 5v14" />],
  x: [<path key="a" d="M18 6 6 18" />, <path key="b" d="m6 6 12 12" />],
  pause: [<rect key="a" x="14" y="4" width="4" height="16" rx="1" />, <rect key="b" x="6" y="4" width="4" height="16" rx="1" />],
  play: [<polygon key="a" points="6 3 20 12 6 21 6 3" />],
} satisfies Record<string, readonly ReactElement[]>;

export type IconName = keyof typeof SHAPES;

export interface IconProps {
  readonly name: IconName;
  /** `sm`은 표 안·배지 옆(14px), 기본은 메뉴·도구 버튼(16px). 값은 토큰이 정한다. */
  readonly size?: 'sm' | 'md';
  readonly className?: string;
}

/** 장식 아이콘. 색은 글자색(`currentColor`)을 따른다. */
export function Icon({ name, size = 'md', className }: IconProps) {
  const classes = ['ds-icon', `ds-icon--${size}`];
  if (className !== undefined) classes.push(className);
  return (
    <svg
      className={classes.join(' ')}
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
      focusable="false"
    >
      {SHAPES[name]}
    </svg>
  );
}
