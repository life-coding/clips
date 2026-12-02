package dev.clipsplatform.data.store.clickhouse.http;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.Arrays;

/**
 * ClickHouse RowBinary 형식으로 값을 쌓는 재사용 버퍼.
 *
 * <p>데이터 경로(store-clickhouse의 insert)에서 쓴다. 이벤트마다 객체·문자열을 만들지 않도록
 * (AGENTS.md §5.6) {@link CharSequence}를 직접 UTF-8로 쓰고, 버퍼는 {@link #reset()}으로 다시 쓴다.
 *
 * <p>형식: 정수·실수는 little-endian, 문자열은 LEB128 길이 + 바이트, Nullable은 앞에 1바이트(1이면 NULL),
 * LowCardinality는 밑 타입과 같고, Map·Array는 LEB128 개수 + 원소다. IPv6는 16바이트 네트워크 순서다.
 *
 * <p>스레드 안전하지 않다. writer 하나가 하나를 쓴다.
 */
public final class RowBinaryBuffer {

    /** 버퍼가 이보다 커지지 않는다. 배치 바이트 상한(C3 R12, 32MiB)의 두 배다. */
    public static final int MAX_CAPACITY = 64 << 20;

    private static final byte[] IPV4_MAPPED_PREFIX = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff};

    private byte[] bytes;
    private int length;

    public RowBinaryBuffer(int initialCapacity) {
        this.bytes = new byte[Math.max(64, initialCapacity)];
    }

    /** 처음으로 되돌린다. 버퍼는 그대로 둔다. */
    public void reset() {
        length = 0;
    }

    /** 쓴 바이트 수. */
    public int length() {
        return length;
    }

    /** 밑 배열. {@link #length()}까지만 뜻이 있다. 다음 쓰기에서 바뀔 수 있다. */
    @SuppressFBWarnings(value = "EI_EXPOSE_REP",
            justification = "insert 본문으로 복사 없이 넘기려고 밑 배열을 그대로 준다. 재사용 버퍼라 사본을 만들면 배치마다 수 MiB를 할당한다")
    public byte[] array() {
        return bytes;
    }

    /** 지금까지 쓴 것 뒤를 {@code mark}로 잘라 낸다(한 행을 쓰다 거절할 때 되돌리기). */
    public void truncate(int mark) {
        if (mark < 0 || mark > length) {
            throw new IllegalArgumentException("잘못된 위치: " + mark);
        }
        length = mark;
    }

    /** 다른 버퍼의 {@code [from, to)}를 붙인다. */
    public void append(RowBinaryBuffer other, int from, int to) {
        if (from < 0 || to < from || to > other.length) {
            throw new IllegalArgumentException("잘못된 범위: " + from + ".." + to);
        }
        int count = to - from;
        ensure(count);
        System.arraycopy(other.bytes, from, bytes, length, count);
        length += count;
    }

    public void writeByte(int value) {
        ensure(1);
        bytes[length++] = (byte) value;
    }

    public void writeBool(boolean value) {
        writeByte(value ? 1 : 0);
    }

    /** Nullable 표지: NULL이 아니다. */
    public void notNull() {
        writeByte(0);
    }

    /** Nullable 표지: NULL이다(값은 쓰지 않는다). */
    public void writeNull() {
        writeByte(1);
    }

    public void writeInt32(int value) {
        ensure(4);
        bytes[length++] = (byte) value;
        bytes[length++] = (byte) (value >>> 8);
        bytes[length++] = (byte) (value >>> 16);
        bytes[length++] = (byte) (value >>> 24);
    }

    public void writeInt64(long value) {
        ensure(8);
        for (int i = 0; i < 8; i++) {
            bytes[length++] = (byte) (value >>> (8 * i));
        }
    }

    public void writeFloat64(double value) {
        writeInt64(Double.doubleToRawLongBits(value));
    }

    /** LEB128 부호 없는 정수(문자열 길이, Map·Array 개수). */
    public void writeVarUInt(long value) {
        long v = value;
        while ((v & ~0x7FL) != 0) {
            writeByte((int) ((v & 0x7F) | 0x80));
            v >>>= 7;
        }
        writeByte((int) v);
    }

    /** 이미 UTF-8인 바이트를 String으로 쓴다. */
    public void writeBytes(byte[] value, int offset, int count) {
        writeVarUInt(count);
        ensure(count);
        System.arraycopy(value, offset, bytes, length, count);
        length += count;
    }

    /**
     * {@link CharSequence}를 UTF-8 String으로 쓴다. 문자열 객체를 만들지 않는다.
     *
     * <p>짝이 맞지 않는 서로게이트는 U+FFFD로 바꾼다({@link String#getBytes}와 같은 처리). 입력은 장비 로그라
     * 적대적이라고 가정한다.
     */
    public void writeString(CharSequence value) {
        int n = value.length();
        int utf8 = 0;
        for (int i = 0; i < n; i++) {
            char c = value.charAt(i);
            if (c < 0x80) {
                utf8 += 1;
            } else if (c < 0x800) {
                utf8 += 2;
            } else if (Character.isHighSurrogate(c) && i + 1 < n && Character.isLowSurrogate(value.charAt(i + 1))) {
                utf8 += 4;
                i++;
            } else {
                utf8 += 3;
            }
        }
        writeVarUInt(utf8);
        ensure(utf8);
        for (int i = 0; i < n; i++) {
            char c = value.charAt(i);
            if (c < 0x80) {
                bytes[length++] = (byte) c;
            } else if (c < 0x800) {
                bytes[length++] = (byte) (0xC0 | (c >> 6));
                bytes[length++] = (byte) (0x80 | (c & 0x3F));
            } else if (Character.isHighSurrogate(c) && i + 1 < n && Character.isLowSurrogate(value.charAt(i + 1))) {
                int cp = Character.toCodePoint(c, value.charAt(++i));
                bytes[length++] = (byte) (0xF0 | (cp >> 18));
                bytes[length++] = (byte) (0x80 | ((cp >> 12) & 0x3F));
                bytes[length++] = (byte) (0x80 | ((cp >> 6) & 0x3F));
                bytes[length++] = (byte) (0x80 | (cp & 0x3F));
            } else {
                char out = Character.isSurrogate(c) ? '�' : c;
                bytes[length++] = (byte) (0xE0 | (out >> 12));
                bytes[length++] = (byte) (0x80 | ((out >> 6) & 0x3F));
                bytes[length++] = (byte) (0x80 | (out & 0x3F));
            }
        }
    }

    /**
     * IP를 IPv6 컬럼 값(16바이트)으로 쓴다. IPv4(4바이트)는 IPv4-mapped({@code ::ffff:a.b.c.d})로 쓴다.
     *
     * @return 길이가 4·16이 아니어서 쓰지 못했으면 false (아무것도 쓰지 않았다)
     */
    public boolean writeIpv6(byte[] ip) {
        if (ip.length == 16) {
            ensure(16);
            System.arraycopy(ip, 0, bytes, length, 16);
            length += 16;
            return true;
        }
        if (ip.length == 4) {
            ensure(16);
            System.arraycopy(IPV4_MAPPED_PREFIX, 0, bytes, length, 12);
            System.arraycopy(ip, 0, bytes, length + 12, 4);
            length += 16;
            return true;
        }
        return false;
    }

    private void ensure(int more) {
        int needed = length + more;
        if (needed < 0 || needed > MAX_CAPACITY) {
            throw new IllegalStateException("RowBinary 버퍼 상한을 넘는다: " + MAX_CAPACITY);
        }
        if (needed > bytes.length) {
            bytes = Arrays.copyOf(bytes, Math.min(MAX_CAPACITY, Math.max(needed, bytes.length * 2)));
        }
    }
}
