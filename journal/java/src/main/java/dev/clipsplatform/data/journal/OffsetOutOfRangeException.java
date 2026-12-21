package dev.clipsplatform.data.journal;

import java.io.IOException;

/**
 * 커밋된 offset이 현존하는 가장 오래된 세그먼트보다 과거다. 즉 강제 삭제가 이 소비자를
 * 추월했고 <b>유실이 있었다</b>.
 *
 * <p>기본({@link ReaderConfig.OutOfRange#ERROR})은 <b>자동으로 건너뛰지 않는다.</b> 유실을 조용히 넘기면 아무도
 * 모르기 때문이다. 운영자가 {@code journal-cli offset --to-earliest} 또는 {@code --to-time}으로 되돌린다
 * ({@code spec/journal/streams.md} §3.2, {@code segment-format.md} §9). {@link ReaderConfig.OutOfRange#SKIP}
 * 소비자는 대신 하위 클래스 {@link JournalGapException}을 받는다(§3.5).
 */
public class OffsetOutOfRangeException extends IOException {

    private static final long serialVersionUID = 1L;

    private final long requestedOffset;
    private final long earliestOffset;

    /**
     * @param consumer 소비자 이름
     * @param requestedOffset 읽으려던 offset
     * @param earliestOffset 현존하는 가장 오래된 offset
     */
    public OffsetOutOfRangeException(String consumer, long requestedOffset, long earliestOffset) {
        super("소비자 %s의 offset %d < 가장 오래된 offset %d. 강제 삭제로 유실이 있었다. "
                        .formatted(consumer, requestedOffset, earliestOffset)
                + "journal-cli offset --to-earliest 또는 --to-time으로 되돌린다");
        this.requestedOffset = requestedOffset;
        this.earliestOffset = earliestOffset;
    }

    /**
     * 하위 클래스가 다른 문구를 쓰게 한다. 인자 순서가 공개 생성자와 다른 것은 시그니처가 겹치지 않게 하기 위해서다.
     *
     * @param requestedOffset 읽으려던 offset
     * @param earliestOffset 현존하는 가장 오래된 offset
     * @param message 예외 문구
     */
    protected OffsetOutOfRangeException(long requestedOffset, long earliestOffset, String message) {
        super(message);
        this.requestedOffset = requestedOffset;
        this.earliestOffset = earliestOffset;
    }

    /** 읽으려던 offset. */
    public long requestedOffset() {
        return requestedOffset;
    }

    /** 현존하는 가장 오래된 offset. 여기로 되돌리면 읽을 수 있다. */
    public long earliestOffset() {
        return earliestOffset;
    }
}
