package dev.clipsplatform.data.schema.suggest;

/**
 * example(또는 샘플) 값의 모양. 이름만으로 모를 때 "IP처럼 생겼다", "포트 범위의 정수다" 같은 근거를 준다
 * (작업 A7 산출물 1: example 모양 — IP·포트·시각 등).
 *
 * <p>정규식을 쓰지 않고 문자 단위로 본다. 입력 길이는 {@link InputLimits#MAX_TEXT_CHARS}로 이미 묶여 있다.
 */
public enum ValueShape {
    EMPTY("빈 값"),
    IPV4("IPv4"),
    IPV6("IPv6"),
    MAC("MAC 주소"),
    COUNTRY("국가 코드 2자"),
    DATE8("날짜 yyyyMMdd"),
    CLOCK("시각 HH:mm:ss"),
    EPOCH_S("epoch 초 10자리"),
    EPOCH_MS("epoch 밀리초 13자리"),
    BASIC_ISO_MS("yyyyMMddTHHmmss.SSS"),
    DATETIME("날짜·시각 문자열"),
    INTEGER("정수"),
    DECIMAL("소수"),
    MD5("MD5 16진 32자"),
    SHA256("SHA-256 16진 64자"),
    URL("URL"),
    TEXT("문자열");

    private final String label;

    ValueShape(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    /** 값의 모양을 고른다. 앞뒤 공백은 무시한다. 여러 모양에 맞으면 더 구체적인 모양이 이긴다(시각이 IPv6보다 먼저). */
    public static ValueShape of(String raw) {
        String v = raw.strip();
        if (v.isEmpty()) {
            return EMPTY;
        }
        if (isIpv4(v)) {
            return IPV4;
        }
        if (isMac(v)) {
            return MAC;
        }
        // 시각(15:30:12)은 콜론이 둘이라 IPv6 모양 검사에도 맞는다. 더 구체적인 시각을 먼저 본다.
        if (isClock(v)) {
            return CLOCK;
        }
        if (isIpv6(v)) {
            return IPV6;
        }
        if (v.length() == 2 && isUpper(v.charAt(0)) && isUpper(v.charAt(1))) {
            return COUNTRY;
        }
        if (isDigits(v)) {
            return switch (v.length()) {
                case 8 -> looksLikeDate(v) ? DATE8 : INTEGER;
                case 10 -> v.charAt(0) == '1' ? EPOCH_S : INTEGER;
                case 13 -> v.charAt(0) == '1' ? EPOCH_MS : INTEGER;
                default -> INTEGER;
            };
        }
        if (v.length() > 1 && v.charAt(0) == '-' && isDigits(v.substring(1))) {
            return INTEGER;
        }
        if (isDecimal(v)) {
            return DECIMAL;
        }
        if (v.length() == 19 && v.charAt(8) == 'T' && v.charAt(15) == '.'
                && isDigits(v.substring(0, 8)) && isDigits(v.substring(9, 15)) && isDigits(v.substring(16))) {
            return BASIC_ISO_MS;
        }
        if (looksLikeDateTime(v)) {
            return DATETIME;
        }
        if (v.length() == 32 && isHex(v)) {
            return MD5;
        }
        if (v.length() == 64 && isHex(v)) {
            return SHA256;
        }
        if (v.startsWith("http://") || v.startsWith("https://")) {
            return URL;
        }
        return TEXT;
    }

    /** IP 모양인가(v4·v6). */
    public boolean isIp() {
        return this == IPV4 || this == IPV6;
    }

    /** 정수로 읽히는 모양인가. epoch·날짜 숫자도 정수다. */
    public boolean isInteger() {
        return this == INTEGER || this == EPOCH_S || this == EPOCH_MS || this == DATE8;
    }

    /** 수로 읽히는 모양인가. */
    public boolean isNumber() {
        return isInteger() || this == DECIMAL;
    }

    private static boolean isUpper(char c) {
        return c >= 'A' && c <= 'Z';
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isDigits(String s) {
        if (s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            if (!isDigit(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isHex(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!(isDigit(c) || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F')) {
                return false;
            }
        }
        return true;
    }

    private static boolean isIpv4(String v) {
        int parts = 0;
        int start = 0;
        for (int i = 0; i <= v.length(); i++) {
            if (i == v.length() || v.charAt(i) == '.') {
                String octet = v.substring(start, i);
                // 옥텟은 1~3자리 숫자이고 255 이하다. 길이를 먼저 보아 parseInt가 넘치지 않게 한다.
                if (octet.isEmpty() || octet.length() > 3 || !isDigits(octet) || Integer.parseInt(octet) > 255) {
                    return false;
                }
                parts++;
                start = i + 1;
            }
        }
        return parts == 4;
    }

    private static boolean isIpv6(String v) {
        // 완전한 검증이 아니라 모양만 본다: 콜론 2개 이상, 16진수·콜론·점(IPv4 꼬리)만.
        int colons = 0;
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c == ':') {
                colons++;
            } else if (!(isDigit(c) || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F' || c == '.')) {
                return false;
            }
        }
        return colons >= 2 && v.length() <= 45;
    }

    private static boolean isMac(String v) {
        if (v.length() != 17) {
            return false;
        }
        char sep = v.charAt(2);
        if (sep != ':' && sep != '-') {
            return false;
        }
        for (int i = 0; i < 17; i++) {
            char c = v.charAt(i);
            boolean ok = i % 3 == 2 ? c == sep : isDigit(c) || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static boolean isDecimal(String v) {
        int dot = v.indexOf('.');
        if (dot <= 0 || dot != v.lastIndexOf('.') || dot == v.length() - 1) {
            return false;
        }
        String head = v.charAt(0) == '-' ? v.substring(1, dot) : v.substring(0, dot);
        return isDigits(head) && isDigits(v.substring(dot + 1));
    }

    private static boolean isClock(String v) {
        return (v.length() == 8 || v.length() > 9 && v.charAt(8) == '.')
                && v.charAt(2) == ':' && v.charAt(5) == ':'
                && isDigits(v.substring(0, 2)) && isDigits(v.substring(3, 5)) && isDigits(v.substring(6, 8));
    }

    private static boolean looksLikeDate(String v) {
        int month = Integer.parseInt(v.substring(4, 6));
        int day = Integer.parseInt(v.substring(6, 8));
        return (v.startsWith("19") || v.startsWith("20")) && month >= 1 && month <= 12 && day >= 1 && day <= 31;
    }

    private static boolean looksLikeDateTime(String v) {
        // 2025-10-24 15:30:12, 2025/10/24T15:30:12Z 같은 꼴: 앞 10자가 날짜, 그 뒤에 시각.
        return v.length() >= 16 && v.length() <= 40
                && isDigits(v.substring(0, 4)) && (v.charAt(4) == '-' || v.charAt(4) == '/')
                && isDigits(v.substring(5, 7)) && v.charAt(7) == v.charAt(4) && isDigits(v.substring(8, 10))
                && (v.charAt(10) == ' ' || v.charAt(10) == 'T') && v.charAt(13) == ':';
    }
}
