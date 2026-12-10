/**
 * 보조 질의 실패 표시(J26, spec/content/README.md §4.28 "보조 질의 실패"): 점수·잇기·전중후는 카드 오류 "일부 질의 실패 — 다시 시도"에
 * **어느 질의가 왜** 실패했는지(질의 id + HTTP 상태·제목, 요청 ID)를 적고, 그 카드만 다시 읽는 단추를 둔다.
 * 오류 원문(server `detail`)은 적지 않는다 — 제목·상태·요청 ID면 운영자가 server 로그에서 찾는다(비밀정보·질의 노출 방지).
 */
import { createContext, useContext } from 'react';
import { ApiError } from '@web/api-client';
import type { QueryResult } from './execute.ts';

/** 카드 하나를 다시 읽는다(WidgetView가 준다). 없으면 단추를 그리지 않는다. */
export const CardRetryContext = createContext<(() => void) | null>(null);

export interface FailedInput {
  readonly id: string;
  readonly reason: string;
}

/** 실패 사유 한 줄: HTTP 상태 + 문제 제목 + 요청 ID(있으면). 그 밖 오류는 메시지 앞 80자. */
export function failureReason(error: unknown): string {
  if (error instanceof ApiError) {
    const title = error.problem?.title ?? '';
    return `HTTP ${error.status}${title === '' ? '' : ` ${title}`}${error.requestId === null ? '' : ` (요청 ${error.requestId})`}`;
  }
  const message = error instanceof Error ? error.message : String(error);
  return message.slice(0, 80);
}

/** 보조 질의 결과 중 실패한 것(질의 id 순서). */
export function failedInputs(aux: ReadonlyMap<string, QueryResult>, ids: Iterable<string>): FailedInput[] {
  const out: FailedInput[] = [];
  for (const id of ids) {
    const result = aux.get(id);
    if (result?.error != null) out.push({ id, reason: failureReason(result.error) });
  }
  return out;
}

export function AuxFailure({ failed, message = '일부 질의 실패' }: { readonly failed: readonly FailedInput[]; readonly message?: string }) {
  const retry = useContext(CardRetryContext);
  return (
    <div className="cb-placeholder cb-auxfail" role="alert">
      <div>
        <strong>{message}</strong>
        <ul className="cb-auxfail__list">
          {failed.map((entry) => (
            <li key={entry.id}>
              보조 질의 <code>{entry.id}</code>: {entry.reason}
            </li>
          ))}
        </ul>
        {retry !== null && (
          <button type="button" className="cb-linkbutton" onClick={retry}>
            다시 시도
          </button>
        )}
      </div>
    </div>
  );
}
