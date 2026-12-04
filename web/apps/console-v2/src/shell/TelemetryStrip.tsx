/**
 * 텔레메트리 줄(J7): 전역 바 아래 한 줄로 파이프라인의 지금 값과 최근 흐름을 늘 보인다.
 *
 * 왜: 검색·통계·수신 화면에 있을 때도 "지금 들어오고 있나, 밀리고 있나"를 알아야 한다(관제 화면 원칙). 모니터링
 * 화면은 같은 값을 KPI 줄로 이미 크게 보이므로 거기서는 그리지 않는다(App).
 *
 * 콘셉트마다 생김새가 다르다(같은 DOM, `concepts/*.css`): A는 유리 칩, B는 고정폭 숫자의 계측 띠, C는 추이선 카드.
 * 색은 상태에만 쓴다 — 기본은 무채색이고 경고(적체 초과·끊김)일 때만 `data-tone`으로 물든다.
 * 끊기면 값을 지우고 "—"를 보인다. 마지막 값을 계속 보이지 않는다(ops-metrics.yaml §끊김).
 */
import { formatBytes, formatBytesPerSec, formatNumber, toSeriesData } from '@web/api-client';
import { LAG_WARN_RECORDS } from '@web/design-system';
import { HISTORY_SERIES } from '../v1.ts';
import { Sparkline } from './Sparkline.tsx';
import type { Live } from './useLive.ts';

type Tone = 'good' | 'warning' | 'critical' | 'neutral';

interface Item {
  readonly key: string;
  readonly label: string;
  readonly value: string;
  readonly series?: string;
  readonly tone: Tone;
}

/** 줄에 그릴 최근 점 수. 1초 주기라 2분이다 — 좁은 칸에서 5분을 다 그리면 점이 뭉친다. */
const SPARK_POINTS = 120;

const STATE_LABELS = {
  connecting: '연결 중',
  live: '실시간',
  stalled: '지연',
  disconnected: '끊김',
} as const;

function stage(snapshot: Live['snapshot'], name: string): number | null {
  return snapshot?.stages?.find((entry) => entry.stage === name)?.eps ?? null;
}

export function telemetryItems(live: Live): readonly Item[] {
  const { snapshot, state, signals, pending } = live;
  const lag = snapshot?.consumers?.find((entry) => entry.consumer === 'store')?.lag_records ?? null;
  const heap = snapshot?.resources?.find((entry) => entry.process === 'server')?.jvm_heap_used_bytes ?? null;
  const worst = signals.some((signal) => signal.tone === 'critical')
    ? 'critical'
    : signals.length > 0
      ? 'warning'
      : 'good';
  return [
    {
      key: 'stream',
      label: '스트림',
      value: STATE_LABELS[state],
      tone: state === 'live' ? 'good' : state === 'connecting' ? 'neutral' : 'critical',
    },
    { key: 'recv', label: '수신', value: `${formatNumber(stage(snapshot, 'recv'))} eps`, series: HISTORY_SERIES.recvEps, tone: 'neutral' },
    { key: 'store', label: '저장', value: `${formatNumber(stage(snapshot, 'store_insert'))} eps`, series: HISTORY_SERIES.storeEps, tone: 'neutral' },
    {
      key: 'lag',
      label: '저장 적체',
      value: formatNumber(lag),
      series: HISTORY_SERIES.storeLag,
      tone: lag !== null && lag > LAG_WARN_RECORDS ? 'warning' : 'neutral',
    },
    { key: 'journal', label: 'Journal 쓰기', value: formatBytesPerSec(snapshot?.io?.journal_write_bytes_per_sec), series: HISTORY_SERIES.journalBytesPerSec, tone: 'neutral' },
    { key: 'heap', label: '힙', value: formatBytes(heap), series: HISTORY_SERIES.heapUsed, tone: 'neutral' },
    {
      key: 'signals',
      label: '이상 신호',
      value: pending ? '확인 중' : `${signals.length}건`,
      tone: pending ? 'neutral' : worst,
    },
  ];
}

export function TelemetryStrip({ live }: { readonly live: Live }) {
  const items = telemetryItems(live);
  const names = items.flatMap((item) => (item.series === undefined ? [] : [item.series]));
  const data = toSeriesData(live.history, names);
  const seriesOf = (name: string): readonly (number | null)[] => (data[names.indexOf(name) + 1] ?? []).slice(-SPARK_POINTS);
  return (
    <section className="v2-telemetry" aria-label="파이프라인 요약">
      {items.map((item) => (
        <div key={item.key} className="v2-telemetry__item" data-tone={item.tone}>
          <span className="v2-telemetry__label">{item.label}</span>
          <span className="v2-telemetry__value">{item.value}</span>
          {item.series !== undefined && <Sparkline values={seriesOf(item.series)} />}
        </div>
      ))}
    </section>
  );
}
