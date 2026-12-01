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
 */
public record ReaderConfig(
        Path primaryRoot,
        Path spillRoot,
        String stream,
        String consumer,
        StartPosition start,
        Duration pollInterval,
        int maxRecordBytes) {

    /** {@code head}를 다시 읽는 기본 간격 ({@code segment-format.md} §8의 권고 범위 안). */
    public static final Duration DEFAULT_POLL_INTERVAL = Duration.ofMillis(50);

    /** offset 파일이 없는 새 소비자의 시작 위치 ({@code segment-format.md} §9). */
    public enum StartPosition {
        /** 현존하는 가장 오래된 레코드부터. {@code store}·{@code archive}의 기본값이다. */
        EARLIEST,
        /** 지금 head부터. {@code realtime}·{@code forward-*}의 기본값이다. */
        LATEST
    }

    /** 값을 검증한다. */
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
    }

    /**
     * 기본값으로 설정을 만든다.
     *
     * <p>시작 위치는 {@code streams.md} §2의 소비자 표를 따른다: {@code store}와
     * {@code archive}는 {@code earliest}, 나머지는 {@code latest}.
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
                SegmentFormat.DEFAULT_MAX_RECORD_BYTES);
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
