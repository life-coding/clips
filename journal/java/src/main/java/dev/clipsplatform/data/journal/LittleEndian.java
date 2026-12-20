package dev.clipsplatform.data.journal;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;

/**
 * {@code byte[]}에 리틀 엔디언 정수를 읽고 쓴다 ({@code spec/journal/segment-format.md} §1).
 *
 * <p>왜 {@link java.nio.ByteBuffer}가 아닌가: writer는 블록·헤더 버퍼를 {@code byte[]}로 재사용하고
 * 크기가 바뀌면 배열을 갈아 끼운다. 배열마다 {@code ByteBuffer.wrap}을 다시 들고 다니는 것보다
 * {@link VarHandle} 하나로 배열 위치에 바로 쓰는 쪽이 할당이 없고 단순하다.
 *
 * <p>상태가 없고 스레드 안전하다.
 */
final class LittleEndian {

    private static final VarHandle SHORT =
            MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle INT =
            MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LONG =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private LittleEndian() {}

    static void putShort(byte[] b, int off, int v) {
        SHORT.set(b, off, (short) v);
    }

    static void putInt(byte[] b, int off, int v) {
        INT.set(b, off, v);
    }

    static void putLong(byte[] b, int off, long v) {
        LONG.set(b, off, v);
    }

    static int getInt(byte[] b, int off) {
        return (int) INT.get(b, off);
    }
}
