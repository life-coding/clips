package dev.clipsplatform.data.ingest.config;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 작은 JSON 읽개. 설정 파일을 외부 의존성 없이 읽으려고 둔다(Go 구현이 encoding/json으로 읽는 것과 같은 범위).
 *
 * <p>데이터 경로에서 쓰지 않는다 — 값마다 객체를 만든다. 결과 모양: 객체는 {@code Map<String, Object>}(순서 유지),
 * 배열은 {@code List<Object>}, 문자열은 {@code String}, 수는 {@link BigDecimal}, 참·거짓은 {@code Boolean},
 * null은 {@link #NULL}.
 *
 * <p>입력은 운영자가 준 파일이지만 크기·깊이에 상한을 둔다(재귀 깊이를 입력이 정하지 않게, coding-rules §3.1).
 * 같은 키가 둘이면 오류다(어느 값이 이기는지 헷갈리게 두지 않는다). 상태가 없어 스레드 안전하다.
 */
public final class Json {

    /** JSON {@code null}. 자바 {@code null}과 가르려고 둔다. */
    public static final Object NULL = new Object() {
        @Override
        public String toString() {
            return "null";
        }
    };

    /** 중첩 깊이 상한. 설정 파일은 3단이면 충분하다. */
    static final int MAX_DEPTH = 64;

    private final String s;
    private int i;
    private int depth;

    private Json(String s) {
        this.s = s;
    }

    /**
     * 문서 하나를 읽는다. 뒤에 공백 말고 다른 것이 있으면 오류다.
     *
     * @throws IllegalArgumentException 문법 오류. 메시지에 위치가 들어간다(값은 넣지 않는다)
     */
    public static Object parse(String text) {
        Json p = new Json(text);
        p.ws();
        Object v = p.value();
        p.ws();
        if (p.i != text.length()) {
            throw p.error("문서 뒤에 남은 내용이 있다");
        }
        return v;
    }

    private IllegalArgumentException error(String what) {
        return new IllegalArgumentException("JSON %d번째 문자: %s".formatted(i, what));
    }

    private void ws() {
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c != ' ' && c != '\t' && c != '\n' && c != '\r') {
                return;
            }
            i++;
        }
    }

    private Object value() {
        if (i >= s.length()) {
            throw error("값이 없다");
        }
        char c = s.charAt(i);
        return switch (c) {
            case '{' -> object();
            case '[' -> array();
            case '"' -> string();
            case 't' -> literal("true", Boolean.TRUE);
            case 'f' -> literal("false", Boolean.FALSE);
            case 'n' -> literal("null", NULL);
            default -> number();
        };
    }

    private Object literal(String word, Object v) {
        if (!s.startsWith(word, i)) {
            throw error("모르는 값");
        }
        i += word.length();
        return v;
    }

    private Map<String, Object> object() {
        enter();
        i++; // '{'
        Map<String, Object> out = new LinkedHashMap<>();
        ws();
        if (i < s.length() && s.charAt(i) == '}') {
            i++;
            depth--;
            return out;
        }
        while (true) {
            ws();
            if (i >= s.length() || s.charAt(i) != '"') {
                throw error("객체 키가 와야 한다");
            }
            String key = string();
            ws();
            if (i >= s.length() || s.charAt(i) != ':') {
                throw error("':'가 와야 한다");
            }
            i++;
            ws();
            if (out.put(key, value()) != null) {
                throw error("키가 겹친다");
            }
            ws();
            if (i < s.length() && s.charAt(i) == ',') {
                i++;
                continue;
            }
            if (i < s.length() && s.charAt(i) == '}') {
                i++;
                depth--;
                return out;
            }
            throw error("',' 또는 '}'가 와야 한다");
        }
    }

    private List<Object> array() {
        enter();
        i++; // '['
        List<Object> out = new ArrayList<>();
        ws();
        if (i < s.length() && s.charAt(i) == ']') {
            i++;
            depth--;
            return out;
        }
        while (true) {
            ws();
            out.add(value());
            ws();
            if (i < s.length() && s.charAt(i) == ',') {
                i++;
                continue;
            }
            if (i < s.length() && s.charAt(i) == ']') {
                i++;
                depth--;
                return out;
            }
            throw error("',' 또는 ']'가 와야 한다");
        }
    }

    private void enter() {
        if (++depth > MAX_DEPTH) {
            throw error("중첩이 %d단을 넘는다".formatted(MAX_DEPTH));
        }
    }

    private String string() {
        i++; // '"'
        StringBuilder out = new StringBuilder();
        while (true) {
            if (i >= s.length()) {
                throw error("문자열이 끝나지 않았다");
            }
            char c = s.charAt(i++);
            if (c == '"') {
                return out.toString();
            }
            if (c < 0x20) {
                throw error("문자열 안에 제어문자가 있다");
            }
            if (c != '\\') {
                out.append(c);
                continue;
            }
            if (i >= s.length()) {
                throw error("이스케이프가 끝나지 않았다");
            }
            char e = s.charAt(i++);
            switch (e) {
                case '"', '\\', '/' -> out.append(e);
                case 'b' -> out.append('\b');
                case 'f' -> out.append('\f');
                case 'n' -> out.append('\n');
                case 'r' -> out.append('\r');
                case 't' -> out.append('\t');
                case 'u' -> {
                    if (i + 4 > s.length()) {
                        throw error("\\u 뒤에 16진 네 자리가 와야 한다");
                    }
                    int cp = 0;
                    for (int k = 0; k < 4; k++) {
                        int d = Character.digit(s.charAt(i++), 16);
                        if (d < 0) {
                            throw error("\\u 뒤에 16진 네 자리가 와야 한다");
                        }
                        cp = cp * 16 + d;
                    }
                    out.append((char) cp);
                }
                default -> throw error("모르는 이스케이프");
            }
        }
    }

    private BigDecimal number() {
        int start = i;
        if (i < s.length() && s.charAt(i) == '-') {
            i++;
        }
        int digits = i;
        while (i < s.length() && Character.isDigit(s.charAt(i)) && s.charAt(i) < 0x80) {
            i++;
        }
        if (i == digits) {
            throw error("값이 와야 한다");
        }
        if (s.charAt(digits) == '0' && i - digits > 1) {
            throw error("수의 앞자리 0");
        }
        if (i < s.length() && s.charAt(i) == '.') {
            i++;
            int f = i;
            while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
                i++;
            }
            if (i == f) {
                throw error("소수점 뒤에 숫자가 와야 한다");
            }
        }
        if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
            i++;
            if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) {
                i++;
            }
            int f = i;
            while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
                i++;
            }
            if (i == f) {
                throw error("지수에 숫자가 와야 한다");
            }
        }
        try {
            return new BigDecimal(s.substring(start, i));
        } catch (NumberFormatException e) {
            throw error("수가 아니다");
        }
    }

    /** JSON 문자열 리터럴로 쓴다(따옴표 포함). 제어문자·따옴표·역슬래시·비 ASCII 줄 구분자를 이스케이프한다. */
    public static void quote(StringBuilder out, String v) {
        out.append('"');
        for (int k = 0; k < v.length(); k++) {
            char c = v.charAt(k);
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
}
