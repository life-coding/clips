/**
 * RFC 9457 오류 표시 (common.yaml §1).
 *
 * 검색 DSL 파싱 오류는 **열 위치와 이유를 그대로 보여준다** (J1 화면 2). 서버가 내려준
 * `errors[].column`·`line`·`snippet`을 가공하지 않고 그 자리에 캐럿(`^`)을 찍는다.
 *
 * 모르는 `type`을 만나면 `status`로만 판단한다 (common.yaml §1). 그래서 이 컴포넌트는
 * `type`으로 분기하지 않고 있는 정보를 다 보여준다.
 */
import { ApiError, type ProblemItem } from '@web/api-client';
import { sanitizeCell } from './sanitize.ts';

export interface ProblemViewProps {
  /** 보여줄 오류. `ApiError`가 아니면 메시지만 보여준다. */
  readonly error: unknown;
  /** 사용자가 입력한 DSL. 있으면 열 번호 아래에 캐럿을 찍는다. */
  readonly dsl?: string;
}

function caretLine(dsl: string, item: ProblemItem): string | null {
  if (item.column === undefined) return null;
  // column은 1부터 센다 (common.yaml ProblemItem.column).
  const line = item.line ?? 1;
  const lines = dsl.split('\n');
  const source = lines[line - 1];
  if (source === undefined) return null;
  const sanitized = sanitizeCell(source) ?? '';
  return `${sanitized}\n${' '.repeat(Math.max(0, item.column - 1))}^`;
}

export function ProblemView({ error, dsl }: ProblemViewProps) {
  if (!(error instanceof ApiError)) {
    // 네트워크 오류 등. 삼키지 않고 그대로 보여준다 (docs/coding-rules.md §2-2).
    const message = error instanceof Error ? error.message : String(error);
    return (
      <div className="ds-problem" role="alert">
        <div className="ds-problem__title">요청을 보내지 못했다</div>
        <div className="ds-problem__detail">{sanitizeCell(message)}</div>
      </div>
    );
  }

  const problem = error.problem;
  return (
    <div className="ds-problem" role="alert">
      <div className="ds-problem__title">
        {sanitizeCell(problem?.title ?? `HTTP ${error.status}`)}
      </div>
      {problem?.detail !== undefined && (
        <div className="ds-problem__detail">{sanitizeCell(problem.detail)}</div>
      )}
      {error.items.length > 0 && (
        <ul className="ds-problem__items">
          {error.items.map((item, at) => {
            const caret = dsl === undefined ? null : caretLine(dsl, item);
            const where = [
              item.line === undefined ? null : `${item.line}번째 줄`,
              item.column === undefined ? null : `${item.column}번째 열`,
              item.field === undefined ? null : `필드 ${item.field}`,
              item.pointer === undefined ? null : item.pointer,
            ]
              .filter((part): part is string => part !== null)
              .join(' · ');
            return (
              <li className="ds-problem__item" key={`${item.reason}-${at}`}>
                {where.length > 0 && <span>{where}: </span>}
                {sanitizeCell(item.reason)}
                {caret !== null && <code className="ds-problem__caret">{caret}</code>}
                {caret === null && item.snippet !== undefined && (
                  <code className="ds-problem__caret">{sanitizeCell(item.snippet)}</code>
                )}
              </li>
            );
          })}
        </ul>
      )}
      <div className="ds-problem__meta">
        HTTP {error.status}
        {problem?.type !== undefined ? ` · ${problem.type}` : ''}
        {error.requestId !== null ? ` · X-Request-Id: ${error.requestId}` : ''}
      </div>
    </div>
  );
}
