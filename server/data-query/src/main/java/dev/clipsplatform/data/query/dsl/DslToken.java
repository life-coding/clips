package dev.clipsplatform.data.query.dsl;

/**
 * 토큰 하나.
 *
 * @param type 종류
 * @param text 원문 조각. {@code QUOTED}는 따옴표와 이스케이프를 푼 값이다
 * @param line 1부터 세는 줄 번호
 * @param column 1부터 세는 열 번호
 */
record DslToken(DslTokenType type, String text, int line, int column) {
}
