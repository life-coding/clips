package dev.clipsplatform.data.journal;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.zip.CRC32C;

/**
 * 세그먼트·블록·{@code .idx}·{@code head}·소비자 offset 파일의 <b>디스크 바이트 레이아웃</b>
 * 상수와 공통 연산.
 *
 * <p>기준은 {@code spec/journal/segment-format.md}이고, 이 클래스는 그 문서의 Java 번역이다.
 * Go 쪽 번역은 {@code journal/go/format} 패키지다. 레이아웃을 두 곳에 적으면 반드시
 * 어긋나므로, 양쪽이 같은 값을 쓰는지 {@code Crc32cVectorTest}와 언어 호환 테스트가 지킨다.
 *
 * <p>바이트 순서는 <b>리틀 엔디언</b>, 체크섬은 <b>CRC-32C</b>로 고정이다 (§1).
 *
 * <p>이 클래스는 상태가 없다. 모든 메서드가 스레드 안전하다.
 */
public final class SegmentFormat {

    private SegmentFormat() {}

    /**
     * 모든 파일 헤더에 쓰는 디스크 레이아웃 버전.
     *
     * <p>모르는 값을 만나면 reader는 하위 호환을 <b>추측하지 않고 거부한다</b> (§10).
     */
    public static final int FORMAT_VERSION = 1;

    /** {@code .seg} 파일 앞 8바이트: ASCII {@code JRNLSEG1} (§4.1). */
    public static final long SEGMENT_MAGIC = magic8("JRNLSEG1");

    /** 블록 앞 4바이트: ASCII {@code BLK1} (§4.2). */
    public static final int BLOCK_MAGIC = magic4("BLK1");

    /** 세그먼트 꼬리 앞 4바이트: ASCII {@code SGE1} (§4.5). */
    public static final int FOOTER_MAGIC = magic4("SGE1");

    /** {@code .idx} 앞 8바이트: ASCII {@code JRNLIDX1} (§5). */
    public static final long INDEX_MAGIC = magic8("JRNLIDX1");

    /** {@code head} 앞 8바이트: ASCII {@code JRNLHEAD} (§8). */
    public static final long HEAD_MAGIC = magic8("JRNLHEAD");

    /** 소비자 offset 파일 앞 8바이트: ASCII {@code JRNLOFFS} (§9). */
    public static final long OFFSET_MAGIC = magic8("JRNLOFFS");

    /** {@code written} 앞 8바이트: ASCII {@code JRNLWRTN} (§8.2). 나머지 레이아웃은 {@code head}와 같다. */
    public static final long WRITTEN_MAGIC = magic8("JRNLWRTN");

    // 고정 크기(바이트). segment-format.md의 각 표와 1:1로 대응한다.

    /** 세그먼트 헤더 길이 (§4.1). */
    public static final int SEGMENT_HEADER_LEN = 64;

    /** 블록 헤더 길이 (§4.2). */
    public static final int BLOCK_HEADER_LEN = 56;

    /** 세그먼트 꼬리 길이 (§4.5). */
    public static final int SEGMENT_FOOTER_LEN = 56;

    /** 색인 헤더 길이 (§5). */
    public static final int INDEX_HEADER_LEN = 32;

    /** 색인 항목 길이 (§5). */
    public static final int INDEX_ENTRY_LEN = 40;

    /** {@code head} 파일 길이 (§8). */
    public static final int HEAD_LEN = 56;

    /** 소비자 offset 파일 길이 (§9). */
    public static final int CONSUMER_OFFSET_LEN = 56;

    /** 블록 payload 안 레코드 하나의 앞머리: {@code u32 record_len | u32 record_crc32c} (§4.3). */
    public static final int RECORD_FRAME_LEN = 8;

    /**
     * 세그먼트 헤더 {@code segment_flags}의 비트 0.
     *
     * <p>이 비트는 꼬리를 지속시킨 <b>뒤</b> 세운다. 그래서 꼬리가 있는데도 0일 수 있다.
     * sealed 판단의 기준은 이 비트가 아니라 <b>꼬리 magic</b>이다 (§4.1).
     */
    public static final int SEGMENT_FLAG_SEALED = 1;

    /** 블록 payload 압축 코덱 {@code none} (§4.4). */
    public static final int COMPRESSION_NONE = 0;

    /** 블록 payload 압축 코덱 {@code LZ4} raw block (§4.4). */
    public static final int COMPRESSION_LZ4 = 1;

    /** 블록 payload 압축 코덱 {@code zstd} frame. v0는 읽지 않는다 (§4.4). */
    public static final int COMPRESSION_ZSTD = 2;

    // 형식이 정한 기본값과 한계값 (§7).

    /** 세그먼트 사전 할당 크기 기본값(256MiB). */
    public static final long DEFAULT_SEGMENT_BYTES = 256L << 20;

    /** 목표 블록 크기 기본값(256KiB). */
    public static final int DEFAULT_BLOCK_BYTES = 256 << 10;

    /** 목표 블록 크기의 하한(64KiB)과 상한(1MiB) — docs/architecture.md §4.3. */
    public static final int MIN_BLOCK_BYTES = 64 << 10;

    /** @see #MIN_BLOCK_BYTES */
    public static final int MAX_BLOCK_BYTES = 1 << 20;

    /** {@code record_len} 상한 기본값(1MiB). 이 값을 넘는 길이는 형식 위반이다 (§4.3). */
    public static final int DEFAULT_MAX_RECORD_BYTES = 1 << 20;

    /** 블록 시작 정렬 단위 기본값. RAID stripe에 맞추려면 키운다 (§4.1). */
    public static final int DEFAULT_WRITE_ALIGN_BYTES = 8;

    /**
     * {@code b}의 CRC-32C(Castagnoli) 체크섬을 부호 없는 32비트 값으로 돌려준다.
     *
     * <p>§1의 검증 벡터로 테스트한다. Go와 Java 구현이 같은 값을 내는지 먼저 확인하는 것이
     * 세그먼트를 주고받기 전 가장 싼 검사다 ({@code Crc32cVectorTest}).
     *
     * <p>{@link CRC32C}를 호출마다 새로 만든다. 레코드 CRC 검사는 핫 패스이지만 이 객체는
     * 필드가 {@code int} 하나뿐이라 TLAB 할당으로 끝나고, 재사용하면 스레드 안전성을
     * 잃는다. 핫 패스의 재사용은 {@link #crc32c(ByteBuffer, int, int, CRC32C)} 쪽을 쓴다.
     *
     * @param b 체크섬을 구할 바이트
     * @param offset 시작 위치
     * @param length 바이트 수
     * @return CRC-32C 값. {@code int}의 부호 비트까지 쓰는 raw 32비트다
     */
    public static int crc32c(byte[] b, int offset, int length) {
        CRC32C crc = new CRC32C();
        crc.update(b, offset, length);
        return (int) crc.getValue();
    }

    /**
     * {@link ByteBuffer}의 한 구간에 대한 CRC-32C를 구한다. {@code crc}를 재사용한다.
     *
     * <p>버퍼의 position·limit을 바꾸지 않는다(절대 위치로만 읽는다). 그래서 호출자가
     * 읽기 위치를 들고 있어도 안전하다.
     *
     * @param buf 읽을 버퍼
     * @param offset 버퍼 안 절대 시작 위치
     * @param length 바이트 수
     * @param crc 재사용할 체크섬 객체. 내부에서 {@link CRC32C#reset()}한다
     * @return CRC-32C 값
     */
    public static int crc32c(ByteBuffer buf, int offset, int length, CRC32C crc) {
        crc.reset();
        ByteBuffer slice = buf.duplicate();
        slice.limit(offset + length).position(offset);
        crc.update(slice);
        return (int) crc.getValue();
    }

    /**
     * {@code n}을 {@code align}의 배수로 올린다. 블록은 이 경계에서 시작한다 (§4.2).
     *
     * @param n 올릴 값. 음수가 아니어야 한다
     * @param align 정렬 단위. {@link #validWriteAlign}을 통과한 값이어야 한다
     * @return {@code align}의 배수로 올린 값
     */
    public static long align(long n, int align) {
        if (align <= 1) {
            return n;
        }
        long a = align;
        return (n + a - 1) / a * a;
    }

    /**
     * {@code v}를 {@code write_align_bytes}로 쓸 수 있는지 본다.
     *
     * <p>8의 배수이고 2의 거듭제곱이어야 한다. 잘못된 값으로 블록 위치를 계산하면
     * 세그먼트를 읽을 수 없으므로 세그먼트를 열 때 먼저 검사한다 (§4.1).
     *
     * @param v 검사할 값
     * @return 쓸 수 있으면 {@code true}
     */
    public static boolean validWriteAlign(int v) {
        return v >= 8 && v % 8 == 0 && (v & (v - 1)) == 0;
    }

    /**
     * 블록 헤더가 있어야 할 자리의 4바이트를 분류한다 (§4.5 "다음 4바이트로 상태를 판단한다").
     *
     * <p>4바이트가 안 되게 남았으면 파일의 끝이고, 사전 할당된 0 영역과 같게 다룬다.
     *
     * @param buf 읽을 버퍼
     * @param pos 버퍼 안 절대 위치
     * @return 분류 결과
     */
    public static Marker classifyMarker(ByteBuffer buf, long pos) {
        if (pos < 0 || pos + 4 > buf.limit()) {
            return Marker.ZERO;
        }
        int word = buf.getInt((int) pos);
        if (word == BLOCK_MAGIC) {
            return Marker.BLOCK;
        }
        if (word == FOOTER_MAGIC) {
            return Marker.SEALED;
        }
        if (word == 0) {
            return Marker.ZERO;
        }
        return Marker.CORRUPT;
    }

    /** 블록 영역의 다음 4바이트가 뜻하는 상태 (§4.5). */
    public enum Marker {
        /** 블록이 더 있다. */
        BLOCK,
        /** 여기서 꼬리가 시작한다. 세그먼트의 끝이다. */
        SEALED,
        /** 사전 할당된 0 영역. 쓰는 중인 세그먼트의 끝이다. */
        ZERO,
        /** 그 밖. 복구 절차가 여기서 끊는다. */
        CORRUPT
    }

    /** 압축 코덱 번호를 로그·도구 출력용 이름으로 바꾼다. 모르는 값도 숨기지 않는다. */
    public static String compressionName(int codec) {
        return switch (codec) {
            case COMPRESSION_NONE -> "none";
            case COMPRESSION_LZ4 -> "lz4";
            case COMPRESSION_ZSTD -> "zstd";
            default -> "unknown(" + codec + ")";
        };
    }

    /**
     * 리틀 엔디언으로 읽을 준비가 된 버퍼를 돌려준다.
     *
     * <p>형식이 리틀 엔디언 고정이므로(§1) 버퍼를 만드는 곳마다 이것을 거친다.
     * {@link ByteBuffer}의 기본값은 빅 엔디언이라 잊으면 전부 깨진다.
     */
    public static ByteBuffer littleEndian(ByteBuffer buf) {
        return buf.order(ByteOrder.LITTLE_ENDIAN);
    }

    /** 부호 없는 32비트 값을 {@code long}으로 올린다. 길이·개수 계산에서 음수를 없앤다. */
    public static long u32(int v) {
        return v & 0xFFFF_FFFFL;
    }

    /** 부호 없는 16비트 값을 {@code int}로 올린다. */
    public static int u16(short v) {
        return v & 0xFFFF;
    }

    /** 부호 없는 8비트 값을 {@code int}로 올린다. */
    public static int u8(byte v) {
        return v & 0xFF;
    }

    static long magic8(String ascii) {
        byte[] b = ascii.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        if (b.length != 8) {
            throw new IllegalArgumentException("magic은 8바이트여야 한다: " + ascii);
        }
        long v = 0;
        // 리틀 엔디언으로 읽은 값과 같게 만든다.
        for (int i = 7; i >= 0; i--) {
            v = (v << 8) | (b[i] & 0xFFL);
        }
        return v;
    }

    private static int magic4(String ascii) {
        byte[] b = ascii.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        if (b.length != 4) {
            throw new IllegalArgumentException("magic은 4바이트여야 한다: " + ascii);
        }
        int v = 0;
        for (int i = 3; i >= 0; i--) {
            v = (v << 8) | (b[i] & 0xFF);
        }
        return v;
    }
}
