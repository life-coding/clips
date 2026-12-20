/**
 * RFC 9457 오류 본문 (common.yaml §1).
 * 목 서버도 등록부에 있는 `type`만 쓴다.
 */
import type { DataQueryComponents } from '@web/api-client';

export type Problem = DataQueryComponents['schemas']['Problem'];
export type ProblemItem = DataQueryComponents['schemas']['ProblemItem'];

export class HttpProblem extends Error {
  readonly status: number;
  readonly type: string;
  readonly problemTitle: string;
  readonly detail: string | undefined;
  readonly items: readonly ProblemItem[] | undefined;

  constructor(
    status: number,
    type: string,
    problemTitle: string,
    detail?: string,
    items?: readonly ProblemItem[],
  ) {
    // 오류에 맥락을 붙인다 (docs/coding-rules.md §2-3). 제목만으로는 무엇이 틀렸는지 모른다.
    super(detail === undefined ? problemTitle : `${problemTitle}: ${detail}`);
    this.name = 'HttpProblem';
    this.status = status;
    this.type = type;
    this.problemTitle = problemTitle;
    this.detail = detail;
    this.items = items;
  }

  toBody(requestId: string): Problem {
    const body: Problem = {
      type: this.type,
      title: this.problemTitle,
      status: this.status,
      request_id: requestId,
    };
    if (this.detail !== undefined) body.detail = this.detail;
    if (this.items !== undefined && this.items.length > 0) body.errors = [...this.items];
    return body;
  }
}

export const badRequest = (detail: string, items?: readonly ProblemItem[]): HttpProblem =>
  new HttpProblem(
    400,
    'urn:problem:common.bad-request',
    '요청 모양이 명세와 다르다',
    detail,
    items,
  );

export const notFound = (detail: string): HttpProblem =>
  new HttpProblem(404, 'urn:problem:common.not-found', '리소스가 없다', detail);

export const conflict = (type: string, title: string, detail: string): HttpProblem =>
  new HttpProblem(409, type, title, detail);

export const dslParseError = (detail: string, items: readonly ProblemItem[]): HttpProblem =>
  new HttpProblem(
    400,
    'urn:problem:data.query.dsl-parse-error',
    '검색 DSL을 해석할 수 없다',
    detail,
    items,
  );

export const timeRangeRequired = (): HttpProblem =>
  new HttpProblem(
    400,
    'urn:problem:data.query.time-range-required',
    '시간 범위가 없다',
    '검색과 통계는 time_range가 필수다 (common.yaml §3).',
  );

export const invalidTimeRange = (detail: string): HttpProblem =>
  new HttpProblem(400, 'urn:problem:data.query.invalid-time-range', 'from이 to보다 늦다', detail);

export const unknownField = (field: string, item?: ProblemItem): HttpProblem =>
  new HttpProblem(
    400,
    'urn:problem:data.query.unknown-field',
    '모르는 필드 이름이다',
    `필드 "${field}"는 스키마에 없다.`,
    item ? [item] : undefined,
  );

export const invalidCursor = (): HttpProblem =>
  new HttpProblem(
    400,
    'urn:problem:data.query.invalid-cursor',
    '커서가 손상되었거나 질의가 바뀌었다',
    '커서를 만든 질의와 time_range·filter·sort가 같아야 한다.',
  );

export const engineUnavailable = (engine: string): HttpProblem =>
  new HttpProblem(
    503,
    'urn:problem:data.query.engine-unavailable',
    '요청한 엔진을 쓸 수 없다',
    `엔진 "${engine}"이 등록되지 않았다.`,
  );

export const unsupportedCapability = (detail: string): HttpProblem =>
  new HttpProblem(
    422,
    'urn:problem:data.query.unsupported-capability',
    '엔진이 지원하지 않는 기능이다',
    detail,
  );

export const loadgenUnavailable = (detail: string): HttpProblem =>
  new HttpProblem(
    503,
    'urn:problem:data.ops.loadgen-unavailable',
    '부하 생성기에 닿을 수 없다',
    detail,
  );
