package dev.clipsplatform.data.store.clickhouse.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.journal.JournalNames;
import dev.clipsplatform.data.journal.JournalRecordBuilder;
import dev.clipsplatform.data.journal.JournalWriter;
import dev.clipsplatform.data.journal.ReaderConfig;
import dev.clipsplatform.data.journal.WriterConfig;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.ResultFieldCursor;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import dev.clipsplatform.data.store.ConsumerRunner;
import dev.clipsplatform.data.store.ConsumerRunnerConfig;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import dev.clipsplatform.data.store.clickhouse.query.ClickHouseEngine;
import dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreSettings;
import dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreWriter;
import dev.clipsplatform.data.query.QueryEngine;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 전 구간 왕복: Java Journal writer(C4)로 <b>스키마에 맞는</b> 저널을 쓰고 → C3 소비자 런너 → ClickHouseStoreWriter →
 * ClickHouse(clips_f) → ClickHouseEngine 조회. 같은 레코드를 넣은 기준 구현과 결과를 대조한다.
 * 목록 필드(cwe·capec·mitre_attack)도 저널을 거쳐 저장·조회된다.
 */
@Tag("clickhouse")
class JournalRoundTripTest {

    private static final int RECORDS = 1200;

    @TempDir
    Path temp;

    private ClickHouseConnection connection;

    @BeforeEach
    void setUp() throws Exception {
        connection = ClickHouseIt.connection();
        ClickHouseIt.recreate(connection);
    }

    @AfterEach
    void tearDown() throws Exception {
        ClickHouseIt.drop(connection);
    }

    @Test
    void journalToClickHouseToQuery() throws Exception {
        List<TestRecords.Rec> records = TestRecords.generate(RECORDS, 4242L);
        WriterConfig config = WriterConfig.builder(temp.resolve("primary"), JournalNames.STREAM_RECEIVED)
                .mode(WriterConfig.Mode.DURABLE).build();
        writeJournal(config, records);

        ReaderConfig reader = new ReaderConfig(config.root(), config.spillRoot(), config.stream(),
                JournalNames.CONSUMER_STORE, ReaderConfig.StartPosition.EARLIEST, Duration.ofMillis(5),
                config.maxRecordBytes());
        ClickHouseStoreWriter writer = new ClickHouseStoreWriter(connection,
                ClickHouseStoreSettings.from(ClickHouseIt.properties()), StorageLayout.load(), Clock.systemUTC());
        ConsumerRunner runner = new ConsumerRunner(reader, writer, ConsumerRunnerConfig.builder()
                .maxBatchRecords(500).maxBatchWait(Duration.ofMillis(50)).flushInterval(Duration.ofMillis(10))
                .commitInterval(Duration.ofMillis(10)).build());
        Thread thread = new Thread(() -> {
            try {
                runner.run();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        thread.start();
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (runner.metrics().committedNextOffset() < RECORDS && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        runner.requestStop();
        thread.join(10_000);
        assertEquals(RECORDS, runner.metrics().committedNextOffset(), () -> runner.metrics().toString());
        assertEquals(0, runner.metrics().recordsRejected(), () -> runner.metrics().toString());
        assertEquals(RECORDS, writer.metrics().rowsWritten());

        List<MemoryRecord> memoryRecords = new ArrayList<>();
        records.forEach(r -> memoryRecords.add(TestRecords.memory(r)));
        InMemoryQueryEngine memory = new InMemoryQueryEngine(memoryRecords);
        ClickHouseEngine engine = new ClickHouseEngine(connection, StorageLayout.load());
        ExecutionContext ctx = new ExecutionContext(0, Set.of(), 200_000, 0, 0, Duration.ofSeconds(60), "journal-it");

        // 전체 행(모든 필드·원본) — 저널을 거친 값이 기준 구현에 넣은 값과 같다.
        SearchQuery all = IrReader.readSearchQuery(Json.parse(TestRecords.shift("{\"version\":\"v0\",\"time_range\":{\"from\":"
                + "\"2026-11-01T00:00:00Z\",\"to\":\"2026-12-01T00:00:00Z\"},\"limit\":100000}")), "/ir");
        List<String> expected = rows(memory, all, ctx);
        assertEquals(expected, rows(engine, all, ctx));
        assertTrue(expected.stream().anyMatch(r -> r.contains("mitre_attack=")), "목록 필드가 저널을 거쳐야 한다");

        // 롤업(MV)도 런너 경로의 insert로 채워진다.
        AggregationQuery daily = IrReader.readAggregationQuery(Json.parse(TestRecords.shift(Files.readString(
                Path.of(System.getProperty("spec.dir"), "ir", "examples", "stats", "q08-time-series-daily.json"),
                StandardCharsets.UTF_8))), "/ir");
        assertEquals(memory.aggregate(daily, ctx).rows().toString(),
                normalize(engine.aggregate(daily, ctx).rows().toString()));
    }

    /**
     * 재현(C7): Java Journal → 런너 → ClickHouse로 넣은 뒤 Journal 디렉터리를 지우고 새로 만들어 같은 DB로 다시 넣으면, 새 Journal의
     * offset이 0부터 다시 시작해 옛 행과 겹쳐도 <b>새 레코드가 모두 저장된다</b>. 세대 ID가 없을 때는 옛 행과 겹친 새 레코드가
     * "이미 넣음"으로 조용히 버려졌다.
     */
    @Test
    void newJournalSameDatabaseStoresEverything() throws Exception {
        List<TestRecords.Rec> records = TestRecords.generate(300, 777L);
        String first = consumeFreshJournal(temp.resolve("first"), records);
        String second = consumeFreshJournal(temp.resolve("second"), records); // Journal을 지우고 다시 만들었다
        assertTrue(!first.equals(second) && first.length() == 32, first + " / " + second);
        long total = 0;
        long distinct = 0;
        for (StorageLayout.Table table : StorageLayout.load().tables()) {
            total += Long.parseLong(connection.execute("SELECT count() FROM `" + table.name() + "`").strip());
            distinct += Long.parseLong(connection.execute("SELECT uniqExact(journal_generation, journal_offset) FROM `"
                    + table.name() + "`").strip());
        }
        assertEquals(600, total, "두 Journal의 레코드가 모두 있어야 한다");
        assertEquals(600, distinct);
    }

    /** 새 Journal 디렉터리에 레코드를 쓰고 런너로 끝까지 넣는다. 그 Journal의 세대를 돌려준다. */
    private String consumeFreshJournal(Path root, List<TestRecords.Rec> records) throws Exception {
        WriterConfig config = WriterConfig.builder(root.resolve("primary"), JournalNames.STREAM_RECEIVED)
                .mode(WriterConfig.Mode.DURABLE).build();
        String generation;
        writeJournal(config, records);
        try (JournalWriter w = JournalWriter.open(config)) {
            generation = w.generation().toString();
        }
        ReaderConfig reader = new ReaderConfig(config.root(), config.spillRoot(), config.stream(),
                JournalNames.CONSUMER_STORE, ReaderConfig.StartPosition.EARLIEST, Duration.ofMillis(5),
                config.maxRecordBytes());
        ClickHouseStoreWriter writer = new ClickHouseStoreWriter(connection,
                ClickHouseStoreSettings.from(ClickHouseIt.properties()), StorageLayout.load(), Clock.systemUTC());
        ConsumerRunner runner = new ConsumerRunner(reader, writer, ConsumerRunnerConfig.builder()
                .maxBatchRecords(100).maxBatchWait(Duration.ofMillis(50)).flushInterval(Duration.ofMillis(10))
                .commitInterval(Duration.ofMillis(10)).build());
        Thread thread = new Thread(() -> {
            try {
                runner.run();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        thread.start();
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (runner.metrics().committedNextOffset() < records.size() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        runner.requestStop();
        thread.join(10_000);
        assertEquals(records.size(), runner.metrics().committedNextOffset(), () -> runner.metrics().toString());
        assertEquals(records.size(), writer.metrics().rowsWritten(), "새 Journal의 레코드가 걸러졌다");
        return generation;
    }

    private static void writeJournal(WriterConfig config, List<TestRecords.Rec> records) throws Exception {
        JournalRecordBuilder b = new JournalRecordBuilder();
        try (JournalWriter journal = JournalWriter.open(config)) {
            for (TestRecords.Rec r : records) {
                b.reset().eventTimeUs(r.eventMicros()).recvTimeUs(r.recvMicros()).tenantId(r.tenant())
                        .siteId(r.site()).deviceId(r.device()).deviceType(r.deviceType()).moduleId(r.module())
                        .schemaVersion(r.schemaVersion()).raw(r.raw());
                for (Map.Entry<Integer, Object> field : r.values().entrySet()) {
                    int id = field.getKey();
                    switch (field.getValue()) {
                        case String s -> b.addString(id, s);
                        case Long l -> b.addInt64(id, l);
                        case Double d -> b.addDouble(id, d);
                        case Boolean f -> b.addBool(id, f);
                        case byte[] ip -> b.addIp(id, ip, 0, ip.length);
                        case Instant t -> b.addTimestampMicros(id, t.getEpochSecond() * 1_000_000L + t.getNano() / 1000);
                        case long[] list -> {
                            b.beginInt64List(id);
                            for (long v : list) {
                                b.addInt64ListValue(v);
                            }
                        }
                        case List<?> list -> {
                            b.beginStringList(id);
                            for (Object v : list) {
                                b.addStringListValue((String) v);
                            }
                        }
                        default -> throw new IllegalStateException("모르는 값: " + field.getValue());
                    }
                }
                long offset = journal.append(b);
                assertEquals(r.offset(), offset);
            }
            journal.commit();
        }
    }

    private static List<String> rows(QueryEngine engine, SearchQuery query, ExecutionContext ctx) throws Exception {
        List<String> out = new ArrayList<>();
        engine.search(query, ctx, row -> {
            TreeMap<String, String> fields = new TreeMap<>();
            ResultFieldCursor c = row.fields();
            while (c.next()) {
                String value = switch (c.type()) {
                    case STRING, COUNTRY -> c.stringValue().toString();
                    case INT32, INT64 -> Long.toString(c.longValue());
                    case DOUBLE -> Double.toString(c.doubleValue());
                    case BOOL -> Boolean.toString(c.boolValue());
                    case IP -> TestRecords.ipText(c.ipValue());
                    case TIMESTAMP -> Long.toString(c.timestampMicrosValue());
                    case STRING_LIST -> c.stringListValue().toString();
                    case INT64_LIST -> java.util.Arrays.toString(c.longListValue());
                };
                fields.put(c.name(), c.type() + ":" + value);
            }
            out.add(row.timeMicros() + " " + fields + " raw="
                    + row.raw().map(bytes -> new String(bytes, StandardCharsets.UTF_8)).orElse("-"));
            return true;
        });
        return out;
    }

    /** 수의 표기 차이(1 vs 1.0)만 지운다. */
    private static String normalize(String text) {
        return text.replace(".0,", ",").replace(".0]", "]");
    }
}
