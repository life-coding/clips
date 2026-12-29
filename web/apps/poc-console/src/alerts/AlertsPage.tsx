/**
 * Monitor › 알람(J31, docs/ui/core-flow.md 확정 v1, 시안 docs/ui/mockups/core-flow/). 전역 종도 이 화면으로 온다(CF-D1).
 *
 * 흐름: 알람 행(1) → 요약의 IP 값(2) → 최근 로그 행(3) = 원본·앞뒤. 화면은 한 번도 바뀌지 않고 오른쪽 옆 패널 안에서 내용만 바뀐다.
 * 처리 줄(확인·나에게 담당·해결…·메모)은 알람에서 연 패널이면 어느 단계에서나 바닥에 남는다(CF-D6).
 *
 * - 목록: 5초 폴링(실시간 · n초 전 갱신), 새 알람은 맨 위 2초 강조, 묶인 건수 = 같은 일로 다시 발동한 횟수(CF-D12, `fire_count`).
 * - 행 전체 = 옆 패널(CF-D2). 행 안의 IP 값(개체)·심각도·장비(범주)는 각자 규칙대로 먼저 받는다.
 * - 옆 패널: 1600px 이상 밀기, 미만 겹치기(CF-D4). 패널 안 ‹ 뒤로 최대 5단(CF-D5). `Esc` 닫기, 표에서 ↑↓로 다음 알람.
 * - 권한: 읽기 관리자(권한 집합에 `change` 없음)는 처리 단추를 **숨긴다**(AC-R11, lead 결정 2026-12-22). 막는 것은 server다.
 * - 로그인 세션이 없으면(`401`) 목록 대신 그 사실을 알린다.
 */
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  ALERT_MEMO_MAX,
  ackAlert,
  addAlertMemo,
  assignAlert,
  canManageAlerts,
  reopenAlert,
  resolveAlert,
  type Alert,
  type AlertDetail,
  type ManualResolutionReason,
} from '@web/api-client';
import { PATHS } from '@web/shell';
import { DataTable, HelpTip, ProblemView, sanitizeCell, useTableColumns, type TableColumn, type TableRow } from '@web/design-system';
import { useContentEnv } from '../content/environment.tsx';
import { useAlertFeed, useDeviceDirectory, useSessionState, type DeviceDirectory } from './data.ts';
import {
  CONDITION_LABEL,
  HANDLING_LABEL,
  REASON_LABEL,
  SEVERITY_LABEL,
  SEVERITY_RANK,
  TAB_LABEL,
  clock,
  compareAlerts,
  crumbLabel,
  elapsed,
  entityOfField,
  entityRange,
  formatCount,
  inTab,
  matchesPill,
  matchesText,
  pillKey,
  pillLabel,
  pushPanel,
  replaceTop,
  tileCounts,
  type AlertPill,
  type AlertTab,
  type EntityRangeChoice,
  type PanelEntry,
  type PanelLogRow,
} from './model.ts';
import { AlertScreenContext, Condition, DeviceValue, EntityValue, Handling, Severity, errorText, useAlertScreen, type AlertScreen } from './parts.tsx';
import { AlertPanelBody, AlertPanelHead, AlertPanelTabs, historyCount, useAlertDetail, useAlertRule, type AlertTabId } from './AlertPanel.tsx';
import { EntityBody, EntityHead } from './EntityPanel.tsx';
import { LogBody, LogHead } from './LogPanel.tsx';
import './alerts.css';

const TOAST_MS = 2_600;

function useNow(stepMs: number): number {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), stepMs);
    return () => clearInterval(timer);
  }, [stepMs]);
  return now;
}

/** 주소의 `?alert=<id>`(종·공유 링크로 바로 그 알람의 패널). */
function alertFromHash(): string | null {
  const hash = globalThis.location?.hash ?? '';
  const query = hash.includes('?') ? hash.slice(hash.indexOf('?') + 1) : '';
  const id = new URLSearchParams(query).get('alert');
  return id !== null && /^[A-Za-z0-9_-]{1,64}$/.test(id) ? id : null;
}

/**
 * 주소의 `?alert=`를 `id`로 맞춘다(다른 쿼리는 그대로). `push`는 기록을 쌓아 뒤로 가기가 패널을 닫게 하고,
 * 다른 알람으로 바꾸거나 닫을 때는 `replace`로 덮어써 기록이 패널 수만큼 늘지 않게 한다. 둘 다 hashchange를 일으키지 않는다.
 */
function writeAlertHash(id: string | null, how: 'push' | 'replace'): void {
  const location = globalThis.location;
  if (location === undefined || globalThis.history === undefined) return;
  const hash = location.hash;
  const at = hash.indexOf('?');
  const path = hash.startsWith('#/') ? (at < 0 ? hash : hash.slice(0, at)) : `#${PATHS.monitorAlerts}`;
  const params = new URLSearchParams(at < 0 ? '' : hash.slice(at + 1));
  if (id === null) params.delete('alert');
  else params.set('alert', id);
  const query = params.toString();
  const next = `${path}${query.length === 0 ? '' : `?${query}`}`;
  if (next === hash) return;
  if (how === 'push') globalThis.history.pushState(null, '', next);
  else globalThis.history.replaceState(null, '', next);
}

export function AlertsPage() {
  const session = useSessionState();
  const unauthorized = session.status === 'unauthorized';
  const feed = useAlertFeed(!unauthorized);
  const devices = useDeviceDirectory();
  const { entities } = useContentEnv();
  const nowMs = useNow(1_000);

  const [tab, setTab] = useState<AlertTab>('open');
  const [pills, setPills] = useState<readonly AlertPill[]>([]);
  const [text, setText] = useState('');
  const [selected, setSelected] = useState<ReadonlySet<string>>(new Set());
  const [stack, setStack] = useState<readonly PanelEntry[]>(() => {
    const id = alertFromHash();
    return id === null ? [] : [{ kind: 'alert', alertId: id, tab: 'summary' }];
  });
  // 처리 줄이 붙는 알람. 쌓기가 5단을 넘어 알람 단이 밀려나도 남는다(CF-D6).
  const [rootAlert, setRootAlert] = useState<string | null>(() => alertFromHash());
  const [memo, setMemo] = useState('');
  const [version, setVersion] = useState(0);
  const [toastText, setToastText] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const meId = session.status === 'ok' ? session.session.user.id : null;
  // 세션을 읽지 못했으면(세션 API가 없는 server 등) 단추를 보이고 server가 판정하게 한다 — 숨기기는 편의다(AC-N5).
  const canManage = session.status === 'ok' ? canManageAlerts(session.session) : session.status === 'error';

  useEffect(() => {
    if (toastText === null) return undefined;
    const timer = setTimeout(() => setToastText(null), TOAST_MS);
    return () => clearTimeout(timer);
  }, [toastText]);

  const deviceType = useCallback(
    (alert: Alert): string | null => (alert.scope_type === 'device' ? (devices.devices.get(Number(alert.scope_id))?.typeName ?? null) : '시스템'),
    [devices],
  );

  const rows = useMemo(() => {
    const context = { meId, nowMs, deviceType };
    return feed.alerts
      .filter((alert) => inTab(alert, tab, meId))
      .filter((alert) => pills.every((pill) => matchesPill(alert, pill, context)))
      .filter((alert) => matchesText(alert, text))
      .sort(compareAlerts);
    // nowMs는 "오늘 해결" 거르기에만 쓴다 — 매초 다시 거르지 않게 분 단위로만 본다.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [feed.alerts, tab, pills, text, meId, deviceType, Math.floor(nowMs / 60_000)]);

  const counts = tileCounts(feed.alerts, meId, nowMs);
  const tabCounts: Record<AlertTab, number> = {
    open: feed.alerts.filter((alert) => inTab(alert, 'open', meId)).length,
    mine: feed.alerts.filter((alert) => inTab(alert, 'mine', meId)).length,
    resolved: feed.alerts.filter((alert) => inTab(alert, 'resolved', meId)).length,
    all: feed.alerts.length,
  };

  const addPill = useCallback((pill: AlertPill) => {
    setPills((current) => (current.some((candidate) => pillKey(candidate) === pillKey(pill)) ? current : [...current, pill]));
    setToastText(`거르기 추가: ${pillLabel(pill)}`);
  }, []);

  const openAlert = useCallback((alertId: string, panelTab: AlertTabId = 'summary', resolving = false) => {
    setStack((current) => {
      const root = current[0];
      // 같은 알람의 다른 탭(해결… 등)은 그 알람 단으로 돌아간다. 다른 알람은 쌓는다(관련 알람) — 목록 행은 새로 연다(openFromList).
      if (root?.kind === 'alert' && root.alertId === alertId) return [{ kind: 'alert', alertId, tab: panelTab, resolving }];
      return pushPanel(current, { kind: 'alert', alertId, tab: panelTab, resolving });
    });
    setRootAlert((current) => current ?? alertId);
  }, []);

  const openFromList = useCallback((alertId: string) => {
    setStack([{ kind: 'alert', alertId, tab: 'summary' }]);
    setRootAlert(alertId);
    setMemo('');
  }, []);

  const openEntity = useCallback(
    (field: string, value: string) => {
      const entity = entityOfField(field, entities);
      if (entity === null) return;
      setStack((current) => {
        if (current.length === 0) setRootAlert(null);
        return pushPanel(current, { kind: 'entity', entity: entity.kind, value });
      });
    },
    [entities],
  );

  const openLog = useCallback((row: PanelLogRow, replace = false) => {
    const entry: PanelEntry = { kind: 'log', row: { fields: row.fields, raw: row.raw ?? null } };
    setStack((current) => (replace ? replaceTop(current, entry) : pushPanel(current, entry)));
  }, []);

  const closePanel = useCallback(() => {
    setStack([]);
    setRootAlert(null);
  }, []);

  // 주소 ↔ 패널을 양방향으로 맞춘다. 화면이 처리 대상 알람을 바꾸면 주소를 고치고(새로 열 때만 기록을 쌓는다),
  // 주소가 바뀌면(뒤로·앞으로 가기, 보드 위젯의 알람 링크, 직접 고친 주소) 그 알람을 열거나 패널을 닫는다.
  useEffect(() => {
    const inAddress = alertFromHash();
    if (inAddress !== rootAlert) writeAlertHash(rootAlert, inAddress === null ? 'push' : 'replace');
  }, [rootAlert]);
  const rootRef = useRef(rootAlert);
  rootRef.current = rootAlert;
  useEffect(() => {
    const onHash = (): void => {
      const id = alertFromHash();
      if (id === rootRef.current) return;
      if (id === null) closePanel();
      else openFromList(id);
    };
    globalThis.addEventListener?.('hashchange', onHash);
    return () => globalThis.removeEventListener?.('hashchange', onHash);
  }, [closePanel, openFromList]);

  const screen: AlertScreen = useMemo(
    () => ({
      alerts: feed.alerts,
      entities,
      devices,
      meId,
      canManage,
      nowMs,
      openAlert,
      openEntity,
      openLog,
      addPill,
      toast: setToastText,
      find: (value: string) => {
        setText(value);
        setToastText(`목록을 "${value}"로 찾는다`);
      },
    }),
    [feed.alerts, entities, devices, meId, canManage, nowMs, openAlert, openEntity, openLog, addPill],
  );

  // ---- 처리 ----
  const run = useCallback(
    async (label: string, action: () => Promise<Alert | void>) => {
      setBusy(true);
      try {
        const result = await action();
        if (result !== undefined) feed.patch(result);
        setVersion((n) => n + 1);
        feed.refresh();
        setToastText(label);
      } catch (cause) {
        setToastText(`처리하지 못했다 — ${errorText(cause)}`);
      } finally {
        setBusy(false);
      }
    },
    [feed],
  );

  const takeMemo = (): string | undefined => {
    const trimmed = memo.trim().slice(0, ALERT_MEMO_MAX);
    return trimmed.length === 0 ? undefined : trimmed;
  };

  const handlers = {
    ack: (alertId: string) => void run(`${alertId} 확인`, () => ackAlert(alertId)),
    // "나에게 담당" 한 번 = 확인 + 담당(CF-D7) — 발생 상태면 확인을 먼저 보내 기록이 두 줄 남는다.
    assignMe: (alert: Pick<Alert, 'id' | 'handling_state'>) =>
      void run(`${alert.id} 나에게 담당`, async () => {
        if (alert.handling_state === 'new') await ackAlert(alert.id);
        return assignAlert(alert.id, 'me');
      }),
    resolve: (alertId: string, reason: ManualResolutionReason) =>
      void run(`${alertId} 해결됨 · ${REASON_LABEL[reason]} — 되돌리기(다시 열기)는 처리 기록에서`, async () => {
        const result = await resolveAlert(alertId, reason, takeMemo());
        setMemo('');
        setStack((current) => current.map((entry) => (entry.kind === 'alert' && entry.alertId === alertId ? { ...entry, resolving: false } : entry)));
        return result;
      }),
    reopen: (alertId: string) => void run(`${alertId} 다시 열었다`, () => reopenAlert(alertId)),
    memo: (alertId: string) => {
      const text = takeMemo();
      if (text === undefined) return;
      void run(`${alertId} 메모를 덧붙였다`, async () => {
        await addAlertMemo(alertId, text);
        setMemo('');
      });
    },
  };

  const bulk = (kind: 'ack' | 'assign') => {
    const targets = feed.alerts.filter((alert) => selected.has(alert.id) && alert.handling_state !== 'resolved');
    void run(`${targets.length}건 ${kind === 'ack' ? '확인' : '나에게 담당'}`, async () => {
      for (const alert of targets) {
        if (alert.handling_state === 'new') await ackAlert(alert.id);
        if (kind === 'assign') await assignAlert(alert.id, 'me');
      }
      setSelected(new Set());
    });
  };

  // Esc = 옆 패널 닫기(입력 칸에서 누른 것도 닫는다 — 입력은 처리 줄의 메모뿐이고 내용은 남는다).
  useEffect(() => {
    if (stack.length === 0) return undefined;
    const onKey = (event: globalThis.KeyboardEvent): void => {
      if (event.key === 'Escape' && !event.defaultPrevented) closePanel();
    };
    globalThis.addEventListener('keydown', onKey);
    return () => globalThis.removeEventListener('keydown', onKey);
  }, [stack.length, closePanel]);

  if (unauthorized) {
    return (
      <div className="al-page page-bleed">
        <div className="al-empty" role="alert">
          <div className="al-empty__t">로그인 세션이 없습니다</div>
          세션이 끝났거나 로그인하지 않았습니다(HTTP 401). 다시 로그인한 뒤 이 화면을 여세요. 알람 목록은 로그인한 사용자에게만 보입니다.
        </div>
      </div>
    );
  }

  const panelOpen = stack.length > 0;
  const selectedAlertId = rootAlert ?? (stack[0]?.kind === 'alert' ? stack[0].alertId : null);

  return (
    <AlertScreenContext.Provider value={screen}>
      <div className={`al-page page-bleed${panelOpen ? ' al-page--panel' : ''}`}>
        <div className="al-head">
          <LiveBadge status={feed.status} loadedAt={feed.loadedAt} nowMs={nowMs} />
          {feed.engine?.stale === true && (
            <span className="al-live al-live--stale" role="alert" title="server의 장애 판정이 10초 넘게 돌지 않았다. 판정이 돌아오면 사라진다.">
              <span className="al-live__dot" />
              알람 판정이 멈췄습니다{feed.engine.evaluatedAt === null ? '' : ` (마지막 판정 ${clock(feed.engine.evaluatedAt)})`} — 새 알람이 나지 않을 수 있습니다
            </span>
          )}
          {/* J35: 카드 5개 → 한 줄 요약 띠. 숫자를 누르면 그 조건으로 거른다(같은 화면, 알약). */}
          <div className="al-sumbar" role="group" aria-label="알람 요약 — 누르면 목록을 거른다">
            <StripItem label="안 본 알람" value={counts.unseen} crit pill={{ kind: 'handling', value: 'new' }} pills={pills} onPill={addPill} />
            <StripItem label="조건 진행 중" value={counts.active} pill={{ kind: 'condition', value: 'active' }} pills={pills} onPill={addPill} />
            <StripItem label="심각" value={counts.critical} crit pill={{ kind: 'severity_at_least', value: 'critical' }} pills={pills} onPill={addPill} />
            <StripItem label="내 담당" value={counts.mine} pill={{ kind: 'mine' }} pills={pills} onPill={addPill} />
            <StripItem
              label="오늘 해결"
              value={counts.resolvedToday}
              pill={{ kind: 'resolved_today' }}
              pills={pills}
              onPill={(pill) => {
                setTab('all');
                addPill(pill);
              }}
            />
          </div>
          <HelpTip label="알람 목록 도움말">
            새 알람은 맨 위에 2초 강조로 들어오고, 같은 일은 새 행 대신 <b>묶인 건수</b>만 오른다. 정렬은 처리 안 됨 → 심각도 → 마지막 시각.
          </HelpTip>
          {session.status === 'ok' && (
            <span className="al-small al-sec" style={{ marginLeft: 'auto' }}>
              {sanitizeCell(session.session.user.display_name)} · {session.session.user.kind === 'readonly' ? '읽기 관리자' : session.session.user.kind === 'superadmin' ? '최상위 관리자' : '일반 관리자'}
            </span>
          )}
        </div>

        <div className="al-tabs" role="tablist" aria-label="알람 목록 탭">
          {(['open', 'mine', 'resolved', 'all'] as const).map((id) => (
            <button key={id} type="button" role="tab" aria-selected={tab === id} onClick={() => setTab(id)}>
              {TAB_LABEL[id]}
              {id === 'resolved' || id === 'all' ? '' : ` ${tabCounts[id]}`}
            </button>
          ))}
        </div>
        <div className="al-toolbar">
          <input className="al-input" style={{ width: 260 }} placeholder="IP·알람 이름·장비로 찾기" aria-label="알람 찾기" value={text} maxLength={128} onChange={(event) => setText(event.target.value)} />
          <div className="al-pills" aria-label="거르기 조건">
            {pills.map((pill) => (
              <span key={pillKey(pill)} className="al-pill">
                <span>{pillLabel(pill)}</span>
                <button type="button" aria-label={`${pillLabel(pill)} 알약 지우기`} onClick={() => setPills((current) => current.filter((candidate) => pillKey(candidate) !== pillKey(pill)))}>
                  ✕
                </button>
              </span>
            ))}
          </div>
          <span style={{ flex: 1 }} />
          {canManage && (
            <>
              <button type="button" className="al-btn al-btn--sm" disabled={selected.size === 0 || busy} title={selected.size === 0 ? '행을 고르면 켜진다' : undefined} onClick={() => bulk('ack')}>
                고른 것 확인
              </button>
              <button type="button" className="al-btn al-btn--sm" disabled={selected.size === 0 || busy} onClick={() => bulk('assign')}>
                나에게 담당
              </button>
            </>
          )}
        </div>

        <ListBody
          feed={feed}
          rows={rows}
          compact={panelOpen}
          selectedAlertId={selectedAlertId}
          checked={selected}
          canManage={canManage}
          onCheck={setSelected}
          onOpen={(alertId, keyboard) => (keyboard && !panelOpen ? undefined : openFromList(alertId))}
          onOpenAlways={openFromList}
          panelOpen={panelOpen}
          devices={devices}
          hasFilters={pills.length > 0 || text.trim().length > 0}
          tab={tab}
        />
      </div>

      {panelOpen && (
        <Panel
          stack={stack}
          setStack={setStack}
          rootAlert={rootAlert}
          onClose={closePanel}
          memo={memo}
          setMemo={setMemo}
          version={version}
          busy={busy}
          handlers={handlers}
        />
      )}
      {toastText !== null && (
        <div className="al-toast" role="status">
          {toastText}
        </div>
      )}
    </AlertScreenContext.Provider>
  );
}

function LiveBadge({ status, loadedAt, nowMs }: { readonly status: string; readonly loadedAt: number | null; readonly nowMs: number }) {
  const age = loadedAt === null ? null : Math.max(0, Math.floor((nowMs - loadedAt) / 1000));
  if (status === 'stale' || (status === 'live' && age !== null && age > 15)) {
    return (
      <span className="al-live al-live--stale" role="status">
        <span className="al-live__dot" />
        실시간 끊김 · {age === null ? '–' : elapsed(age * 1000)} 전 기준 · 다시 연결 중…
      </span>
    );
  }
  if (status === 'loading') {
    return (
      <span className="al-live">
        <span className="al-live__dot" />
        불러오는 중
      </span>
    );
  }
  return (
    <span className="al-live" role="status" aria-live="off">
      <span className="al-live__dot" />
      실시간 · {age === null || age < 2 ? '방금 갱신' : `${age}초 전 갱신`}
    </span>
  );
}

function StripItem({ label, value, pill, pills, onPill, crit = false }: { readonly label: string; readonly value: number; readonly pill: AlertPill; readonly pills: readonly AlertPill[]; readonly onPill: (pill: AlertPill) => void; readonly crit?: boolean }) {
  const on = pills.some((candidate) => pillKey(candidate) === pillKey(pill));
  return (
    <button type="button" className={`al-sumbar__item${crit && value > 0 ? ' al-sumbar__item--crit' : ''}`} aria-pressed={on} title={`누르면 목록을 "${pillLabel(pill)}"로 거른다`} onClick={() => onPill(pill)}>
      <span className="al-sumbar__v">{formatCount(value)}</span>
      <span className="al-sumbar__k">{label}</span>
    </button>
  );
}

/**
 * 알람 목록의 열. 기본 일곱(가로 스크롤 없이) — 처음 · 조건 · 담당은 숨겨 두고 열 머리 `⋮`의 열 보이기에서 켠다(옆 패널에도 있다).
 * 칸은 `values.alert`로 그리고(심각도·IP·장비는 누르면 알약으로 거른다), 정렬·묶기는 같은 행의 글 값을 쓴다.
 */
const ALERT_COLUMNS: readonly TableColumn[] = [
  { key: 'severity', label: '심각도', sortBy: 'severity_rank', render: (_value, row) => <SeverityCell alert={row.values.alert as Alert} /> },
  {
    key: 'title',
    label: '알람',
    render: (_value, row) => {
      const alert = row.values.alert as Alert;
      return (
        <span className="al-title" title={alert.rule_title}>
          <span className="al-muted al-small al-mono">{alert.id}</span> {sanitizeCell(alert.rule_title)}
          {row.values.fresh === true && (
            <>
              {' '}
              <span className="al-tag al-tag--info">새</span>
            </>
          )}
        </span>
      );
    },
  },
  { key: 'target', label: '대상', render: (_value, row) => <Target alert={row.values.alert as Alert} /> },
  {
    key: 'fire_count',
    label: '묶인 건수',
    numeric: true,
    title: '같은 룰·같은 대상으로 다시 발동한 횟수(AL-K2)',
    render: (_value, row) => <span className="al-count">{formatCount((row.values.alert as Alert).fire_count)}</span>,
  },
  { key: 'first', label: '처음', defaultHidden: true, render: (_value, row) => <span className="al-mono al-small">{clock((row.values.alert as Alert).first_at)}</span> },
  { key: 'last', label: '마지막', render: (_value, row) => <span className="al-mono al-small">{clock((row.values.alert as Alert).last_at)}</span> },
  { key: 'device', label: '장비', render: (_value, row) => <DeviceCell alert={row.values.alert as Alert} /> },
  { key: 'condition', label: '조건', defaultHidden: true, render: (_value, row) => <Condition value={(row.values.alert as Alert).condition_state} /> },
  { key: 'handling', label: '처리', render: (_value, row) => <Handling alert={row.values.alert as Alert} /> },
  {
    key: 'assignee',
    label: '담당',
    defaultHidden: true,
    render: (_value, row) => {
      const assignee = (row.values.alert as Alert).assignee;
      return <span className="al-small">{assignee === null || assignee === undefined ? <span className="al-muted">–</span> : sanitizeCell(assignee.display_name ?? assignee.id)}</span>;
    },
  },
];

/** 심각도 칸: 누르면 그 심각도로 거르는 알약을 더한다(범주 값). */
function SeverityCell({ alert }: { readonly alert: Alert }) {
  const screen = useAlertScreen();
  return <Severity value={alert.severity} onFilter={() => screen.addPill({ kind: 'severity', value: alert.severity })} />;
}

interface ListBodyProps {
  readonly feed: ReturnType<typeof useAlertFeed>;
  readonly rows: readonly Alert[];
  readonly compact: boolean;
  readonly selectedAlertId: string | null;
  readonly checked: ReadonlySet<string>;
  readonly canManage: boolean;
  readonly onCheck: (next: ReadonlySet<string>) => void;
  readonly onOpen: (alertId: string, keyboard: boolean) => void;
  readonly onOpenAlways: (alertId: string) => void;
  readonly panelOpen: boolean;
  readonly devices: DeviceDirectory;
  readonly hasFilters: boolean;
  readonly tab: AlertTab;
}

function ListBody({ feed, rows, compact, selectedAlertId, checked, canManage, onCheck, onOpenAlways, hasFilters, tab }: ListBodyProps) {
  const screen = useAlertScreen();
  // 받은 알람만 있다(열린 것 500 · 어제부터 해결 200) — 열 거르기는 끈다. 거르기는 위의 알약·찾기 칸이 한다.
  const cols = useTableColumns('alerts', ALERT_COLUMNS, { groupable: true, filterable: false });

  if (feed.status === 'loading' && feed.alerts.length === 0) {
    return (
      <div className="al-card" aria-busy="true" aria-label="알람 목록 불러오는 중">
        <table className="al-grid">
          <tbody>
            {[70, 55, 62].map((width) => (
              <tr key={width}>
                <td style={{ width: 60 }}>
                  <div className="al-skel" />
                </td>
                <td>
                  <div className="al-skel" style={{ width: `${width}%` }} />
                </td>
                <td style={{ width: 90 }}>
                  <div className="al-skel" />
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    );
  }
  if (feed.status === 'forbidden') {
    return (
      <div className="al-empty" role="alert">
        <div className="al-empty__t">알람을 볼 권한이 없습니다</div>
        이 계정의 권한 집합에 보기(view)가 없습니다. 최상위 관리자에게 계정 종류를 확인해 달라고 하세요.
      </div>
    );
  }
  if (feed.status === 'error') {
    return (
      <div className="al-callout" role="alert">
        <b>알람 목록을 불러오지 못했습니다</b> — {errorText(feed.error)} ({clock(Date.now())}).
        <div style={{ marginTop: 6 }}>
          <button type="button" className="al-btn al-btn--sm" onClick={feed.refresh}>
            다시 시도
          </button>{' '}
          <a className="al-small" href="#/monitor/system">
            Monitor › 시스템 상태 보기
          </a>
        </div>
        <div style={{ marginTop: 6 }}>
          <ProblemView error={feed.error} />
        </div>
      </div>
    );
  }
  if (rows.length === 0) {
    return (
      <div className="al-card">
        <div className="al-empty">
          {hasFilters ? (
            <>
              <div className="al-empty__t">거르기 조건에 맞는 알람이 없습니다</div>
              알약을 지우거나 찾기 칸을 비우면 다시 보입니다.
            </>
          ) : (
            <>
              <div className="al-empty__t">{tab === 'open' ? '열린 알람이 없습니다' : `${TAB_LABEL[tab]} 알람이 없습니다`}</div>
              기본 알람 룰은 켜져 있고 목록은 5초마다 다시 읽습니다{feed.loadedAt === null ? '' : ` (마지막 ${clock(feed.loadedAt)})`}.
              <br />
              <span className="al-small">메일·Webhook 받는 곳이 없으면 화면 알림만 갑니다 — System › 알림에서 받는 곳을 더합니다.</span>
            </>
          )}
        </div>
      </div>
    );
  }

  const tableRows: TableRow[] = rows.map((alert) => {
    const info = alert.scope_type === 'device' ? screen.devices.devices.get(Number(alert.scope_id)) : undefined;
    return {
      key: alert.id,
      // 칸은 `alert`로 그린다. 나머지 값은 정렬·묶기·묶음 머리가 읽는 글이다(그려진 모양이 아니라 값으로 정렬한다).
      values: {
        alert,
        fresh: feed.fresh.has(alert.id),
        severity: SEVERITY_LABEL[alert.severity],
        severity_rank: SEVERITY_RANK[alert.severity],
        title: alert.rule_title,
        target: alert.group_values.length === 0 ? (alert.scope_name ?? alert.scope_id) : alert.group_values.map((group) => String(group.value)).join(' → '),
        fire_count: alert.fire_count,
        first: alert.first_at,
        last: alert.last_at,
        device: alert.scope_type !== 'device' ? '시스템' : (info?.name ?? `장비 ${alert.scope_id}`),
        condition: CONDITION_LABEL[alert.condition_state],
        handling: HANDLING_LABEL[alert.handling_state],
        assignee: alert.assignee === null || alert.assignee === undefined ? null : (alert.assignee.display_name ?? alert.assignee.id),
      },
    };
  });
  // 옆 패널이 열려 좁을 때는 "처음"을 뺀다(마지막만으로 지금 상태를 읽는다).
  const columns = compact ? cols.columns.filter((column) => column.key !== 'first') : cols.columns;

  return (
    <div className="al-card">
      {/* 행 한 번 누르기·Enter = 옆 패널, ↑↓ = 옮기기(패널이 열려 있으면 다음 알람을 같은 패널에, 설계 §2.4) — DataTable(J38). */}
      <DataTable
        label="알람 목록"
        columns={columns}
        rows={tableRows}
        sort={cols.sort}
        onSortChange={cols.onSortChange}
        onReorder={cols.onReorder}
        control={cols.control}
        empty={null}
        selectedKey={selectedAlertId}
        onRowSelect={(row) => onOpenAlways(row.key)}
        rowClassName={(row) => {
          const alert = row.values.alert as Alert;
          const classes: string[] = [];
          if (alert.handling_state === 'resolved') classes.push('al-row--resolved');
          if (row.values.fresh === true) classes.push('al-row--fresh');
          return classes.length === 0 ? undefined : classes.join(' ');
        }}
        {...(canManage ? { selection: { selected: checked, onChange: onCheck } } : {})}
      />
    </div>
  );
}

function Target({ alert }: { readonly alert: Alert }) {
  if (alert.group_values.length === 0) return <span className="al-sec">{sanitizeCell(alert.scope_name ?? alert.scope_id)}</span>;
  return (
    <>
      {alert.group_values.map((group, index) => (
        <span key={`${group.field}=${group.value}`}>
          {index > 0 && <span className="al-muted"> → </span>}
          <EntityValue field={group.field} value={group.value} />
        </span>
      ))}
    </>
  );
}

function DeviceCell({ alert }: { readonly alert: Alert }) {
  const screen = useAlertScreen();
  if (alert.scope_type !== 'device') {
    return (
      <>
        <span className="al-muted">–</span>{' '}
        <button type="button" className="al-muted al-small al-cat" onClick={(event) => (event.stopPropagation(), screen.addPill({ kind: 'device_type', value: '시스템' }))}>
          시스템
        </button>
      </>
    );
  }
  const info = screen.devices.devices.get(Number(alert.scope_id));
  return (
    <>
      <DeviceValue id={alert.scope_id} />{' '}
      {info !== undefined && (
        <button type="button" className="al-muted al-small al-cat" onClick={(event) => (event.stopPropagation(), screen.addPill({ kind: 'device_type', value: info.typeName }))}>
          {sanitizeCell(info.typeName)}
        </button>
      )}
    </>
  );
}

// ---------------------------------------------------------------- 옆 패널

interface Handlers {
  readonly ack: (alertId: string) => void;
  readonly assignMe: (alert: Pick<Alert, 'id' | 'handling_state'>) => void;
  readonly resolve: (alertId: string, reason: ManualResolutionReason) => void;
  readonly reopen: (alertId: string) => void;
  readonly memo: (alertId: string) => void;
}

interface PanelProps {
  readonly stack: readonly PanelEntry[];
  readonly setStack: (next: readonly PanelEntry[]) => void;
  readonly rootAlert: string | null;
  readonly onClose: () => void;
  readonly memo: string;
  readonly setMemo: (text: string) => void;
  readonly version: number;
  readonly busy: boolean;
  readonly handlers: Handlers;
}

function Panel({ stack, setStack, rootAlert, onClose, memo, setMemo, version, busy, handlers }: PanelProps) {
  const screen = useAlertScreen();
  const top = stack.at(-1) as PanelEntry;
  const root = useRef<HTMLElement | null>(null);
  const rootDetail = useAlertDetail(rootAlert ?? '', version);
  const rootListed = screen.alerts.find((alert) => alert.id === rootAlert) ?? null;
  const rootState: Pick<Alert, 'id' | 'handling_state' | 'assignee' | 'resolution'> | null = rootAlert === null ? null : (rootDetail.data ?? rootListed);

  useEffect(() => {
    root.current?.focus();
  }, [top]);

  const fromAlert = rootListed;
  const entityTitle = (kind: string): string => screen.entities.find((entity) => entity.kind === kind)?.title ?? kind;
  const deviceName = (id: unknown): string => {
    const numeric = Number(id);
    return screen.devices.devices.get(numeric)?.name ?? `장비 ${String(id)}`;
  };

  return (
    <aside ref={root} className="al-panel" aria-label={`옆 패널: ${crumbLabel(top, entityTitle, deviceName)}`} tabIndex={-1}>
      <div className="al-panel__head">
        <nav className="al-stack" aria-label="패널 쌓기">
          {stack.length > 1 && (
            <button type="button" onClick={() => setStack(stack.slice(0, -1))} title="‹ 뒤로">
              ‹ {crumbLabel(stack[stack.length - 2] as PanelEntry, entityTitle, deviceName)}
            </button>
          )}
          {stack.slice(0, -2).length > 0 && <span className="al-muted">(+{stack.length - 2})</span>}
          {stack.length > 1 && <span>/</span>}
          <span className="al-stack__here">{crumbLabel(top, entityTitle, deviceName)}</span>
          <button type="button" className="al-stack__x" aria-label="옆 패널 닫기" title="닫기 (Esc)" onClick={onClose}>
            ✕
          </button>
        </nav>
        <PanelHead
          entry={top}
          version={version}
          fromAlert={fromAlert}
          onTab={(tab) => setStack(replaceTop(stack, { ...(top as Extract<PanelEntry, { kind: 'alert' }>), tab, resolving: false }))}
          onRange={(range) => setStack(replaceTop(stack, { ...(top as Extract<PanelEntry, { kind: 'entity' }>), range }))}
        />
      </div>
      <div className="al-panel__body">
        <PanelBody
          entry={top}
          version={version}
          fromAlert={fromAlert}
          onRange={(range) => setStack(replaceTop(stack, { ...(top as Extract<PanelEntry, { kind: 'entity' }>), range }))}
          memo={memo}
          onTab={(tab) => setStack(replaceTop(stack, { ...(top as Extract<PanelEntry, { kind: 'alert' }>), tab, resolving: false }))}
          onResolve={(reason) => top.kind === 'alert' && handlers.resolve(top.alertId, reason)}
          onReopen={() => top.kind === 'alert' && handlers.reopen(top.alertId)}
        />
      </div>
      {rootState !== null && (
        <HandlingBar
          alert={rootState}
          top={top}
          memo={memo}
          setMemo={setMemo}
          busy={busy}
          handlers={handlers}
          onHistory={() => screen.openAlert(rootState.id, 'history')}
          onResolveOpen={() => screen.openAlert(rootState.id, 'history', true)}
        />
      )}
    </aside>
  );
}

/** 처리 줄(CF-D6~D8): 확인 · 나에게 담당(= 확인 + 담당) · 해결…(사유 = 바로 해결) · 메모(Enter). 읽기 관리자는 단추를 숨긴다. */
function HandlingBar({
  alert,
  top,
  memo,
  setMemo,
  busy,
  handlers,
  onHistory,
  onResolveOpen,
}: {
  readonly alert: Pick<Alert, 'id' | 'handling_state' | 'assignee' | 'resolution'>;
  readonly top: PanelEntry;
  readonly memo: string;
  readonly setMemo: (text: string) => void;
  readonly busy: boolean;
  readonly handlers: Handlers;
  readonly onHistory: () => void;
  readonly onResolveOpen: () => void;
}) {
  const screen = useAlertScreen();
  const state = alert.handling_state;
  const mine = screen.meId !== null && alert.assignee?.id === screen.meId;
  const showHistoryLink = !(top.kind === 'alert' && top.alertId === alert.id && top.tab === 'history');
  return (
    <div className="al-panel__foot" aria-label={`알람 ${alert.id} 처리`}>
      <div className="al-foot__ctx">
        <span>알람 {alert.id} 처리</span> <Handling alert={alert} /> · 담당{' '}
        {alert.assignee === null || alert.assignee === undefined ? '없음' : sanitizeCell(alert.assignee.display_name ?? alert.assignee.id)}
        {!screen.canManage && <span className="al-muted">· 읽기 전용</span>}
        {showHistoryLink && (
          <>
            {' · '}
            <button type="button" className="al-linkbtn" onClick={onHistory}>
              처리 기록 보기 ›
            </button>
          </>
        )}
      </div>
      {screen.canManage && (
        <div className="al-foot__acts">
          {state === 'resolved' ? (
            <button type="button" className="al-btn al-btn--sm" disabled={busy} onClick={() => handlers.reopen(alert.id)}>
              다시 열기
            </button>
          ) : (
            <>
              <button type="button" className="al-btn al-btn--sm" disabled={busy || state !== 'new'} onClick={() => handlers.ack(alert.id)}>
                확인
              </button>
              <button type="button" className="al-btn al-btn--sm al-btn--primary" disabled={busy || mine} onClick={() => handlers.assignMe(alert)}>
                나에게 담당
              </button>
              <button type="button" className="al-btn al-btn--sm" disabled={busy} onClick={onResolveOpen}>
                해결…
              </button>
            </>
          )}
          <input
            className="al-input"
            placeholder="메모 (Enter로 덧붙임)"
            aria-label="메모"
            value={memo}
            maxLength={ALERT_MEMO_MAX}
            onChange={(event) => setMemo(event.target.value)}
            onKeyDown={(event) => {
              if (event.key === 'Enter' && !event.nativeEvent.isComposing) {
                event.preventDefault();
                handlers.memo(alert.id);
              }
            }}
          />
        </div>
      )}
    </div>
  );
}

interface EntityPlumbing {
  readonly fromAlert: Alert | null;
  readonly onRange: (range: EntityRangeChoice) => void;
}

function PanelHead({ entry, version, onTab, fromAlert, onRange }: { readonly entry: PanelEntry; readonly version: number; readonly onTab: (tab: AlertTabId) => void } & EntityPlumbing) {
  const screen = useAlertScreen();
  if (entry.kind === 'alert') return <AlertHeadView alertId={entry.alertId} version={version} tab={entry.tab} onTab={onTab} />;
  if (entry.kind === 'log') return <LogHead row={entry.row} />;
  const entity = screen.entities.find((candidate) => candidate.kind === entry.entity);
  if (entity === undefined) return null;
  return <EntityHead entity={entity} value={entry.value} choice={entry.range ?? (fromAlert === null ? '24h' : 'alert')} onChoice={onRange} hasAlert={fromAlert !== null} />;
}

function AlertHeadView({ alertId, version, tab, onTab }: { readonly alertId: string; readonly version: number; readonly tab: AlertTabId; readonly onTab: (tab: AlertTabId) => void }) {
  const detail = useAlertDetail(alertId, version);
  const rule = useAlertRule(detail.data?.rule_id ?? null);
  if (detail.data === null) return detail.error === null ? <div className="al-skel" style={{ width: '60%', marginTop: 8 }} /> : null;
  return (
    <>
      <AlertPanelHead detail={detail.data} rule={rule.data} />
      <AlertPanelTabs tab={tab} onTab={onTab} historyCount={historyCount(detail.data)} />
    </>
  );
}

function PanelBody({ entry, version, memo, onTab, onResolve, onReopen, fromAlert, onRange }: { readonly entry: PanelEntry; readonly version: number; readonly memo: string; readonly onTab: (tab: AlertTabId) => void; readonly onResolve: (reason: ManualResolutionReason) => void; readonly onReopen: () => void } & EntityPlumbing) {
  const screen = useAlertScreen();
  if (entry.kind === 'alert') return <AlertBodyView alertId={entry.alertId} version={version} tab={entry.tab} resolving={entry.resolving === true} memo={memo} onTab={onTab} onResolve={onResolve} onReopen={onReopen} />;
  if (entry.kind === 'log') return <LogBody key={JSON.stringify(entry.row.fields)} row={entry.row} />;
  const entity = screen.entities.find((candidate) => candidate.kind === entry.entity);
  if (entity === undefined) return <p className="al-small al-muted">개체 사전에 "{sanitizeCell(entry.entity)}"가 없다.</p>;
  const choice = entry.range ?? (fromAlert === null ? '24h' : 'alert');
  return <EntityBody key={`${entry.entity}|${entry.value}`} entity={entity} value={entry.value} fromAlert={fromAlert} range={entityRange(choice, fromAlert, screen.nowMs)} onWiden={() => onRange('7d')} />;
}

function AlertBodyView({ alertId, version, tab, resolving, memo, onTab, onResolve, onReopen }: { readonly alertId: string; readonly version: number; readonly tab: AlertTabId; readonly resolving: boolean; readonly memo: string; readonly onTab: (tab: AlertTabId) => void; readonly onResolve: (reason: ManualResolutionReason) => void; readonly onReopen: () => void }) {
  const detail = useAlertDetail(alertId, version);
  const rule = useAlertRule(detail.data?.rule_id ?? null);
  if (detail.error !== null && detail.data === null) {
    return (
      <div className="al-callout" role="alert">
        <b>알람 {alertId}를 불러오지 못했습니다</b> — {errorText(detail.error)}{' '}
        <button type="button" className="al-btn al-btn--sm" onClick={detail.retry}>
          다시 시도
        </button>
      </div>
    );
  }
  if (detail.data === null) {
    return (
      <div aria-busy="true">
        {[80, 65, 70, 50].map((width) => (
          <div key={width} className="al-skel" style={{ width: `${width}%`, margin: '8px 0' }} />
        ))}
      </div>
    );
  }
  return <AlertPanelBody detail={detail.data as AlertDetail} rule={rule.data} tab={tab} resolving={resolving} onTab={onTab} memo={memo} onResolve={onResolve} onReopen={onReopen} />;
}

