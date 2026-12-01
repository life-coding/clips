package dev.clipsplatform.data.journal;

import java.nio.ByteBuffer;

/**
 * writer가 "여기까지 지속되었다"고 공개하는 위치 ({@code spec/journal/segment-format.md} §8).
 *
 * <p>reader는 <b>{@code head}까지만</b> 읽는다. 56바이트 고정이다.
 *
 * @param nextOffset 지속된 다음 레코드 offset(배타적)
 * @param segmentBaseOffset 현재 쓰고 있는 세그먼트
 * @param dataEnd 현재 세그먼트에서 지속된 블록 영역의 끝
 * @param updatedTimeUs 갱신 시각
 */
public record Head(long nextOffset, long segmentBaseOffset, long dataEnd, long updatedTimeUs) {

    /** 아직 아무것도 없는 스트림의 head. {@code head} 파일이 없을 때 쓴다. */
    public static final Head EMPTY = new Head(0, 0, 0, 0);

    /**
     * {@code head} 파일 바이트를 읽는다.
     *
     * <p>{@code head}는 rename으로 교체하므로 부분 파일이 원칙적으로 생기지 않는다. 그래도
     * CRC 불일치를 만나면 호출자는 <b>직전에 읽은 값을 유지하고 다음 polling에서 다시
     * 읽는다</b>(방어적 처리, §8). head 하나 때문에 소비를 멈추면 안 된다.
     *
     * @param raw 파일 전체 바이트
     * @return 읽은 head
     * @throws JournalFormatException magic·CRC·version이 맞지 않거나 길이가 모자랄 때
     */
    public static Head read(byte[] raw) throws JournalFormatException {
        if (raw.length < SegmentFormat.HEAD_LEN) {
            throw new JournalFormatException(
                    "head가 %d바이트다. %d바이트여야 한다".formatted(raw.length, SegmentFormat.HEAD_LEN));
        }
        ByteBuffer buf = SegmentFormat.littleEndian(ByteBuffer.wrap(raw));
        if (buf.getLong(0) != SegmentFormat.HEAD_MAGIC) {
            throw new JournalFormatException("head magic이 JRNLHEAD가 아니다");
        }
        int wantCrc = buf.getInt(52);
        int gotCrc = SegmentFormat.crc32c(raw, 0, 52);
        if (wantCrc != gotCrc) {
            throw new JournalFormatException(
                    "head crc32c 불일치: 기록된 0x%08x, 계산한 0x%08x".formatted(wantCrc, gotCrc));
        }
        int version = SegmentFormat.u16(buf.getShort(8));
        if (version != SegmentFormat.FORMAT_VERSION) {
            throw new JournalFormatException(
                    "지원하지 않는 head format_version=%d".formatted(version));
        }
        return new Head(buf.getLong(16), buf.getLong(24), buf.getLong(32), buf.getLong(40));
    }

    /**
     * {@code head} 파일 바이트를 만든다.
     *
     * <p>Java 소비자는 보통 head를 쓰지 않는다(writer가 하나뿐이고 그것은 ingest다).
     * 테스트와 언어 호환 검증에 쓰기 위해 둔다.
     *
     * @return 56바이트
     */
    public byte[] toBytes() {
        byte[] raw = new byte[SegmentFormat.HEAD_LEN];
        ByteBuffer buf = SegmentFormat.littleEndian(ByteBuffer.wrap(raw));
        buf.putLong(0, SegmentFormat.HEAD_MAGIC);
        buf.putShort(8, (short) SegmentFormat.FORMAT_VERSION);
        buf.putLong(16, nextOffset);
        buf.putLong(24, segmentBaseOffset);
        buf.putLong(32, dataEnd);
        buf.putLong(40, updatedTimeUs);
        buf.putInt(52, SegmentFormat.crc32c(raw, 0, 52));
        return raw;
    }
}
