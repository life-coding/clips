import { describe, expect, it } from 'vitest';
import { MAX_CELL_LENGTH, safeHttpUrl, sanitizeCell } from '../sanitize.ts';

/** 보이지 않는 문자를 테스트에 직접 쓰지 않고 코드로 만든다. */
const BEL = String.fromCharCode(7);
const ESC = String.fromCharCode(27);
const NUL = String.fromCharCode(0);
const TAB = String.fromCharCode(9);
const LF = String.fromCharCode(10);
/** 치환 기호 (sanitize.ts의 CONTROL_PLACEHOLDER). */
const MARK = String.fromCharCode(0x2420);

describe('sanitizeCell (로그 값은 적대적 입력이다)', () => {
  it('제어문자와 ANSI 이스케이프를 보이는 기호로 바꾼다', () => {
    const hostile = `svc-${BEL}${ESC}[31mred${ESC}[0m${NUL}`;
    const cleaned = sanitizeCell(hostile) ?? '';
    expect(cleaned).not.toContain(ESC);
    expect(cleaned).not.toContain(NUL);
    expect(cleaned).not.toContain(BEL);
    expect(cleaned).toContain('svc-');
    expect(cleaned).toContain(MARK);
  });

  it('줄바꿈과 탭도 치운다 (표의 행이 어긋나지 않게)', () => {
    expect(sanitizeCell(`a${LF}b${TAB}c`)).toBe(`a${MARK}b${MARK}c`);
  });

  it('null과 undefined는 null로 돌려준다 (빈 문자열·0과 구분)', () => {
    expect(sanitizeCell(null)).toBeNull();
    expect(sanitizeCell(undefined)).toBeNull();
    expect(sanitizeCell('')).toBe('');
    expect(sanitizeCell(0)).toBe('0');
    expect(sanitizeCell(false)).toBe('false');
  });

  it('HTML처럼 보이는 값도 글자로만 남긴다 (이스케이프는 React가 한다)', () => {
    expect(sanitizeCell('<img src=x onerror=alert(1)>')).toBe('<img src=x onerror=alert(1)>');
  });

  it('아주 긴 값은 자르고 원래 길이를 알려준다', () => {
    const long = 'x'.repeat(MAX_CELL_LENGTH + 10);
    const cleaned = sanitizeCell(long) ?? '';
    expect(cleaned.length).toBeLessThan(long.length);
    expect(cleaned).toContain(`${MAX_CELL_LENGTH + 10}자`);
  });
});

describe('safeHttpUrl (로그 값으로 링크를 만들 때)', () => {
  it('http·https만 통과시킨다', () => {
    expect(safeHttpUrl('https://portal.example.com/login')).toBe(
      'https://portal.example.com/login',
    );
    expect(safeHttpUrl('http://portal.example.com/')).toBe('http://portal.example.com/');
  });

  it('javascript·data·file 스킴은 거절한다', () => {
    expect(safeHttpUrl('javascript:alert(document.cookie)')).toBeNull();
    expect(safeHttpUrl('JavaScript:alert(1)')).toBeNull();
    expect(safeHttpUrl('data:text/html,<script>alert(1)</script>')).toBeNull();
    expect(safeHttpUrl('file:///etc/passwd')).toBeNull();
  });

  it('상대 경로와 깨진 값은 거절한다', () => {
    expect(safeHttpUrl('/login')).toBeNull();
    expect(safeHttpUrl('not a url')).toBeNull();
    expect(safeHttpUrl(42)).toBeNull();
    expect(safeHttpUrl(null)).toBeNull();
  });

  it('제어문자가 섞인 주소는 거절한다', () => {
    expect(safeHttpUrl(`http://example.com/${NUL}evil`)).toBeNull();
  });

  it('연달아 검사해도 제어문자를 놓치지 않는다(앞 검사의 위치가 남지 않는다)', () => {
    expect(safeHttpUrl(`http://example.com/long/path/${NUL}a`)).toBeNull();
    expect(safeHttpUrl(`http://b.example/${NUL}`)).toBeNull();
    expect(safeHttpUrl(`http://c.example/${NUL}`)).toBeNull();
  });
});
