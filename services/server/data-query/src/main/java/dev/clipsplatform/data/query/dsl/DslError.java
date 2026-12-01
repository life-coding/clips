package dev.clipsplatform.data.query.dsl;

/**
 * DSL 파싱 오류 한 건. spec/openapi/common.yaml의 {@code ProblemItem}으로 옮겨 담는다.
 *
 * @param line 1부터 세는 줄 번호
 * @param column 1부터 세는 열 번호
 * @param reason 사람이 읽는 이유. 무엇이 와야 했는지를 적는다
 * @param snippet 문제가 된 부분의 짧은 발췌. 제어문자를 지우고 길이를 자른 값이다
 */
public record DslError(int line, int column, String reason, String snippet) {
}
