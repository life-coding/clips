/**
 * 문서 표와 문서 플라이아웃 (docs/ui/search.md §3.7, J8 Discover 방식).
 *
 * 표(`DataTable` — 다른 목록 표와 같은 머리·메뉴·너비 조절, 2026-12-29):
 * - 열은 범위 프리셋의 `default_columns`(사용자가 바꾸면 그 목록). `severity`·`action`은 배지, 코드값은 라벨.
 * - 행을 누르면(또는 Enter) 오른쪽 플라이아웃을 연다. 연 채로 ↑↓를 누르면 다음 문서로 옮긴다.
 * - 열 머리를 누르면 정렬(서버 `sort`), `⋮`는 열 메뉴: 정렬 · 옮기기 · 왼쪽 고정 · 열 보이기. 머리 오른쪽 가장자리를 끌면 너비.
 * - 행 밀도(촘촘·보통·넓게)는 표 클래스가 정한다.
 *
 * 플라이아웃: 표·JSON 두 탭. 표 탭은 공통 → 카테고리 → 장비 고유 → 원본(raw) 순서이고, 필드마다 포함·제외 필터와 열 넣기·빼기가 있다.
 * 앞뒤 문서로 옮겨 다닌다(받은 페이지 안).
 *
 * 셀 값은 적대적 입력이다. `FieldValue`가 다듬은 글자만 넣는다. JSON 탭도 글자 노드다(해석하지 않는다).
 */
import { useEffect, useMemo, useState } from 'react';
import { formatDateTime, type FieldDescriptor, type LogRow } from '@web/api-client';
import { Button, DataTable, Flyout, Icon, Tabs, sanitizeCell, type TableColumn, type TableControl, type TableRow, type TableSort } from '@web/design-system';
import { severityTone, type DictionaryMap } from './catalog.ts';
import { FieldValue } from './FieldValue.tsx';
import type { ChipValue } from './query.ts';
import type { SortChoice } from './state.ts';
import type { Density } from './tabs.ts';

/** 행 밀도. 표 클래스로만 바뀐다(데이터는 같다). 탭마다 따로 기억한다(tabs.ts). */
export type { Density };

export const DENSITY_LABELS: Readonly<Record<Density, string>> = {
  compact: '촘촘',
  normal: '보통',
  expanded: '넓게',
};

export interface ResultTableProps {
  readonly rows: readonly LogRow[];
  readonly columns: readonly string[];
  readonly fieldsByName: ReadonlyMap<string, FieldDescriptor>;
  readonly dictionaries: DictionaryMap;
  /** 고른 행의 위치. */
  readonly selected: number | null;
  readonly onSelect: (index: number | null) => void;
  readonly density: Density;
  readonly sort: SortChoice | null;
  /** 정렬을 바꾼다. `null`이면 서버 기본(최신순). 예제 IR처럼 정렬을 바꿀 수 없으면 주지 않는다. */
  readonly onSort?: (sort: SortChoice | null) => void;
  readonly onMoveColumn: (name: string, delta: -1 | 1) => void;
  readonly onRemoveColumn: (name: string) => void;
  /** 머리를 끌어 옮긴 뒤의 열 순서. 없으면 끌어 옮기기를 두지 않는다(메뉴의 ←→는 남는다). */
  readonly onReorderColumns?: (next: readonly string[]) => void;
  /** 열 메뉴의 "기본값": 고른 열을 범위 프리셋의 기본 열로 되돌린다. */
  readonly onResetColumns?: () => void;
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

/** 열 너비·고정은 탭과 무관하게 이 브라우저에 남긴다(다른 표와 같은 자리 — `clips.table.<열쇠>`). 열 순서·고른 열은 검색 상태가 들고 있다. */
const LAYOUT_KEY = 'clips.table.search-results';
/** 저장값은 사람이 고칠 수 있는 바깥 입력이다 — 이 범위 밖의 너비는 버린다(useTableColumns와 같은 범위). */
const WIDTH_MIN = 40;
const WIDTH_MAX = 2000;
/** 필드 이름 길이 상한. 저장값의 열쇠도 바깥 입력이라 지나치게 긴 것은 버린다. */
const FIELD_NAME_MAX = 256;

interface Layout {
  readonly widths: Readonly<Record<string, number>>;
  readonly pinned: readonly string[];
}

function readLayout(): Layout {
  try {
    const raw: unknown = JSON.parse(globalThis.localStorage?.getItem(LAYOUT_KEY) ?? '{}');
    if (typeof raw !== 'object' || raw === null) return { widths: {}, pinned: [] };
    const record = raw as { readonly widths?: unknown; readonly pinned?: unknown };
    const widths: Record<string, number> = {};
    if (typeof record.widths === 'object' && record.widths !== null) {
      for (const [key, width] of Object.entries(record.widths)) {
        if (key.length <= FIELD_NAME_MAX && typeof width === 'number' && Number.isFinite(width) && width >= WIDTH_MIN && width <= WIDTH_MAX) widths[key] = width;
      }
    }
    const pinned = Array.isArray(record.pinned) ? record.pinned.filter((key): key is string => typeof key === 'string' && key.length <= FIELD_NAME_MAX) : [];
    return { widths, pinned };
  } catch {
    // 저장값이 깨졌어도 표는 떠야 한다.
    return { widths: {}, pinned: [] };
  }
}

/** 열 너비·왼쪽 고정. 순서·보이기는 검색 상태(왼쪽 필드 목록과 한 상태)라 여기서 들지 않는다. */
function useLayout(): { readonly layout: Layout; readonly setLayout: (next: (current: Layout) => Layout) => void } {
  const [layout, setState] = useState<Layout>(readLayout);
  useEffect(() => {
    try {
      globalThis.localStorage?.setItem(LAYOUT_KEY, JSON.stringify(layout));
    } catch {
      // 사생활 모드 등으로 저장이 막혀도 표는 그대로 돈다.
    }
  }, [layout]);
  return { layout, setLayout: setState };
}

const NOOP = (): void => undefined;
const NO_HIDDEN: ReadonlySet<string> = new Set();
const NO_FILTERS = {};

/**
 * 검색 결과 표. 다른 목록 표와 같은 `DataTable`이다 — 열 머리 `⋮` 메뉴(정렬 · 옮기기 · 고정 · 열 보이기), 머리 끌어 옮기기, 열 너비 끌어 조절,
 * 정렬 표시(정렬 중인 열에만 ▲▼)가 같다. 다른 점(docs/ui/list-screen.md "검색 결과 표"):
 * - **열은 왼쪽 필드 목록과 한 상태다.** 표에서 열을 끄면(열 보이기) 왼쪽 "선택한 필드"에서도 빠지고, 왼쪽에서 더하면 표에 생긴다.
 *   그래서 열 보이기 목록에는 지금 보이는 열만 있다 — 더하기는 왼쪽 필드 목록이 한다.
 * - **정렬은 서버가 한다**(`manualSort`). 받은 한 쪽만 다시 섞으면 전체 결과의 차례와 어긋난다. 정렬을 풀면 서버 기본(최신순)이다.
 * - **열 거르기·묶기는 없다.** 결과는 수억 건일 수 있고 받은 쪽은 그 일부다 — 거르기는 위 검색 조건과 값 누르기(포함·제외)가 한다.
 */
export function ResultTable(props: ResultTableProps) {
  const { rows, columns, fieldsByName, dictionaries, selected, onSelect, density, sort, onSort, onMoveColumn, onRemoveColumn, onReorderColumns, onResetColumns } = props;
  const { layout, setLayout } = useLayout();
  const tableColumns = useMemo<readonly TableColumn[]>(
    () =>
      columns.map((name) => ({
        key: name,
        label: name,
        title: fieldsByName.get(name)?.description ?? undefined,
        render: (value: unknown) => <FieldValue name={name} field={fieldsByName.get(name)} value={value} dictionaries={dictionaries} />,
      })),
    [columns, fieldsByName, dictionaries],
  );
  const tableRows = useMemo<readonly TableRow[]>(() => rows.map((row, index) => ({ key: String(index), values: row.fields })), [rows]);
  const control: TableControl = {
    all: tableColumns,
    hidden: NO_HIDDEN,
    // 열 보이기에서 끄면 고른 필드에서 뺀다(왼쪽 목록에서도 빠진다).
    toggleHidden: onRemoveColumn,
    move: onMoveColumn,
    widths: layout.widths,
    setWidth: (key, width) =>
      setLayout((current) => {
        const { [key]: _dropped, ...rest } = current.widths;
        return { ...current, widths: width === null ? rest : { ...rest, [key]: width } };
      }),
    pinned: layout.pinned,
    togglePinned: (key) => setLayout((current) => ({ ...current, pinned: current.pinned.includes(key) ? current.pinned.filter((entry) => entry !== key) : [...current.pinned, key] })),
    filters: NO_FILTERS,
    setFilter: NOOP,
    clearFilters: NOOP,
    groupBy: null,
    setGroupBy: NOOP,
    groupable: false,
    filterable: false,
    reset: () => {
      setLayout(() => ({ widths: {}, pinned: [] }));
      onResetColumns?.();
      onSort?.(null);
    },
    columnsNote: '열 더하기는 왼쪽 필드 목록에서',
  };
  const tableSort: TableSort | null = sort === null ? null : { key: sort.field, dir: sort.order };
  return (
    <div className="disc-grid__scroll">
      <DataTable
        label="검색 결과"
        className={`search-results disc-grid disc-grid--${density}`}
        columns={tableColumns}
        rows={tableRows}
        empty={null}
        manualSort
        sort={tableSort}
        onSortChange={onSort === undefined ? undefined : (next) => onSort(next === null ? null : { field: next.key, order: next.dir })}
        onReorder={
          onReorderColumns === undefined
            ? undefined
            : (key, before) => {
                const rest = columns.filter((name) => name !== key);
                const at = before === null ? rest.length : rest.indexOf(before);
                if (at >= 0) onReorderColumns([...rest.slice(0, at), key, ...rest.slice(at)]);
              }
        }
        control={control}
        selectedKey={selected === null ? null : String(selected)}
        onRowSelect={(row) => {
          const index = Number(row.key);
          onSelect(index === selected ? null : index);
        }}
        rowClassName={(row) => resultRowClass(row.values['severity'], false)}
      />
    </div>
  );
}

export interface DetailPanelProps {
  readonly row: LogRow;
  /** 받은 페이지 안의 위치와 행 수(앞뒤 문서 이동). */
  readonly index: number;
  readonly count: number;
  readonly onNavigate: (index: number) => void;
  readonly fieldsByName: ReadonlyMap<string, FieldDescriptor>;
  readonly dictionaries: DictionaryMap;
  readonly columns: readonly string[];
  readonly onToggleColumn: (name: string) => void;
  readonly onAdd: (field: string, value: ChipValue, exclude: boolean) => void;
  readonly onClose: () => void;
  /** 원본 + 같은 장비 앞뒤 로그를 옆 패널로(J42, SR-G3). 없으면 단추를 두지 않는다. */
  readonly onOpenContext?: () => void;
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

/** 문서 플라이아웃(Discover의 문서 상세). 이름은 기존 상세 패널을 잇는다. */
export function DetailPanel({
  row,
  index,
  count,
  onNavigate,
  fieldsByName,
  dictionaries,
  columns,
  onToggleColumn,
  onAdd,
  onClose,
  onOpenContext,
}: DetailPanelProps) {
  const [tab, setTab] = useState<'table' | 'json'>('table');
  const [filter, setFilter] = useState('');
  const needle = filter.trim().toLowerCase();
  const names = Object.keys(row.fields)
    .sort()
    .filter((name) => needle.length === 0 || name.toLowerCase().includes(needle));
  const rawTime = sanitizeCell(row.fields['event_time']);
  const time = rawTime === null ? null : (formatDateTime(rawTime) ?? rawTime);

  return (
    <Flyout
      title="문서"
      label="로그 상세"
      className="search-detail"
      onClose={onClose}
      subhead={
        <>
          <span className="disc-docnav">
            <button
              type="button"
              className="ds-iconbutton ds-iconbutton--sm"
              aria-label="이전 문서"
              disabled={index <= 0}
              onClick={() => onNavigate(index - 1)}
            >
              <Icon name="chevron-left" size="sm" />
            </button>
            <span className="disc-docnav__pos">
              {index + 1} / {count}
            </span>
            <button
              type="button"
              className="ds-iconbutton ds-iconbutton--sm"
              aria-label="다음 문서"
              disabled={index >= count - 1}
              onClick={() => onNavigate(index + 1)}
            >
              <Icon name="chevron-right" size="sm" />
            </button>
          </span>
          {time !== null && (
            <span className="disc-docnav__time" title={rawTime ?? undefined}>
              event_time {time}
            </span>
          )}
          {onOpenContext !== undefined && (
            <Button variant="secondary" onClick={onOpenContext} title="원본과 같은 장비의 앞뒤 로그를 옆 패널로 연다(서버에서 다시 찾는다)">
              원본·앞뒤 로그
            </Button>
          )}
        </>
      }
      tabs={
        <Tabs
          label="문서 보기 방식"
          selected={tab}
          onSelect={setTab}
          tabs={[
            { id: 'table', label: '표', icon: 'table' },
            { id: 'json', label: 'JSON', icon: 'braces' },
          ]}
        />
      }
    >
      {tab === 'json' ? (
        <pre className="ds-json">{JSON.stringify({ fields: row.fields, raw: row.raw ?? null }, null, 2)}</pre>
      ) : (
        <>
          <div className="disc-fields__search disc-doc__filter">
            <Icon name="search" size="sm" />
            <input
              type="search"
              placeholder="필드 이름 검색"
              aria-label="문서 필드 검색"
              value={filter}
              maxLength={128}
              onChange={(event) => setFilter(event.target.value)}
            />
          </div>
          <table className="disc-doc">
            {TIER_ORDER.map((tier) => {
              const inTier = names.filter((name) => tierOf(name, fieldsByName) === tier);
              if (inTier.length === 0) return null;
              return (
                <tbody key={tier}>
                  <tr className="disc-doc__group">
                    <th colSpan={3} scope="rowgroup">
                      {TIER_TITLES[tier]}
                    </th>
                  </tr>
                  {inTier.map((name) => {
                    const value = row.fields[name];
                    const chip = chipValue(value);
                    const field = fieldsByName.get(name);
                    const inColumns = columns.includes(name);
                    return (
                      <tr key={name} className="disc-doc__row">
                        <th scope="row" title={sanitizeCell(field?.description ?? '') ?? undefined}>
                          {sanitizeCell(name)}
                        </th>
                        <td>
                          <FieldValue name={name} field={field} value={value} dictionaries={dictionaries} />
                        </td>
                        <td className="disc-doc__actions">
                          {chip !== undefined && (
                            <>
                              <button
                                type="button"
                                className="ds-iconbutton ds-iconbutton--sm"
                                aria-label={`${name} 값 포함`}
                                title="이 값을 포함하는 필터"
                                onClick={() => onAdd(name, chip, false)}
                              >
                                <Icon name="plus" size="sm" />
                              </button>
                              <button
                                type="button"
                                className="ds-iconbutton ds-iconbutton--sm"
                                aria-label={`${name} 값 제외`}
                                title="이 값을 제외하는 필터"
                                onClick={() => onAdd(name, chip, true)}
                              >
                                <Icon name="minus" size="sm" />
                              </button>
                            </>
                          )}
                          <button
                            type="button"
                            className="ds-iconbutton ds-iconbutton--sm"
                            aria-pressed={inColumns}
                            aria-label={inColumns ? `${name} 열 빼기` : `${name} 열 넣기`}
                            title={inColumns ? '결과 표에서 뺀다' : '결과 표 열로 넣는다'}
                            onClick={() => onToggleColumn(name)}
                          >
                            <Icon name="columns-3" size="sm" />
                          </button>
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              );
            })}
          </table>
          <h3 className="ds-section-title">원본 (raw)</h3>
          {row.raw == null ? (
            <p className="disc-popover__note">저장소가 원본을 보관하지 않는다 (raw = null). 원본은 Journal·아카이브에 있다.</p>
          ) : (
            // 원본은 한 줄 로그라도 제어문자가 섞일 수 있다. 다듬은 글자로만 보인다.
            <pre className="ds-json">{sanitizeCell(row.raw)}</pre>
          )}
        </>
      )}
    </Flyout>
  );
}
