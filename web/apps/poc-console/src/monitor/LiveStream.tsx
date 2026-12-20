/**
 * 실시간 지표 화면들(System › Ingestion › Status, Monitor › System, Monitor › Devices)이 함께 쓰는 스트림 구독과 머리말 도구.
 *
 * 옛 모니터링 화면(J4)의 앞부분을 그대로 옮겼다(J10에서 화면을 나누며). 화면마다 구독을 따로 연다 — 경로별로 다른 화면이
 * 마운트되고 떠나면 정리된다(usePipelineStream 계약). 알림 벨의 앱 수준 구독과 겹치는 문제는 J6 남은 문제 1 그대로다.
 */
import {
  NO_DATA,
  STREAM_STATE_DETAILS,
  STREAM_STATE_LABELS,
  STREAM_STATE_TONES,
  focusInstance,
  formatTimestamp,
  isKnown,
  multiInstanceNames,
  type History,
  type PipelineSnapshot,
  type StreamState,
} from '@web/api-client';
import { EmptyState, ProblemView, StatusBadge } from '@web/design-system';
import { PageTools } from '@web/shell';
import { useState, type ReactNode } from 'react';
import { usePipelineStream } from '../hooks/usePipelineStream.ts';

export interface FocusedPipeline {
  /** 고른 instance로 좁힌 스냅샷. 끊겼으면 `null`. */
  readonly snapshot: PipelineSnapshot | null;
  /** 좁히기 전 스냅샷(프로세스 목록 등 전체가 필요한 곳). */
  readonly full: PipelineSnapshot | null;
  readonly state: StreamState;
  readonly history: History;
  readonly since: number | null;
  readonly error: unknown;
  /** 같은 역할이 둘 이상 떠 있을 때의 instance 이름들. 하나뿐이면 비어 있다. */
  readonly instances: readonly string[];
  readonly instance: string | null;
  readonly pick: (instance: string) => void;
}

/**
 * 파이프라인 스트림을 구독하고, 같은 역할을 둘 이상 띄운 구성(ingest-go와 ingest-java, S4)이면 하나를 골라 그 행만 남긴다.
 * 합산은 명세가 금한다(S4 규칙 4). 끊긴 동안은 instance 목록을 유지한다 — 비우면 다시 붙을 때 추이가 지워진다.
 */
export function useFocusedPipeline(): FocusedPipeline {
  const [picked, setPicked] = useState<string | null>(null);
  const [instances, setInstances] = useState<readonly string[]>([]);
  // 고른 값이 사라졌으면(그 프로세스를 내렸으면) 첫 번째로 돌아간다.
  const instance = picked !== null && instances.includes(picked) ? picked : (instances[0] ?? null);
  const { snapshot: full, state, history, since, error } = usePipelineStream(instance);
  const names = full === null ? instances : multiInstanceNames(full);
  if (JSON.stringify(names) !== JSON.stringify(instances)) setInstances(names);
  const snapshot = full === null ? null : focusInstance(full, instance);
  return { snapshot, full, state, history, since, error, instances, instance, pick: setPicked };
}

/**
 * 머리말 오른쪽의 실시간 상태(스트림 상태 · 창 · 이력 시작 · instance 고르기)와 화면 동작.
 * 레이아웃 규칙 6(J8): 질의·기간·필터가 없는 화면은 도구 줄을 두지 않고 실시간 상태를 머리말에 둔다.
 */
export function LiveTools({ live, children }: { readonly live: FocusedPipeline; readonly children?: ReactNode }) {
  const { state, snapshot, since, instances, instance, pick } = live;
  return (
    <PageTools>
      <StatusBadge
        tone={STREAM_STATE_TONES[state]}
        label={STREAM_STATE_LABELS[state]}
        title={STREAM_STATE_DETAILS[state]}
      />
      <span className="mon-toolbar__meta">
        창 {snapshot?.window_seconds ?? NO_DATA}초 · 이력 시작{' '}
        {since === null ? NO_DATA : formatTimestamp(new Date(since).toISOString())}
      </span>
      {instances.length > 0 && (
        <label
          className="mon-toolbar__instance"
          title="같은 역할의 프로세스가 둘 이상 떠 있다. 아래 값은 고른 instance의 것이다(합산하지 않는다). 바꾸면 추이를 새로 쌓는다."
        >
          instance
          <select className="ds-select" value={instance ?? ''} onChange={(event) => pick(event.target.value)}>
            {instances.map((name) => (
              <option key={name} value={name}>
                {name}
              </option>
            ))}
          </select>
        </label>
      )}
      {children}
    </PageTools>
  );
}

/** 오류·끊김 알림 줄. 본문 그리드 위에 따로 둔다(그리드 정렬을 흐트러뜨리지 않게). 지표가 끊기면 수치를 비웠다고 알린다. */
export function LiveStatus({ live }: { readonly live: FocusedPipeline }) {
  const connected = live.full !== null;
  if (!isKnown(live.error) && connected) return null;
  return (
    <div className="ds-page__status">
      {isKnown(live.error) && <ProblemView error={live.error} />}
      {!connected && (
        <EmptyState
          icon="activity"
          title="지표가 들어오지 않는다"
          detail={`${STREAM_STATE_LABELS[live.state]} — 수치를 비웠다.`}
        />
      )}
    </div>
  );
}
