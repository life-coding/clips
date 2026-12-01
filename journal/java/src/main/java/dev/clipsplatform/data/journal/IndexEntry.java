package dev.clipsplatform.data.journal;

import java.nio.ByteBuffer;

/**
 * {@code .idx}의 블록 하나에 대응하는 40바이트 항목 ({@code spec/journal/segment-format.md} §5).
 *
 * <p><b>항목에는 magic도 CRC도 없다.</b> 그래서 값을 검증할 방법이 없고, {@code filePos}를
 * 읽기 위치로 쓰기 전에 호출자가 파일 범위 안인지 확인해야 한다. {@code .idx}는 파생
 * 파일이므로 손상·부재는 오류가 아니라 재생성(또는 무시) 신호다.
 *
 * @param firstOffset 블록의 첫 레코드 offset
 * @param filePos 블록 헤더가 시작하는 {@code .seg} 안의 위치
 * @param minEventTimeUs 블록 최솟값
 * @param maxEventTimeUs 블록 최댓값
 * @param recordCount 블록 레코드 수
 * @param compressedLen 블록 payload 크기
 */
public record IndexEntry(
        long firstOffset,
        long filePos,
        long minEventTimeUs,
        long maxEventTimeUs,
        long recordCount,
        long compressedLen) {

    /**
     * 버퍼의 {@code pos}에서 항목 하나를 읽는다.
     *
     * @param buf 리틀 엔디언 버퍼
     * @param pos 절대 시작 위치
     * @return 읽은 항목
     */
    public static IndexEntry read(ByteBuffer buf, int pos) {
        return new IndexEntry(
                buf.getLong(pos),
                buf.getLong(pos + 8),
                buf.getLong(pos + 16),
                buf.getLong(pos + 24),
                SegmentFormat.u32(buf.getInt(pos + 32)),
                SegmentFormat.u32(buf.getInt(pos + 36)));
    }

    /** 색인된 블록의 마지막 레코드 다음 offset이다. */
    public long nextOffset() {
        return firstOffset + recordCount;
    }
}
