// J28: 검색 DSL v1 화면 — 강조(spec/dsl §9), 오류 자리(§6, UTF-16), IR → DSL 연산자 표기(§9).
import { render, screen } from '@testing-library/react';
import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it } from 'vitest';
import { ApiError } from '@web/api-client';
import { ProblemView, QueryInput } from '@web/design-system';

import { irToDsl } from '../content/drilldown.ts';
import { highlightDsl, userErrorOffset, type DslSpanKind } from '../search/dsl-syntax.ts';
import { renderDsl } from '../search/DslSyntax.tsx';

/** 공백을 뺀 (글자, 종류) 쌍. */
function kinds(text: string): [string, DslSpanKind][] {
  return highlightDsl(text)
    .filter((span) => span.kind !== 'space')
    .map((span) => [text.slice(span.start, span.end), span.kind]);
}

describe('강조 (spec/dsl §9)', () => {
  it('키워드·연산자·필드·문자열·무늬·범위 괄호', () => {
    expect(kinds('action = deny AND NOT url : *login* OR signature ~ /ET .*/')).toEqual([
      ['action', 'field'],
      ['=', 'operator'],
      ['deny', 'value'],
      ['AND', 'keyword'],
      ['NOT', 'keyword'],
      ['url', 'field'],
      [':', 'operator'],
      ['*login*', 'pattern'],
      ['OR', 'keyword'],
      ['signature', 'field'],
      ['~', 'operator'],
      ['/ET .*/', 'pattern'],
    ]);
    expect(kinds('dst_port : [80 TO 443] and file_name ends_with ".exe"')).toEqual([
      ['dst_port', 'field'],
      [':', 'operator'],
      ['[', 'bracket'],
      ['80', 'value'],
      ['TO', 'keyword'],
      ['443', 'value'],
      [']', 'bracket'],
      ['and', 'keyword'],
      ['file_name', 'field'],
      ['ends_with', 'operator'],
      ['".exe"', 'string'],
    ]);
    expect(kinds('_exists_ : user OR host wildcard "web-??" OR code IN ("a", b)')).toEqual([
      ['_exists_', 'keyword'],
      [':', 'operator'],
      ['user', 'field'],
      ['OR', 'keyword'],
      ['host', 'field'],
      ['wildcard', 'operator'],
      ['"web-??"', 'pattern'],
      ['OR', 'keyword'],
      ['code', 'field'],
      ['IN', 'keyword'],
      ['(', 'punct'],
      ['"a"', 'string'],
      [',', 'punct'],
      ['b', 'value'],
      [')', 'punct'],
    ]);
  });

  it('값 자리의 키워드는 값, 따옴표 짧은 표기는 문자열', () => {
    expect(kinds('action = AND')).toEqual([
      ['action', 'field'],
      ['=', 'operator'],
      ['AND', 'value'],
    ]);
    expect(kinds('url : "*x*"')[2]).toEqual(['"*x*"', 'string']);
  });

  it('입력 중인 틀린 글에서도 던지지 않고, 조각을 이으면 입력과 같다', () => {
    for (const text of ['signature ~ /ET (SCAN', 'url = "abc', '((( ~ ~ [', 'a😀 : b\nOR c = "d\\"e"', '', ' \\ ']) {
      const spans = highlightDsl(text);
      expect(spans.map((span) => text.slice(span.start, span.end)).join('')).toBe(text);
    }
  });
});

describe('오류 자리 (spec/dsl §6 — column은 UTF-16)', () => {
  it('보낸 DSL `(입력) AND 칩`의 열을 입력의 색인으로 되짚는다', () => {
    const user = 'signature ~ /😀\\d/';
    const sent = `(${user}) AND category = "threat"`;
    // 보낸 글에서 `\`는 17열(괄호 1 + 이모지 2단위) → 입력의 색인 15.
    expect(userErrorOffset(sent, user, 1, 17)).toBe(15);
    expect(user[15]).toBe('\\');
    // 칩 조각 안의 오류는 입력 밖이다.
    expect(userErrorOffset(sent, user, 1, sent.length)).toBeNull();
    // 둘째 줄.
    expect(userErrorOffset('(a = 1\nOR b) AND c = 2', 'a = 1\nOR b', 2, 4)).toBe(9);
    expect(userErrorOffset('c = 2', '', 1, 1)).toBeNull();
  });

  it('입력 위 오류 글자에 밑줄, 끝 오류는 끝 표식', () => {
    const html = renderToStaticMarkup(<>{renderDsl('url ~ /a😀\\d/', 10)}</>);
    expect(html).toContain('dsl-tok--error">\\</span>');
    // 이모지의 뒤 반쪽을 가리켜도 글자를 가르지 않는다.
    expect(renderToStaticMarkup(<>{renderDsl('url ~ /a😀\\d/', 9)}</>)).toContain('dsl-tok--error">😀</span>');
    const end = renderToStaticMarkup(<>{renderDsl('url ~ /(a/', 10)}</>);
    expect(end).toContain('dsl-tok--error-end');
  });

  it('검색창은 강조를 입력 뒤에 겹치고, 글자는 textarea 그대로다', () => {
    render(
      <QueryInput
        value="action = deny"
        onChange={() => undefined}
        onSubmit={() => undefined}
        placeholder=""
        label="검색 DSL"
        maxLength={8192}
        highlight={(value) => renderDsl(value, null)}
      />,
    );
    expect((screen.getByLabelText('검색 DSL') as HTMLTextAreaElement).value).toBe('action = deny');
    expect(document.querySelector('.ds-queryinput__highlight .dsl-tok--field')?.textContent).toBe('action');
  });

  it('ProblemView의 ^는 앞 글자를 숨겨 깔아 민다(한글·이모지 폭과 무관)', () => {
    const error = new ApiError(400, {
      type: 'urn:problem:data.query.invalid-pattern',
      title: '무늬가 문법에 맞지 않는다',
      status: 400,
      errors: [{ reason: '무늬 2번째 글자', line: 1, column: 16 }],
    } as never, null);
    render(<ProblemView error={error} dsl="signature ~ /😀\d/" />);
    expect(document.querySelector('.ds-problem__caret-pad')?.textContent).toBe('signature ~ /😀');
  });
});

describe('IR → DSL 연산자 표기 (spec/dsl §9)', () => {
  it('문자열 연산은 연산자 + 따옴표 글, 무늬의 \\·"는 앞에 \\', () => {
    expect(irToDsl({ op: 'contains', field: 'url', value: 'a* OR b', case_sensitive: false })).toBe('url contains "a* OR b"');
    expect(irToDsl({ op: 'starts_with', field: 'url', value: '/admin' })).toBe('url starts_with "/admin"');
    expect(irToDsl({ op: 'ends_with', field: 'file_name', value: '.exe' })).toBe('file_name ends_with ".exe"');
    expect(irToDsl({ op: 'wildcard', field: 'file_name', pattern: 'a\\*b"' })).toBe('file_name wildcard "a\\\\*b\\""');
    expect(irToDsl({ op: 'regex', field: 'host', pattern: 'web[0-9]+\\.lab' })).toBe('host regex "web[0-9]+\\\\.lab"');
  });

  it('대소문자를 가리는 노드·줄바꿈 값은 옮기지 않는다(DSL에 표기가 없다)', () => {
    expect(irToDsl({ op: 'contains', field: 'url', value: 'A', case_sensitive: true })).toBeNull();
    expect(irToDsl({ op: 'regex', field: 'url', pattern: 'a', case_sensitive: true })).toBeNull();
    expect(irToDsl({ op: 'contains', field: 'url', value: 'a\nb' })).toBeNull();
    expect(irToDsl({ op: 'not', node: { op: 'wildcard', field: 'host', pattern: 'web-??' } })).toBe('NOT (host wildcard "web-??")');
  });
});
