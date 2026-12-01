package dev.clipsplatform.data.journal;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@code spec/journal/segment-format.md} §1의 CRC-32C 검증 벡터.
 *
 * <p><b>이것이 가장 싼 언어 호환 검사다.</b> 양쪽 CRC 구현이 다르면 세그먼트의 모든
 * 체크섬이 틀리고, 그러면 "손상"으로만 보여 원인을 찾기 어렵다. Go 쪽에도 같은 벡터로
 * 테스트가 있다 ({@code journal/go/format/format_test.go}).
 */
class Crc32cVectorTest {

    @Test
    @DisplayName("spec/journal/segment-format.md §1의 CRC-32C 검증 벡터와 같아야 한다")
    void matchesSpecVectors() {
        assertCrc(0x00000000, "");
        assertCrc(0xE3069283, "123456789");
        assertCrc(0xC1D04330, "a");
    }

    private static void assertCrc(int expected, String asciiInput) {
        byte[] bytes = asciiInput.getBytes(StandardCharsets.US_ASCII);
        int actual = SegmentFormat.crc32c(bytes, 0, bytes.length);
        assertEquals(
                expected,
                actual,
                () ->
                        "CRC32C(%s): 기대 0x%08x, 실제 0x%08x"
                                .formatted(asciiInput.isEmpty() ? "\"\"" : asciiInput, expected, actual));
    }
}
