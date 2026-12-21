package dev.clipsplatform.data.alerting;

// RFC 8785 JSON Canonicalization Scheme(JCS). 실시간 룰 스냅샷의 digest(alerting.yaml RealtimeRuleSnapshot → ingest-config.yaml
// "무결성"과 같은 방법)가 이 바이트의 SHA-256이다. data-ingest-config의 CanonicalJson과 같은 코드다 — data-alerting이
// 수신 설정 모듈(Flyway·드라이버 포함)에 의존하지 않게 옮겨 왔다. 공용 자리(data-query json)로 모으는 일은 R1 PR "남은 문제".
//
// realtime(Java)이 같은 규칙으로 다시 계산해 비교하므로 한 글자라도 다르면 모든 스냅샷이 digest_mismatch로 거절된다.
// 규칙: 객체 멤버는 이름의 UTF-16 코드 단위 순, 공백 없음, 문자열은 최소 이스케이프(", \, 제어 문자만), 수는
// ECMAScript Number.prototype.toString 표기(IEEE 754 double).

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * JCS 직렬화. 상태가 없고 스레드 안전하다.
 *
 * <p>공개 이유: 전송 설정 스냅샷(data-forwarding, 작업 H32)도 같은 digest 규칙을 쓴다 — 세 번째 복사본을 만들지 않으려고
 * 여기를 공용 자리로 연다(docs/coding-rules.md §2.8).
 */
public final class CanonicalJson {

    /** ECMAScript: 이 크기 이상의 정수 값은 지수 표기로 쓴다. */
    private static final int MAX_PLAIN_EXPONENT = 21;

    /** ECMAScript: 10^-6 미만은 지수 표기로 쓴다. */
    private static final int MIN_PLAIN_EXPONENT = -6;

    private CanonicalJson() {
    }

    /** JCS 글자. */
    public static String write(Json value) {
        StringBuilder out = new StringBuilder();
        write(value, out);
        return out.toString();
    }

    /** JCS 바이트(UTF-8)의 SHA-256 소문자 16진수. */
    public static String sha256(String canonical) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            // 모든 JDK가 SHA-256을 갖는다. 없으면 실행 환경이 깨진 것이다.
            throw new IllegalStateException("SHA-256이 없는 JDK", e);
        }
    }

    private static void write(Json value, StringBuilder out) {
        switch (value) {
            case JsonObject object -> writeObject(object.members(), out);
            case JsonArray array -> {
                out.append('[');
                List<Json> items = array.items();
                for (int i = 0; i < items.size(); i++) {
                    if (i > 0) {
                        out.append(',');
                    }
                    write(items.get(i), out);
                }
                out.append(']');
            }
            case JsonString text -> writeString(text.value(), out);
            case JsonNumber number -> out.append(number(number));
            case JsonBool bool -> out.append(bool.toJson());
            case JsonNull ignored -> out.append("null");
        }
    }

    private static void writeObject(Map<String, Json> members, StringBuilder out) {
        // String.compareTo는 UTF-16 코드 단위를 비교한다 — RFC 8785 §3.2.3의 정렬 규칙 그대로다.
        List<String> names = new ArrayList<>(members.keySet());
        names.sort(String::compareTo);
        out.append('{');
        for (int i = 0; i < names.size(); i++) {
            if (i > 0) {
                out.append(',');
            }
            writeString(names.get(i), out);
            out.append(':');
            write(members.get(names.get(i)), out);
        }
        out.append('}');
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

    /**
     * ECMAScript Number.prototype.toString(RFC 8785 §3.2.2.3). 정수 표기는 2^53 이하에서만 정확하다 — 그보다 큰 정수는
     * double로 바꾼 값을 쓴다(JCS가 정한 대로. 스냅샷의 번호는 모두 2^53 − 1 이하다).
     */
    static String number(JsonNumber number) {
        double value = number.integral() ? (double) number.longValue() : number.doubleValue();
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
     * 그 double로 되돌아오는 가장 짧은 십진수(ECMAScript의 자릿수 규칙). Double.toString은 아주 작은 수(4.9E-324)에서
     * 두 자리를 남겨 ECMAScript(5e-324)와 다르므로 쓰지 않는다. 정확한 값을 1~17자리로 반올림해 보며 처음 되돌아오는 것을
     * 고른다 — 같은 자릿수 중에서는 정확한 값에 가장 가까운 것이 된다.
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
