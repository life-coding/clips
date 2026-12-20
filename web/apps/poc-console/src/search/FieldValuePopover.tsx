/**
 * 필드 상위 값 팝오버의 내용 (docs/ui/search.md §3.4, J8 Discover 모양). 팝오버 틀은 FieldPanel의 `Popover`다.
 *
 * - 기본은 **서버 집계**(`stats/query` + `top_n`)다. 현재 기간·범위·조건 그대로다. 비율의 분모는 같은 조건의 전체 건수(`count`).
 *   Discover는 받은 문서 표본(기본 500건)으로 세지만, 이 API에는 집계가 있어서 표본보다 정확한 값을 쓴다(J8 결정).
 * - 서버 집계를 쓸 수 없으면(aggregatable=false, 엔진이 그 필드를 집계하지 못함) Discover처럼 **받은 결과 페이지**로 센다.
 *   그때는 "이 페이지 N건 기준"이라고 적는다 — 전체 분포가 아니다.
 * - 스캔 상한에 걸리면 서버가 거절한다(H1). 표본 집계는 없다(G4 (a)) — "범위나 기간을 좁히세요"를 보여준다.
 * - 결과는 조건이 바뀌기 전까지 캐시한다. 같은 필드를 다시 눌러도 쿼리하지 않는다(§3.4).
 */
import { useEffect, useState } from 'react';
import {
  ApiError,
  PROBLEM_TYPES,
  formatNumber,
  queryStats,
  type FieldDescriptor,
  type LogRow,
  type StatsMeta,
  type StatsRequest,
  type StatsResult,
} from '@web/api-client';
import { Icon, ProblemView } from '@web/design-system';
import { fieldIcon, sampleTopValues, type DictionaryMap } from './catalog.ts';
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
  /** 받은 결과 페이지. 서버 집계를 못 쓸 때 여기서 센다. 아직 없으면 `null`. */
  readonly sample: readonly LogRow[] | null;
  readonly onAdd: (value: ChipValue, exclude: boolean) => void;
  /** 이 필드가 결과 표 열인가. */
  readonly selected: boolean;
  readonly onToggleColumn: () => void;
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

function isUnsupported(error: unknown): boolean {
  return error instanceof ApiError && error.problem?.type === PROBLEM_TYPES.unsupportedCapability;
}

function Reason({ error }: { readonly error: unknown }) {
  if (error instanceof ApiError && error.problem?.type === PROBLEM_TYPES.limitExceeded) {
    return (
      <>
        <p className="disc-popover__note" role="status">
          실행 상한에 걸려 서버가 집계를 거절했다. <strong>범위나 기간을 좁히세요.</strong>
        </p>
        <ProblemView error={error} />
      </>
    );
  }
  return <ProblemView error={error} />;
}

interface ValueListProps {
  readonly field: FieldDescriptor;
  readonly values: readonly TopValue[];
  /** 비율의 분모. `null`이면 비율을 "—"로 둔다. */
  readonly denominator: number | null;
  readonly dictionaries: DictionaryMap;
  readonly onAdd: (value: ChipValue, exclude: boolean) => void;
}

function ValueList({ field, values, denominator, dictionaries, onAdd }: ValueListProps) {
  if (values.length === 0) return <p className="disc-popover__note">이 조건에서 값이 없다.</p>;
  return (
    <ul className="disc-topvalues">
      {values.map((entry, at) => {
        const ratio = entry.count !== null && denominator !== null && denominator > 0 ? entry.count / denominator : null;
        return (
          <li key={`${String(entry.value)}-${at}`} className="disc-topvalue">
            <span className="disc-topvalue__value">
              <FieldValue name={field.name} field={field} value={entry.value} dictionaries={dictionaries} />
            </span>
            <span className="disc-topvalue__ratio" title={entry.count === null ? '건수를 모른다' : `${formatNumber(entry.count)}건`}>
              {ratio === null ? '—' : `${(ratio * 100).toFixed(1)}%`}
            </span>
            <span className="disc-topvalue__actions">
              <button
                type="button"
                className="ds-iconbutton ds-iconbutton--sm"
                aria-label={`${field.name} 포함`}
                title="이 값을 포함하는 필터를 더한다"
                onClick={() => onAdd(entry.value, false)}
              >
                <Icon name="plus" size="sm" />
              </button>
              <button
                type="button"
                className="ds-iconbutton ds-iconbutton--sm"
                aria-label={`${field.name} 제외`}
                title="이 값을 제외하는 필터를 더한다"
                onClick={() => onAdd(entry.value, true)}
              >
                <Icon name="minus" size="sm" />
              </button>
            </span>
            <span className="disc-topvalue__bar" aria-hidden="true">
              <span style={{ width: `${Math.round((ratio ?? 0) * 100)}%` }} />
            </span>
          </li>
        );
      })}
    </ul>
  );
}

export function FieldValuePopover({
  field,
  buildRequest,
  total,
  dictionaries,
  cache,
  sample,
  onAdd,
  selected,
  onToggleColumn,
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

  // 서버 집계를 못 쓰면 받은 페이지로 센다(Discover의 표본 방식).
  const sampled = !aggregatable || isUnsupported(error);
  const sampleValues =
    sampled && sample !== null
      ? sampleTopValues(sample, field.name, TOP_VALUES).map((entry) => ({
          value: toChipValue(entry.value),
          count: entry.count,
        }))
      : null;
  const icon = fieldIcon(field);

  return (
    <div className="disc-popover">
      <div className="ds-popover__head">
        <span className="disc-field__token" aria-hidden="true">
          {icon.glyph}
        </span>
        <span className="disc-popover__name">{field.name}</span>
        <span className="disc-popover__type">{icon.label}</span>
      </div>
      <h3 className="ds-popover__title">상위 {TOP_VALUES}개 값</h3>
      {!aggregatable && (
        <p className="disc-popover__note" role="status">
          집계할 수 없는 필드다(aggregatable=false). 서버에 묻지 않고 받은 페이지에서 센다.
        </p>
      )}
      {aggregatable && error !== null && !isUnsupported(error) && <Reason error={error} />}
      {aggregatable && isUnsupported(error) && (
        <p className="disc-popover__note" role="status">
          이 엔진은 이 필드를 집계하지 못한다. 받은 페이지에서 센다.
        </p>
      )}
      {aggregatable && error === null && result === null && (
        <p className="disc-popover__note" role="status">
          집계 중…
        </p>
      )}
      {sampleValues !== null && (
        <ValueList
          field={field}
          values={sampleValues}
          denominator={sample?.length ?? null}
          dictionaries={dictionaries}
          onAdd={onAdd}
        />
      )}
      {sampled && sample === null && <p className="disc-popover__note">받은 페이지가 없어 셀 수 없다.</p>}
      {!sampled && result !== null && (
        <ValueList field={field} values={result.values} denominator={total} dictionaries={dictionaries} onAdd={onAdd} />
      )}
      <div className="ds-popover__foot">
        <span className="disc-popover__basis">
          {sampled
            ? `이 페이지 ${formatNumber(sample?.length ?? null)}건 기준`
            : result === null
              ? '현재 조건 전체'
              : `현재 조건 전체 ${formatNumber(total)}건 · ${formatNumber(result.meta.took_ms)} ms`}
        </span>
        <button type="button" className="ds-button ds-button--secondary" onClick={onToggleColumn}>
          <Icon name={selected ? 'minus' : 'columns-3'} size="sm" />
          {selected ? '열에서 빼기' : '열로 넣기'}
        </button>
      </div>
    </div>
  );
}
