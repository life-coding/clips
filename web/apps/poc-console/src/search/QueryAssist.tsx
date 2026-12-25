/**
 * 검색창 돕기(J42): 자동완성 목록(필드 이름 → 값)과 맨 값 알약("다음 필드에서 찾음: src_ip, dst_ip …").
 *
 * - 필드 후보는 이미 받은 필드 목록(`GET /logs/fields`)에서 거른다 — 서버를 부르지 않는다.
 * - 값 후보는 `POST /logs/suggest`(끝 24시간·2초·500만 행 상한, 서버가 건다)를 **입력을 멈춘 뒤** 부른다(SS-N3 디바운스). 같은 필드·같은
 *   prefix는 조건이 바뀌기 전까지 다시 묻지 않는다(캐시).
 * - 맨 값 알약은 `POST /query/parse`의 `bare_values`다 — 어느 필드에서 찾는지를 서버 파서가 정하고 화면은 그대로 보인다.
 *
 * 후보·알약의 글자는 로그 값이다(적대적 입력). 글자로만 그린다(`sanitizeCell`).
 */
import { useEffect, useMemo, useRef, useState, type KeyboardEvent, type ReactNode } from 'react';
import {
  parseQueryDsl,
  suggestLogValues,
  type BareValue,
  type FieldDescriptor,
  type TimeRange,
  type ValueSuggestResponse,
} from '@web/api-client';
import { sanitizeCell } from '@web/design-system';
import { applyCompletion, completionContext, rankFields, type CompletionContext } from './autocomplete.ts';

/** 입력을 멈추고 이만큼 지나면 값 후보를 묻는다. 타자마다 물으면 서버 상한(2초)이 의미가 없다. */
const VALUE_DEBOUNCE_MS = 250;
/** 맨 값 해석은 조금 더 늦게 — 치는 중의 깨진 글을 매번 보내지 않게. */
const PARSE_DEBOUNCE_MS = 450;
const FIELD_LIMIT = 8;
const VALUE_LIMIT = 10;

type Item =
  | { readonly kind: 'field'; readonly name: string; readonly hint: string }
  | { readonly kind: 'value'; readonly value: string; readonly count: number; readonly label?: string };

export interface QueryAssistState {
  /** QueryInput에 넘길 것. */
  readonly onKeyDown: (event: KeyboardEvent<HTMLTextAreaElement>) => boolean;
  readonly onCaret: (index: number) => void;
  readonly onFocusChange: (focused: boolean) => void;
  readonly overlay: ReactNode;
}

/**
 * 자동완성 상태. 검색창 하나에 하나.
 *
 * @param contextDsl 값 후보를 셀 때의 다른 조건(범위·칩). 사용자가 치는 글은 넣지 않는다 — 치는 중이라 깨져 있을 수 있다
 * @param cacheKey 이 값이 바뀌면 값 후보 캐시를 버린다(기간·범위·엔진)
 */
export function useQueryAssist({
  value,
  onChange,
  fields,
  timeRange,
  contextDsl,
  engine,
  cacheKey,
  focusInput,
}: {
  readonly value: string;
  readonly onChange: (next: string) => void;
  readonly fields: readonly FieldDescriptor[];
  readonly timeRange: TimeRange;
  readonly contextDsl: string;
  readonly engine: string | undefined;
  readonly cacheKey: string;
  readonly focusInput: (caret: number) => void;
}): QueryAssistState {
  const [caret, setCaret] = useState(value.length);
  const [active, setActive] = useState(-1);
  const [dismissed, setDismissed] = useState<string | null>(null);
  // 칸에 포커스가 있을 때만 목록을 보인다 — 다른 곳을 누르면 닫힌다(목록 단추는 누를 때 포커스를 뺏지 않는다).
  const [focused, setFocused] = useState(false);
  const [values, setValues] = useState<{ key: string; response: ValueSuggestResponse | null; error: boolean } | null>(null);
  const cache = useRef(new Map<string, ValueSuggestResponse>());
  useEffect(() => {
    cache.current = new Map();
  }, [cacheKey]);

  const context = useMemo(() => completionContext(value, caret), [value, caret]);
  const contextKey = context === null ? null : `${context.kind}|${context.start}|${context.prefix}|${context.kind === 'value' ? context.field : ''}`;
  const valueKey = context?.kind === 'value' ? `${context.field}|${context.prefix}|${cacheKey}` : null;

  useEffect(() => {
    setActive(-1);
  }, [contextKey]);

  useEffect(() => {
    if (context?.kind !== 'value' || valueKey === null) return undefined;
    const cached = cache.current.get(valueKey);
    if (cached !== undefined) {
      setValues({ key: valueKey, response: cached, error: false });
      return undefined;
    }
    const controller = new AbortController();
    const timer = setTimeout(() => {
      suggestLogValues(
        {
          field: context.field,
          prefix: context.prefix.slice(0, 256),
          dsl: contextDsl,
          time_range: timeRange,
          limit: VALUE_LIMIT,
          ...(engine === undefined ? {} : { engine }),
        },
        { signal: controller.signal },
      ).then(
        (response) => {
          cache.current.set(valueKey, response);
          setValues({ key: valueKey, response, error: false });
        },
        () => {
          // 모르는 필드(아직 다 치지 않은 이름) 등은 후보 없음으로 둔다 — 검색창을 막지 않는다. 실행하면 검색이 오류를 보인다.
          if (!controller.signal.aborted) setValues({ key: valueKey, response: null, error: true });
        },
      );
    }, VALUE_DEBOUNCE_MS);
    return () => {
      clearTimeout(timer);
      controller.abort();
    };
    // context는 valueKey가 대표한다.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [valueKey, contextDsl, timeRange.from, timeRange.to, engine]);

  const items: Item[] = useMemo(() => {
    if (context === null) return [];
    if (context.kind === 'field') {
      return rankFields(fields, context.prefix, FIELD_LIMIT).map((field) => ({
        kind: 'field' as const,
        name: field.name,
        hint: field.description ?? field.type,
      }));
    }
    if (values === null || values.key !== valueKey || values.response === null) return [];
    return values.response.values.map((suggestion) => ({
      kind: 'value' as const,
      value: String(suggestion.value),
      count: suggestion.count,
      ...(suggestion.label === undefined ? {} : { label: suggestion.label }),
    }));
  }, [context, fields, values, valueKey]);

  // 이미 다 친 값과 같은 후보 하나만 남았으면 고를 것이 없다 — 목록이 결과를 가리지 않게 닫는다.
  const exhausted =
    items.length === 1 &&
    context !== null &&
    ((items[0]?.kind === 'value' && items[0].value === context.prefix) || (items[0]?.kind === 'field' && items[0].name === context.prefix));
  const open = focused && context !== null && dismissed !== contextKey && items.length > 0 && !exhausted;

  const pick = (item: Item, at: CompletionContext): void => {
    const next = applyCompletion(value, at, item.kind === 'field' ? { kind: 'field', name: item.name } : { kind: 'value', value: item.value });
    onChange(next.text);
    setCaret(next.caret);
    focusInput(next.caret);
  };

  const onKeyDown = (event: KeyboardEvent<HTMLTextAreaElement>): boolean => {
    if (!open || context === null || event.nativeEvent.isComposing) return false;
    if (event.key === 'ArrowDown') {
      setActive((current) => (current + 1) % items.length);
      return true;
    }
    if (event.key === 'ArrowUp') {
      setActive((current) => (current <= 0 ? items.length - 1 : current - 1));
      return true;
    }
    if (event.key === 'Escape') {
      setDismissed(contextKey);
      return true;
    }
    // Enter는 후보를 골랐을 때(화살표로)만 넣는다. 고르지 않았으면 검색 실행 그대로 — 실행이 늘 Enter 한 번이게.
    if ((event.key === 'Enter' && active >= 0) || (event.key === 'Tab' && !event.shiftKey)) {
      const item = items[active >= 0 ? active : 0];
      if (item === undefined) return false;
      pick(item, context);
      return true;
    }
    return false;
  };

  const complete = values?.key === valueKey ? values?.response : null;
  const overlay = open ? (
    <div className="qa-list" role="listbox" aria-label={context?.kind === 'field' ? '필드 이름 후보' : '값 후보'}>
      <div className="qa-list__head">
        {context?.kind === 'field' ? '필드' : `${sanitizeCell(context?.kind === 'value' ? context.field : '') ?? ''} 값 · 건수 상위`}
        <span className="qa-list__keys">↑↓ 고르기 · Tab 넣기 · Esc 닫기</span>
      </div>
      {items.map((item, index) => (
        <button
          key={item.kind === 'field' ? `f:${item.name}` : `v:${item.value}`}
          type="button"
          role="option"
          aria-selected={index === active}
          className={index === active ? 'qa-item qa-item--active' : 'qa-item'}
          // 마우스를 누르는 순간 입력 칸이 포커스를 잃지 않게 한다(눌러도 목록이 닫히지 않는다).
          onMouseDown={(event) => event.preventDefault()}
          onClick={() => context !== null && pick(item, context)}
        >
          {item.kind === 'field' ? (
            <>
              <code className="qa-item__name">{item.name}</code>
              <span className="qa-item__hint">{sanitizeCell(item.hint)}</span>
            </>
          ) : (
            <>
              <span className="qa-item__name">{sanitizeCell(item.label ?? item.value)}</span>
              {item.label !== undefined && <code className="qa-item__code">{sanitizeCell(item.value)}</code>}
              <span className="qa-item__count">{item.count.toLocaleString('ko-KR')}</span>
            </>
          )}
        </button>
      ))}
      {context?.kind === 'value' && complete !== null && complete !== undefined && !complete.complete && (
        <div className="qa-list__foot">후보를 다 보지 못했다({reasonText(complete.reason)}). 값은 그대로 쳐도 된다.</div>
      )}
    </div>
  ) : null;

  return { onKeyDown, onCaret: setCaret, onFocusChange: setFocused, overlay };
}

function reasonText(reason: ValueSuggestResponse['reason']): string {
  switch (reason) {
    case 'timeout':
      return '2초 안에 세지 못했다';
    case 'scan_limit':
      return '훑는 상한에 닿았다';
    case 'prefix_sampled':
      return '상위 100개 안에서만 골랐다';
    case 'not_aggregatable':
      return '이 필드는 셀 수 없다';
    case null:
      return '상한';
  }
}

/**
 * 맨 값 알약 — 서버 파서가 정한 "어느 필드에서 찾는가". 필드 하나를 누르면 그 자리를 `필드 = 값`으로 고정한다.
 * 입력을 멈춘 뒤 묻고, 해석이 실패하면(치는 중) 알약을 지운다 — 오류는 실행할 때 검색이 보인다.
 */
export function BareValueHints({
  dsl,
  labelOf,
  onPin,
}: {
  readonly dsl: string;
  readonly labelOf: (field: string) => string;
  readonly onPin: (bare: BareValue, field: string) => void;
}) {
  const [bare, setBare] = useState<{ dsl: string; values: readonly BareValue[] }>({ dsl: '', values: [] });
  useEffect(() => {
    if (dsl.trim().length === 0) {
      setBare({ dsl, values: [] });
      return undefined;
    }
    const controller = new AbortController();
    const timer = setTimeout(() => {
      parseQueryDsl(dsl, { signal: controller.signal }).then(
        (response) => setBare({ dsl, values: response.bare_values ?? [] }),
        () => {
          if (!controller.signal.aborted) setBare({ dsl, values: [] });
        },
      );
    }, PARSE_DEBOUNCE_MS);
    return () => {
      clearTimeout(timer);
      controller.abort();
    };
  }, [dsl]);

  if (bare.dsl !== dsl || bare.values.length === 0) return null;
  return (
    <div className="qa-bare" aria-label="필드 없이 넣은 값의 해석">
      {bare.values.map((item) => (
        <div key={`${item.line}:${item.column}`} className="qa-bare__row">
          <code className="qa-bare__value">{sanitizeCell(item.value)}</code>
          <span className="qa-bare__lead">다음 필드에서 찾음:</span>
          {item.fields.map((field) => (
            <button
              key={field}
              type="button"
              className="qa-bare__field"
              title={`${field}에서만 찾기 — 검색창의 이 값을 '${field} = 값'으로 바꾼다`}
              onClick={() => onPin(item, field)}
            >
              {labelOf(field)}
            </button>
          ))}
          <span className="qa-bare__hint">하나를 누르면 그 필드에서만 찾는다</span>
        </div>
      ))}
    </div>
  );
}
