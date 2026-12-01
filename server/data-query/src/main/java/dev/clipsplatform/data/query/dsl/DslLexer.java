package dev.clipsplatform.data.query.dsl;

// DSL 문자열 → 토큰. 신뢰 경계의 첫 단계다(사용자 입력이 직접 들어온다).
// 문법은 server/data-query/README.md에 적는다.

import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.SafeText;
import java.util.ArrayList;
import java.util.List;

/**
 * 손으로 쓴 렉서. 정규식을 쓰지 않는다(입력이 길어질 때 비용을 예측할 수 있어야 한다).
 *
 * <p>길이 상한은 호출자({@link DslParser})가 먼저 본다.
 */
final class DslLexer {

    /** 따옴표 안에서 이스케이프를 시작하는 문자. */
    private static final char ESCAPE = '\\';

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
        while (true) {
            if (position >= input.length()) {
                throw errorAt(start, "따옴표가 닫히지 않았다", String.valueOf(quote));
            }
            char c = input.charAt(position++);
            if (c == quote) {
                return new DslToken(DslTokenType.QUOTED, value.toString(), start.line(), start.column());
            }
            if (c == ESCAPE) {
                if (position >= input.length()) {
                    throw errorAt(start, "이스케이프가 끊겼다", "\\");
                }
                // 따옴표 안에서는 다음 한 글자를 그대로 넣는다. 와일드카드도 글자로 본다.
                value.append(input.charAt(position++));
            } else if (c == '\n') {
                throw errorAt(start, "따옴표 안에 줄바꿈을 넣지 않는다", "\\n");
            } else {
                value.append(c);
            }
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
     * 감싸야 한다 — README의 "따옴표가 필요한 값" 항목.
     *
     * <p>역슬래시도 제외한다. 따옴표 없는 낱말에서 이스케이프를 허용하면 {@code *}가 와일드카드인지
     * 글자인지 구분하려고 원문과 해석값을 둘 다 들고 다녀야 한다. 특수문자를 값으로 쓰려면 따옴표로
     * 감싼다(따옴표 안에서는 와일드카드를 해석하지 않는다).
     */
    private static boolean isTermChar(char c) {
        if (Character.isWhitespace(c)) {
            return false;
        }
        return "()[]{}:,=<>!\"'\\".indexOf(c) < 0;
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
