package dev.clipsplatform.data.journal;

import java.nio.ByteBuffer;

/**
 * {@code consumers/<name>.offset} 파일 ({@code spec/journal/segment-format.md} §9).
 *
 * <p>{@code committedNextOffset}은 <b>다음에 읽을</b> offset(배타적)이다. 소비자는 처리한 뒤
 * 커밋하므로 커밋 전에 죽으면 같은 레코드를 다시 받는다 — <b>최소 1회 전달</b>이다.
 * 중복을 거를 책임은 소비자에게 있고 멱등 키는 {@code (stream, offset)}이다.
 *
 * <p>Go writer·reader와 <b>같은 형식을 읽고 쓴다.</b> 그래서 Go 소비자와 Java 소비자가
 * 같은 스트림에서 번갈아 돌 수 있다 (C1 §2).
 *
 * @param committedNextOffset 다음에 읽을 offset(배타적 경계)
 * @param commitTimeUs 커밋 시각
 * @param lastEventTimeUs 마지막으로 처리한 레코드의 {@code event_time_us}. 모르면 0
 */
public record ConsumerOffset(long committedNextOffset, long commitTimeUs, long lastEventTimeUs) {

    /**
     * 소비자 offset 파일 바이트를 읽는다.
     *
     * @param raw 파일 전체 바이트
     * @return 읽은 offset
     * @throws JournalFormatException magic·CRC·version이 맞지 않거나 길이가 모자랄 때
     */
    public static ConsumerOffset read(byte[] raw) throws JournalFormatException {
        if (raw.length < SegmentFormat.CONSUMER_OFFSET_LEN) {
            throw new JournalFormatException("소비자 offset이 %d바이트다. %d바이트여야 한다"
                    .formatted(raw.length, SegmentFormat.CONSUMER_OFFSET_LEN));
        }
        ByteBuffer buf = SegmentFormat.littleEndian(ByteBuffer.wrap(raw));
        if (buf.getLong(0) != SegmentFormat.OFFSET_MAGIC) {
            throw new JournalFormatException("소비자 offset magic이 JRNLOFFS가 아니다");
        }
        int wantCrc = buf.getInt(52);
        int gotCrc = SegmentFormat.crc32c(raw, 0, 52);
        if (wantCrc != gotCrc) {
            throw new JournalFormatException("소비자 offset crc32c 불일치: 기록된 0x%08x, 계산한 0x%08x"
                    .formatted(wantCrc, gotCrc));
        }
        int version = SegmentFormat.u16(buf.getShort(8));
        if (version != SegmentFormat.FORMAT_VERSION) {
            throw new JournalFormatException(
                    "지원하지 않는 소비자 offset format_version=%d".formatted(version));
        }
        return new ConsumerOffset(buf.getLong(16), buf.getLong(24), buf.getLong(32));
    }

    /**
     * 소비자 offset 파일 바이트를 만든다.
     *
     * @return 56바이트
     */
    public byte[] toBytes() {
        byte[] raw = new byte[SegmentFormat.CONSUMER_OFFSET_LEN];
        ByteBuffer buf = SegmentFormat.littleEndian(ByteBuffer.wrap(raw));
        buf.putLong(0, SegmentFormat.OFFSET_MAGIC);
        buf.putShort(8, (short) SegmentFormat.FORMAT_VERSION);
        buf.putLong(16, committedNextOffset);
        buf.putLong(24, commitTimeUs);
        buf.putLong(32, lastEventTimeUs);
        buf.putInt(52, SegmentFormat.crc32c(raw, 0, 52));
        return raw;
    }
}
