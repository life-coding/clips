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

/**
 * 오류 자리를 가리키는 두 줄: 입력 한 줄과 그 아래 `^`. `column`은 줄 안의 UTF-16 코드 단위(1부터, spec/dsl §6)라
 * 문자열 색인으로 바로 자른다. 앞 글자를 공백 개수로 바꾸지 않고 **보이지 않게 그대로** 깔아 `^`를 민다 — 한글·이모지처럼
 * 고정폭 글꼴에서도 폭이 다른 글자가 앞에 있어도 `^`가 그 글자 아래에 온다.
 */
function caretLine(dsl: string, item: ProblemItem): { readonly source: string; readonly prefix: string } | null {
  if (item.column === undefined) return null;
  const line = item.line ?? 1;
  const source = dsl.split('\n')[line - 1];
  if (source === undefined) return null;
  const prefix = source.slice(0, Math.max(0, Math.min(source.length, item.column - 1)));
  return { source: sanitizeCell(source) ?? '', prefix: sanitizeCell(prefix) ?? '' };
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
                {caret !== null && (
                  <code className="ds-problem__caret">
                    {caret.source}
                    {'\n'}
                    <span className="ds-problem__caret-pad">{caret.prefix}</span>^
                  </code>
                )}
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
