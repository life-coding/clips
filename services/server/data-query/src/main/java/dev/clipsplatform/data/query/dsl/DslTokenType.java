package dev.clipsplatform.data.query.dsl;

/**
 * 토큰 종류.
 *
 * <p>{@code AND}·{@code OR}·{@code NOT}·{@code IN}·{@code TO} 같은 낱말은 따로 두지 않는다.
 * {@code TERM}으로 읽고 문맥에서 판단한다. 그래야 {@code action = AND} 같은 값도 따옴표 없이 읽을 수
 * 있는 자리에서는 읽힌다(연산자 자리에서는 낱말로 본다 — spec/dsl/README.md §1).
 */
enum DslTokenType {

    /** 따옴표 없는 낱말. 와일드카드 {@code *}·{@code ?}를 포함할 수 있다(뜻은 자리가 정한다). */
    TERM,
    /** 따옴표로 감싼 문자열. 와일드카드를 해석하지 않는다. */
    QUOTED,
    LEFT_PAREN,
    RIGHT_PAREN,
    /** 범위의 닫힌 아래 경계 {@code [}. */
    LEFT_BRACKET,
    /** 범위의 닫힌 위 경계 {@code ]}. */
    RIGHT_BRACKET,
    /** 범위의 열린 아래 경계 <code>{</code>. */
    LEFT_BRACE,
    /** 범위의 열린 위 경계 <code>}</code>. */
    RIGHT_BRACE,
    COLON,
    EQUAL,
    NOT_EQUAL,
    LESS,
    LESS_OR_EQUAL,
    GREATER,
    GREATER_OR_EQUAL,
    COMMA,
    /** 정규식 연산자 {@code ~} (S17, spec/dsl/README.md §3.2). */
    TILDE,
    /** {@code ~} 뒤의 정규식 글 {@code /…/}. 값은 {@code \/}만 푼 무늬다. */
    REGEX,
    /** 입력의 끝. */
    END
}
