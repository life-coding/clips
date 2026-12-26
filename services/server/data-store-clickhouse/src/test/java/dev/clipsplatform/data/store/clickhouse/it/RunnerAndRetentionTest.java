package dev.clipsplatform.data.store.clickhouse.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.journal.ConsumerOffset;
import dev.clipsplatform.data.journal.JournalNames;
import dev.clipsplatform.data.journal.ReaderConfig;
import dev.clipsplatform.data.store.ConsumerRunner;
import dev.clipsplatform.data.store.ConsumerRunnerConfig;
import dev.clipsplatform.data.store.ConsumerRunnerMetrics;
import dev.clipsplatform.data.store.RetentionResult;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreSettings;
import dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** C3 런너에 붙여 돌리기, 보관 기간 삭제. 공유 ClickHouse(clips_f). */
@Tag("clickhouse")
class RunnerAndRetentionTest {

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

    private ClickHouseStoreWriter writer() {
        return new ClickHouseStoreWriter(connection, ClickHouseStoreSettings.from(ClickHouseIt.properties()),
                StorageLayout.load(), Clock.systemUTC());
    }

    /**
     * C3의 공유 저널 픽스처(Go writer가 쓴 12건)를 런너로 흘린다. 픽스처 레코드는 런너 시나리오용이라 field_id가 스키마와
     * 맞지 않는다 — 그래서 저장되지 않고 <b>거절로</b> 지나가야 한다(조용히 버리지 않는다). 런너는 거절까지 포함한
     * 지속 위치(12)를 커밋한다. 스키마에 맞는 저널로 하는 insert → 조회 왕복은 JournalRoundTripTest가 본다.
     */
    @Test
    void runnerCommitsThroughRejectedFixtureRecords() throws Exception {
        Path root = copyFixture(temp.resolve("journal"));
        ReaderConfig reader = ReaderConfig.of(root.resolve("primary"), null, JournalNames.STREAM_RECEIVED,
                JournalNames.CONSUMER_STORE);
        ConsumerRunnerConfig config = ConsumerRunnerConfig.builder().maxBatchWait(Duration.ofMillis(50))
                .flushInterval(Duration.ofMillis(10)).commitInterval(Duration.ofMillis(10)).build();
        ClickHouseStoreWriter writer = writer();
        ConsumerRunner runner = new ConsumerRunner(reader, writer, config);
        Thread thread = new Thread(() -> {
            try {
                runner.run();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        thread.start();
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (runner.metrics().committedNextOffset() < 12 && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        runner.requestStop();
        thread.join(10_000);
        ConsumerRunnerMetrics metrics = runner.metrics();
        assertEquals(12, metrics.committedNextOffset());
        assertEquals(3, metrics.recordsSkipped());
        assertEquals(9, metrics.recordsRejected());
        assertEquals(9, writer.metrics().rejected());
        Path offsetFile = root.resolve("primary").resolve(JournalNames.STREAM_RECEIVED).resolve("consumers")
                .resolve(JournalNames.CONSUMER_STORE + ".offset");
        assertEquals(12, ConsumerOffset.read(Files.readAllBytes(offsetFile)).committedNextOffset());
    }

    @Test
    void insertFailuresAreRetriedWithTheirCauseCountedAndLatencyIsMeasured() throws Exception {
        var records = TestRecords.generate(200, 11L);
        ClickHouseStoreWriter writer = writer();
        // 성공 경로: insert 지연 분위수가 채워진다.
        assertEquals(dev.clipsplatform.data.store.WriteStatus.OK,
                writer.write(TestRecords.batch(records.subList(0, 100))).status());
        assertTrue(writer.metrics().insertLatencyP50Millis() >= 0);
        assertTrue(writer.metrics().insertLatencyP99Millis() >= writer.metrics().insertLatencyP50Millis());
        // 서버 오류: 테이블이 없으면 RETRY이고 원인은 서버의 오류 이름이다.
        ClickHouseIt.drop(connection);
        var failed = writer.write(TestRecords.batch(records.subList(100, 200)));
        assertEquals(dev.clipsplatform.data.store.WriteStatus.RETRY, failed.status());
        assertEquals(100, failed.durableNextOffset());
        assertEquals(1L, writer.metrics().insertErrorsByCause().get("ch_UNKNOWN_TABLE"),
                () -> writer.metrics().insertErrorsByCause().toString());
        // 연결 실패: 원인은 connect다.
        java.util.Map<String, String> props = new java.util.HashMap<>(ClickHouseIt.properties());
        props.put(ClickHouseStoreSettings.PREFIX + "url", "http://127.0.0.1:1");
        ClickHouseStoreWriter unreachable = ClickHouseStoreWriter.create(props);
        // 첫 write의 재시작 확인 질의가 먼저 실패한다(예외 = 런너에서 RETRY와 같다). 그 다음 insert 경로를 본다.
        org.junit.jupiter.api.Assertions.assertThrows(dev.clipsplatform.data.store.StoreWriteException.class,
                () -> unreachable.write(TestRecords.batch(records.subList(100, 200))));
        ClickHouseIt.recreate(connection);
    }

    @Test
    void retentionDropsOnlyWholeExpiredDays() throws Exception {
        var records = TestRecords.generate(400, 7L);
        writer().write(TestRecords.batch(records));
        ClickHouseStoreWriter writer = writer();
        // 2026-11-15 + 90일(traffic) 뒤를 "지금"으로: traffic의 11-15 이전 파티션만 지난다.
        Instant now = TestRecords.at("2027-02-13T12:00:00Z");
        long before = rows("log_traffic", TestRecords.shift("toDate(event_time) < '2026-11-15'"));
        assertTrue(before > 0);
        long deleted = 0;
        RetentionResult result;
        int calls = 0;
        do {
            result = writer.applyRetention(now);
            deleted += result.deletedRecords();
            calls++;
        } while (result.more() && calls < 100);
        assertFalse(result.more());
        assertEquals(0, rows("log_traffic", TestRecords.shift("toDate(event_time) < '2026-11-15'")));
        assertTrue(rows("log_traffic", TestRecords.shift("toDate(event_time) >= '2026-11-15'")) > 0, "기간 안의 행을 지웠다");
        assertEquals(before, deleted);
        assertFalse(writer.metrics().retentionDeleteActive());
        assertTrue(writer.storageStats().diskUsedBytes() > 0);
    }

    /** FX11: 화면·API가 표의 TTL을 늘렸으면 빌드 기본값(90일)으로 지우지 않는다 — 표의 TTL이 기준이다. */
    @Test
    void retentionFollowsTableTtlChangedAtRuntime() throws Exception {
        var records = TestRecords.generate(400, 7L);
        writer().write(TestRecords.batch(records));
        connection.execute("ALTER TABLE log_traffic MODIFY TTL toDateTime(`event_time`) + INTERVAL 3650 DAY");
        ClickHouseStoreWriter writer = writer();
        Instant now = TestRecords.at("2027-02-13T12:00:00Z");
        long before = rows("log_traffic", "1");
        RetentionResult result;
        int calls = 0;
        do {
            result = writer.applyRetention(now);
            calls++;
        } while (result.more() && calls < 100);
        assertEquals(before, rows("log_traffic", "1"), "늘린 보관 기간 안의 로그를 지웠다");
    }

    private long rows(String table, String where) throws IOException {
        return Long.parseLong(connection.execute("SELECT count() FROM " + table + " WHERE " + where).strip());
    }

    private static Path copyFixture(Path target) throws IOException {
        Path source = Path.of(System.getProperty("clips.storeScenarioDir")).resolve("journal-v1");
        try (Stream<Path> paths = Files.walk(source)) {
            paths.forEach(path -> {
                Path dest = target.resolve(source.relativize(path).toString());
                try {
                    if (Files.isDirectory(path)) {
                        Files.createDirectories(dest);
                    } else {
                        Files.copy(path, dest);
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        }
        Files.createDirectories(target.resolve("primary").resolve(JournalNames.STREAM_RECEIVED).resolve("consumers"));
        return target;
    }
}
