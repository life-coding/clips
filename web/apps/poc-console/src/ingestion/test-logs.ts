/**
 * 리스너로 테스트 로그 보내기 (J10 결정 2a → S5 `POST /api/v1/ops/listeners/{id}/test-logs`, IC-R16)의 화면 검사.
 *
 * 요청은 api-client의 생성 타입·함수(`sendListenerTestLogs`)로 보낸다. 여기에는 화면이 먼저 막는 상한 검사만 둔다 —
 * server가 같은 상한을 다시 강제한다(coding-rules §3.3: 화면 검사는 편의일 뿐이다).
 * 대상은 리스너 하나다. 호스트·포트를 받지 않는다(옛 loadgen 패널은 아무 곳으로나 보낼 수 있었다).
 */
import { TEST_LOGS_MAX_COUNT, TEST_LOGS_MAX_EPS, type TestLogsRequest } from '@web/api-client';

export { TEST_LOGS_MAX_COUNT, TEST_LOGS_MAX_EPS };

/** 플라이아웃의 처음 값. 명세의 기본값(count 100, eps 10)과 같다. */
export const TEST_LOGS_DEFAULTS = { count: 100, eps: 10 } as const;

/** 입력 검사 결과. 통과하면 `null`, 아니면 화면에 보일 이유. */
export function testLogsProblem(request: TestLogsRequest): string | null {
  const count = request.count ?? TEST_LOGS_DEFAULTS.count;
  const eps = request.eps ?? TEST_LOGS_DEFAULTS.eps;
  if (!Number.isInteger(count) || count < 1 || count > TEST_LOGS_MAX_COUNT) {
    return `건수는 1~${TEST_LOGS_MAX_COUNT.toLocaleString('ko-KR')} 사이 정수다.`;
  }
  if (!Number.isInteger(eps) || eps < 1 || eps > TEST_LOGS_MAX_EPS) {
    return `속도는 1~${TEST_LOGS_MAX_EPS} EPS 사이 정수다.`;
  }
  return null;
}

/** 테스트 로그를 보낼 수 있는 리스너인가(ops-metrics.yaml: udp·tcp만, 받고 있을 때만). 안 되면 이유. */
export function testLogsBlocked(listener: { readonly protocol: string; readonly status: string; readonly enabled?: boolean }): string | null {
  if (listener.protocol === 'tls' || listener.protocol === 'http') {
    return `${listener.protocol} 리스너에는 보낼 수 없다(TLS는 인증서 신뢰, HTTP는 장비 토큰이 필요하다).`;
  }
  if (listener.enabled === false || listener.status !== 'listening') return '받고 있는 리스너에만 보낼 수 있다.';
  return null;
}
