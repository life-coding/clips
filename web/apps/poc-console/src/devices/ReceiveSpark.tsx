/**
 * 등록 장비 요약의 "수신 중" 타일 옆 작은 추이: 최근 1시간, 등록 장비가 보낸 로그 건수(1분 단위).
 *
 * 왜 이 타일에만 두나: 등록 대수·끊김 대수는 거의 변하지 않아 추이선이 늘 평평하다(뜻이 없다). 이 화면에서 실제로 움직이는 값은
 * 들어오는 양뿐이고, 그 선이 평소처럼 흐르면 정상·꺼지면 문제다(사용자 결정 2026-12-27: 단순하게, 뜻이 있는 정보만).
 *
 * 그리지 못하면(질의 실패·값 없음) 아무것도 그리지 않는다 — 타일의 숫자는 수신 상태 API에서 오므로 이 선이 없어도 화면은 온전하다.
 */
import { useEffect, useMemo, useState } from 'react';
import { Sparkline } from '@web/design-system';
import { stats, useAsync, type Range } from '../alerts/data.ts';

const HOUR_MS = 3_600_000;
const STEP_MS = 60_000;
/** 다시 읽는 주기. 1분 버킷이라 더 자주 읽어도 그림이 같다. */
const REFRESH_MS = 60_000;

/** 등록 장비의 로그만 센다 — 미등록 출발지는 `device_id = 0`으로 저장된다. */
const REGISTERED = { op: 'gt', field: 'device_id', value: { type: 'int64', value: 0 } } as const;

export function ReceiveSpark() {
  const [tick, setTick] = useState(0);
  useEffect(() => {
    const timer = setInterval(() => setTick((current) => current + 1), REFRESH_MS);
    return () => clearInterval(timer);
  }, []);
  // 읽을 때의 "지금"으로 구간을 고정한다 — 렌더마다 구간이 바뀌어 다시 묻지 않게.
  const range = useMemo<Range>(() => {
    const to = Math.floor(Date.now() / STEP_MS) * STEP_MS;
    return { fromMs: to - HOUR_MS, toMs: to, field: 'recv_time' };
    // eslint-disable-next-line react-hooks/exhaustive-deps -- tick이 바뀔 때 다시 푼다.
  }, [tick]);
  const trend = useAsync(`devices-receive|${range.toMs}`, (signal) =>
    stats(REGISTERED, range, { kind: 'time_series', interval: '1m', metrics: [{ op: 'count' }] }, signal),
  );
  const values = useMemo(() => {
    if (trend.data === null) return null;
    const out: number[] = [];
    for (let at = range.fromMs; at < range.toMs; at += STEP_MS) out.push(0);
    for (const row of trend.data) {
      const at = Date.parse(String(row['bucket_start'] ?? ''));
      const index = Math.floor((at - range.fromMs) / STEP_MS);
      const count = Number(row['count']);
      if (index >= 0 && index < out.length && Number.isFinite(count)) out[index] = count;
    }
    return out;
  }, [trend.data, range]);
  if (values === null || values.every((value) => value === 0)) return null;
  return <Sparkline values={values} width={110} height={30} label="최근 1시간 수신량 추이(등록 장비, 1분 단위)" />;
}
