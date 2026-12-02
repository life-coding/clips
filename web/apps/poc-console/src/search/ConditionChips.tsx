/**
 * 조건 칩 (docs/ui/search.md §3.5).
 *
 * 범위도 칩으로 보인다 — 범위 선택과 칩은 같은 상태다(§3.2). 범위 칩은 지우기만 있고,
 * 클릭 조건 칩은 **제외로 뒤집기 · 잠시 끄기 · 삭제**가 있다.
 */
import { sanitizeCell } from '@web/design-system';
import type { FieldDescriptor } from '@web/api-client';
import {
  DEVICE_TYPE_DICTIONARY,
  MODULE_DICTIONARY,
  labelOf,
  type DictionaryMap,
} from './catalog.ts';
import { displayText } from './FieldValue.tsx';
import type { ConditionChip, SearchScope } from './query.ts';

export interface ConditionChipsProps {
  readonly scope: SearchScope;
  readonly chips: readonly ConditionChip[];
  readonly dictionaries: DictionaryMap;
  readonly fieldsByName: ReadonlyMap<string, FieldDescriptor>;
  readonly onScopeChange: (scope: SearchScope) => void;
  readonly onChipsChange: (chips: readonly ConditionChip[]) => void;
}

function ScopeChip({ label, onRemove }: { readonly label: string; readonly onRemove: () => void }) {
  return (
    <span className="search-chip search-chip--scope">
      <span>{label}</span>
      <button type="button" className="search-chip__action" aria-label={`${label} 범위 지우기`} onClick={onRemove}>
        ×
      </button>
    </span>
  );
}

export function ConditionChips({
  scope,
  chips,
  dictionaries,
  fieldsByName,
  onScopeChange,
  onChipsChange,
}: ConditionChipsProps) {
  const deviceTypes = dictionaries.get(DEVICE_TYPE_DICTIONARY);
  const modules = dictionaries.get(MODULE_DICTIONARY);
  const update = (id: string, change: Partial<ConditionChip>): void =>
    onChipsChange(chips.map((chip) => (chip.id === id ? { ...chip, ...change } : chip)));

  const empty = chips.length + scope.deviceTypes.length + scope.categories.length + scope.modules.length === 0;
  if (empty) {
    return (
      <p className="ds-card__hint">
        조건 칩이 없다. 필드 값을 눌러 포함·제외 칩을 더하거나 왼쪽에서 범위를 고른다.
      </p>
    );
  }

  return (
    <div className="search-chiprow" aria-label="조건 칩">
      {scope.deviceTypes.map((code) => (
        <ScopeChip
          key={`d${code}`}
          label={`device_type = ${sanitizeCell(labelOf(deviceTypes, code) ?? code) ?? ''}`}
          onRemove={() =>
            onScopeChange({ ...scope, deviceTypes: scope.deviceTypes.filter((value) => value !== code) })
          }
        />
      ))}
      {scope.categories.map((category) => (
        <ScopeChip
          key={`c${category}`}
          label={`category = ${sanitizeCell(category) ?? ''}`}
          onRemove={() =>
            onScopeChange({ ...scope, categories: scope.categories.filter((value) => value !== category) })
          }
        />
      ))}
      {scope.modules.map((code) => (
        <ScopeChip
          key={`m${code}`}
          label={`module_id = ${code} ${sanitizeCell(labelOf(modules, code) ?? '') ?? ''}`.trim()}
          onRemove={() => onScopeChange({ ...scope, modules: scope.modules.filter((value) => value !== code) })}
        />
      ))}
      {chips.map((chip) => {
        const { text } = displayText(fieldsByName.get(chip.field), chip.value, dictionaries);
        const valueText = text ?? '(값 없음)';
        const label = `${chip.exclude ? '¬ ' : ''}${chip.field} = ${valueText}`;
        return (
          <span
            key={chip.id}
            className={`search-chip${chip.exclude ? ' search-chip--exclude' : ''}${chip.enabled ? '' : ' search-chip--off'}`}
            title={chip.enabled ? label : `${label} (꺼짐 — 질의에 넣지 않는다)`}
          >
            <span>{label}</span>
            <button
              type="button"
              className="search-chip__action"
              aria-label={`${label} 제외로 뒤집기`}
              title={chip.exclude ? '포함으로 뒤집기' : '제외로 뒤집기'}
              onClick={() => update(chip.id, { exclude: !chip.exclude })}
            >
              ±
            </button>
            <button
              type="button"
              className="search-chip__action"
              aria-label={`${label} ${chip.enabled ? '끄기' : '켜기'}`}
              aria-pressed={!chip.enabled}
              title={chip.enabled ? '잠시 끄기' : '다시 켜기'}
              onClick={() => update(chip.id, { enabled: !chip.enabled })}
            >
              {chip.enabled ? '⏸' : '▶'}
            </button>
            <button
              type="button"
              className="search-chip__action"
              aria-label={`${label} 삭제`}
              title="삭제"
              onClick={() => onChipsChange(chips.filter((other) => other.id !== chip.id))}
            >
              ×
            </button>
          </span>
        );
      })}
    </div>
  );
}
