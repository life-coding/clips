/**
 * PoC 콘솔의 기본 조각.
 *
 * 완성도는 단계 2의 과제다 (J1 "범위 밖": 디자인 시스템의 완성도). 여기서는 **읽기 쉬운 수준**을
 * 목표로 하고, 대신 두 가지는 지금부터 지킨다:
 * - 상태는 색만으로 알리지 않는다. 기호와 라벨을 함께 쓴다.
 * - "데이터 없음"과 "값이 0"을 다른 모양으로 보여준다 (ops-metrics.yaml §지표 수집 상태).
 */
import { useState, type MouseEvent, type ReactNode } from 'react';
import { NO_DATA } from '@web/api-client';
import { HelpTip } from './HelpTip.tsx';
import { Icon, type IconName } from './icons.tsx';

export interface CardProps {
  readonly title?: string;
  /**
   * 패널 설명. 화면에 펼치지 않고 제목 옆 도움말 아이콘(HelpTip) 뒤에 둔다(J6).
   * 제목만으로 뜻이 분명한 패널에는 주지 않는다.
   */
  readonly hint?: ReactNode;
  /** 패널 값의 단위(예: "events/s"). 제목 옆에 작게 적는다. */
  readonly unit?: string;
  /** 갱신 시각 등 머리줄 오른쪽의 작은 메타 글자. */
  readonly meta?: ReactNode;
  /** 머리줄 오른쪽 끝의 동작 버튼 자리. */
  readonly actions?: ReactNode;
  /** 12열 그리드에서 차지할 칸 수(`ds-g12` 안에서만 의미가 있다). */
  readonly span?: 3 | 4 | 5 | 6 | 7 | 8 | 9 | 12;
  /** 1600px 아래(1440 노트북)에서 차지할 칸 수. 없으면 tokens.css의 기본 재배치를 따른다. */
  readonly spanMd?: 4 | 5 | 6 | 7 | 8 | 12;
  readonly children: ReactNode;
  /**
   * 목록 카드: 제목 줄을 표 상자 밖 위에 따로 둔다(목록 화면의 표). 머리줄에 `ListToolbar`가 있으면 저절로 이 모양이라 줄 필요가 없다 —
   * 도구 줄이 없는 표 카드를 같은 화면의 목록 카드와 맞출 때 쓴다.
   */
  readonly list?: boolean;
}

/**
 * 표준 패널(J4). 모든 화면이 같은 머리줄 문법을 쓴다: 제목 · 단위 · (메타) · 동작.
 * 패널 유형(KPI 타일·차트·표·목록)이 달라도 머리줄은 같다 — 화면을 옮겨도 읽는 법이 같게.
 */
export function Card({ title, hint, unit, meta, actions, span, spanMd, list = false, children }: CardProps) {
  const hasHead = title !== undefined || actions !== undefined || meta !== undefined || hint !== undefined;
  const classes = ['ds-card'];
  if (list) classes.push('ds-card--list');
  if (span !== undefined) classes.push(`ds-span-${span}`);
  if (spanMd !== undefined) classes.push(`ds-span-md-${spanMd}`);
  return (
    <section className={classes.join(' ')}>
      {hasHead && (
        <header className="ds-card__head">
          {title !== undefined && <h2 className="ds-card__title">{title}</h2>}
          {hint !== undefined && <HelpTip label={title === undefined ? '도움말' : `${title} 도움말`}>{hint}</HelpTip>}
          {unit !== undefined && <span className="ds-card__unit">{unit}</span>}
          {meta !== undefined && <span className="ds-card__meta">{meta}</span>}
          {actions !== undefined && <span className="ds-card__actions">{actions}</span>}
        </header>
      )}
      <div className="ds-card__body">
        {children}
      </div>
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

/**
 * 상태 요약 타일의 색. `muted`는 아직 판단할 것이 없는 상태(받은 적 없음), `info`는 강조할 할 일이다.
 * `none`은 색 없이 같은 글자 모양만 맞춘다 — 상태가 아닌 숫자(예: 미등록 출발지)를 상태 타일 옆에 둘 때 쓴다.
 */
export type TileAccent = 'good' | 'warning' | 'serious' | 'critical' | 'info' | 'muted' | 'none';

/** 타일 바탕 추이. `values[i]`는 `startMs + i × stepMs`에서 시작하는 구간의 값이다. */
export interface TileTrend {
  readonly values: readonly number[];
  readonly startMs: number;
  readonly stepMs: number;
  /** 값 뒤에 붙일 단위(예: "건/분"). */
  readonly unit: string;
  /** 평소에 머리 오른쪽에 적는 구간 이름(예: "최근 1시간"). */
  readonly period: string;
}

export interface StatTileProps {
  readonly label: string;
  /**
   * 보여줄 값. **`null`은 "값을 모른다"이고 0이 아니다.** `null`이면 "데이터 없음"으로 그린다
   * (common.yaml §6).
   */
  readonly value: string | null;
  /** 보조 글씨. 보통은 값 아래에 작게, `kpi`면 라벨 옆 ⓘ 안에 둔다(J35). */
  readonly hint?: string;
  /**
   * 상태. `neutral`이 아니면 기호와 라벨(`toneLabel`)을 함께 그린다 — 색만으로 알리지 않는다.
   * 테두리 왼쪽 막대도 같은 색으로 칠한다.
   */
  readonly tone?: StatusTone;
  /** tone이 있을 때 함께 적는 글자(예: "적체"). 비우면 기호만 그리지 않도록 tone을 무시한다. */
  readonly toneLabel?: string;
  /**
   * 이 타일이 세는 **상태의 색**(예: "수신 중" = good, "끊김" = warning). `tone`(지금 문제가 있나)과 다르다 — 값이 0이어도 늘 칠한다.
   * 아래 표의 상태 점과 같은 색을 주면 요약과 표가 한눈에 이어진다(사용자 피드백 2026-12-27). 라벨 앞 점과 왼쪽 막대로 그린다.
   * 색만으로 알리지 않는다: 라벨 글자가 상태 이름이다.
   */
  readonly accent?: TileAccent;
  /**
   * 타일 바탕에 깔 추이(면 그래프). **값이 실제로 움직여 뜻이 있을 때만** 준다 — 늘 같은 값(등록 대수 등)에는 주지 않는다.
   * 타일 위에 마우스를 올리면 그 자리의 시각과 값을 머리 오른쪽에 보인다(평소에는 `period`).
   */
  readonly trend?: TileTrend;
  /**
   * 타일을 단추로 만든다(예: 누르면 아래 표를 그 상태로 거른다). `pressed`가 지금 고른 상태다.
   * 단추 안에는 다른 단추를 둘 수 없어서, 이때 `hint`는 ⓘ가 아니라 타일의 툴팁(title)이 된다.
   */
  readonly onActivate?: () => void;
  readonly pressed?: boolean;
  /** 평소 대비 편차 같은 보조 수치(예: "5분 평균의 3.2배"). 값 아래에 작게 적는다. */
  readonly delta?: string;
  /** KPI 타일(숫자 단계 중 가장 큼). 화면 맨 위 KPI 줄에만 쓴다. */
  readonly kpi?: boolean;
  /** 숫자의 근거로 내려가는 링크(P2). 같은 앱 안의 해시(`#`로 시작)만 받는다. */
  readonly href?: string;
  /** 링크 이름. 없으면 라벨을 쓴다. */
  readonly hrefLabel?: string;
  /** 라벨 바로 옆에 붙일 것(도움말 ⓘ 등). 타일 아래에 따로 두면 값 밑에 외톨이로 떠 보인다(J13). */
  readonly labelExtra?: ReactNode;
  readonly children?: ReactNode;
}

export function StatTile({
  label,
  value,
  hint,
  tone = 'neutral',
  toneLabel,
  accent,
  trend,
  onActivate,
  pressed = false,
  delta,
  kpi = false,
  href,
  hrefLabel,
  labelExtra,
  children,
}: StatTileProps) {
  const missing = value === null || value === NO_DATA;
  const shownTone = toneLabel === undefined ? 'neutral' : tone;
  const link = href !== undefined && href.startsWith('#') ? href : undefined;
  // KPI 줄(J35): 보조 글씨(단위·근거·내역)는 늘 펼치지 않고 라벨 옆 ⓘ로 — 숫자가 먼저 읽히게.
  const button = onActivate !== undefined;
  // 추이 위에서 마우스가 가리키는 구간. 타일 어디에 올려도 가로 자리로 고른다(글자가 추이를 덮고 있어서 추이만 따로 듣지 않는다).
  const [hoverAt, setHoverAt] = useState<number | null>(null);
  const shownTrend = trend !== undefined && !missing && trend.values.length > 1 ? trend : null;
  const trendHandlers =
    shownTrend === null
      ? {}
      : {
          onMouseMove: (event: MouseEvent<HTMLElement>) => {
            const box = event.currentTarget.getBoundingClientRect();
            if (box.width <= 0) return;
            const ratio = Math.min(1, Math.max(0, (event.clientX - box.left) / box.width));
            setHoverAt(Math.min(shownTrend.values.length - 1, Math.floor(ratio * shownTrend.values.length)));
          },
          onMouseLeave: () => setHoverAt(null),
        };
  const hoverValue = shownTrend !== null && hoverAt !== null ? shownTrend.values[hoverAt] : undefined;
  const helpHint = kpi && hint !== undefined && !button;
  const className = [
    'ds-tile',
    `ds-tile--${shownTone}`,
    kpi ? 'ds-tile--kpi' : '',
    accent === undefined ? '' : `ds-tile--accent ds-tile--accent-${accent}`,
    button ? 'ds-tile--button' : '',
    shownTrend !== null ? 'ds-tile--trend' : '',
    button && pressed ? 'ds-tile--pressed' : '',
  ]
    .filter((name) => name !== '')
    .join(' ');
  const body = (
    <>
      <span className="ds-tile__head">
        <span className="ds-tile__labelgroup">
          {accent !== undefined && accent !== 'none' && <span className="ds-tile__dot" aria-hidden="true" />}
          <span className="ds-tile__label">{label}</span>
          {labelExtra}
          {helpHint && <HelpTip label={`${label} 자세히`}>{hint}</HelpTip>}
        </span>
        {shownTone !== 'neutral' && toneLabel !== undefined && (
          <span className={`ds-badge ds-badge--${shownTone} ds-tile__tone`}>
            <span className="ds-badge__dot" aria-hidden="true" />
            {toneLabel}
          </span>
        )}
        {shownTrend !== null && (
          <span className={hoverValue === undefined ? 'ds-tile__period' : 'ds-tile__period ds-tile__period--live'}>
            {hoverValue === undefined || hoverAt === null
              ? shownTrend.period
              : `${trendClock(shownTrend.startMs + hoverAt * shownTrend.stepMs)} · ${hoverValue.toLocaleString('ko-KR')}${shownTrend.unit}`}
          </span>
        )}
      </span>
      {shownTrend !== null && <TrendBackdrop trend={shownTrend} hoverAt={hoverAt} label={`${label} 추이(${shownTrend.period})`} />}
      <span className="ds-tile__main">
        <span className="ds-tile__figures">
          <span className={missing ? 'ds-tile__value ds-tile__value--nodata' : 'ds-tile__value'}>
            {missing ? '데이터 없음' : value}
          </span>
          {delta !== undefined && !missing && <span className="ds-tile__delta">{delta}</span>}
        </span>
      </span>
      {hint !== undefined && !helpHint && !button && <span className="ds-tile__hint">{hint}</span>}
      {link !== undefined && (
        <a className="ds-tile__link" href={link}>
          {hrefLabel ?? `${label} 근거 로그 보기`}
        </a>
      )}
      {children}
    </>
  );
  if (button) {
    return (
      <button type="button" className={className} aria-pressed={pressed} title={hint} onClick={onActivate} {...trendHandlers}>
        {body}
      </button>
    );
  }
  return (
    <div className={className} {...trendHandlers}>
      {body}
    </div>
  );
}

/** 시:분(브라우저 시간대). 타일 추이의 가리킨 자리를 읽는 데만 쓴다. */
function trendClock(ms: number): string {
  const at = new Date(ms);
  return `${String(at.getHours()).padStart(2, '0')}:${String(at.getMinutes()).padStart(2, '0')}`;
}

/**
 * 타일 바탕의 면 그래프: 타일 아래쪽 가로 전체. 축·눈금이 없다 — 모양(평소처럼 흐르나, 꺼졌나)만 읽는다. 값은 마우스를 올려 읽는다.
 * 색은 타일의 상태 색(`--tile-accent`)을 따른다.
 */
function TrendBackdrop({ trend, hoverAt, label }: { readonly trend: TileTrend; readonly hoverAt: number | null; readonly label: string }) {
  const width = 200;
  const height = 40;
  const max = Math.max(...trend.values, 1e-9);
  const step = width / (trend.values.length - 1);
  const points = trend.values.map((value, at) => `${(at * step).toFixed(1)},${(height - 1 - (Math.max(0, value) / max) * (height - 4)).toFixed(1)}`);
  const markX = hoverAt === null ? null : hoverAt * step;
  return (
    <svg className="ds-tile__trend" viewBox={`0 0 ${width} ${height}`} preserveAspectRatio="none" role="img" aria-label={label}>
      <path className="ds-tile__trendarea" d={`M0,${height}L${points.join('L')}L${width},${height}Z`} />
      <path className="ds-tile__trendline" vectorEffect="non-scaling-stroke" d={`M${points.join('L')}`} />
      {markX !== null && <line className="ds-tile__trendmark" vectorEffect="non-scaling-stroke" x1={markX} x2={markX} y1={0} y2={height} />}
    </svg>
  );
}

export interface EmptyStateProps {
  readonly title: string;
  readonly detail?: string;
  /** 제목 위 아이콘(J8 빈 상태 문법: 아이콘 · 제목 · 한 줄 · 동작). 기본은 돋보기. */
  readonly icon?: IconName;
  readonly children?: ReactNode;
}

/** 빈 상태. 모든 화면이 같은 모양(가운데 아이콘·제목·한 줄·동작)을 쓴다. */
export function EmptyState({ title, detail, icon = 'search', children }: EmptyStateProps) {
  return (
    <div className="ds-empty">
      <span className="ds-empty__icon" aria-hidden="true">
        <Icon name={icon} />
      </span>
      <span className="ds-empty__title">{title}</span>
      {detail !== undefined && <span>{detail}</span>}
      {children}
    </div>
  );
}

export interface FieldProps {
  readonly label: string;
  readonly children: ReactNode;
  /** 입력 설명. 라벨 줄 오른쪽 도움말 아이콘(HelpTip) 뒤에 둔다(J6). */
  readonly hint?: ReactNode;
}

export function Field({ label, children, hint }: FieldProps) {
  if (hint === undefined) {
    return (
      <label className="ds-field">
        <span>{label}</span>
        {children}
      </label>
    );
  }
  // HelpTip을 <label> 밖에 둔다. 안에 두면 설명 글이 라벨 이름에 섞이고, 라벨을 누를 때 입력 대신
  // 도움말 버튼이 눌릴 수 있다(버튼도 라벨이 가리킬 수 있는 요소다). 그래서 보이는 라벨 줄(글자 + 도움말)은
  // 밖에 두고, <label> 안에는 같은 글자를 화면에서만 숨겨 입력의 이름으로 남긴다.
  return (
    <div className="ds-field">
      <span className="ds-field__head">
        <span aria-hidden="true">{label}</span>
        <HelpTip label={`${label} 도움말`}>{hint}</HelpTip>
      </span>
      <label className="ds-field__control">
        <span className="ds-sr-only">{label}</span>
        {children}
      </label>
    </div>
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
  /**
   * `primary`(채움, 화면의 주 동작 하나), `secondary`(테두리), `empty`(글자만, 도구 막대·머리말의 동작),
   * `danger`(위험 동작, 윤곽선).
   */
  readonly variant?: 'primary' | 'secondary' | 'empty' | 'danger';
  readonly disabled?: boolean;
  readonly type?: 'button' | 'submit';
  readonly title?: string;
  /** 글자 앞 아이콘. */
  readonly icon?: IconName;
  /** 글자로 이름이 모자랄 때(같은 이름의 버튼이 여럿일 때) 보조 기술용 이름. */
  readonly ariaLabel?: string;
}

export function Button({
  children,
  onClick,
  variant = 'primary',
  disabled = false,
  type = 'button',
  title,
  icon,
  ariaLabel,
}: ButtonProps) {
  const suffix = variant === 'primary' ? '' : ` ds-button--${variant}`;
  return (
    <button
      type={type}
      className={`ds-button${suffix}`}
      onClick={onClick}
      disabled={disabled}
      title={title}
      aria-label={ariaLabel}
    >
      {icon !== undefined && <Icon name={icon} size="sm" />}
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

export interface SkeletonProps {
  /** 자리 줄 수. 결과 모양과 비슷하게 둔다(표면 행 수, 차트면 1). */
  readonly lines?: number;
  /** 보조 기술이 읽는 문장. 무엇을 기다리는지 적는다. */
  readonly label: string;
  /** 차트 자리처럼 높은 블록 하나로 그린다. */
  readonly block?: boolean;
}

/**
 * 불러오는 중의 자리. 빈 화면이나 "실행 중" 글자만 두면 레이아웃이 결과가 올 때 튄다.
 * 움직임은 느린 명암 변화 하나이고, `prefers-reduced-motion`이면 멈춘다(tokens.css).
 */
export function Skeleton({ lines = 3, label, block = false }: SkeletonProps) {
  return (
    <div className="ds-skeleton" role="status" aria-label={label} aria-busy="true">
      {block ? (
        <span className="ds-skeleton__line ds-skeleton__line--block" />
      ) : (
        Array.from({ length: lines }, (_, at) => <span key={at} className="ds-skeleton__line" />)
      )}
    </div>
  );
}

export interface MetricItem {
  readonly label: string;
  /** `null`이면 "데이터 없음"(0이 아니다). */
  readonly value: string | null;
  /** 보조 설명(툴팁). */
  readonly hint?: string;
  /** 문제가 있을 때만 준다. 기호와 라벨이 함께 그려진다. */
  readonly tone?: Exclude<StatusTone, 'neutral' | 'good'>;
  readonly toneLabel?: string;
}

/**
 * 촘촘한 지표 목록(라벨 | 값). 타일 여러 개보다 자리를 덜 쓰면서 정렬선이 맞는다(관제형 밀도, J4).
 * 값은 오른쪽 정렬·tabular-nums라서 자릿수가 세로로 맞는다.
 */
export function MetricList({ items }: { readonly items: readonly MetricItem[] }) {
  return (
    <dl className="ds-metrics">
      {items.map((item) => {
        const missing = item.value === null || item.value === NO_DATA;
        return (
          <div key={item.label} className="ds-metrics__row" title={item.hint}>
            <dt>{item.label}</dt>
            <dd className={missing ? 'ds-metrics__value ds-nodata' : 'ds-metrics__value'}>
              {item.tone !== undefined && item.toneLabel !== undefined && (
                <StatusBadge tone={item.tone} label={item.toneLabel} />
              )}
              {missing ? '데이터 없음' : item.value}
            </dd>
          </div>
        );
      })}
    </dl>
  );
}
