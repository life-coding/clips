package dev.clipsplatform.data.query.export;

// 내보내기 쓰기의 핵심 약속을 못 박는다 — 1 GiB에서 끊기(SS-D16), 이어받을 자리, 줄이 깨지지 않기.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.ResultFieldCursor;
import dev.clipsplatform.data.query.ResultRow;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExportWriterTest {

    @Test
    void writesRawLinesAsIs(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("out.log");
        try (ExportWriter writer = new ExportWriter(file, ExportFormat.RAW, 1024)) {
            assertTrue(writer.accept(row(100, "첫 줄")));
            assertTrue(writer.accept(row(200, "둘째 줄")));
        }
        assertEquals(List.of("첫 줄", "둘째 줄"), Files.readAllLines(file));
    }

    // SS-D16: 상한에 닿으면 끊는다. 실패가 아니다.
    @Test
    void stopsAtTheByteCap(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("out.log");
        // "0123456789" + 개행 = 11바이트. 상한 25면 두 줄(22)까지 들어가고 셋째에서 멈춘다.
        try (ExportWriter writer = new ExportWriter(file, ExportFormat.RAW, 25)) {
            assertTrue(writer.accept(row(100, "0123456789")));
            assertTrue(writer.accept(row(200, "0123456789")));
            assertFalse(writer.accept(row(300, "0123456789")), "상한을 넘기면 멈춘다");
            assertTrue(writer.truncated());
            assertEquals(2, writer.rows());
        }
        assertEquals(2, Files.readAllLines(file).size(), "쓴 줄만 남는다");
    }

    // 줄이 반쪽으로 깨지면 파일을 파싱할 수 없다. 쓰기 **전에** 넘는지 본다.
    @Test
    void neverWritesAPartialLine(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("out.log");
        try (ExportWriter writer = new ExportWriter(file, ExportFormat.RAW, 15)) {
            writer.accept(row(100, "0123456789"));
            writer.accept(row(200, "0123456789"));
        }
        for (String line : Files.readAllLines(file)) {
            assertEquals(10, line.length(), "온전한 줄만 있다: " + line);
        }
    }

    // 끊겼으면 이어받을 자리가 있어야 한다. 없으면 1 GiB짜리 반쪽 파일만 남고 나머지를 가져올 수 없다.
    @Test
    void recordsWhereToResume(@TempDir Path dir) throws IOException {
        try (ExportWriter writer = new ExportWriter(dir.resolve("out.log"), ExportFormat.RAW, 25)) {
            writer.accept(row(100, "0123456789"));
            writer.accept(row(222, "0123456789"));
            writer.accept(row(333, "0123456789"));
            assertTrue(writer.truncated());
            assertEquals(222, writer.resumeFromMicros().orElseThrow(),
                    "마지막으로 **쓴** 행의 시각이다 — 못 쓴 333부터 다시 받아야 빠지는 것이 없다");
        }
    }

    @Test
    void noResumePointWhenNotTruncated(@TempDir Path dir) throws IOException {
        try (ExportWriter writer = new ExportWriter(dir.resolve("out.log"), ExportFormat.RAW, 1024)) {
            writer.accept(row(100, "줄"));
            assertFalse(writer.truncated());
            assertTrue(writer.resumeFromMicros().isEmpty());
        }
    }

    // SS-R16: 원본이 없는 행이 있다(묶음의 머리가 아니거나 attacks 원천). 건너뛰되 멈추지 않는다.
    @Test
    void skipsRowsWithoutRaw(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("out.log");
        try (ExportWriter writer = new ExportWriter(file, ExportFormat.RAW, 1024)) {
            assertTrue(writer.accept(rowWithoutRaw(100)), "원본이 없어도 계속 읽는다");
            assertTrue(writer.accept(row(200, "있음")));
            assertEquals(1, writer.rows(), "원본이 없는 행은 건수에 세지 않는다");
        }
        assertEquals(List.of("있음"), Files.readAllLines(file));
    }

    // 장비에서 온 줄은 전부 적대적이라고 본다(AGENTS.md §5.7). NDJSON에서 따옴표가 새면 파일이 깨진다.
    @Test
    void escapesHostileRawInNdjson(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("out.ndjson");
        try (ExportWriter writer = new ExportWriter(file, ExportFormat.RAW_NDJSON, 4096)) {
            writer.accept(row(100, "그는 \"안녕\"이라 했다\n줄바꿈\t탭\\역슬래시"));
        }
        String line = Files.readString(file).strip();
        assertTrue(line.startsWith("{\"time_micros\":100,"), line);
        assertFalse(line.substring(1).contains("\n"), "실제 개행이 JSON 안에 들어가지 않는다");
        assertTrue(line.contains("\\\""), "따옴표가 빠져나가기된다");
        assertTrue(line.contains("\\\\"), "역슬래시가 빠져나가기된다");
        assertTrue(line.endsWith("}"), line);
    }

    @Test
    void headerDescribesTheQuery(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("out.log");
        try (ExportWriter writer = new ExportWriter(file, ExportFormat.RAW, 4096)) {
            writer.writeHeader("clips 내보내기 · 기간=[a, b) · 조건=src_ip=10.0.0.1");
            writer.accept(row(100, "줄"));
        }
        List<String> lines = Files.readAllLines(file);
        assertTrue(lines.get(0).startsWith("# clips 내보내기"), "원본 형식은 # 주석으로 적는다");
        assertEquals("줄", lines.get(1));
    }

    // 끊겼는데 이어받을 자리가 없으면(첫 줄이 상한보다 큼) 결과로 만들 수 없어야 한다.
    @Test
    void truncatedResultRequiresResumePoint() {
        assertThrows(IllegalArgumentException.class, () -> new ExportResult(100, 0, true,
                java.util.OptionalLong.empty(), java.time.Instant.now(), false));
    }

    @Test
    void exportLimitsRejectNonsense() {
        assertThrows(IllegalArgumentException.class, () -> new ExportLimits(0, Duration.ofDays(7), 2));
        assertThrows(IllegalArgumentException.class, () -> new ExportLimits(1024, Duration.ZERO, 2));
        assertThrows(IllegalArgumentException.class, () -> new ExportLimits(1024, Duration.ofDays(7), 0));
        ExportLimits defaults = ExportLimits.defaults();
        assertEquals(1024L * 1024 * 1024, defaults.maxBytes(), "SS-D16: 1 GiB");
        assertEquals(Duration.ofDays(7), defaults.keep(), "SS-D18: 격리분과 같은 7일");
    }

    private static ResultRow row(long timeMicros, String raw) {
        return new FakeRow(timeMicros, Optional.of(raw.getBytes(StandardCharsets.UTF_8)));
    }

    private static ResultRow rowWithoutRaw(long timeMicros) {
        return new FakeRow(timeMicros, Optional.empty());
    }

    /**
     * 칸이 하나도 없는 커서.
     *
     * <p>내보내기는 원본({@code raw})만 쓰고 칸을 훑지 않는다. {@link #next()}가 늘 거짓이므로 값 접근자는
     * 불릴 수 없고, 불린다면 그것 자체가 버그라 예외로 드러낸다.
     */
    private static final ResultFieldCursor EMPTY_FIELDS = new ResultFieldCursor() {
        @Override
        public boolean next() {
            return false;
        }

        @Override
        public String name() {
            throw unexpected();
        }

        @Override
        public dev.clipsplatform.data.query.FieldValueType type() {
            throw unexpected();
        }

        @Override
        public CharSequence stringValue() {
            throw unexpected();
        }

        @Override
        public long longValue() {
            throw unexpected();
        }

        @Override
        public double doubleValue() {
            throw unexpected();
        }

        @Override
        public boolean boolValue() {
            throw unexpected();
        }

        @Override
        public byte[] ipValue() {
            throw unexpected();
        }

        @Override
        public long timestampMicrosValue() {
            throw unexpected();
        }

        @Override
        public List<? extends CharSequence> stringListValue() {
            throw unexpected();
        }

        @Override
        public long[] longListValue() {
            throw unexpected();
        }

        private IllegalStateException unexpected() {
            return new IllegalStateException("칸이 없는 커서의 값을 읽으려 했다");
        }
    };

    private record FakeRow(long timeMicros, Optional<byte[]> rawBytes) implements ResultRow {

        @Override
        public ResultFieldCursor fields() {
            // 내보내기는 원본만 쓴다. 칸을 훑을 일이 없어 빈 커서를 준다.
            return EMPTY_FIELDS;
        }

        @Override
        public Optional<byte[]> raw() {
            return rawBytes;
        }
    }
}
