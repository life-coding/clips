/**
 * 리스너로 테스트 로그 보내기 (J10 결정 2a): System › Ingestion › Listeners 행 동작.
 *
 * **명세가 없는 초안이다.** `POST /api/v1/ops/listeners/{id}/test-logs`는 목 서버에만 있다. 그래서 api-client(spec 생성물)가 아니라
 * 이 앱에 손으로 둔다 — 명세가 생기면 api-client로 옮기고 이 파일을 지운다.
 * TODO(J10): spec/openapi/ops-metrics.yaml에 엔드포인트 제안(J10 남은 문제 1), 병합 뒤 api-client 생성 함수로 바꾼다.
 *
 * 대상은 리스너 하나다. 호스트·포트를 받지 않는다(옛 loadgen 패널은 아무 곳으로나 보낼 수 있었다).
 * 상한은 화면이 먼저 막고, 서버가 다시 막아야 한다(coding-rules §3.3 — 화면 검사는 편의일 뿐이다).
 */
import { query, sendJson, type ListenerInstance, type RequestOptions } from '@web/api-client';

/** 한 번에 보낼 수 있는 최대 건수. 사용자 결정(2026-12-06). */
export const TEST_LOGS_MAX_COUNT = 1000;
/** 최대 속도. 사용자 결정(2026-12-06): 100 EPS 이하 — 시험이지 부하가 아니다. */
export const TEST_LOGS_MAX_EPS = 100;
export const TEST_LOGS_DEFAULTS = { count: 100, eps: 10 } as const;

export interface TestLogsRequest {
  readonly count: number;
  readonly eps: number;
  /** 보낼 로그 모양의 장비 유형(A8 이름). 없으면 서버가 리스너의 기본 유형을 쓴다. */
  readonly device_type?: string;
}

export interface TestLogsAccepted extends TestLogsRequest {
  readonly listener_id: string;
  readonly estimated_seconds: number;
}

/** 입력 검사 결과. 통과하면 `null`, 아니면 화면에 보일 이유. */
export function testLogsProblem(request: TestLogsRequest): string | null {
  if (!Number.isInteger(request.count) || request.count < 1 || request.count > TEST_LOGS_MAX_COUNT) {
    return `건수는 1~${TEST_LOGS_MAX_COUNT.toLocaleString('ko-KR')} 사이 정수다.`;
  }
  if (!Number.isInteger(request.eps) || request.eps < 1 || request.eps > TEST_LOGS_MAX_EPS) {
    return `속도는 1~${TEST_LOGS_MAX_EPS} EPS 사이 정수다.`;
  }
  return null;
}

/**
 * 테스트 로그를 보내라고 요청한다. 서버는 받으면 `202`로 바로 답하고 뒤에서 보낸다.
 *
 * @throws ApiProblem 리스너가 없으면 404, 상한을 넘으면 400(api-client `parse` 규칙).
 * @throws Error 화면 검사(`testLogsProblem`)를 통과하지 못한 값을 넘기면 보내지 않고 던진다.
 */
export function sendTestLogs(
  listenerId: string,
  request: TestLogsRequest,
  options?: RequestOptions,
  instance?: ListenerInstance,
): Promise<TestLogsAccepted> {
  const problem = testLogsProblem(request);
  if (problem !== null) return Promise.reject(new Error(problem));
  return sendJson(
    'POST',
    `/api/v1/ops/listeners/${encodeURIComponent(listenerId)}/test-logs${query({ instance })}`,
    request,
    options,
  );
}
