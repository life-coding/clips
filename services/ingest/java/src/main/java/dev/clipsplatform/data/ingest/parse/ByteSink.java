package dev.clipsplatform.data.ingest.parse;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.Arrays;

/**
 * 자라는 바이트 버퍼. 레코드 바이트를 이어 붙이고 {@link #reset()}으로 비워 재사용한다.
 *
 * <p>왜 {@code ByteArrayOutputStream}이 아닌가: 그것은 메서드마다 동기화하고 {@code toByteArray}가 복사한다.
 * 데이터 경로는 배열을 그대로 Journal writer에 넘긴다 (AGENTS.md §5.6).
 *
 * <p>스레드 안전하지 않다. 한 번에 한 스레드만 쓴다(배치가 단계 사이를 넘어갈 때 큐가 순서를 보장한다).
 */
public final class ByteSink {

    private byte[] buf;
    private int len;

    /** 처음 용량으로 만든다. */
    public ByteSink(int initialCapacity) {
        buf = new byte[Math.max(16, initialCapacity)];
    }

    /** 비운다. 버퍼는 유지한다. */
    public void reset() {
        len = 0;
    }

    /** 쓴 바이트 수. */
    public int length() {
        return len;
    }

    /** 길이를 줄인다(쓴 것을 되돌린다). */
    void truncate(int newLen) {
        len = newLen;
    }

    /** 용량. 풀에 돌려줄지 정할 때 쓴다. */
    public int capacity() {
        return buf.length;
    }

    /**
     * 내부 배열. <b>복사하지 않는다</b> — {@code [0, length())}만 의미가 있고, 다음 쓰기에서 배열이 바뀔 수 있다.
     */
    @SuppressFBWarnings(value = "EI_EXPOSE_REP", justification = "레코드 바이트를 복사 없이 Journal writer에 넘기려는 설계다")
    public byte[] array() {
        return buf;
    }

    /** 뒤에 {@code n}바이트 자리를 보장한다. */
    void ensure(int n) {
        if (buf.length - len < n) {
            long want = Math.max((long) buf.length * 2, (long) len + n);
            if (want > Integer.MAX_VALUE - 8) {
                throw new IllegalStateException("버퍼가 상한을 넘는다: " + want);
            }
            buf = Arrays.copyOf(buf, (int) want);
        }
    }

    /** 뒤에 {@code n}바이트 빈자리를 만들고 그 시작 위치를 돌려준다. */
    public int grow(int n) {
        ensure(n);
        int at = len;
        len += n;
        return at;
    }

    void put(byte b) {
        ensure(1);
        buf[len++] = b;
    }

    /** {@code src[off, off+n)}을 뒤에 붙인다. */
    public void put(byte[] src, int off, int n) {
        ensure(n);
        System.arraycopy(src, off, buf, len, n);
        len += n;
    }

    void putVarint(long v) {
        ensure(10);
        while ((v & ~0x7FL) != 0) {
            buf[len++] = (byte) ((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        buf[len++] = (byte) v;
    }

    void putFixed64(long v) {
        ensure(8);
        for (int i = 0; i < 8; i++) {
            buf[len++] = (byte) (v >>> (8 * i));
        }
    }

    /** protobuf 태그(번호 ≤ 15이면 1바이트). */
    void putTag(int number, int wireType) {
        putVarint(((long) number << 3) | wireType);
    }
}
