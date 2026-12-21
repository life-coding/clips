/**
 * 전역 종(J31, alerting.md §4.10 "전역 종 — 화면 계산 신호 → 알람 목록을 읽게 바꾼다", CF-D1).
 *
 * 열린 알람(발생·확인·담당)을 15초마다 읽어 종의 목록과 배지로 넘긴다. 종의 "모두 보기"는 Monitor › 알람이다.
 * 알람 API를 못 쓰면(알람이 없는 옛 server, 로그인 세션 없음 등) 예전처럼 파이프라인 이상 신호(useAlerts)를 보인다 —
 * 종이 조용히 비면 "이상 없음"으로 읽힌다(P4).
 *
 * 부작용: 타이머 하나, 요청마다 `AbortController`. 탭이 숨으면 건너뛴다.
 */
import { useEffect, useMemo, useState } from 'react';
import { BACKGROUND_HEADERS, listAlerts, type Alert } from '@web/api-client';
import type { Notice } from '@web/shell';
import { compareAlerts, HANDLING_LABEL, SEVERITY_RANK } from '../alerts/model.ts';
import { useAlerts } from './useAlerts.ts';

const BELL_POLL_MS = 15_000;
/** 종 목록에 보일 최대 줄 수. 배지는 전체 수다. */
const BELL_ITEMS = 20;

export interface BellAlerts {
  readonly items: readonly Notice[];
  readonly pending: boolean;
  /** 알람 목록에서 왔는가(아니면 파이프라인 신호로 대신했다). */
  readonly fromAlerts: boolean;
  /** 열린 알람 수(메뉴 배지). 모르면 `null`. */
  readonly openCount: number | null;
  /** 대신 쓴 신호의 첫 항목이 어플라이언스 쪽인가(“모두 보기” 행선지). */
  readonly systemFirst: boolean;
}

export function toNotice(alert: Alert): Notice {
  const tone = SEVERITY_RANK[alert.severity] >= SEVERITY_RANK.critical ? 'critical' : alert.severity === 'high' ? 'serious' : 'warning';
  const target = alert.group_values.map((group) => group.value).join(' → ') || (alert.scope_name ?? alert.scope_id);
  return { key: alert.id, tone, title: `${alert.id} ${alert.rule_title}`, detail: `${target} · ${HANDLING_LABEL[alert.handling_state]} · 묶인 ${alert.fire_count}` };
}

export function useBellAlerts(): BellAlerts {
  const signals = useAlerts();
  const [alerts, setAlerts] = useState<readonly Alert[] | null>(null);
  const [failed, setFailed] = useState(false);

  useEffect(() => {
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout> | undefined;
    const run = async (): Promise<void> => {
      if (globalThis.document?.hidden !== true) {
        try {
          const response = await listAlerts({ handlingStates: ['new', 'acknowledged', 'assigned'], limit: 500 }, { signal: controller.signal, headers: BACKGROUND_HEADERS });
          if (controller.signal.aborted) return;
          setAlerts(response.alerts);
          setFailed(false);
        } catch {
          if (controller.signal.aborted) return;
          setFailed(true);
        }
      }
      timer = setTimeout(() => void run(), BELL_POLL_MS);
    };
    void run();
    return () => {
      controller.abort();
      if (timer !== undefined) clearTimeout(timer);
    };
  }, []);

  return useMemo(() => {
    if (failed || alerts === null) {
      return { items: signals.items, pending: alerts === null && !failed ? true : signals.pending, fromAlerts: false, openCount: null, systemFirst: signals.items[0]?.scope === 'system' };
    }
    const sorted = [...alerts].sort(compareAlerts);
    return { items: sorted.slice(0, BELL_ITEMS).map(toNotice), pending: false, fromAlerts: true, openCount: alerts.length, systemFirst: false };
  }, [alerts, failed, signals]);
}
