/**
 * `수신 → 파싱 → Journal → 저장` 단계도.
 *
 * **이 화면의 핵심이다** (J1 화면 1): 어느 단계에서 막히는지가 한눈에 보여야 한다.
 * 판단 근거는 명세의 값뿐이다:
 * - `stages[].backpressure`가 `true`면 그 단계가 막혔다.
 * - `consumers[].lag_records`가 임계치를 넘으면 적체로 본다.
 * - 그 단계를 올리는 프로세스의 `processes[].status`가 `ok`가 아니면 **값이 없다.**
 *   마지막 값을 계속 그리지 않는다.
 *
 * J10: 단계마다 처리량·지연(p99)·오류·버림·큐·적체를 한 칸에 둔다. `onSelect`를 주면 단계가 눌리는 단추가 되고
 * (`aria-pressed`), 화면이 그 단계의 상세를 아래에 바꿔 그린다(System › Ingestion › Status, docs/ui/navigation.md §1).
 */
import {
  COLLECT_STATUS_LABELS,
  NO_DATA,
  STAGE_LABELS,
  STAGE_ORDER,
  formatBytesPerSec,
  formatMillis,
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
  /** 단계 지연 p99(ms). 수신 단계는 S5의 `latency.recv_p99_ms`다(옛 server·ingest는 주지 않아 `null`). */
  readonly p99Ms: number | null;
  readonly errorsTotal: number | null;
  readonly droppedTotal: number | null;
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

/** 단계별 지연 p99. `LatencyMetrics`에 단계 이름이 따로 있다(ops-metrics.yaml). 수신 단계는 S5에서 `recv_p99_ms`가 생겼다. */
function stageP99(stage: StageName, snapshot: PipelineSnapshot): number | null {
  const latency = snapshot.latency;
  switch (stage) {
    case 'recv':
      return latency?.recv_p99_ms ?? null;
    case 'parse':
      return latency?.parse_p99_ms ?? null;
    case 'journal_append':
      return latency?.journal_append_p99_ms ?? null;
    case 'store_insert':
      return latency?.store_insert_p99_ms ?? null;
    default: {
      const unreachable: never = stage;
      throw new Error(`모르는 단계: ${String(unreachable)}`);
    }
  }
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
      p99Ms: collecting ? stageP99(stage, snapshot) : null,
      errorsTotal: collecting ? (metrics?.errors_total ?? null) : null,
      droppedTotal: collecting ? (metrics?.dropped_total ?? null) : null,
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
  /** 고른 단계. `onSelect`와 함께 쓴다. */
  readonly selected?: StageName | null;
  /** 주면 단계가 눌리는 단추가 된다. 없으면 읽기 전용 단계도다. */
  readonly onSelect?: (stage: StageName) => void;
}

export function PipelineFlow({ snapshot, selected = null, onSelect }: PipelineFlowProps) {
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
              p99Ms: null,
              errorsTotal: null,
              droppedTotal: null,
              lag: [],
              tone: 'neutral',
              toneLabel: '데이터 없음',
            }}
            last={at === STAGE_ORDER.length - 1}
            selected={selected === stage}
            onSelect={onSelect}
          />
        ))}
      </div>
    );
  }

  const views = buildStageViews(snapshot);
  return (
    <div className="ds-flow">
      {views.map((view, at) => (
        <Stage
          key={view.stage}
          view={view}
          last={at === views.length - 1}
          selected={selected === view.stage}
          onSelect={onSelect}
        />
      ))}
    </div>
  );
}

function Stage({
  view,
  last,
  selected,
  onSelect,
}: {
  readonly view: StageView;
  readonly last: boolean;
  readonly selected: boolean;
  readonly onSelect: ((stage: StageName) => void) | undefined;
}) {
  const classes = ['ds-flow__stage'];
  if (onSelect !== undefined) classes.push('ds-flow__stage--button');
  if (selected) classes.push('ds-flow__stage--selected');
  if (!view.collecting) classes.push('ds-flow__stage--nodata');
  else if (view.tone === 'critical') classes.push('ds-flow__stage--blocked');
  else if (view.tone === 'serious' || view.tone === 'warning') {
    classes.push('ds-flow__stage--warn');
  }

  const lag = view.lag[0];
  const body = (
    <>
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
        {/* 좁은 칸(1440)에서 "버림 / 0"처럼 이름과 값이 갈라지지 않게 항목마다 묶어 둔다 — 줄은 항목 사이에서만 바뀐다(J13). */}
        <span className="ds-flow__line ds-flow__line--items">
          <span>p99 {formatMillis(view.p99Ms)}</span>
          <span>오류 {formatNumber(view.errorsTotal)}</span>
          <span>버림 {formatNumber(view.droppedTotal)}</span>
        </span>
        {!view.collecting && (
          <span className="ds-flow__line">원천 상태: {view.statusLabel}</span>
        )}
    </>
  );
  return (
    <>
      {onSelect === undefined ? (
        <div className={classes.join(' ')}>{body}</div>
      ) : (
        <button
          type="button"
          className={classes.join(' ')}
          aria-pressed={selected}
          aria-label={`${view.label} 단계 상세 (${view.toneLabel})`}
          onClick={() => onSelect(view.stage)}
        >
          {body}
        </button>
      )}
      {!last && (
        <span className="ds-flow__arrow" aria-hidden="true">
          →
        </span>
      )}
    </>
  );
}
