package dev.clipsplatform.platform.iam;

// 감사 변경 전후(AuditChange)의 JSON 본문. 이 모듈은 JSON 라이브러리를 쓰지 않는다(HTTP·JSON을 모르는 플랫폼 모듈) —
// 칸이 문자열·불·숫자·문자열 목록뿐이라 작은 작성기로 충분하다.

import dev.clipsplatform.platform.audit.Masking;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

/** 칸을 순서대로 모아 JSON 객체 문자열을 만든다. 한 번 쓰고 버린다(스레드 안전하지 않다). */
final class AuditJson {

    private final Map<String, String> fields = new LinkedHashMap<>();

    AuditJson put(String name, String value) {
        fields.put(name, quote(value));
        return this;
    }

    AuditJson put(String name, Optional<String> value) {
        fields.put(name, value.map(AuditJson::quote).orElse("null"));
        return this;
    }

    AuditJson put(String name, boolean value) {
        fields.put(name, Boolean.toString(value));
        return this;
    }

    AuditJson put(String name, long value) {
        fields.put(name, Long.toString(value));
        return this;
    }

    AuditJson put(String name, OptionalInt value) {
        fields.put(name, value.isPresent() ? Integer.toString(value.getAsInt()) : "null");
        return this;
    }

    AuditJson put(String name, List<String> values) {
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < values.size(); i++) {
            out.append(i == 0 ? "" : ",").append(quote(values.get(i)));
        }
        fields.put(name, out.append(']').toString());
        return this;
    }

    /**
     * 가린 칸. 값 대신 {@link Masking#REDACTED}를 넣는다 — 칸이 바뀌었다는 사실은 남고 값은 남지 않는다(ADR-0006 §감수할 점).
     */
    AuditJson masked(String name) {
        fields.put(name, quote(Masking.REDACTED));
        return this;
    }

    boolean isEmpty() {
        return fields.isEmpty();
    }

    String json() {
        StringBuilder out = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, String> field : fields.entrySet()) {
            out.append(first ? "" : ",").append(quote(field.getKey())).append(':').append(field.getValue());
            first = false;
        }
        return out.append('}').toString();
    }

    /** RFC 8259 문자열. 제어 문자는 \\u 꼴로 바꾼다 — 로그인 ID·이름은 사람이 넣은 값이다. */
    static String quote(String value) {
        StringBuilder out = new StringBuilder(value.length() + 2).append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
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
        return out.append('"').toString();
    }
}
