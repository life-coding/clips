package dev.clipsplatform.data.query.ir;

import java.time.Duration;

/**
 * 시계열 간격. {@code <양수><단위>} 형식이고 단위는 s·m·h·d다.
 *
 * @param amount 양수
 * @param unit 단위 문자
 */
public record Interval(int amount, char unit) {

    public Interval {
        if (amount < 1 || amount > 99_999) {
            throw new IllegalArgumentException("간격의 수는 1~99999다: " + amount);
        }
        if ("smhd".indexOf(unit) < 0) {
            throw new IllegalArgumentException("간격의 단위는 s·m·h·d다: " + unit);
        }
    }

    /** {@code "5m"} 같은 표기를 읽는다. */
    public static Interval parse(String text) {
        if (text.length() < 2) {
            throw new IllegalArgumentException("간격 표기가 아니다: " + text);
        }
        char unit = text.charAt(text.length() - 1);
        String amount = text.substring(0, text.length() - 1);
        if (amount.charAt(0) == '0') {
            throw new IllegalArgumentException("간격의 수는 0으로 시작할 수 없다: " + text);
        }
        for (int i = 0; i < amount.length(); i++) {
            if (!Character.isDigit(amount.charAt(i))) {
                throw new IllegalArgumentException("간격 표기가 아니다: " + text);
            }
        }
        return new Interval(Integer.parseInt(amount), unit);
    }

    public String wireName() {
        return amount + String.valueOf(unit);
    }

    public Duration duration() {
        return switch (unit) {
            case 's' -> Duration.ofSeconds(amount);
            case 'm' -> Duration.ofMinutes(amount);
            case 'h' -> Duration.ofHours(amount);
            case 'd' -> Duration.ofDays(amount);
            default -> throw new IllegalStateException("단위: " + unit);
        };
    }

    /** 버킷 경계를 내릴 때 쓰는 마이크로초 길이. */
    public long micros() {
        return duration().toSeconds() * 1_000_000L;
    }
}
