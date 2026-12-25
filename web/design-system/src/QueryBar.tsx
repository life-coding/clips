/**
 * 질의 막대와 필터 알약(J8, Discover 방식).
 *
 * 화면 위쪽 한 줄: [범위(선택)] [질의 입력] [기간] [실행]. 그 아래 줄이 필터 알약이다.
 * 검색·통계가 같은 막대를 쓴다 — 어느 화면에서든 "조건은 위 한 줄, 걸린 조건은 그 아래 알약"으로 읽는다.
 *
 * 질의 글자는 사용자 입력이다. 그대로 서버에 보내고 화면에는 React가 이스케이프한 글자로만 보인다.
 */
import { useRef, type KeyboardEvent, type ReactNode, type Ref } from 'react';
import { Icon } from './icons.tsx';
import { MenuList, Popover, usePopover, type MenuItem } from './Popover.tsx';

export interface QueryBarProps {
  /** 맨 앞 자리(범위 고르기). */
  readonly leading?: ReactNode;
  /** 질의 입력(QueryInput). */
  readonly query: ReactNode;
  /** 기간 고르기. */
  readonly time?: ReactNode;
  /** 실행·취소 버튼. */
  readonly actions: ReactNode;
}

export function QueryBar({ leading, query, time, actions }: QueryBarProps) {
  return (
    <div className="ds-querybar" role="search">
      {leading !== undefined && <div className="ds-querybar__leading">{leading}</div>}
      <div className="ds-querybar__query">{query}</div>
      {time !== undefined && <div className="ds-querybar__time">{time}</div>}
      <div className="ds-querybar__actions">{actions}</div>
    </div>
  );
}

export interface QueryInputProps {
  readonly value: string;
  readonly onChange: (next: string) => void;
  /** Enter(또는 Ctrl+Enter)로 실행. Shift+Enter는 줄을 바꾼다. */
  readonly onSubmit: () => void;
  readonly placeholder: string;
  /** 입력의 이름(보조 기술). */
  readonly label: string;
  readonly maxLength: number;
  readonly inputRef?: Ref<HTMLTextAreaElement>;
  /** 입력 앞 작은 표식(질의 언어 이름 등). */
  readonly language?: string;
  /**
   * 글자 강조(J28). 받은 글자를 조각(span)으로 나눠 돌려준다 — 입력 칸 뒤에 같은 글꼴·같은 자리로 겹쳐 그린다.
   * 조각의 글자를 이어 붙이면 `value`와 같아야 한다(자리가 어긋나지 않게). 강조는 보기만이고 입력은 textarea 그대로다.
   */
  readonly highlight?: (value: string) => ReactNode;
  /** 언어 표식 옆의 도움말 자리(문법 표 등). */
  readonly help?: ReactNode;
  /**
   * 키를 먼저 본다(자동완성 목록의 위·아래·Enter·Esc — J42). 참을 돌려주면 처리한 것이라 기본 동작(Enter = 실행)을 하지 않는다.
   */
  readonly onKeyDown?: (event: KeyboardEvent<HTMLTextAreaElement>) => boolean;
  /** 커서 자리(UTF-16 색인)가 바뀔 때. 자동완성이 "지금 치는 낱말"을 찾는 데 쓴다. */
  readonly onCaret?: (index: number) => void;
  /** 칸 바로 아래에 겹쳐 그릴 것(자동완성 목록). 칸과 같은 폭이다. */
  readonly overlay?: ReactNode;
  /** 칸이 포커스를 얻거나 잃을 때(자동완성 목록은 칸에 포커스가 있을 때만 보인다). */
  readonly onFocusChange?: (focused: boolean) => void;
}

/**
 * 한 줄로 시작해 내용만큼 늘어나는 질의 칸(최대 몇 줄은 CSS가 묶는다). 긴 DSL도 잘리지 않고, 평소에는 한 줄이다.
 */
export function QueryInput({
  value,
  onChange,
  onSubmit,
  placeholder,
  label,
  maxLength,
  inputRef,
  language,
  highlight,
  help,
  onKeyDown,
  onCaret,
  overlay,
  onFocusChange,
}: QueryInputProps) {
  const backdrop = useRef<HTMLPreElement | null>(null);
  const field = (
    <textarea
      ref={inputRef}
      className={highlight === undefined ? 'ds-queryinput__field' : 'ds-queryinput__field ds-queryinput__field--overlay'}
      rows={1}
      value={value}
      spellCheck={false}
      maxLength={maxLength}
      placeholder={placeholder}
      aria-label={label}
      onChange={(event) => {
        onChange(event.target.value);
        onCaret?.(event.target.selectionStart);
      }}
      onSelect={(event) => onCaret?.(event.currentTarget.selectionStart)}
      onFocus={() => onFocusChange?.(true)}
      onBlur={() => onFocusChange?.(false)}
      onScroll={(event) => {
        // 내용이 칸보다 길면 textarea가 스크롤한다 — 뒤의 강조도 같이 움직인다.
        if (backdrop.current !== null) backdrop.current.scrollTop = event.currentTarget.scrollTop;
      }}
      onKeyDown={(event) => {
        if (onKeyDown?.(event) === true) {
          event.preventDefault();
          return;
        }
        if (event.key !== 'Enter' || event.shiftKey || event.nativeEvent.isComposing) return;
        event.preventDefault();
        onSubmit();
      }}
    />
  );
  return (
    <div className="ds-queryinput">
      <Icon name="search" size="sm" className="ds-queryinput__icon" />
      {highlight === undefined ? (
        field
      ) : (
        <div className="ds-queryinput__editor">
          {/* 끝의 빈 줄 하나: textarea가 마지막 줄바꿈 뒤 빈 줄까지 높이를 잡는 것과 맞춘다. */}
          <pre ref={backdrop} className="ds-queryinput__highlight" aria-hidden="true">
            {highlight(value)}
            {'\n'}
          </pre>
          {field}
        </div>
      )}
      {help !== undefined && <span className="ds-queryinput__help">{help}</span>}
      {language !== undefined && <span className="ds-queryinput__lang">{language}</span>}
      {overlay !== undefined && overlay !== null && <div className="ds-queryinput__overlay">{overlay}</div>}
    </div>
  );
}

export interface QuerySubmitProps {
  readonly pending: boolean;
  /** 입력이 마지막 실행과 다르다. 버튼이 "바뀐 것을 적용"임을 알린다. */
  readonly dirty: boolean;
  readonly onSubmit: () => void;
  readonly onCancel?: () => void;
  /** 버튼 글자. 기본 "검색". */
  readonly label?: string;
  readonly submitType?: 'button' | 'submit';
}

/**
 * 실행 버튼. 조건이 그대로면 새로 고침 아이콘, 바뀌었으면 실행 아이콘을 보인다(같은 이름, 같은 자리).
 * 실행 중에는 그 자리가 취소 버튼이 된다.
 */
export function QuerySubmit({ pending, dirty, onSubmit, onCancel, label = '검색', submitType = 'button' }: QuerySubmitProps) {
  if (pending && onCancel !== undefined) {
    return (
      <button type="button" className="ds-button ds-button--danger ds-querybar__submit" onClick={onCancel}>
        <Icon name="x" size="sm" />
        취소
      </button>
    );
  }
  return (
    <button
      type={submitType}
      className="ds-button ds-querybar__submit"
      disabled={pending}
      title={dirty ? '바뀐 조건으로 실행한다' : '같은 조건으로 다시 실행한다'}
      onClick={submitType === 'button' ? onSubmit : undefined}
    >
      <Icon name={dirty ? 'play' : 'refresh-cw'} size="sm" />
      {pending ? '실행 중…' : label}
    </button>
  );
}

export interface FilterPillProps {
  /** 알약 글자(예: `severity: high`). 이미 다듬은 글자를 받는다. */
  readonly label: string;
  /** 제외 조건이면 앞에 "NOT"을 붙이고 테두리로도 알린다(색만으로 알리지 않는다). */
  readonly negated?: boolean;
  /** 잠시 끈 조건이면 흐리게·취소선으로 그린다. */
  readonly disabled?: boolean;
  /** 범위 알약처럼 고정된 종류를 앞에 작게 적는다. */
  readonly kind?: string;
  /** 알약을 누르면 여는 동작 메뉴. 비우면 메뉴가 없다. */
  readonly actions?: readonly MenuItem[];
  /** 지우기(×). */
  readonly onRemove: () => void;
  /** 지우기 버튼 이름. 기본 `${label} 삭제`. */
  readonly removeLabel?: string;
}

/**
 * 필터 알약 하나. 누르면 동작 메뉴(제외로 뒤집기·잠시 끄기·삭제), × 는 바로 지운다.
 * 알약 이름에 상태(NOT, 꺼짐)를 함께 적어 보조 기술도 같은 정보를 받는다.
 */
export function FilterPill({ label, negated = false, disabled = false, kind, actions, onRemove, removeLabel }: FilterPillProps) {
  const popover = usePopover();
  const text = `${negated ? 'NOT ' : ''}${label}`;
  const classes = ['ds-pill'];
  if (negated) classes.push('ds-pill--negated');
  if (disabled) classes.push('ds-pill--disabled');
  if (kind !== undefined) classes.push('ds-pill--fixed');
  const hasMenu = actions !== undefined && actions.length > 0;
  return (
    <span className={classes.join(' ')} title={disabled ? `${text} (꺼짐 — 질의에 넣지 않는다)` : text}>
      {kind !== undefined && <span className="ds-pill__kind">{kind}</span>}
      {hasMenu ? (
        <button
          ref={popover.anchor}
          type="button"
          className="ds-pill__label"
          aria-haspopup="dialog"
          aria-expanded={popover.open}
          aria-label={`${text}${disabled ? ' (꺼짐)' : ''} 메뉴`}
          onClick={popover.toggle}
        >
          {negated && <span className="ds-pill__not">NOT</span>}
          <span className="ds-pill__text">{label}</span>
        </button>
      ) : (
        <span className="ds-pill__label">
          <span className="ds-pill__text">{label}</span>
        </span>
      )}
      <button
        type="button"
        className="ds-pill__remove"
        aria-label={removeLabel ?? `${text} 삭제`}
        title="삭제"
        onClick={onRemove}
      >
        <Icon name="x" size="sm" />
      </button>
      {hasMenu && (
        <Popover open={popover.open} onClose={popover.close} anchor={popover.anchor} label={`${text} 조건 동작`}>
          <MenuList
            items={actions.map((item) => ({
              ...item,
              onSelect: () => {
                popover.close();
                item.onSelect();
              },
            }))}
          />
        </Popover>
      )}
    </span>
  );
}

export interface FilterBarProps {
  /** 알약들. 없으면 추가 버튼만 남는다. */
  readonly children?: ReactNode;
  /** 맨 앞의 "필터 추가" 자리. */
  readonly add?: ReactNode;
  /** 줄 끝의 동작(모두 지우기 등). */
  readonly trailing?: ReactNode;
  readonly label?: string;
}

/** 질의 막대 아래 줄. 알약이 넘치면 다음 줄로 내린다. */
export function FilterBar({ children, add, trailing, label = '조건 칩' }: FilterBarProps) {
  return (
    <div className="ds-filterbar">
      {add}
      <div className="ds-filterbar__pills" aria-label={label} role="group">
        {children}
      </div>
      {trailing !== undefined && <div className="ds-filterbar__trailing">{trailing}</div>}
    </div>
  );
}
