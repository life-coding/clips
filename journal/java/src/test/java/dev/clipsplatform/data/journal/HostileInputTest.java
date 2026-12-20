package dev.clipsplatform.data.journal;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * <b>신뢰 경계 테스트.</b> reader는 디스크에서 온 바이트를 적대적이라고 가정해야 한다
 * ({@code docs/coding-rules.md} §3.1).
 *
 * <p>여기서 보는 것은 "깨진 입력에 죽지 않는다"가 아니라 <b>"조작된 길이 필드로 메모리를
 * 잡지 않는다"</b>다. 전자는 쉽고 후자가 실제 공격 경로다.
 */
class HostileInputTest {

    /** 역직렬화 폭탄: 길이 필드가 실제 데이터보다 훨씬 크다고 주장한다. */
    @Test
    @DisplayName("protobuf 길이가 구간을 넘으면 그 길이로 할당하지 않고 거절한다")
    void rejectsLengthBeyondBuffer() {
        // 필드 10(raw), 와이어 타입 2, 길이 = 2GiB. 실제 뒤에는 아무것도 없다.
        byte[] hostile = new byte[] {
            (byte) 0x52, // 태그: 필드 10, 와이어 타입 2
            (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x07, // varint 2^31-1
        };
        JournalRecordDecoder decoder = new JournalRecordDecoder();
        JournalRecordView view = newView();
        JournalFormatException e =
                assertThrows(
                        JournalFormatException.class,
                        () -> decoder.decode(hostile, 0, hostile.length, view),
                        "2GiB를 주장하는 길이를 받아들이면 안 된다");
        assertTrue(
                e.getMessage().contains("구간"),
                () -> "오류가 범위 초과를 말해야 한다: " + e.getMessage());
    }

    @Test
    @DisplayName("끝나지 않는 varint는 10바이트에서 끊는다 (무한 루프 방지)")
    void stopsUnterminatedVarint() {
        // 계속 continuation 비트가 켜진 바이트. 상한이 없으면 버퍼 끝까지 읽고
        // 그 뒤로도 루프가 돈다.
        byte[] hostile = new byte[32];
        hostile[0] = 0x08; // 태그: 필드 1, 와이어 타입 0
        for (int i = 1; i < hostile.length; i++) {
            hostile[i] = (byte) 0x80;
        }
        JournalRecordDecoder decoder = new JournalRecordDecoder();
        JournalRecordView view = newView();
        assertThrows(
                JournalFormatException.class,
                () -> decoder.decode(hostile, 0, hostile.length, view),
                "끝나지 않는 varint를 거절해야 한다");
    }

    @Test
    @DisplayName("필드 번호 0은 거절한다")
    void rejectsFieldNumberZero() {
        byte[] hostile = new byte[] {0x00, 0x00};
        JournalRecordDecoder decoder = new JournalRecordDecoder();
        JournalRecordView view = newView();
        assertThrows(
                JournalFormatException.class,
                () -> decoder.decode(hostile, 0, hostile.length, view));
    }

    @Test
    @DisplayName("모르는 필드는 건너뛰고 아는 필드는 그대로 읽는다 (추가 호환)")
    void skipsUnknownFieldsAndKeepsKnownOnes() throws JournalFormatException {
        // 모르는 필드 99(varint) → 아는 필드 7(module_id) = 2101 → 모르는 필드 100(길이)
        ByteBuffer buf = ByteBuffer.allocate(64);
        buf.put((byte) (99 << 3 | 0)); // 태그: 필드 99, varint
        buf.put((byte) 0x7F); // 값 127
        buf.put((byte) (7 << 3 | 0)); // 태그: 필드 7, varint
        buf.put((byte) 0xB5).put((byte) 0x10); // varint 2101
        buf.put((byte) (100 << 3 | 2)); // 태그: 필드 100, 길이 구분
        // 필드 번호 100은 varint 두 바이트가 필요하다. 다시 쓴다.
        buf.clear();
        buf.put((byte) 0xD8).put((byte) 0x06); // 태그 varint: 필드 99, 와이어 0
        buf.put((byte) 0x7F);
        buf.put((byte) (7 << 3)); // 필드 7, varint
        buf.put((byte) 0xB5).put((byte) 0x10); // 2101
        byte[] bytes = new byte[buf.position()];
        buf.flip();
        buf.get(bytes);

        JournalRecordDecoder decoder = new JournalRecordDecoder();
        JournalRecordView view = newView();
        decoder.decode(bytes, 0, bytes.length, view);
        assertEquals(2101, view.moduleId(), "모르는 필드 뒤의 아는 필드를 읽어야 한다");
    }

    @Test
    @DisplayName("압축 해제 상한을 넘기려는 블록은 출력 버퍼 크기로 막는다")
    void decompressionIsBoundedByOutputBuffer() {
        // LZ4 raw block으로 "출력이 아주 크다"고 주장해도 dst 길이가 상한이다.
        byte[] src = new byte[] {(byte) 0xFF, 0x00, 0x00, 0x00};
        byte[] dst = new byte[16];
        assertThrows(
                JournalFormatException.class,
                () -> BlockCodec.decompress(
                        SegmentFormat.COMPRESSION_LZ4, src, 0, src.length, dst, dst.length),
                "출력 버퍼를 넘기려는 스트림을 거절해야 한다");
    }

    @Test
    @DisplayName("LZ4 프레임이 보이면 형식 위반으로 거절한다 (raw block만 허용)")
    void rejectsLz4Frame() {
        // LZ4 프레임 magic 0x184D2204 (리틀 엔디언)
        byte[] frame = new byte[] {0x04, 0x22, 0x4D, 0x18, 0x00, 0x00, 0x00, 0x00};
        byte[] dst = new byte[64];
        JournalFormatException e =
                assertThrows(
                        JournalFormatException.class,
                        () -> BlockCodec.decompress(
                                SegmentFormat.COMPRESSION_LZ4, frame, 0, frame.length, dst, dst.length));
        assertTrue(e.getMessage().contains("raw block"), () -> "이유를 말해야 한다: " + e.getMessage());
    }

    @Test
    @DisplayName("zstd 블록은 조용히 건너뛰지 않고 명확히 거절한다")
    void rejectsZstdExplicitly() {
        byte[] dst = new byte[16];
        JournalFormatException e =
                assertThrows(
                        JournalFormatException.class,
                        () -> BlockCodec.decompress(
                                SegmentFormat.COMPRESSION_ZSTD, new byte[4], 0, 4, dst, dst.length));
        assertTrue(e.getMessage().contains("zstd"), () -> "이유를 말해야 한다: " + e.getMessage());
    }

    @Test
    @DisplayName("모르는 format_version은 추측하지 않고 읽기를 거부한다")
    void refusesUnknownFormatVersion() {
        byte[] raw = new byte[SegmentFormat.SEGMENT_HEADER_LEN];
        ByteBuffer buf = SegmentFormat.littleEndian(ByteBuffer.wrap(raw));
        buf.putLong(0, SegmentFormat.SEGMENT_MAGIC);
        buf.putShort(8, (short) 99); // 모르는 버전
        buf.putShort(10, (short) SegmentFormat.SEGMENT_HEADER_LEN);
        buf.putInt(60, SegmentFormat.crc32c(raw, 0, 60));

        JournalFormatException e =
                assertThrows(JournalFormatException.class, () -> SegmentHeader.read(buf, 0));
        assertTrue(
                e.getMessage().contains("format_version"),
                () -> "버전 때문임을 말해야 한다: " + e.getMessage());
    }

    @Test
    @DisplayName("헤더 CRC가 틀리면 버전 오류보다 먼저 CRC 오류를 낸다")
    void checksCrcBeforeVersion() {
        // 손상된 바이트가 우연히 모르는 버전으로 보일 수 있다. 그것을 버전 오류로
        // 오해하면 운영자가 엉뚱한 곳을 본다 (§4.1의 검사 순서).
        byte[] raw = new byte[SegmentFormat.SEGMENT_HEADER_LEN];
        ByteBuffer buf = SegmentFormat.littleEndian(ByteBuffer.wrap(raw));
        buf.putLong(0, SegmentFormat.SEGMENT_MAGIC);
        buf.putShort(8, (short) 99);
        buf.putInt(60, 0xDEADBEEF); // 틀린 CRC

        JournalFormatException e =
                assertThrows(JournalFormatException.class, () -> SegmentHeader.read(buf, 0));
        assertTrue(e.getMessage().contains("crc"), () -> "CRC 오류여야 한다: " + e.getMessage());
    }

    @Test
    @DisplayName("소비자 이름으로 경로를 벗어날 수 없다")
    void consumerNameCannotEscapePath() {
        for (String hostile : new String[] {
            "../../etc/passwd", "a/b", "..", ".", "/absolute", "a.offset", "UPPER", "", "-starts-with-dash"
        }) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> JournalNames.validateConsumerName(hostile),
                    () -> "소비자 이름 %s를 받아들이면 안 된다".formatted(hostile));
        }
        // 규칙에 맞는 이름은 통과한다.
        assertDoesNotThrow(() -> JournalNames.validateConsumerName("store"));
        assertDoesNotThrow(() -> JournalNames.validateConsumerName("forward-syslog-a"));
        assertDoesNotThrow(() -> JournalNames.validateConsumerName("0abc_def-ghi"));
    }

    @Test
    @DisplayName("세그먼트 파일 이름은 20자리 숫자 + .seg만 받는다")
    void segmentNamesAreStrict() {
        for (String bad : new String[] {
            "0000000000000000000.seg", // 19자리
            "000000000000000000000.seg", // 21자리
            "0000000000000000000a.seg",
            "+0000000000000000001.seg",
            " 0000000000000000001.seg",
            "00000000000000000000.SEG",
            "00000000000000000000.idx",
            "00000000000000000000.seg.tmp",
            "99999999999999999999.seg", // u64를 넘는다
        }) {
            assertTrue(
                    !JournalNames.isSegmentFileName(bad),
                    () -> "%s를 세그먼트 이름으로 받아들이면 안 된다".formatted(bad));
        }
        assertTrue(JournalNames.isSegmentFileName("00000000000000000000.seg"));
        assertTrue(JournalNames.isSegmentFileName("00000000000000131072.seg"));
        assertEquals(131072, JournalNames.parseSegmentName("00000000000000131072.seg"));
    }

    @Test
    @DisplayName("세그먼트 이름은 u64를 부호 없이 다룬다")
    void segmentNamesHandleUnsignedOffsets() {
        // 2^63을 넘는 offset. 부호 있는 포맷을 쓰면 음수 문자열이 나와 이름이 깨진다.
        long huge = Long.MIN_VALUE; // 부호 없이 2^63
        String name = JournalNames.segmentName(huge);
        assertEquals(20, name.length(), "20자리여야 한다");
        assertEquals("09223372036854775808", name);
        assertEquals(huge, JournalNames.parseSegmentName(name + ".seg"));
    }

    @Test
    @DisplayName("write_align_bytes 규칙을 강제한다")
    void validatesWriteAlign() {
        for (int good : new int[] {8, 16, 32, 64, 4096}) {
            assertTrue(SegmentFormat.validWriteAlign(good), () -> good + "은 유효해야 한다");
        }
        for (int bad : new int[] {0, 1, 4, 7, 12, 24, 100, -8}) {
            assertTrue(!SegmentFormat.validWriteAlign(bad), () -> bad + "는 거절해야 한다");
        }
    }

    private static JournalRecordView newView() {
        // JournalRecordView의 생성자는 패키지 전용이다. 같은 패키지의 테스트라 부를 수 있다.
        return new JournalRecordView();
    }
}
