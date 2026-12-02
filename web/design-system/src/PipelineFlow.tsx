/**
 * `수신 → 파싱 → Journal → 저장` 단계도.
 *
 * **이 화면의 핵심이다** (J1 화면 1): 어느 단계에서 막히는지가 한눈에 보여야 한다.
 * 판단 근거는 명세의 값뿐이다:
 * - `stages[].backpressure`가 `true`면 그 단계가 막혔다.
 * - `consumers[].lag_records`가 임계치를 넘으면 적체로 본다.
 * - 그 단계를 올리는 프로세스의 `processes[].status`가 `ok`가 아니면 **값이 없다.**
 *   마지막 값을 계속 그리지 않는다.
 */
import {
  COLLECT_STATUS_LABELS,
  NO_DATA,
  STAGE_LABELS,
  STAGE_ORDER,
  formatBytesPerSec,
  formatNumber,
  isCollecting,
  sameProcess,
  type ConsumerLag,
  type PipelineSnapshot,
  type StageName,
} from '@web/api-client';
import { StatusBadge, type StatusTone } from './primitives.tsx';

/**
 * 적체를 "막혔다"로 볼 임계치(레코드 수).
 *
 * 명세에 임계치가 없다 — 소비자 lag은 값만 내려온다(ops-metrics.yaml `ConsumerLag`).
 * 그래서 **화면이 정한 값**이고, 여기 한 곳에만 둔다.
 * TODO(J1): 실제 PoC 측정 후 조정하거나, 서버가 임계치를 내려주게 F4에 제안한다.
 */
export const LAG_WARN_RECORDS = 50_000;

/** 큐 점유율이 이 비율을 넘으면 경고로 본다. */
export const QUEUE_WARN_RATIO = 0.5;

interface StageView {
  readonly stage: StageName;
  readonly label: string;
  readonly collecting: boolean;
  readonly statusLabel: string;
  readonly eps: number | null;
  readonly bytesPerSec: number | null;
  readonly queueDepth: number | null;
  readonly queueCapacity: number | null;
  readonly backpressure: boolean | null;
  readonly lag: readonly ConsumerLag[];
  readonly tone: StatusTone;
  readonly toneLabel: string;
}

/** 이 단계에 걸린 소비자 적체. `store_insert`만 Journal 소비자를 가진다. */
function consumersForStage(
  stage: StageName,
  snapshot: PipelineSnapshot,
): readonly ConsumerLag[] {
  if (stage !== 'store_insert') return [];
  return (snapshot.consumers ?? []).filter((consumer) => consumer.consumer === 'store');
}

function toneFor(
  collecting: boolean,
  backpressure: boolean | null,
  queueRatio: number | null,
  lagRecords: number | null,
): { tone: StatusTone; label: string } {
  if (!collecting) return { tone: 'neutral', label: '데이터 없음' };
  if (backpressure === true) return { tone: 'critical', label: '역압 — 막혔다' };
  if (lagRecords !== null && lagRecords > LAG_WARN_RECORDS) {
    return { tone: 'serious', label: '적체' };
  }
  if (queueRatio !== null && queueRatio > QUEUE_WARN_RATIO) {
    return { tone: 'warning', label: '큐 증가' };
  }
  return { tone: 'good', label: '정상' };
}

function buildStageViews(snapshot: PipelineSnapshot): readonly StageView[] {
  return STAGE_ORDER.map((stage) => {
    const metrics = snapshot.stages?.find((entry) => entry.stage === stage);
    // (process, instance)로 찾는다(S4 규칙 1). 이름만 보면 ingest-go의 단계에 ingest-java의 상태가 붙는다.
    const owner =
      metrics === undefined ? undefined : snapshot.processes.find((entry) => sameProcess(entry, metrics));
    // 지표를 올리는 프로세스의 수집이 깨졌으면 그 단계의 값은 믿을 수 없다 (규칙 1).
    const collecting = metrics !== undefined && isCollecting(owner?.status);
    const lag = consumersForStage(stage, snapshot);
    const lagRecords = collecting ? (lag[0]?.lag_records ?? null) : null;
    const queueDepth = collecting ? (metrics?.queue_depth ?? null) : null;
    const queueCapacity = collecting ? (metrics?.queue_capacity ?? null) : null;
    const queueRatio =
      queueDepth !== null && queueCapacity !== null && queueCapacity > 0
        ? queueDepth / queueCapacity
        : null;
    const backpressure = collecting ? (metrics?.backpressure ?? null) : null;
    const { tone, label } = toneFor(collecting, backpressure, queueRatio, lagRecords);

    return {
      stage,
      label: STAGE_LABELS[stage],
      collecting,
      statusLabel:
        owner?.status === undefined
          ? '지표 없음'
          : COLLECT_STATUS_LABELS[owner.status],
      eps: collecting ? (metrics?.eps ?? null) : null,
      bytesPerSec: collecting ? (metrics?.bytes_per_sec ?? null) : null,
      queueDepth,
      queueCapacity,
      backpressure,
      lag,
      tone,
      toneLabel: label,
    };
  });
}

export interface PipelineFlowProps {
  /**
   * 그릴 스냅샷. **`null`이면 전체가 "데이터 없음"이다.** 스트림이 끊겼을 때 호출자가
   * 마지막 스냅샷을 넘기지 않아야 한다 (ops-metrics.yaml 스트림 §끊김).
   */
  readonly snapshot: PipelineSnapshot | null;
}

export function PipelineFlow({ snapshot }: PipelineFlowProps) {
  if (snapshot === null) {
    return (
      <div className="ds-flow">
        {STAGE_ORDER.map((stage, at) => (
          <Stage
            key={stage}
            view={{
              stage,
              label: STAGE_LABELS[stage],
              collecting: false,
              statusLabel: '스트림 끊김',
              eps: null,
              bytesPerSec: null,
              queueDepth: null,
              queueCapacity: null,
              backpressure: null,
              lag: [],
              tone: 'neutral',
              toneLabel: '데이터 없음',
            }}
            last={at === STAGE_ORDER.length - 1}
          />
        ))}
      </div>
    );
  }

  const views = buildStageViews(snapshot);
  return (
    <div className="ds-flow">
      {views.map((view, at) => (
        <Stage key={view.stage} view={view} last={at === views.length - 1} />
      ))}
    </div>
  );
}

function Stage({ view, last }: { readonly view: StageView; readonly last: boolean }) {
  const classes = ['ds-flow__stage'];
  if (!view.collecting) classes.push('ds-flow__stage--nodata');
  else if (view.tone === 'critical') classes.push('ds-flow__stage--blocked');
  else if (view.tone === 'serious' || view.tone === 'warning') {
    classes.push('ds-flow__stage--warn');
  }

  const lag = view.lag[0];
  return (
    <>
      <div className={classes.join(' ')}>
        <span className="ds-flow__name">
          {view.label}
          <StatusBadge tone={view.tone} label={view.toneLabel} title={view.statusLabel} />
        </span>
        <span className="ds-flow__eps">
          {view.eps === null ? NO_DATA : `${formatNumber(view.eps)} EPS`}
        </span>
        <span className="ds-flow__line">{formatBytesPerSec(view.bytesPerSec)}</span>
        <span className="ds-flow__line">
          큐{' '}
          {view.queueDepth === null
            ? NO_DATA
            : `${formatNumber(view.queueDepth)}${
                view.queueCapacity === null ? '' : ` / ${formatNumber(view.queueCapacity)}`
              }`}
        </span>
        {lag !== undefined && (
          <span className="ds-flow__line">
            적체 {formatNumber(lag.lag_records)}건
            {lag.lag_seconds == null ? '' : ` · ${formatNumber(lag.lag_seconds)}초`}
          </span>
        )}
        {!view.collecting && (
          <span className="ds-flow__line">원천 상태: {view.statusLabel}</span>
        )}
      </div>
      {!last && (
        <span className="ds-flow__arrow" aria-hidden="true">
          →
        </span>
      )}
    </>
  );
}
