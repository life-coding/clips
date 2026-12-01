package dev.clipsplatform.data.journal;

import java.nio.ByteBuffer;

/**
 * {@code .seg} 파일 맨 앞 64바이트 ({@code spec/journal/segment-format.md} §4.1).
 *
 * <p>불변 record다. 세그먼트를 열 때 한 번 읽으므로 핫 패스가 아니다.
 *
 * @param blockBytesTarget writer가 쓴 목표 블록 크기(바이트)
 * @param baseOffset 첫 레코드 offset
 * @param createdTimeUs 세그먼트 생성 시각(epoch 마이크로초, UTC)
 * @param compressionDefault 기본 압축 코덱. <b>블록은 자기 헤더를 따르므로 참고값이다</b>
 * @param segmentFlags 비트 0이 {@code SEALED}. 판단 기준은 꼬리 magic이다
 * @param writeAlignBytes 블록 시작 정렬 단위
 * @param fileSizeTarget 사전 할당 크기
 */
public record SegmentHeader(
        int blockBytesTarget,
        long baseOffset,
        long createdTimeUs,
        int compressionDefault,
        int segmentFlags,
        int writeAlignBytes,
        long fileSizeTarget) {

    /**
     * 버퍼의 {@code pos}에서 세그먼트 헤더를 읽는다.
     *
     * <p>검사 순서가 중요하다: magic → CRC → version → header_len. CRC를 먼저 봐야
     * "손상된 바이트가 우연히 모르는 버전으로 보이는" 경우를 버전 오류로 오해하지 않는다.
     *
     * <p>{@code format_version}이나 {@code header_len}이 모르는 값이면 <b>읽기를 거부한다</b>.
     * 하위 호환을 추측하지 않는다 (§10).
     *
     * @param buf 리틀 엔디언 버퍼
     * @param pos 절대 시작 위치
     * @return 읽은 헤더
     * @throws JournalFormatException magic·CRC·version이 맞지 않거나 버퍼가 짧을 때
     */
    public static SegmentHeader read(ByteBuffer buf, int pos) throws JournalFormatException {
        if (pos < 0 || pos + SegmentFormat.SEGMENT_HEADER_LEN > buf.limit()) {
            throw new JournalFormatException(
                    "세그먼트 헤더가 파일 범위를 넘는다: pos=%d, 파일 %d바이트".formatted(pos, buf.limit()));
        }
        long magic = buf.getLong(pos);
        if (magic != SegmentFormat.SEGMENT_MAGIC) {
            throw new JournalFormatException(
                    "세그먼트 magic이 JRNLSEG1이 아니다 (pos=%d)".formatted(pos));
        }
        int wantCrc = buf.getInt(pos + 60);
        int gotCrc = SegmentFormat.crc32c(buf, pos, 60, new java.util.zip.CRC32C());
        if (wantCrc != gotCrc) {
            throw new JournalFormatException(
                    "세그먼트 header_crc32c 불일치: 기록된 0x%08x, 계산한 0x%08x"
                            .formatted(wantCrc, gotCrc));
        }
        int version = SegmentFormat.u16(buf.getShort(pos + 8));
        if (version != SegmentFormat.FORMAT_VERSION) {
            throw new JournalFormatException(
                    "지원하지 않는 세그먼트 format_version=%d (이 빌드는 %d만 읽는다)"
                            .formatted(version, SegmentFormat.FORMAT_VERSION));
        }
        int headerLen = SegmentFormat.u16(buf.getShort(pos + 10));
        if (headerLen != SegmentFormat.SEGMENT_HEADER_LEN) {
            throw new JournalFormatException(
                    "지원하지 않는 세그먼트 header_len=%d (이 빌드는 %d만 읽는다)"
                            .formatted(headerLen, SegmentFormat.SEGMENT_HEADER_LEN));
        }
        return new SegmentHeader(
                buf.getInt(pos + 12),
                buf.getLong(pos + 16),
                buf.getLong(pos + 24),
                SegmentFormat.u8(buf.get(pos + 32)),
                SegmentFormat.u8(buf.get(pos + 33)),
                buf.getInt(pos + 36),
                buf.getLong(pos + 40));
    }

    /**
     * {@code SEALED} 비트를 본다.
     *
     * <p><b>세그먼트가 닫혔는지 판단할 때 이 값을 쓰지 마라.</b> 꼬리를 쓰고 비트를 세우기
     * 전에 죽으면 0으로 남는다. 판단 기준은 꼬리 magic이다 (§4.1). 이 값은 writer가
     * 남긴 힌트를 보일 때만 쓴다.
     */
    public boolean sealedBitSet() {
        return (segmentFlags & SegmentFormat.SEGMENT_FLAG_SEALED) != 0;
    }
}
