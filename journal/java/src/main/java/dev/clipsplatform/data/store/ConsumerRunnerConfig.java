// 소비자 런너 설정과 기본값. Go 쪽 journal/go/store/config.go와 같은 값이다.
//
// 구체값과 설정 키(data.store.*)는 F 흐름이 정한다(store-writer.md §9 W3). 여기서는 기본값만 둔다.
package dev.clipsplatform.data.store;

import java.time.Clock;
import java.time.Duration;

/**
 * {@link ConsumerRunner} 하나의 설정.
 *
 * @param maxBatchRecords 배치 하나의 최대 레코드 수(건너뛴 것은 세지 않는다). {@link
 *     StoreWriterInfo#maxBatchRecords()}보다 크면 그쪽으로 줄인다
 * @param maxBatchBytes 배치 하나가 잡는 메모리 상한: 레코드 바이트 + 레코드당 색인
 *     ({@code BatchBuffer.RECORD_INDEX_BYTES}). 레코드 하나가 이보다 크면 혼자 한 배치가 된다
 * @param maxBatchWait 배치를 모으는 최대 시간
 * @param flushInterval write 뒤 flush를 부르는 주기
 * @param commitInterval <b>멱등 구현</b>의 커밋 주기. 비멱등 구현은 지속 위치가 나아갈 때마다 커밋한다
 *     (store-writer.md §4.3)
 * @param retryBackoffInitial RETRY·예외 뒤 처음 기다리는 시간. 두 배씩 늘어난다
 * @param retryBackoffMax 기다리는 시간의 상한. {@code retryAfterMillis}도 이 값을 넘지 않는다
 * @param maxRetries 같은 호출을 다시 주는 최대 횟수. 넘으면 런너가 멈춘다
 * @param retentionInterval {@code applyRetention} 주기
 * @param clock 시계. lag 계산과 주기 판정에 쓴다. 테스트가 고정할 수 있게 주입한다
 */
public record ConsumerRunnerConfig(
        int maxBatchRecords,
        int maxBatchBytes,
        Duration maxBatchWait,
        Duration flushInterval,
        Duration commitInterval,
        Duration retryBackoffInitial,
        Duration retryBackoffMax,
        int maxRetries,
        Duration retentionInterval,
        Clock clock) {

    /** 배치 하나의 최대 레코드 수. docs/architecture.md §4.3의 "1~2초 또는 N행"에서 N의 시작값이다. */
    public static final int DEFAULT_MAX_BATCH_RECORDS = 10_000;

    /**
     * 배치 하나의 바이트 상한. 레코드 하나가 최대 1MiB(segment-format.md §7)이므로 행 수만으로는
     * 메모리가 10GiB까지 갈 수 있다 — 자원 고갈 상한이다 (docs/coding-rules.md §3.1).
     *
     * <p>배치는 필드를 미리 풀어 두지 않으므로(C6) 이 값이 배치가 붙잡는 힙을 실제로 묶는다. 필드 98개짜리
     * traffic 레코드(약 1.8KB) 1만 건이 약 18MB라 기본 {@link #DEFAULT_MAX_BATCH_RECORDS}가 먼저 걸린다.
     */
    public static final int DEFAULT_MAX_BATCH_BYTES = 32 << 20;

    /** 배치를 모으는 최대 시간 (docs/architecture.md §4.3 "1~2초"). */
    public static final Duration DEFAULT_MAX_BATCH_WAIT = Duration.ofSeconds(1);

    /** flush 주기. 배치 주기와 같게 둔다 (store-writer.md §2 "런너는 배치 주기마다 부른다"). */
    public static final Duration DEFAULT_FLUSH_INTERVAL = Duration.ofSeconds(1);

    /** 멱등 구현의 커밋 주기. 커밋은 임시 파일 + sync + rename이라 배치마다 하지 않는다. */
    public static final Duration DEFAULT_COMMIT_INTERVAL = Duration.ofSeconds(5);

    /** 재시도 백오프의 처음. */
    public static final Duration DEFAULT_RETRY_BACKOFF_INITIAL = Duration.ofMillis(100);

    /** 재시도 백오프의 상한. */
    public static final Duration DEFAULT_RETRY_BACKOFF_MAX = Duration.ofSeconds(30);

    /**
     * 재시도 상한. 백오프 상한과 합쳐 약 8분이다 — 저장소의 짧은 재시작은 견디고, 그 이상은 운영자가
     * 알아야 한다(store는 필수 소비자라 Journal이 쌓인다, streams.md §3.2).
     */
    public static final int DEFAULT_MAX_RETRIES = 20;

    /** 보관 호출 주기 (store-writer.md §2 "기본 1분"). */
    public static final Duration DEFAULT_RETENTION_INTERVAL = Duration.ofMinutes(1);

    /** 값을 검증한다. 음수·0·null을 거절한다. */
    public ConsumerRunnerConfig {
        requirePositive("maxBatchRecords", maxBatchRecords);
        requirePositive("maxBatchBytes", maxBatchBytes);
        requirePositive("maxRetries", maxRetries);
        requirePositive("maxBatchWait", maxBatchWait);
        requirePositive("flushInterval", flushInterval);
        requirePositive("commitInterval", commitInterval);
        requirePositive("retryBackoffInitial", retryBackoffInitial);
        requirePositive("retryBackoffMax", retryBackoffMax);
        requirePositive("retentionInterval", retentionInterval);
        if (retryBackoffInitial.compareTo(retryBackoffMax) > 0) {
            throw new IllegalArgumentException(
                    "retryBackoffInitial(%s)이 retryBackoffMax(%s)보다 크다"
                            .formatted(retryBackoffInitial, retryBackoffMax));
        }
        if (clock == null) {
            throw new IllegalArgumentException("clock이 필요하다");
        }
    }

    /** 기본값으로 채운 설정. */
    public static ConsumerRunnerConfig defaults() {
        return builder().build();
    }

    /** 기본값에서 출발하는 빌더. */
    public static Builder builder() {
        return new Builder();
    }

    private static void requirePositive(String name, int value) {
        if (value <= 0) {
            throw new IllegalArgumentException("%s는 양수여야 한다: %d".formatted(name, value));
        }
    }

    private static void requirePositive(String name, Duration value) {
        if (value == null || value.isNegative() || value.isZero()) {
            throw new IllegalArgumentException("%s는 양수여야 한다: %s".formatted(name, value));
        }
    }

    /** 설정 빌더. 바꾸지 않은 값은 기본값이다. 스레드 안전하지 않다. */
    public static final class Builder {
        private int maxBatchRecords = DEFAULT_MAX_BATCH_RECORDS;
        private int maxBatchBytes = DEFAULT_MAX_BATCH_BYTES;
        private Duration maxBatchWait = DEFAULT_MAX_BATCH_WAIT;
        private Duration flushInterval = DEFAULT_FLUSH_INTERVAL;
        private Duration commitInterval = DEFAULT_COMMIT_INTERVAL;
        private Duration retryBackoffInitial = DEFAULT_RETRY_BACKOFF_INITIAL;
        private Duration retryBackoffMax = DEFAULT_RETRY_BACKOFF_MAX;
        private int maxRetries = DEFAULT_MAX_RETRIES;
        private Duration retentionInterval = DEFAULT_RETENTION_INTERVAL;
        private Clock clock = Clock.systemUTC();

        private Builder() {}

        /** @see ConsumerRunnerConfig#maxBatchRecords() */
        public Builder maxBatchRecords(int value) {
            this.maxBatchRecords = value;
            return this;
        }

        /** @see ConsumerRunnerConfig#maxBatchBytes() */
        public Builder maxBatchBytes(int value) {
            this.maxBatchBytes = value;
            return this;
        }

        /** @see ConsumerRunnerConfig#maxBatchWait() */
        public Builder maxBatchWait(Duration value) {
            this.maxBatchWait = value;
            return this;
        }

        /** @see ConsumerRunnerConfig#flushInterval() */
        public Builder flushInterval(Duration value) {
            this.flushInterval = value;
            return this;
        }

        /** @see ConsumerRunnerConfig#commitInterval() */
        public Builder commitInterval(Duration value) {
            this.commitInterval = value;
            return this;
        }

        /** @see ConsumerRunnerConfig#retryBackoffInitial() */
        public Builder retryBackoffInitial(Duration value) {
            this.retryBackoffInitial = value;
            return this;
        }

        /** @see ConsumerRunnerConfig#retryBackoffMax() */
        public Builder retryBackoffMax(Duration value) {
            this.retryBackoffMax = value;
            return this;
        }

        /** @see ConsumerRunnerConfig#maxRetries() */
        public Builder maxRetries(int value) {
            this.maxRetries = value;
            return this;
        }

        /** @see ConsumerRunnerConfig#retentionInterval() */
        public Builder retentionInterval(Duration value) {
            this.retentionInterval = value;
            return this;
        }

        /** @see ConsumerRunnerConfig#clock() */
        public Builder clock(Clock value) {
            this.clock = value;
            return this;
        }

        /**
         * 설정을 만든다.
         *
         * @throws IllegalArgumentException 값이 양수가 아니거나 모순일 때
         */
        public ConsumerRunnerConfig build() {
            return new ConsumerRunnerConfig(
                    maxBatchRecords,
                    maxBatchBytes,
                    maxBatchWait,
                    flushInterval,
                    commitInterval,
                    retryBackoffInitial,
                    retryBackoffMax,
                    maxRetries,
                    retentionInterval,
                    clock);
        }
    }
}
