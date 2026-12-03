/**
 * 히스토그램 카드 (docs/ui/search.md §3.6) — 건수 막대 + 쌓기 분할, 드래그로 기간 확대, 막대 클릭, 접기.
 *
 * 문서 목록과 **따로 요청**한다(먼저 그려져도 된다). 접으면 요청하지 않는다 — 한 화면이 여는 쿼리 수를
 * 줄이는 자리다(§4.3).
 */
import type { FieldDescriptor, StatsMeta, TimeRange } from '@web/api-client';
import {
  Button,
  Card,
  MAX_SERIES,
  ProblemView,
  QueryMetaBar,
  Skeleton,
  StackedHistogram,
} from '@web/design-system';
import type { DictionaryMap } from './catalog.ts';
import { displayText } from './FieldValue.tsx';
import { OTHER_KEY, rangeOfBuckets, type Histogram } from './histogram.ts';
import type { SplitChoice } from './state.ts';

export interface HistogramCardProps {
  readonly histogram: Histogram | null;
  readonly meta: StatsMeta | null;
  readonly pending: boolean;
  readonly error: unknown;
  readonly collapsed: boolean;
  readonly onToggleCollapsed: () => void;
  readonly split: SplitChoice;
  /** 프리셋이 고른 분할. `null`이면 프리셋도 분할하지 않는다. */
  readonly presetSplit: string | null;
  readonly splitOptions: readonly FieldDescriptor[];
  readonly onSplitChange: (choice: SplitChoice) => void;
  /** 분할이 실제로 쓰는 필드. */
  readonly effectiveSplit: string | null;
  readonly timeRange: TimeRange;
  readonly onSelectRange: (range: TimeRange) => void;
  readonly dictionaries: DictionaryMap;
  readonly fieldsByName: ReadonlyMap<string, FieldDescriptor>;
  /** 분할 계열 수가 요청 상한에 닿았는가(상한 밖 계열은 응답에 없다). */
  readonly seriesLimited: boolean;
}

/** 버킷 시각 표시. 화면은 브라우저 시간대로 보인다(common.yaml §3: 저장·전송은 UTC, 표시는 화면). */
function formatTime(ms: number): string {
  return new Date(ms).toLocaleString('ko-KR', { hour12: false });
}

function formatInterval(ms: number): string {
  if (ms < 3_600_000) return `${Math.round(ms / 60_000)}분`;
  if (ms < 86_400_000) return `${Math.round(ms / 3_600_000)}시간`;
  return `${Math.round(ms / 86_400_000)}일`;
}

/** 막대 높이. 결과 표가 화면 대부분을 쓰도록 낮게 둔다(관제형 밀도, J4). */
const HISTOGRAM_HEIGHT = 72;

const PRESET_VALUE = '__preset__';
const NONE_VALUE = '__none__';

function splitValue(choice: SplitChoice): string {
  switch (choice.kind) {
    case 'preset':
      return PRESET_VALUE;
    case 'none':
      return NONE_VALUE;
    case 'field':
      return choice.field;
    default: {
      const exhaustive: never = choice;
      return String(exhaustive);
    }
  }
}

export function HistogramCard(props: HistogramCardProps) {
  const { histogram, effectiveSplit } = props;
  const splitField = effectiveSplit === null ? undefined : props.fieldsByName.get(effectiveSplit);
  const total = histogram?.buckets.reduce<number | null>(
    (sum, bucket) => (sum === null || bucket.total === null ? null : sum + bucket.total),
    0,
  );

  return (
    <Card
      title="히스토그램"
      unit="건/구간"
      meta={
        histogram === null || props.collapsed
          ? undefined
          : [
              `막대 ${histogram.buckets.length}개`,
              `간격 ${formatInterval(histogram.intervalMs)}`,
              `합계 ${total === null || total === undefined ? '— (모르는 버킷이 있다)' : total.toLocaleString('ko-KR')}`,
              ...(effectiveSplit !== null ? [`분할 ${effectiveSplit}`] : []),
              ...(histogram.hasOther ? [`상위 ${MAX_SERIES - 1}개 밖은 "기타"`] : []),
              ...(props.seriesLimited ? ['계열 수 상한에 닿아 일부 계열이 빠졌을 수 있다'] : []),
            ].join(' · ')
      }
      actions={
        <div className="search-actions">
          <label className="search-inline">
            분할
            <select
              className="ds-select"
              aria-label="히스토그램 분할"
              value={splitValue(props.split)}
              onChange={(event) => {
                const value = event.target.value;
                if (value === PRESET_VALUE) props.onSplitChange({ kind: 'preset' });
                else if (value === NONE_VALUE) props.onSplitChange({ kind: 'none' });
                else props.onSplitChange({ kind: 'field', field: value });
              }}
            >
              <option value={PRESET_VALUE}>
                범위 기본 ({props.presetSplit ?? '분할 없음'})
              </option>
              <option value={NONE_VALUE}>분할 없음</option>
              {props.split.kind === 'field' &&
                !props.splitOptions.some((field) => field.name === effectiveSplit) && (
                  <option value={props.split.field}>{props.split.field}</option>
                )}
              {props.splitOptions.map((field) => (
                <option key={field.name} value={field.name}>
                  {field.name}
                </option>
              ))}
            </select>
          </label>
          <Button variant="secondary" onClick={props.onToggleCollapsed}>
            {props.collapsed ? '펼치기' : '접기'}
          </Button>
        </div>
      }
    >
      {props.collapsed ? (
        <p className="ds-card__hint">접어 두었다. 접힌 동안은 히스토그램을 요청하지 않는다.</p>
      ) : (
        <>
          {props.error !== null && <ProblemView error={props.error} />}
          {props.pending && histogram === null && <Skeleton block label="히스토그램을 세는 중" />}
          <div className="search-histmeta">
            {props.meta !== null && <QueryMetaBar meta={props.meta} showRollup />}
            <span className="search-histmeta__hint">
              막대를 누르면 그 구간, 끌면 그 기간으로 좁힌다. 빈 구간은 0이다(서버는 빈 버킷을 보내지 않는다).
            </span>
          </div>
          {histogram !== null && (
            <>
              <StackedHistogram
                height={HISTOGRAM_HEIGHT}
                bars={histogram.buckets}
                series={histogram.series.map((series) => ({
                  key: series.key,
                  label: displayText(splitField, series.value, props.dictionaries).text ?? '(값 없음)',
                }))}
                otherKey={histogram.hasOther ? OTHER_KEY : undefined}
                formatTime={formatTime}
                onSelect={(first, last) => {
                  const range = rangeOfBuckets(histogram, props.timeRange, first, last);
                  if (range !== null) props.onSelectRange(range);
                }}
              />
            </>
          )}
        </>
      )}
    </Card>
  );
}
