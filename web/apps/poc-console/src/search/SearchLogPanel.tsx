/**
 * 검색 결과 한 행 → 옆 패널(J42, SR-G3·SS-R7): **원본 + 같은 장비 앞뒤 로그**. 알람 화면(J31)의 LogPanel을 그대로 쓴다 —
 * 같은 로그를 두 화면이 다르게 보이지 않게(앞뒤 기준·±5건·20건씩 더·행을 누르면 가운데로).
 *
 * 받은 페이지 안 이동(문서 플라이아웃의 이전·다음)과 다르다: 앞뒤 로그는 서버에 다시 묻는다(같은 장비·시간순, 1시간 폭).
 * LogPanel은 알람 화면 맥락(AlertScreenContext)을 읽는다. 검색 화면에서는 그 맥락을 이 패널에 필요한 만큼만 채운다 —
 * 개체 값을 누르면 알람 화면의 개체 패널 대신 **검색 조건 칩**으로 더한다(검색 화면의 기본 동작 SS-R4).
 */
import { useCallback, useEffect, useMemo, useState } from 'react';
import { LogBody, LogHead } from '../alerts/LogPanel.tsx';
import { AlertScreenContext, type AlertScreen } from '../alerts/parts.tsx';
import { useDeviceDirectory } from '../alerts/data.ts';
import type { PanelLogRow } from '../alerts/model.ts';
import { useContentEnv } from '../content/environment.tsx';
import '../alerts/alerts.css';

export interface SearchLogPanelProps {
  readonly row: PanelLogRow;
  /** 개체 값 → 검색 조건 칩. */
  readonly onAddCondition: (field: string, value: string) => void;
  readonly onClose: () => void;
}

export function SearchLogPanel({ row, onAddCondition, onClose }: SearchLogPanelProps) {
  const devices = useDeviceDirectory();
  const { entities } = useContentEnv();
  // 패널 안에서 앞뒤 행을 누르면 그 로그가 가운데로 온다(쌓지 않고 바꾼다 — LogPanel 규칙).
  const [current, setCurrent] = useState<PanelLogRow>(row);
  const [toast, setToast] = useState<string | null>(null);
  useEffect(() => setCurrent(row), [row]);
  useEffect(() => {
    if (toast === null) return undefined;
    const timer = setTimeout(() => setToast(null), 2500);
    return () => clearTimeout(timer);
  }, [toast]);
  useEffect(() => {
    const onKey = (event: globalThis.KeyboardEvent): void => {
      if (event.key === 'Escape' && !event.defaultPrevented) onClose();
    };
    globalThis.addEventListener('keydown', onKey);
    return () => globalThis.removeEventListener('keydown', onKey);
  }, [onClose]);

  const openEntity = useCallback(
    (field: string, value: string) => {
      onAddCondition(field, value);
      setToast(`조건에 ${field} = ${value}를 더했다`);
    },
    [onAddCondition],
  );
  const screen: AlertScreen = useMemo(
    () => ({
      alerts: [],
      entities,
      devices,
      meId: null,
      canManage: false,
      nowMs: Date.now(),
      openAlert: () => undefined,
      openEntity,
      openLog: (next: PanelLogRow) => setCurrent({ fields: next.fields, raw: next.raw ?? null }),
      // 범주 값(장비 등)도 검색에서는 조건 칩이다.
      addPill: () => undefined,
      toast: setToast,
      find: (text: string) => setToast(`"${text}"`),
    }),
    [entities, devices, openEntity],
  );

  return (
    <AlertScreenContext.Provider value={screen}>
      <aside className="al-panel search-logpanel" aria-label="옆 패널: 원본과 앞뒤 로그" tabIndex={-1}>
        <div className="al-panel__head">
          <nav className="al-stack" aria-label="패널">
            <span className="al-stack__here">원본 · 같은 장비 앞뒤 로그</span>
            <button type="button" className="al-stack__x" aria-label="옆 패널 닫기" title="닫기 (Esc)" onClick={onClose}>
              ✕
            </button>
          </nav>
          <LogHead row={current} />
        </div>
        <div className="al-panel__body">
          <LogBody key={JSON.stringify(current.fields)} row={current} />
        </div>
        {toast !== null && (
          <div className="al-toast" role="status">
            {toast}
          </div>
        )}
      </aside>
    </AlertScreenContext.Provider>
  );
}
