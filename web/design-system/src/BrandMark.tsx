/**
 * 제품 표지(J12): 메인 파란색 둥근 정사각형 위의 흰 "T". 직접 그린 모양이다(타사 로고를 쓰지 않는다).
 *
 * T는 두 조각이다 — 가로 막대(왼쪽 끝은 왼쪽 아래로 기운 사선, 오른쪽 끝은 둥근 마감)와, 그 아래 작은 틈을 두고 떨어진
 * 양 끝이 둥근 세로 기둥(가로 막대 가운데보다 조금 오른쪽). 32×32 격자에 그렸고 파비콘(`apps/poc-console/public/favicon.svg`)도
 * 같은 좌표를 쓴다 — 16px에서도 막대 두께가 2px 넘게 남아 뭉개지지 않는다.
 *
 * 색은 토큰(`--brand`, `--brand-contrast`)이 아니라 고정값이다: 표지는 테마와 상관없이 같은 모양·색이어야 한다(사용자 요청).
 */

/** 표지 바탕(J12 메인 파란색, 참고 화면에서 뽑은 #4673d2). 파비콘 SVG와 같은 값이다. */
export const BRAND_MARK_BLUE = '#4673d2';

export interface BrandMarkProps {
  /** 한 변의 크기(px). 기본 28. */
  readonly size?: number;
  readonly className?: string;
  /** 보조 기술용 이름. 없으면 장식으로 숨긴다(옆에 제품명 글자가 있을 때). */
  readonly label?: string;
}

/** 가로 막대: 왼쪽 위 (10,9) → 오른쪽 둥근 끝(반지름 2.4) → 왼쪽 아래 (7.4,13.8)로 사선. */
const BAR = 'M10 9H22.2A2.4 2.4 0 0 1 22.2 13.8H7.4Z';

export function BrandMark({ size = 28, className, label }: BrandMarkProps) {
  return (
    <svg
      className={className}
      width={size}
      height={size}
      viewBox="0 0 32 32"
      role={label === undefined ? undefined : 'img'}
      aria-label={label}
      aria-hidden={label === undefined ? 'true' : undefined}
      focusable="false"
    >
      <rect width="32" height="32" rx="7" fill={BRAND_MARK_BLUE} />
      <path d={BAR} fill="#ffffff" />
      {/* 세로 기둥: 막대 아래 1.8 틈, 막대 가운데(14.8)보다 오른쪽(17). */}
      <rect x="14.8" y="15.6" width="4.4" height="9.4" rx="2.2" fill="#ffffff" />
    </svg>
  );
}
