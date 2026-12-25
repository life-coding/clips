/**
 * 0건 이유 한 줄(J46, P3·DB-K4) — 판정은 emptyReason.ts. 이 파일은 보드 단위 장비 수신 상태 읽기(`DeviceStatusProbe`)와 그리기.
 *
 * 수신 상태는 **보드에서 한 번만**, 그리고 0건 카드가 생겼을 때만 읽는다(카드가 모두 차 있으면 질의가 늘지 않는다). 화면을 다시 읽으면
 * (새로고침 단추) 새 탐침을 만든다. 탐침이 없는 자리(옆 패널 안 카드)는 질의 없이 아는 것(장비 유형 칩·매핑 이유)으로만 판정한다.
 */
import { createContext, useContext, useEffect, useSyncExternalStore } from 'react';
import { formatDateTimeShort, listDeviceReceiveStatus, type ContentWidget } from '@web/api-client';
import { PATHS } from '@web/shell';
import { emptyCause, type DeviceSnapshot, type EmptyCause } from './emptyReason.ts';

/** 한 번에 볼 장비 수(devices/status `Limit` 최대). 넘으면 "없다"를 판정하지 않는다(emptyReason.ts). */
const STATUS_LIMIT = 1000;

/** 보드 하나의 장비 수신 상태 — 처음 `ensure()`가 불릴 때 한 번 읽고 구독자에게 알린다. 실패하면 `null` 그대로(판정에 쓰지 않는다). */
export class DeviceStatusProbe {
  private started = false;
  private snapshot: DeviceSnapshot | null = null;
  private readonly listeners = new Set<() => void>();
  private controller: AbortController | null = null;

  /** @param key 이 탐침이 맡은 보드·다시 읽기(`보드 id|다시 읽기 번호`). 키가 바뀌면 새 탐침을 만든다 — 읽은 값이 다른 보드로 새지 않게. */
  constructor(readonly key: string) {}

  readonly subscribe = (listener: () => void): (() => void) => {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  };

  readonly current = (): DeviceSnapshot | null => this.snapshot;

  ensure(): void {
    if (this.started) return;
    this.started = true;
    const controller = new AbortController();
    this.controller = controller;
    listDeviceReceiveStatus({ limit: STATUS_LIMIT }, { signal: controller.signal }).then(
      (response) => {
        if (controller.signal.aborted) return;
        this.snapshot = { devices: response.devices, hasMore: response.page.has_more };
        for (const listener of this.listeners) listener();
      },
      // 판정할 수 없다 — 아는 것만으로 고른다(머리 주석).
      () => undefined,
    );
  }

  /** 읽던 것을 멈춘다. 아직 못 받았으면 다음 `ensure()`가 다시 읽는다(개발 StrictMode의 붙였다 떼기에도 끊기지 않게). */
  dispose(): void {
    this.controller?.abort();
    this.controller = null;
    if (this.snapshot === null) this.started = false;
  }
}

export const DeviceProbeContext = createContext<DeviceStatusProbe | null>(null);

const NO_SUBSCRIBE = (): (() => void) => () => undefined;
const NO_SNAPSHOT = (): DeviceSnapshot | null => null;

export interface EmptyReasonProps {
  readonly widget: Pick<ContentWidget, 'device_types' | 'availability'>;
  readonly scopeCodes: readonly number[] | null;
  readonly range: { readonly fromMs: number; readonly toMs: number };
  readonly rawRows: number;
  /** 이 카드의 조건(DSL 글). 비었으면 "조건 보기"를 두지 않는다. */
  readonly conditionText: string;
  /** 같은 조건으로 검색을 여는 주소(없으면 `null`). */
  readonly searchHref: string | null;
}

export function EmptyReason(props: EmptyReasonProps) {
  const probe = useContext(DeviceProbeContext);
  const snapshot = useSyncExternalStore(probe?.subscribe ?? NO_SUBSCRIBE, probe?.current ?? NO_SNAPSHOT);
  useEffect(() => {
    probe?.ensure();
  }, [probe]);
  const cause = emptyCause({ widget: props.widget, scopeCodes: props.scopeCodes, snapshot, range: props.range, rawRows: props.rawRows });
  return (
    <div className="cb-placeholder cb-empty" role="note" data-cause={cause.kind}>
      <span>{causeText(cause)}</span>
      <CauseLink cause={cause} {...props} />
    </div>
  );
}

/** 이유 한 줄(사람 글). */
export function causeText(cause: EmptyCause): string {
  switch (cause.kind) {
    case 'no_device':
      return `${cause.types.length > 0 ? `${cause.types.join('·')} ` : ''}장비가 등록돼 있지 않아 0건이다`;
    case 'no_receive':
      return `장비 ${cause.devices}대가 이 기간에 로그를 보내지 않았다${cause.lastMs === null ? ' (받은 적 없음)' : ` (마지막 수신 ${formatDateTimeShort(cause.lastMs) ?? '?'})`}`;
    case 'unmapped':
      return `필드가 매핑되지 않아 셀 수 없다 — ${cause.detail}`;
    case 'no_match':
      return cause.rowFiltered ? '받은 행은 있지만 이 표의 행 조건에 맞는 것이 없다' : '로그는 들어오지만 이 카드 조건에 맞는 것이 없다';
    case 'unknown':
      return '이 기간에 해당 행이 없다';
    default: {
      const exhaustive: never = cause;
      return String(exhaustive);
    }
  }
}

function CauseLink({ cause, conditionText, searchHref }: { readonly cause: EmptyCause } & EmptyReasonProps) {
  switch (cause.kind) {
    case 'no_device':
      return <a href={`#${PATHS.devices}`}>장비 등록 ›</a>;
    case 'no_receive':
      return <a href={`#${PATHS.ingestionStatus}`}>수신 상태 ›</a>;
    case 'unmapped':
      return <a href={`#${PATHS.logTypes}`}>로그 유형 ›</a>;
    case 'no_match':
    case 'unknown':
      if (conditionText.length === 0) return null;
      return (
        <details className="cb-empty__cond">
          <summary>조건 보기</summary>
          <code>{conditionText}</code>
          {searchHref !== null && <a href={searchHref}>검색에서 열기 ›</a>}
        </details>
      );
    default:
      return null;
  }
}
