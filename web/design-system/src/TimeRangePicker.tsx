/**
 * 기간 고르기(J8, Discover 방식). **시간 범위는 필수다** (common.yaml §3, docs/architecture.md §5.2).
 *
 * 질의 막대 안의 한 덩어리: [달력 ▾] [시작 → 끝 · 길이]. 어느 쪽을 눌러도 같은 팝오버가 열린다:
 * - 빠른 선택: "최근 N 단위"
 * - 자주 쓰는 기간: 최근 15분 ~ 30일
 * - 직접 입력: 시작·끝(지역 시각)과 기준 시각 필드
 *
 * v0 API는 **절대 시각만** 받는다. 상대 기간("최근 1시간")은 고른 순간 절대 시각으로 풀어서 내보내고, 그 상대 기간(초)도
 * 함께 알린다(`onChange`의 둘째 인자). 화면은 상대 기간을 상태로 들고 다니며 열 때·새로 고칠 때 다시 푼다
 * (J8 결정 2026-12-06, Discover와 같다). 직접 입력한 시각은 절대 기간이다(둘째 인자 `null`).
 *
 * 입력은 브라우저 지역 시각(`datetime-local`)으로 받고 UTC로 바꿔 내보낸다. 타임존 변환은 화면의 일이다 (common.yaml §3).
 */
import { useState } from 'react';
import type { TimeRange } from '@web/api-client';
import { Icon } from './icons.tsx';
import { Popover, usePopover } from './Popover.tsx';

/** 자주 쓰는 기간. J1 화면 2가 요구한 네 가지(1시간·24시간·7일·30일)를 포함한다. */
export const QUICK_RANGES = [
  { label: '최근 15분', seconds: 900 },
  { label: '최근 1시간', seconds: 3600 },
  { label: '최근 4시간', seconds: 14_400 },
  { label: '최근 24시간', seconds: 86_400 },
  { label: '최근 7일', seconds: 604_800 },
  { label: '최근 30일', seconds: 2_592_000 },
] as const;

/** 빠른 선택의 단위. */
const UNITS = [
  { value: 'm', label: '분', seconds: 60 },
  { value: 'h', label: '시간', seconds: 3600 },
  { value: 'd', label: '일', seconds: 86_400 },
] as const;

type Unit = (typeof UNITS)[number]['value'];

/** 빠른 선택에 넣을 수 있는 가장 큰 수. 1년(분 단위)보다 넉넉하고, 실수로 큰 값을 넣어 서버를 두드리지 않게 막는다. */
const MAX_QUICK_AMOUNT = 525_600;

export interface TimeRangePickerProps {
  readonly value: TimeRange;
  /** 새 기간. `relative`는 상대 기간(초)이고, 직접 입력한 절대 기간이면 `null`이다. */
  readonly onChange: (next: TimeRange, relative: number | null) => void;
  /** 지금 기간이 상대 기간이면 그 초. 막대에 "최근 1시간"으로 보인다(절대 시각은 툴팁). */
  readonly relative?: number | null;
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

/** 막대에 보일 짧은 지역 시각(`MM-DD HH:mm:ss`). 연도는 툴팁의 UTC 표기가 맡는다. */
export function formatRangeEnd(iso: string): string {
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) return '—';
  const pad = (n: number): string => String(n).padStart(2, '0');
  return `${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(
    date.getSeconds(),
  )}`;
}

/** 기간 길이를 사람이 읽는 말로(`1시간`, `90분`, `7일`). */
export function formatSpan(ms: number): string {
  if (!Number.isFinite(ms) || ms <= 0) return '—';
  const minutes = ms / 60_000;
  if (minutes < 1) return `${Math.round(ms / 1000)}초`;
  if (minutes < 120 && !Number.isInteger(minutes / 60)) return `${Math.round(minutes)}분`;
  const hours = minutes / 60;
  if (hours < 48 && !Number.isInteger(hours / 24)) return `${Math.round(hours)}시간`;
  return `${Math.round(hours / 24)}일`;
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

export function TimeRangePicker({ value, onChange, showField = true, relative = null }: TimeRangePickerProps) {
  const popover = usePopover();
  const [amount, setAmount] = useState(15);
  const [unit, setUnit] = useState<Unit>('m');
  const fromMs = Date.parse(value.from);
  const toMs = Date.parse(value.to);
  const invalid = !(fromMs < toMs);
  const span = formatSpan(toMs - fromMs);
  const utc = `UTC [${value.from}, ${value.to})`;

  const pick = (seconds: number): void => {
    onChange(resolveQuickRange(seconds, value.field), seconds);
    popover.close();
  };

  return (
    <div className={invalid ? 'ds-datepicker ds-datepicker--invalid' : 'ds-datepicker'}>
      <button
        ref={popover.anchor}
        type="button"
        className="ds-datepicker__quick"
        aria-label="기간 고르기"
        aria-haspopup="dialog"
        aria-expanded={popover.open}
        title="빠른 기간·직접 입력"
        onClick={popover.toggle}
      >
        <Icon name="calendar" size="sm" />
        <Icon name="chevron-down" size="sm" />
      </button>
      <button
        type="button"
        className="ds-datepicker__range"
        title={utc}
        aria-label={
          relative !== null
            ? `기간 최근 ${formatSpan(relative * 1000)} (상대 기간)`
            : `기간 ${formatRangeEnd(value.from)}부터 ${formatRangeEnd(value.to)}까지, ${span}`
        }
        onClick={popover.toggle}
      >
        {relative !== null ? (
          <span>최근 {formatSpan(relative * 1000)}</span>
        ) : (
          <>
            <span>{formatRangeEnd(value.from)}</span>
            <Icon name="arrow-right" size="sm" className="ds-datepicker__arrow" />
            <span>{formatRangeEnd(value.to)}</span>
            <span className="ds-datepicker__span">{span}</span>
          </>
        )}
      </button>
      <Popover open={popover.open} onClose={popover.close} anchor={popover.anchor} label="기간" width={340}>
        <div className="ds-datepicker__panel">
          <h3 className="ds-popover__title">빠른 선택</h3>
          <div className="ds-datepicker__quickrow">
            <span>최근</span>
            <input
              className="ds-input ds-datepicker__amount"
              type="number"
              min={1}
              max={MAX_QUICK_AMOUNT}
              aria-label="빠른 선택 수"
              value={amount}
              onChange={(event) =>
                setAmount(Math.min(MAX_QUICK_AMOUNT, Math.max(1, Math.trunc(Number(event.target.value)) || 1)))
              }
            />
            <select
              className="ds-select"
              aria-label="빠른 선택 단위"
              value={unit}
              onChange={(event) => setUnit(event.target.value as Unit)}
            >
              {UNITS.map((entry) => (
                <option key={entry.value} value={entry.value}>
                  {entry.label}
                </option>
              ))}
            </select>
            <button
              type="button"
              className="ds-button"
              onClick={() => pick(amount * (UNITS.find((entry) => entry.value === unit)?.seconds ?? 60))}
            >
              적용
            </button>
          </div>

          <h3 className="ds-popover__title">자주 쓰는 기간</h3>
          <div className="ds-datepicker__common" role="group" aria-label="자주 쓰는 기간">
            {QUICK_RANGES.map((quick) => (
              <button key={quick.label} type="button" className="ds-linkbutton" onClick={() => pick(quick.seconds)}>
                {quick.label}
              </button>
            ))}
          </div>

          <h3 className="ds-popover__title">직접 입력</h3>
          <div className="ds-datepicker__absolute">
            <label className="ds-field">
              <span>시작 (지역 시각)</span>
              <input
                className="ds-input"
                type="datetime-local"
                value={toLocalInput(value.from)}
                onChange={(event) => {
                  const iso = fromLocalInput(event.target.value);
                  if (iso !== null) onChange({ ...value, from: iso }, null);
                }}
              />
            </label>
            <label className="ds-field">
              <span>끝 (지역 시각)</span>
              <input
                className="ds-input"
                type="datetime-local"
                value={toLocalInput(value.to)}
                onChange={(event) => {
                  const iso = fromLocalInput(event.target.value);
                  if (iso !== null) onChange({ ...value, to: iso }, null);
                }}
              />
            </label>
            {showField && (
              <label className="ds-field">
                <span>기준 시각</span>
                <select
                  className="ds-select"
                  title="event_time은 장비 시각, recv_time은 수신 시각"
                  value={value.field ?? 'event_time'}
                  onChange={(event) =>
                    // 기준 시각만 바꾸면 상대·절대 여부는 그대로다.
                    onChange({ ...value, field: event.target.value === 'recv_time' ? 'recv_time' : 'event_time' }, relative)
                  }
                >
                  <option value="event_time">event_time</option>
                  <option value="recv_time">recv_time</option>
                </select>
              </label>
            )}
          </div>
          <p className="ds-datepicker__utc">{utc}</p>
        </div>
      </Popover>
      {invalid && (
        <span className="ds-datepicker__error" role="alert">
          시작이 끝보다 늦거나 같다. 서버가 거절한다.
        </span>
      )}
    </div>
  );
}
