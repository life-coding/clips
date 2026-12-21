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
        return read(raw, SegmentFormat.HEAD_MAGIC, "head");
    }

    /**
     * {@code written} 파일 바이트를 읽는다 ({@code segment-format.md} §8.2). 레이아웃은 {@code head}와 같고 magic만
     * {@code JRNLWRTN}이다.
     *
     * <p>{@code written}은 writer가 rename 없이 <b>제자리에 덮어쓰므로</b> 반쯤 바뀐 바이트를 볼 수 있다. 그래서 이 예외는
     * 일상이다 — 호출자는 직전 값을 유지하고 다음 polling에서 다시 읽는다(§8.2 찢어진 읽기).
     *
     * @param raw 파일 전체 바이트. 정확히 56바이트여야 한다
     * @return 읽은 위치
     * @throws JournalFormatException magic·CRC·version·길이 중 하나라도 맞지 않을 때
     */
    public static Head readWritten(byte[] raw) throws JournalFormatException {
        if (raw.length != SegmentFormat.HEAD_LEN) {
            // 제자리 쓰기라 길이는 늘 56이다. 다르면 만들다 만 파일이거나 우리 파일이 아니다.
            throw new JournalFormatException(
                    "written이 %d바이트다. %d바이트여야 한다".formatted(raw.length, SegmentFormat.HEAD_LEN));
        }
        return read(raw, SegmentFormat.WRITTEN_MAGIC, "written");
    }

    private static Head read(byte[] raw, long magic, String name) throws JournalFormatException {
        if (raw.length < SegmentFormat.HEAD_LEN) {
            throw new JournalFormatException(
                    "%s가 %d바이트다. %d바이트여야 한다".formatted(name, raw.length, SegmentFormat.HEAD_LEN));
        }
        ByteBuffer buf = SegmentFormat.littleEndian(ByteBuffer.wrap(raw));
        if (buf.getLong(0) != magic) {
            throw new JournalFormatException("%s magic이 맞지 않다".formatted(name));
        }
        int wantCrc = buf.getInt(52);
        int gotCrc = SegmentFormat.crc32c(raw, 0, 52);
        if (wantCrc != gotCrc) {
            throw new JournalFormatException(
                    "%s crc32c 불일치: 기록된 0x%08x, 계산한 0x%08x".formatted(name, wantCrc, gotCrc));
        }
        int version = SegmentFormat.u16(buf.getShort(8));
        if (version != SegmentFormat.FORMAT_VERSION) {
            throw new JournalFormatException(
                    "지원하지 않는 %s format_version=%d".formatted(name, version));
        }
        return new Head(buf.getLong(16), buf.getLong(24), buf.getLong(32), buf.getLong(40));
    }

    /**
     * {@code head} 파일 바이트를 만든다.
     *
     * <p>Java writer({@link JournalWriter})가 commit할 때 쓴다. 소비자는 쓰지 않는다.
     *
     * @return 56바이트
     */
    public byte[] toBytes() {
        return toBytes(SegmentFormat.HEAD_MAGIC);
    }

    /**
     * {@code written} 파일 바이트를 만든다 ({@code segment-format.md} §8.2). 같은 값을 magic {@code JRNLWRTN}으로 쓴다.
     *
     * @return 56바이트
     */
    public byte[] toWrittenBytes() {
        return toBytes(SegmentFormat.WRITTEN_MAGIC);
    }

    private byte[] toBytes(long magic) {
        byte[] raw = new byte[SegmentFormat.HEAD_LEN];
        ByteBuffer buf = SegmentFormat.littleEndian(ByteBuffer.wrap(raw));
        buf.putLong(0, magic);
        buf.putShort(8, (short) SegmentFormat.FORMAT_VERSION);
        buf.putLong(16, nextOffset);
        buf.putLong(24, segmentBaseOffset);
        buf.putLong(32, dataEnd);
        buf.putLong(40, updatedTimeUs);
        buf.putInt(52, SegmentFormat.crc32c(raw, 0, 52));
        return raw;
    }
}
