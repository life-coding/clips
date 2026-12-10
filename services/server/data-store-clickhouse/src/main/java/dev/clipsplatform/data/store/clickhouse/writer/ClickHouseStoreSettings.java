package dev.clipsplatform.data.store.clickhouse.writer;

import dev.clipsplatform.data.store.ConsumerRunnerConfig;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * store-clickhouse 설정과 그 키(W3, {@code data.store.*}).
 *
 * <table>
 *   <caption>키와 기본값</caption>
 *   <tr><th>키</th><th>기본값</th><th>뜻</th></tr>
 *   <tr><td>{@code data.store.clickhouse.url}</td><td>{@code http://127.0.0.1:8123}</td><td>HTTP 인터페이스</td></tr>
 *   <tr><td>{@code data.store.clickhouse.database}</td><td>(필수)</td><td>DB 이름</td></tr>
 *   <tr><td>{@code data.store.clickhouse.user}</td><td>{@code default}</td><td>계정</td></tr>
 *   <tr><td>{@code data.store.clickhouse.password}</td><td>빈 값</td><td>비밀번호. 로그·toString에 나오지 않는다</td></tr>
 *   <tr><td>{@code data.store.clickhouse.connect-timeout}</td><td>5s</td><td>연결 상한</td></tr>
 *   <tr><td>{@code data.store.clickhouse.request-timeout}</td><td>60s</td><td>요청 하나(insert 한 번)의 상한</td></tr>
 *   <tr><td>{@code data.store.clickhouse.max-batch-records}</td><td>10000</td><td>배치 하나의 최대 레코드</td></tr>
 *   <tr><td>{@code data.store.clickhouse.max-future-skew}</td><td>1d</td><td>event_time이 recv_time보다 이만큼 넘게 앞서면 거절</td></tr>
 *   <tr><td>{@code data.store.clickhouse.retry-after}</td><td>1s</td><td>RETRY 때 런너에 알릴 대기 시간</td></tr>
 *   <tr><td>{@code data.store.clickhouse.apply-ddl}</td><td>false</td><td>연결을 만들 때 이 빌드의 {@code create.sql}(모두 {@code IF NOT EXISTS})을
 *   돌린다 — 스키마에 카테고리·칸이 더해진 빌드로 바꿔도 테이블이 따라온다. 있는 테이블의 정의는 바꾸지 않는다</td></tr>
 *   <tr><td>{@code data.store.runner.max-retries}</td><td>20</td><td>같은 배치 재시도 상한. 넘으면 런너가 멈춘다</td></tr>
 *   <tr><td>{@code data.store.runner.retry-backoff-initial}</td><td>100ms</td><td>지수 백오프 시작</td></tr>
 *   <tr><td>{@code data.store.runner.retry-backoff-max}</td><td>30s</td><td>지수 백오프 상한</td></tr>
 *   <tr><td>{@code data.store.runner.max-batch-wait}</td><td>1s</td><td>배치를 채우는 최대 대기</td></tr>
 *   <tr><td>{@code data.store.runner.flush-interval}</td><td>1s</td><td>flush 주기</td></tr>
 *   <tr><td>{@code data.store.runner.commit-interval}</td><td>5s</td><td>offset 커밋 주기(멱등 구현)</td></tr>
 *   <tr><td>{@code data.store.runner.retention-interval}</td><td>1m</td><td>applyRetention 주기</td></tr>
 * </table>
 *
 * <p>재시도 값은 C3 런너의 기본값(R6)을 그대로 받았다: 20회 × 100ms→30s 두 배씩, 합쳐 약 8분. ClickHouse 재시작·
 * 병합 지연(TOO_MANY_PARTS)이 보통 수십 초 안에 풀리고, 그보다 길면 운영자가 봐야 하는 장애다.
 * 기간은 {@code 100ms}·{@code 30s}·{@code 5m}·{@code 1h}·{@code 1d} 꼴로 적는다.
 *
 * @param maxFutureSkew 장비 시계가 틀려 먼 미래 시각을 보내면 파티션이 마구 생긴다. 그 레코드만 거절한다.
 *                      기준은 recv_time이다 — 재시도해도 같은 결정이 나와야 insert 토큰이 같아진다
 */
public record ClickHouseStoreSettings(
        String url,
        String database,
        String user,
        String password,
        Duration connectTimeout,
        Duration requestTimeout,
        int maxBatchRecords,
        Duration maxFutureSkew,
        Duration retryAfter,
        boolean applyDdl) {

    /** 설정 키 접두어. */
    public static final String PREFIX = "data.store.clickhouse.";
    /** 런너 설정 키 접두어. */
    public static final String RUNNER_PREFIX = "data.store.runner.";

    private static final Set<String> KEYS = Set.of("url", "database", "user", "password", "connect-timeout",
            "request-timeout", "max-batch-records", "max-future-skew", "retry-after", "apply-ddl");
    private static final Set<String> RUNNER_KEYS = Set.of("max-retries", "retry-backoff-initial",
            "retry-backoff-max", "max-batch-wait", "flush-interval", "commit-interval", "retention-interval");

    public ClickHouseStoreSettings {
        Objects.requireNonNull(url, "url");
        Objects.requireNonNull(database, "database");
        Objects.requireNonNull(user, "user");
        Objects.requireNonNull(password, "password");
        if (!database.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")) {
            throw new IllegalArgumentException(PREFIX + "database: 이름 꼴이 아니다");
        }
        if (maxBatchRecords < 1 || maxBatchRecords > 1_000_000) {
            throw new IllegalArgumentException(PREFIX + "max-batch-records: 1~1000000 밖이다: " + maxBatchRecords);
        }
    }

    /**
     * 키-값에서 읽는다. {@code data.store.} 밑의 모르는 키는 거절한다(오타가 조용히 기본값이 되지 않게).
     *
     * @throws IllegalArgumentException 필수 키가 없거나, 모르는 키가 있거나, 값 꼴이 틀렸다
     */
    public static ClickHouseStoreSettings from(Map<String, String> properties) {
        rejectUnknown(properties);
        String database = properties.get(PREFIX + "database");
        if (database == null) {
            throw new IllegalArgumentException("키가 없다: " + PREFIX + "database");
        }
        return new ClickHouseStoreSettings(
                properties.getOrDefault(PREFIX + "url", "http://127.0.0.1:8123"),
                database,
                properties.getOrDefault(PREFIX + "user", "default"),
                properties.getOrDefault(PREFIX + "password", ""),
                duration(properties, PREFIX + "connect-timeout", Duration.ofSeconds(5)),
                duration(properties, PREFIX + "request-timeout", Duration.ofSeconds(60)),
                integer(properties, PREFIX + "max-batch-records", 10_000),
                duration(properties, PREFIX + "max-future-skew", Duration.ofDays(1)),
                duration(properties, PREFIX + "retry-after", Duration.ofSeconds(1)),
                bool(properties, PREFIX + "apply-ddl"));
    }

    /** 런너 설정({@code data.store.runner.*}). 없는 키는 C3 기본값이다. */
    public static ConsumerRunnerConfig runnerConfig(Map<String, String> properties) {
        rejectUnknown(properties);
        ConsumerRunnerConfig defaults = ConsumerRunnerConfig.defaults();
        return ConsumerRunnerConfig.builder()
                .maxRetries(integer(properties, RUNNER_PREFIX + "max-retries", defaults.maxRetries()))
                .retryBackoffInitial(duration(properties, RUNNER_PREFIX + "retry-backoff-initial",
                        defaults.retryBackoffInitial()))
                .retryBackoffMax(duration(properties, RUNNER_PREFIX + "retry-backoff-max", defaults.retryBackoffMax()))
                .maxBatchWait(duration(properties, RUNNER_PREFIX + "max-batch-wait", defaults.maxBatchWait()))
                .flushInterval(duration(properties, RUNNER_PREFIX + "flush-interval", defaults.flushInterval()))
                .commitInterval(duration(properties, RUNNER_PREFIX + "commit-interval", defaults.commitInterval()))
                .retentionInterval(duration(properties, RUNNER_PREFIX + "retention-interval",
                        defaults.retentionInterval()))
                .build();
    }

    @Override
    public String toString() {
        // 비밀번호를 찍지 않는다 (docs/coding-rules.md §3.4).
        return "ClickHouseStoreSettings[url=" + url + ", database=" + database + ", user=" + user
                + ", password=***, connectTimeout=" + connectTimeout + ", requestTimeout=" + requestTimeout
                + ", maxBatchRecords=" + maxBatchRecords + ", maxFutureSkew=" + maxFutureSkew
                + ", retryAfter=" + retryAfter + ", applyDdl=" + applyDdl + "]";
    }

    private static void rejectUnknown(Map<String, String> properties) {
        Set<String> unknown = new TreeSet<>();
        for (String key : properties.keySet()) {
            if (key.startsWith(PREFIX) && !KEYS.contains(key.substring(PREFIX.length()))) {
                unknown.add(key);
            } else if (key.startsWith(RUNNER_PREFIX) && !RUNNER_KEYS.contains(key.substring(RUNNER_PREFIX.length()))) {
                unknown.add(key);
            }
        }
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException("모르는 설정 키: " + unknown);
        }
    }

    private static boolean bool(Map<String, String> properties, String key) {
        String raw = properties.get(key);
        if (raw == null) {
            return false;
        }
        return switch (raw.strip()) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException(key + ": true 또는 false여야 한다: " + raw);
        };
    }

    private static int integer(Map<String, String> properties, String key, int fallback) {
        String raw = properties.get(key);
        if (raw == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.strip());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + ": 정수가 아니다: " + raw, e);
        }
    }

    /** {@code 100ms}·{@code 30s}·{@code 5m}·{@code 1h}·{@code 1d}. */
    static Duration duration(Map<String, String> properties, String key, Duration fallback) {
        String raw = properties.get(key);
        if (raw == null) {
            return fallback;
        }
        String text = raw.strip();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d{1,9})(ms|s|m|h|d)").matcher(text);
        if (!m.matches()) {
            throw new IllegalArgumentException(key + ": 기간 꼴(<숫자><ms|s|m|h|d>)이 아니다: " + raw);
        }
        long n = Long.parseLong(m.group(1));
        Duration value = switch (m.group(2)) {
            case "ms" -> Duration.ofMillis(n);
            case "s" -> Duration.ofSeconds(n);
            case "m" -> Duration.ofMinutes(n);
            case "h" -> Duration.ofHours(n);
            default -> Duration.ofDays(n);
        };
        if (value.isZero()) {
            throw new IllegalArgumentException(key + ": 0일 수 없다");
        }
        return value;
    }
}
