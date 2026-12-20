/**
 * 막대(분포) 부품(J14 `bar`: M-DD3 공격 유형, M-DD4 존별, 위험도 분포). 범주마다 막대 하나, `series`가 있으면 조각으로 쌓는다.
 *
 * HTML로 그린다: 범주 이름이 길고(공격명) 장비가 보낸 문자열이라 글자로만 넣어야 하며(SC-N5), 범주 행 하나가 곧 누를 단추다.
 * 범주 순서는 부르는 쪽이 정한다(값 큰 순 또는 사전 순서 — `order: dictionary`, 위험도 낮음→높음 고정).
 * 값 글자는 막대 끝 바깥에 본문 잉크로 적는다(색 글자를 쓰지 않는다).
 */
import { ChartLegend, formatValue, pickFromPointer, pickHandlers, VizEmpty, type LegendItem, type PickIntent, type ValueUnit } from './shared.tsx';

export interface BarCategory {
  readonly key: string;
  readonly label: string;
  /** 조각 값. `series`와 같은 순서·길이. 값이 없으면 `null`. */
  readonly values: readonly (number | null)[];
}

export interface BarSeries {
  readonly key: string;
  readonly label: string;
  readonly color: string;
  /** 앞 계열과 같은 색을 나눠 쓴다 — 옅게 그린다(TimeSeries `muted`와 같은 뜻). */
  readonly muted?: boolean;
}

export interface CategoryBarChartProps {
  readonly categories: readonly BarCategory[];
  readonly series: readonly BarSeries[];
  readonly unit?: ValueUnit;
  readonly orientation?: 'horizontal' | 'vertical';
  readonly label: string;
  /** `pick`(J16): 어떻게 눌렀는지(그냥·Ctrl·오른쪽·키). 옛 부르는 쪽은 무시한다. */
  readonly onPick?: (categoryKey: string, seriesKey: string | null, pick?: PickIntent) => void;
}

function total(values: readonly (number | null)[]): number {
  return values.reduce<number>((sum, value) => sum + (value !== null && value > 0 ? value : 0), 0);
}

export function CategoryBarChart({ categories, series, unit = 'count', orientation = 'horizontal', label, onPick }: CategoryBarChartProps) {
  if (categories.length === 0) return <VizEmpty />;
  const max = Math.max(1, ...categories.map((category) => total(category.values)));
  const legend: LegendItem[] = series.map((s) => ({ key: s.key, label: s.label, color: s.color, ...(s.muted === true ? { muted: true } : {}) }));
  const vertical = orientation === 'vertical';

  return (
    <div className={`ds-viz ds-viz--bars${vertical ? ' ds-viz--vbars' : ''}`}>
      <ul className="ds-viz__barlist" aria-label={label}>
        {categories.map((category) => {
          const sum = total(category.values);
          const parts = series
            .map((s, at) => ({ s, value: category.values[at] ?? null }))
            .filter((part) => part.value !== null && part.value > 0);
          const name = `${category.label}: ${formatValue(sum, unit)}${
            series.length > 1 ? ` (${parts.map((part) => `${part.s.label} ${formatValue(part.value, unit)}`).join(', ')})` : ''
          }`;
          return (
            <li key={category.key} className="ds-viz__barrow">
              <button
                type="button"
                className="ds-viz__barbutton"
                aria-label={name}
                title={name}
                disabled={onPick === undefined}
                {...pickHandlers(onPick === undefined ? undefined : (pick) => onPick(category.key, null, pick), false)}
              >
                <span className="ds-viz__barlabel">{category.label}</span>
                <span className="ds-viz__bartrack">
                  <span className="ds-viz__barfill" style={vertical ? { height: `${(sum / max) * 100}%` } : { width: `${(sum / max) * 100}%` }}>
                    {parts.map((part) => (
                      <span
                        key={part.s.key}
                        className={part.s.muted === true ? 'ds-viz__barseg ds-viz__barseg--muted' : 'ds-viz__barseg'}
                        style={{ background: part.s.color, flexGrow: part.value ?? 0 }}
                        onClick={
                          onPick === undefined || series.length < 2
                            ? undefined
                            : (event) => {
                                // 조각을 누르면 그 계열까지 넘긴다(범주 + 계열 조건).
                                event.stopPropagation();
                                onPick(category.key, part.s.key, pickFromPointer(event));
                              }
                        }
                        onContextMenu={
                          onPick === undefined || series.length < 2
                            ? undefined
                            : (event) => {
                                event.preventDefault();
                                event.stopPropagation();
                                onPick(category.key, part.s.key, pickFromPointer(event, true));
                              }
                        }
                      />
                    ))}
                  </span>
                </span>
                <span className="ds-viz__barvalue">{formatValue(sum, unit)}</span>
              </button>
            </li>
          );
        })}
      </ul>
      <ChartLegend items={legend} />
    </div>
  );
}
