import { describe, expect, it } from 'vitest';
import { formatDateTime, formatDateTimeShort } from '../datetime.js';
import { formatTimestamp, NO_DATA } from '../metrics.js';

// 표시는 지역 시각이라, 기대값이 실행 환경의 시간대에 묶이지 않도록 입력도 지역 시각으로 만든다.
const local = (y: number, mo: number, d: number, h: number, mi: number, s: number): Date => new Date(y, mo - 1, d, h, mi, s);

describe('formatDateTime', () => {
  it('YYYY-MM-DD HH:mm:ss 로 0을 채운다', () => {
    expect(formatDateTime(local(2026, 1, 2, 3, 4, 5))).toBe('2026-01-02 03:04:05');
    expect(formatDateTime(local(2026, 12, 7, 0, 47, 57))).toBe('2026-12-07 00:47:57');
  });

  it('자정은 24시간제 00시다(12시·오전 표기가 아니다)', () => {
    expect(formatDateTime(local(2026, 12, 31, 0, 0, 0))).toBe('2026-12-31 00:00:00');
    expect(formatDateTime(local(2026, 12, 31, 12, 0, 0))).toBe('2026-12-31 12:00:00');
    expect(formatDateTime(local(2026, 12, 31, 23, 59, 59))).toBe('2026-12-31 23:59:59');
  });

  it('문자열·epoch 밀리초도 같은 결과를 낸다', () => {
    const date = local(2026, 12, 7, 0, 47, 57);
    expect(formatDateTime(date.toISOString())).toBe('2026-12-07 00:47:57');
    expect(formatDateTime(date.getTime())).toBe('2026-12-07 00:47:57');
  });

  it('밀리초는 버린다(반올림하지 않는다)', () => {
    expect(formatDateTime(new Date(local(2026, 12, 7, 0, 47, 57).getTime() + 999))).toBe('2026-12-07 00:47:57');
  });

  it('해석할 수 없으면 null', () => {
    expect(formatDateTime('')).toBeNull();
    expect(formatDateTime('   ')).toBeNull();
    expect(formatDateTime('not-a-date')).toBeNull();
    expect(formatDateTime(Number.NaN)).toBeNull();
    expect(formatDateTime(new Date(Number.NaN))).toBeNull();
  });
});

describe('formatDateTimeShort', () => {
  it('MM-DD HH:mm 로 0을 채운다', () => {
    expect(formatDateTimeShort(local(2026, 3, 4, 5, 6, 7))).toBe('03-04 05:06');
    expect(formatDateTimeShort(local(2026, 12, 7, 0, 0, 59))).toBe('12-07 00:00');
  });

  it('해석할 수 없으면 null', () => {
    expect(formatDateTimeShort('nope')).toBeNull();
    expect(formatDateTimeShort('')).toBeNull();
  });
});

describe('formatTimestamp', () => {
  it('공통 형식을 쓰고, 값이 없으면 데이터 없음, 해석할 수 없으면 받은 글자 그대로', () => {
    expect(formatTimestamp(local(2026, 12, 7, 0, 47, 57).toISOString())).toBe('2026-12-07 00:47:57');
    expect(formatTimestamp(null)).toBe(NO_DATA);
    expect(formatTimestamp(undefined)).toBe(NO_DATA);
    expect(formatTimestamp('garbage')).toBe('garbage');
  });
});
