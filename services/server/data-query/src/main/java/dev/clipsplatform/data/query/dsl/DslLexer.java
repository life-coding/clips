package dev.clipsplatform.data.query.dsl;

// DSL 문자열 → 토큰. 신뢰 경계의 첫 단계다(사용자 입력이 직접 들어온다).
// 문법은 spec/dsl/README.md(v1, S17)가 정한다.

import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.SafeText;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 손으로 쓴 렉서. 정규식을 쓰지 않는다(입력이 길어질 때 비용을 예측할 수 있어야 한다).
 *
 * <p>길이 상한은 호출자({@link DslParser})가 먼저 본다.
 */
final class DslLexer {

    /** 따옴표 안에서 이스케이프를 시작하는 문자. */
    private static final char ESCAPE = '\\';

    /** 정규식 글의 구분자 {@code /…/}. */
    private static final char REGEX_DELIMITER = '/';

    private final String input;
    private int position;
    private int line = 1;
    private int lineStart;

    DslLexer(String input) {
        this.input = input;
    }

    /**
     * 전부 토큰으로 바꾼다. 마지막은 항상 {@code END}다.
     *
     * @throws DslParseException 읽을 수 없는 문자가 있다
     */
    List<DslToken> tokenize() throws DslParseException {
        List<DslToken> tokens = new ArrayList<>();
        while (true) {
            skipWhitespace();
            if (position >= input.length()) {
                tokens.add(token(DslTokenType.END, ""));
                return tokens;
            }
            char c = input.charAt(position);
            switch (c) {
                case '(' -> tokens.add(single(DslTokenType.LEFT_PAREN));
                case ')' -> tokens.add(single(DslTokenType.RIGHT_PAREN));
                case '[' -> tokens.add(single(DslTokenType.LEFT_BRACKET));
                case ']' -> tokens.add(single(DslTokenType.RIGHT_BRACKET));
                case '{' -> tokens.add(single(DslTokenType.LEFT_BRACE));
                case '}' -> tokens.add(single(DslTokenType.RIGHT_BRACE));
                case ':' -> tokens.add(single(DslTokenType.COLON));
                case ',' -> tokens.add(single(DslTokenType.COMMA));
                case '=' -> tokens.add(single(DslTokenType.EQUAL));
                case '!' -> {
                    if (peekAt(1) != '=') {
                        throw error("'!' 뒤에는 '='가 와야 한다. 부정은 NOT을 쓴다", "!");
                    }
                    tokens.add(pair(DslTokenType.NOT_EQUAL));
                }
                case '<' -> tokens.add(peekAt(1) == '='
                        ? pair(DslTokenType.LESS_OR_EQUAL)
                        : single(DslTokenType.LESS));
                case '>' -> tokens.add(peekAt(1) == '='
                        ? pair(DslTokenType.GREATER_OR_EQUAL)
                        : single(DslTokenType.GREATER));
                case '"', '\'' -> tokens.add(readQuoted(c));
                case '~' -> {
                    tokens.add(single(DslTokenType.TILDE));
                    // 정규식 글은 '~' 바로 뒤에서만 읽는다 — 다른 자리의 '/'는 v0부터 맨 낱말 글자다(URL 경로, spec/dsl §3.3).
                    skipWhitespace();
                    if (position < input.length() && input.charAt(position) == REGEX_DELIMITER) {
                        tokens.add(readRegex());
                    }
                }
                case ESCAPE -> throw error("역슬래시는 따옴표 안에서만 쓴다", "\\");
                default -> tokens.add(readTerm());
            }
        }
    }

    private DslToken single(DslTokenType type) {
        DslToken token = token(type, String.valueOf(input.charAt(position)));
        position++;
        return token;
    }

    private DslToken pair(DslTokenType type) {
        DslToken token = token(type, input.substring(position, position + 2));
        position += 2;
        return token;
    }

    private DslToken readQuoted(char quote) throws DslParseException {
        DslToken start = token(DslTokenType.QUOTED, "");
        position++;
        StringBuilder value = new StringBuilder();
        IntList columns = new IntList();
        while (true) {
            if (position >= input.length()) {
                throw errorAt(start, "따옴표가 닫히지 않았다", String.valueOf(quote));
            }
            int column = position - lineStart + 1;
            char c = input.charAt(position++);
            if (c == quote) {
                return new DslToken(DslTokenType.QUOTED, value.toString(), start.line(), start.column(), columns.toArray(),
                        position - lineStart + 1 - start.column());
            }
            if (c == ESCAPE) {
                if (position >= input.length()) {
                    throw errorAt(start, "이스케이프가 끊겼다", "\\");
                }
                // 따옴표 안에서는 다음 한 글자를 그대로 넣는다. 와일드카드도 글자로 본다. 푼 글자의 열은 역슬래시 자리다.
                value.append(input.charAt(position++));
                columns.add(column);
            } else if (c == '\n') {
                throw errorAt(start, "따옴표 안에 줄바꿈을 넣지 않는다", "\\n");
            } else {
                value.append(c);
                columns.add(column);
            }
        }
    }

    /**
     * {@code /…/} 정규식 글. 역슬래시를 풀지 않는다 — 역슬래시 + {@code /}만 {@code /} 하나가 되고, 그 밖의 역슬래시 + 글자는 두 글자
     * 그대로 무늬에 들어간다(무늬 문법이 판단한다, spec/dsl/README.md §4.3).
     */
    private DslToken readRegex() throws DslParseException {
        DslToken start = token(DslTokenType.REGEX, "");
        position++;
        StringBuilder value = new StringBuilder();
        IntList columns = new IntList();
        while (true) {
            if (position >= input.length()) {
                throw errorAt(start, "정규식 글이 닫히지 않았다. '/'로 닫는다", "/");
            }
            int column = position - lineStart + 1;
            char c = input.charAt(position++);
            if (c == REGEX_DELIMITER) {
                return new DslToken(DslTokenType.REGEX, value.toString(), start.line(), start.column(), columns.toArray(),
                        position - lineStart + 1 - start.column());
            }
            if (c == '\n') {
                throw errorAt(start, "정규식 글 안에 줄바꿈을 넣지 않는다", "\\n");
            }
            if (c == ESCAPE && position < input.length() && input.charAt(position) == REGEX_DELIMITER) {
                c = REGEX_DELIMITER;
                position++;
            }
            value.append(c);
            columns.add(column);
        }
    }

    /** 늘어나는 int 목록(글자마다 원문 열). 박싱하지 않는다. */
    private static final class IntList {
        private int[] values = new int[16];
        private int size;

        void add(int v) {
            if (size == values.length) {
                values = Arrays.copyOf(values, size * 2);
            }
            values[size++] = v;
        }

        int[] toArray() {
            return Arrays.copyOf(values, size);
        }
    }

    private DslToken readTerm() throws DslParseException {
        DslToken start = token(DslTokenType.TERM, "");
        StringBuilder value = new StringBuilder();
        while (position < input.length()) {
            char c = input.charAt(position);
            if (!isTermChar(c)) {
                break;
            }
            value.append(c);
            position++;
        }
        if (value.isEmpty()) {
            // isTermChar와 위 switch의 문자 집합이 어긋나면 여기로 온다. 조용히 무한 루프에 빠지지 않게 막는다.
            throw errorAt(start, "읽을 수 없는 문자다", String.valueOf(input.charAt(position)));
        }
        return new DslToken(DslTokenType.TERM, value.toString(), start.line(), start.column());
    }

    /**
     * 따옴표 없는 낱말에 쓸 수 있는 문자.
     *
     * <p>연산자·구분자로 쓰는 문자는 제외한다. 그래서 {@code :}가 들어간 값(시각, IPv6)은 따옴표로
     * 감싸야 한다 — spec/dsl/README.md §4.1.
     *
     * <p>역슬래시도 제외한다. 따옴표 없는 낱말에서 이스케이프를 허용하면 {@code *}가 와일드카드인지
     * 글자인지 구분하려고 원문과 해석값을 둘 다 들고 다녀야 한다. 특수문자를 값으로 쓰려면 따옴표로
     * 감싼다(따옴표 안에서는 와일드카드를 해석하지 않는다).
     */
    private static boolean isTermChar(char c) {
        if (Character.isWhitespace(c)) {
            return false;
        }
        // '~'는 정규식 연산자다(S17) — 값에 쓰려면 따옴표로 감싼다.
        return "()[]{}:,=<>!\"'\\~".indexOf(c) < 0;
    }

    private void skipWhitespace() {
        while (position < input.length()) {
            char c = input.charAt(position);
            if (c == '\n') {
                position++;
                line++;
                lineStart = position;
            } else if (Character.isWhitespace(c)) {
                position++;
            } else {
                return;
            }
        }
    }

    private char peekAt(int offset) {
        int index = position + offset;
        return index < input.length() ? input.charAt(index) : '\0';
    }

    private DslToken token(DslTokenType type, String text) {
        return new DslToken(type, text, line, position - lineStart + 1);
    }

    private DslParseException error(String reason, String snippet) {
        return errorAt(token(DslTokenType.END, ""), reason, snippet);
    }

    private DslParseException errorAt(DslToken at, String reason, String snippet) {
        return new DslParseException(ProblemTypes.DSL_PARSE_ERROR, reason,
                List.of(new DslError(at.line(), at.column(), reason, SafeText.safe(snippet))));
    }
}
