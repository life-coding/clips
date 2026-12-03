/**
 * 머리말의 연결 상태. 화면이 이미 보내는 요청·스트림의 결과로 판단한다(api-client/connection.ts).
 * 색만으로 알리지 않는다 — 점과 글자를 함께 쓴다.
 */
import { useSyncExternalStore } from 'react';
import { getConnectionStatus, subscribeConnection, type ConnectionState } from '@web/api-client';

const LABELS: Record<ConnectionState, string> = {
  unknown: '연결 확인 전',
  reachable: '서버 연결됨',
  unreachable: '서버 연결 끊김',
};

const TONES: Record<ConnectionState, string> = {
  unknown: 'neutral',
  reachable: 'good',
  unreachable: 'critical',
};

export function ConnectionBadge({ target }: { readonly target: string }) {
  const status = useSyncExternalStore(subscribeConnection, getConnectionStatus);
  return (
    <span
      className={`ds-badge ds-badge--${TONES[status.state]}`}
      role="status"
      title={`API: ${target}`}
    >
      <span className="ds-badge__dot" aria-hidden="true" />
      {LABELS[status.state]}
    </span>
  );
}
