package dev.clipsplatform.data.ingest.parse;

import java.nio.charset.StandardCharsets;

/**
 * 원문 토막(바이트 구간) → 표준 타입 변환. 결과는 이 객체의 필드에 담는다 — 반환용 객체를 만들지 않으려는 것이다
 * (AGENTS.md §5.6). 변환에 실패하면 {@code false}를 돌려주고, 호출자가 원래 값을 raw.&lt;칸&gt;으로 보존한다.
 *
 * <p>규칙의 원천은 types.json과 기준 구현(schema/generator의 ReferenceMapper)이고, Go 구현
 * ({@code internal/parse/convert.go})과 같은 결과를 낸다. 입력은 적대적이다 — 길이를 먼저 보고, 오버플로를
 * 검사한다 (docs/coding-rules.md §3.1).
 *
 * <p>스레드 안전하지 않다. 파서마다 하나를 둔다.
 */
final class Convert {

    /** IP 문자열의 상한. IPv6 최대 표기(IPv4 꼬리 포함)가 45바이트다. */
    static final int MAX_IP_TEXT_BYTES = 45;

    /** 실수 문자열의 상한. Go 구현과 같다. */
    private static final int MAX_DOUBLE_TEXT_BYTES = 64;

    /** 10^0 ~ 10^22: double로 정확히 표현되는 10의 거듭제곱(Clinger 빠른 경로의 범위). */
    private static final double[] POW10 = {
        1e0, 1e1, 1e2, 1e3, 1e4, 1e5, 1e6, 1e7, 1e8, 1e9, 1e10, 1e11,
        1e12, 1e13, 1e14, 1e15, 1e16, 1e17, 1e18, 1e19, 1e20, 1e21, 1e22,
    };

    /** 정수·시각(µs) 결과. */
    long num;
    /** 실수 결과. */
    double dbl;
    /** IP 결과(네트워크 순서). 길이는 {@link #ipLen}. */
    final byte[] ip = new byte[16];
    int ipLen;
    /** 국가 코드 결과(대문자 두 글자). */
    byte country0;
    byte country1;

    /** 부호(+/-)가 붙을 수 있는 10진 정수. 공백·소수점·범위 초과는 실패다. 결과는 {@link #num}. */
    boolean parseInt64(byte[] b, int off, int len) {
        if (len == 0) {
            return false;
        }
        boolean neg = false;
        int i = off;
        int end = off + len;
        if (b[i] == '-') {
            neg = true;
            i++;
        } else if (b[i] == '+') {
            i++;
        }
        if (i == end) {
            return false;
        }
        // 음수 쪽 범위가 하나 더 넓으므로 음수로 누적한다(Long.MIN_VALUE를 읽을 수 있게).
        long n = 0;
        for (; i < end; i++) {
            int c = b[i];
            if (c < '0' || c > '9') {
                return false;
            }
            int d = c - '0';
            if (n < (Long.MIN_VALUE + d) / 10) {
                return false;
            }
            n = n * 10 - d;
        }
        if (!neg) {
            if (n == Long.MIN_VALUE) {
                return false;
            }
            n = -n;
        }
        num = n;
        return true;
    }

    /** int32 범위의 정수. 결과는 {@link #num}. */
    boolean parseInt32(byte[] b, int off, int len) {
        return parseInt64(b, off, len) && num >= Integer.MIN_VALUE && num <= Integer.MAX_VALUE;
    }

    /** ISO 3166-1 alpha-2 두 글자를 대문자로 읽는다. 결과는 {@link #country0}·{@link #country1}. */
    boolean parseCountry(byte[] b, int off, int len) {
        if (len != 2) {
            return false;
        }
        byte c0 = upperAscii(b[off]);
        byte c1 = upperAscii(b[off + 1]);
        if (c0 < 'A' || c0 > 'Z' || c1 < 'A' || c1 > 'Z') {
            return false;
        }
        country0 = c0;
        country1 = c1;
        return true;
    }

    static byte upperAscii(byte c) {
        return c >= 'a' && c <= 'z' ? (byte) (c - ('a' - 'A')) : c;
    }

    /** "1"/"0"/"true"/"false"(대소문자 무시). 결과는 {@link #num}(1 또는 0). */
    boolean parseBool(byte[] b, int off, int len) {
        if (len == 1 && (b[off] == '1' || b[off] == '0')) {
            num = b[off] == '1' ? 1 : 0;
            return true;
        }
        if (equalsIgnoreCaseAscii(b, off, len, "true")) {
            num = 1;
            return true;
        }
        if (equalsIgnoreCaseAscii(b, off, len, "false")) {
            num = 0;
            return true;
        }
        return false;
    }

    private static boolean equalsIgnoreCaseAscii(byte[] b, int off, int len, String s) {
        if (len != s.length()) {
            return false;
        }
        for (int i = 0; i < len; i++) {
            int c = b[off + i];
            if (c >= 'A' && c <= 'Z') {
                c += 'a' - 'A';
            }
            if (c != s.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 실수. 결과는 {@link #dbl}.
     *
     * <p>왜 직접 읽는가: {@code Double.parseDouble}은 {@code String}을 받아 이벤트마다 문자열을 만든다. 장비 로그의
     * 실수(지연 ms, 비율)는 거의 전부 짧은 10진 소수라서 Clinger 빠른 경로(가수 &lt; 2^53, 10의 지수 ≤ 22 — 두
     * 정확한 double의 곱·나눗셈 한 번이라 올바르게 반올림된다)로 할당 없이 정확히 읽는다. 그 밖(긴 가수, 큰 지수)은
     * 드물어서 표준 라이브러리에 맡긴다.
     *
     * <p>Go 구현({@code strconv.ParseFloat})과 다른 점: Go가 받는 "NaN"·"Inf"·16진 실수는 여기서 실패다. 문자는
     * 10진 숫자·부호·'.'·'e'/'E'만 받는다. 골든에는 영향이 없다(E1 결과 절).
     */
    boolean parseDouble(byte[] b, int off, int len) {
        if (len == 0 || len > MAX_DOUBLE_TEXT_BYTES) {
            return false;
        }
        int i = off;
        int end = off + len;
        boolean neg = false;
        if (b[i] == '-' || b[i] == '+') {
            neg = b[i] == '-';
            i++;
        }
        long mantissa = 0;
        int digits = 0;
        int scale = 0;
        boolean anyDigit = false;
        boolean dot = false;
        for (; i < end; i++) {
            int c = b[i];
            if (c >= '0' && c <= '9') {
                anyDigit = true;
                if (mantissa == 0 && c == '0') {
                    if (dot) {
                        scale--;
                    }
                    continue; // 앞자리 0은 유효 숫자가 아니다
                }
                if (digits < 19) {
                    mantissa = mantissa * 10 + (c - '0');
                    digits++;
                    if (dot) {
                        scale--;
                    }
                } else {
                    return slowDouble(b, off, len); // 유효 숫자 19자리 초과
                }
            } else if (c == '.' && !dot) {
                dot = true;
            } else {
                break;
            }
        }
        if (!anyDigit) {
            return false;
        }
        if (i < end) {
            if (b[i] != 'e' && b[i] != 'E') {
                return false;
            }
            i++;
            boolean expNeg = false;
            if (i < end && (b[i] == '-' || b[i] == '+')) {
                expNeg = b[i] == '-';
                i++;
            }
            if (i == end) {
                return false;
            }
            int exp = 0;
            for (; i < end; i++) {
                int c = b[i];
                if (c < '0' || c > '9') {
                    return false;
                }
                if (exp > 100_000) {
                    return slowDouble(b, off, len); // 결과는 0 또는 무한대다. 드물다
                }
                exp = exp * 10 + (c - '0');
            }
            scale += expNeg ? -exp : exp;
        }
        if (mantissa == 0) {
            dbl = neg ? -0.0 : 0.0;
            return true;
        }
        if (mantissa < (1L << 53) && scale >= -22 && scale <= 22) {
            double v = (double) mantissa;
            v = scale < 0 ? v / POW10[-scale] : v * POW10[scale];
            dbl = neg ? -v : v;
            return true;
        }
        return slowDouble(b, off, len);
    }

    /** 문법은 이미 검사했다. 표준 라이브러리로 정확히 반올림한다(할당하지만 드물다). */
    private boolean slowDouble(byte[] b, int off, int len) {
        for (int i = off; i < off + len; i++) {
            int c = b[i];
            if (!(c >= '0' && c <= '9' || c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-')) {
                return false;
            }
        }
        try {
            double v = Double.parseDouble(new String(b, off, len, StandardCharsets.US_ASCII));
            if (Double.isInfinite(v)) {
                return false; // Go ParseFloat은 범위 초과를 오류로 본다
            }
            dbl = v;
            return true;
        } catch (NumberFormatException e) {
            return false; // 문법 오류는 변환 실패다. 호출자가 원래 값을 raw로 보존한다
        }
    }

    /**
     * 숫자 주소만 받는다. 이름 조회를 하지 않는다(적대적 입력으로 DNS를 때리지 않는다 — 그래서
     * {@code InetAddress}를 쓰지 않는다). IPv4는 4바이트, IPv6은 16바이트이고, IPv4-mapped IPv6은 4바이트로
     * 내린다(기준 구현과 같다). 결과는 {@link #ip}·{@link #ipLen}.
     */
    boolean parseIp(byte[] b, int off, int len) {
        if (len == 0 || len > MAX_IP_TEXT_BYTES) {
            return false;
        }
        if (parseIpv4(b, off, len, ip, 0)) {
            ipLen = 4;
            return true;
        }
        if (!parseIpv6(b, off, len)) {
            return false;
        }
        boolean mapped = true;
        for (int i = 0; i < 10; i++) {
            if (ip[i] != 0) {
                mapped = false;
                break;
            }
        }
        if (mapped && ip[10] == (byte) 0xff && ip[11] == (byte) 0xff) {
            System.arraycopy(ip, 12, ip, 0, 4);
            ipLen = 4;
        } else {
            ipLen = 16;
        }
        return true;
    }

    /**
     * 점 네 개로 가른 10진수 표기만 받는다. 앞자리 0(8진수로 읽힐 수 있는 꼴)은 거절한다 — 같은 문자열을 소비자마다
     * 다르게 해석하는 일을 막는다.
     */
    static boolean parseIpv4(byte[] b, int off, int len, byte[] out, int outOff) {
        int part = 0;
        int digits = 0;
        int val = 0;
        for (int i = 0; i <= len; i++) {
            if (i == len || b[off + i] == '.') {
                if (digits == 0 || part > 3) {
                    return false;
                }
                out[outOff + part] = (byte) val;
                part++;
                digits = 0;
                val = 0;
                continue;
            }
            int c = b[off + i];
            if (c < '0' || c > '9') {
                return false;
            }
            if (digits > 0 && val == 0) {
                return false;
            }
            val = val * 10 + (c - '0');
            digits++;
            if (val > 255) {
                return false;
            }
        }
        return part == 4;
    }

    /**
     * RFC 4291 §2.2 텍스트 표기: 16진 1~4자리 묶음 8개, '::' 한 번, 끝에 점 네 개 IPv4. 영역(%zone)은 받지 않는다
     * (Go 구현이 zone 있는 주소를 거절하는 것과 같다).
     */
    private boolean parseIpv6(byte[] b, int off, int len) {
        int end = off + len;
        int i = off;
        int groups = 0; // 쓴 16비트 묶음 수
        int ellipsis = -1; // '::' 자리(묶음 번호)
        if (len >= 2 && b[i] == ':' && b[i + 1] == ':') {
            ellipsis = 0;
            i += 2;
            if (i == end) {
                java.util.Arrays.fill(ip, (byte) 0);
                return true;
            }
        } else if (b[i] == ':') {
            return false;
        }
        while (i < end) {
            if (groups == 8) {
                return false;
            }
            int start = i;
            int v = 0;
            while (i < end && i - start < 5) {
                int h = hexValue(b[i]);
                if (h < 0) {
                    break;
                }
                v = (v << 4) | h;
                i++;
            }
            int n = i - start;
            if (n == 0 || n > 4) {
                return false;
            }
            if (i < end && b[i] == '.') {
                // IPv4 꼬리: 마지막 32비트. 이 묶음의 시작부터 다시 읽는다.
                if (groups > 6 || (ellipsis < 0 && groups != 6)) {
                    return false;
                }
                if (!parseIpv4(b, start, end - start, ip, groups * 2)) {
                    return false;
                }
                groups += 2;
                i = end;
                break;
            }
            ip[groups * 2] = (byte) (v >>> 8);
            ip[groups * 2 + 1] = (byte) v;
            groups++;
            if (i == end) {
                break;
            }
            if (b[i] != ':') {
                return false;
            }
            i++;
            if (i < end && b[i] == ':') {
                if (ellipsis >= 0) {
                    return false; // '::'는 한 번만
                }
                ellipsis = groups;
                i++;
                if (i == end) {
                    break;
                }
            } else if (i == end) {
                return false; // 끝이 ':' 하나
            }
        }
        if (ellipsis < 0) {
            return groups == 8;
        }
        if (groups == 8) {
            return false; // '::'가 0개 묶음을 줄일 수는 없다
        }
        int tail = groups - ellipsis;
        int shift = 8 - groups;
        System.arraycopy(ip, ellipsis * 2, ip, (ellipsis + shift) * 2, tail * 2);
        java.util.Arrays.fill(ip, ellipsis * 2, (ellipsis + shift) * 2, (byte) 0);
        return true;
    }

    private static int hexValue(byte c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        return -1;
    }

    /**
     * 형식에 따라 시각을 epoch 마이크로초(UTC)로 바꾼다. 결과는 {@link #num}. yyyymmdd_hhmmss는 칸이 둘 필요해서
     * 여기서 다루지 않는다(매핑의 time 변환만 {@link #parseYmdHms}를 쓴다).
     */
    boolean convertTime(byte[] b, int off, int len, int format) {
        return switch (format) {
            case Catalog.TF_EPOCH_S -> epochMul(b, off, len, 1_000_000L);
            case Catalog.TF_EPOCH_MS -> epochMul(b, off, len, 1_000L);
            case Catalog.TF_BASIC_ISO_MS -> parseBasicIsoMs(b, off, len);
            default -> false;
        };
    }

    private boolean epochMul(byte[] b, int off, int len, long mul) {
        if (!parseInt64(b, off, len) || num > Long.MAX_VALUE / mul || num < Long.MIN_VALUE / mul) {
            return false;
        }
        num *= mul;
        return true;
    }

    /** 'YYYYMMDDThhmmss.SSS'. 소수부는 밀리초 정수로 읽는다(기준 구현과 같다. ".5"는 5밀리초다). */
    private boolean parseBasicIsoMs(byte[] b, int off, int len) {
        if (len < 15) {
            return false;
        }
        int year = fixedInt(b, off, 4);
        int month = fixedInt(b, off + 4, 2);
        int day = fixedInt(b, off + 6, 2);
        int hour = fixedInt(b, off + 9, 2);
        int minute = fixedInt(b, off + 11, 2);
        int sec = fixedInt(b, off + 13, 2);
        if (year < 0 || month < 0 || day < 0 || hour < 0 || minute < 0 || sec < 0) {
            return false;
        }
        if (!civilMicros(year, month, day, hour, minute, sec)) {
            return false;
        }
        if (len > 16 && b[off + 15] == '.') {
            return addMillis(b, off + 16, len - 16);
        }
        return true;
    }

    /**
     * 'YYYYMMDD' 칸과 'HH:MM[:SS[.f]]' 칸(+ 선택 밀리초 칸)을 합친다. 결과는 {@link #num}.
     *
     * @param millisLen 밀리초 칸이 없으면 -1
     */
    boolean parseYmdHms(byte[] date, int dOff, int dLen, byte[] clock, int cOff, int cLen,
                        byte[] millis, int mOff, int millisLen) {
        if (dLen < 8) {
            return false;
        }
        int year = fixedInt(date, dOff, 4);
        int month = fixedInt(date, dOff + 4, 2);
        int day = fixedInt(date, dOff + 6, 2);
        if (year < 0 || month < 0 || day < 0) {
            return false;
        }
        // parseClock: ISO 지역 시각 'HH:MM', 'HH:MM:SS', 'HH:MM:SS.f{1,9}'. 소수 초는 형식만 검사하고 버린다 —
        // 기준 구현이 초 단위로 맞추고 밀리초는 별도 칸에서 더하기 때문이다.
        if (cLen < 5 || clock[cOff + 2] != ':') {
            return false;
        }
        int hour = fixedInt(clock, cOff, 2);
        int minute = fixedInt(clock, cOff + 3, 2);
        if (hour < 0 || minute < 0) {
            return false;
        }
        int sec = 0;
        if (cLen != 5) {
            if (cLen < 8 || clock[cOff + 5] != ':') {
                return false;
            }
            sec = fixedInt(clock, cOff + 6, 2);
            if (sec < 0) {
                return false;
            }
            if (cLen > 8) {
                int fracLen = cLen - 9;
                if (clock[cOff + 8] != '.' || fracLen <= 0 || fracLen > 9 || fixedInt(clock, cOff + 9, fracLen) < 0) {
                    return false;
                }
            }
        }
        if (!civilMicros(year, month, day, hour, minute, sec)) {
            return false;
        }
        if (millisLen >= 0) {
            return addMillis(millis, mOff, millisLen);
        }
        return true;
    }

    /** 고정 자리 10진수. 부호를 받지 않는다. 실패하면 -1(값은 음수가 될 수 없다). */
    private static int fixedInt(byte[] b, int off, int len) {
        if (len <= 0) {
            return -1;
        }
        int n = 0;
        for (int i = off; i < off + len; i++) {
            int c = b[i];
            if (c < '0' || c > '9') {
                return -1;
            }
            n = n * 10 + (c - '0');
        }
        return n;
    }

    /**
     * UTC 달력 시각을 epoch 마이크로초로 바꾼다. 없는 날짜(2월 30일, 월 99 등)는 실패다 — 다음 달로 넘기지 않는다
     * (D1 중 결정 ③: 범위를 벗어난 날짜는 변환 실패). 결과는 {@link #num}.
     */
    private boolean civilMicros(int year, int month, int day, int hour, int minute, int sec) {
        if (month < 1 || month > 12 || day < 1 || day > daysIn(year, month)
                || hour > 23 || minute > 59 || sec > 59) {
            return false;
        }
        // Howard Hinnant의 days_from_civil. 그레고리력 전체에서 정확하고 분기가 적다(Go 구현과 같은 식).
        long y = year;
        if (month <= 2) {
            y--;
        }
        long era = Math.floorDiv(y, 400);
        long yoe = y - era * 400;
        long mp = (month + 9) % 12;
        long doy = (153 * mp + 2) / 5 + day - 1;
        long doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
        long days = era * 146097 + doe - 719468;
        long secs = days * 86400 + hour * 3600L + minute * 60L + sec;
        num = secs * 1_000_000L;
        return true;
    }

    private static int daysIn(int year, int month) {
        return switch (month) {
            case 2 -> (year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)) ? 29 : 28;
            case 4, 6, 9, 11 -> 30;
            default -> 31;
        };
    }

    /** 밀리초 정수 토막을 마이크로초로 바꿔 {@link #num}에 더한다. 넘치면 실패다. */
    private boolean addMillis(byte[] b, int off, int len) {
        long us = num;
        if (!parseInt64(b, off, len) || num > Long.MAX_VALUE / 1000 || num < Long.MIN_VALUE / 1000) {
            return false;
        }
        long delta = num * 1000;
        if ((delta > 0 && us > Long.MAX_VALUE - delta) || (delta < 0 && us < Long.MIN_VALUE - delta)) {
            return false;
        }
        num = us + delta;
        return true;
    }
}
