/**
 * 행렬(히트맵) 부품(J14 `matrix`, M-FW6 출발 존 × 도착 존). 칸 색 = 값 크기.
 *
 * 색은 **한 색상, 옅음 → 짙음**(dataviz 순차 규칙): `--series-1`을 표면과 섞는 비율로 5단계. 값 글자를 칸 안에 늘 적는다 —
 * 색만으로 크기를 읽게 두지 않고, 라이트에서 옅은 칸의 대비가 낮아도 숫자가 남는다. 값이 없는 칸(그 조합의 행이 없다)은 비워 둔다.
 * HTML 표로 그려 화면 낭독기가 행·열 머리를 읽는다. 칸 하나가 누를 단추다.
 */
import { formatValue, pickHandlers, VizEmpty, type PickIntent, type ValueUnit } from './shared.tsx';

export interface MatrixAxisItem {
  readonly key: string;
  /** 화면 낭독·말풍선 이름(예 "9시"). */
  readonly label: string;
  /**
   * 머리에 보일 짧은 글자(J18). 없으면 `label`. 빈 글자면 머리를 비운다 — 칸이 좁은 축(요일 × 24시)은 몇 칸마다만 적어 말줄임을 없앤다.
   * 화면 낭독기는 머리 칸의 `aria-label`로 늘 `label`을 읽는다.
   */
  readonly short?: string;
}

export interface HeatMatrixProps {
  readonly xs: readonly MatrixAxisItem[];
  readonly ys: readonly MatrixAxisItem[];
  /** `x 키 + '\u001f' + y 키` → 값. 없으면 빈 칸. */
  readonly values: ReadonlyMap<string, number>;
  readonly unit?: ValueUnit;
  readonly xTitle: string;
  readonly yTitle: string;
  readonly label: string;
  /** `pick`(J16): 어떻게 눌렀는지. */
  readonly onPick?: (xKey: string, yKey: string, pick?: PickIntent) => void;
}

/** 순차 색 단계(섞는 비율 %). 5단계면 이웃 칸을 구분할 만하고 범례가 짧다. */
const STEPS = [18, 34, 52, 72, 92] as const;

export function matrixKey(x: string, y: string): string {
  return `${x}\u001f${y}`;
}

function stepOf(value: number, max: number): number {
  if (max <= 0) return 0;
  return Math.min(STEPS.length - 1, Math.floor((value / max) * STEPS.length));
}

export function HeatMatrix({ xs, ys, values, unit = 'count', xTitle, yTitle, label, onPick }: HeatMatrixProps) {
  if (xs.length === 0 || ys.length === 0) return <VizEmpty />;
  const max = Math.max(0, ...values.values());
  return (
    <div className="ds-viz ds-viz--matrix">
      <table className="ds-viz__matrix" aria-label={label}>
        <thead>
          <tr>
            <th scope="col" className="ds-viz__corner">
              <span>{yTitle}</span> ↓ · <span>{xTitle}</span> →
            </th>
            {xs.map((x) => (
              <th key={x.key} scope="col" title={x.label} aria-label={x.label}>
                {x.short ?? x.label}
              </th>
            ))}
          </tr>
        </thead>
        <tbody>
          {ys.map((y) => (
            <tr key={y.key}>
              <th scope="row" title={y.label}>
                {y.label}
              </th>
              {xs.map((x) => {
                const value = values.get(matrixKey(x.key, y.key));
                if (value === undefined) return <td key={x.key} className="ds-viz__cell ds-viz__cell--empty" />;
                const step = stepOf(value, max);
                const strong = step >= 3;
                return (
                  <td key={x.key} className="ds-viz__cell">
                    <button
                      type="button"
                      className={strong ? 'ds-viz__cellbutton ds-viz__cellbutton--strong' : 'ds-viz__cellbutton'}
                      style={{ background: `color-mix(in srgb, var(--series-1) ${STEPS[step]}%, var(--surface-1))` }}
                      aria-label={`${y.label} → ${x.label}: ${formatValue(value, unit)}`}
                      title={`${y.label} → ${x.label}: ${formatValue(value, unit)}`}
                      disabled={onPick === undefined}
                      {...pickHandlers(onPick === undefined ? undefined : (pick) => onPick(x.key, y.key, pick), false)}
                    >
                      {formatValue(value, unit)}
                    </button>
                  </td>
                );
              })}
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}
