package dev.clipsplatform.data.ingest.app;

import static org.junit.jupiter.api.Assertions.fail;

import dev.clipsplatform.data.ingest.config.IngestConfig;
import dev.clipsplatform.data.ingest.config.Json;
import dev.clipsplatform.data.ingest.parse.ParseTestSupport;
import dev.clipsplatform.data.journal.JournalReader;
import dev.clipsplatform.data.journal.JournalRecordView;
import dev.clipsplatform.data.journal.ReaderConfig;
import dev.clipsplatform.data.journal.WriterConfig;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** 프로세스 안 테스트용 ingest-java. Go app_test.go의 startApp·stopAndRead와 같은 일. */
final class TestApp implements AutoCloseable {

    static final String THREE_LISTENERS = """
            {"id": "ngfw-udp", "protocol": "udp", "bind": "127.0.0.1", "port": 0, "device_type": "NGFW"},
            {"id": "ddos-tcp", "protocol": "tcp", "bind": "127.0.0.1", "port": 0, "device_type": "DDOS"},
            {"id": "ips-http", "protocol": "http", "bind": "127.0.0.1", "port": 0, "device_type": "IPS"}""";

    final IngestApp app;
    private boolean stopped;

    private TestApp(IngestApp app) {
        this.app = app;
    }

    static TestApp start(Path journalRoot, Map<String, String> extra, String devices) throws IOException {
        return start(journalRoot, THREE_LISTENERS, extra, devices);
    }

    static TestApp start(Path journalRoot, String listeners, Map<String, String> extra, String devices)
            throws IOException {
        Map<String, String> settings = new LinkedHashMap<>();
        settings.put("data.journal.root", journalRoot.toString());
        settings.put("data.journal.mode", "durable");
        settings.put("data.journal.segment_bytes", "2MiB");
        settings.put("data.journal.block_bytes", "64KiB");
        settings.put("data.journal.max_record_bytes", "600KiB");
        settings.put("data.journal.commit_interval", "20ms");
        settings.put("data.ingest.metrics_addr", "127.0.0.1:0");
        settings.put("data.ingest.parse_workers", "2");
        settings.putAll(extra);
        StringBuilder sj = new StringBuilder("{");
        settings.forEach((k, v) -> {
            if (sj.length() > 1) {
                sj.append(',');
            }
            Json.quote(sj, k);
            sj.append(':');
            Json.quote(sj, v);
        });
        sj.append('}');
        String json = "{\"settings\": %s, \"devices\": %s, \"listeners\": [%s]}"
                .formatted(sj, devices == null || devices.isEmpty() ? "[]" : devices, listeners);
        IngestMain.httpServerLimits();
        return new TestApp(IngestApp.start(IngestConfig.parse(json)));
    }

    String addr(String id) {
        var a = app.address(id).orElseThrow();
        return a.getHostString() + ":" + a.getPort();
    }

    /** 정상 종료한 뒤 Journal의 레코드를 처음부터 모두 읽는다. */
    List<Rec> stopAndRead() throws IOException {
        stopped = true;
        app.stop();
        return readAll();
    }

    /**
     * 레코드의 헤더 값. 디코딩한 뷰를 통째로 들고 있으면 3만 건에서 필드 객체로 힙이 찬다 — 테스트가 보는 헤더만 남긴다.
     */
    record Rec(int moduleId, int flags, long deviceId, int siteId, int tenantId, long recvTimeUs, int schemaVersion) {
        boolean hasFlag(int bit) {
            return (flags & bit) != 0;
        }
    }

    /** Journal의 레코드를 처음부터 모두 읽는다. */
    List<Rec> readAll() throws IOException {
        WriterConfig jc = app.journalConfig();
        ReaderConfig rc = new ReaderConfig(jc.root(), jc.spillRoot(), IngestApp.STREAM, "test",
                ReaderConfig.StartPosition.EARLIEST, ReaderConfig.DEFAULT_POLL_INTERVAL, 1 << 20);
        List<Rec> out = new ArrayList<>();
        try (JournalReader r = new JournalReader(rc)) {
            while (r.next()) {
                JournalRecordView v = ParseTestSupport.decode(r.recordBytes());
                out.add(new Rec(v.moduleId(), v.flags(), v.deviceId(), v.siteId(), v.tenantId(), v.recvTimeUs(),
                        v.schemaVersion()));
            }
        }
        return out;
    }

    /** 종료했다고 표시한다(테스트가 stop을 직접 부르고 오류를 따로 볼 때). */
    void markStopped() {
        stopped = true;
    }

    @Override
    public void close() throws IOException {
        if (!stopped) {
            stopped = true;
            app.stop();
        }
    }

    static void waitFor(String what, BooleanSupplier cond) {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!cond.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                fail(what + ": 시간 초과");
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("인터럽트");
            }
        }
    }

    static final HttpClient CLIENT = HttpClient.newHttpClient();

    static HttpResponse<String> post(String url, byte[] body, Map<String, String> headers)
            throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .header("Content-Type", "application/x-ndjson");
        headers.forEach(b::setHeader);
        return CLIENT.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** {"raw": "<line>"}\n. 줄은 UTF-8이 아닐 수도 있어 ISO-8859-1로 풀었다가 JSON으로 다시 쓴다. */
    static String ndjsonLine(byte[] raw) {
        StringBuilder sb = new StringBuilder("{\"raw\":");
        Json.quote(sb, new String(raw, java.nio.charset.StandardCharsets.UTF_8));
        return sb.append("}\n").toString();
    }
}
