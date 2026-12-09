package dev.clipsplatform.schema;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * RFC 8785 JSON Canonicalization Scheme(JCS). 콘텐츠 팩 {@code pack_version}(spec/content/README.md §7)이 이 바이트의
 * SHA-256이다.
 *
 * <p>규칙: 객체 멤버는 이름의 UTF-16 코드 단위 순, 공백 없음, 문자열은 최소 이스케이프(", \, 제어 문자만), 수는
 * ECMAScript {@code Number.prototype.toString} 표기(IEEE 754 double). server 쪽 같은 이름의 클래스
 * (data-ingest-config {@code CanonicalJson})와 같은 규칙이다 — 그 모듈은 Jackson을 쓰지 않아 코드를 나눠 쓰지 못한다.
 *
 * <p>상태가 없고 스레드 안전하다.
 */
final class CanonicalJson {

    /** ECMAScript: 이 크기 이상의 정수 값은 지수 표기로 쓴다. */
    private static final int MAX_PLAIN_EXPONENT = 21;

    /** ECMAScript: 10^-6 미만은 지수 표기로 쓴다. */
    private static final int MIN_PLAIN_EXPONENT = -6;

    private CanonicalJson() {
    }

    /** JCS 글자. */
    static String write(JsonNode value) {
        StringBuilder out = new StringBuilder();
        write(value, out);
        return out.toString();
    }

    /** UTF-8 바이트의 SHA-256 소문자 16진수. */
    static String sha256(String canonical) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            // 모든 JDK가 SHA-256을 갖는다. 없으면 실행 환경이 깨진 것이다.
            throw new IllegalStateException("SHA-256이 없는 JDK", e);
        }
    }

    private static void write(JsonNode value, StringBuilder out) {
        if (value.isObject()) {
            // String.compareTo는 UTF-16 코드 단위를 비교한다 — RFC 8785 §3.2.3의 정렬 규칙 그대로다.
            List<String> names = new ArrayList<>();
            value.fieldNames().forEachRemaining(names::add);
            names.sort(String::compareTo);
            out.append('{');
            for (int i = 0; i < names.size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                writeString(names.get(i), out);
                out.append(':');
                write(value.get(names.get(i)), out);
            }
            out.append('}');
        } else if (value.isArray()) {
            out.append('[');
            for (int i = 0; i < value.size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                write(value.get(i), out);
            }
            out.append(']');
        } else if (value.isTextual()) {
            writeString(value.asText(), out);
        } else if (value.isNumber()) {
            out.append(number(value.isIntegralNumber() ? (double) value.longValue() : value.doubleValue()));
        } else if (value.isBoolean()) {
            out.append(value.booleanValue());
        } else if (value.isNull()) {
            out.append("null");
        } else {
            throw new IllegalArgumentException("JSON 값이 아니다: " + value.getNodeType());
        }
    }

    /** RFC 8785 §3.2.2.2: 큰따옴표·역슬래시·U+0000~U+001F만 이스케이프하고 나머지는 그대로 쓴다. */
    private static void writeString(String value, StringBuilder out) {
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }

    /** ECMAScript Number.prototype.toString(RFC 8785 §3.2.2.3). NaN·무한대는 JSON에 없으므로 거절한다. */
    static String number(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            throw new IllegalArgumentException("JSON 수가 아니다: " + value);
        }
        if (value == 0) {
            return "0";
        }
        String sign = value < 0 ? "-" : "";
        BigDecimal decimal = shortest(Math.abs(value));
        String digits = decimal.unscaledValue().toString();
        int k = digits.length();
        int n = k - decimal.scale();
        String body;
        if (k <= n && n <= MAX_PLAIN_EXPONENT) {
            body = digits + "0".repeat(n - k);
        } else if (0 < n && n <= MAX_PLAIN_EXPONENT) {
            body = digits.substring(0, n) + "." + digits.substring(n);
        } else if (MIN_PLAIN_EXPONENT < n && n <= 0) {
            body = "0." + "0".repeat(-n) + digits;
        } else {
            int exponent = n - 1;
            String mantissa = k == 1 ? digits : digits.charAt(0) + "." + digits.substring(1);
            body = mantissa + "e" + (exponent < 0 ? "-" : "+") + Math.abs(exponent);
        }
        return sign + body;
    }

    /**
     * 그 double로 되돌아오는 가장 짧은 십진수(ECMAScript의 자릿수 규칙). 정확한 값을 1~17자리로 반올림해 보며 처음
     * 되돌아오는 것을 고른다.
     */
    private static BigDecimal shortest(double positive) {
        BigDecimal exact = new BigDecimal(positive);
        for (int digits = 1; digits <= 17; digits++) {
            BigDecimal rounded = exact.round(new MathContext(digits, RoundingMode.HALF_EVEN));
            if (rounded.doubleValue() == positive) {
                return rounded.stripTrailingZeros();
            }
        }
        // 17자리면 언제나 되돌아온다(IEEE 754 double). 여기 오면 계산이 틀린 것이다.
        throw new IllegalStateException("double의 십진 표기를 찾지 못했다");
    }
}
