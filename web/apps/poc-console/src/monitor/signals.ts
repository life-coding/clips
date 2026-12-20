/**
 * Ingestion › Status·Monitor › System 화면의 "이상 신호"와 "평소 대비 편차" (docs/ui/monitoring-analysis.md §2.3).
 *
 * - 이상한 것이 위로: 신호를 심각한 순으로 줄 세운다. 정상이면 빈 목록이다.
 * - 평소 대비: 서버 이력이 없어서(미결정 O2) **이 화면이 모은 최근 5분 평균**을 평소로 쓴다.
 *   그래서 화면을 막 연 직후(점이 적을 때)는 편차를 말하지 않는다.
 *
 * 임계치는 단계도(design-system/PipelineFlow)와 같은 값을 쓴다 — 두 곳의 판단이 어긋나지 않게.
 * 순수 함수만 둔다(테스트: __tests__/monitor-signals.test.ts).
 */
import {
  COLLECT_STATUS_LABELS,
  STAGE_LABELS,
  formatNumber,
  isCollecting,
  processId,
  sameProcess,
  type History,
  type PipelineSnapshot,
  type StreamState,
} from '@web/api-client';
import { LAG_WARN_RECORDS, QUEUE_WARN_RATIO } from '@web/design-system';

/** tmpfs 사용률 경고선. spec/journal/segment-format.md §2.1의 spill 임계치와 같다. */
export const TMPFS_WARN_RATIO = 0.7;

/** 편차를 말하려면 필요한 최소 점 수. 1초 주기라 30초치다. 그보다 적으면 평균이 흔들린다. */
export const MIN_BASELINE_POINTS = 30;

/** 이 범위 안의 편차는 "평소와 비슷"으로 말한다. 숫자 하나하나의 흔들림을 경보처럼 보이지 않게. */
const STEADY_BAND = 0.1;

export type SignalTone = 'critical' | 'serious' | 'warning';

/**
 * 신호가 어느 화면의 것인가(J10). `pipeline` = 수신 → 파싱 → Journal → 저장(System › Ingestion › Status),
 * `system` = 어플라이언스 자체(프로세스·디스크·tmpfs, Monitor › System), `all` = 둘 다(지표 스트림 끊김 — 둘 다 비게 된다).
 */
export type SignalScope = 'pipeline' | 'system' | 'all';

export interface Signal {
  readonly key: string;
  readonly tone: SignalTone;
  /** 한 줄 제목. 무엇이 문제인지. */
  readonly title: string;
  /** 근거 수치나 다음에 볼 곳. */
  readonly detail: string;
  readonly scope: SignalScope;
}

const TONE_ORDER: Record<SignalTone, number> = { critical: 0, serious: 1, warning: 2 };

/** 스냅샷과 스트림 상태에서 이상 신호를 뽑아 심각한 순으로 돌려준다. */
export function collectSignals(snapshot: PipelineSnapshot | null, stream: StreamState): readonly Signal[] {
  const signals: Signal[] = [];
  if (stream !== 'live' || snapshot === null) {
    signals.push({
      key: 'stream',
      scope: 'all',
      tone: 'critical',
      title: '실시간 지표가 끊겼다',
      detail: '마지막 값을 계속 그리지 않기 위해 수치를 비웠다. server와 연결 상태를 본다.',
    });
    return signals;
  }

  for (const process of snapshot.processes) {
    // 구성에 없는 프로세스는 이상이 아니다(일부러 띄우지 않았다).
    if (isCollecting(process.status) || process.status === 'not_configured') continue;
    const name = processId(process) ?? process.process;
    signals.push({
      key: `process:${name}`,
      scope: 'system',
      tone: 'critical',
      title: `${name} 지표 수집 실패`,
      detail: `${COLLECT_STATUS_LABELS[process.status]}${process.scrape_error ? ` — ${process.scrape_error}` : ''}. 이 프로세스가 원천인 지표는 비어 있다.`,
    });
  }

  for (const stage of snapshot.stages ?? []) {
    const owner = snapshot.processes.find((entry) => sameProcess(entry, stage));
    if (!isCollecting(owner?.status)) continue;
    const label = STAGE_LABELS[stage.stage];
    if (stage.backpressure === true) {
      signals.push({ key: `bp:${stage.stage}`, scope: 'pipeline', tone: 'critical', title: `${label} 단계 역압`, detail: '앞 단계가 막혀 받지 못하고 있다.' });
      continue;
    }
    const depth = stage.queue_depth ?? null;
    const capacity = stage.queue_capacity ?? null;
    if (depth !== null && capacity !== null && capacity > 0 && depth / capacity > QUEUE_WARN_RATIO) {
      signals.push({
        key: `queue:${stage.stage}`,
        scope: 'pipeline',
        tone: 'warning',
        title: `${label} 큐 증가`,
        detail: `큐 ${formatNumber(depth)} / ${formatNumber(capacity)} (${Math.round((depth / capacity) * 100)}%)`,
      });
    }
  }

  for (const consumer of snapshot.consumers ?? []) {
    const lag = consumer.lag_records ?? null;
    if (lag !== null && lag > LAG_WARN_RECORDS) {
      signals.push({
        key: `lag:${consumer.consumer}`,
        scope: 'pipeline',
        tone: 'serious',
        title: `${consumer.consumer} 소비자 적체`,
        detail: `${formatNumber(lag)}건 밀림 (경고선 ${formatNumber(LAG_WARN_RECORDS)}건)`,
      });
    }
  }

  const loss = snapshot.latency?.event_loss_ratio ?? null;
  if (loss !== null && loss > 0) {
    signals.push({ key: 'loss', scope: 'pipeline', tone: 'critical', title: '이벤트 유실', detail: `유실률 ${(loss * 100).toFixed(3)}%` });
  }
  const forced = (snapshot.journal?.streams ?? []).filter((stream) => (stream.segments_force_deleted_total ?? 0) > 0);
  if (forced.length > 0) {
    signals.push({
      key: 'forced',
      scope: 'pipeline',
      tone: 'serious',
      title: 'Journal 세그먼트 강제 삭제',
      detail: `${forced.map((stream) => stream.stream).join(', ')} — 읽기 전에 지워진 세그먼트가 있다(유실).`,
    });
  }
  if (snapshot.io?.spill_active === true) {
    signals.push({ key: 'spill', scope: 'system', tone: 'warning', title: 'spill 발생 중', detail: 'tmpfs 상한을 넘어 디스크로 옮기고 있다.' });
  } else {
    const ratio = snapshot.io?.tmpfs_used_ratio ?? null;
    if (ratio !== null && ratio >= TMPFS_WARN_RATIO) {
      signals.push({
        key: 'tmpfs',
        scope: 'system',
        tone: 'warning',
        title: 'tmpfs 사용률 높음',
        detail: `${Math.round(ratio * 100)}% (임계치 ${Math.round(TMPFS_WARN_RATIO * 100)}%)`,
      });
    }
  }
  const unregistered = snapshot.ingest?.unregistered_devices ?? null;
  if (unregistered !== null && unregistered > 0) {
    signals.push({
      key: 'unregistered',
      scope: 'pipeline',
      tone: 'warning',
      title: `미등록 장비 ${formatNumber(unregistered)}대`,
      detail: '출발지 IP 기준. 이 출발지의 로그는 장비 없이(device_id = 0) 저장된다 — System › Devices에서 등록하면 이후 로그부터 그 장비로 들어온다.',
    });
  }

  return signals.sort((a, b) => TONE_ORDER[a.tone] - TONE_ORDER[b.tone]);
}

/** 한 화면에 보일 신호만 남긴다. `all` 신호(스트림 끊김)는 어느 화면에나 남는다. 순서는 그대로(심각한 순). */
export function signalsFor(signals: readonly Signal[], scope: Exclude<SignalScope, 'all'>): readonly Signal[] {
  return signals.filter((signal) => signal.scope === scope || signal.scope === 'all');
}

export interface Deviation {
  /** 지금 값 ÷ 평균. */
  readonly ratio: number;
  /** 화면에 적을 문장. */
  readonly text: string;
}

/**
 * 지금 값이 이 화면이 모은 평균과 얼마나 다른가.
 *
 * @returns 점이 `MIN_BASELINE_POINTS`보다 적거나, 평균이 0이거나, 지금 값을 모르면 `null`.
 */
export function deviationFromBaseline(history: History, series: string, current: number | null | undefined): Deviation | null {
  if (current === null || current === undefined || !Number.isFinite(current)) return null;
  const values = history.points
    .map((point) => point.values[series])
    .filter((value): value is number => typeof value === 'number' && Number.isFinite(value));
  if (values.length < MIN_BASELINE_POINTS) return null;
  const mean = values.reduce((sum, value) => sum + value, 0) / values.length;
  if (mean <= 0) return null;
  const ratio = current / mean;
  const minutes = Math.round(history.windowSeconds / 60);
  if (Math.abs(ratio - 1) <= STEADY_BAND) return { ratio, text: `${minutes}분 평균과 비슷` };
  return { ratio, text: `${minutes}분 평균의 ${ratio.toFixed(ratio >= 10 ? 0 : 1)}배` };
}
