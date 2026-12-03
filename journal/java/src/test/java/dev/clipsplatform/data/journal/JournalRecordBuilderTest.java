package dev.clipsplatform.data.journal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * 레코드 인코더가 reader 디코더와 왕복하는지, 그리고 Go {@code proto.Marshal}과 같은 바이트 규칙을 따르는지
 * 본다. Go 생성 코드와의 바이트 비교 자체는 Go {@code TestJavaWrittenFixture}가 한다.
 */
class JournalRecordBuilderTest {

    private static JournalRecordView decode(byte[] bytes) throws JournalFormatException {
        JournalRecordView view = new JournalRecordView();
        new JournalRecordDecoder().decode(bytes, 0, bytes.length, view);
        return view;
    }

    @Test
    void roundTripsEveryValueType() throws Exception {
        JournalRecordBuilder b = new JournalRecordBuilder();
        for (int i : new int[] {0, 1, 63, 64, 127, 128, 300}) {
            byte[] bytes = WriterTestSupport.fixtureRecord(b, i).toByteArray();
            WriterTestSupport.assertFixtureRecord(i, decode(bytes));
        }
    }

    @Test
    void reuseAfterResetLeavesNoTrace() throws Exception {
        JournalRecordBuilder b = new JournalRecordBuilder();
        WriterTestSupport.fixtureRecord(b, 5).toByteArray();
        b.reset().eventTimeUs(9).addInt64(1, 2);
        JournalRecordView v = decode(b.toByteArray());
        assertEquals(9, v.eventTimeUs());
        assertEquals(0, v.rawLength());
        assertEquals(1, v.fieldCount());
        assertEquals(0, v.siteId());
    }

    @Test
    void followsProto3DefaultOmissionAndOneofPresence() throws Exception {
        JournalRecordBuilder b = new JournalRecordBuilder();
        // 0인 스칼라는 생략, oneof 값은 0이어도 쓴다, 빈 목록도 Field에 담긴다.
        byte[] bytes = b.reset()
                .eventTimeUs(1)
                .addInt64(5, 0)
                .addBool(6, false)
                .beginInt64List(7)
                .beginStringList(8)
                .toByteArray();
        byte[] expected = {
            0x08, 0x01, // event_time_us = 1
            0x5a, 0x04, 0x08, 0x05, 0x18, 0x00, // Field{field_id 5, i64 0}
            0x5a, 0x04, 0x08, 0x06, 0x28, 0x00, // Field{field_id 6, b false}
            0x5a, 0x04, 0x08, 0x07, 0x4a, 0x00, // Field{field_id 7, i64_list {}}
            0x5a, 0x04, 0x08, 0x08, 0x42, 0x00, // Field{field_id 8, str_list {}}
        };
        assertArrayEquals(expected, bytes);
    }

    /**
     * 회귀: 필드 배열이 커지는 자리(초기 16칸, 그다음 32칸)에 i64·f64·bool·ts 필드가 오면 값이 새 배열에 들어가야 한다.
     * 예전에는 {@code longs[addField(...)] = v}가 배열 참조를 먼저 평가해(JLS 15.26.1) 17번째 필드에서
     * ArrayIndexOutOfBoundsException이 났다.
     */
    @Test
    void scalarFieldsSurviveArrayGrowth() throws Exception {
        for (int kind = 0; kind < 4; kind++) {
            JournalRecordBuilder b = new JournalRecordBuilder().eventTimeUs(1);
            for (int id = 1; id <= 40; id++) {
                switch (kind) {
                    case 0 -> b.addInt64(id, id * 1_000_003L);
                    case 1 -> b.addDouble(id, id + 0.25);
                    case 2 -> b.addBool(id, id % 2 == 0);
                    default -> b.addTimestampMicros(id, 1_700_000_000_000_000L + id);
                }
            }
            JournalRecordView v = decode(b.toByteArray());
            assertEquals(40, v.fieldCount(), "kind " + kind);
            for (int id = 1; id <= 40; id++) {
                FieldView f = v.findField(id);
                switch (kind) {
                    case 0 -> assertEquals(id * 1_000_003L, f.longValue(), "i64 " + id);
                    case 1 -> assertEquals(id + 0.25, f.doubleValue(), "f64 " + id);
                    case 2 -> assertEquals(id % 2 == 0, f.booleanValue(), "bool " + id);
                    default -> assertEquals(1_700_000_000_000_000L + id, f.longValue(), "ts " + id);
                }
            }
        }
    }

    @Test
    void negativeAndUnsignedValues() throws Exception {
        JournalRecordBuilder b = new JournalRecordBuilder();
        b.reset().eventTimeUs(-5).tenantId(-1).deviceId(-1L).addInt64(1, Long.MIN_VALUE)
                .beginInt64List(2).addInt64ListValue(-1).addInt64ListValue(Long.MAX_VALUE);
        JournalRecordView v = decode(b.toByteArray());
        assertEquals(-5, v.eventTimeUs());
        assertEquals(-1, v.tenantId()); // u32 최대값
        assertEquals(-1L, v.deviceId()); // u64 최대값
        assertEquals(Long.MIN_VALUE, v.findField(1).longValue());
        assertEquals(-1L, v.findField(2).int64ListValue(0));
        assertEquals(Long.MAX_VALUE, v.findField(2).int64ListValue(1));
    }

    @Test
    void referencesCallerBytesWithoutCopy() throws Exception {
        byte[] buf = "xxhelloyy".getBytes(StandardCharsets.UTF_8);
        JournalRecordBuilder b = new JournalRecordBuilder();
        b.reset().eventTimeUs(1).raw(buf, 2, 5).addString(3, buf, 2, 5)
                .beginStringList(4).addStringListValue(buf, 0, 2).addStringListValue("😀");
        JournalRecordView v = decode(b.toByteArray());
        assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), v.rawBytes());
        assertEquals("hello", v.findField(3).stringValue());
        assertEquals("xx", v.findField(4).stringListValue(0));
        assertEquals("😀", v.findField(4).stringListValue(1));
    }

    @Test
    void rejectsInvalidUtf8AndBadInput() {
        JournalRecordBuilder b = new JournalRecordBuilder();
        byte[] bad = {(byte) 'a', (byte) 0xC3}; // 잘린 2바이트 문자
        assertThrows(IllegalArgumentException.class, () -> b.addString(1, bad, 0, bad.length));
        byte[] overlong = {(byte) 0xC0, (byte) 0x80};
        assertThrows(IllegalArgumentException.class, () -> b.addString(1, overlong, 0, 2));
        byte[] surrogate = {(byte) 0xED, (byte) 0xA0, (byte) 0x80};
        assertThrows(IllegalArgumentException.class, () -> b.addString(1, surrogate, 0, 3));
        assertThrows(IllegalArgumentException.class, () -> b.addString(1, "a\uD800b"));
        assertThrows(IllegalArgumentException.class, () -> b.addInt64(0, 1));
        assertThrows(IndexOutOfBoundsException.class, () -> b.raw(new byte[3], 2, 2));
        assertThrows(IllegalStateException.class, () -> b.reset().addInt64ListValue(1));
        assertThrows(IllegalStateException.class, () -> b.reset().beginStringList(1).addInt64ListValue(1));
        assertThrows(IllegalStateException.class, () -> b.reset().beginStringList(1).addInt64(2, 1)
                .addStringListValue("x"));
    }

    @Test
    void utf8ValidatorMatchesJdkDecoderOnSamples() {
        byte[][] valid = {
            "".getBytes(StandardCharsets.UTF_8),
            "abc".getBytes(StandardCharsets.UTF_8),
            "한글 😀 ü".getBytes(StandardCharsets.UTF_8),
            {(byte) 0xF4, (byte) 0x8F, (byte) 0xBF, (byte) 0xBF}, // U+10FFFF
        };
        for (byte[] v : valid) {
            assertTrue(JournalRecordBuilder.isValidUtf8(v, 0, v.length));
        }
        byte[][] invalid = {
            {(byte) 0x80},
            {(byte) 0xF4, (byte) 0x90, (byte) 0x80, (byte) 0x80}, // U+110000
            {(byte) 0xE0, (byte) 0x80, (byte) 0x80}, // 최단 형식 아님
            {(byte) 0xF8},
        };
        for (byte[] v : invalid) {
            assertFalse(JournalRecordBuilder.isValidUtf8(v, 0, v.length));
        }
    }
}
