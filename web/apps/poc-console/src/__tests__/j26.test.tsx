/**
 * J26 보조 질의 실패 표시(§4.28): 어느 질의가 왜(HTTP 상태·문제 제목·요청 ID — server detail은 적지 않는다), "다시 시도"는 카드 재읽기.
 */
import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { ApiError } from '@web/api-client';
import { AuxFailure, CardRetryContext, failedInputs, failureReason } from '../content/CardFailure.tsx';

describe('보조 질의 실패 표시 (J26)', () => {
  it('사유: ApiError = HTTP 상태 + 제목 + 요청 ID(detail은 빼고), 그 밖 오류 = 메시지 80자', () => {
    const api = new ApiError(500, { type: 'urn:problem:common.internal-error', title: '서버 오류', status: 500, detail: 'SELECT … secret' } as never, 'REQ1');
    expect(failureReason(api)).toBe('HTTP 500 서버 오류 (요청 REQ1)');
    expect(failureReason(api)).not.toContain('SELECT');
    expect(failureReason(new Error('x'.repeat(200)))).toHaveLength(80);
    const range = { fromMs: 0, toMs: 1 };
    const aux = new Map([
      ['high', { rows: null, error: api, skipped: null, truncated: false, interval: null, range }],
      ['seen', { rows: [], error: null, skipped: null, truncated: false, interval: null, range }],
    ]);
    expect(failedInputs(aux, ['high', 'seen', 'none'])).toEqual([{ id: 'high', reason: 'HTTP 500 서버 오류 (요청 REQ1)' }]);
  });

  it('카드 오류에 질의 이름·사유, 다시 시도는 카드의 재읽기를 부른다(없으면 단추 없음)', () => {
    const retry = vi.fn();
    const { unmount } = render(
      <CardRetryContext.Provider value={retry}>
        <AuxFailure failed={[{ id: 'allowed', reason: 'HTTP 500 서버 오류' }]} />
      </CardRetryContext.Provider>,
    );
    const alert = screen.getByRole('alert');
    expect(alert.textContent).toContain('일부 질의 실패');
    expect(alert.textContent).toContain('allowed');
    fireEvent.click(screen.getByRole('button', { name: '다시 시도' }));
    expect(retry).toHaveBeenCalledTimes(1);
    unmount();
    render(<AuxFailure failed={[{ id: 'a', reason: 'r' }]} message="이 층을 읽지 못함" />);
    expect(screen.queryByRole('button', { name: '다시 시도' })).toBeNull();
    expect(screen.getByText('이 층을 읽지 못함')).toBeTruthy();
  });
});
