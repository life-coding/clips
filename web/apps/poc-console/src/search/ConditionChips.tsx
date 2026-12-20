/**
 * 필터 알약 줄 (docs/ui/search.md §3.5, J8 Discover 방식).
 *
 * - 범위도 알약으로 보인다 — 범위 고르기와 알약은 같은 상태다(§3.2). 범위 알약은 지우기만 있다.
 * - 조건 알약은 누르면 메뉴: **제외로 뒤집기 · 잠시 끄기 · 삭제**. × 는 바로 지운다.
 * - 맨 앞 "필터 추가"는 필드·연산자·값으로 알약을 직접 만든다(Discover의 + 필터). 값은 필드 타입으로 바꾸고,
 *   코드값 필드는 사전 라벨로도 적을 수 있다(라벨 → 코드).
 */
import { useState, type ReactNode } from 'react';
import type { FieldDescriptor } from '@web/api-client';
import { FilterBar, FilterPill, Icon, Popover, sanitizeCell, usePopover } from '@web/design-system';
import {
  DEVICE_TYPE_DICTIONARY,
  MODULE_DICTIONARY,
  entryName,
  labelOf,
  type DictionaryMap,
} from './catalog.ts';
import { displayText } from './FieldValue.tsx';
import { isValidFieldName, type ChipValue, type ConditionChip, type SearchScope } from './query.ts';

export interface ConditionChipsProps {
  readonly scope: SearchScope;
  readonly chips: readonly ConditionChip[];
  readonly dictionaries: DictionaryMap;
  readonly fieldsByName: ReadonlyMap<string, FieldDescriptor>;
  /** "필터 추가"에서 고를 수 있는 필드(조건을 걸 수 있는 것). */
  readonly fields: readonly FieldDescriptor[];
  readonly onScopeChange: (scope: SearchScope) => void;
  readonly onChipsChange: (chips: readonly ConditionChip[]) => void;
  readonly onAdd: (field: string, value: ChipValue, exclude: boolean) => void;
  /** 줄 끝(보낸 DSL 보기 등). */
  readonly trailing?: ReactNode;
}

/** 직접 적은 값 상한. 칩 값 상한(state.ts)과 같다. */
const MAX_VALUE_LENGTH = 1024;

/**
 * 적은 글자를 필드 타입의 칩 값으로 바꾼다. 못 바꾸면 이유.
 * 코드값 필드는 사전의 라벨·표시 이름과 같으면 그 코드로 바꾼다(화면에 보이는 글자로 조건을 걸 수 있게).
 */
export function parseFilterValue(
  field: FieldDescriptor | undefined,
  text: string,
  dictionaries: DictionaryMap,
): { readonly value: ChipValue } | { readonly error: string } {
  const trimmed = text.trim();
  if (trimmed.length === 0) return { error: '값을 적는다.' };
  if (trimmed.length > MAX_VALUE_LENGTH) return { error: `값은 ${MAX_VALUE_LENGTH}자까지다.` };
  const dictionaryName = field?.label_dictionary;
  if (dictionaryName != null) {
    const lower = trimmed.toLowerCase();
    const entry = dictionaries
      .get(dictionaryName)
      ?.entries.find((candidate) => candidate.label.toLowerCase() === lower || entryName(candidate).toLowerCase() === lower);
    if (entry !== undefined) return { value: entry.code };
  }
  switch (field?.type) {
    case 'int32':
    case 'int64':
    case 'double': {
      const number = Number(trimmed);
      return Number.isFinite(number) ? { value: number } : { error: '숫자가 아니다.' };
    }
    case 'bool':
      if (trimmed === 'true' || trimmed === 'false') return { value: trimmed === 'true' };
      return { error: 'true 또는 false로 적는다.' };
    default:
      return { value: trimmed };
  }
}

function AddFilter({
  fields,
  fieldsByName,
  dictionaries,
  onAdd,
}: {
  readonly fields: readonly FieldDescriptor[];
  readonly fieldsByName: ReadonlyMap<string, FieldDescriptor>;
  readonly dictionaries: DictionaryMap;
  readonly onAdd: (field: string, value: ChipValue, exclude: boolean) => void;
}) {
  const popover = usePopover();
  const [name, setName] = useState('');
  const [operator, setOperator] = useState<'is' | 'not'>('is');
  const [text, setText] = useState('');
  const [error, setError] = useState<string | null>(null);
  const listId = 'disc-addfilter-fields';

  const submit = (): void => {
    const fieldName = name.trim();
    if (!isValidFieldName(fieldName)) {
      setError('필드 이름이 올바르지 않다.');
      return;
    }
    const field = fieldsByName.get(fieldName);
    if (field?.searchable === false) {
      setError('이 필드로는 조건을 걸 수 없다(searchable=false).');
      return;
    }
    const parsed = parseFilterValue(field, text, dictionaries);
    if ('error' in parsed) {
      setError(parsed.error);
      return;
    }
    onAdd(fieldName, parsed.value, operator === 'not');
    setName('');
    setText('');
    setError(null);
    popover.close();
  };

  return (
    <>
      <button
        ref={popover.anchor}
        type="button"
        className="ds-button ds-button--empty disc-addfilter"
        aria-haspopup="dialog"
        aria-expanded={popover.open}
        onClick={popover.toggle}
      >
        <Icon name="plus" size="sm" />
        필터 추가
      </button>
      <Popover open={popover.open} onClose={popover.close} anchor={popover.anchor} label="필터 추가" width={360}>
        <form
          className="disc-addfilter__form"
          onSubmit={(event) => {
            event.preventDefault();
            submit();
          }}
        >
          <div className="disc-addfilter__row">
            <label className="ds-field disc-addfilter__field">
              <span>필드</span>
              <input
                className="ds-input"
                list={listId}
                value={name}
                maxLength={128}
                placeholder="action"
                onChange={(event) => setName(event.target.value)}
              />
            </label>
            <label className="ds-field">
              <span>연산자</span>
              <select className="ds-select" value={operator} onChange={(event) => setOperator(event.target.value === 'not' ? 'not' : 'is')}>
                <option value="is">같다</option>
                <option value="not">같지 않다</option>
              </select>
            </label>
          </div>
          <datalist id={listId}>
            {fields.map((field) => (
              <option key={field.name} value={field.name} />
            ))}
          </datalist>
          <label className="ds-field">
            <span>값</span>
            <input className="ds-input" value={text} maxLength={MAX_VALUE_LENGTH} onChange={(event) => setText(event.target.value)} />
          </label>
          {error !== null && (
            <p className="ds-text-critical disc-addfilter__error" role="alert">
              {error}
            </p>
          )}
          <div className="ds-popover__foot">
            <span className="disc-addfilter__spacer" />
            <button type="button" className="ds-button ds-button--secondary" onClick={popover.close}>
              취소
            </button>
            <button type="submit" className="ds-button">
              추가
            </button>
          </div>
        </form>
      </Popover>
    </>
  );
}

export function ConditionChips({
  scope,
  chips,
  dictionaries,
  fieldsByName,
  fields,
  onScopeChange,
  onChipsChange,
  onAdd,
  trailing,
}: ConditionChipsProps) {
  const deviceTypes = dictionaries.get(DEVICE_TYPE_DICTIONARY);
  const modules = dictionaries.get(MODULE_DICTIONARY);
  const update = (id: string, change: Partial<ConditionChip>): void =>
    onChipsChange(chips.map((chip) => (chip.id === id ? { ...chip, ...change } : chip)));

  return (
    <FilterBar
      label="조건 칩"
      add={<AddFilter fields={fields} fieldsByName={fieldsByName} dictionaries={dictionaries} onAdd={onAdd} />}
      trailing={trailing}
    >
      {scope.deviceTypes.map((code) => {
        const label = `device_type: ${sanitizeCell(labelOf(deviceTypes, code) ?? code) ?? ''}`;
        return (
          <FilterPill
            key={`d${code}`}
            kind="범위"
            label={label}
            removeLabel={`${label} 범위 지우기`}
            onRemove={() => onScopeChange({ ...scope, deviceTypes: scope.deviceTypes.filter((value) => value !== code) })}
          />
        );
      })}
      {scope.categories.map((category) => {
        const label = `category: ${sanitizeCell(category) ?? ''}`;
        return (
          <FilterPill
            key={`c${category}`}
            kind="범위"
            label={label}
            removeLabel={`${label} 범위 지우기`}
            onRemove={() => onScopeChange({ ...scope, categories: scope.categories.filter((value) => value !== category) })}
          />
        );
      })}
      {scope.modules.map((code) => {
        const label = `module_id: ${`${code} ${sanitizeCell(labelOf(modules, code) ?? '') ?? ''}`.trim()}`;
        return (
          <FilterPill
            key={`m${code}`}
            kind="범위"
            label={label}
            removeLabel={`${label} 범위 지우기`}
            onRemove={() => onScopeChange({ ...scope, modules: scope.modules.filter((value) => value !== code) })}
          />
        );
      })}
      {chips.map((chip) => {
        const { text } = displayText(fieldsByName.get(chip.field), chip.value, dictionaries);
        const label = `${chip.field}: ${text ?? '(값 없음)'}`;
        const full = `${chip.exclude ? 'NOT ' : ''}${label}`;
        return (
          <FilterPill
            key={chip.id}
            label={label}
            negated={chip.exclude}
            disabled={!chip.enabled}
            onRemove={() => onChipsChange(chips.filter((other) => other.id !== chip.id))}
            actions={[
              {
                key: 'flip',
                label: chip.exclude ? '포함으로 뒤집기' : '제외로 뒤집기',
                ariaLabel: `${full} ${chip.exclude ? '포함으로 뒤집기' : '제외로 뒤집기'}`,
                icon: chip.exclude ? 'plus' : 'minus',
                onSelect: () => update(chip.id, { exclude: !chip.exclude }),
              },
              {
                key: 'toggle',
                label: chip.enabled ? '잠시 끄기' : '다시 켜기',
                ariaLabel: `${full} ${chip.enabled ? '끄기' : '켜기'}`,
                icon: chip.enabled ? 'eye-off' : 'eye',
                onSelect: () => update(chip.id, { enabled: !chip.enabled }),
              },
              {
                key: 'delete',
                label: '삭제',
                ariaLabel: `${full} 삭제`,
                icon: 'trash-2',
                danger: true,
                onSelect: () => onChipsChange(chips.filter((other) => other.id !== chip.id)),
              },
            ]}
          />
        );
      })}
    </FilterBar>
  );
}
