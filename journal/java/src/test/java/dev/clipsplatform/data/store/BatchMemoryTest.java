package dev.clipsplatform.data.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.journal.JournalFormatException;
import dev.clipsplatform.data.journal.JournalNames;
import dev.clipsplatform.data.journal.JournalRecordBuilder;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * 배치 버퍼의 메모리를 잰다(C6). E1 #66이 보고한 문제 — 기본 {@code maxBatchRecords} 1만 건에서 런너 힙이 약
 * 400MB — 가 다시 생기지 않게 지킨다.
 *
 * <p>레코드는 골든 {@code schema/golden/traffic_allow}(필드 104개, 원문 643바이트)를 그대로 옮긴 것이다. 실제
 * ingest가 쓰는 가장 큰 축의 레코드라 런너 메모리의 대표값으로 쓴다.
 *
 * <p>결과는 표준 출력에도 남긴다(C6 결과 절의 측정치).
 */
class BatchMemoryTest {

    /** 기본 설정. 런너가 실제로 쓰는 값과 같아야 한다. */
    private static final int MAX_RECORDS = ConsumerRunnerConfig.DEFAULT_MAX_BATCH_RECORDS;

    private static final int MAX_BYTES = ConsumerRunnerConfig.DEFAULT_MAX_BATCH_BYTES;

    private static byte[] record;

    @BeforeAll
    static void buildRecord() throws IOException {
        record = trafficAllowRecord();
    }

    /**
     * 기본 설정의 배치 하나를 채우고 저장소처럼 모든 필드를 읽은 뒤, 배치 버퍼가 붙잡은 힙이 바이트 상한의
     * 두 배(arena가 두 배씩 자라므로 생기는 여유) 안에 있는지 본다. 예전 구현은 이 상황에서 약 400MB였다.
     */
    @Test
    void defaultBatchHeapStaysWithinByteCap() throws Exception {
        MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
        long before = usedHeapAfterGc(memory);
        BatchBuffer buffer = new BatchBuffer();
        int added = fill(buffer, 1);
        long checksum = readAll(buffer);
        long after = usedHeapAfterGc(memory);
        long retained = after - before;
        System.out.printf(
                "C6 배치 메모리: 레코드 %d건(%d바이트/건, 필드 104개), byteCount %d, 붙잡은 힙 %.1f MiB (%.0f 바이트/건), 확인값 %d%n",
                added, record.length, buffer.byteCount(), retained / (1024.0 * 1024.0), (double) retained / added,
                checksum);
        assertEquals(MAX_RECORDS, added, "traffic 레코드 1만 건은 기본 바이트 상한 안에 들어야 한다(배치가 잘게 쪼개지지 않음)");
        assertTrue(buffer.byteCount() <= MAX_BYTES + record.length + BatchBuffer.RECORD_INDEX_BYTES,
                "byteCount가 상한을 레코드 하나보다 더 넘었다: " + buffer.byteCount());
        assertTrue(retained < 2L * MAX_BYTES,
                "배치 버퍼가 붙잡은 힙 %d바이트가 상한의 두 배(%d)를 넘는다".formatted(retained, 2L * MAX_BYTES));
        // 측정하는 동안 버퍼가 GC되지 않게 붙잡는다.
        assertEquals(added, buffer.recordCount());
    }

    /**
     * 예열(가장 큰 배치만큼 자람) 뒤에는 배치를 채우고 모든 필드를 읽는 데 레코드마다 할당이 없다
     * (AGENTS.md §5.6). {@code raw()}는 시그니처상 복사본이라 부르지 않는다.
     */
    @Test
    void noPerRecordAllocationAfterWarmup() throws Exception {
        com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long thread = Thread.currentThread().threadId();
        BatchBuffer buffer = new BatchBuffer();
        for (int round = 0; round < 3; round++) {
            fill(buffer, round);
            readAll(buffer);
        }
        int rounds = 5;
        long start = threads.getThreadAllocatedBytes(thread);
        long startNanos = System.nanoTime();
        long checksum = 0;
        for (int round = 0; round < rounds; round++) {
            fill(buffer, round);
            checksum += readAll(buffer);
        }
        long nanos = System.nanoTime() - startNanos;
        long allocated = threads.getThreadAllocatedBytes(thread) - start;
        long records = (long) rounds * MAX_RECORDS;
        System.out.printf(
                "C6 배치 할당: %d건에 %d바이트(%.3f 바이트/건), 추가+필드 읽기 %.0f ns/건, 확인값 %d%n",
                records, allocated, (double) allocated / records, (double) nanos / records, checksum);
        // 측정 자체(printf 전이라 없음)와 JIT·JFR 같은 잡음을 위해 배치 하나에 조금의 여유를 둔다.
        assertTrue(allocated < 64 * 1024, "예열 뒤 레코드마다 할당이 있다: " + allocated + "바이트");
    }

    /** 두 레코드의 커서를 번갈아 써도 값이 섞이지 않는다(공유 뷰를 다시 푼다). */
    @Test
    void interleavedCursorsSeeTheirOwnRecord() throws Exception {
        BatchBuffer buffer = new BatchBuffer();
        buffer.reset(JournalNames.STREAM_RECEIVED, "", 0);
        byte[] other = new JournalRecordBuilder()
                .moduleId(7)
                .addString(9, "other")
                .addInt64(12, 42)
                .toByteArray();
        buffer.addBytes(record, 0);
        buffer.addBytes(other, 1);
        List<String> sequentialA = describe(buffer.records().get(0).fields());
        List<String> sequentialB = describe(buffer.records().get(1).fields());

        FieldCursor a = buffer.records().get(0).fields();
        FieldCursor b = buffer.records().get(1).fields();
        List<String> interleavedA = new ArrayList<>();
        List<String> interleavedB = new ArrayList<>();
        boolean moreA = true;
        boolean moreB = true;
        while (moreA || moreB) {
            if (moreA && (moreA = a.next())) {
                interleavedA.add(describeCurrent(a));
            }
            if (moreB && (moreB = b.next())) {
                interleavedB.add(describeCurrent(b));
            }
        }
        assertEquals(sequentialA, interleavedA);
        assertEquals(sequentialB, interleavedB);
        assertEquals(List.of("9=other", "12=42"), sequentialB);
        assertEquals(104, sequentialA.size());
        assertEquals(7, buffer.records().get(1).moduleId());
        assertEquals(2101, buffer.records().get(0).moduleId());
    }

    /** 건너뛴 레코드(dropLast) 뒤에 붙은 레코드가 제자리를 쓰고, 헤더·원문이 맞다. */
    @Test
    void dropLastReusesTheSlot() throws Exception {
        BatchBuffer buffer = new BatchBuffer();
        buffer.reset(JournalNames.STREAM_RECEIVED, "", 10);
        byte[] skipped = new JournalRecordBuilder().flags(ConsumerRunner.FLAG_SKIP_STORE).addInt64(12, 1).toByteArray();
        buffer.addBytes(skipped, 10);
        buffer.dropLast();
        assertEquals(0, buffer.byteCount());
        buffer.addBytes(record, 11);
        assertEquals(1, buffer.recordCount());
        StoredRecord stored = buffer.records().get(0);
        assertEquals(11, stored.offset());
        assertEquals(1740734285000000L, stored.eventTimeMicros());
        assertArrayEquals(rawOf(), stored.raw());
        assertFalse(describe(stored.fields()).isEmpty());
    }

    // --- 도움 --------------------------------------------------------------------

    /** 런너의 fillBatch와 같은 조건으로 배치를 채운다. */
    private static int fill(BatchBuffer buffer, int round) throws JournalFormatException {
        buffer.reset(JournalNames.STREAM_RECEIVED, "", (long) round * MAX_RECORDS);
        long offset = (long) round * MAX_RECORDS;
        while (buffer.recordCount() < MAX_RECORDS && buffer.byteCount() < MAX_BYTES) {
            buffer.passed(offset, 0);
            buffer.addBytes(record, offset);
            offset++;
        }
        buffer.seal();
        return buffer.recordCount();
    }

    /** 저장소처럼 모든 레코드의 헤더와 필드 값을 읽는다. 값이 버려지지 않게 확인값을 돌려준다. */
    private static long readAll(BatchBuffer buffer) {
        long sum = 0;
        List<StoredRecord> records = buffer.records();
        for (int i = 0, n = records.size(); i < n; i++) {
            StoredRecord r = records.get(i);
            sum += r.offset() + r.eventTimeMicros() + r.moduleId();
            FieldCursor c = r.fields();
            while (c.next()) {
                sum += c.fieldId();
                switch (c.type()) {
                    case STRING -> sum += c.stringValue().length();
                    case INT64 -> sum += c.longValue();
                    case IP -> sum += c.ipValue()[0];
                    case TIMESTAMP -> sum += c.timestampMicrosValue();
                    case DOUBLE -> sum += (long) c.doubleValue();
                    case BOOL -> sum += c.boolValue() ? 1 : 0;
                    case STRING_LIST -> sum += c.stringListSize();
                    case INT64_LIST -> sum += c.int64ListSize();
                }
            }
        }
        return sum;
    }

    private static List<String> describe(FieldCursor cursor) {
        List<String> out = new ArrayList<>();
        while (cursor.next()) {
            out.add(describeCurrent(cursor));
        }
        return out;
    }

    private static String describeCurrent(FieldCursor c) {
        String value = switch (c.type()) {
            case STRING -> c.stringValue().toString();
            case INT64 -> Long.toString(c.longValue());
            case IP -> java.util.Arrays.toString(c.ipValue());
            default -> c.type().name();
        };
        return c.fieldId() + "=" + value;
    }

    private static long usedHeapAfterGc(MemoryMXBean memory) throws InterruptedException {
        long used = Long.MAX_VALUE;
        // System.gc()가 한 번에 다 거두지 못할 때가 있어 몇 번 불러 가장 작은 값을 쓴다.
        for (int i = 0; i < 3; i++) {
            System.gc();
            Thread.sleep(20);
            used = Math.min(used, memory.getHeapMemoryUsage().getUsed());
        }
        return used;
    }

    private static Path golden() {
        return Path.of(System.getProperty("clips.repoRoot", "../.."), "schema", "golden", "traffic_allow");
    }

    private static byte[] rawOf() throws IOException {
        String text = Files.readString(golden().resolve("input.txt")).stripTrailing();
        return text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /** 골든 traffic_allow의 헤더·필드·원문으로 Journal 레코드를 만든다. */
    @SuppressWarnings("unchecked")
    private static byte[] trafficAllowRecord() throws IOException {
        Map<String, Object> expected =
                (Map<String, Object>) MiniJson.parse(Files.readString(golden().resolve("expected.json")));
        Map<String, Object> header = (Map<String, Object>) expected.get("journal_header");
        JournalRecordBuilder builder = new JournalRecordBuilder()
                .eventTimeUs((Long) header.get("event_time_us"))
                .recvTimeUs((Long) header.get("event_time_us") + 1_000)
                .deviceType(((Long) header.get("device_type")).intValue())
                .moduleId(((Long) header.get("module_id")).intValue())
                .schemaVersion(((Long) header.get("schema_version")).intValue())
                .raw(rawOf());
        for (Object o : (List<Object>) expected.get("fields")) {
            Map<String, Object> field = (Map<String, Object>) o;
            int id = ((Long) field.get("field_id")).intValue();
            Object value = field.get("value");
            switch ((String) field.get("type")) {
                case "string", "country" -> builder.addString(id, (String) value);
                case "int32", "int64" -> builder.addInt64(id, (Long) value);
                case "ip" -> {
                    byte[] ip = InetAddress.getByName((String) value).getAddress();
                    builder.addIp(id, ip, 0, ip.length);
                }
                default -> throw new IllegalStateException("골든에 예상하지 못한 타입: " + field.get("type"));
            }
        }
        return builder.toByteArray();
    }
}
