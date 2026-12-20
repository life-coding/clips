/**
 * 범위 선택 (docs/ui/search.md §3.2) — 장비 유형 칩 → 카테고리 → 모듈 트리, 모듈 검색.
 *
 * - 축은 장비 유형·카테고리·모듈이다. 장비 개체(device_id) 선택은 필드 값 팝오버의 `device_id`로 한다.
 * - 장비 유형 칩은 **기간 안에 로그가 있는 유형만** 보인다(J9, A8 사용자 결정 — `device-type-chips.ts`).
 * - 항목 옆 건수는 **현재 기간만** 반영한다(조건은 빼고). 조건까지 반영하면 칩을 바꿀 때마다 트리 전체를
 *   다시 세야 하기 때문이다(§3.2). 건수 요청은 기간·엔진이 바뀔 때만 나간다.
 * - 표시 이름은 `device_type`·`module_id` 사전에서 온다. 이 파일에 장비 이름이 없다(ADR-0009).
 */
import { useMemo, useState } from 'react';
import { formatNumber, type DeviceTypePresenceResponse } from '@web/api-client';
import { ProblemView, sanitizeCell } from '@web/design-system';
import {
  DEVICE_TYPE_DICTIONARY,
  MODULE_DICTIONARY,
  buildScopeTree,
  entryName,
  scopeCount,
  type DictionaryMap,
  type ScopeCounts,
} from './catalog.ts';
import type { SearchScope } from './query.ts';
import { deviceTypeChips } from './device-type-chips.ts';

export interface ScopePanelProps {
  readonly dictionaries: DictionaryMap;
  readonly scope: SearchScope;
  /** `null`이면 아직 세지 않았거나 실패했다. 건수 자리에 "—"를 둔다(0이 아니다). */
  readonly counts: ScopeCounts | null;
  readonly countsError: unknown;
  /** 기간 안에 로그가 있는 장비 유형(H8). 받는 중이거나 실패했으면 `null`. */
  readonly presence: DeviceTypePresenceResponse | null;
  readonly presencePending: boolean;
  /** 요약 요청 오류. 있으면 사전 전체로 돌아가고 알림 한 줄을 보인다. */
  readonly presenceError: unknown;
  readonly onChange: (scope: SearchScope) => void;
}

function toggle<T>(list: readonly T[], value: T): readonly T[] {
  return list.includes(value) ? list.filter((item) => item !== value) : [...list, value];
}

function Count({ value, approximate = false }: { readonly value: number | null; readonly approximate?: boolean }) {
  return (
    <span
      className="search-count"
      title={value === null ? '아직 세지 않았다' : approximate ? '날짜 단위 요약 건수(기간보다 넓을 수 있다)' : '현재 기간의 건수'}
    >
      {value === null ? '—' : `${approximate ? '≈' : ''}${formatNumber(value)}`}
    </span>
  );
}

export function ScopePanel({
  dictionaries,
  scope,
  counts,
  countsError,
  presence,
  presencePending,
  presenceError,
  onChange,
}: ScopePanelProps) {
  const [search, setSearch] = useState('');
  const [open, setOpen] = useState<ReadonlySet<string>>(() => new Set());
  const deviceTypes = dictionaries.get(DEVICE_TYPE_DICTIONARY);
  const modules = dictionaries.get(MODULE_DICTIONARY);

  const tree = useMemo(
    () => buildScopeTree(modules, scope.deviceTypes, search),
    [modules, scope.deviceTypes, search],
  );

  const typeChips = deviceTypeChips({
    presence,
    presenceLoading: presencePending,
    presenceFailed: presenceError !== null,
    dictionary: deviceTypes,
    counts,
    selected: scope.deviceTypes,
  });

  if (deviceTypes === undefined || modules === undefined) {
    return (
      <p className="ds-card__hint">
        장비 유형·모듈 사전을 받지 못해 범위를 고를 수 없다. DSL이나 칩으로 범위를 건다.
      </p>
    );
  }

  const searching = search.trim().length > 0;
  const nothingChosen =
    scope.deviceTypes.length + scope.categories.length + scope.modules.length === 0;

  return (
    <div className="search-scope">
      <div className="search-chiprow" role="group" aria-label="장비 유형">
        <button
          type="button"
          className="search-toggle"
          aria-pressed={nothingChosen}
          onClick={() => onChange({ deviceTypes: [], categories: [], modules: [] })}
        >
          전체
        </button>
        {typeChips.chips.map((chip) => (
          <button
            key={chip.code}
            type="button"
            className={chip.present ? 'search-toggle' : 'search-toggle search-toggle--absent'}
            aria-pressed={scope.deviceTypes.includes(chip.code)}
            title={sanitizeCell(chip.title) ?? undefined}
            onClick={() => onChange({ ...scope, deviceTypes: toggle(scope.deviceTypes, chip.code) })}
          >
            {sanitizeCell(chip.label)} <Count value={chip.count} approximate={chip.approximate} />
          </button>
        ))}
        {typeChips.source === 'loading' && <span className="ds-card__hint">로그 있는 유형 확인 중…</span>}
        {typeChips.source === 'presence' && typeChips.chips.length === 0 && (
          <span className="ds-card__hint">이 기간에 저장된 로그가 없다.</span>
        )}
      </div>

      <input
        className="ds-input search-filter"
        type="search"
        placeholder="모듈 검색 (이름·코드)"
        aria-label="모듈 검색"
        value={search}
        maxLength={128}
        onChange={(event) => setSearch(event.target.value)}
      />

      {presenceError !== null && (
        <p className="ds-card__hint">로그가 있는 장비 유형을 받지 못해 사전의 모든 유형을 보인다.</p>
      )}
      {countsError !== null && <ProblemView error={countsError} />}

      <ul className="search-tree" aria-label="카테고리와 모듈">
        {tree.length === 0 && <li className="ds-card__hint">맞는 모듈이 없다.</li>}
        {tree.map((node) => {
          const key = node.category ?? '';
          const expanded = searching || open.has(key);
          const categoryCount =
            node.category === null || counts === null
              ? null
              : scopeCount(counts, 'category', scope.deviceTypes, node.category);
          return (
            <li key={key}>
              <div className="search-tree__row">
                <button
                  type="button"
                  className="search-tree__caret"
                  aria-expanded={expanded}
                  aria-label={`${node.category ?? '카테고리 없음'} 펼치기`}
                  onClick={() => setOpen((current) => new Set(toggle([...current], key)))}
                >
                  {expanded ? '▾' : '▸'}
                </button>
                {node.category === null ? (
                  <span className="search-tree__label" title="카테고리가 정해지지 않은 모듈">
                    카테고리 없음
                  </span>
                ) : (
                  <button
                    type="button"
                    className="search-toggle search-tree__label"
                    aria-pressed={scope.categories.includes(node.category)}
                    onClick={() =>
                      onChange({
                        ...scope,
                        categories: toggle(scope.categories, node.category as string),
                      })
                    }
                  >
                    {sanitizeCell(node.category)}
                  </button>
                )}
                <Count value={categoryCount} />
              </div>
              {expanded && (
                <ul>
                  {node.modules.map((entry) => {
                    const code = Number(entry.code);
                    return (
                      <li key={String(entry.code)} className="search-tree__row">
                        <button
                          type="button"
                          className="search-toggle search-tree__label"
                          aria-pressed={scope.modules.includes(code)}
                          title={`${sanitizeCell(entry.label) ?? ''} · module_id ${code}`}
                          onClick={() => onChange({ ...scope, modules: toggle(scope.modules, code) })}
                        >
                          {code} {sanitizeCell(entryName(entry))}
                        </button>
                        <Count
                          value={
                            counts === null ? null : scopeCount(counts, 'module', scope.deviceTypes, code)
                          }
                        />
                      </li>
                    );
                  })}
                </ul>
              )}
            </li>
          );
        })}
      </ul>
    </div>
  );
}
