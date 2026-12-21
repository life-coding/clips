package dev.clipsplatform.data.journal;

import java.nio.file.Path;
import java.time.Duration;

/**
 * {@link JournalReader} 하나의 설정.
 *
 * <p>설정 키 이름은 Go 구현의 {@code data.journal.*}과 같다 (ADR-0008). 여기서는 읽기에
 * 영향을 주는 것만 받는다 — 세그먼트 크기·압축·보관은 <b>쓰기</b> 설정이고, 형식 값은
 * 세그먼트 헤더가 들고 있어 reader가 그것을 따른다 ({@code segment-format.md} §4.1).
 *
 * @param primaryRoot {@code <stream>/}을 담는 디렉터리 (performance 모드에서는 tmpfs)
 * @param spillRoot sealed 세그먼트가 옮겨 가는 디스크 디렉터리. durable 모드면 {@code null}
 * @param stream 스트림 이름 ({@code received} 또는 {@code event})
 * @param consumer 소비자 이름. {@code consumers/<name>.offset}이 된다
 * @param start offset 파일이 없을 때의 시작 위치
 * @param pollInterval {@code head}를 다시 읽는 간격. 권고 20~100ms ({@code segment-format.md} §8)
 * @param maxRecordBytes {@code record_len} 상한. <b>역직렬화 폭탄 방어선이다</b>
 * @param readLimit 어디까지 읽나 ({@code streams.md} §2.1). {@link ReadLimit#WRITTEN}은 {@code realtime}만 쓸 수 있다
 * @param onOutOfRange 커밋된 위치가 이미 지워졌을 때 ({@code streams.md} §3.5). {@link OutOfRange#SKIP}은
 *     {@code realtime}과 {@code forward-*}만 쓸 수 있다
 */
public record ReaderConfig(
        Path primaryRoot,
        Path spillRoot,
        String stream,
        String consumer,
        StartPosition start,
        Duration pollInterval,
        int maxRecordBytes,
        ReadLimit readLimit,
        OutOfRange onOutOfRange) {

    /** {@code head}를 다시 읽는 기본 간격 ({@code segment-format.md} §8의 권고 범위 안). */
    public static final Duration DEFAULT_POLL_INTERVAL = Duration.ofMillis(50);

    /** offset 파일이 없는 새 소비자의 시작 위치 ({@code segment-format.md} §9). */
    public enum StartPosition {
        /** 현존하는 가장 오래된 레코드부터. {@code store}·{@code archive}의 기본값이다. */
        EARLIEST,
        /** 지금 head부터. {@code realtime}·{@code forward-*}의 기본값이다. */
        LATEST
    }

    /** 읽기 한도 {@code read_limit} ({@code streams.md} §2.1, {@code segment-format.md} §8.2). */
    public enum ReadLimit {
        /** {@code head}(지속된 위치)까지. 기본값이다. */
        HEAD,
        /**
         * {@code head}와 {@code written}(쓰였지만 아직 지속되지 않았을 수 있는 위치) 중 앞선 쪽까지. 전원·OS 장애 때
         * 이미 읽은 레코드가 사라질 수 있다. 그래서 {@code realtime}만 허용한다 — 다른 소비자가 쓰면 조용한 중복·유실이 된다.
         */
        WRITTEN
    }

    /** 범위 초과 처리 {@code on_out_of_range} ({@code streams.md} §3.5). */
    public enum OutOfRange {
        /** {@link OffsetOutOfRangeException}을 내고 멈춘다. 운영자가 되돌린다. 기본값이다. */
        ERROR,
        /**
         * 가장 오래된 위치로 옮기고 잃은 구간을 {@link JournalGapException}으로 한 번 알린다. {@code realtime}과
         * {@code forward-*}만 허용한다 — {@code store}·{@code archive}가 조용히 건너뛰면 저장·보관 유실이 숨는다.
         */
        SKIP
    }

    /** 값을 검증한다. 소비자 이름이 허용하지 않는 {@code readLimit}·{@code onOutOfRange}는 여기서 거부한다. */
    public ReaderConfig {
        JournalNames.validateStreamName(stream);
        JournalNames.validateConsumerName(consumer);
        if (primaryRoot == null) {
            throw new IllegalArgumentException("primaryRoot가 필요하다");
        }
        if (start == null) {
            throw new IllegalArgumentException("start가 필요하다");
        }
        if (pollInterval == null || pollInterval.isNegative() || pollInterval.isZero()) {
            throw new IllegalArgumentException("pollInterval은 양수여야 한다: " + pollInterval);
        }
        if (maxRecordBytes <= 0 || maxRecordBytes > SegmentFormat.DEFAULT_MAX_RECORD_BYTES) {
            throw new IllegalArgumentException(
                    "maxRecordBytes는 1..%d여야 한다: %d"
                            .formatted(SegmentFormat.DEFAULT_MAX_RECORD_BYTES, maxRecordBytes));
        }
        if (readLimit == null) {
            throw new IllegalArgumentException("readLimit가 필요하다");
        }
        if (onOutOfRange == null) {
            throw new IllegalArgumentException("onOutOfRange가 필요하다");
        }
        // 이름으로 막는 이유: 설정 실수가 조용한 중복·유실이 되지 않게 열기 자체를 거부한다(streams.md §2.1, §3.5).
        if (readLimit == ReadLimit.WRITTEN && !JournalNames.CONSUMER_REALTIME.equals(consumer)) {
            throw new IllegalArgumentException(
                    "read_limit=written은 realtime 소비자만 쓸 수 있다: " + consumer);
        }
        if (onOutOfRange == OutOfRange.SKIP && !skipAllowed(consumer)) {
            throw new IllegalArgumentException(
                    "on_out_of_range=skip은 realtime과 forward-* 소비자만 쓸 수 있다: " + consumer);
        }
    }

    /**
     * 읽기 한도·범위 초과 처리를 소비자 이름의 기본값으로 둔 설정 ({@code streams.md} §2 소비자 표).
     *
     * <p>이 두 값이 생기기 전의 생성자다. 기존 호출자가 그대로 컴파일되고, 소비자별 기본 동작을 받는다.
     *
     * @param primaryRoot primary 루트
     * @param spillRoot spill 루트. 없으면 {@code null}
     * @param stream 스트림 이름
     * @param consumer 소비자 이름
     * @param start offset 파일이 없을 때의 시작 위치
     * @param pollInterval {@code head}를 다시 읽는 간격
     * @param maxRecordBytes {@code record_len} 상한
     */
    public ReaderConfig(
            Path primaryRoot,
            Path spillRoot,
            String stream,
            String consumer,
            StartPosition start,
            Duration pollInterval,
            int maxRecordBytes) {
        this(primaryRoot, spillRoot, stream, consumer, start, pollInterval, maxRecordBytes,
                defaultReadLimitFor(consumer), defaultOutOfRangeFor(consumer));
    }

    /**
     * 읽기 한도만 바꾼 사본.
     *
     * @param limit 읽기 한도
     * @return 새 설정
     * @throws IllegalArgumentException 이 소비자 이름에 허용되지 않는 값일 때
     */
    public ReaderConfig withReadLimit(ReadLimit limit) {
        return new ReaderConfig(primaryRoot, spillRoot, stream, consumer, start, pollInterval, maxRecordBytes,
                limit, onOutOfRange);
    }

    /**
     * 범위 초과 처리만 바꾼 사본.
     *
     * @param outOfRange 범위 초과 처리
     * @return 새 설정
     * @throws IllegalArgumentException 이 소비자 이름에 허용되지 않는 값일 때
     */
    public ReaderConfig withOnOutOfRange(OutOfRange outOfRange) {
        return new ReaderConfig(primaryRoot, spillRoot, stream, consumer, start, pollInterval, maxRecordBytes,
                readLimit, outOfRange);
    }

    /**
     * 소비자별 기본 읽기 한도 ({@code streams.md} §2.1). {@code realtime}만 {@link ReadLimit#WRITTEN}이다 — 디스크 fsync가
     * 멈춰도 실시간 알람 5초를 지키기 위해서다.
     *
     * @param consumer 소비자 이름
     * @return 기본 읽기 한도
     */
    public static ReadLimit defaultReadLimitFor(String consumer) {
        return JournalNames.CONSUMER_REALTIME.equals(consumer) ? ReadLimit.WRITTEN : ReadLimit.HEAD;
    }

    /**
     * 소비자별 기본 범위 초과 처리 ({@code streams.md} §3.5). {@code realtime}과 {@code forward-*}는 멈추면 안 되므로
     * {@link OutOfRange#SKIP}이고, 나머지는 유실을 숨기지 않도록 {@link OutOfRange#ERROR}다.
     *
     * @param consumer 소비자 이름
     * @return 기본 범위 초과 처리
     */
    public static OutOfRange defaultOutOfRangeFor(String consumer) {
        return skipAllowed(consumer) ? OutOfRange.SKIP : OutOfRange.ERROR;
    }

    private static boolean skipAllowed(String consumer) {
        return JournalNames.CONSUMER_REALTIME.equals(consumer)
                || (consumer != null && consumer.startsWith(JournalNames.CONSUMER_FORWARD_PREFIX));
    }

    /**
     * 기본값으로 설정을 만든다.
     *
     * <p>시작 위치는 {@code streams.md} §2의 소비자 표를 따른다: {@code store}와
     * {@code archive}는 {@code earliest}, 나머지는 {@code latest}. 읽기 한도와 범위 초과 처리도 같은 표의 기본값이다
     * ({@link #defaultReadLimitFor}, {@link #defaultOutOfRangeFor}). 바꾸려면 {@link #withReadLimit}·
     * {@link #withOnOutOfRange}를 쓴다.
     *
     * @param primaryRoot primary 루트
     * @param spillRoot spill 루트. 없으면 {@code null}
     * @param stream 스트림 이름
     * @param consumer 소비자 이름
     * @return 기본값이 채워진 설정
     */
    public static ReaderConfig of(Path primaryRoot, Path spillRoot, String stream, String consumer) {
        return new ReaderConfig(
                primaryRoot,
                spillRoot,
                stream,
                consumer,
                defaultStartFor(consumer),
                DEFAULT_POLL_INTERVAL,
                SegmentFormat.DEFAULT_MAX_RECORD_BYTES,
                defaultReadLimitFor(consumer),
                defaultOutOfRangeFor(consumer));
    }

    /**
     * 소비자별 기본 시작 위치 ({@code streams.md} §2의 소비자 표).
     *
     * <p>필수 소비자({@code store}, {@code archive})는 처음부터 읽어야 한다 — 한 건도
     * 빠뜨릴 수 없기 때문이다. 선택 소비자는 지금부터 읽는다.
     *
     * @param consumer 소비자 이름
     * @return 기본 시작 위치
     */
    public static StartPosition defaultStartFor(String consumer) {
        return switch (consumer) {
            case JournalNames.CONSUMER_STORE, JournalNames.CONSUMER_ARCHIVE -> StartPosition.EARLIEST;
            default -> StartPosition.LATEST;
        };
    }
}
