package dev.clipsplatform.data.journal;

import java.util.Arrays;

/**
 * LZ4 <b>raw block</b> 압축기 ({@code spec/journal/segment-format.md} §4.4).
 *
 * <h2>왜 lz4-java를 쓰지 않고 직접 썼는가</h2>
 *
 * <ul>
 *   <li><b>할당.</b> lz4-java의 compressor는 {@code compress} 호출마다 해시 테이블(16KiB)을 새로
 *       만든다. 블록마다 할당이 생긴다. Go writer는 {@code lz4.Compressor}를 재사용해 그것을 없앴고
 *       (codec.go), C4는 "쓰기 핫패스에서 레코드마다 할당하지 않는다"를 요구한다. 여기서는 테이블을
 *       객체에 두고 재사용한다.
 *   <li><b>결정성.</b> lz4-java의 {@code fastestInstance}는 JNI·Unsafe·safe 구현 중 하나를 런타임에
 *       고른다. 언어 호환 픽스처를 바이트 단위로 비교하려면 출력이 기계마다 같아야 한다. JDK 25에서
 *       Unsafe 메모리 접근은 경고도 낸다.
 * </ul>
 *
 * <p>압축 해제는 여전히 lz4-java({@link BlockCodec})다. 형식이 같다는 근거는 테스트다:
 * {@code Lz4BlockCompressorTest}가 lz4-java로 풀어 원본과 비교하고, Go 쪽
 * {@code TestJavaWrittenFixture}가 pierrec/lz4로 풀어 같은 레코드가 나오는지 본다. 압축 바이트가
 * Go와 같을 필요는 없다(C4 산출물 1).
 *
 * <h2>알고리즘</h2>
 *
 * <p>LZ4 참조 구현의 단일 패스 greedy 탐색과 같다: 4바이트 해시로 후보를 찾고, 앞뒤로 늘리고,
 * 실패가 이어지면 보폭을 넓힌다. 형식 제약(LZ4 Block Format)을 지킨다: 마지막 5바이트는 literal,
 * 마지막 match는 블록 끝에서 12바이트 이상 앞에서 시작, offset은 1..65535.
 *
 * <p>스레드 안전하지 않다(테이블을 재사용한다). writer가 자기 잠금 안에서만 쓴다.
 */
final class Lz4BlockCompressor {

    private static final int MIN_MATCH = 4;
    private static final int LAST_LITERALS = 5;
    private static final int MF_LIMIT = 12;
    private static final int MIN_LENGTH = MF_LIMIT + 1;
    private static final int MAX_DISTANCE = 65_535;
    private static final int RUN_MASK = 15;

    /** 참조 구현의 기본 메모리(16KiB = int 4096개)와 같은 크기. */
    private static final int HASH_LOG = 12;

    /** 실패할 때 보폭을 넓히는 속도. 참조 구현의 {@code LZ4_skipTrigger}. */
    private static final int SKIP_TRIGGER = 6;

    private final int[] table = new int[1 << HASH_LOG];

    /** {@code n}바이트 입력의 최악 압축 크기 (참조 구현 {@code LZ4_COMPRESSBOUND}). */
    static int maxCompressedLength(int n) {
        return n + n / 255 + 16;
    }

    /**
     * {@code src[srcOff, srcOff+srcLen)}을 압축해 {@code dst[dstOff..]}에 쓴다.
     *
     * @param dst {@link #maxCompressedLength}(srcLen)바이트 이상의 자리가 있어야 한다
     * @return 압축한 바이트 수
     */
    int compress(byte[] src, int srcOff, int srcLen, byte[] dst, int dstOff) {
        int end = srcOff + srcLen;
        int anchor = srcOff;
        int d = dstOff;

        if (srcLen >= MIN_LENGTH) {
            // 이전 블록의 위치가 남아 있으면 엉뚱한 후보를 잡는다. 아래 검사(read32 비교)가 틀린
            // match를 막기는 하지만, 범위 밖 위치를 읽지 않도록 비운다. 16KiB memset이라 블록당 무시할 만하다.
            Arrays.fill(table, -1);
            int matchStartLimit = end - MF_LIMIT; // 이 위치까지(포함) match가 시작할 수 있다
            int matchEndLimit = end - LAST_LITERALS; // match는 여기를 넘어 끝날 수 없다

            table[hash(read32(src, srcOff))] = 0;
            int ip = srcOff + 1;
            int searchNb = 1 << SKIP_TRIGGER;

            outer:
            while (true) {
                int ref;
                while (true) {
                    if (ip > matchStartLimit) {
                        break outer;
                    }
                    int seq = read32(src, ip);
                    int h = hash(seq);
                    int candidate = table[h];
                    table[h] = ip - srcOff;
                    if (candidate >= 0) {
                        int c = candidate + srcOff;
                        if (ip - c <= MAX_DISTANCE && read32(src, c) == seq) {
                            ref = c;
                            break;
                        }
                    }
                    ip += searchNb++ >>> SKIP_TRIGGER;
                }
                searchNb = 1 << SKIP_TRIGGER;

                // 뒤로 늘린다. anchor 앞(이미 내보낸 곳)이나 입력 앞으로는 가지 않는다.
                while (ip > anchor && ref > srcOff && src[ip - 1] == src[ref - 1]) {
                    ip--;
                    ref--;
                }
                // 앞으로 늘린다. 마지막 5바이트는 literal로 남긴다.
                int matchLen = MIN_MATCH;
                while (ip + matchLen < matchEndLimit && src[ip + matchLen] == src[ref + matchLen]) {
                    matchLen++;
                }

                d = writeSequence(src, anchor, ip - anchor, ip - ref, matchLen, dst, d);
                ip += matchLen;
                anchor = ip;

                // 바로 앞 위치를 넣어 두면 다음 match를 더 잘 찾는다(참조 구현과 같은 요령).
                if (ip - 2 >= srcOff && ip - 2 <= matchStartLimit) {
                    table[hash(read32(src, ip - 2))] = ip - 2 - srcOff;
                }
            }
        }

        // 마지막 sequence: literal만.
        int litLen = end - anchor;
        int tokenPos = d++;
        d = writeLiteralLength(dst, tokenPos, d, litLen);
        System.arraycopy(src, anchor, dst, d, litLen);
        d += litLen;
        return d - dstOff;
    }

    private static int writeSequence(
            byte[] src, int litStart, int litLen, int offset, int matchLen, byte[] dst, int d) {
        int tokenPos = d++;
        d = writeLiteralLength(dst, tokenPos, d, litLen);
        System.arraycopy(src, litStart, dst, d, litLen);
        d += litLen;
        dst[d++] = (byte) offset;
        dst[d++] = (byte) (offset >>> 8);
        int ml = matchLen - MIN_MATCH;
        if (ml >= RUN_MASK) {
            dst[tokenPos] |= (byte) RUN_MASK;
            d = writeLengthExtension(dst, d, ml - RUN_MASK);
        } else {
            dst[tokenPos] |= (byte) ml;
        }
        return d;
    }

    /** token의 상위 4비트와 literal 길이 확장 바이트를 쓴다. */
    private static int writeLiteralLength(byte[] dst, int tokenPos, int d, int litLen) {
        if (litLen >= RUN_MASK) {
            dst[tokenPos] = (byte) (RUN_MASK << 4);
            return writeLengthExtension(dst, d, litLen - RUN_MASK);
        }
        dst[tokenPos] = (byte) (litLen << 4);
        return d;
    }

    private static int writeLengthExtension(byte[] dst, int d, int rest) {
        while (rest >= 255) {
            dst[d++] = (byte) 255;
            rest -= 255;
        }
        dst[d++] = (byte) rest;
        return d;
    }

    private static int read32(byte[] b, int off) {
        return LittleEndian.getInt(b, off);
    }

    private static int hash(int seq) {
        // 참조 구현의 LZ4_hash4: Knuth 곱셈 해시(2654435761).
        return (seq * -1640531535) >>> (32 - HASH_LOG);
    }
}
