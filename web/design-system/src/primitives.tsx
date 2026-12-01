/**
 * PoC 콘솔의 기본 조각.
 *
 * 완성도는 단계 2의 과제다 (J1 "범위 밖": 디자인 시스템의 완성도). 여기서는 **읽기 쉬운 수준**을
 * 목표로 하고, 대신 두 가지는 지금부터 지킨다:
 * - 상태는 색만으로 알리지 않는다. 기호와 라벨을 함께 쓴다.
 * - "데이터 없음"과 "값이 0"을 다른 모양으로 보여준다 (ops-metrics.yaml §지표 수집 상태).
 */
import type { ReactNode } from 'react';
import { NO_DATA } from '@web/api-client';

export interface CardProps {
  readonly title?: string;
  /** 제목 아래 한 줄 설명. 왜 이 값을 보여주는지 적는 자리다. */
  readonly hint?: string;
  readonly actions?: ReactNode;
  readonly children: ReactNode;
}

export function Card({ title, hint, actions, children }: CardProps) {
  return (
    <section className="ds-card">
      {(title !== undefined || actions !== undefined) && (
        <header
          style={{
            display: 'flex',
            justifyContent: 'space-between',
            alignItems: 'baseline',
            gap: 'var(--space-3)',
          }}
        >
          {title !== undefined && <h2 className="ds-card__title">{title}</h2>}
          {actions}
        </header>
      )}
      {hint !== undefined && <p className="ds-card__hint">{hint}</p>}
      {children}
    </section>
  );
}

/** 상태 색은 네 가지로 고정이다. 계열 색과 섞어 쓰지 않는다. */
export type StatusTone = 'neutral' | 'good' | 'warning' | 'serious' | 'critical';

export interface StatusBadgeProps {
  readonly tone: StatusTone;
  /** 색 없이도 뜻이 전달되어야 한다. 라벨을 비우지 않는다. */
  readonly label: string;
  readonly title?: string;
}

export function StatusBadge({ tone, label, title }: StatusBadgeProps) {
  return (
    <span className={`ds-badge ds-badge--${tone}`} title={title}>
      <span className="ds-badge__dot" aria-hidden="true" />
      {label}
    </span>
  );
}

export interface StatTileProps {
  readonly label: string;
  /**
   * 보여줄 값. **`null`은 "값을 모른다"이고 0이 아니다.** `null`이면 "데이터 없음"으로 그린다
   * (common.yaml §6).
   */
  readonly value: string | null;
  readonly hint?: string;
  readonly children?: ReactNode;
}

export function StatTile({ label, value, hint, children }: StatTileProps) {
  const missing = value === null || value === NO_DATA;
  return (
    <div className="ds-tile">
      <span className="ds-tile__label">{label}</span>
      <span className={missing ? 'ds-tile__value ds-tile__value--nodata' : 'ds-tile__value'}>
        {missing ? '데이터 없음' : value}
      </span>
      {hint !== undefined && <span className="ds-tile__hint">{hint}</span>}
      {children}
    </div>
  );
}

export interface EmptyStateProps {
  readonly title: string;
  readonly detail?: string;
  readonly children?: ReactNode;
}

export function EmptyState({ title, detail, children }: EmptyStateProps) {
  return (
    <div className="ds-empty">
      <span className="ds-empty__title">{title}</span>
      {detail !== undefined && <span>{detail}</span>}
      {children}
    </div>
  );
}

export interface FieldProps {
  readonly label: string;
  readonly children: ReactNode;
  readonly hint?: string;
}

export function Field({ label, children, hint }: FieldProps) {
  return (
    <label className="ds-field">
      <span>{label}</span>
      {children}
      {hint !== undefined && <span className="ds-tile__hint">{hint}</span>}
    </label>
  );
}

export interface SegmentedControlProps<T extends string> {
  readonly value: T;
  readonly options: readonly { readonly value: T; readonly label: string }[];
  readonly onChange: (value: T) => void;
  readonly ariaLabel: string;
}

/** 라디오 대신 쓰는 토글 묶음. 엔진 선택(비교 모드 포함)이 이것을 쓴다. */
export function SegmentedControl<T extends string>({
  value,
  options,
  onChange,
  ariaLabel,
}: SegmentedControlProps<T>) {
  return (
    <div className="ds-segmented" role="group" aria-label={ariaLabel}>
      {options.map((option) => (
        <button
          key={option.value}
          type="button"
          className="ds-segmented__item"
          aria-pressed={option.value === value}
          onClick={() => onChange(option.value)}
        >
          {option.label}
        </button>
      ))}
    </div>
  );
}

export interface ButtonProps {
  readonly children: ReactNode;
  readonly onClick?: () => void;
  readonly variant?: 'primary' | 'secondary' | 'danger';
  readonly disabled?: boolean;
  readonly type?: 'button' | 'submit';
  readonly title?: string;
}

export function Button({
  children,
  onClick,
  variant = 'primary',
  disabled = false,
  type = 'button',
  title,
}: ButtonProps) {
  const suffix = variant === 'primary' ? '' : ` ds-button--${variant}`;
  return (
    <button
      type={type}
      className={`ds-button${suffix}`}
      onClick={onClick}
      disabled={disabled}
      title={title}
    >
      {children}
    </button>
  );
}

/** 값을 모를 때 쓰는 표시. 0과 구분되어야 한다. */
export function NoData({ reason }: { readonly reason?: string }) {
  return (
    <span className="ds-nodata" title={reason}>
      데이터 없음
    </span>
  );
}
