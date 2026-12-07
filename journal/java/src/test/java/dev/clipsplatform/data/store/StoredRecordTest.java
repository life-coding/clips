package dev.clipsplatform.data.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.journal.JournalNames;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 런너가 넘기는 {@link StoredRecord}·{@link FieldCursor}의 값을 픽스처 레코드와 대조한다.
 *
 * <p>픽스처 레코드는 Go {@code scenarioRecord(i)}(journal/go/store/fixture_test.go)가 만든다. 여기 기대값은
 * 그 함수를 옮긴 것이다. i%4==1 레코드는 필드를 <b>역순으로</b> 썼으므로 커서가 field_id 오름차순으로
 * 주는지 함께 본다.
 */
class StoredRecordTest {

    @TempDir Path tempDir;

    /** write 안에서 값을 문자열로 옮겨 둔다. 배치·커서는 write가 돌아가면 재사용되므로 들고 있지 않는다. */
    private static class CapturingWriter implements StoreWriter {
        final List<String> lines = new ArrayList<>();
        final List<String> problems = new ArrayList<>();

        @Override
        public StoreWriterInfo info() {
            return new StoreWriterInfo("capturing", true, true, 4, Set.of(JournalNames.STREAM_RECEIVED));
        }

        @Override
        public synchronized WriteResult write(RecordBatch batch) {
            for (StoredRecord record : batch.records()) {
                lines.add(describe(record));
                checkCursorContracts(record);
            }
            return new WriteResult(WriteStatus.OK, batch.nextOffset(), batch.records().size(), List.of(), 0);
        }

        private void checkCursorContracts(StoredRecord record) {
            FieldCursor cursor = record.fields();
            while (cursor.next()) {
                if (cursor.type() == FieldType.IP) {
                    byte[] first = cursor.ipValue();
                    if (first != cursor.ipValue()) {
                        problems.add("IP 배열을 재사용하지 않는다");
                    }
                }
                if (cursor.type() == FieldType.STRING_LIST) {
                    try {
                        cursor.stringListValue(cursor.stringListSize());
                        problems.add("str_list 범위 밖 인덱스에 예외가 없다");
                    } catch (IndexOutOfBoundsException expected) {
                        // 범위 밖은 예외여야 한다.
                    }
                    try {
                        cursor.int64ListSize();
                        problems.add("STRING_LIST를 int64ListSize로 읽었는데 예외가 없다");
                    } catch (IllegalStateException expected) {
                        // 종류가 다른 접근자는 예외여야 한다.
                    }
                }
                if (cursor.type() == FieldType.STRING) {
                    try {
                        cursor.longValue();
                        problems.add("STRING을 longValue로 읽었는데 예외가 없다");
                    } catch (IllegalStateException expected) {
                        // 종류가 다른 접근자는 예외여야 한다.
                    }
                }
            }
        }

        @Override
        public WriteResult flush() {
            return new WriteResult(WriteStatus.OK, 0, 0, List.of(), 0);
        }

        @Override
        public RetentionResult applyRetention(Instant now) {
            return new RetentionResult(0, 0, false);
        }

        @Override
        public void close() {}

        synchronized List<String> lines() {
            return List.copyOf(lines);
        }
    }

    @Test
    void recordsAndFieldsMatchFixture() throws Exception {
        Path root = StoreFixture.copyJournal(tempDir);
        CapturingWriter writer = new CapturingWriter();
        ConsumerRunner runner =
                new ConsumerRunner(
                        StoreFixture.readerConfig(root),
                        writer,
                        ConsumerRunnerConfig.builder().maxBatchWait(Duration.ofMillis(30)).build());
        Thread thread = new Thread(() -> runQuietly(runner));
        thread.start();
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (writer.lines().size() < 9 && System.nanoTime() < deadline) {
            Thread.sleep(2);
        }
        runner.requestStop();
        thread.join(10_000);

        List<String> expected = new ArrayList<>();
        for (int i = 0; i < StoreFixture.RECORD_COUNT; i++) {
            if (i == 2 || i == 3 || i == 11) {
                continue; // FLAG_SKIP_STORE
            }
            expected.add(expectedLine(i));
        }
        assertEquals(expected, writer.lines());
        assertEquals(List.of(), writer.problems);
    }

    private static void runQuietly(ConsumerRunner runner) {
        try {
            runner.run();
        } catch (ConsumerRunnerException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Go scenarioRecord(i)를 옮긴 기대값. 필드는 field_id 오름차순이다. */
    private static String expectedLine(int i) {
        String ipv6 = "2001:0:0:0:0:0:0:" + Integer.toHexString(i);
        return "offset=%d event=%d recv=%d tenant=0 site=%d device=%d type=7 module=2101 schema=%d raw=scenario raw line %d"
                        .formatted(
                                i,
                                StoreFixture.CLOCK_US + i * 1_000_000L,
                                StoreFixture.CLOCK_US + i * 1_000_000L + 7,
                                1 + i % 3,
                                500 + i,
                                i == 10 ? 2 : 1,
                                i)
                + " | 10:INT64=%d 20:STRING=세션-%d 30:IP=10.0.0.%d 31:IP=%s 40:BOOL=%b 50:DOUBLE=%s 60:TIMESTAMP=%d 80:STRING_LIST=[a%d,] 90:INT64_LIST=[%d,-1]"
                        .formatted(i - 5, i, i, ipv6, i % 2 == 0, Double.toString(i * 0.5), StoreFixture.CLOCK_US + i,
                                i, i);
    }

    private static String describe(StoredRecord record) {
        StringBuilder out = new StringBuilder();
        out.append(
                "offset=%d event=%d recv=%d tenant=%d site=%d device=%d type=%d module=%d schema=%d raw=%s"
                        .formatted(
                                record.offset(),
                                record.eventTimeMicros(),
                                record.recvTimeMicros(),
                                record.tenantId(),
                                record.siteId(),
                                record.deviceId(),
                                record.deviceType(),
                                record.moduleId(),
                                record.schemaVersion(),
                                new String(record.raw(), StandardCharsets.UTF_8)));
        out.append(" |");
        FieldCursor cursor = record.fields();
        while (cursor.next()) {
            out.append(' ').append(cursor.fieldId()).append(':').append(cursor.type());
            switch (cursor.type()) {
                case STRING -> out.append('=').append(cursor.stringValue());
                case INT64 -> out.append('=').append(cursor.longValue());
                case DOUBLE -> out.append('=').append(cursor.doubleValue());
                case BOOL -> out.append('=').append(cursor.boolValue());
                case IP -> out.append('=').append(formatIp(cursor.ipValue()));
                case TIMESTAMP -> out.append('=').append(cursor.timestampMicrosValue());
                case STRING_LIST -> {
                    // 원소를 다 받은 뒤에 문자열로 바꾼다. 앞 원소가 뒤 원소 호출에 덮어쓰이지 않아야 한다
                    // (다음 next()까지 유효, store-writer.md §2).
                    List<CharSequence> values = new ArrayList<>();
                    for (int k = 0; k < cursor.stringListSize(); k++) {
                        values.add(cursor.stringListValue(k));
                    }
                    out.append("=[").append(String.join(",", values)).append(']');
                }
                case INT64_LIST -> {
                    out.append("=[");
                    for (int k = 0; k < cursor.int64ListSize(); k++) {
                        out.append(k == 0 ? "" : ",").append(cursor.int64ListValue(k));
                    }
                    out.append(']');
                }
            }
        }
        return out.toString();
    }

    private static String formatIp(byte[] ip) {
        if (ip.length == 4) {
            return "%d.%d.%d.%d".formatted(ip[0] & 0xff, ip[1] & 0xff, ip[2] & 0xff, ip[3] & 0xff);
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < ip.length; i += 2) {
            if (i > 0) {
                out.append(':');
            }
            out.append(Integer.toHexString(((ip[i] & 0xff) << 8) | (ip[i + 1] & 0xff)));
        }
        return out.toString();
    }

    @Test
    void rawIsACopy() throws Exception {
        Path root = StoreFixture.copyJournal(tempDir);
        List<byte[]> raws = new ArrayList<>();
        StoreWriter writer =
                new CapturingWriter() {
                    @Override
                    public synchronized WriteResult write(RecordBatch batch) {
                        StoredRecord first = batch.records().get(0);
                        byte[] a = first.raw();
                        byte[] b = first.raw();
                        raws.add(a);
                        if (a == b) {
                            problems.add("raw()가 같은 배열을 돌려줬다");
                        }
                        a[0] = 'X'; // 고쳐도 다음 호출에 영향이 없어야 한다
                        if (first.raw()[0] == 'X') {
                            problems.add("raw()가 내부 버퍼를 드러냈다");
                        }
                        assertThrows(IndexOutOfBoundsException.class, () -> batch.records().get(99));
                        assertThrows(UnsupportedOperationException.class, () -> batch.records().add(first));
                        return super.write(batch);
                    }
                };
        ConsumerRunner runner =
                new ConsumerRunner(
                        StoreFixture.readerConfig(root),
                        writer,
                        ConsumerRunnerConfig.builder().maxBatchWait(Duration.ofMillis(30)).build());
        Thread thread = new Thread(() -> runQuietly(runner));
        thread.start();
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (runner.metrics().committedNextOffset() < StoreFixture.RECORD_COUNT && System.nanoTime() < deadline) {
            Thread.sleep(2);
        }
        runner.requestStop();
        thread.join(10_000);
        assertFalse(raws.isEmpty());
        assertEquals(List.of(), ((CapturingWriter) writer).problems);
    }

    /** ConsumerRunner.FLAG_SKIP_STORE를 record.proto와 대조한다(C2 방식: 손으로 적은 값은 컴파일이 못 지킨다). */
    @Test
    void skipStoreFlagMatchesRecordProto() throws IOException {
        Path proto = Path.of(System.getProperty("clips.specDir"), "journal", "record.proto");
        Matcher m = Pattern.compile("FLAG_SKIP_STORE\\s*=\\s*(\\d+)\\s*;").matcher(Files.readString(proto));
        assertTrue(m.find(), "record.proto에 FLAG_SKIP_STORE가 없다");
        assertEquals(Integer.parseInt(m.group(1)), ConsumerRunner.FLAG_SKIP_STORE);
    }

    /** 문자열 커서가 UTF-8을 String과 같게 풀고, 깨진 바이트는 U+FFFD로 바꾸는지 본다. */
    @Test
    void stringValueDecodesUtf8LikeString() {
        byte[] valid = "세션-😀-abc".getBytes(StandardCharsets.UTF_8);
        assertEquals("세션-😀-abc", decodeString(valid));
        byte[] broken = {(byte) 'a', (byte) 0xC3, (byte) 'b'};
        assertEquals(new String(broken, StandardCharsets.UTF_8), decodeString(broken));
    }

    /** {@code str} 필드 하나만 가진 레코드를 손으로 만들어 커서로 읽는다. */
    private static String decodeString(byte[] value) {
        byte[] field = concat(new byte[] {0x08, 0x05, 0x12, (byte) value.length}, value); // field_id=5, str
        byte[] record = concat(new byte[] {0x5a, (byte) field.length}, field); // fields(11)
        BatchBuffer buffer = new BatchBuffer();
        buffer.reset(JournalNames.STREAM_RECEIVED, "", 0);
        BatchRecord slot;
        try {
            slot = buffer.addBytes(record, 0);
        } catch (dev.clipsplatform.data.journal.JournalFormatException e) {
            throw new IllegalStateException(e);
        }
        FieldCursor cursor = slot.fields();
        assertTrue(cursor.next());
        CharSequence first = cursor.stringValue();
        assertSame(first, cursor.stringValue(), "문자열 버퍼를 재사용해야 한다");
        String text = first.toString();
        assertFalse(cursor.next());
        return text;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
