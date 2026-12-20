package dev.clipsplatform.data.journal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4SafeDecompressor;
import org.junit.jupiter.api.Test;

/**
 * 손으로 쓴 LZ4 raw block 압축기가 <b>표준 LZ4로 풀리는지</b> 본다 (C4 산출물 1: 손으로 구현하면 해제 결과가
 * 같음을 테스트로 보인다). 해제는 두 가지로 한다: lz4-java의 safe decompressor(참조 구현의 포팅)와 reader가
 * 실제로 쓰는 {@link BlockCodec}. Go(pierrec/lz4) 쪽 해제는 Go {@code TestJavaWrittenFixture}가 본다.
 */
class Lz4BlockCompressorTest {

    private static final LZ4SafeDecompressor REFERENCE = LZ4Factory.safeInstance().safeDecompressor();

    private final Lz4BlockCompressor compressor = new Lz4BlockCompressor();

    private void assertRoundTrip(byte[] input) throws JournalFormatException {
        // dst 앞에 쓰레기를 둬서 dstOff를 제대로 쓰는지도 본다.
        int prefix = 7;
        byte[] dst = new byte[prefix + Lz4BlockCompressor.maxCompressedLength(input.length)];
        Arrays.fill(dst, (byte) 0x5A);
        int n = compressor.compress(input, 0, input.length, dst, prefix);
        assertTrue(n <= Lz4BlockCompressor.maxCompressedLength(input.length), "상한을 넘었다");

        byte[] restored = new byte[input.length];
        int written = REFERENCE.decompress(dst, prefix, n, restored, 0, input.length);
        assertEquals(input.length, written, "참조 해제 길이");
        assertArrayEquals(input, restored, "참조 해제 결과");

        byte[] viaCodec = new byte[input.length];
        if (input.length > 0) {
            byte[] payload = Arrays.copyOfRange(dst, prefix, prefix + n);
            BlockCodec.decompress(SegmentFormat.COMPRESSION_LZ4, payload, 0, n, viaCodec, input.length);
            assertArrayEquals(input, viaCodec, "BlockCodec 해제 결과");
        }
    }

    @Test
    void shortInputsAreAllLiterals() throws Exception {
        for (int len = 0; len <= 40; len++) {
            byte[] input = new byte[len];
            Arrays.fill(input, (byte) 'a'); // 반복이라 match 후보가 많다 — 끝 제약을 어기기 쉬운 모양이다
            assertRoundTrip(input);
        }
    }

    @Test
    void realisticLogBlock() throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; sb.length() < 256 << 10; i++) {
            sb.append(WriterTestSupport.rawLineFor(i)).append('\n');
        }
        byte[] input = sb.toString().getBytes(StandardCharsets.UTF_8);
        assertRoundTrip(input);
        byte[] dst = new byte[Lz4BlockCompressor.maxCompressedLength(input.length)];
        int n = compressor.compress(input, 0, input.length, dst, 0);
        assertTrue(n < input.length / 3, () -> "로그 줄은 3배 이상 줄어야 한다: %d -> %d".formatted(input.length, n));
    }

    @Test
    void randomAndMixedInputs() throws Exception {
        Random random = new Random(42);
        for (int round = 0; round < 200; round++) {
            int len = random.nextInt(1 << (4 + round % 14));
            byte[] input = new byte[len];
            switch (round % 4) {
                case 0 -> random.nextBytes(input); // 압축 안 됨
                case 1 -> { // 작은 알파벳: 짧은 match가 많다
                    for (int i = 0; i < len; i++) {
                        input[i] = (byte) ('a' + random.nextInt(3));
                    }
                }
                case 2 -> { // 긴 반복(긴 match 길이 확장 바이트)
                    Arrays.fill(input, (byte) 7);
                }
                default -> { // 64KiB 넘게 떨어진 반복(offset 상한)
                    byte[] chunk = new byte[1000];
                    random.nextBytes(chunk);
                    for (int i = 0; i < len; i++) {
                        input[i] = (i / 70_000) % 2 == 0 ? chunk[i % chunk.length] : (byte) random.nextInt();
                    }
                }
            }
            assertRoundTrip(input);
        }
    }

    @Test
    void reusedCompressorHasNoStateLeak() throws Exception {
        // 같은 객체로 다른 블록을 연달아 압축해도 앞 블록의 해시 테이블이 끼어들지 않는다.
        byte[] a = WriterTestSupport.rawLineFor(1).repeat(50).getBytes(StandardCharsets.UTF_8);
        byte[] b = WriterTestSupport.rawLineFor(2).repeat(10).getBytes(StandardCharsets.UTF_8);
        assertRoundTrip(a);
        assertRoundTrip(b);
        assertRoundTrip(a);
        // 결정적이다: 같은 입력이면 같은 바이트(언어 호환 픽스처의 바이트 비교가 기댄다).
        byte[] d1 = new byte[Lz4BlockCompressor.maxCompressedLength(a.length)];
        byte[] d2 = new byte[d1.length];
        int n1 = compressor.compress(a, 0, a.length, d1, 0);
        compressor.compress(b, 0, b.length, d2, 0);
        int n2 = compressor.compress(a, 0, a.length, d2, 0);
        assertEquals(n1, n2);
        assertArrayEquals(Arrays.copyOf(d1, n1), Arrays.copyOf(d2, n2));
    }

    @Test
    void compressesSubrangeOfLargerArray() throws Exception {
        byte[] big = WriterTestSupport.rawLineFor(3).repeat(20).getBytes(StandardCharsets.UTF_8);
        int off = 100;
        int len = big.length - 200;
        byte[] dst = new byte[Lz4BlockCompressor.maxCompressedLength(len)];
        int n = compressor.compress(big, off, len, dst, 0);
        byte[] restored = new byte[len];
        REFERENCE.decompress(dst, 0, n, restored, 0, len);
        assertArrayEquals(Arrays.copyOfRange(big, off, off + len), restored);
    }
}
