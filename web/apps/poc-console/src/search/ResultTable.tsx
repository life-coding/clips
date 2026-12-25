/**
 * 문서 표와 문서 플라이아웃 (docs/ui/search.md §3.7, J8 Discover 방식).
 *
 * 표:
 * - 열은 범위 프리셋의 `default_columns`(사용자가 바꾸면 그 목록). `severity`·`action`은 배지, 코드값은 라벨.
 * - 맨 앞 칸의 펼치기 버튼(또는 행 누르기)으로 오른쪽 플라이아웃을 연다.
 * - 열 머리를 누르면 열 메뉴: 오름·내림차순 정렬(서버 `sort`), 왼쪽·오른쪽으로 옮기기, 열 빼기.
 * - 행 밀도(촘촘·보통·넓게)는 표 클래스가 정한다.
 *
 * 플라이아웃: 표·JSON 두 탭. 표 탭은 공통 → 카테고리 → 장비 고유 → 원본(raw) 순서이고, 필드마다 포함·제외 필터와 열 넣기·빼기가 있다.
 * 앞뒤 문서로 옮겨 다닌다(받은 페이지 안).
 *
 * 셀 값은 적대적 입력이다. `FieldValue`가 다듬은 글자만 넣는다. JSON 탭도 글자 노드다(해석하지 않는다).
 */
import { useState } from 'react';
import { formatDateTime, type FieldDescriptor, type LogRow } from '@web/api-client';
import { Button, Flyout, Icon, MenuList, Popover, Tabs, sanitizeCell, usePopover, type MenuItem } from '@web/design-system';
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

/** 기본 정렬(정렬을 고르지 않았을 때)이 보이는 열. 서버 기본이 `event_time` 내림차순이다. */
const DEFAULT_SORT: SortChoice = { field: 'event_time', order: 'desc' };

function ColumnHeader({
  name,
  index,
  count,
  field,
  props,
}: {
  readonly name: string;
  readonly index: number;
  readonly count: number;
  readonly field: FieldDescriptor | undefined;
  readonly props: ResultTableProps;
}) {
  const popover = usePopover();
  const shownSort = props.sort ?? (props.onSort === undefined ? null : DEFAULT_SORT);
  const sorted = shownSort?.field === name ? shownSort.order : null;
  const sortable = props.onSort !== undefined;
  const items: MenuItem[] = [];
  if (sortable && props.onSort !== undefined) {
    const onSort = props.onSort;
    items.push(
      { key: 'asc', label: '오름차순 정렬', icon: 'arrow-up', onSelect: () => onSort({ field: name, order: 'asc' }), pressed: sorted === 'asc' },
      { key: 'desc', label: '내림차순 정렬', icon: 'arrow-down', onSelect: () => onSort({ field: name, order: 'desc' }), pressed: sorted === 'desc' },
    );
    if (props.sort?.field === name) {
      items.push({ key: 'reset', label: '기본 정렬로 (최신순)', icon: 'arrow-up-down', onSelect: () => onSort(null) });
    }
  }
  items.push(
    { key: 'left', label: '왼쪽으로 옮기기', icon: 'chevron-left', disabled: index === 0, onSelect: () => props.onMoveColumn(name, -1) },
    { key: 'right', label: '오른쪽으로 옮기기', icon: 'chevron-right', disabled: index === count - 1, onSelect: () => props.onMoveColumn(name, 1) },
    { key: 'remove', label: '열 빼기', icon: 'x', onSelect: () => props.onRemoveColumn(name) },
  );
  return (
    <th
      scope="col"
      aria-sort={sorted === 'asc' ? 'ascending' : sorted === 'desc' ? 'descending' : undefined}
      title={field?.description ?? undefined}
    >
      <button
        ref={popover.anchor}
        type="button"
        className="disc-grid__head"
        aria-label={`${name} 열 메뉴`}
        aria-haspopup="dialog"
        aria-expanded={popover.open}
        onClick={popover.toggle}
      >
        <span className="disc-grid__headname">{name}</span>
        {sorted !== null && <Icon name={sorted === 'asc' ? 'arrow-up' : 'arrow-down'} size="sm" />}
      </button>
      <Popover open={popover.open} onClose={popover.close} anchor={popover.anchor} label={`${name} 열 동작`}>
        <MenuList
          items={items.map((item) => ({
            ...item,
            onSelect: () => {
              popover.close();
              item.onSelect();
            },
          }))}
        />
      </Popover>
    </th>
  );
}

export function ResultTable(props: ResultTableProps) {
  const { rows, columns, fieldsByName, dictionaries, selected, onSelect, density } = props;
  return (
    <div className="disc-grid__scroll">
      <table className={`ds-table search-results disc-grid disc-grid--${density}`}>
        <thead>
          <tr>
            <th scope="col" className="ds-table__control" aria-label="상세" />
            {columns.map((name, index) => (
              <ColumnHeader
                key={name}
                name={name}
                index={index}
                count={columns.length}
                field={fieldsByName.get(name)}
                props={props}
              />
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
                if (event.target !== event.currentTarget) return;
                if (event.key === 'Enter' || event.key === ' ') {
                  event.preventDefault();
                  onSelect(index === selected ? null : index);
                }
              }}
            >
              <td className="ds-table__control">
                <button
                  type="button"
                  className="ds-iconbutton ds-iconbutton--sm"
                  aria-label="로그 상세 보기"
                  tabIndex={-1}
                  onClick={(event) => {
                    event.stopPropagation();
                    onSelect(index === selected ? null : index);
                  }}
                >
                  <Icon name="maximize-2" size="sm" />
                </button>
              </td>
              {columns.map((name) => (
                <td key={name}>
                  <FieldValue name={name} field={fieldsByName.get(name)} value={row.fields[name]} dictionaries={dictionaries} />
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
