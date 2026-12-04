/**
 * 필드 목록(J8, Discover의 왼쪽 필드 목록 + docs/ui/search.md §3.3의 3계층).
 *
 * | 묶음 | 내용 | 처음 |
 * |---|---|---|
 * | 선택한 필드 | 결과 표 열(순서 그대로) | 펼침 |
 * | 자주 쓰는 필드 | 범위 프리셋의 `popular_fields`(사용 이력은 단계 2) | 펼침 |
 * | 사용 가능한 필드 | 받은 페이지에 값이 있는 필드. 공통 → 카테고리 → 장비 고유 순, 계층 경계에 작은 이름 | 펼침 |
 * | 빈 필드 | 받은 페이지에 값이 없는 필드 | 접힘 |
 * | 메타 필드 | 수집·격리용 값 | 접힘 |
 *
 * 필드 이름을 누르면 오른쪽에 상위 값 팝오버가 열린다. 줄 끝 버튼은 열 넣기·빼기다(Discover의 + / −).
 * 열 순서 바꾸기는 표 머리줄 메뉴로 옮겼다(Discover처럼 열의 일은 열에서).
 * 설명·별칭·타입은 이름의 툴팁이다.
 */
import { useRef, useState, type ReactNode } from 'react';
import type { FieldDescriptor } from '@web/api-client';
import { HelpTip, Icon, Popover, sanitizeCell } from '@web/design-system';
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
  /**
   * 열린 팝오버. 같은 필드가 여러 묶음(선택됨·자주 쓰는·사용 가능)에 동시에 보이므로 **누른 묶음**까지 기억해
   * 그 자리 하나에만 연다.
   */
  readonly openField: OpenField | null;
  readonly onOpenField: (open: OpenField | null) => void;
  /** 열린 필드의 팝오버 내용. */
  readonly popover: ReactNode;
  /** 필드 목록을 받지 못한 이유 등 목록 위에 둘 상태. */
  readonly notice: ReactNode;
  /** 목록 접기(Discover의 사이드바 접기). */
  readonly onCollapse: () => void;
}

const TIER_LABELS: Readonly<Record<FieldDescriptor['tier'], string>> = {
  common: '공통',
  category: '카테고리',
  device: '장비 고유',
};

function FieldRow({
  group,
  field,
  selected,
  props,
}: {
  readonly group: string;
  readonly field: FieldDescriptor;
  readonly selected: boolean;
  readonly props: FieldPanelProps;
}) {
  const icon = fieldIcon(field);
  const open = props.openField?.group === group && props.openField.name === field.name;
  const anchor = useRef<HTMLButtonElement | null>(null);
  return (
    <li className={open ? 'disc-field disc-field--open' : 'disc-field'}>
      <span className="disc-field__token" aria-label={icon.label} title={icon.label}>
        {icon.glyph}
      </span>
      <button
        ref={anchor}
        type="button"
        className="disc-field__name"
        aria-expanded={open}
        aria-haspopup="dialog"
        title={sanitizeCell(fieldTooltip(field)) ?? field.name}
        onClick={() => props.onOpenField(open ? null : { group, name: field.name })}
      >
        {field.name}
      </button>
      <button
        type="button"
        className="ds-iconbutton ds-iconbutton--sm disc-field__toggle"
        aria-pressed={selected}
        aria-label={selected ? `${field.name} 컬럼 빼기` : `${field.name} 컬럼 넣기`}
        title={selected ? '결과 표에서 뺀다' : '결과 표 열로 넣는다'}
        onClick={() => props.onToggleColumn(field.name)}
      >
        <Icon name={selected ? 'minus' : 'plus'} size="sm" />
      </button>
      <Popover
        open={open}
        onClose={() => props.onOpenField(null)}
        anchor={anchor}
        label={`${field.name} 값 분포`}
        side="right"
        width={320}
      >
        {props.popover}
      </Popover>
    </li>
  );
}

function Group({
  title,
  fields,
  props,
  initiallyOpen,
  hint,
  tierDividers = false,
}: {
  readonly title: string;
  readonly fields: readonly FieldDescriptor[];
  readonly props: FieldPanelProps;
  readonly initiallyOpen: boolean;
  readonly hint?: string;
  /** 계층이 바뀌는 자리에 계층 이름을 적는다(사용 가능한 필드). */
  readonly tierDividers?: boolean;
}) {
  const [open, setOpen] = useState(initiallyOpen);
  // 필드 검색 중에는 모든 묶음을 편다. 접힌 묶음 안에서 찾은 것이 안 보이면 없는 것처럼 보인다.
  const expanded = open || props.search.trim().length > 0;
  const rows: ReactNode[] = [];
  let tier: FieldDescriptor['tier'] | null = null;
  for (const field of fields) {
    if (tierDividers && field.tier !== tier) {
      tier = field.tier;
      rows.push(
        <li key={`tier-${tier}`} className="disc-fieldlist__tier" aria-hidden="true">
          {TIER_LABELS[tier]}
        </li>,
      );
    }
    rows.push(
      <FieldRow
        key={field.name}
        group={title}
        field={field}
        selected={props.columns.includes(field.name)}
        props={props}
      />,
    );
  }
  return (
    <section className="disc-fieldgroup">
      <div className="disc-fieldgroup__head">
        <button type="button" className="disc-fieldgroup__toggle" aria-expanded={expanded} onClick={() => setOpen(!open)}>
          <Icon name={expanded ? 'chevron-down' : 'chevron-right'} size="sm" />
          {title}
        </button>
        {/* 접기 버튼 안에 넣지 않는다(버튼 안 버튼은 쓸 수 없다). */}
        {hint !== undefined && <HelpTip label={`${title} 도움말`}>{hint}</HelpTip>}
        <span className="disc-fieldgroup__count">{fields.length}</span>
      </div>
      {expanded && fields.length > 0 && <ul className="disc-fieldlist">{rows}</ul>}
    </section>
  );
}

export function FieldPanel(props: FieldPanelProps) {
  const { groups } = props;
  return (
    <div className="disc-fields">
      <div className="disc-fields__head">
        <div className="disc-fields__search">
          <Icon name="search" size="sm" />
          <input
            type="search"
            placeholder="필드 이름 검색"
            aria-label="필드 검색"
            value={props.search}
            maxLength={128}
            onChange={(event) => props.onSearch(event.target.value)}
          />
        </div>
        <button
          type="button"
          className="ds-iconbutton"
          aria-label="필드 목록 접기"
          title="필드 목록 접기"
          onClick={props.onCollapse}
        >
          <Icon name="panel-left-close" />
        </button>
      </div>
      <div className="disc-fields__scroll">
        {props.notice}
        <Group title="선택한 필드" fields={groups.selected} props={props} initiallyOpen />
        <Group
          title="자주 쓰는 필드"
          fields={groups.popular}
          props={props}
          initiallyOpen
          hint="범위 프리셋의 기본 세트다. 사용 이력 반영은 단계 2."
        />
        <Group
          title="사용 가능한 필드"
          fields={groups.available}
          props={props}
          initiallyOpen
          tierDividers
          hint="받은 결과 페이지에 값이 있는 필드다. 카테고리 필드는 카테고리 하나, 장비 고유 필드(원래 이름)는 모듈 하나로 좁혔을 때만 보인다."
        />
        {groups.empty !== null && (
          <Group
            title="빈 필드"
            fields={groups.empty}
            props={props}
            initiallyOpen={false}
            tierDividers
            hint="받은 결과 페이지(최대 100행)에 값이 없는 필드다. 조건 전체에 값이 없다는 뜻은 아니다."
          />
        )}
        <Group title="메타 필드" fields={groups.meta} props={props} initiallyOpen={false} />
      </div>
    </div>
  );
}
