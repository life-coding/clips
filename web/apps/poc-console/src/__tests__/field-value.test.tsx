/**
 * 검색 값 표시 — 시각 필드는 공통 날짜 형식(J13)으로, 원문은 툴팁으로.
 */
import { describe, expect, it } from 'vitest';
import { render, screen } from '@testing-library/react';
import type { FieldDescriptor } from '@web/api-client';
import { FieldValue, displayText } from '../search/FieldValue.tsx';

const TIME_FIELD: FieldDescriptor = { name: 'event_time', type: 'timestamp', tier: 'common' };
const TEXT_FIELD: FieldDescriptor = { name: 'msg', type: 'string', tier: 'common' };

describe('FieldValue 시각 표시', () => {
  it('timestamp 필드는 YYYY-MM-DD HH:mm:ss, 툴팁에 원문', () => {
    const iso = new Date(2026, 11, 7, 0, 47, 57, 123).toISOString();
    render(<FieldValue name="event_time" field={TIME_FIELD} value={iso} dictionaries={new Map()} />);
    const cell = screen.getByText('2026-12-07 00:47:57');
    expect(cell.getAttribute('title')).toBe(`2026-12-07 00:47:57 (원문 ${iso})`);
  });

  it('해석할 수 없는 시각은 받은 글자 그대로, 문자열 필드는 바꾸지 않는다', () => {
    expect(displayText(TIME_FIELD, 'not-a-time', new Map()).text).toBe('not-a-time');
    expect(displayText(TEXT_FIELD, '2026-12-07T00:47:57Z', new Map()).text).toBe('2026-12-07T00:47:57Z');
  });
});
