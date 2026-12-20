package dev.clipsplatform.data.journal;

import java.time.Duration;
import java.util.Map;

/**
 * {@code data.journal.*} 설정 값 해석. Go {@code settings.go}의 {@code optBytes}·{@code optDuration}·
 * {@code optFloat}와 <b>같은 문법</b>을 받는다 — 같은 설정 파일을 두 writer가 같게 읽어야 한다.
 *
 * <p>설정은 신뢰할 수 있는 입력이지만 오버플로는 검사한다. {@code 9999999999GiB}가 음수로 둘러싸여
 * 사전 할당에 들어가면 진단하기 어려운 고장이 된다.
 */
final class SettingValues {

    private SettingValues() {}

    /** 긴 접미어가 먼저 와야 {@code MiB}가 {@code B}로 잘리지 않는다. Go {@code byteUnits}와 같은 순서. */
    private static final String[] BYTE_SUFFIXES = {"KiB", "MiB", "GiB", "TiB", "KB", "MB", "GB", "TB", "B"};

    private static final long[] BYTE_FACTORS = {
        1L << 10, 1L << 20, 1L << 30, 1L << 40, 1_000L, 1_000_000L, 1_000_000_000L, 1_000_000_000_000L, 1L
    };

    /** 바이트 값. 키가 없거나 비면 0(= 기본값). */
    static long bytes(Map<String, String> settings, String key) {
        String raw = value(settings, key);
        if (raw == null) {
            return 0;
        }
        String num = raw;
        long factor = 1;
        for (int i = 0; i < BYTE_SUFFIXES.length; i++) {
            if (raw.endsWith(BYTE_SUFFIXES[i])) {
                num = raw.substring(0, raw.length() - BYTE_SUFFIXES[i].length()).strip();
                factor = BYTE_FACTORS[i];
                break;
            }
        }
        long n;
        try {
            n = parseGoInt(num);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "journal: %s=%s 바이트 해석 실패".formatted(key, WriterConfig.quote(raw)), e);
        }
        if (n < 0) {
            throw new IllegalArgumentException("journal: %s=%s는 음수일 수 없다".formatted(key, WriterConfig.quote(raw)));
        }
        if (factor != 1 && n > (1L << 62) / factor) {
            throw new IllegalArgumentException("journal: %s=%s가 너무 크다".formatted(key, WriterConfig.quote(raw)));
        }
        return n * factor;
    }

    /** Go {@code strconv.ParseInt(s, 10, 64)}: 부호 하나와 10진 숫자만. 공백·밑줄은 안 된다. */
    private static long parseGoInt(String s) {
        if (s.isEmpty()) {
            throw new NumberFormatException("빈 값");
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean sign = i == 0 && (c == '+' || c == '-') && s.length() > 1;
            if (!sign && (c < '0' || c > '9')) {
                throw new NumberFormatException("숫자가 아니다");
            }
        }
        return Long.parseLong(s);
    }

    /** 실수 값. 키가 없거나 비면 0(= 기본값). */
    static double ratio(Map<String, String> settings, String key) {
        String raw = value(settings, key);
        if (raw == null) {
            return 0;
        }
        try {
            return Double.parseDouble(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "journal: %s=%s 실수 해석 실패".formatted(key, WriterConfig.quote(raw)), e);
        }
    }

    /** 기간 값(Go 기간 문자열). 키가 없거나 비면 {@code null}(= 기본값). */
    static Duration duration(Map<String, String> settings, String key) {
        String raw = value(settings, key);
        if (raw == null) {
            return null;
        }
        Duration d;
        try {
            d = parseGoDuration(raw);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "journal: %s=%s 기간 해석 실패".formatted(key, WriterConfig.quote(raw)), e);
        }
        if (d.isNegative()) {
            throw new IllegalArgumentException("journal: %s=%s는 음수일 수 없다".formatted(key, WriterConfig.quote(raw)));
        }
        return d;
    }

    private static String value(Map<String, String> settings, String key) {
        String v = settings.get(key);
        if (v == null) {
            return null;
        }
        v = v.strip();
        return v.isEmpty() ? null : v;
    }

    /**
     * Go {@code time.ParseDuration}의 문법: {@code [-+]?([0-9]*(\.[0-9]*)?[a-z]+)+}, 단위는
     * {@code ns us µs μs ms s m h}. {@code "0"}은 단위 없이 허용한다. 정규식을 쓰지 않고 손으로 읽는다.
     */
    static Duration parseGoDuration(String s) {
        int i = 0;
        boolean negative = false;
        if (i < s.length() && (s.charAt(i) == '-' || s.charAt(i) == '+')) {
            negative = s.charAt(i) == '-';
            i++;
        }
        if (s.substring(i).equals("0")) {
            return Duration.ZERO;
        }
        if (i == s.length()) {
            throw new IllegalArgumentException("빈 기간");
        }
        long totalNanos = 0;
        while (i < s.length()) {
            int start = i;
            long whole = 0;
            while (i < s.length() && Character.isDigit(s.charAt(i)) && s.charAt(i) < 0x80) {
                whole = Math.addExact(Math.multiplyExact(whole, 10), s.charAt(i) - '0');
                i++;
            }
            boolean hasWhole = i > start;
            long fracDigits = 0;
            long fracScale = 1;
            boolean hasFrac = false;
            if (i < s.length() && s.charAt(i) == '.') {
                i++;
                int fracStart = i;
                while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
                    // 18자리 넘는 소수는 정밀도에 기여하지 못한다. 잘라 넘친 값을 막는다.
                    if (fracScale < 1_000_000_000_000_000_000L) {
                        fracDigits = fracDigits * 10 + (s.charAt(i) - '0');
                        fracScale *= 10;
                    }
                    i++;
                }
                hasFrac = i > fracStart;
            }
            if (!hasWhole && !hasFrac) {
                throw new IllegalArgumentException("숫자가 없다");
            }
            int unitStart = i;
            while (i < s.length() && s.charAt(i) != '.' && !(s.charAt(i) >= '0' && s.charAt(i) <= '9')) {
                i++;
            }
            long unit = switch (s.substring(unitStart, i)) {
                case "ns" -> 1L;
                case "us", "µs", "μs" -> 1_000L;
                case "ms" -> 1_000_000L;
                case "s" -> 1_000_000_000L;
                case "m" -> 60_000_000_000L;
                case "h" -> 3_600_000_000_000L;
                case "" -> throw new IllegalArgumentException("단위가 없다");
                default -> throw new IllegalArgumentException("모르는 단위");
            };
            long part = Math.multiplyExact(whole, unit);
            if (hasFrac) {
                part = Math.addExact(part, (long) ((double) fracDigits * unit / fracScale));
            }
            totalNanos = Math.addExact(totalNanos, part);
        }
        return Duration.ofNanos(negative ? -totalNanos : totalNanos);
    }
}
