package dev.clipsplatform.data.store.clickhouse.http;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** RowBinary 쓰기·읽기 왕복. ClickHouse 없이 돈다. */
class RowBinaryBufferTest {

    private static RowBinaryReader reader(RowBinaryBuffer buffer) {
        return new RowBinaryReader(new ByteArrayInputStream(Arrays.copyOf(buffer.array(), buffer.length())));
    }

    @Test
    void stringsAreUtf8() throws Exception {
        RowBinaryBuffer out = new RowBinaryBuffer(8);
        out.writeString(new StringBuilder("가a😀"));
        out.writeString("\uD800x"); // 짝 없는 서로게이트는 U+FFFD
        RowBinaryReader in = reader(out);
        assertEquals("가a😀", in.readString());
        assertEquals("�x", in.readString());
    }

    @Test
    void numbersAreLittleEndianAndVarintsRoundTrip() throws Exception {
        RowBinaryBuffer out = new RowBinaryBuffer(8);
        out.writeInt32(-2);
        out.writeInt64(Long.MIN_VALUE + 7);
        out.writeFloat64(-1.5);
        out.writeVarUInt(300);
        assertEquals((byte) 0xFE, out.array()[0]);
        RowBinaryReader in = reader(out);
        assertEquals(-2, in.readInt32());
        assertEquals(Long.MIN_VALUE + 7, in.readInt64());
        assertEquals(-1.5, in.readFloat64());
        assertEquals(300, in.readVarUInt());
        assertFalse(in.hasMore());
    }

    @Test
    void ipv4IsStoredAsMappedIpv6() throws Exception {
        RowBinaryBuffer out = new RowBinaryBuffer(8);
        out.writeIpv6(new byte[] {(byte) 192, 0, 2, 1});
        assertFalse(out.writeIpv6(new byte[5]));
        assertArrayEquals(new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff, (byte) 192, 0, 2, 1},
                reader(out).readIpv6());
    }

    @Test
    void readerRejectsHostileLengths() {
        RowBinaryBuffer out = new RowBinaryBuffer(8);
        out.writeVarUInt(RowBinaryReader.MAX_STRING_BYTES + 1L);
        assertThrows(IOException.class, () -> reader(out).readString());
    }
}
