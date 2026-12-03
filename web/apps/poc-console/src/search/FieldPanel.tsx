/**
 * 필드 패널 (docs/ui/search.md §3.3) — 3계층 스키마를 그대로 드러낸다.
 *
 * | 그룹 | 언제 |
 * |---|---|
 * | 선택됨 | 결과 표 컬럼. 위·아래로 순서를 바꾼다 |
 * | 자주 쓰는 | 범위 프리셋의 `popular_fields`(스키마 기본값. 사용 이력은 단계 2) |
 * | 공통 | 항상 |
 * | 카테고리 | 범위가 카테고리 하나일 때 |
 * | 장비 고유 | 범위가 모듈 하나일 때 |
 * | 메타 | 접어 둔다 |
 *
 * 필드 이름을 누르면 값 팝오버(§3.4)가 그 자리에 열린다. 설명·별칭·타입은 툴팁이다.
 */
import { useState, type ReactNode } from 'react';
import type { FieldDescriptor } from '@web/api-client';
import { HelpTip, sanitizeCell } from '@web/design-system';
import { fieldIcon, fieldTooltip, type FieldGroups } from './catalog.ts';

export interface OpenField {
  readonly group: string;
  readonly name: string;
}

export interface FieldPanelProps {
  readonly groups: FieldGroups;
  readonly columns: readonly string[];
  readonly search: string;
  readonly onSearch: (next: string) => void;
  readonly onToggleColumn: (name: string) => void;
  readonly onMoveColumn: (name: string, delta: -1 | 1) => void;
  /**
   * 열린 팝오버. 같은 필드가 여러 그룹(선택됨·자주 쓰는·공통)에 동시에 보이므로 **누른 그룹**까지 기억해
   * 그 자리 하나에만 연다.
   */
  readonly openField: OpenField | null;
  readonly onOpenField: (open: OpenField | null) => void;
  /** 열린 필드 아래에 그릴 팝오버. */
  readonly popover: ReactNode;
  /** 범위로 좁힌 필드 목록을 받지 못한 이유. 그룹은 전체 목록으로 그린다. */
  readonly notice: ReactNode;
}

function FieldRow({
  group,
  field,
  selected,
  props,
  reorder,
}: {
  readonly group: string;
  readonly field: FieldDescriptor;
  readonly selected: boolean;
  readonly props: FieldPanelProps;
  readonly reorder: boolean;
}) {
  const icon = fieldIcon(field);
  const open = props.openField?.group === group && props.openField.name === field.name;
  return (
    <li>
      <div className="search-field">
        <span className="search-field__icon" aria-label={icon.label} title={icon.label}>
          {icon.glyph}
        </span>
        <button
          type="button"
          className="search-field__name"
          aria-expanded={open}
          title={sanitizeCell(fieldTooltip(field)) ?? field.name}
          onClick={() => props.onOpenField(open ? null : { group, name: field.name })}
        >
          {field.name}
        </button>
        {reorder && (
          <>
            <button
              type="button"
              className="search-iconbutton"
              aria-label={`${field.name} 앞으로`}
              onClick={() => props.onMoveColumn(field.name, -1)}
            >
              ↑
            </button>
            <button
              type="button"
              className="search-iconbutton"
              aria-label={`${field.name} 뒤로`}
              onClick={() => props.onMoveColumn(field.name, 1)}
            >
              ↓
            </button>
          </>
        )}
        <button
          type="button"
          className="search-iconbutton"
          aria-pressed={selected}
          aria-label={selected ? `${field.name} 컬럼 빼기` : `${field.name} 컬럼 넣기`}
          title={selected ? '결과 표에서 뺀다' : '결과 표 컬럼으로 넣는다'}
          onClick={() => props.onToggleColumn(field.name)}
        >
          {selected ? '−' : '+'}
        </button>
      </div>
      {open && props.popover}
    </li>
  );
}

function Group({
  title,
  fields,
  props,
  initiallyOpen,
  reorder = false,
  hint,
}: {
  readonly title: string;
  readonly fields: readonly FieldDescriptor[];
  readonly props: FieldPanelProps;
  readonly initiallyOpen: boolean;
  readonly reorder?: boolean;
  readonly hint?: string;
}) {
  const [open, setOpen] = useState(initiallyOpen);
  // 필드 검색 중에는 모든 그룹을 편다. 접힌 그룹 안에서 찾은 것이 안 보이면 없는 것처럼 보인다.
  const expanded = open || props.search.trim().length > 0;
  return (
    <section className="search-fieldgroup">
      <div className="search-fieldgroup__headrow">
        <button
          type="button"
          className="search-fieldgroup__head"
          aria-expanded={expanded}
          onClick={() => setOpen(!open)}
        >
          {expanded ? '▾' : '▸'} {title} <span className="search-count">{fields.length}</span>
        </button>
        {/* 접기 버튼 안에 넣지 않는다(버튼 안 버튼은 쓸 수 없다). */}
        {hint !== undefined && <HelpTip label={`${title} 도움말`}>{hint}</HelpTip>}
      </div>
      {expanded && (
        <ul className="search-fieldlist">
          {fields.map((field) => (
            <FieldRow
              key={field.name}
              group={title}
              field={field}
              selected={props.columns.includes(field.name)}
              props={props}
              reorder={reorder}
            />
          ))}
        </ul>
      )}
    </section>
  );
}

export function FieldPanel(props: FieldPanelProps) {
  const { groups } = props;
  return (
    <div className="search-fields">
      <input
        className="ds-input search-filter"
        type="search"
        placeholder="필드 검색 (이름·별칭)"
        aria-label="필드 검색"
        value={props.search}
        maxLength={128}
        onChange={(event) => props.onSearch(event.target.value)}
      />
      {props.notice}
      <Group title="선택됨" fields={groups.selected} props={props} initiallyOpen reorder />
      <Group
        title="자주 쓰는"
        fields={groups.popular}
        props={props}
        initiallyOpen
        hint="범위 프리셋의 기본 세트다. 사용 이력 반영은 단계 2."
      />
      <Group title="공통" fields={groups.common} props={props} initiallyOpen={false} />
      {groups.category !== null && (
        <Group title="카테고리" fields={groups.category} props={props} initiallyOpen={false} />
      )}
      {groups.device !== null && (
        <Group
          title="장비 고유"
          fields={groups.device}
          props={props}
          initiallyOpen={false}
          hint="원래 필드명이다. 모듈 하나로 좁혔을 때만 보인다."
        />
      )}
      <Group title="메타" fields={groups.meta} props={props} initiallyOpen={false} />
    </div>
  );
}
