package dev.clipsplatform.data.realtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import dev.clipsplatform.platform.internalauth.InternalToken;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.journal.JournalNames;
import dev.clipsplatform.data.journal.ReaderConfig;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 가짜 server로 발동 넘김 통합 시험 (작업 R1 완료 기준 2·3). realtime 프로세스 조립 전체(룰 long-poll → Journal 소비 → 평가 →
 * HTTP 넘김 → 위치 확정)를 돌리고, 레코드 → 발동 넘김 지연을 잰다. 부하 측정이 아니다 — 레코드 몇 건씩만 쓴다.
 */
class RealtimeHandoverTest {

    private static final String RULE = TestRecords.rule("fw.mass_block", 1, TestRecords.eq("action", "string", "deny"),
            "1m", 3, "[\"src_ip\"]", 900, "null", "null");

    @TempDir
    Path base;

    private RealtimeService start(FakeAlertingServer server, TestJournal journal) throws Exception {
        RealtimeSettings settings = new RealtimeSettings(journal.root, Optional.empty(), server.base(), 0,
                base.resolve("state"), Optional.of("rt-test"), 64L << 20, FiringSender.DEFAULT_QUEUE_LIMIT);
        // 운영 기본값(시작 latest, head 다시 읽기 50ms — alerting.md §4.2.2 #3)으로 읽는다.
        ReaderConfig reader = ReaderConfig.of(journal.root, null, JournalNames.STREAM_RECEIVED,
                JournalNames.CONSUMER_REALTIME);
        RealtimeService service = RealtimeService.start(settings, reader, Clock.systemUTC());
        await("룰 적재", () -> service.engine().appliedRevision().isPresent());
        return service;
    }

    @Test
    void firesAreHandedOverAndPositionIsCommittedAfterAck() throws Exception {
        List<Double> recvToHandoverMillis = new ArrayList<>();
        List<Double> commitToHandoverMillis = new ArrayList<>();
        try (FakeAlertingServer server = new FakeAlertingServer(TestRecords.snapshot(1, 10_000, RULE), 1);
                TestJournal journal = new TestJournal(base);
                RealtimeService service = start(server, journal)) {
            for (int trial = 0; trial < 20; trial++) {
                String ip = "10.1.0." + (trial + 1);
                long lastRecvUs = 0;
                for (int i = 0; i < 3; i++) {
                    lastRecvUs = nowMicros();
                    journal.firewall(lastRecvUs, 0, "deny", ip);
                }
                journal.commit();
                long committedNanos = System.nanoTime();
                await("발동 " + ip, () -> find(server, "src_ip=" + ip).isPresent());
                FakeAlertingServer.Received fire = find(server, "src_ip=" + ip).orElseThrow();
                assertEquals("fire", fire.kind());
                assertEquals(3, fire.count());
                assertEquals(Firing.timestamp(lastRecvUs), fire.firstRecvTime(), "t0 = 세 번째 로그의 수신 시각");
                recvToHandoverMillis.add((fire.receivedAt().toEpochMilli() * 1000.0 - lastRecvUs) / 1000.0);
                commitToHandoverMillis.add((fire.receivedNanos() - committedNanos) / 1_000_000.0);
            }
            long written = journal.writer.nextOffset();
            await("발동 확인 뒤 위치 확정", () -> service.metrics().snapshot().committedNextOffset() == written);

            // 룰 상태는 1초 평가 때 내놓는다(RuleEngine.publish) — 마지막 키가 보일 때까지 기다린다(시간 상한 있음).
            await("상태 API에 키 20개", () -> keysTracked(service) == 20);
            JsonObject state = getJson(service, InternalServer.STATE_PATH);
            assertEquals(1, ((JsonNumber) state.find("applied_revision").orElseThrow()).longValue());
            JsonObject rule = (JsonObject) ((JsonArray) state.find("rules").orElseThrow()).get(0);
            assertEquals("ok", ((JsonString) rule.find("state").orElseThrow()).value());
            // 지표의 커밋 위치는 1초 커밋 주기에 갱신된다 — 적체 0이 보일 때까지 기다린다.
            await("지표 적체 0", () -> lagRecords(service) == 0);
            JsonObject metrics = getJson(service, InternalServer.METRICS_PATH);
            JsonObject consumer = (JsonObject) ((JsonArray) metrics.find("consumers").orElseThrow()).get(0);
            assertEquals("realtime", ((JsonString) consumer.find("consumer").orElseThrow()).value());

            RealtimeMetrics.Snapshot snapshot = service.metrics().snapshot();
            report("기록(수신 시각) → server 받음", recvToHandoverMillis);
            report("Journal commit → server 받음", commitToHandoverMillis);
            System.out.printf("[R1 지연] 묶음 평가 평균 %.3f ms, 최대 %.3f ms (묶음 %d개, 레코드 %d건); 판정 → 응답 최대 %.1f ms%n",
                    snapshot.batchMillisAvg(), snapshot.batchMillisMax(), snapshot.batches(),
                    snapshot.recordsEvaluated(), snapshot.handoverMillisMax());
        }
        // 5초 예산(AL-N5)을 넘지 않아야 한다. 단계 몫(900ms)으로 걸면 공유 CI 러너의 GC·JIT 멈춤에 흔들려 예산 전체로 건다 —
        // 측정값은 위 출력([R1 지연])으로 본다.
        assertTrue(Collections.max(commitToHandoverMillis) < 5_000, "commit → 넘김 최대: " + commitToHandoverMillis);
    }

    @Test
    void serverFailureResendsSameFiringAndHoldsPosition() throws Exception {
        try (FakeAlertingServer server = new FakeAlertingServer(TestRecords.snapshot(1, 10_000, RULE), 1);
                TestJournal journal = new TestJournal(base);
                RealtimeService service = start(server, journal)) {
            server.failFirst.set(2);
            for (int i = 0; i < 3; i++) {
                journal.firewall(nowMicros(), 0, "deny", "10.2.0.1");
            }
            journal.commit();
            long written = journal.writer.nextOffset();
            await("첫 실패", () -> server.firingRequests.get() >= 1);
            assertTrue(service.metrics().snapshot().committedNextOffset() < written,
                    "server가 받기 전에는 위치를 확정하지 않는다(§4)");
            await("다시 보내 받음", () -> server.firings.stream().anyMatch(f -> f.kind().equals("fire")));
            List<String> ids = server.firings.stream().map(FakeAlertingServer.Received::firingId).distinct().toList();
            assertEquals(1, ids.size(), "같은 firing_id로 다시 보낸다(멱등): " + server.firings);
            assertEquals(3, server.firings.size(), "실패 2번 + 성공 1번");
            await("받은 뒤 위치 확정", () -> service.metrics().snapshot().committedNextOffset() == written);
            assertTrue(service.metrics().snapshot().sendFailures() >= 2);
        }
    }

    @Test
    void restartResumesFromCommittedPositionNotLatest() throws Exception {
        // 재시작(업그레이드·OOM) 동안 쌓인 레코드도 평가한다: 커밋 위치부터 읽는다(latest부터 읽으면 그 구간을 건너뛴다).
        try (FakeAlertingServer server = new FakeAlertingServer(TestRecords.snapshot(1, 10_000, RULE), 1);
                TestJournal journal = new TestJournal(base)) {
            try (RealtimeService first = start(server, journal)) {
                journal.firewall(nowMicros(), 0, "allow", "10.3.0.1");
                journal.commit();
                long written = journal.writer.nextOffset();
                await("첫 실행이 위치를 확정", () -> first.metrics().snapshot().committedNextOffset() == written);
            }
            // 멈춘 동안 들어온 세 건 — 다음 실행이 읽어야 발동한다.
            for (int i = 0; i < 3; i++) {
                journal.firewall(nowMicros(), 0, "deny", "10.3.0.9");
            }
            journal.commit();
            try (RealtimeService second = start(server, journal)) {
                await("멈춘 동안 쌓인 레코드로 발동", () -> find(server, "src_ip=10.3.0.9").isPresent());
                assertEquals("fire", find(server, "src_ip=10.3.0.9").orElseThrow().kind());
                assertTrue(second.engine().appliedRevision().isPresent());
            }
        }
    }

    private static Optional<FakeAlertingServer.Received> find(FakeAlertingServer server, String groupValue) {
        return server.firings.stream().filter(f -> f.groupValues().contains(groupValue)).findFirst();
    }

    private static long keysTracked(RealtimeService service) {
        JsonObject state = getJsonQuietly(service, InternalServer.STATE_PATH);
        JsonArray rules = (JsonArray) state.find("rules").orElseThrow();
        return rules.size() == 0 ? -1
                : ((JsonNumber) ((JsonObject) rules.get(0)).find("keys_tracked").orElseThrow()).longValue();
    }

    private static long lagRecords(RealtimeService service) {
        JsonObject metrics = getJsonQuietly(service, InternalServer.METRICS_PATH);
        JsonObject consumer = (JsonObject) ((JsonArray) metrics.find("consumers").orElseThrow()).get(0);
        return consumer.find("lag_records").orElseThrow() instanceof JsonNumber lag ? lag.longValue() : -1;
    }

    private static JsonObject getJsonQuietly(RealtimeService service, String path) {
        try {
            return getJson(service, path);
        } catch (Exception e) {
            throw new AssertionError(path + " 읽기 실패", e);
        }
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

    private static void report(String what, List<Double> millis) {
        List<Double> sorted = new ArrayList<>(millis);
        Collections.sort(sorted);
        double p50 = sorted.get(sorted.size() / 2);
        double p95 = sorted.get((int) Math.ceil(sorted.size() * 0.95) - 1);
        System.out.printf("[R1 지연] %s: n=%d p50 %.1f ms, p95 %.1f ms, 최대 %.1f ms%n", what, sorted.size(), p50, p95,
                sorted.get(sorted.size() - 1));
    }
}
