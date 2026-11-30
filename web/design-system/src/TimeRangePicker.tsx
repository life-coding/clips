/**
 * 시간 범위 선택. **시간 범위는 필수다** (common.yaml §3, docs/architecture.md §5.2).
 *
 * v0 API는 **절대 시각만** 받는다. 상대 시각("최근 1시간")은 이 컴포넌트가 눌린 시점에
 * 절대 시각으로 풀어서 내보낸다 (common.yaml TimeRange: "상대 시각은 클라이언트가 풀어서 보낸다").
 *
 * 입력은 브라우저 지역 시각(`datetime-local`)으로 받고 UTC로 바꿔 내보낸다. 타임존 변환은
 * 화면의 일이다 (common.yaml §3).
 */
import type { TimeRange } from '@web/api-client';
import { Button, Field } from './primitives.tsx';

/** 빠른 선택 버튼. J1 화면 2가 요구하는 네 가지다. */
export const QUICK_RANGES = [
  { label: '1시간', seconds: 3600 },
  { label: '24시간', seconds: 86_400 },
  { label: '7일', seconds: 604_800 },
  { label: '30일', seconds: 2_592_000 },
] as const;

export interface TimeRangePickerProps {
  readonly value: TimeRange;
  readonly onChange: (next: TimeRange) => void;
  /** 기준 시각 필드도 고를 수 있게 할지. 통계·검색 모두 쓴다. */
  readonly showField?: boolean;
}

/** `datetime-local` 입력값(지역 시각, 초 없음)으로 바꾼다. */
function toLocalInput(iso: string): string {
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) return '';
  const pad = (n: number): string => String(n).padStart(2, '0');
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(
    date.getHours(),
  )}:${pad(date.getMinutes())}`;
}

/** 지역 시각 입력을 RFC 3339 UTC로 바꾼다. 빈 값이면 `null`. */
function fromLocalInput(text: string): string | null {
  if (text.length === 0) return null;
  const ms = Date.parse(text);
  if (Number.isNaN(ms)) return null;
  return new Date(ms).toISOString();
}

/** 지금을 기준으로 상대 범위를 절대 시각으로 푼다. */
export function resolveQuickRange(seconds: number, field: TimeRange['field']): TimeRange {
  const now = Date.now();
  return {
    field: field ?? 'event_time',
    from: new Date(now - seconds * 1000).toISOString(),
    to: new Date(now).toISOString(),
  };
}

export function TimeRangePicker({ value, onChange, showField = true }: TimeRangePickerProps) {
  const invalid = Date.parse(value.from) >= Date.parse(value.to);

  return (
    <div className="ds-row">
      <div className="ds-row" style={{ gap: 'var(--space-1)' }}>
        {QUICK_RANGES.map((quick) => (
          <Button
            key={quick.label}
            variant="secondary"
            onClick={() => onChange(resolveQuickRange(quick.seconds, value.field))}
            title={`지금부터 ${quick.label} 전까지. 절대 시각으로 바꿔 보낸다`}
          >
            {quick.label}
          </Button>
        ))}
      </div>
      <Field label="from (지역 시각)">
        <input
          className="ds-input"
          type="datetime-local"
          value={toLocalInput(value.from)}
          onChange={(event) => {
            const iso = fromLocalInput(event.target.value);
            if (iso !== null) onChange({ ...value, from: iso });
          }}
        />
      </Field>
      <Field label="to (지역 시각)">
        <input
          className="ds-input"
          type="datetime-local"
          value={toLocalInput(value.to)}
          onChange={(event) => {
            const iso = fromLocalInput(event.target.value);
            if (iso !== null) onChange({ ...value, to: iso });
          }}
        />
      </Field>
      {showField && (
        <Field label="기준 시각" hint="event_time은 장비 시각, recv_time은 수신 시각">
          <select
            className="ds-select"
            value={value.field ?? 'event_time'}
            onChange={(event) =>
              onChange({
                ...value,
                field: event.target.value === 'recv_time' ? 'recv_time' : 'event_time',
              })
            }
          >
            <option value="event_time">event_time</option>
            <option value="recv_time">recv_time</option>
          </select>
        </Field>
      )}
      <div style={{ fontSize: 11, color: 'var(--text-muted)', alignSelf: 'center' }}>
        <div>UTC [{value.from}, {value.to})</div>
        {invalid && (
          <div style={{ color: 'var(--status-critical)' }}>
            from이 to보다 늦거나 같다. 서버가 거절한다.
          </div>
        )}
      </div>
    </div>
  );
}
