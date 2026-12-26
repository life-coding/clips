package dev.clipsplatform.data.realtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import dev.clipsplatform.platform.internalauth.InternalToken;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 룰 적재: 받기 → 로컬 저장 → 기동 복원(digest가 맞을 때만) (realtime-alerting.md §2). */
class RuleLoaderTest {

    private static final InternalToken DEV = InternalToken.fromEnvironment(java.util.Map.of());


    @TempDir
    Path base;

    private static final String SNAPSHOT = TestRecords.snapshot(4, 10,
            TestRecords.rule("fw.a", 1, TestRecords.eq("action", "string", "deny"), "1m", 1, "[]", 60, "null", "null"));

    @Test
    void persistsAndRestoresLocalSnapshot() throws Exception {
        try (FakeAlertingServer server = new FakeAlertingServer(SNAPSHOT, 4)) {
            RuleLoader loader = new RuleLoader(HttpClient.newHttpClient(), server.base(), Optional.empty(), base, DEV);
            assertEquals(Duration.ZERO, loader.pollOnce());
            assertEquals(4, loader.takePending().orElseThrow().revision());
            assertTrue(Files.exists(base.resolve(RuleLoader.LOCAL_FILE)));
            assertEquals(Duration.ZERO, loader.pollOnce(), "since=4 → 304");
            assertTrue(loader.takePending().isEmpty());
        }
        RuleLoader restarted = new RuleLoader(HttpClient.newHttpClient(), java.net.URI.create("http://127.0.0.1:9"),
                Optional.empty(), base, DEV);
        restarted.loadLocal();
        assertEquals(4, restarted.takePending().orElseThrow().revision());
    }

    @Test
    void tamperedLocalSnapshotIsIgnored() throws Exception {
        Files.writeString(base.resolve(RuleLoader.LOCAL_FILE), SNAPSHOT.replace("\"revision\":4", "\"revision\":5"),
                StandardCharsets.UTF_8);
        RuleLoader loader = new RuleLoader(HttpClient.newHttpClient(), java.net.URI.create("http://127.0.0.1:9"),
                Optional.empty(), base, DEV);
        loader.loadLocal();
        assertTrue(loader.takePending().isEmpty(), "digest가 맞지 않으면 싣지 않고 server를 기다린다");
    }
}
