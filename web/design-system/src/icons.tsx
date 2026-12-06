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
  // J8(Discover 방식 조각): 기간 고르기·새로 고침·펼침 화살표·열·정렬·표시·문서 펼치기·필터·탭. 모양은 Lucide 원본 그대로.
  calendar: [
    <path key="a" d="M8 2v4" />,
    <path key="b" d="M16 2v4" />,
    <rect key="c" width="18" height="18" x="3" y="4" rx="2" />,
    <path key="d" d="M3 10h18" />,
  ],
  'refresh-cw': [
    <path key="a" d="M3 12a9 9 0 0 1 9-9 9.75 9.75 0 0 1 6.74 2.74L21 8" />,
    <path key="b" d="M21 3v5h-5" />,
    <path key="c" d="M21 12a9 9 0 0 1-9 9 9.75 9.75 0 0 1-6.74-2.74L3 16" />,
    <path key="d" d="M8 16H3v5" />,
  ],
  'chevron-down': [<path key="a" d="m6 9 6 6 6-6" />],
  'chevron-up': [<path key="a" d="m18 15-6-6-6 6" />],
  'chevron-left': [<path key="a" d="m15 18-6-6 6-6" />],
  'chevron-right': [<path key="a" d="m9 18 6-6-6-6" />],
  'columns-3': [
    <rect key="a" width="18" height="18" x="3" y="3" rx="2" />,
    <path key="b" d="M9 3v18" />,
    <path key="c" d="M15 3v18" />,
  ],
  'arrow-up-down': [
    <path key="a" d="m21 16-4 4-4-4" />,
    <path key="b" d="M17 20V4" />,
    <path key="c" d="m3 8 4-4 4 4" />,
    <path key="d" d="M7 4v16" />,
  ],
  'arrow-up': [<path key="a" d="m5 12 7-7 7 7" />, <path key="b" d="M12 19V5" />],
  'arrow-down': [<path key="a" d="M12 5v14" />, <path key="b" d="m19 12-7 7-7-7" />],
  'settings-2': [
    <path key="a" d="M20 7h-9" />,
    <path key="b" d="M14 17H5" />,
    <circle key="c" cx="17" cy="17" r="3" />,
    <circle key="d" cx="7" cy="7" r="3" />,
  ],
  'maximize-2': [
    <polyline key="a" points="15 3 21 3 21 9" />,
    <polyline key="b" points="9 21 3 21 3 15" />,
    <line key="c" x1="21" x2="14" y1="3" y2="10" />,
    <line key="d" x1="3" x2="10" y1="21" y2="14" />,
  ],
  filter: [<polygon key="a" points="22 3 2 3 10 12.46 10 19 14 21 14 12.46 22 3" />],
  minus: [<path key="a" d="M5 12h14" />],
  'trash-2': [
    <path key="a" d="M3 6h18" />,
    <path key="b" d="M19 6v14c0 1-1 2-2 2H7c-1 0-2-1-2-2V6" />,
    <path key="c" d="M8 6V4c0-1 1-2 2-2h4c1 0 2 1 2 2v2" />,
    <line key="d" x1="10" x2="10" y1="11" y2="17" />,
    <line key="e" x1="14" x2="14" y1="11" y2="17" />,
  ],
  braces: [
    <path key="a" d="M8 3H7a2 2 0 0 0-2 2v5a2 2 0 0 1-2 2 2 2 0 0 1 2 2v5c0 1.1.9 2 2 2h1" />,
    <path key="b" d="M16 21h1a2 2 0 0 0 2-2v-5c0-1.1.9-2 2-2a2 2 0 0 1-2-2V5a2 2 0 0 0-2-2h-1" />,
  ],
  table: [
    <path key="a" d="M12 3v18" />,
    <rect key="b" width="18" height="18" x="3" y="3" rx="2" />,
    <path key="c" d="M3 9h18" />,
    <path key="d" d="M3 15h18" />,
  ],
  database: [
    <ellipse key="a" cx="12" cy="5" rx="9" ry="3" />,
    <path key="b" d="M3 5V19A9 3 0 0 0 21 19V5" />,
    <path key="c" d="M3 12A9 3 0 0 0 21 12" />,
  ],
  'folder-open': [
    <path
      key="a"
      d="m6 14 1.5-2.9A2 2 0 0 1 9.24 10H20a2 2 0 0 1 1.94 2.5l-1.54 6a2 2 0 0 1-1.95 1.5H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h3.9a2 2 0 0 1 1.69.9l.81 1.2a2 2 0 0 0 1.67.9H18a2 2 0 0 1 2 2v2"
    />,
  ],
  eye: [
    <path key="a" d="M2 12s3-7 10-7 10 7 10 7-3 7-10 7-10-7-10-7Z" />,
    <circle key="b" cx="12" cy="12" r="3" />,
  ],
  'eye-off': [
    <path key="a" d="M9.88 9.88a3 3 0 1 0 4.24 4.24" />,
    <path key="b" d="M10.73 5.08A10.43 10.43 0 0 1 12 5c7 0 10 7 10 7a13.16 13.16 0 0 1-1.67 2.68" />,
    <path key="c" d="M6.61 6.61A13.526 13.526 0 0 0 2 12s3 7 10 7a9.74 9.74 0 0 0 5.39-1.61" />,
    <line key="d" x1="2" x2="22" y1="2" y2="22" />,
  ],
  server: [
    <rect key="a" width="20" height="8" x="2" y="2" rx="2" ry="2" />,
    <rect key="b" width="20" height="8" x="2" y="14" rx="2" ry="2" />,
    <line key="c" x1="6" x2="6.01" y1="6" y2="6" />,
    <line key="d" x1="6" x2="6.01" y1="18" y2="18" />,
  ],
  'triangle-alert': [
    <path key="a" d="m21.73 18-8-14a2 2 0 0 0-3.48 0l-8 14A2 2 0 0 0 4 21h16a2 2 0 0 0 1.73-3" />,
    <path key="b" d="M12 9v4" />,
    <path key="c" d="M12 17h.01" />,
  ],
  ellipsis: [
    <circle key="a" cx="12" cy="12" r="1" />,
    <circle key="b" cx="19" cy="12" r="1" />,
    <circle key="c" cx="5" cy="12" r="1" />,
  ],
  // J8 검색 탭: 실행 중 표시·복제·이름 바꾸기.
  'loader-circle': [<path key="a" d="M21 12a9 9 0 1 1-6.219-8.56" />],
  copy: [
    <rect key="a" width="14" height="14" x="8" y="8" rx="2" ry="2" />,
    <path key="b" d="M4 16c-1.1 0-2-.9-2-2V4c0-1.1.9-2 2-2h10c1.1 0 2 .9 2 2" />,
  ],
  pencil: [
    <path
      key="a"
      d="M21.174 6.812a1 1 0 0 0-3.986-3.987L3.842 16.174a2 2 0 0 0-.5.83l-1.321 4.352a.5.5 0 0 0 .623.622l4.353-1.32a2 2 0 0 0 .83-.497z"
    />,
    <path key="b" d="m15 5 4 4" />,
  ],
  // J10 좌측 메뉴 접기·펼치기(≡).
  menu: [
    <line key="a" x1="4" x2="20" y1="12" y2="12" />,
    <line key="b" x1="4" x2="20" y1="6" y2="6" />,
    <line key="c" x1="4" x2="20" y1="18" y2="18" />,
  ],
  // J10 대메뉴 6개·System 화면·바깥 도구·테스트 로그.
  'layout-dashboard': [
    <rect key="a" width="7" height="9" x="3" y="3" rx="1" />,
    <rect key="b" width="7" height="5" x="14" y="3" rx="1" />,
    <rect key="c" width="7" height="9" x="14" y="12" rx="1" />,
    <rect key="d" width="7" height="5" x="3" y="16" rx="1" />,
  ],
  'file-text': [
    <path key="a" d="M15 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V7Z" />,
    <path key="b" d="M14 2v4a2 2 0 0 0 2 2h4" />,
    <path key="c" d="M10 9H8" />,
    <path key="d" d="M16 13H8" />,
    <path key="e" d="M16 17H8" />,
  ],
  settings: [
    <path
      key="a"
      d="M12.22 2h-.44a2 2 0 0 0-2 2v.18a2 2 0 0 1-1 1.73l-.43.25a2 2 0 0 1-2 0l-.15-.08a2 2 0 0 0-2.73.73l-.22.38a2 2 0 0 0 .73 2.73l.15.1a2 2 0 0 1 1 1.72v.51a2 2 0 0 1-1 1.74l-.15.09a2 2 0 0 0-.73 2.73l.22.38a2 2 0 0 0 2.73.73l.15-.08a2 2 0 0 1 2 0l.43.25a2 2 0 0 1 1 1.73V20a2 2 0 0 0 2 2h.44a2 2 0 0 0 2-2v-.18a2 2 0 0 1 1-1.73l.43-.25a2 2 0 0 1 2 0l.15.08a2 2 0 0 0 2.73-.73l.22-.39a2 2 0 0 0-.73-2.73l-.15-.08a2 2 0 0 1-1-1.74v-.5a2 2 0 0 1 1-1.74l.15-.09a2 2 0 0 0 .73-2.73l-.22-.38a2 2 0 0 0-2.73-.73l-.15.08a2 2 0 0 1-2 0l-.43-.25a2 2 0 0 1-1-1.73V4a2 2 0 0 0-2-2z"
    />,
    <circle key="b" cx="12" cy="12" r="3" />,
  ],
  shield: [
    <path
      key="a"
      d="M20 13c0 5-3.5 7.5-7.66 8.95a1 1 0 0 1-.67-.01C7.5 20.5 4 18 4 13V6a1 1 0 0 1 1-1c2 0 4.5-1.2 6.24-2.72a1.17 1.17 0 0 1 1.52 0C14.51 3.81 17 5 19 5a1 1 0 0 1 1 1z"
    />,
  ],
  gauge: [<path key="a" d="m12 14 4-4" />, <path key="b" d="M3.34 19a10 10 0 1 1 17.32 0" />],
  'hard-drive': [
    <line key="a" x1="22" x2="2" y1="12" y2="12" />,
    <path
      key="b"
      d="M5.45 5.11 2 12v6a2 2 0 0 0 2 2h16a2 2 0 0 0 2-2v-6l-3.45-6.89A2 2 0 0 0 16.76 4H7.24a2 2 0 0 0-1.79 1.11z"
    />,
    <line key="c" x1="6" x2="6.01" y1="16" y2="16" />,
    <line key="d" x1="10" x2="10.01" y1="16" y2="16" />,
  ],
  'heart-pulse': [
    <path
      key="a"
      d="M19 14c1.49-1.46 3-3.21 3-5.5A5.5 5.5 0 0 0 16.5 3c-1.76 0-3 .5-4.5 2-1.5-1.5-2.74-2-4.5-2A5.5 5.5 0 0 0 2 8.5c0 2.3 1.5 4.05 3 5.5l7 7Z"
    />,
    <path key="b" d="M3.22 12H9.5l.5-1 2 4.5 2-7 1.5 3.5h5.27" />,
  ],
  wrench: [
    <path
      key="a"
      d="M14.7 6.3a1 1 0 0 0 0 1.4l1.6 1.6a1 1 0 0 0 1.4 0l3.77-3.77a6 6 0 0 1-7.94 7.94l-6.91 6.91a2.12 2.12 0 0 1-3-3l6.91-6.91a6 6 0 0 1 7.94-7.94l-3.76 3.76z"
    />,
  ],
  'external-link': [
    <path key="a" d="M15 3h6v6" />,
    <path key="b" d="M10 14 21 3" />,
    <path key="c" d="M18 13v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h3" />,
  ],
  send: [
    <path
      key="a"
      d="M14.536 21.686a.5.5 0 0 0 .937-.024l6.5-19a.496.496 0 0 0-.635-.635l-19 6.5a.5.5 0 0 0-.024.937l7.93 3.18a2 2 0 0 1 1.112 1.11z"
    />,
    <path key="b" d="m21.854 2.147-10.94 10.939" />,
  ],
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
