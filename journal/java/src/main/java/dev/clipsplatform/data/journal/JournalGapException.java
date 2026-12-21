package dev.clipsplatform.data.journal;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * 잃은 구간 알림 ({@code spec/journal/streams.md} §3.5). {@link ReaderConfig.OutOfRange#SKIP} 소비자의
 * {@link JournalReader#next()}가 레코드 대신 던진다.
 *
 * <p><b>던지기 전에 reader 위치는 이미 {@link #earliestOffset()}(= {@code toOffset})으로 옮겨져 있다.</b> 그래서 소비자는
 * 구간을 기록한 뒤 그냥 {@code next()}를 다시 부르면 이어 읽는다. {@link OffsetOutOfRangeException}의 하위 클래스라
 * 그 예외를 받아 {@code seek(e.earliestOffset())}하던 기존 소비자도 그대로 동작한다.
 *
 * <p>reader는 건너뛴 위치를 <b>스스로 커밋하지 않는다</b>(§3.5 커밋).
 */
public final class JournalGapException extends OffsetOutOfRangeException {

    private static final long serialVersionUID = 1L;

    // 예외를 직렬화해 다른 프로세스로 보낼 일이 없다. 필드 하나 때문에 세대 타입까지 Serializable로 만들지 않는다.
    @SuppressFBWarnings(
            value = "SE_TRANSIENT_FIELD_NOT_RESTORED",
            justification = "예외를 직렬화해 주고받지 않는다. 역직렬화하면 gap()은 null이고 offset 두 값은 남는다")
    private final transient JournalGap gap;

    /**
     * @param gap 잃은 구간
     */
    public JournalGapException(JournalGap gap) {
        super(gap.fromOffset(), gap.toOffset(),
                "소비자 %s가 스트림 %s의 offset %d..%d(%d건)를 잃었다. 강제 삭제가 추월했다. %d부터 이어 읽는다"
                        .formatted(gap.consumer(), gap.stream(), gap.fromOffset(), gap.toOffset(),
                                gap.recordCount(), gap.toOffset()));
        this.gap = gap;
    }

    /** 잃은 구간. */
    public JournalGap gap() {
        return gap;
    }
}
