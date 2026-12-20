/**
 * RFC 9457 오류 (common.yaml §1).
 *
 * 규약: **클라이언트는 모르는 `type`을 만나면 `status`로만 판단한다.**
 * 그래서 아래 상수는 "아는 것만" 담고, 분기는 언제나 `status`를 먼저 본다.
 */
import type { components } from './generated/data-query.js';

export type Problem = components['schemas']['Problem'];
export type ProblemItem = components['schemas']['ProblemItem'];

/** 화면이 특별히 다르게 다루는 문제 유형. 등록부 전체는 common.yaml §1에 있다. */
export const PROBLEM_TYPES = {
  dslParseError: 'urn:problem:data.query.dsl-parse-error',
  timeRangeRequired: 'urn:problem:data.query.time-range-required',
  invalidTimeRange: 'urn:problem:data.query.invalid-time-range',
  invalidCursor: 'urn:problem:data.query.invalid-cursor',
  engineUnavailable: 'urn:problem:data.query.engine-unavailable',
  unsupportedCapability: 'urn:problem:data.query.unsupported-capability',
  /** 실행 계층의 행 수·스캔·메모리 상한 초과 (422). 서버는 표본으로 바꾸지 않고 거절한다 (H1, docs/ui/search.md G4 (a)). */
  limitExceeded: 'urn:problem:data.query.limit-exceeded',
  listenerPortInUse: 'urn:problem:data.ops.listener-port-in-use',
  loadgenUnavailable: 'urn:problem:data.ops.loadgen-unavailable',
} as const;

export class ApiError extends Error {
  readonly status: number;
  readonly problem: Problem | null;
  readonly requestId: string | null;

  constructor(status: number, problem: Problem | null, requestId: string | null) {
    super(problem?.title ?? `HTTP ${status}`);
    this.name = 'ApiError';
    this.status = status;
    this.problem = problem;
    this.requestId = requestId;
  }

  /** DSL 파싱 오류인가. 열 위치를 그대로 보여줘야 하는 경우다 (J1 화면 2). */
  get isDslParseError(): boolean {
    return this.problem?.type === PROBLEM_TYPES.dslParseError;
  }

  /** 위치가 있는 세부 오류. 없으면 빈 배열. */
  get items(): readonly ProblemItem[] {
    return this.problem?.errors ?? [];
  }

  /** 화면에 그대로 띄우는 한 줄. */
  get displayMessage(): string {
    const p = this.problem;
    if (!p) return `요청이 실패했다 (HTTP ${this.status})`;
    return p.detail ? `${p.title} — ${p.detail}` : p.title;
  }
}

/** 응답 본문이 `application/problem+json`인지. */
export function isProblemContentType(contentType: string | null): boolean {
  return (contentType ?? '').toLowerCase().includes('application/problem+json');
}

export function asProblem(value: unknown): Problem | null {
  if (typeof value !== 'object' || value === null) return null;
  const candidate = value as Partial<Problem>;
  if (typeof candidate.title !== 'string' || typeof candidate.status !== 'number') return null;
  return candidate as Problem;
}
