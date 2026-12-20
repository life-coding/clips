package dev.clipsplatform.data.journal;

import java.util.Arrays;
import java.util.zip.CRC32C;

/**
 * writer가 쓰는 고정 레이아웃의 인코딩 ({@code spec/journal/segment-format.md} §4.1, §4.2, §4.5, §5).
 * 읽기 쪽 번역은 {@link SegmentHeader}·{@link BlockHeader}·{@link SegmentFooter}·{@link SegmentIndex}다.
 *
 * <p>호출자가 준 배열에 쓰고 할당하지 않는다(블록 헤더는 블록마다 쓰인다). 예약 바이트는 0으로 채운다(§1).
 * 체크섬 객체를 받는 메서드는 그것을 재사용한다.
 *
 * <p>상태가 없고 스레드 안전하다(받은 {@link CRC32C}는 호출자 것이다).
 */
final class FormatEncoder {

    private FormatEncoder() {}

    /** 세그먼트 헤더 64바이트를 {@code dst[0..64)}에 쓴다 (§4.1). */
    static void segmentHeader(
            byte[] dst,
            int blockBytesTarget,
            long baseOffset,
            long createdTimeUs,
            int compressionDefault,
            int segmentFlags,
            int writeAlignBytes,
            long fileSizeTarget,
            CRC32C crc) {
        Arrays.fill(dst, 0, SegmentFormat.SEGMENT_HEADER_LEN, (byte) 0);
        LittleEndian.putLong(dst, 0, SegmentFormat.SEGMENT_MAGIC);
        LittleEndian.putShort(dst, 8, SegmentFormat.FORMAT_VERSION);
        LittleEndian.putShort(dst, 10, SegmentFormat.SEGMENT_HEADER_LEN);
        LittleEndian.putInt(dst, 12, blockBytesTarget);
        LittleEndian.putLong(dst, 16, baseOffset);
        LittleEndian.putLong(dst, 24, createdTimeUs);
        dst[32] = (byte) compressionDefault;
        dst[33] = (byte) segmentFlags;
        LittleEndian.putInt(dst, 36, writeAlignBytes);
        LittleEndian.putLong(dst, 40, fileSizeTarget);
        LittleEndian.putInt(dst, 60, crc(dst, 0, 60, crc));
    }

    /**
     * 이미 인코딩된 세그먼트 헤더의 {@code SEALED} 비트를 세우고 CRC를 다시 계산한다.
     * seal의 마지막 단계는 헤더만 덮어쓰므로 다른 필드를 다시 만들지 않는다 (§4.5).
     */
    static void setSealedBit(byte[] header, CRC32C crc) {
        header[33] |= (byte) SegmentFormat.SEGMENT_FLAG_SEALED;
        LittleEndian.putInt(header, 60, crc(header, 0, 60, crc));
    }

    /** 블록 헤더 56바이트를 {@code dst[off..off+56)}에 쓴다 (§4.2). */
    static void blockHeader(
            byte[] dst,
            int off,
            int compression,
            int compressedLen,
            int uncompressedLen,
            int recordCount,
            long firstOffset,
            long minEventTimeUs,
            long maxEventTimeUs,
            int payloadCrc32c,
            CRC32C crc) {
        Arrays.fill(dst, off, off + SegmentFormat.BLOCK_HEADER_LEN, (byte) 0);
        LittleEndian.putInt(dst, off, SegmentFormat.BLOCK_MAGIC);
        dst[off + 4] = (byte) compression;
        LittleEndian.putInt(dst, off + 8, compressedLen);
        LittleEndian.putInt(dst, off + 12, uncompressedLen);
        LittleEndian.putInt(dst, off + 16, recordCount);
        LittleEndian.putLong(dst, off + 24, firstOffset);
        LittleEndian.putLong(dst, off + 32, minEventTimeUs);
        LittleEndian.putLong(dst, off + 40, maxEventTimeUs);
        LittleEndian.putInt(dst, off + 48, payloadCrc32c);
        LittleEndian.putInt(dst, off + 52, crc(dst, off, 52, crc));
    }

    /** 세그먼트 꼬리 56바이트를 {@code dst[0..56)}에 쓴다 (§4.5). */
    static void segmentFooter(
            byte[] dst,
            int blockCount,
            long nextOffset,
            long minEventTimeUs,
            long maxEventTimeUs,
            long dataEnd,
            long sealedTimeUs,
            CRC32C crc) {
        Arrays.fill(dst, 0, SegmentFormat.SEGMENT_FOOTER_LEN, (byte) 0);
        LittleEndian.putInt(dst, 0, SegmentFormat.FOOTER_MAGIC);
        LittleEndian.putInt(dst, 4, blockCount);
        LittleEndian.putLong(dst, 8, nextOffset);
        LittleEndian.putLong(dst, 16, minEventTimeUs);
        LittleEndian.putLong(dst, 24, maxEventTimeUs);
        LittleEndian.putLong(dst, 32, dataEnd);
        LittleEndian.putLong(dst, 40, sealedTimeUs);
        LittleEndian.putInt(dst, 52, crc(dst, 0, 52, crc));
    }

    /** 색인 헤더 32바이트를 {@code dst[0..32)}에 쓴다 (§5). */
    static void indexHeader(byte[] dst, long baseOffset, CRC32C crc) {
        Arrays.fill(dst, 0, SegmentFormat.INDEX_HEADER_LEN, (byte) 0);
        LittleEndian.putLong(dst, 0, SegmentFormat.INDEX_MAGIC);
        LittleEndian.putShort(dst, 8, SegmentFormat.FORMAT_VERSION);
        LittleEndian.putShort(dst, 10, SegmentFormat.INDEX_ENTRY_LEN);
        LittleEndian.putLong(dst, 16, baseOffset);
        LittleEndian.putInt(dst, 28, crc(dst, 0, 28, crc));
    }

    /** 색인 항목 40바이트를 {@code dst[off..off+40)}에 쓴다 (§5). 항목에는 CRC가 없다. */
    static void indexEntry(
            byte[] dst,
            int off,
            long firstOffset,
            long filePos,
            long minEventTimeUs,
            long maxEventTimeUs,
            int recordCount,
            int compressedLen) {
        LittleEndian.putLong(dst, off, firstOffset);
        LittleEndian.putLong(dst, off + 8, filePos);
        LittleEndian.putLong(dst, off + 16, minEventTimeUs);
        LittleEndian.putLong(dst, off + 24, maxEventTimeUs);
        LittleEndian.putInt(dst, off + 32, recordCount);
        LittleEndian.putInt(dst, off + 36, compressedLen);
    }

    /** {@link IndexEntry}를 인코딩한다(복구가 재생성한 색인을 쓸 때). */
    static void indexEntry(byte[] dst, int off, IndexEntry e) {
        indexEntry(dst, off, e.firstOffset(), e.filePos(), e.minEventTimeUs(), e.maxEventTimeUs(),
                (int) e.recordCount(), (int) e.compressedLen());
    }

    static int crc(byte[] b, int off, int len, CRC32C crc) {
        crc.reset();
        crc.update(b, off, len);
        return (int) crc.getValue();
    }
}
