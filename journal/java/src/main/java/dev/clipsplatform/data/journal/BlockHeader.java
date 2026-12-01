package dev.clipsplatform.data.journal;

import java.nio.ByteBuffer;
import java.util.zip.CRC32C;

/**
 * 모든 블록 payload 앞 56바이트 ({@code spec/journal/segment-format.md} §4.2).
 *
 * <p><b>길이 필드를 이 클래스가 검사하지 않는다.</b> {@code compressedLen}·
 * {@code uncompressedLen}이 파일 범위나 상한을 넘는지는 호출자가 본다. 여기서 막으면
 * "잘린 꼬리"와 "손상"을 구분할 수 없고(§6 3번), 상한은 설정 값이라 이 클래스가 모른다.
 *
 * <p><b>호출자는 이 값으로 바로 버퍼를 잡으면 안 된다.</b> 반드시 상한을 먼저 검사한다
 * (압축 폭탄·역직렬화 폭탄 방어, {@code docs/coding-rules.md} §3.1).
 *
 * @param compression 이 블록의 압축 코덱
 * @param blockFlags 예약(0)
 * @param compressedLen payload 바이트 수(패딩 제외). 부호 없는 32비트를 {@code long}으로 올린 값
 * @param uncompressedLen 압축 해제 후 바이트 수. 같음
 * @param recordCount 이 블록의 레코드 수. 1 이상. 같음
 * @param firstOffset 첫 레코드 offset
 * @param minEventTimeUs 블록 안 {@code event_time_us}의 최솟값
 * @param maxEventTimeUs 블록 안 {@code event_time_us}의 최댓값
 * @param payloadCrc32c <b>압축된</b> payload 바이트에 대한 CRC
 */
public record BlockHeader(
        int compression,
        int blockFlags,
        long compressedLen,
        long uncompressedLen,
        long recordCount,
        long firstOffset,
        long minEventTimeUs,
        long maxEventTimeUs,
        int payloadCrc32c) {

    /**
     * 버퍼의 {@code pos}에서 블록 헤더를 읽는다. magic과 {@code header_crc32c}만 검사한다.
     *
     * @param buf 리틀 엔디언 버퍼
     * @param pos 절대 시작 위치
     * @param crc 재사용할 체크섬 객체
     * @return 읽은 헤더
     * @throws JournalFormatException magic이 {@code BLK1}이 아니거나 헤더 CRC가 틀릴 때
     */
    public static BlockHeader read(ByteBuffer buf, long pos, CRC32C crc) throws JournalFormatException {
        if (pos < 0 || pos + SegmentFormat.BLOCK_HEADER_LEN > buf.limit()) {
            throw new JournalFormatException(
                    "블록 헤더가 파일 범위를 넘는다: pos=%d, 파일 %d바이트".formatted(pos, buf.limit()));
        }
        int at = (int) pos;
        if (buf.getInt(at) != SegmentFormat.BLOCK_MAGIC) {
            throw new JournalFormatException("블록 magic이 BLK1이 아니다 (pos=%d)".formatted(pos));
        }
        int wantCrc = buf.getInt(at + 52);
        int gotCrc = SegmentFormat.crc32c(buf, at, 52, crc);
        if (wantCrc != gotCrc) {
            throw new JournalFormatException(
                    "블록 header_crc32c 불일치 (pos=%d): 기록된 0x%08x, 계산한 0x%08x"
                            .formatted(pos, wantCrc, gotCrc));
        }
        return new BlockHeader(
                SegmentFormat.u8(buf.get(at + 4)),
                SegmentFormat.u8(buf.get(at + 5)),
                SegmentFormat.u32(buf.getInt(at + 8)),
                SegmentFormat.u32(buf.getInt(at + 12)),
                SegmentFormat.u32(buf.getInt(at + 16)),
                buf.getLong(at + 24),
                buf.getLong(at + 32),
                buf.getLong(at + 40),
                buf.getInt(at + 48));
    }

    /** 블록의 마지막 레코드 다음 offset이다(배타적 경계). */
    public long nextOffset() {
        return firstOffset + recordCount;
    }
}
