package dev.clipsplatform.data.store.clickhouse.http;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * ClickHouse RowBinary 응답을 스트림에서 읽는다. 결과를 힙에 모두 올리지 않기 위해 행 단위로 읽는다
 * (query-engine.md §3.7·§4).
 *
 * <p>서버가 보낸 바이트라도 길이를 믿지 않는다 — 문자열·컬렉션 길이에 상한을 둔다.
 *
 * <p>스레드 안전하지 않다.
 */
public final class RowBinaryReader {

    /** 문자열 하나의 상한. 저장된 원본(raw) 한 건의 상한(Journal 레코드 1MiB)보다 넉넉하다. */
    public static final int MAX_STRING_BYTES = 4 << 20;
    /** Map·Array 원소 수 상한. */
    public static final int MAX_ELEMENTS = 1 << 16;

    private final InputStream in;
    private final byte[] buffer = new byte[64 << 10];
    private int position;
    private int limit;

    public RowBinaryReader(InputStream in) {
        this.in = in;
    }

    /** 더 읽을 것이 있는가(다음 행이 있는가). */
    public boolean hasMore() throws IOException {
        return fill(1);
    }

    public int readByte() throws IOException {
        require(1);
        return buffer[position++] & 0xFF;
    }

    public boolean readBool() throws IOException {
        return readByte() != 0;
    }

    /** Nullable 표지를 읽는다. NULL이면 true(값이 뒤따르지 않는다). */
    public boolean readIsNull() throws IOException {
        return readByte() != 0;
    }

    public int readInt32() throws IOException {
        require(4);
        int v = (buffer[position] & 0xFF) | (buffer[position + 1] & 0xFF) << 8
                | (buffer[position + 2] & 0xFF) << 16 | (buffer[position + 3] & 0xFF) << 24;
        position += 4;
        return v;
    }

    public long readInt64() throws IOException {
        require(8);
        long v = 0;
        for (int i = 7; i >= 0; i--) {
            v = (v << 8) | (buffer[position + i] & 0xFFL);
        }
        position += 8;
        return v;
    }

    /** UInt64. 부호 비트까지 그대로 long에 담는다. */
    public long readUInt64() throws IOException {
        return readInt64();
    }

    /** UInt32를 long으로. */
    public long readUInt32() throws IOException {
        return readInt32() & 0xFFFFFFFFL;
    }

    public double readFloat64() throws IOException {
        return Double.longBitsToDouble(readInt64());
    }

    public long readVarUInt() throws IOException {
        long result = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            int b = readByte();
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return result;
            }
        }
        throw new IOException("LEB128 값이 너무 길다");
    }

    public String readString() throws IOException {
        int n = length(MAX_STRING_BYTES);
        if (n <= buffer.length) {
            require(n);
            String s = new String(buffer, position, n, StandardCharsets.UTF_8);
            position += n;
            return s;
        }
        return new String(readBytes(n), StandardCharsets.UTF_8);
    }

    /** String 컬럼을 바이트로(원본 raw). */
    public byte[] readStringBytes() throws IOException {
        return readBytes(length(MAX_STRING_BYTES));
    }

    /** Map·Array 원소 수. */
    public int readCount() throws IOException {
        return length(MAX_ELEMENTS);
    }

    /** IPv6 컬럼 값 16바이트. */
    public byte[] readIpv6() throws IOException {
        return readBytes(16);
    }

    /** 바이트를 건너뛴다. */
    public void skip(int n) throws IOException {
        int left = n;
        while (left > 0) {
            if (!fill(1)) {
                throw new EOFException();
            }
            int step = Math.min(left, limit - position);
            position += step;
            left -= step;
        }
    }

    private int length(int max) throws IOException {
        long n = readVarUInt();
        if (n < 0 || n > max) {
            throw new IOException("길이가 상한을 넘는다: " + n + " > " + max);
        }
        return (int) n;
    }

    private byte[] readBytes(int n) throws IOException {
        byte[] out = new byte[n];
        int copied = 0;
        while (copied < n) {
            if (!fill(1)) {
                throw new EOFException();
            }
            int step = Math.min(n - copied, limit - position);
            System.arraycopy(buffer, position, out, copied, step);
            position += step;
            copied += step;
        }
        return out;
    }

    private void require(int n) throws IOException {
        if (!fill(n)) {
            throw new EOFException("응답이 행 중간에서 끝났다");
        }
    }

    private boolean fill(int n) throws IOException {
        if (limit - position >= n) {
            return true;
        }
        if (position > 0) {
            System.arraycopy(buffer, position, buffer, 0, limit - position);
            limit -= position;
            position = 0;
        }
        while (limit < n) {
            int read = in.read(buffer, limit, buffer.length - limit);
            if (read < 0) {
                return false;
            }
            limit += read;
        }
        return true;
    }
}
