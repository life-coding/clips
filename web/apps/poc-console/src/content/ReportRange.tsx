/**
 * 보고서 기간 고르개(J38): **어제 · 지난주 · 지난달 · 직접 지정**을 늘 모두 보인다(A25 — 일간·주간·월간 화면을 하나로 합쳤다).
 *
 * - 프리셋을 누르면 그 달력 기간을 절대 `from`·`to`로 적는다(공유한 링크가 같은 기간을 연다).
 * - 직접 지정은 날 단위 두 칸(시작 날·끝 날, 끝 날 포함)과 "적용"이다. 칸을 바꾸는 동안에는 질의하지 않는다 — 적용할 때 한 번.
 *   화면 `max_range`를 넘거나 끝이 시작보다 앞이면 칸 옆에 이유를 적고 적용하지 않는다.
 * - 주소의 기간이 굴러가는 기간(`range=7d`, 드릴다운·옛 링크)이면 그대로 두고 "지난 7d" 칩으로 보인다. × = 화면 기본 프리셋.
 */
import { useState } from 'react';
import { Icon, SegmentedControl } from '@web/design-system';
import { relativeMs, resolveRange, type BoardRange } from './model.ts';
import { PRESET_LABEL, REPORT_PRESETS, customRange, dayInput, lastDayInput, matchingPreset, presetRange, type ReportPreset } from './report.ts';

type Choice = ReportPreset | 'custom';

export interface ReportRangeProps {
  readonly range: BoardRange;
  /** 화면 기본 프리셋(× 누르면 돌아갈 곳). */
  readonly fallback: ReportPreset;
  /** 화면 `max_range`(예 `90d`). 없으면 `null`. */
  readonly maxRange: string | null;
  readonly onChange: (next: BoardRange) => void;
}

export function ReportRange({ range, fallback, maxRange, onChange }: ReportRangeProps) {
  const now = Date.now();
  const resolved = resolveRange(range, now);
  const matched = range.kind === 'absolute' ? matchingPreset(resolved, now) : null;
  // 프리셋과 같은 기간이어도 "직접 지정"을 누르면 칸을 연다(그 기간에서 고쳐 나가게).
  const [customOpen, setCustomOpen] = useState(false);
  const custom = customOpen || (range.kind === 'absolute' && matched === null);
  const value: Choice | '' = custom ? 'custom' : (matched ?? '');

  const choose = (next: Choice): void => {
    if (next === 'custom') {
      setCustomOpen(true);
      return;
    }
    setCustomOpen(false);
    onChange({ kind: 'absolute', ...presetRange(next, Date.now()) });
  };

  return (
    <span className="cb-report-range">
      <SegmentedControl<Choice | ''>
        ariaLabel="보고 기간"
        value={value}
        options={[...REPORT_PRESETS.map((preset) => ({ value: preset, label: PRESET_LABEL[preset] })), { value: 'custom', label: '직접 지정' }]}
        onChange={(next) => {
          if (next !== '') choose(next);
        }}
      />
      {range.kind === 'relative' && !custom && (
        <span className="cb-pill" title="주소로 받은 굴러가는 기간(지금부터 거꾸로). 프리셋을 누르면 달력 기간으로 바뀐다">
          <Icon name="clock" size="sm" />
          지난 {range.text}
          <button type="button" aria-label="기간 해제" onClick={() => onChange({ kind: 'absolute', ...presetRange(fallback, Date.now()) })}>
            ×
          </button>
        </span>
      )}
      {custom && (
        <CustomDays
          // 기간이 바뀌면(뒤로 가기·프리셋) 칸을 그 기간으로 다시 채운다. 열쇠는 기간 값 자체다 — 상대 기간을 지금 시각으로 푼 값으로
          // 만들면 렌더(위젯 결과 도착)마다 바뀌어 치던 날짜가 지워진다.
          key={range.kind === 'absolute' ? `${range.fromMs}-${range.toMs}` : `last-${range.text}`}
          from={dayInput(resolved.fromMs)}
          to={lastDayInput(resolved)}
          maxMs={maxRange === null ? null : relativeMs(maxRange)}
          onApply={(next) => onChange({ kind: 'absolute', ...next })}
        />
      )}
    </span>
  );
}

function CustomDays({
  from,
  to,
  maxMs,
  onApply,
}: {
  readonly from: string;
  readonly to: string;
  readonly maxMs: number | null;
  readonly onApply: (next: { readonly fromMs: number; readonly toMs: number }) => void;
}) {
  const [draftFrom, setDraftFrom] = useState(from);
  const [draftTo, setDraftTo] = useState(to);
  const result = customRange(draftFrom, draftTo, maxMs);
  const error = 'error' in result ? result.error : null;
  const changed = draftFrom !== from || draftTo !== to;
  return (
    <form
      className="cb-report-custom"
      aria-label="직접 지정 기간"
      onSubmit={(event) => {
        event.preventDefault();
        if (!('error' in result)) onApply(result);
      }}
    >
      <label>
        <span className="ds-sr-only">시작 날</span>
        <input type="date" value={draftFrom} onChange={(event) => setDraftFrom(event.target.value)} aria-invalid={error !== null} />
      </label>
      <span aria-hidden="true">~</span>
      <label>
        <span className="ds-sr-only">끝 날(포함)</span>
        <input type="date" value={draftTo} onChange={(event) => setDraftTo(event.target.value)} aria-invalid={error !== null} />
      </label>
      <button type="submit" className="ds-button ds-button--secondary" disabled={error !== null || !changed}>
        적용
      </button>
      {error !== null && (
        <span className="cb-report-custom__error" role="alert">
          {error}
        </span>
      )}
    </form>
  );
}
