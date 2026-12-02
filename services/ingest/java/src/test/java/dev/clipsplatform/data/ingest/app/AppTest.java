package dev.clipsplatform.data.ingest.app;

import static dev.clipsplatform.data.ingest.app.TestApp.ndjsonLine;
import static dev.clipsplatform.data.ingest.app.TestApp.post;
import static dev.clipsplatform.data.ingest.app.TestApp.waitFor;
import static dev.clipsplatform.data.ingest.parse.ParseTestSupport.goldenLine;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import dev.clipsplatform.data.ingest.config.Json;
import dev.clipsplatform.data.ingest.metrics.ListenerCounters;
import dev.clipsplatform.data.ingest.parse.RecordFlags;
import dev.clipsplatform.data.journal.JournalWriteException;
import dev.clipsplatform.data.journal.JournalRecordView;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 프로세스 안 왕복 테스트: 루프백 소켓 → 수신기 → 파이프라인 → Journal → reader. 외부 서비스를 쓰지 않는다.
 * <b>시나리오는 Go 구현의 app_test.go와 같다</b>(D1·E1 비교 조건). loggen 왕복은 {@code LoggenRoundTripTest}.
 */
class AppTest {

    @TempDir
    Path dir;

    private static String url(TestApp a) {
        return "http://" + a.addr("aips-http") + "/api/v1/ingest/raw";
    }

    private static String repeat(String s, int n) {
        return s.repeat(n);
    }

    private static Map<Integer, Integer> countBy(List<JournalRecordView> recs) {
        Map<Integer, Integer> m = new TreeMap<>();
        for (JournalRecordView r : recs) {
            m.merge(r.moduleId(), 1, Integer::sum);
        }
        return m;
    }

    private static ListenerCounters listener(TestApp a, String id) {
        return a.app.registry().listeners().stream().filter(l -> l.id().equals(id)).findFirst().orElseThrow();
    }

    @Test
    void allProtocolsToJournal() throws Exception {
        try (TestApp a = TestApp.start(dir, Map.of(), "")) {
            int n = 50;
            byte[] xtg = goldenLine("traffic_allow");
            try (DatagramSocket udp = new DatagramSocket()) {
                String[] hp = a.addr("xtg-udp").split(":");
                InetSocketAddress to = new InetSocketAddress(hp[0], Integer.parseInt(hp[1]));
                byte[] msg = java.util.Arrays.copyOf(xtg, xtg.length + 1);
                msg[xtg.length] = '\n';
                for (int i = 0; i < n; i++) {
                    udp.send(new DatagramPacket(msg, msg.length, to));
                }
            }
            byte[] dpx = goldenLine("dpxIps");
            ByteArrayOutputStream stream = new ByteArrayOutputStream();
            for (int i = 0; i < n; i++) {
                if (i % 2 == 0) { // octet-counting과 줄바꿈 프레이밍을 한 연결에 섞는다
                    stream.write((dpx.length + " ").getBytes(StandardCharsets.US_ASCII));
                    stream.write(dpx);
                } else {
                    stream.write(dpx);
                    stream.write('\n');
                }
            }
            sendTcp(a, stream.toByteArray());

            String aips = ndjsonLine(goldenLine("Aips_Event"));
            HttpResponse<String> resp = post(url(a), repeat(aips, n).getBytes(StandardCharsets.UTF_8), Map.of());
            assertEquals(200, resp.statusCode(), resp.body());
            assertTrue(resp.body().contains("\"accepted\":50"), resp.body());

            waitFor("UDP·TCP 수신", () -> a.app.registry().append.events.get() >= 3L * n);
            List<JournalRecordView> recs = a.stopAndRead();
            Map<Integer, Integer> got = countBy(recs);
            assertEquals(Map.of(1000004, n, 2101, n, 3020, n), got, "모듈별 건수");
            for (JournalRecordView r : recs) {
                assertTrue(r.hasFlag(RecordFlags.DEVICE_UNKNOWN) && r.deviceId() == 0,
                        "등록되지 않은 송신 주소는 device_id 0 + FLAG_DEVICE_UNKNOWN");
                assertTrue(r.recvTimeUs() != 0 && r.schemaVersion() != 0, "recv_time·schema_version");
            }
        }
    }

    private static void sendTcp(TestApp a, byte[] payload) throws IOException {
        String[] hp = a.addr("dpx-tcp").split(":");
        try (Socket s = new Socket(hp[0], Integer.parseInt(hp[1]))) {
            s.getOutputStream().write(payload);
        }
    }

    @Test
    void registeredDeviceAndForgedBodyFields() throws Exception {
        try (TestApp a = TestApp.start(dir, Map.of(),
                "[{\"addr\": \"127.0.0.1\", \"device_id\": 77, \"site_id\": 5, \"tenant_id\": 0}]")) {
            // 본문의 tenant_id·device_id는 위조할 수 있으므로 읽지 않는다 (ingest.yaml).
            StringBuilder line = new StringBuilder("{\"raw\":");
            Json.quote(line, new String(goldenLine("Aips_Event"), StandardCharsets.UTF_8));
            line.append(",\"tenant_id\":9,\"device_id\":1234}\n");
            HttpResponse<String> resp = post(url(a), line.toString().getBytes(StandardCharsets.UTF_8), Map.of());
            assertEquals(200, resp.statusCode(), resp.body());
            // 200은 Commit까지 끝났다는 뜻이다. writer가 열려 있는 지금 reader가 바로 읽을 수 있어야 한다.
            assertEquals(1, a.readAll().size(), "200 뒤 바로 읽은 레코드 — Commit하지 않고 답했다");
            List<JournalRecordView> recs = a.stopAndRead();
            assertEquals(1, recs.size());
            JournalRecordView r = recs.get(0);
            assertEquals(77, r.deviceId());
            assertEquals(5, r.siteId());
            assertEquals(0, r.tenantId());
            assertFalse(r.hasFlag(RecordFlags.DEVICE_UNKNOWN), "등록 장비 값이 아니다");
        }
    }

    @Test
    void httpContract() throws Exception {
        try (TestApp a = TestApp.start(dir,
                Map.of("data.ingest.http.max_lines", "8", "data.ingest.http.max_line_bytes", "4096"), "")) {
            String raw = ndjsonLine(goldenLine("Aips_Event"));
            byte[] one = raw.getBytes(StandardCharsets.UTF_8);

            // 415 형식
            assertEquals(415, post(url(a), one, Map.of("Content-Type", "application/json")).statusCode());
            assertEquals(415, post(url(a), one, Map.of("Content-Encoding", "br")).statusCode());
            // 413 줄 수
            HttpResponse<String> r413 = post(url(a), repeat(raw, 9).getBytes(StandardCharsets.UTF_8), Map.of());
            assertEquals(413, r413.statusCode());
            assertTrue(r413.body().contains("payload-too-large"), r413.body());
            // 400 깨진 gzip
            assertEquals(400, post(url(a), "not gzip".getBytes(StandardCharsets.UTF_8),
                    Map.of("Content-Encoding", "gzip")).statusCode());

            // 줄 단위 거절과 gzip
            String body = String.join("\n",
                    raw.strip(), // 1 받음
                    "", // 2 빈 줄: 세지 않는다
                    "{\"raw\": 1}", // 3 raw_not_string
                    "[1,2]", // 4 not_an_object
                    "{\"raw\": \"x\"", // 5 invalid_json
                    "{\"other\": \"x\", \"nested\": {\"raw\": \"y\"}}", // 6 raw_missing (중첩 raw는 최상위가 아니다)
                    "{\"raw\": \"\"}", // 7 raw_empty
                    "{\"\\u0072aw\": \"LEEF:2.0|AhnLab|AIPS|1.0|event||sid=1\"}"); // 8 이스케이프된 키도 raw
            HttpResponse<String> resp = post(url(a), gzip(body.getBytes(StandardCharsets.UTF_8)),
                    Map.of("Content-Encoding", "gzip"));
            assertEquals(200, resp.statusCode(), resp.body());
            @SuppressWarnings("unchecked")
            Map<String, Object> res = (Map<String, Object>) Json.parse(resp.body());
            Map<String, Integer> want = Map.of("raw_not_string", 3, "not_an_object", 4, "invalid_json", 5,
                    "raw_missing", 6, "raw_empty", 7);
            assertEquals(2, ((BigDecimal) res.get("accepted")).intValue(), resp.body());
            assertEquals(want.size(), ((BigDecimal) res.get("rejected")).intValue(), resp.body());
            for (Object o : (List<?>) res.get("rejections")) {
                Map<?, ?> rj = (Map<?, ?>) o;
                List<?> lines = (List<?>) rj.get("lines");
                assertEquals(1, lines.size());
                assertEquals(want.get((String) rj.get("reason")), ((BigDecimal) lines.get(0)).intValue(),
                        "사유 " + rj.get("reason"));
            }
            assertTrue(resp.headers().firstValue("X-Request-Id").isPresent(), "X-Request-Id");

            // 줄 길이 초과는 그 줄만
            String longLine = ndjsonLine("a".repeat(5000).getBytes(StandardCharsets.UTF_8));
            HttpResponse<String> r2 = post(url(a), (longLine + raw).getBytes(StandardCharsets.UTF_8), Map.of());
            assertEquals(200, r2.statusCode(), r2.body());
            assertTrue(r2.body().contains("\"accepted\":1") && r2.body().contains("line_too_long"), r2.body());
        }
    }

    private static byte[] gzip(byte[] b) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream z = new GZIPOutputStream(out)) {
            z.write(b);
        }
        return out.toByteArray();
    }

    @Test
    void tcpFramingAdversarial() throws Exception {
        try (TestApp a = TestApp.start(dir, Map.of("data.ingest.syslog.max_message_bytes", "2048"), "")) {
            byte[] dpx = goldenLine("dpxIps");
            ByteArrayOutputStream s = new ByteArrayOutputStream();
            // 상한을 넘는 octet 프레임은 길이만큼 건너뛰고 다음 프레임을 읽는다.
            s.write(("3000 " + "x".repeat(3000)).getBytes(StandardCharsets.US_ASCII));
            s.write((dpx.length + " ").getBytes(StandardCharsets.US_ASCII));
            s.write(dpx);
            // 상한을 넘는 줄은 다음 LF까지 버린다.
            s.write(("y".repeat(3000) + "\n").getBytes(StandardCharsets.US_ASCII));
            s.write(dpx);
            s.write('\n');
            // 잘린 octet 프레임: 길이만큼 오기 전에 연결이 끊긴다.
            s.write((dpx.length + " ").getBytes(StandardCharsets.US_ASCII));
            s.write(dpx, 0, 10);
            sendTcp(a, s.toByteArray());
            // 길이 칸이 깨진 프레임: 이 연결은 끊지만 그 전 메시지는 들어간다.
            ByteArrayOutputStream s2 = new ByteArrayOutputStream();
            s2.write(dpx);
            s2.write('\n');
            s2.write("12x4 abc".getBytes(StandardCharsets.US_ASCII));
            sendTcp(a, s2.toByteArray());

            waitFor("TCP", () -> a.app.registry().append.events.get() >= 3);
            ListenerCounters l = listener(a, "dpx-tcp");
            waitFor("잘림 집계", () -> l.truncated.sum() >= 1);
            assertEquals(2, l.oversize.sum(), "상한 초과");
            assertEquals(3, a.stopAndRead().size(), "레코드 수");
        }
    }

    @Test
    void tcpConnectionLimit() throws Exception {
        try (TestApp a = TestApp.start(dir, Map.of("data.ingest.tcp.max_connections", "1"), "")) {
            String[] hp = a.addr("dpx-tcp").split(":");
            try (Socket c1 = new Socket(hp[0], Integer.parseInt(hp[1]))) {
                ListenerCounters l = listener(a, "dpx-tcp");
                waitFor("첫 연결", () -> l.connections.get() == 1);
                try (Socket c2 = new Socket(hp[0], Integer.parseInt(hp[1]))) {
                    c2.setSoTimeout(2000);
                    InputStream in = c2.getInputStream();
                    int r;
                    try {
                        r = in.read();
                    } catch (IOException e) {
                        r = -1; // RST도 닫힘이다
                    }
                    assertEquals(-1, r, "상한을 넘는 연결은 닫혀야 한다");
                }
                assertEquals(1, l.connRejected.sum(), "거절한 연결을 센다");
                assertNotNull(c1);
            }
        }
    }

    /**
     * Journal이 가득 차면(NO_SPACE) HTTP는 조용히 버리지 않고 unprocessed_from_line 또는 503 + Retry-After로 알린다.
     * 200으로 받았다고 답한 줄은 Commit까지 끝나 지속되어 있어야 한다(D1 중 결정 ①).
     */
    @Test
    void journalFullBackpressure() throws Exception {
        TestApp a = TestApp.start(dir, Map.of("data.journal.primary_max_bytes", "2MiB"), "");
        try {
            // 압축이 되지 않게 줄마다 난수 바이트를 붙인다(LZ4가 반복 바이트를 거의 없애 버린다). 한도(2MiB)가 세그먼트
            // 사전 할당 크기와 같아 첫 블록을 내보낼 때부터 NO_SPACE다(Go 테스트와 같은 설정).
            SecureRandom rnd = new SecureRandom();
            byte[] pad = new byte[1500];
            boolean sawPartial = false;
            boolean saw503 = false;
            int accepted = 0;
            String base = new String(goldenLine("Aips_Event"), StandardCharsets.UTF_8);
            for (int req = 0; req < 5 && !saw503; req++) {
                StringBuilder body = new StringBuilder();
                for (int i = 0; i < 200; i++) {
                    rnd.nextBytes(pad);
                    body.append(ndjsonLine((base + "\tpad=" + HexFormat.of().formatHex(pad))
                            .getBytes(StandardCharsets.UTF_8)));
                }
                HttpResponse<String> resp = post(url(a), body.toString().getBytes(StandardCharsets.UTF_8), Map.of());
                switch (resp.statusCode()) {
                    case 200 -> {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> res = (Map<String, Object>) Json.parse(resp.body());
                        int acc = ((BigDecimal) res.get("accepted")).intValue();
                        accepted += acc;
                        Object from = res.get("unprocessed_from_line");
                        if (from != null) {
                            sawPartial = true;
                            assertTrue(resp.headers().firstValue("Retry-After").isPresent(), "Retry-After");
                            assertEquals(acc + 1, ((BigDecimal) from).intValue(), "부분 처리 응답: " + resp.body());
                        }
                    }
                    case 503 -> {
                        saw503 = true;
                        assertTrue(resp.headers().firstValue("Retry-After").isPresent(), "503에 Retry-After");
                    }
                    default -> fail(resp.statusCode() + " " + resp.body());
                }
            }
            assertTrue(sawPartial || saw503, "Journal을 채웠는데 역압 응답이 없었다");
            // 가득 찬 채로 닫으면 내보내지 못한 블록 때문에 close가 NO_SPACE를 던질 수 있다. 그 블록의 줄은 200으로 답하지
            // 않았다(Commit 실패 → 503). 종료는 그 오류를 숨기지 않는다.
            a.markStopped();
            try {
                a.app.stop();
            } catch (IOException e) {
                assertTrue(hasNoSpace(e), "종료 오류: " + e);
            }
            assertEquals(accepted, a.readAll().size(), "Journal 건수 = 받았다고(200) 답한 줄 수");
        } finally {
            a.close();
        }
    }

    private static boolean hasNoSpace(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof JournalWriteException j && j.reason() == JournalWriteException.Reason.NO_SPACE) {
                return true;
            }
        }
        return false;
    }

    @Test
    @SuppressWarnings("unchecked")
    void metricsEndpoint() throws Exception {
        try (TestApp a = TestApp.start(dir, Map.of(), "")) {
            post(url(a), ndjsonLine(goldenLine("Aips_Event")).getBytes(StandardCharsets.UTF_8), Map.of());
            waitFor("append", () -> a.app.registry().append.events.get() == 1);
            a.app.registry().refresh();
            var m = a.app.metricsAddress();
            HttpResponse<String> resp = TestApp.CLIENT.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + m.getPort() + "/internal/metrics")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, resp.statusCode());
            Map<String, Object> pm = (Map<String, Object>) Json.parse(resp.body());
            assertEquals("ingest", pm.get("process"));
            Map<String, Object> ingest = (Map<String, Object>) pm.get("ingest");
            List<Object> listeners = (List<Object>) ingest.get("listeners");
            assertEquals(3, listeners.size());
            assertEquals(3, ((List<Object>) pm.get("stages")).size(), "store를 띄우지 않으면 단계 3개");
            for (Object o : listeners) {
                Map<String, Object> l = (Map<String, Object>) o;
                if (l.get("id").equals("aips-http")) {
                    assertEquals(BigDecimal.ONE, l.get("received_events_total"), "HTTP 리스너 수신");
                }
                if (!l.get("id").equals("xtg-udp")) {
                    assertEquals(Json.NULL, l.get("udp_dropped_total"), "UDP가 아닌 리스너의 udp_dropped_total은 null");
                }
            }
            assertEquals(BigDecimal.ONE, ingest.get("quarantined_events_total"), "미등록 장비 격리 건수");
            Map<String, Object> journal = (Map<String, Object>) pm.get("journal");
            List<Object> streams = (List<Object>) journal.get("streams");
            assertEquals("received", ((Map<String, Object>) streams.get(0)).get("stream"));
            Map<String, Object> res = (Map<String, Object>) pm.get("resources");
            assertEquals("jvm", res.get("runtime"));
            assertNotEquals(Json.NULL, res.get("jvm_heap_used_bytes"));
            assertTrue(res.containsKey("jvm_gc_pause_p99_ms"), "GC 멈춤 p99 칸(E1 산출물)");
        }
    }

    @Test
    void unknownSettingKeyRejected() {
        assertThrows(IllegalArgumentException.class, () -> TestApp.start(dir, Map.of("data.ingest.typo", "1"), ""));
    }
}
