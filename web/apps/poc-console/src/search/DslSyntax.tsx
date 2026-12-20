/**
 * 검색창의 DSL 강조와 문법 도움말(J28, spec/dsl/README.md §3·§9).
 *
 * 강조 조각은 입력 글자를 그대로 담는다(React가 이스케이프한다). 서버가 오류 자리를 주면 그 글자에 물결 밑줄을 긋는다 —
 * 오류 자리가 입력 끝이면(닫히지 않은 괄호 등) 끝에 표식을 둔다.
 */
import type { ReactNode } from 'react';
import { PopoverButton } from '@web/design-system';
import { highlightDsl, type DslSpan } from './dsl-syntax.ts';

function piece(text: string, kind: DslSpan['kind'], key: string, error = false): ReactNode {
  const className = error ? `dsl-tok dsl-tok--${kind} dsl-tok--error` : `dsl-tok dsl-tok--${kind}`;
  return (
    <span key={key} className={className}>
      {text}
    </span>
  );
}

/**
 * 입력 → 강조 조각들.
 * @param errorAt 오류 자리(UTF-16 색인). 없으면 `null`
 */
export function renderDsl(value: string, errorAt: number | null): ReactNode {
  const out: ReactNode[] = [];
  for (const span of highlightDsl(value)) {
    const text = value.slice(span.start, span.end);
    const key = `${span.start}`;
    if (errorAt === null || errorAt < span.start || errorAt >= span.end) {
      out.push(piece(text, span.kind, key));
      continue;
    }
    // 오류 글자 하나(코드 포인트 — 서로게이트 쌍을 가르지 않는다)만 밑줄.
    let local = errorAt - span.start;
    // 서로게이트 쌍의 뒤 반쪽을 가리키면 그 글자의 앞으로.
    const unit = text.charCodeAt(local);
    if (unit >= 0xdc00 && unit <= 0xdfff && local > 0) local -= 1;
    const width = String.fromCodePoint(text.codePointAt(local) ?? 32).length;
    if (local > 0) out.push(piece(text.slice(0, local), span.kind, `${key}a`));
    out.push(piece(text.slice(local, local + width), span.kind, `${key}e`, true));
    if (local + width < text.length) out.push(piece(text.slice(local + width), span.kind, `${key}b`));
  }
  if (errorAt !== null && errorAt >= value.length) {
    out.push(<span key="end" className="dsl-tok--error-end" />);
  }
  return out;
}

const SHORTHAND: readonly (readonly [string, string, string])[] = [
  ['* 하나', 'user : *', '값이 있다 (exists)'],
  ['* 끝에만', 'url : login*', 'login으로 시작 (starts_with)'],
  ['* 앞뒤에만', 'url : *login*', 'login을 포함 (contains)'],
  ['* 앞에만', 'file_name : *.exe', '.exe로 끝남 (ends_with)'],
  ['* 가운데, 또는 ? 하나라도', 'signature : EXPLOIT*SMB*', '값 전체가 무늬에 맞음 (wildcard)'],
  ['*·? 없음', 'action : deny', '같다 (=)'],
];

const OPERATORS: readonly (readonly [string, string])[] = [
  ['url contains "login page"', '포함. 우변은 글자 그대로(* ?도 글자)'],
  ['url starts_with /admin', '시작'],
  ['file_name ends_with .exe', '끝'],
  ['signature wildcard "ET * SMB?"', '값 전체 와일드카드. * = 0자 이상, ? = 한 글자'],
  ['signature regex "ET (SCAN|POLICY) .*"', '값 전체 정규식'],
  ['signature ~ /ET (SCAN|POLICY) .*/', '정규식(/…/ 안은 역슬래시를 두 번 쓰지 않는다)'],
];

/** 문법 도움말(§3 표). 검색창 오른쪽 "문법" 버튼. */
export function DslHelp() {
  return (
    <PopoverButton label="문법" icon="info" panelLabel="검색 DSL 문법" align="end" width={560} title="검색 DSL 문법 (v1)">
      {() => (
        <div className="dsl-help">
          <p className="dsl-help__lead">
            조건은 <code>필드 연산자 값</code>을 <code>AND</code>·<code>OR</code>·<code>NOT</code>·괄호로 잇는다. 연산자를 빼먹으면 오류다.
            문자열 일치는 모두 대소문자를 가리지 않는다(무늬는 영문자만 접는다).
          </p>
          <h3 className="ds-popover__title">: 뒤 맨 낱말 (짧은 표기)</h3>
          <table className="dsl-help__table">
            <tbody>
              {SHORTHAND.map(([shape, example, meaning]) => (
                <tr key={example}>
                  <td>{shape}</td>
                  <td>
                    <code>{example}</code>
                  </td>
                  <td>{meaning}</td>
                </tr>
              ))}
            </tbody>
          </table>
          <p className="dsl-help__note">
            따옴표 값은 짧은 표기가 아니다: <code>url : &quot;*login*&quot;</code>은 글자 *를 찾는다. 범위는{' '}
            <code>dst_port : [80 TO 443]</code>(끝 포함)·<code>{'{1024 TO *}'}</code>(끝 제외).
          </p>
          <h3 className="ds-popover__title">연산자 표기</h3>
          <table className="dsl-help__table">
            <tbody>
              {OPERATORS.map(([example, meaning]) => (
                <tr key={example}>
                  <td>
                    <code>{example}</code>
                  </td>
                  <td>{meaning}</td>
                </tr>
              ))}
            </tbody>
          </table>
          <p className="dsl-help__note">
            따옴표 안의 역슬래시는 다음 글자를 그대로 넣는다. 무늬의 역슬래시는 따옴표 안에서 두 번 쓴다:{' '}
            <code>file_name wildcard &quot;a\\*b&quot;</code> = 글자 *가 든 a*b, <code>host ~ /web\.lab/</code> ={' '}
            <code>host regex &quot;web\\.lab&quot;</code>.
          </p>
        </div>
      )}
    </PopoverButton>
  );
}
