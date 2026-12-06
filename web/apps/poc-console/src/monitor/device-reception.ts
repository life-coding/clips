/**
 * Monitor › Devices의 "로그가 들어오고 있나" 계산 (J10).
 *
 * 장비 대장이 없어서(device-registry, 단계 2) **장비 유형 단위**로 본다. 값은 `PipelineSnapshot.ingest.by_device_type`(EPS·누적)뿐이고
 * 서버는 마지막 수신 시각을 주지 않는다. 그래서 **이 화면이 열린 동안 EPS > 0을 본 마지막 시각**을 화면이 기억한다 —
 * 새로 고치면 사라진다(화면에 밝힌다). 장비 단위·서버 기준 마지막 수신은 J10 남은 문제 3.
 */
import type { PipelineSnapshot } from '@web/api-client';

/** 수신 상태. `receiving` = 지금 창에서 EPS > 0, `stopped` = 받은 적 있는데 지금 0(끊김), `unknown` = EPS를 모른다. */
export type ReceptionState = 'receiving' | 'stopped' | 'unknown';

export interface DeviceTypeReception {
  readonly deviceType: number;
  readonly label: string;
  readonly eps: number | null;
  readonly eventsTotal: number | null;
  readonly state: ReceptionState;
  /** 이 화면이 EPS > 0을 본 마지막 시각(ISO). 본 적 없으면 `null`. */
  readonly lastSeenAt: string | null;
}

/** 장비 유형 코드 → 이 화면이 EPS > 0을 본 마지막 시각(ISO). */
export type LastSeen = ReadonlyMap<number, string>;

/** 새 스냅샷에서 EPS > 0인 유형의 마지막 시각을 스냅샷 수집 시각으로 바꾼다. 나머지는 그대로 둔다(끊긴 유형의 마지막 시각을 지키려고). */
export function updateLastSeen(previous: LastSeen, snapshot: PipelineSnapshot | null): LastSeen {
  const entries = snapshot?.ingest?.by_device_type ?? [];
  if (snapshot === null || entries.length === 0) return previous;
  const next = new Map(previous);
  for (const entry of entries) {
    if (entry.eps != null && entry.eps > 0) next.set(entry.device_type, snapshot.collected_at);
  }
  return next;
}

export function receptionState(eps: number | null | undefined, eventsTotal: number | null | undefined): ReceptionState {
  if (eps == null) return 'unknown';
  if (eps > 0) return 'receiving';
  // EPS가 0인데 누적이 있으면 받다가 멈춘 것이다. 누적도 0이면 이 유형이 표에 나올 이유가 없지만, 나오면 끊김으로 본다(조용히 정상으로 두지 않는다).
  return eventsTotal == null ? 'unknown' : 'stopped';
}

/** 표 행. 끊긴 유형을 위로(이상한 것이 위로, J4), 그다음 EPS가 큰 순. */
export function receptionRows(snapshot: PipelineSnapshot | null, lastSeen: LastSeen): readonly DeviceTypeReception[] {
  const rank: Record<ReceptionState, number> = { stopped: 0, unknown: 1, receiving: 2 };
  return (snapshot?.ingest?.by_device_type ?? [])
    .map((entry) => ({
      deviceType: entry.device_type,
      // 코드값 사전이 없으면 라벨이 null이다. 코드만 보여준다.
      label: entry.label ?? String(entry.device_type),
      eps: entry.eps ?? null,
      eventsTotal: entry.events_total ?? null,
      state: receptionState(entry.eps, entry.events_total),
      lastSeenAt: lastSeen.get(entry.device_type) ?? null,
    }))
    .sort((a, b) => rank[a.state] - rank[b.state] || (b.eps ?? 0) - (a.eps ?? 0));
}
