package dev.clipsplatform.data.realtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import dev.clipsplatform.platform.internalauth.InternalToken;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.journal.JournalNames;
import dev.clipsplatform.data.journal.JournalReader;
import dev.clipsplatform.data.journal.ReaderConfig;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 잃은 구간 (작업 K2 할 일 3, streams.md §3.5 S5 결정): realtime은 위치가 지워져도 멈추지 않고 건너뛰며, Journal 알림의 근사 시각을
 * 놓친 구간 보고(RealtimeRuleState.gaps)에 싣는다. 읽기 한도는 written이다(AL-D19).
 */
class RealtimeGapTest {

    private static final String RULE = TestRecords.rule("fw.mass_block", 1, TestRecords.eq("action", "string", "deny"),
            "1m", 3, "[\"src_ip\"]", 900, "null", "null");

    @TempDir
    Path base;

    @Test
    void defaultReaderReadsWrittenAndSkipsLostRanges() {
        RealtimeSettings settings = new RealtimeSettings(base.resolve("journal"), Optional.empty(), URI.create("http://127.0.0.1:1"),
                0, base.resolve("state"), Optional.empty(), 64L << 20, FiringSender.DEFAULT_QUEUE_LIMIT);
        ReaderConfig reader = RealtimeService.readerConfig(settings);
        assertEquals(ReaderConfig.ReadLimit.WRITTEN, reader.readLimit(), "realtime은 쓰인 위치까지 읽는다(AL-D19)");
        assertEquals(ReaderConfig.OutOfRange.SKIP, reader.onOutOfRange(), "realtime은 지워진 구간을 건너뛴다(streams.md §3.5)");
    }

    /** 커밋된 위치가 이미 지워진 채 떠도(예전에는 멈췄다) 잃은 구간을 보고하고 남은 가장 오래된 곳부터 평가·확정한다. */
    @Test
    void lostRangeAtOpenIsReportedWithTimesAndConsumptionContinues() throws Exception {
        try (FakeAlertingServer server = new FakeAlertingServer(TestRecords.snapshot(1, 10_000, RULE), 1);
                TestJournal journal = new TestJournal(base)) {
            long firstEventUs = 0;
            for (int segment = 0; segment < 3; segment++) {
                for (int i = 0; i < 2; i++) {
                    long now = nowMicros();
                    if (firstEventUs == 0) {
                        firstEventUs = now;
                    }
                    journal.firewall(now, 0, "allow", "10.3.0." + (segment * 2 + i + 1));
                }
                journal.commit();
                if (segment < 2) {
                    journal.writer.rotate();
                }
            }
            // realtime이 offset 0에 멈춰 있던 상태 — 마지막 처리 레코드의 발생 시각을 남긴다(잃은 구간 from_time의 원천).
            try (JournalReader reader = new JournalReader(journal.readerFromEarliest())) {
                reader.commit(0, firstEventUs);
            }
            dropOldestSegment(journal.root);
            long written = journal.writer.nextOffset();

            RealtimeSettings settings = new RealtimeSettings(journal.root, Optional.empty(), server.base(), 0,
                    base.resolve("state"), Optional.of("rt-test"), 64L << 20, FiringSender.DEFAULT_QUEUE_LIMIT);
            try (RealtimeService service = RealtimeService.start(settings, RealtimeService.readerConfig(settings),
                    Clock.systemUTC())) {
                await("잃은 구간 보고", () -> gapsTotal(service) == 1);
                JsonObject state = getJson(service, InternalServer.STATE_PATH);
                JsonObject gap = (JsonObject) ((JsonArray) state.find("gaps").orElseThrow()).get(0);
                assertEquals(0, number(gap, "from_offset"));
                assertEquals(2, number(gap, "to_offset"));
                assertEquals(2, number(gap, "records"));
                assertInstanceOf(JsonNull.class, gap.find("generation").orElseThrow(), "세대는 정수 칸에 옮길 수 없다(K2 남은 문제)");
                assertEquals(Firing.timestamp(firstEventUs), ((JsonString) gap.find("from_time").orElseThrow()).value());
                assertInstanceOf(JsonString.class, gap.find("to_time").orElseThrow(), "다시 읽기 시작한 곳의 근사 시각");
                await("건너뛴 뒤 끝까지 확정", () -> service.metrics().snapshot().committedNextOffset() == written);
            }
        }
    }

    @Test
    void sameGapReportedTwiceIsMergedByGenerationAndFrom() {
        GapLog log = new GapLog();
        Instant at = Instant.parse("2026-12-21T00:00:00Z");
        log.record(new GapLog.Gap(Optional.empty(), 10, 20, 0, 0, at));
        log.record(new GapLog.Gap(Optional.empty(), 10, 25, 5, 7, at.plusSeconds(1)));
        log.record(new GapLog.Gap(Optional.empty(), 30, 40, 0, 0, at));
        List<GapLog.Gap> recent = log.recent();
        assertEquals(2, log.total(), "같은 (세대, from_offset)은 한 구간이다");
        GapLog.Gap merged = recent.stream().filter(g -> g.fromOffset() == 10).findFirst().orElseThrow();
        assertEquals(25, merged.toOffset(), "큰 to_offset을 쓴다");
        assertEquals(15, merged.records());
        assertEquals(5, merged.fromTimeUs());
        assertEquals(7, merged.toTimeUs());
        assertEquals(at, merged.detectedAt(), "처음 알아챈 시각을 지킨다");
        assertTrue(recent.size() == 2);
    }

    private static void dropOldestSegment(Path root) throws IOException {
        Path segments = root.resolve(JournalNames.STREAM_RECEIVED).resolve("segments");
        String oldest;
        try (Stream<Path> files = Files.list(segments)) {
            oldest = files.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".seg")).sorted().findFirst()
                    .orElseThrow();
        }
        String stem = oldest.substring(0, oldest.length() - ".seg".length());
        Files.delete(segments.resolve(oldest));
        Files.deleteIfExists(segments.resolve(stem + ".idx"));
    }

    private static long gapsTotal(RealtimeService service) {
        try {
            return number(getJson(service, InternalServer.STATE_PATH), "gaps_total");
        } catch (Exception e) {
            throw new AssertionError("상태 읽기 실패", e);
        }
    }

    private static long number(JsonObject object, String name) {
        return ((JsonNumber) object.find(name).orElseThrow()).longValue();
    }

    private static JsonObject getJson(RealtimeService service, String path) throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + service.internalPort() + path))
                        .header(InternalToken.HEADER, InternalToken.DEVELOPMENT_DEFAULT).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        return (JsonObject) Json.parse(response.body());
    }

    private static long nowMicros() {
        Instant now = Instant.now();
        return now.getEpochSecond() * 1_000_000L + now.getNano() / 1_000L;
    }

    private static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("기다렸지만 오지 않았다: " + what);
            }
            Thread.sleep(10);
        }
    }
}
