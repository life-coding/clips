/**
 * 이 앱의 페이지 틀과 작은 조각. J8 레이아웃 규칙(app.css 머리 주석)을 한 곳에서 지킨다.
 */
import { useEffect, useState, type ReactNode } from 'react';
import { ApiError } from './api.ts';

export interface PageProps {
  readonly title: string;
  readonly actions?: ReactNode;
  readonly toolbar?: ReactNode;
  readonly status?: ReactNode;
  readonly children: ReactNode;
}

/** 머리말 → (도구 줄) → (상태 줄) → 본문. 도구 줄이 없으면 두지 않는다(J8 규칙 6). */
export function Page({ title, actions, toolbar, status, children }: PageProps) {
  return (
    <div className="lg-main">
      <header className="lg-pagehead">
        <h1 className="lg-pagehead__title">{title}</h1>
        {actions !== undefined && <div className="lg-pagehead__actions">{actions}</div>}
      </header>
      {toolbar !== undefined && <div className="lg-toolbar">{toolbar}</div>}
      {status !== undefined && status !== null && status !== false && <div className="lg-status">{status}</div>}
      <div className="lg-body">{children}</div>
    </div>
  );
}

export interface FlyoutProps {
  readonly title: string;
  readonly onClose: () => void;
  readonly children: ReactNode;
  readonly footer?: ReactNode;
  readonly narrow?: boolean;
  readonly headExtra?: ReactNode;
}

/** 오른쪽 플라이아웃. 본문을 밀지 않고 덮는다. Esc로 닫는다. */
export function Flyout({ title, onClose, children, footer, narrow = false, headExtra }: FlyoutProps) {
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [onClose]);
  return (
    <>
      <div className="lg-flyout-backdrop" onClick={onClose} aria-hidden="true" />
      <aside className={narrow ? 'lg-flyout lg-flyout--narrow' : 'lg-flyout'} role="dialog" aria-label={title}>
        <header className="lg-flyout__head">
          <h2 className="lg-flyout__title">{title}</h2>
          {headExtra}
          <button type="button" className="lg-iconbtn" style={{ marginLeft: 'auto' }} onClick={onClose} aria-label="닫기">
            ✕
          </button>
        </header>
        <div className="lg-flyout__body">{children}</div>
        {footer !== undefined && <footer className="lg-flyout__foot">{footer}</footer>}
      </aside>
    </>
  );
}

/** API 오류를 알림으로. 칸별 이유가 있으면 목록으로 펼친다. */
export function ErrorBanner({ error, onClose }: { readonly error: unknown; readonly onClose?: () => void }) {
  if (error === null || error === undefined) return null;
  const msg = error instanceof Error ? error.message : String(error);
  const items = error instanceof ApiError ? error.items : [];
  return (
    <div className="ds-problem" role="alert">
      <div className="lg-row">
        <span className="ds-problem__title">{msg}</span>
        {onClose !== undefined && (
          <button type="button" className="lg-iconbtn" style={{ marginLeft: 'auto' }} onClick={onClose} aria-label="알림 닫기">
            ✕
          </button>
        )}
      </div>
      {items.length > 0 && (
        <ul className="ds-problem__items">
          {items.slice(0, 30).map((it, i) => (
            <li key={i} className="ds-problem__item">
              {it.field !== undefined && <code>{it.field}</code>} {it.reason}
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}

/** 비동기 불러오기 상태. reload로 다시 부른다. */
export function useLoad<T>(load: () => Promise<T>, deps: readonly unknown[]) {
  const [data, setData] = useState<T | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [tick, setTick] = useState(0);
  useEffect(() => {
    let alive = true;
    load().then(
      (v) => {
        if (alive) {
          setData(v);
          setError(null);
        }
      },
      (e: unknown) => {
        if (alive) setError(e);
      },
    );
    return () => {
      alive = false;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [...deps, tick]);
  return { data, error, setError, reload: () => setTick((t) => t + 1), setData };
}

/** 숫자 입력. 빈칸은 null이다(0과 다르다). */
export function NumberInput({
  value,
  onChange,
  min,
  max,
  step,
  placeholder,
  ariaLabel,
  width,
}: {
  readonly value: number | null | undefined;
  readonly onChange: (v: number | null) => void;
  readonly min?: number;
  readonly max?: number;
  readonly step?: number;
  readonly placeholder?: string;
  readonly ariaLabel?: string;
  readonly width?: number;
}) {
  return (
    <input
      className="ds-input"
      type="number"
      value={value ?? ''}
      min={min}
      max={max}
      step={step}
      placeholder={placeholder}
      aria-label={ariaLabel}
      style={width !== undefined ? { width } : undefined}
      onChange={(e) => {
        const raw = e.target.value;
        if (raw === '') {
          onChange(null);
          return;
        }
        const n = Number(raw);
        if (!Number.isNaN(n)) onChange(n);
      }}
    />
  );
}

export function TextInput({
  value,
  onChange,
  placeholder,
  ariaLabel,
  width,
  mono = false,
}: {
  readonly value: string | null | undefined;
  readonly onChange: (v: string) => void;
  readonly placeholder?: string;
  readonly ariaLabel?: string;
  readonly width?: number;
  readonly mono?: boolean;
}) {
  return (
    <input
      className={mono ? 'ds-input lg-mono' : 'ds-input'}
      value={value ?? ''}
      placeholder={placeholder}
      aria-label={ariaLabel}
      style={width !== undefined ? { width } : undefined}
      onChange={(e) => onChange(e.target.value)}
    />
  );
}

export function Select<T extends string>({
  value,
  options,
  onChange,
  ariaLabel,
}: {
  readonly value: T;
  readonly options: readonly { readonly value: T; readonly label: string }[];
  readonly onChange: (v: T) => void;
  readonly ariaLabel?: string;
}) {
  return (
    <select className="ds-select" value={value} aria-label={ariaLabel} onChange={(e) => onChange(e.target.value as T)}>
      {options.map((o) => (
        <option key={o.value} value={o.value}>
          {o.label}
        </option>
      ))}
    </select>
  );
}

/** 파일을 골라 JSON으로 읽는다(가져오기). 1 MiB를 넘으면 서버가 413으로 거절하므로 미리 막는다. */
export async function pickJSONFile(): Promise<unknown> {
  return new Promise((resolve, reject) => {
    const input = document.createElement('input');
    input.type = 'file';
    input.accept = 'application/json,.json';
    input.onchange = () => {
      const f = input.files?.[0];
      if (f === undefined) return;
      if (f.size > 1024 * 1024) {
        reject(new Error('파일이 1 MiB를 넘는다'));
        return;
      }
      f.text().then((t) => {
        try {
          resolve(JSON.parse(t) as unknown);
        } catch {
          reject(new Error('JSON 파일이 아니다'));
        }
      }, reject);
    };
    input.click();
  });
}

/** 연결 상태 → 배지 색. 색은 상태에만 쓴다. */
export function connTone(state: string): 'good' | 'warning' | 'serious' | 'critical' | 'neutral' {
  switch (state) {
    case 'connected':
      return 'good';
    case 'connecting':
    case 'backoff':
      return 'warning';
    case 'reconnecting':
      return 'serious';
    case 'down':
      return 'critical';
    default:
      return 'neutral';
  }
}

export const CONN_LABEL: Record<string, string> = {
  connecting: '연결 중',
  connected: '연결됨',
  reconnecting: '다시 연결 중',
  down: '끊김',
  backoff: '역압 대기',
  'n/a': '연결 없음(UDP)',
};

export const VERDICT_LABEL: Record<string, string> = {
  match: '일치',
  loss: '유실',
  contaminated: '섞임(저장 > 보냄)',
  partial: '일부만 셈',
  unverifiable: '셀 수 없음',
};

export function verdictTone(v: string | null | undefined): 'good' | 'warning' | 'serious' | 'critical' | 'neutral' {
  switch (v) {
    case 'match':
      return 'good';
    case 'loss':
      return 'critical';
    case 'contaminated':
    case 'partial':
      return 'warning';
    default:
      return 'neutral';
  }
}

export function Badge({ tone, label }: { readonly tone: 'good' | 'warning' | 'serious' | 'critical' | 'neutral'; readonly label: string }) {
  if (tone === 'neutral') return <span className="lg-chip">{label}</span>;
  return (
    <span className={`ds-badge ds-badge--${tone}`}>
      <span className="ds-badge__dot" aria-hidden="true" />
      {label}
    </span>
  );
}
