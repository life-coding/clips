/**
 * 장비 옆 패널의 "로그 확인"(J45, MG IN-G1·IN-K1) — 등록한 화면을 떠나지 않고 "로그가 들어오나?"를 본다.
 *
 * 세 단계를 한 상자에 둔다(ingest-config.md §2.1 v2: 저장 → 적용 → 첫 수신을 장비 등록 화면에서):
 * 1. 설정 반영 — ingest가 이 장비를 바꾼 리비전을 적용했나(ops-metrics.yaml `PipelineSnapshot.config`).
 * 2. 보낼 곳 — 열린 리스너의 프로토콜·주소·포트. 장비의 syslog 전송 대상을 여기로 맞춘다. 이미 받고 있으면 접는다(중복을 줄인다).
 * 3. 첫 로그 — 이 장비(`device_id`) 조건으로 **받은 시각(`recv_time`)** 기준 최근 15분을 5초마다 다시 읽어 최근 몇 줄을 보인다.
 *    받은 시각으로 보는 까닭: 장비 시계·시간대가 틀려도(흔한 첫 설정 실수) 도착한 줄은 보여야 한다.
 *
 * 줄 본문은 장비가 보낸 적대적 입력이다 — `sanitizeCell`로 제어 문자를 바꾸고 글자로만 그린다.
 */
import { useCallback, useEffect, useState } from 'react';
import { formatTimestamp, searchLogs, type Device, type Listener, type LogRow, type SearchRequest } from '@web/api-client';
import { ProblemView, sanitizeCell } from '@web/design-system';
import { useRequest } from '../hooks/useRequest.ts';
import { openListeners, type applyState, type Diagnosis } from './diagnosis.ts';
import { deviceLogsHref, FIRST_LOGS_SECONDS } from './links.ts';

/** 첫 로그를 다시 읽는 주기. 장비 수신 상태(5초)와 맞춘다. */
export const FIRST_LOGS_POLL_MS = 5_000;
/** 보이는 줄 수. 패널 높이를 넘지 않게. */
export const FIRST_LOGS_LIMIT = 5;

/** 이 장비의 최근 로그 질의(IR). 받은 시각 기준·새것부터. */
export function firstLogsRequest(deviceId: number, now: number = Date.now()): SearchRequest {
  return {
    ir: {
      version: 'v0',
      time_range: { from: new Date(now - FIRST_LOGS_SECONDS * 1000).toISOString(), to: new Date(now).toISOString(), field: 'recv_time' },
      filter: { op: 'eq', field: 'device_id', value: { type: 'int64', value: deviceId } },
      sort: [{ field: 'recv_time', order: 'desc' }],
      limit: FIRST_LOGS_LIMIT,
    },
  } as SearchRequest;
}

/** 장비가 보낼 곳 한 줄. 모든 인터페이스에 열린 리스너면 브라우저가 붙은 주소를 보인다(어플라이언스 하나면 같은 곳이다). */
export function listenerTarget(listener: Listener, host: string): string {
  const bind = listener.bind ?? '0.0.0.0';
  const address = bind === '0.0.0.0' || bind === '::' || bind === '' ? host : bind;
  return `${listener.protocol.toUpperCase()} ${address}:${listener.port}`;
}

/** 한 줄 보이기: 원본이 있으면 원본, 없으면 정규화된 몇 칸. */
function lineOf(row: LogRow): string {
  if (typeof row.raw === 'string' && row.raw.length > 0) return sanitizeCell(row.raw) ?? '';
  const f = row.fields;
  const parts = ['action', 'src_ip', 'dst_ip', 'dst_port', 'signature'].filter((key) => f[key] !== undefined && f[key] !== null).map((key) => `${key}=${sanitizeCell(f[key]) ?? ''}`);
  return parts.length > 0 ? parts.join(' ') : '(본문 없음)';
}

export interface LogCheckProps {
  readonly device: Device;
  readonly receiving: boolean;
  readonly apply: ReturnType<typeof applyState>;
  /** `null`이면 리스너 목록을 아직 못 읽었다. */
  readonly listeners: readonly Listener[] | null;
}

/** 옆 패널 맨 위 "로그 확인" 상자. */
export function LogCheck({ device, receiving, apply, listeners }: LogCheckProps) {
  const open = listeners === null ? null : openListeners(listeners);
  const host = globalThis.location?.hostname || '이 어플라이언스 주소';
  const [showTargets, setShowTargets] = useState(!receiving);
  return (
    <section className="lp-section devices-check" aria-label="로그 확인">
      <h3 className="ds-section-title">로그 확인</h3>
      <ol className="devices-steps">
        <li className={`devices-step devices-step--${apply === 'applied' ? 'done' : apply === 'failed' ? 'fail' : 'wait'}`}>
          <span className="devices-step__label">설정 반영</span>
          <span>
            {apply === 'applied' && `적용됨 · 리비전 ${device.revision}`}
            {apply === 'applying' && `반영 중 · 리비전 ${device.revision}(목표 5초)`}
            {apply === 'failed' && `실패 — ingest가 리비전 ${device.revision}을 적용하지 못했다`}
            {apply === 'unknown' && '모름 — ingest 적용 상태를 못 읽었다'}
          </span>
        </li>
        <li className={`devices-step devices-step--${receiving ? 'done' : open !== null && open.length === 0 ? 'fail' : 'wait'}`}>
          <span className="devices-step__label">보낼 곳</span>
          {showTargets ? (
            <span className="devices-targets">
              {open === null && <span className="ds-text-muted">리스너 목록을 읽는 중</span>}
              {open !== null && open.length === 0 && <span className="ds-text-critical">열린 리스너가 없다 — System › Ingestion › Listeners에서 연다</span>}
              {open?.map((listener) => (
                <code key={listener.id} className="devices-target">
                  {listenerTarget(listener, host)}
                </code>
              ))}
              {open !== null && open.length > 0 && (
                <span className="ds-text-muted">
                  {(device.match.source_ips ?? []).length > 0 ? `출발지 ${(device.match.source_ips ?? []).join(', ')}에서 보내야 이 장비로 식별된다` : '출발지 IP가 없다 — 호스트 이름·HTTP 토큰으로만 식별된다'}
                </span>
              )}
            </span>
          ) : (
            <span>
              받고 있다{' '}
              <button type="button" className="ds-linkbutton" onClick={() => setShowTargets(true)}>
                주소 보기
              </button>
            </span>
          )}
        </li>
        <FirstLogs deviceId={device.id} />
      </ol>
    </section>
  );
}

/** 3단계: 이 장비의 최근 줄. 패널이 열려 있는 동안 5초마다 다시 읽는다. */
export function FirstLogs({ deviceId }: { readonly deviceId: number }) {
  const logs = useRequest(useCallback((signal: AbortSignal, id: number) => searchLogs(firstLogsRequest(id), { signal }), []));
  const { run } = logs;
  useEffect(() => {
    void run(deviceId);
    const timer = setInterval(() => void run(deviceId), FIRST_LOGS_POLL_MS);
    return () => clearInterval(timer);
  }, [run, deviceId]);
  const rows = logs.data?.rows ?? [];
  const arrived = rows.length > 0;
  const href = deviceLogsHref(deviceId);
  return (
    <li className={`devices-step devices-step--${arrived ? 'done' : logs.error !== null ? 'fail' : logs.data !== null ? 'wait devices-step--live' : 'wait'}`}>
      <span className="devices-step__label">첫 로그</span>
      <span className="devices-first">
        <span role="status" aria-live="polite">
          {logs.data === null && logs.error === null && '확인 중…'}
          {logs.data !== null && !arrived && (
`기다리는 중 · 받은 시각 기준 최근 15분 · ${FIRST_LOGS_POLL_MS / 1000}초마다 확인`
          )}
          {arrived && `도착 · 최근 ${rows.length}줄`}
        </span>
        {arrived && (
          <ul className="devices-lines" aria-label="최근 로그">
            {rows.map((row, index) => {
              const at = row.fields['recv_time'];
              return (
                <li key={index}>
                  <span className="ds-text-muted">{typeof at === 'string' ? formatTimestamp(at) : ''}</span> <span className="devices-line">{lineOf(row)}</span>
                </li>
              );
            })}
          </ul>
        )}
        {logs.error !== null && <ProblemView error={logs.error} />}
        <a className="ds-linkbutton" href={href}>
          이 장비 로그 검색
        </a>
      </span>
    </li>
  );
}

/**
 * 진단 한 줄 + 할 일 하나(표 칸·옆 패널 공용). 할 일이 링크면 그 화면으로, `edit`·`connect`면 이 화면의 옆 패널을 연다.
 * 설명(`detail`)은 마우스를 올리면 보인다 — 칸을 한 줄로 둔다.
 */
export function DiagnosisLine({
  diagnosis,
  onEdit,
  onConnect,
}: {
  readonly diagnosis: Diagnosis;
  /** 없으면(읽기 관리자) `edit` 할 일을 보이지 않는다. */
  readonly onEdit?: () => void;
  /** 없으면(이미 그 패널) `connect` 할 일을 보이지 않는다. */
  readonly onConnect?: () => void;
}) {
  const { action } = diagnosis;
  return (
    <span className={`devices-diag devices-diag--${diagnosis.tone}`} title={diagnosis.detail}>
      <span className="devices-diag__dot" aria-hidden="true" />
      <span className="devices-diag__text">{diagnosis.text}</span>
      {action?.kind === 'href' && (
        <a className="ds-linkbutton" href={action.href}>
          {action.label}
        </a>
      )}
      {action?.kind === 'edit' && onEdit !== undefined && (
        <button type="button" className="ds-linkbutton" onClick={onEdit}>
          {action.label}
        </button>
      )}
      {action?.kind === 'connect' && onConnect !== undefined && (
        <button type="button" className="ds-linkbutton" onClick={onConnect}>
          {action.label}
        </button>
      )}
    </span>
  );
}
