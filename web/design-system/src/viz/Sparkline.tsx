/**
 * 작은 추이(J15, docs/ui/security-boards-design.md §6·§9, README §4.22 `spark`·§4.26 `row_trend`): 축·눈금 없는 선 하나, 마지막 점만.
 * 숫자 타일 아래(폭 전체, 높이 24px)와 순위 표 "추이" 칸(96×20px)에 쓴다. 값이 모두 없으면 그리지 않는다(빈 칸 — 0선이 아니다).
 * 평소 범위(`band`)가 있으면 옅은 띠를 뒤에 깐다.
 */
export interface SparklineProps {
  readonly values: readonly (number | null)[];
  readonly width?: number;
  readonly height?: number;
  /** 화면 낭독기 문구(예 "추이: 최근 값 12"). */
  readonly label: string;
  readonly band?: { readonly low: number; readonly high: number } | null;
}

export function Sparkline({ values, width = 96, height = 20, label, band = null }: SparklineProps) {
  const known = values.filter((value): value is number => value !== null && Number.isFinite(value));
  if (known.length === 0) return null;
  const max = Math.max(...known, band?.high ?? 0, 1e-9);
  const pad = 2;
  const x = (at: number): number => pad + (values.length <= 1 ? 0 : (at / (values.length - 1)) * (width - pad * 2));
  const y = (value: number): number => height - pad - (value / max) * (height - pad * 2);
  const points: string[] = [];
  values.forEach((value, at) => {
    if (value !== null && Number.isFinite(value)) points.push(`${x(at).toFixed(1)},${y(value).toFixed(1)}`);
  });
  let lastAt = values.length - 1;
  while (lastAt >= 0 && (values[lastAt] === null || values[lastAt] === undefined)) lastAt -= 1;
  const last = values[lastAt];
  return (
    <svg className="ds-spark" width={width} height={height} role="img" aria-label={label}>
      {band !== null && <rect className="ds-spark__band" x={0} width={width} y={y(band.high)} height={Math.max(1, y(band.low) - y(band.high))} />}
      <path className="ds-spark__line" d={`M${points.join('L')}`} />
      {last !== null && last !== undefined && <circle className="ds-spark__dot" cx={x(lastAt)} cy={y(last)} r={2} />}
    </svg>
  );
}
