package dev.clipsplatform.data.alerting;

// 계약의 기간 표기(alert-rule.schema.json Duration, `^[1-9][0-9]{0,3}[smhd]$`: 15m, 1h).

import java.time.Duration;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 기간 읽기. 상태가 없다. */
final class Durations {

    static final Pattern PATTERN = Pattern.compile("^([1-9][0-9]{0,3})([smhd])$");

    /** 억제 창 기본값(AL-D6). */
    static final String DEFAULT_SUPPRESS = "15m";

    /** 실시간 룰이 될 수 있는 창의 상한(alerting.md §4.1 "창 ≤ 15분"). */
    static final Duration REALTIME_MAX_WINDOW = Duration.ofMinutes(15);

    /** 주기 룰 평가 간격의 하한·기본값(alerting.yaml "주기 룰 실행", alerting.md §4.2.4 #6). */
    static final Duration MIN_EVALUATE_EVERY = Duration.ofSeconds(10);
    static final String DEFAULT_EVALUATE_EVERY = "10s";

    private Durations() {
    }

    static Optional<Duration> parse(String text) {
        Matcher matcher = PATTERN.matcher(text);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        long amount = Long.parseLong(matcher.group(1));
        return Optional.of(switch (matcher.group(2)) {
            case "s" -> Duration.ofSeconds(amount);
            case "m" -> Duration.ofMinutes(amount);
            case "h" -> Duration.ofHours(amount);
            default -> Duration.ofDays(amount);
        });
    }

    /** 이미 검증한 값. 틀리면 프로그래머 실수다. */
    static Duration of(String text) {
        return parse(text).orElseThrow(() -> new IllegalArgumentException("기간 표기가 아니다: " + text));
    }
}
