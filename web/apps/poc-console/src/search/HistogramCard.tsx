/**
 * 시간 히스토그램 패널 (docs/ui/search.md §3.6, J8 Discover 방식) — 건수 막대 + 쌓기 분할, 끌어서 기간 좁히기, 막대 누르기, 숨기기.
 *
 * 머리줄 하나: 간격·합계 | 분할 고르기 · 차트 숨기기. 아래에 막대와 시간 축.
 * 문서 목록과 **따로 요청**한다(먼저 그려져도 된다). 숨기면 요청하지 않는다 — 한 화면이 여는 쿼리 수를 줄이는 자리다(§4.3).
 */
import type { FieldDescriptor, StatsMeta, TimeRange } from '@web/api-client';
import { formatNumber } from '@web/api-client';
import { HelpTip, Icon, MAX_SERIES, ProblemView, Skeleton, StackedHistogram } from '@web/design-system';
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

/** 축 눈금: 간격이 하루 미만이면 시:분, 아니면 월-일. */
function tickFormatter(intervalMs: number): (ms: number) => string {
  return (ms) => {
    const date = new Date(ms);
    const pad = (n: number): string => String(n).padStart(2, '0');
    if (intervalMs < 86_400_000) return `${pad(date.getHours())}:${pad(date.getMinutes())}`;
    return `${pad(date.getMonth() + 1)}-${pad(date.getDate())}`;
  };
}

function formatInterval(ms: number): string {
  if (ms < 3_600_000) return `${Math.round(ms / 60_000)}분`;
  if (ms < 86_400_000) return `${Math.round(ms / 3_600_000)}시간`;
  return `${Math.round(ms / 86_400_000)}일`;
}

/** 막대 높이. 결과 표가 화면 대부분을 쓰도록 낮게 둔다(촘촘함, J4). */
const HISTOGRAM_HEIGHT = 88;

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
  const notes = [
    ...(histogram?.hasOther === true ? [`상위 ${MAX_SERIES - 1}개 밖은 "기타"`] : []),
    ...(props.seriesLimited ? ['계열 수 상한에 닿아 일부 계열이 빠졌을 수 있다'] : []),
  ];

  return (
    <section className={props.collapsed ? 'disc-chart disc-chart--collapsed' : 'disc-chart'} aria-label="히스토그램">
      <div className="disc-chart__head">
        <span className="disc-chart__stat">
          {histogram === null || props.collapsed ? (
            '히스토그램'
          ) : (
            <>
              간격 <strong>{formatInterval(histogram.intervalMs)}</strong>
              <span className="disc-chart__dot" aria-hidden="true">·</span>
              막대 합계 <strong>{total === null || total === undefined ? '—' : formatNumber(total)}</strong>
            </>
          )}
        </span>
        {!props.collapsed && (
          <HelpTip label="히스토그램 도움말">
            막대를 누르면 그 구간, 끌면 그 기간으로 좁힌다. 빈 구간은 0이다(서버는 빈 버킷을 보내지 않는다).
            {props.meta !== null && ` 응답 ${formatNumber(props.meta.took_ms)} ms.`}
            {notes.length > 0 && ` ${notes.join(' · ')}.`}
          </HelpTip>
        )}
        {props.seriesLimited && <span className="disc-chart__warn">일부 계열 빠짐</span>}
        <span className="disc-chart__spacer" />
        <label className="disc-chart__split">
          <span>분할</span>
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
            <option value={PRESET_VALUE}>범위 기본 ({props.presetSplit ?? '분할 없음'})</option>
            <option value={NONE_VALUE}>분할 없음</option>
            {props.split.kind === 'field' && !props.splitOptions.some((field) => field.name === effectiveSplit) && (
              <option value={props.split.field}>{props.split.field}</option>
            )}
            {props.splitOptions.map((field) => (
              <option key={field.name} value={field.name}>
                {field.name}
              </option>
            ))}
          </select>
        </label>
        <button
          type="button"
          className="ds-iconbutton"
          aria-pressed={!props.collapsed}
          aria-label={props.collapsed ? '차트 보이기' : '차트 숨기기'}
          title={props.collapsed ? '차트 보이기' : '차트 숨기기 (숨긴 동안은 요청하지 않는다)'}
          onClick={props.onToggleCollapsed}
        >
          <Icon name="chart-column" />
        </button>
      </div>
      {!props.collapsed && (
        <div className="disc-chart__body">
          {props.error !== null && <ProblemView error={props.error} />}
          {props.pending && histogram === null && <Skeleton block label="히스토그램을 세는 중" />}
          {histogram !== null && (
            <StackedHistogram
              height={HISTOGRAM_HEIGHT}
              bars={histogram.buckets}
              series={histogram.series.map((series) => ({
                key: series.key,
                label: displayText(splitField, series.value, props.dictionaries).text ?? '(값 없음)',
              }))}
              otherKey={histogram.hasOther ? OTHER_KEY : undefined}
              formatTime={formatTime}
              formatTick={tickFormatter(histogram.intervalMs)}
              formatCount={(value) => formatNumber(value)}
              onSelect={(first, last) => {
                const range = rangeOfBuckets(histogram, props.timeRange, first, last);
                if (range !== null) props.onSelectRange(range);
              }}
            />
          )}
        </div>
      )}
    </section>
  );
}
