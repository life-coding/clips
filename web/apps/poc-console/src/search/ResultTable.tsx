/**
 * 결과 표와 상세 패널 (docs/ui/search.md §3.7).
 *
 * - 컬럼은 범위 프리셋의 `default_columns`(사용자가 바꾸면 그 목록). `severity`·`action`은 배지, 코드값은 라벨.
 * - 행을 누르면 오른쪽 상세 패널: 공통 → 카테고리 → 장비 고유 → 원본(raw). 필드마다 포함·제외 칩을 더한다.
 *   피벗·앞뒤 문서는 단계 2다.
 * - 셀 값은 적대적 입력이다. `FieldValue`가 다듬은 글자만 넣는다.
 */
import type { FieldDescriptor, LogRow } from '@web/api-client';
import { Button, sanitizeCell } from '@web/design-system';
import { severityTone, type DictionaryMap } from './catalog.ts';
import { FieldValue } from './FieldValue.tsx';
import type { ChipValue } from './query.ts';

export interface ResultTableProps {
  readonly rows: readonly LogRow[];
  readonly columns: readonly string[];
  readonly fieldsByName: ReadonlyMap<string, FieldDescriptor>;
  readonly dictionaries: DictionaryMap;
  /** 고른 행의 위치. */
  readonly selected: number | null;
  readonly onSelect: (index: number | null) => void;
}

/**
 * 행 클래스. severity가 있으면 왼쪽 색 띠(§3.7)를 단다 — 칸 안의 배지와 같은 색 규칙(severityTone)이고,
 * 배지가 기호·라벨을 함께 그리므로 색만으로 뜻을 전하지 않는다. 결과 열에 severity가 없어도 띠는 보인다.
 */
export function resultRowClass(severity: unknown, selected: boolean): string | undefined {
  const classes: string[] = [];
  if (severity !== undefined && severity !== null) classes.push(`search-results__row--sev-${severityTone(severity)}`);
  if (selected) classes.push('search-results__row--selected');
  return classes.length === 0 ? undefined : classes.join(' ');
}

export function ResultTable({
  rows,
  columns,
  fieldsByName,
  dictionaries,
  selected,
  onSelect,
}: ResultTableProps) {
  return (
    <div className="ds-table-wrap">
      <table className="ds-table search-results">
        <thead>
          <tr>
            {columns.map((name) => (
              <th key={name} scope="col" title={fieldsByName.get(name)?.description ?? undefined}>
                {name}
              </th>
            ))}
          </tr>
        </thead>
        <tbody>
          {rows.map((row, index) => (
            <tr
              // 행 식별자가 명세에 없다. 같은 페이지 안에서는 순서가 안정적이다.
              key={index}
              className={resultRowClass(row.fields['severity'], index === selected)}
              aria-selected={index === selected}
              tabIndex={0}
              onClick={() => onSelect(index === selected ? null : index)}
              onKeyDown={(event) => {
                if (event.key === 'Enter' || event.key === ' ') {
                  event.preventDefault();
                  onSelect(index === selected ? null : index);
                }
              }}
            >
              {columns.map((name) => (
                <td key={name}>
                  <FieldValue
                    name={name}
                    field={fieldsByName.get(name)}
                    value={row.fields[name]}
                    dictionaries={dictionaries}
                  />
                </td>
              ))}
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

export interface DetailPanelProps {
  readonly row: LogRow;
  readonly fieldsByName: ReadonlyMap<string, FieldDescriptor>;
  readonly dictionaries: DictionaryMap;
  readonly onAdd: (field: string, value: ChipValue, exclude: boolean) => void;
  readonly onClose: () => void;
}

type Tier = 'common' | 'category' | 'device';

const TIER_TITLES: Readonly<Record<Tier, string>> = {
  common: '공통',
  category: '카테고리',
  device: '장비 고유',
};

const TIER_ORDER: readonly Tier[] = ['common', 'category', 'device'];

function chipValue(value: unknown): ChipValue | undefined {
  if (value === null || typeof value === 'string' || typeof value === 'number' || typeof value === 'boolean') {
    return value;
  }
  // 목록·객체 값은 칩 하나로 적을 수 없다. 버튼을 두지 않는다.
  return undefined;
}

/**
 * 필드 이름의 계층. 필드 목록에 없는 이름(레지스트리보다 새 장비 칸)은 장비 고유로 본다 —
 * 공통·카테고리 필드는 스키마가 정하므로 목록에 반드시 있다.
 */
function tierOf(name: string, fieldsByName: ReadonlyMap<string, FieldDescriptor>): Tier {
  return fieldsByName.get(name)?.tier ?? 'device';
}

export function DetailPanel({ row, fieldsByName, dictionaries, onAdd, onClose }: DetailPanelProps) {
  const names = Object.keys(row.fields).sort();
  return (
    <aside className="search-detail" aria-label="로그 상세">
      <div className="search-popover__head">
        <strong>로그 상세</strong>
        <Button variant="secondary" onClick={onClose}>
          닫기
        </Button>
      </div>
      {TIER_ORDER.map((tier) => {
        const inTier = names.filter((name) => tierOf(name, fieldsByName) === tier);
        if (inTier.length === 0) return null;
        return (
          <section key={tier}>
            <h3 className="search-detail__title">{TIER_TITLES[tier]}</h3>
            <dl className="search-detail__list">
              {inTier.map((name) => {
                const value = row.fields[name];
                const chip = chipValue(value);
                const field = fieldsByName.get(name);
                return (
                  <div key={name} className="search-detail__item">
                    <dt title={sanitizeCell(field?.description ?? '') ?? undefined}>{sanitizeCell(name)}</dt>
                    <dd>
                      <FieldValue name={name} field={field} value={value} dictionaries={dictionaries} />
                      {chip !== undefined && (
                        <span className="search-detail__actions">
                          <button
                            type="button"
                            className="search-iconbutton"
                            aria-label={`${name} 값 포함`}
                            onClick={() => onAdd(name, chip, false)}
                          >
                            +
                          </button>
                          <button
                            type="button"
                            className="search-iconbutton"
                            aria-label={`${name} 값 제외`}
                            onClick={() => onAdd(name, chip, true)}
                          >
                            −
                          </button>
                        </span>
                      )}
                    </dd>
                  </div>
                );
              })}
            </dl>
          </section>
        );
      })}
      <section>
        <h3 className="search-detail__title">원본 (raw)</h3>
        {row.raw == null ? (
          <p className="ds-card__hint">저장소가 원본을 보관하지 않는다 (raw = null). 원본은 Journal·아카이브에 있다.</p>
        ) : (
          // 원본은 한 줄 로그라도 제어문자가 섞일 수 있다. 다듬은 글자로만 보인다.
          <pre className="search-detail__raw">{sanitizeCell(row.raw)}</pre>
        )}
      </section>
    </aside>
  );
}
