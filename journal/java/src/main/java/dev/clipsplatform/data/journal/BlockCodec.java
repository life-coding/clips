package dev.clipsplatform.data.journal;

import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4SafeDecompressor;

/**
 * 블록 payload 압축 해제 ({@code spec/journal/segment-format.md} §4.4).
 *
 * <p>v0는 {@code none}(0)과 {@code LZ4}(1)만 읽는다. {@code zstd}(2)는 형식이 예약하지만
 * Go writer가 쓰지 않으므로(설정에서 거절한다) 여기서도 명확히 거절한다. 조용히 건너뛰면
 * 소비자가 데이터를 잃은 것을 모른다.
 *
 * <p>LZ4는 프레임이 아니라 <b>raw block</b>이다. 길이는 블록 헤더가 가지므로 프레임 헤더가
 * 필요 없고, 프레임 magic({@code 0x184D2204})이 보이면 형식 위반이다.
 *
 * <p><b>압축 폭탄 방어:</b> 출력 버퍼 크기가 상한이다. 호출자가 블록 헤더의
 * {@code uncompressed_len}을 상한과 비교한 뒤 그 길이만큼의 버퍼를 넘긴다. 이 클래스는
 * 길이 필드를 직접 받지 않는다 — 신뢰할 수 없는 길이로 할당하는 책임을 한 곳
 * ({@link SegmentReader})에 모은다 ({@code docs/coding-rules.md} §3.1).
 *
 * <p>이 클래스는 상태가 없다(lz4-java의 decompressor는 스레드 안전하다).
 */
final class BlockCodec {

    /**
     * lz4-java의 <b>safe</b> decompressor를 쓴다.
     *
     * <p>왜 fast가 아닌가: {@code LZ4FastDecompressor}는 출력 길이를 <b>미리 알고 있다고
     * 믿고</b> 범위 검사를 줄인다. 입력이 조작되면 그 전제가 깨진다. 여기서 읽는 바이트는
     * 디스크에서 온 것이고 공격자가 조작할 수 있다고 가정해야 하므로
     * ({@code docs/coding-rules.md} §3.1), 범위를 검사하고 예외를 던지는 safe 쪽을 쓴다.
     * 비용은 블록(64KiB~1MiB)당 한 번이라 레코드당으로 치면 무시할 수 있다.
     */
    private static final LZ4SafeDecompressor LZ4 = LZ4Factory.fastestInstance().safeDecompressor();

    private BlockCodec() {}

    /**
     * {@code src}의 한 구간을 {@code dst}에 풀어 넣는다.
     *
     * <p><b>{@code dstLen}이 기대 크기이자 상한이다.</b> 풀어낸 길이가 그것과 다르면
     * 손상으로 본다 (§4.4).
     *
     * @param codec 블록 헤더의 {@code compression}
     * @param src 압축된 payload를 담은 배열
     * @param srcOffset {@code src} 안 시작 위치
     * @param srcLen 압축된 바이트 수
     * @param dst 출력 버퍼. 최소 {@code dstLen}바이트여야 한다
     * @param dstLen 기대하는 압축 해제 후 바이트 수
     * @throws JournalFormatException 코덱을 모르거나 길이가 어긋나거나 LZ4 스트림이 깨졌을 때
     */
    static void decompress(int codec, byte[] src, int srcOffset, int srcLen, byte[] dst, int dstLen)
            throws JournalFormatException {
        if (dst.length < dstLen) {
            // 호출자의 실수다. 여기서 늘리면 상한의 의미가 없어진다.
            throw new JournalFormatException(
                    "출력 버퍼가 %d바이트인데 %d바이트를 요구했다".formatted(dst.length, dstLen));
        }
        switch (codec) {
            case SegmentFormat.COMPRESSION_NONE -> {
                if (srcLen != dstLen) {
                    throw new JournalFormatException(
                            "비압축 블록 길이 불일치: compressed_len=%d uncompressed_len=%d"
                                    .formatted(srcLen, dstLen));
                }
                System.arraycopy(src, srcOffset, dst, 0, dstLen);
            }
            case SegmentFormat.COMPRESSION_LZ4 -> decompressLz4(src, srcOffset, srcLen, dst, dstLen);
            case SegmentFormat.COMPRESSION_ZSTD -> throw new JournalFormatException(
                    "zstd 블록은 v0에서 읽을 수 없다 (spec/journal/segment-format.md §4.4). "
                            + "Go writer도 zstd를 쓰지 않으므로 이 세그먼트는 다른 구현이 쓴 것이다");
            default -> throw new JournalFormatException(
                    "모르는 압축 코덱 %s".formatted(SegmentFormat.compressionName(codec)));
        }
    }

    private static void decompressLz4(
            byte[] src, int srcOffset, int srcLen, byte[] dst, int dstLen)
            throws JournalFormatException {
        // 프레임이 흘러들어온 것을 먼저 잡는다. raw block만 허용하므로(§4.4) 프레임이면
        // 형식 위반이고, 그대로 풀면 쓰레기가 나온다.
        if (srcLen >= 4 && looksLikeLz4Frame(src, srcOffset)) {
            throw new JournalFormatException(
                    "LZ4 프레임 magic이 보인다. 형식은 raw block이다 "
                            + "(spec/journal/segment-format.md §4.4)");
        }
        int written;
        try {
            written = LZ4.decompress(src, srcOffset, srcLen, dst, 0, dstLen);
        } catch (RuntimeException e) {
            // lz4-java는 범위를 벗어나는 스트림에 LZ4Exception(RuntimeException)을 던진다.
            // 손상은 일상이므로 형식 예외로 바꿔 호출자가 블록 단위로 처리하게 한다.
            throw new JournalFormatException(
                    "LZ4 블록 압축 해제 실패(%d -> %d바이트)".formatted(srcLen, dstLen), e);
        }
        if (written != dstLen) {
            throw new JournalFormatException(
                    "LZ4 압축 해제 결과 %d바이트, uncompressed_len=%d".formatted(written, dstLen));
        }
    }

    /** LZ4 프레임 magic {@code 0x184D2204}을 리틀 엔디언으로 검사한다. */
    private static boolean looksLikeLz4Frame(byte[] src, int offset) {
        return (src[offset] & 0xFF) == 0x04
                && (src[offset + 1] & 0xFF) == 0x22
                && (src[offset + 2] & 0xFF) == 0x4D
                && (src[offset + 3] & 0xFF) == 0x18;
    }
}
