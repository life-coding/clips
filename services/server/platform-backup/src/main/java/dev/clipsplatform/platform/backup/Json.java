package dev.clipsplatform.platform.backup;

// 백업 안의 작은 JSON(머리·manifest·행 한 줄)을 읽고 쓴다. 플랫폼 계층이라 위 계층의 JSON 도구(data-query)를 쓸 수 없고,
// 새 외부 의존성을 들이지 않으려고 여기 최소판을 둔다. 복원 입력은 적대적이다 — 길이·깊이·항목 수 상한을 건다(coding-rules §3.1).

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 값 모양: 객체 {@code Map<String, Object>}(순서 유지), 배열 {@code List<Object>}, 문자열 {@code String}, 정수 {@code Long},
 * 참·거짓 {@code Boolean}, null {@link #NULL}. 소수는 쓰지 않는다(백업 형식에 없다) — 만나면 거절한다.
 *
 * <p>상태가 없고 스레드 안전하다.
 */
final class Json {

    /** JSON {@code null}. {@code null} 참조를 값으로 쓰지 않으려는 표시다. */
    static final Object NULL = new Object() {
        @Override
        public String toString() {
            return "null";
        }
    };

    /** 중첩 상한. 백업 형식의 가장 깊은 곳(manifest → sections → tables → 칸)은 4단이다. */
    static final int MAX_DEPTH = 16;

    /** 객체·배열 하나의 항목 수 상한. 한 행의 칸 수(PostgreSQL 상한 1600)보다 넉넉하다. */
    static final int MAX_MEMBERS = 4096;

    private Json() {
    }

    // ---------------------------------------------------------------- 쓰기

    /** 값 하나를 JSON 글로. 모르는 형이면 프로그래머 실수다. */
    static String write(Object value) {
        StringBuilder out = new StringBuilder();
        append(out, value);
        return out.toString();
    }

    static void append(StringBuilder out, Object value) {
        if (value == NULL) {
            out.append("null");
        } else if (value instanceof String text) {
            quote(out, text);
        } else if (value instanceof Long || value instanceof Integer) {
            out.append(value);
        } else if (value instanceof Boolean flag) {
            out.append(flag.booleanValue());
        } else if (value instanceof Map<?, ?> map) {
            out.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                quote(out, (String) entry.getKey());
                out.append(':');
                append(out, entry.getValue());
            }
            out.append('}');
        } else if (value instanceof List<?> list) {
            out.append('[');
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                append(out, list.get(i));
            }
            out.append(']');
        } else {
            throw new IllegalArgumentException("JSON으로 쓸 수 없는 형: " + (value == null ? "null" : value.getClass()));
        }
    }

    private static void quote(StringBuilder out, String text) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20 || c == 0x2028 || c == 0x2029) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }

    // ---------------------------------------------------------------- 읽기

    /**
     * 글 전체를 값 하나로 읽는다.
     *
     * @throws IllegalArgumentException 모양이 틀렸거나 상한을 넘었다. 메시지에 입력 내용을 넣지 않는다(로그 위조 방지)
     */
    static Object parse(String text) {
        Parser parser = new Parser(text);
        parser.skipSpace();
        Object value = parser.value(0);
        parser.skipSpace();
        if (parser.pos != text.length()) {
            throw new IllegalArgumentException("JSON 뒤에 남은 글자가 있다(위치 " + parser.pos + ")");
        }
        return value;
    }

    /** 객체로 읽는다. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> parseObject(String text) {
        Object value = parse(text);
        if (!(value instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("JSON 객체가 아니다");
        }
        return (Map<String, Object>) value;
    }

    /** 객체의 문자열 칸. 없거나 문자열이 아니면 빈 값. */
    static Optional<String> string(Map<String, Object> object, String name) {
        return object.get(name) instanceof String text ? Optional.of(text) : Optional.empty();
    }

    /** 객체의 정수 칸. */
    static Optional<Long> integer(Map<String, Object> object, String name) {
        return object.get(name) instanceof Long number ? Optional.of(number) : Optional.empty();
    }

    /** 객체의 객체 배열 칸. 배열이 아니거나 객체가 아닌 항목이 있으면 빈 값. */
    @SuppressWarnings("unchecked")
    static Optional<List<Map<String, Object>>> objects(Map<String, Object> object, String name) {
        if (!(object.get(name) instanceof List<?> list)) {
            return Optional.empty();
        }
        for (Object item : list) {
            if (!(item instanceof Map<?, ?>)) {
                return Optional.empty();
            }
        }
        return Optional.of((List<Map<String, Object>>) list);
    }

    private static final class Parser {
        private final String text;
        private int pos;

        Parser(String text) {
            this.text = text;
        }

        void skipSpace() {
            while (pos < text.length()) {
                char c = text.charAt(pos);
                if (c != ' ' && c != '\n' && c != '\r' && c != '\t') {
                    return;
                }
                pos++;
            }
        }

        Object value(int depth) {
            if (depth > MAX_DEPTH) {
                throw new IllegalArgumentException("JSON 중첩이 상한 " + MAX_DEPTH + "을 넘었다");
            }
            if (pos >= text.length()) {
                throw new IllegalArgumentException("JSON이 중간에 끝났다");
            }
            char c = text.charAt(pos);
            return switch (c) {
                case '{' -> object(depth);
                case '[' -> array(depth);
                case '"' -> string();
                case 't' -> literal("true", Boolean.TRUE);
                case 'f' -> literal("false", Boolean.FALSE);
                case 'n' -> literal("null", NULL);
                default -> number();
            };
        }

        private Map<String, Object> object(int depth) {
            Map<String, Object> members = new LinkedHashMap<>();
            pos++;
            skipSpace();
            if (peek() == '}') {
                pos++;
                return members;
            }
            while (true) {
                skipSpace();
                if (peek() != '"') {
                    throw new IllegalArgumentException("JSON 객체 이름이 문자열이 아니다(위치 " + pos + ")");
                }
                String name = string();
                skipSpace();
                expect(':');
                skipSpace();
                if (members.put(name, value(depth + 1)) != null) {
                    // 같은 이름이 두 번이면 어느 값을 믿을지 모호하다 — 끼워 넣기를 막으려고 거절한다.
                    throw new IllegalArgumentException("JSON 객체에 같은 이름이 두 번 있다");
                }
                if (members.size() > MAX_MEMBERS) {
                    throw new IllegalArgumentException("JSON 객체 항목이 상한 " + MAX_MEMBERS + "을 넘었다");
                }
                skipSpace();
                char next = peek();
                pos++;
                if (next == '}') {
                    return members;
                }
                if (next != ',') {
                    throw new IllegalArgumentException("JSON 객체에 , 또는 }가 와야 한다(위치 " + (pos - 1) + ")");
                }
            }
        }

        private List<Object> array(int depth) {
            List<Object> items = new ArrayList<>();
            pos++;
            skipSpace();
            if (peek() == ']') {
                pos++;
                return items;
            }
            while (true) {
                skipSpace();
                items.add(value(depth + 1));
                if (items.size() > MAX_MEMBERS) {
                    throw new IllegalArgumentException("JSON 배열 항목이 상한 " + MAX_MEMBERS + "을 넘었다");
                }
                skipSpace();
                char next = peek();
                pos++;
                if (next == ']') {
                    return items;
                }
                if (next != ',') {
                    throw new IllegalArgumentException("JSON 배열에 , 또는 ]가 와야 한다(위치 " + (pos - 1) + ")");
                }
            }
        }

        private String string() {
            pos++;
            StringBuilder out = new StringBuilder();
            while (true) {
                if (pos >= text.length()) {
                    throw new IllegalArgumentException("JSON 문자열이 닫히지 않았다");
                }
                char c = text.charAt(pos++);
                if (c == '"') {
                    return out.toString();
                }
                if (c < 0x20) {
                    throw new IllegalArgumentException("JSON 문자열에 제어 문자가 있다");
                }
                if (c != '\\') {
                    out.append(c);
                    continue;
                }
                char escape = peek();
                pos++;
                switch (escape) {
                    case '"', '\\', '/' -> out.append(escape);
                    case 'b' -> out.append('\b');
                    case 'f' -> out.append('\f');
                    case 'n' -> out.append('\n');
                    case 'r' -> out.append('\r');
                    case 't' -> out.append('\t');
                    case 'u' -> {
                        if (pos + 4 > text.length()) {
                            throw new IllegalArgumentException("JSON \\u 뒤 네 글자가 없다");
                        }
                        try {
                            out.append((char) Integer.parseInt(text.substring(pos, pos + 4), 16));
                        } catch (NumberFormatException e) {
                            throw new IllegalArgumentException("JSON \\u 뒤가 16진수가 아니다");
                        }
                        pos += 4;
                    }
                    default -> throw new IllegalArgumentException("JSON 문자열에 모르는 이스케이프가 있다");
                }
            }
        }

        private Long number() {
            int start = pos;
            if (peek() == '-') {
                pos++;
            }
            while (pos < text.length() && Character.isDigit(text.charAt(pos))) {
                pos++;
            }
            // 19자리 + 부호면 long 범위를 넉넉히 덮는다. 더 긴 숫자는 백업 형식에 없다.
            if (pos == start || pos - start > 20) {
                throw new IllegalArgumentException("JSON 값을 읽을 수 없다(위치 " + start + ")");
            }
            if (pos < text.length() && (text.charAt(pos) == '.' || text.charAt(pos) == 'e' || text.charAt(pos) == 'E')) {
                throw new IllegalArgumentException("JSON 소수는 백업 형식에 없다(위치 " + start + ")");
            }
            try {
                return Long.parseLong(text.substring(start, pos));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("JSON 정수가 범위를 넘었다(위치 " + start + ")");
            }
        }

        private Object literal(String word, Object value) {
            if (!text.startsWith(word, pos)) {
                throw new IllegalArgumentException("JSON 값을 읽을 수 없다(위치 " + pos + ")");
            }
            pos += word.length();
            return value;
        }

        private char peek() {
            if (pos >= text.length()) {
                throw new IllegalArgumentException("JSON이 중간에 끝났다");
            }
            return text.charAt(pos);
        }

        private void expect(char c) {
            if (peek() != c) {
                throw new IllegalArgumentException("JSON에 " + c + "가 와야 한다(위치 " + pos + ")");
            }
            pos++;
        }
    }
}
