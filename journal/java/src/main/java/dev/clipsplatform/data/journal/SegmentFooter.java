package dev.clipsplatform.data.journal;

import java.nio.ByteBuffer;
import java.util.zip.CRC32C;

/**
 * seal 할 때 마지막 블록 뒤에 쓰는 56바이트 ({@code spec/journal/segment-format.md} §4.5).
 *
 * <p>꼬리가 온전하면 세그먼트 전체 요약(next_offset, 시간 범위, data_end)을 전체 스캔 없이
 * 얻는다. 마지막이 아닌 세그먼트는 이것만 확인한다 (§6 2번).
 *
 * @param blockCount 블록 수
 * @param nextOffset 마지막 레코드 offset + 1
 * @param minEventTimeUs 세그먼트 전체 최솟값
 * @param maxEventTimeUs 세그먼트 전체 최댓값
 * @param dataEnd 이 꼬리가 시작하는 파일 위치(= 블록 영역의 끝)
 * @param sealedTimeUs seal 한 시각
 */
public record SegmentFooter(
        long blockCount,
        long nextOffset,
        long minEventTimeUs,
        long maxEventTimeUs,
        long dataEnd,
        long sealedTimeUs) {

    /**
     * 버퍼의 {@code pos}에서 꼬리를 읽는다.
     *
     * @param buf 리틀 엔디언 버퍼
     * @param pos 절대 시작 위치
     * @param crc 재사용할 체크섬 객체
     * @return 읽은 꼬리
     * @throws JournalFormatException magic이 {@code SGE1}이 아니거나 CRC가 틀릴 때
     */
    public static SegmentFooter read(ByteBuffer buf, long pos, CRC32C crc) throws JournalFormatException {
        if (pos < 0 || pos + SegmentFormat.SEGMENT_FOOTER_LEN > buf.limit()) {
            throw new JournalFormatException(
                    "꼬리가 파일 범위를 넘는다: pos=%d, 파일 %d바이트".formatted(pos, buf.limit()));
        }
        int at = (int) pos;
        if (buf.getInt(at) != SegmentFormat.FOOTER_MAGIC) {
            throw new JournalFormatException("꼬리 magic이 SGE1이 아니다 (pos=%d)".formatted(pos));
        }
        int wantCrc = buf.getInt(at + 52);
        int gotCrc = SegmentFormat.crc32c(buf, at, 52, crc);
        if (wantCrc != gotCrc) {
            throw new JournalFormatException(
                    "꼬리 footer_crc32c 불일치 (pos=%d): 기록된 0x%08x, 계산한 0x%08x"
                            .formatted(pos, wantCrc, gotCrc));
        }
        return new SegmentFooter(
                SegmentFormat.u32(buf.getInt(at + 4)),
                buf.getLong(at + 8),
                buf.getLong(at + 16),
                buf.getLong(at + 24),
                buf.getLong(at + 32),
                buf.getLong(at + 40));
    }
}
