package dev.clipsplatform.data.query.dsl;

/**
 * 토큰 하나.
 *
 * @param type 종류
 * @param text 원문 조각. {@code QUOTED}는 따옴표와 이스케이프를 푼 값, {@code REGEX}는 {@code /…/} 안({@code \/}만 푼) 값이다
 * @param line 1부터 세는 줄 번호
 * @param column 1부터 세는 열 번호(UTF-16 코드 단위)
 * @param charColumns {@code text}의 글자(UTF-16 코드 단위)마다 그 글자가 나온 원문 열. 이스케이프를 푼 토큰({@code QUOTED}·
 *     {@code REGEX})만 채우고 나머지는 {@code null} — 원문과 한 줄로 맞아 {@code column + i}다. 무늬 오류를 검색창의 그 글자로
 *     가리키는 데 쓴다(spec/dsl/README.md §6)
 */
record DslToken(DslTokenType type, String text, int line, int column, int[] charColumns) {

    DslToken(DslTokenType type, String text, int line, int column) {
        this(type, text, line, column, null);
    }

    /** {@code text}의 {@code index}번째 UTF-16 글자가 나온 원문 열. 범위 밖이면 토큰 끝 쪽으로 붙인다. */
    int columnOf(int index) {
        if (charColumns == null) {
            return column + Math.max(0, Math.min(index, Math.max(text.length() - 1, 0)));
        }
        if (charColumns.length == 0) {
            return column;
        }
        return charColumns[Math.max(0, Math.min(index, charColumns.length - 1))];
    }
}
