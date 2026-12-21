/**
 * 알람 화면의 작은 부품: 심각도·처리·조건 표시, 개체 값(옆 패널)·범주 값(거르기), 칸 상태(불러오는 중·실패·다시 시도),
 * 화면 전체가 함께 쓰는 맥락(`AlertScreenContext`).
 *
 * 로그 값은 적대적 입력이다(web/README §7): 글자로만 그리고(`sanitizeCell`), 로그 값으로 링크를 만들지 않는다.
 */
import { createContext, useContext, type ReactNode } from 'react';
import { ApiError, type Alert, type AlertSeverity, type ConditionState, type ContentEntity, type HandlingState } from '@web/api-client';
import { sanitizeCell } from '@web/design-system';
import type { DeviceDirectory } from './data.ts';
import { CONDITION_LABEL, HANDLING_LABEL, REASON_LABEL, SEVERITY_LABEL, actionGroup, actionLabel, entityOfField, type AlertPill, type PanelLogRow } from './model.ts';

export interface AlertScreen {
  readonly alerts: readonly Alert[];
  readonly entities: readonly ContentEntity[];
  readonly devices: DeviceDirectory;
  /** 내 사용자 ID. 세션을 모르면 `null`. */
  readonly meId: string | null;
  /** 알람을 처리할 수 있는가(권한 집합의 `change`, AC-R11). 아니면 처리 단추를 숨긴다. */
  readonly canManage: boolean;
  readonly nowMs: number;
  readonly openAlert: (alertId: string, tab?: 'summary' | 'evidence' | 'history', resolving?: boolean) => void;
  readonly openEntity: (field: string, value: string) => void;
  readonly openLog: (row: PanelLogRow, replace?: boolean) => void;
  /** 범주 값 → 목록(뒤 화면)에 알약(core-flow §4 "패널 안에서 눌러도 알약은 뒤 화면에"). */
  readonly addPill: (pill: AlertPill) => void;
  readonly toast: (message: string) => void;
  /** 개체 값의 ＋(이 값만 보기): 목록 찾기 칸에 그 값을 넣는다 — 목록 알람의 대상·이름에서 찾는다. */
  readonly find: (text: string) => void;
}

export const AlertScreenContext = createContext<AlertScreen | null>(null);

export function useAlertScreen(): AlertScreen {
  const screen = useContext(AlertScreenContext);
  if (screen === null) throw new Error('AlertScreenContext 밖에서 썼다');
  return screen;
}

export function Severity({ value, onFilter }: { readonly value: AlertSeverity; readonly onFilter?: () => void }) {
  const label = SEVERITY_LABEL[value];
  if (onFilter === undefined) return <span className={`al-sev al-sev--${value}`}>{label}</span>;
  return (
    <button
      type="button"
      className={`al-sev al-sev--${value} al-cat`}
      title={`범주 값 — 누르면 목록을 "심각도 = ${label}"로 거른다`}
      onClick={(event) => {
        event.stopPropagation();
        onFilter();
      }}
    >
      {label}
    </button>
  );
}

export function Handling({ alert }: { readonly alert: Pick<Alert, 'handling_state' | 'resolution'> }) {
  const state: HandlingState = alert.handling_state;
  const reason = state === 'resolved' && alert.resolution !== null && alert.resolution !== undefined ? ` · ${REASON_LABEL[alert.resolution.reason]}` : '';
  return (
    <span className={`al-st al-st--${state}`}>
      {HANDLING_LABEL[state]}
      {reason}
    </span>
  );
}

export function Condition({ value }: { readonly value: ConditionState }) {
  return <span className={`al-cond al-cond--${value}`}>{CONDITION_LABEL[value]}</span>;
}

/**
 * 개체 값: 그냥 누르면 옆 패널(CF-D3). 거르기는 마우스를 올리면 나오는 ＋(목록에 그 값만 보기 — 목록이 아는 범주일 때만).
 * 사전에 없는 필드면 글자로만 둔다.
 */
export function EntityValue({ field, value, suffix }: { readonly field: string; readonly value: unknown; readonly suffix?: ReactNode }) {
  const screen = useAlertScreen();
  const text = sanitizeCell(value);
  if (text === null) return <span className="al-muted">–</span>;
  const entity = entityOfField(field, screen.entities);
  if (entity === null) {
    return (
      <span className="al-mono">
        {text}
        {suffix}
      </span>
    );
  }
  return (
    <span className="al-entwrap">
      <button
        type="button"
        className="al-ent"
        title={`옆 패널: ${entity.title} 개체`}
        onClick={(event) => {
          event.stopPropagation();
          screen.openEntity(field, text);
        }}
      >
        {text}
      </button>
      {suffix}
      <button
        type="button"
        className="al-entwrap__plus"
        aria-label={`${text} 값으로 목록 찾기`}
        title="＋ 이 값만 보기(목록 찾기 칸)"
        onClick={(event) => {
          event.stopPropagation();
          screen.find(text);
        }}
      >
        ＋
      </button>
    </span>
  );
}

/** 장비 이름 = 범주(결정 D3): 누르면 목록을 그 장비로 거른다. */
export function DeviceValue({ id, withType = false }: { readonly id: unknown; readonly withType?: boolean }) {
  const screen = useAlertScreen();
  const numeric = typeof id === 'number' ? id : Number(id);
  const info = Number.isInteger(numeric) ? screen.devices.devices.get(numeric) : undefined;
  const name = info?.name ?? (id === null || id === undefined ? '–' : `장비 ${String(sanitizeCell(id))}`);
  return (
    <>
      <button
        type="button"
        className="al-cat"
        title={`범주 값 — 누르면 목록을 "장비 = ${name}"로 거른다`}
        onClick={(event) => {
          event.stopPropagation();
          screen.addPill({ kind: 'device', value: String(numeric), label: name });
        }}
      >
        {name}
      </button>
      {withType && info !== undefined && <span className="al-muted al-small"> {info.typeName}</span>}
    </>
  );
}

export function deviceNameOf(screen: Pick<AlertScreen, 'devices'>, id: unknown): string {
  const numeric = typeof id === 'number' ? id : Number(id);
  return (Number.isInteger(numeric) ? screen.devices.devices.get(numeric)?.name : undefined) ?? (id === null || id === undefined ? '–' : `장비 ${String(id)}`);
}

export function Action({ value }: { readonly value: unknown }) {
  const group = actionGroup(value);
  return <span className={group === null ? '' : `al-act--${group}`}>{sanitizeCell(actionLabel(value)) ?? '–'}</span>;
}

/** 칸 상태: 처음 불러오는 중(줄무늬) · 실패(이유 + 이 칸 다시 시도). 값이 있으면 그대로 그린다(다시 읽는 중에 지우지 않는다). */
export function CellState({
  loading,
  error,
  hasData,
  retry,
  title,
  lines = 3,
  children,
}: {
  readonly loading: boolean;
  readonly error: unknown;
  readonly hasData: boolean;
  readonly retry: () => void;
  readonly title: string;
  readonly lines?: number;
  readonly children: ReactNode;
}) {
  if (error !== null && error !== undefined) {
    return (
      <div className="al-callout al-cellerr" role="alert">
        <b>{title}</b> — {errorText(error)}. 다른 칸은 그대로입니다.{' '}
        <button type="button" className="al-btn al-btn--sm" onClick={retry}>
          이 칸 다시 시도
        </button>
      </div>
    );
  }
  if (!hasData && loading) {
    return (
      <div aria-busy="true" aria-label={`${title} 불러오는 중`}>
        {Array.from({ length: lines }, (_, index) => (
          <div key={index} className="al-skel" style={{ width: `${90 - index * 15}%`, margin: '6px 0' }} />
        ))}
      </div>
    );
  }
  return <>{children}</>;
}

/** 오류 한 줄(문제 제목·상세 또는 메시지). 화면에 그대로 보인다 — 삼키지 않는다. */
export function errorText(error: unknown): string {
  if (error instanceof ApiError) return sanitizeCell(error.displayMessage) ?? `HTTP ${error.status}`;
  return sanitizeCell(error instanceof Error ? error.message : String(error)) ?? '알 수 없는 오류';
}
