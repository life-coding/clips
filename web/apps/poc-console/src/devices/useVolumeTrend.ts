/**
 * 장비 화면 요약 타일의 바탕 추이: 최근 1시간, 받은 로그 건수(1분 단위).
 *
 * 왜 두 타일에만 쓰나: 등록 대수·끊김 대수는 거의 변하지 않아 추이가 늘 평평하다(뜻이 없다). 이 화면에서 실제로 움직이는 값은
 * 들어오는 양뿐이다 — 등록 장비의 수신량(평소처럼 흐르나, 꺼졌나)과 미등록 출발지의 유입량(지금도 보내고 있나).
 * (사용자 결정 2026-12-27: 단순하게, 뜻이 있는 정보만.)
 *
 * 읽지 못하면 `null`이다 — 타일의 숫자는 수신 상태 API에서 오므로 추이가 없어도 화면은 온전하다.
 */
import { useEffect, useMemo, useState } from 'react';
import type { TileTrend } from '@web/design-system';
import { stats, useAsync, type Range } from '../alerts/data.ts';

const HOUR_MS = 3_600_000;
const STEP_MS = 60_000;
/** 다시 읽는 주기. 1분 버킷이라 더 자주 읽어도 그림이 같다. */
const REFRESH_MS = 60_000;

/** 미등록 출발지의 로그는 `device_id = 0`으로 저장된다(ingest-config.md). 등록 장비는 그보다 크다. */
const FILTERS = {
  registered: { op: 'gt', field: 'device_id', value: { type: 'int64', value: 0 } },
  unregistered: { op: 'eq', field: 'device_id', value: { type: 'int64', value: 0 } },
} as const;

export function useVolumeTrend(which: keyof typeof FILTERS): TileTrend | undefined {
  const [tick, setTick] = useState(0);
  useEffect(() => {
    const timer = setInterval(() => setTick((current) => current + 1), REFRESH_MS);
    return () => clearInterval(timer);
  }, []);
  // 읽을 때의 "지금"으로 구간을 고정한다 — 렌더마다 구간이 바뀌어 다시 묻지 않게.
  const range = useMemo<Range>(() => {
    // tick이 바뀔 때(1분마다) 다시 푼다.
    void tick;
    const to = Math.floor(Date.now() / STEP_MS) * STEP_MS;
    return { fromMs: to - HOUR_MS, toMs: to, field: 'recv_time' };
  }, [tick]);
  const trend = useAsync(`devices-volume|${which}|${range.toMs}`, (signal) =>
    stats(FILTERS[which], range, { kind: 'time_series', interval: '1m', metrics: [{ op: 'count' }] }, signal),
  );
  return useMemo(() => {
    if (trend.data === null) return undefined;
    const values: number[] = [];
    for (let at = range.fromMs; at < range.toMs; at += STEP_MS) values.push(0);
    for (const row of trend.data) {
      const index = Math.floor((Date.parse(String(row['bucket_start'] ?? '')) - range.fromMs) / STEP_MS);
      const count = Number(row['count']);
      if (index >= 0 && index < values.length && Number.isFinite(count)) values[index] = count;
    }
    // 한 시간 내내 0이면 그릴 추이가 없다(바닥에 붙은 선은 정보가 아니다).
    if (values.every((value) => value === 0)) return undefined;
    return { values, startMs: range.fromMs, stepMs: STEP_MS, unit: '건/분', period: '최근 1시간' };
  }, [trend.data, range]);
}
