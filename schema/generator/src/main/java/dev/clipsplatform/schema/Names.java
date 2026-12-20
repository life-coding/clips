package dev.clipsplatform.schema;

import java.util.Locale;
import java.util.Map;

/**
 * 생성 코드의 식별자 이름을 만든다. 같은 입력이면 늘 같은 이름이 나와야 해서 규칙을 한곳에 둔다.
 */
final class Names {

    /**
     * 통째로 대문자로 쓰는 머리글자. Go와 Java 모두 이 관행을 쓴다(IP, ID, URL).
     * 목록에 없는 토막은 첫 글자만 올린다.
     */
    private static final Map<String, String> INITIALISMS = Map.of(
            "ip", "IP",
            "id", "ID",
            "url", "URL",
            "nat", "NAT",
            "ips", "IPS");

    private Names() {
    }

    /**
     * {@code src_ip} → {@code SrcIP}, {@code dpxIps} → {@code DpxIPS}, {@code XTG} → {@code XTG}.
     *
     * <p>밑줄·점·붙임표와 camelCase 경계에서 토막을 가른다. 원천의 모듈 키가 두 방식을 섞어 쓰기
     * 때문이다({@code traffic_allow}와 {@code tgFirewallAllow}). 통째로 대문자인 토막은 그대로 둔다.
     */
    static String camel(String name) {
        StringBuilder out = new StringBuilder(name.length());
        for (String part : name.split("[._\\-]")) {
            for (String piece : splitCamelBoundaries(part)) {
                out.append(capitalize(piece));
            }
        }
        return out.toString();
    }

    /** 소문자·숫자 뒤에 대문자가 오는 자리를 토막 경계로 본다. */
    private static java.util.List<String> splitCamelBoundaries(String part) {
        java.util.List<String> pieces = new java.util.ArrayList<>();
        int start = 0;
        for (int i = 1; i < part.length(); i++) {
            boolean boundary = Character.isUpperCase(part.charAt(i))
                    && !Character.isUpperCase(part.charAt(i - 1));
            if (boundary) {
                pieces.add(part.substring(start, i));
                start = i;
            }
        }
        if (start < part.length()) {
            pieces.add(part.substring(start));
        }
        return pieces;
    }

    private static String capitalize(String piece) {
        if (piece.isEmpty()) {
            return piece;
        }
        String initialism = INITIALISMS.get(piece.toLowerCase(Locale.ROOT));
        if (initialism != null) {
            return initialism;
        }
        if (piece.equals(piece.toUpperCase(Locale.ROOT))) {
            // XTG·NGFW처럼 이미 통째로 대문자인 이름은 그대로 둔다.
            return piece;
        }
        return Character.toUpperCase(piece.charAt(0)) + piece.substring(1);
    }

    /** Go·Java 문자열 리터럴로 안전하게 만든다. 콘텐츠에는 따옴표·역슬래시가 들어올 수 있다. */
    static String quote(String value) {
        StringBuilder out = new StringBuilder(value.length() + 2);
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        // 제어문자는 생성 코드에 그대로 넣지 않는다.
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
        return out.toString();
    }

    /** byte 리터럴을 16진수로 적는다. 구분자가 탭·백틱처럼 눈에 안 보이는 바이트라서 그렇게 한다. */
    static String byteLiteral(byte value) {
        return String.format("0x%02x", value);
    }
}
