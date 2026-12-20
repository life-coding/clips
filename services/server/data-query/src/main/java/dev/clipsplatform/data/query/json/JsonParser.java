package dev.clipsplatform.data.query.json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 재귀 하강 JSON 파서.
 *
 * <p>RFC 8259 범위다. 중복 속성 이름은 거절한다(IR에서 조용히 덮어쓰는 일을 막는다).
 */
final class JsonParser {

    /** 중첩 깊이 상한. 깊은 입력으로 스택을 터뜨리는 것을 막는다. */
    private static final int MAX_DEPTH = 200;

    private final String text;
    private int position;
    private int line = 1;
    private int lineStart;

    private JsonParser(String text) {
        this.text = text;
    }

    static Json parseDocument(String text) throws JsonParseException {
        JsonParser parser = new JsonParser(text);
        parser.skipWhitespace();
        Json value = parser.parseValue(0);
        parser.skipWhitespace();
        if (!parser.atEnd()) {
            throw parser.error("문서 끝 뒤에 내용이 더 있다");
        }
        return value;
    }

    private Json parseValue(int depth) throws JsonParseException {
        if (depth > MAX_DEPTH) {
            throw error("중첩이 너무 깊다 (상한 " + MAX_DEPTH + ")");
        }
        if (atEnd()) {
            throw error("값이 와야 한다");
        }
        char c = text.charAt(position);
        return switch (c) {
            case '{' -> parseObject(depth);
            case '[' -> parseArray(depth);
            case '"' -> new JsonString(parseString());
            case 't' -> parseKeyword("true", JsonBool.of(true));
            case 'f' -> parseKeyword("false", JsonBool.of(false));
            case 'n' -> parseKeyword("null", JsonNull.INSTANCE);
            default -> parseNumber();
        };
    }

    private Json parseObject(int depth) throws JsonParseException {
        expect('{');
        Map<String, Json> members = new LinkedHashMap<>();
        skipWhitespace();
        if (peek() == '}') {
            position++;
            return new JsonObject(members);
        }
        while (true) {
            skipWhitespace();
            if (peek() != '"') {
                throw error("속성 이름이 와야 한다");
            }
            String name = parseString();
            skipWhitespace();
            expect(':');
            skipWhitespace();
            Json value = parseValue(depth + 1);
            if (members.put(name, value) != null) {
                throw error("속성 이름이 두 번 나왔다: " + name);
            }
            skipWhitespace();
            char next = peek();
            position++;
            if (next == '}') {
                return new JsonObject(members);
            }
            if (next != ',') {
                throw error("',' 또는 '}'가 와야 한다");
            }
        }
    }

    private Json parseArray(int depth) throws JsonParseException {
        expect('[');
        List<Json> items = new ArrayList<>();
        skipWhitespace();
        if (peek() == ']') {
            position++;
            return new JsonArray(items);
        }
        while (true) {
            skipWhitespace();
            items.add(parseValue(depth + 1));
            skipWhitespace();
            char next = peek();
            position++;
            if (next == ']') {
                return new JsonArray(items);
            }
            if (next != ',') {
                throw error("',' 또는 ']'가 와야 한다");
            }
        }
    }

    private String parseString() throws JsonParseException {
        expect('"');
        StringBuilder value = new StringBuilder();
        while (true) {
            if (atEnd()) {
                throw error("문자열이 닫히지 않았다");
            }
            char c = text.charAt(position++);
            if (c == '"') {
                return value.toString();
            }
            if (c == '\\') {
                value.append(parseEscape());
            } else if (c < 0x20) {
                throw error("문자열 안에 제어문자가 있다");
            } else {
                value.append(c);
            }
        }
    }

    private char parseEscape() throws JsonParseException {
        if (atEnd()) {
            throw error("이스케이프가 끊겼다");
        }
        char c = text.charAt(position++);
        return switch (c) {
            case '"' -> '"';
            case '\\' -> '\\';
            case '/' -> '/';
            case 'b' -> '\b';
            case 'f' -> '\f';
            case 'n' -> '\n';
            case 'r' -> '\r';
            case 't' -> '\t';
            case 'u' -> parseUnicodeEscape();
            default -> throw error("모르는 이스케이프: \\" + c);
        };
    }

    private char parseUnicodeEscape() throws JsonParseException {
        if (position + 4 > text.length()) {
            throw error("\\u 뒤에 16진수 4자리가 와야 한다");
        }
        String hex = text.substring(position, position + 4);
        position += 4;
        try {
            return (char) Integer.parseInt(hex, 16);
        } catch (NumberFormatException e) {
            throw error("\\u 뒤가 16진수가 아니다: " + hex);
        }
    }

    private Json parseNumber() throws JsonParseException {
        int start = position;
        if (peek() == '-') {
            position++;
        }
        int digits = skipDigits();
        if (digits == 0) {
            throw error("수가 와야 한다");
        }
        if (!atEnd() && text.charAt(position) == '.') {
            position++;
            if (skipDigits() == 0) {
                throw error("소수점 뒤에 숫자가 와야 한다");
            }
        }
        if (!atEnd() && (text.charAt(position) == 'e' || text.charAt(position) == 'E')) {
            position++;
            if (!atEnd() && (text.charAt(position) == '+' || text.charAt(position) == '-')) {
                position++;
            }
            if (skipDigits() == 0) {
                throw error("지수에 숫자가 와야 한다");
            }
        }
        return JsonNumber.ofText(text.substring(start, position));
    }

    private int skipDigits() {
        int start = position;
        while (!atEnd()) {
            char c = text.charAt(position);
            if (c < '0' || c > '9') {
                break;
            }
            position++;
        }
        return position - start;
    }

    private Json parseKeyword(String keyword, Json value) throws JsonParseException {
        if (!text.startsWith(keyword, position)) {
            throw error("'" + keyword + "'가 와야 한다");
        }
        position += keyword.length();
        return value;
    }

    private void expect(char expected) throws JsonParseException {
        if (atEnd() || text.charAt(position) != expected) {
            throw error("'" + expected + "'가 와야 한다");
        }
        position++;
    }

    private char peek() throws JsonParseException {
        if (atEnd()) {
            throw error("입력이 끊겼다");
        }
        return text.charAt(position);
    }

    private void skipWhitespace() {
        while (!atEnd()) {
            char c = text.charAt(position);
            if (c == '\n') {
                position++;
                line++;
                lineStart = position;
            } else if (c == ' ' || c == '\t' || c == '\r') {
                position++;
            } else {
                return;
            }
        }
    }

    private boolean atEnd() {
        return position >= text.length();
    }

    private JsonParseException error(String message) {
        return new JsonParseException(message, line, position - lineStart + 1);
    }
}
