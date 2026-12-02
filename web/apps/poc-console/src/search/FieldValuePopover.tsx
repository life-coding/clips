/**
 * 필드 값 팝오버 (docs/ui/search.md §3.4).
 *
 * - 화면에 받은 문서 일부로 세지 않고 **실제 집계**(`stats/query` + `top_n`)를 한다. 현재 기간·범위·조건 그대로다.
 * - 상위 10개와 비율. 비율의 분모는 같은 조건의 전체 건수(`count`)다. 모르면 비율을 "—"로 둔다.
 * - 스캔 상한에 걸리면 서버가 거절한다(H1). 표본 집계는 없다(G4 (a)) — "범위나 기간을 좁히세요"를 보여준다.
 * - `aggregatable=false`면 요청하지 않고 이유를 보여준다. 엔진이 못 하면(422 unsupported-capability) 서버의 이유를 보여준다.
 * - 결과는 조건이 바뀌기 전까지 캐시한다. 같은 필드를 다시 눌러도 쿼리하지 않는다(§3.4).
 */
import { useEffect, useState } from 'react';
import {
  ApiError,
  PROBLEM_TYPES,
  formatNumber,
  queryStats,
  type FieldDescriptor,
  type StatsMeta,
  type StatsRequest,
  type StatsResult,
} from '@web/api-client';
import { Button, ProblemView, QueryMetaBar } from '@web/design-system';
import type { DictionaryMap } from './catalog.ts';
import { FieldValue } from './FieldValue.tsx';
import type { ChipValue } from './query.ts';

/** 팝오버가 보여주는 상위 값 수 (§3.4 Top 10). */
export const TOP_VALUES = 10;

export interface TopValue {
  readonly value: ChipValue;
  readonly count: number | null;
}

export interface PopoverResult {
  readonly values: readonly TopValue[];
  readonly meta: StatsMeta;
}

/** 조건 지문 → (필드 → 결과). 조건이 바뀌면 호출자가 통째로 버린다. */
export type PopoverCache = Map<string, PopoverResult>;

export interface FieldValuePopoverProps {
  readonly field: FieldDescriptor;
  /** 지금 조건의 top_n 요청. 집계 정의만 이 컴포넌트가 채운다. */
  readonly buildRequest: (field: string) => StatsRequest;
  /** 같은 조건의 전체 건수. 비율의 분모다. `null`이면 모른다. */
  readonly total: number | null;
  readonly dictionaries: DictionaryMap;
  readonly cache: PopoverCache;
  readonly onAdd: (value: ChipValue, exclude: boolean) => void;
  readonly onClose: () => void;
}

function toChipValue(value: unknown): ChipValue {
  if (value === null || value === undefined) return null;
  if (typeof value === 'string' || typeof value === 'number' || typeof value === 'boolean') return value;
  // 목록 값 등 칩으로 적을 수 없는 값은 글자로 바꿔 둔다. 조건으로는 쓰지 못할 수 있고, 그때는 서버가 이유를 준다.
  return JSON.stringify(value);
}

function readTopValues(field: string, result: StatsResult): TopValue[] {
  const dimension = result.columns.findIndex((column) => column.name === field);
  const metric = result.columns.findIndex((column) => column.role === 'metric');
  return result.rows.map((row) => {
    const count = row[metric];
    return {
      value: toChipValue(row[dimension]),
      count: typeof count === 'number' && Number.isFinite(count) ? count : null,
    };
  });
}

function Reason({ error }: { readonly error: unknown }) {
  if (error instanceof ApiError && error.problem?.type === PROBLEM_TYPES.limitExceeded) {
    return (
      <>
        <p className="search-popover__note" role="status">
          실행 상한에 걸려 서버가 집계를 거절했다. <strong>범위나 기간을 좁히세요.</strong> (표본 집계는 없다 — G4)
        </p>
        <ProblemView error={error} />
      </>
    );
  }
  if (error instanceof ApiError && error.problem?.type === PROBLEM_TYPES.unsupportedCapability) {
    return (
      <>
        <p className="search-popover__note" role="status">
          이 엔진은 이 필드를 집계하지 못한다.
        </p>
        <ProblemView error={error} />
      </>
    );
  }
  return <ProblemView error={error} />;
}

export function FieldValuePopover({
  field,
  buildRequest,
  total,
  dictionaries,
  cache,
  onAdd,
  onClose,
}: FieldValuePopoverProps) {
  const aggregatable = field.aggregatable !== false;
  const [result, setResult] = useState<PopoverResult | null>(() => cache.get(field.name) ?? null);
  const [error, setError] = useState<unknown>(null);

  useEffect(() => {
    if (!aggregatable) return undefined;
    const cached = cache.get(field.name);
    if (cached !== undefined) {
      setResult(cached);
      setError(null);
      return undefined;
    }
    const controller = new AbortController();
    setResult(null);
    setError(null);
    queryStats(buildRequest(field.name), { signal: controller.signal }).then(
      (response) => {
        if (controller.signal.aborted) return;
        const next = { values: readTopValues(field.name, response.result), meta: response.meta };
        cache.set(field.name, next);
        setResult(next);
      },
      (cause: unknown) => {
        // 팝오버를 닫거나 조건이 바뀌어 끊은 요청은 오류가 아니다.
        if (controller.signal.aborted) return;
        setError(cause);
      },
    );
    return () => controller.abort();
  }, [aggregatable, buildRequest, cache, field.name]);

  return (
    <div className="search-popover" role="dialog" aria-label={`${field.name} 값 분포`}>
      <div className="search-popover__head">
        <strong>{field.name}</strong>
        <Button variant="secondary" onClick={onClose}>
          닫기
        </Button>
      </div>
      <p className="ds-card__hint">상위 {TOP_VALUES}개 · 현재 기간·범위·조건 그대로 집계</p>
      {!aggregatable && (
        <p className="search-popover__note" role="status">
          이 필드는 집계할 수 없다(aggregatable=false). 엔진이 값 분포를 낼 수 없는 필드라 요청하지 않는다.
        </p>
      )}
      {aggregatable && error !== null && <Reason error={error} />}
      {aggregatable && error === null && result === null && (
        <p className="ds-card__hint" role="status">
          집계 중…
        </p>
      )}
      {result !== null && (
        <>
          <QueryMetaBar meta={result.meta} />
          {result.values.length === 0 ? (
            <p className="ds-card__hint">이 조건에서 값이 없다.</p>
          ) : (
            <ul className="search-popover__values">
              {result.values.map((entry, at) => {
                const ratio = entry.count !== null && total !== null && total > 0 ? entry.count / total : null;
                return (
                  <li key={`${String(entry.value)}-${at}`}>
                    <span className="search-popover__value">
                      <FieldValue
                        name={field.name}
                        field={field}
                        value={entry.value}
                        dictionaries={dictionaries}
                      />
                    </span>
                    <span className="search-count" title="건수">
                      {formatNumber(entry.count)}
                    </span>
                    <span className="search-count" title={ratio === null ? '전체 건수를 모른다' : '전체 대비'}>
                      {ratio === null ? '—' : `${(ratio * 100).toFixed(1)}%`}
                    </span>
                    {/* 두 번째 줄: 비율 막대와 동작. 좁은 왼쪽 패널에서도 값이 잘리지 않게 줄을 나눈다. */}
                    <span className="search-popover__bar" aria-hidden="true">
                      <span style={{ width: `${Math.round((ratio ?? 0) * 100)}%` }} />
                    </span>
                    <button
                      type="button"
                      className="search-iconbutton"
                      aria-label={`${field.name} 포함`}
                      title="이 값을 포함하는 조건 칩을 더한다"
                      onClick={() => onAdd(entry.value, false)}
                    >
                      + 포함
                    </button>
                    <button
                      type="button"
                      className="search-iconbutton"
                      aria-label={`${field.name} 제외`}
                      title="이 값을 제외하는 조건 칩을 더한다"
                      onClick={() => onAdd(entry.value, true)}
                    >
                      − 제외
                    </button>
                  </li>
                );
              })}
            </ul>
          )}
        </>
      )}
    </div>
  );
}
