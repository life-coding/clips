/**
 * 작은 추이선(J7). 텔레메트리 줄의 숫자 옆에 최근 흐름을 붙인다.
 *
 * - SVG라 색·두께·채움을 콘셉트 CSS가 정한다(`.v2-spark__line`·`__area`). uPlot(캔버스)과 달리 콘셉트를
 *   바꿔도 다시 만들 필요가 없다.
 * - `null`은 "값을 모른다"다. 0으로 잇지 않고 선을 끊는다(api-client/history.ts와 같은 규칙).
 * - 장식이다(`aria-hidden`). 값은 옆의 숫자가 글로 알린다.
 */
export interface SparklineProps {
  readonly values: readonly (number | null)[];
  readonly width?: number;
  readonly height?: number;
}

/** 값이 하나도 없으면 빈 배열. 값이 모두 같으면 아래쪽 1/4 높이의 수평선이 되게 범위를 벌린다(면 채움이 칸을 덮지 않게). */
export function sparkSegments(values: readonly (number | null)[], width: number, height: number): readonly string[] {
  const known = values.filter((value): value is number => value !== null && Number.isFinite(value));
  if (known.length === 0) return [];
  let min = Math.min(...known);
  let max = Math.max(...known);
  if (min === max) {
    min -= 1;
    max += 3;
  }
  const step = values.length > 1 ? width / (values.length - 1) : 0;
  const segments: string[] = [];
  let points: string[] = [];
  values.forEach((value, index) => {
    if (value === null || !Number.isFinite(value)) {
      if (points.length > 0) segments.push(points.join(' '));
      points = [];
      return;
    }
    const x = index * step;
    // 위아래 1px 여유: 선 두께가 잘리지 않게.
    const y = 1 + (height - 2) * (1 - (value - min) / (max - min));
    points.push(`${x.toFixed(1)},${y.toFixed(1)}`);
  });
  if (points.length > 0) segments.push(points.join(' '));
  return segments;
}

export function Sparkline({ values, width = 96, height = 22 }: SparklineProps) {
  const segments = sparkSegments(values, width, height);
  return (
    <svg className="v2-spark" viewBox={`0 0 ${width} ${height}`} width={width} height={height} aria-hidden="true" focusable="false">
      {segments.map((segment) => {
        const pts = segment.split(' ');
        const first = pts[0]?.split(',')[0] ?? '0';
        const last = pts.at(-1)?.split(',')[0] ?? '0';
        return (
          <g key={segment}>
            <path className="v2-spark__area" d={`M${first},${height} L${pts.join(' L')} L${last},${height} Z`} />
            <polyline className="v2-spark__line" points={segment} />
          </g>
        );
      })}
      {segments.length === 0 && <line className="v2-spark__none" x1="0" x2={width} y1={height / 2} y2={height / 2} />}
    </svg>
  );
}
