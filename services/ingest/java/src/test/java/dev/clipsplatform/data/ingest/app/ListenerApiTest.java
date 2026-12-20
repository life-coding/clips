package dev.clipsplatform.data.ingest.app;

import static dev.clipsplatform.data.ingest.app.TestApp.waitFor;
import static dev.clipsplatform.data.ingest.parse.ParseTestSupport.goldenLine;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.ingest.config.Json;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 내부 리스너 API {@code /internal/listeners} (ops-metrics.yaml, S4·E2). 루프백만 쓴다.
 * <b>시나리오는 Go 구현(D2)의 리스너 API 테스트와 같다</b>: 목록, 추가 → 수신 → 지표 → 중지(멱등), 409, 422, 400, 413,
 * 동시 추가, 루프백이 아닌 지표 주소에서 404, {@code instance: java}.
 */
class ListenerApiTest {

    @TempDir
    Path dir;

    private record Resp(int status, Object body, HttpResponse<String> raw) {
        @SuppressWarnings("unchecked")
        Map<String, Object> obj() {
            return (Map<String, Object>) body;
        }

        String type() {
            return (String) obj().get("type");
        }
    }

    private static String base(TestApp a) {
        return "http://127.0.0.1:" + a.app.metricsAddress().getPort();
    }

    private static Resp send(HttpRequest.Builder b) throws IOException, InterruptedException {
        HttpResponse<String> r = TestApp.CLIENT.send(b.header("X-Request-Id", "test-req-1").build(),
                HttpResponse.BodyHandlers.ofString());
        // JDK 서버가 경로 없음에 직접 돌려주는 404는 HTML이다. JSON 응답만 읽는다.
        boolean json = r.headers().firstValue("Content-Type").orElse("").contains("json");
        Object body = json && !r.body().isEmpty() ? Json.parse(r.body()) : null;
        return new Resp(r.statusCode(), body, r);
    }

    private static Resp get(TestApp a, String path) throws IOException, InterruptedException {
        return send(HttpRequest.newBuilder(URI.create(base(a) + path)).GET());
    }

    private static Resp post(TestApp a, String body) throws IOException, InterruptedException {
        return send(HttpRequest.newBuilder(URI.create(base(a) + "/internal/listeners"))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)));
    }

    private static Resp delete(TestApp a, String id) throws IOException, InterruptedException {
        return send(HttpRequest.newBuilder(URI.create(base(a) + "/internal/listeners/" + id)).DELETE());
    }

    /** 지금 비어 있는 1024 이상 포트. TCP·UDP 둘 다 잠깐 열어 본다. */
    private static int freePort() throws IOException {
        for (int i = 0; i < 20; i++) {
            int port;
            try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                port = s.getLocalPort();
            }
            try (DatagramSocket d = new DatagramSocket(new InetSocketAddress("127.0.0.1", port))) {
                if (d.getLocalPort() >= 1024) {
                    return port;
                }
            } catch (IOException e) {
                // UDP 쪽이 쓰이고 있다. 다른 포트를 고른다.
            }
        }
        throw new IOException("빈 포트를 찾지 못했다");
    }

    private static String spec(String protocol, int port, String extra) {
        return "{\"protocol\": \"%s\", \"bind\": \"127.0.0.1\", \"port\": %d%s}".formatted(protocol, port,
                extra.isEmpty() ? "" : ", " + extra);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> listeners(Resp r) {
        return (List<Map<String, Object>>) r.obj().get("listeners");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> metricsListeners(TestApp a) throws IOException, InterruptedException {
        a.app.registry().refresh();
        Resp m = get(a, "/internal/metrics");
        return (List<Map<String, Object>>) ((Map<String, Object>) m.obj().get("ingest")).get("listeners");
    }

    @Test
    void listAddReceiveDelete() throws Exception {
        try (TestApp a = TestApp.start(dir, Map.of(), "")) {
            Resp list = get(a, "/internal/listeners");
            assertEquals(200, list.status());
            assertEquals("test-req-1", list.raw().headers().firstValue("X-Request-Id").orElseThrow());
            assertEquals("ok", list.obj().get("status"));
            assertTrue(list.obj().containsKey("collected_at"));
            assertEquals(List.of("ngfw-udp", "ddos-tcp", "ips-http"),
                    listeners(list).stream().map(l -> l.get("id")).toList(), "설정 파일의 리스너도 목록에 있다");
            for (Map<String, Object> l : listeners(list)) {
                assertEquals("listening", l.get("status"));
                assertFalse(l.containsKey("process"), "process·instance는 server가 채운다");
                assertTrue(l.containsKey("counters"));
            }

            int port = freePort();
            Resp created = post(a, spec("udp", port, "\"device_type\": \"NGFW\", \"name\": \"방화벽 UDP\""));
            assertEquals(201, created.status(), created.raw().body());
            String id = "udp-" + port;
            assertEquals(id, created.obj().get("id"));
            assertEquals("/internal/listeners/" + id, created.raw().headers().firstValue("Location").orElseThrow());
            assertEquals("listening", created.obj().get("status"));
            assertEquals("방화벽 UDP", created.obj().get("name"));
            assertEquals("NGFW", created.obj().get("device_type"));
            assertEquals(new BigDecimal(port), created.obj().get("port"));

            // 연 리스너가 실제로 받는다.
            byte[] line = goldenLine("traffic_allow");
            try (DatagramSocket udp = new DatagramSocket()) {
                udp.send(new DatagramPacket(line, line.length, new InetSocketAddress("127.0.0.1", port)));
            }
            waitFor("API 리스너 수신", () -> a.app.registry().listeners().stream()
                    .anyMatch(c -> c.id().equals(id) && c.events.sum() == 1));
            assertTrue(metricsListeners(a).stream().anyMatch(l -> id.equals(l.get("id"))), "지표에도 나온다");

            Resp one = get(a, "/internal/listeners/" + id);
            assertEquals(200, one.status());
            @SuppressWarnings("unchecked")
            Map<String, Object> counters = (Map<String, Object>) one.obj().get("counters");
            assertEquals(new BigDecimal(1), counters.get("received_events_total"));

            assertEquals(204, delete(a, id).status());
            assertEquals(404, get(a, "/internal/listeners/" + id).status());
            assertEquals(204, delete(a, id).status(), "멱등");
            assertEquals(204, delete(a, "no-such").status());
            assertFalse(metricsListeners(a).stream().anyMatch(l -> id.equals(l.get("id"))), "지표에서 빠진다");

            // 닫은 포트를 다시 열 수 있다(소켓을 붙잡고 있지 않다).
            // format_version은 null이어도 된다(파서가 하나면 그것). 응답에는 device_type을 항상 담는다.
            Resp again = post(a, spec("udp", port, "\"device_type\": \"NGFW\", \"format_version\": null"));
            assertEquals(201, again.status(), again.raw().body());
            assertEquals("NGFW", again.obj().get("device_type"));

            // 설정 파일로 연 리스너도 닫을 수 있다.
            assertEquals(204, delete(a, "ddos-tcp").status());
            assertEquals(404, get(a, "/internal/listeners/ddos-tcp").status());

            List<TestApp.Rec> recs = a.stopAndRead();
            assertEquals(1, recs.size(), "닫기 전에 받은 메시지는 Journal에 남는다");
        }
    }

    @Test
    void tcpAndHttpListenersReceive() throws Exception {
        try (TestApp a = TestApp.start(dir, Map.of(), "")) {
            int tcpPort = freePort();
            assertEquals(201, post(a, spec("tcp", tcpPort, "\"device_type\": \"DDOS\"")).status());
            byte[] dpx = goldenLine("dpxIps");
            try (Socket s = new Socket("127.0.0.1", tcpPort)) {
                s.getOutputStream().write(dpx);
                s.getOutputStream().write('\n');
            }
            int httpPort = freePort();
            assertEquals(201, post(a, spec("http", httpPort, "\"device_type\": \"IPS\"")).status());
            HttpResponse<String> r = TestApp.post("http://127.0.0.1:" + httpPort + "/api/v1/ingest/raw",
                    TestApp.ndjsonLine(goldenLine("Aips_Event")).getBytes(StandardCharsets.UTF_8), Map.of());
            assertEquals(200, r.statusCode(), r.body());
            waitFor("TCP 수신", () -> a.app.registry().listeners().stream()
                    .anyMatch(c -> c.id().equals("tcp-" + tcpPort) && c.events.sum() == 1));
            assertEquals(204, delete(a, "tcp-" + tcpPort).status());
            assertEquals(204, delete(a, "http-" + httpPort).status());
            assertEquals(2, a.stopAndRead().size());
        }
    }

    @Test
    void conflicts() throws Exception {
        try (TestApp a = TestApp.start(dir, Map.of(), "")) {
            int port = freePort();
            assertEquals(201, post(a, spec("tcp", port, "\"device_type\": \"DDOS\"")).status());
            Resp dup = post(a, spec("tcp", port, "\"device_type\": \"DDOS\""));
            assertEquals(409, dup.status());
            assertEquals("urn:problem:data.ops.listener-port-in-use", dup.type());
            assertEquals("test-req-1", dup.obj().get("request_id"));
            // 다른 bind여도 같은 protocol·port면 409다.
            assertEquals(409, post(a, "{\"protocol\": \"tcp\", \"port\": %d, \"device_type\": \"DDOS\"}"
                    .formatted(port)).status());
            // 값(422)이 중복(409)보다 먼저다: 이미 있는 포트라도 장비 종류·파서 선택이 틀리면 422다(D2와 같다).
            for (String bad : List.of("\"device_type\": \"NO_SUCH\"",
                    "\"device_type\": \"DDOS\", \"format_version\": \"9.9-nope\"")) {
                Resp r = post(a, spec("tcp", port, bad));
                assertEquals(422, r.status(), bad + " → " + r.raw().body());
                assertEquals("urn:problem:data.ingest.listener-rejected", r.type());
            }
            // 같은 포트라도 protocol이 다르면 다른 리스너다.
            assertEquals(201, post(a, spec("udp", port, "\"device_type\": \"NGFW\"")).status());

            // 다른 프로세스(여기서는 테스트)가 쓰는 포트: OS가 "주소 사용 중"을 돌려준다.
            try (ServerSocket other = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
                Resp osBusy = post(a, spec("tcp", other.getLocalPort(), "\"device_type\": \"DDOS\""));
                assertEquals(409, osBusy.status(), osBusy.raw().body());
                assertEquals("urn:problem:data.ops.listener-port-in-use", osBusy.type());
            }
            assertEquals(5, listeners(get(a, "/internal/listeners")).size(), "실패한 요청은 흔적을 남기지 않는다");
        }
    }

    @Test
    void rejectedWith422() throws Exception {
        try (TestApp a = TestApp.start(dir, Map.of("data.ingest.listeners.max", "4"), "")) {
            int port = freePort();
            for (String body : List.of(
                    spec("udp", 514, "\"device_type\": \"NGFW\""),                                  // 특권 포트
                    spec("udp", 1023, "\"device_type\": \"NGFW\""),
                    "{\"protocol\": \"udp\", \"bind\": \"localhost\", \"port\": %d, \"device_type\": \"NGFW\"}"
                            .formatted(port),                                                       // 호스트 이름
                    "{\"protocol\": \"udp\", \"bind\": \"192.0.2.1\", \"port\": %d, \"device_type\": \"NGFW\"}"
                            .formatted(port),                                                       // 이 호스트에 없는 주소
                    "{\"protocol\": \"udp\", \"bind\": \"[::1]\", \"port\": %d, \"device_type\": \"NGFW\"}"
                            .formatted(port),
                    spec("tls", port, "\"device_type\": \"NGFW\""),                                  // TLS 미구현
                    spec("udp", port, "\"device_type\": \"NGFW\", \"tls_profile\": \"default\""),     // 모르는 tls_profile
                    spec("udp", port, ""),                                                          // device_type 없음
                    spec("udp", port, "\"device_type\": \"NO_SUCH_DEVICE\""),                       // 모르는 장비 종류
                    spec("udp", port, "\"device_type\": \"NGFW\", \"format_version\": \"9.9-nope\""),
                    spec("udp", port, "\"device_type\": \"NGFW\", \"recv_buffer_bytes\": 2147483647"))) {
                Resp r = post(a, body);
                assertEquals(422, r.status(), body + " → " + r.raw().body());
                assertEquals("urn:problem:data.ingest.listener-rejected", r.type());
                assertTrue(r.obj().containsKey("detail"), "detail에 이유");
            }
            // 상한 4 = 설정 파일 3 + API 1.
            assertEquals(201, post(a, spec("udp", port, "\"device_type\": \"NGFW\"")).status());
            Resp full = post(a, spec("tcp", port, "\"device_type\": \"DDOS\""));
            assertEquals(422, full.status());
            assertEquals("urn:problem:data.ingest.listener-rejected", full.type());
            // 중복(409)이 상한(422)보다 먼저다: 상한에 닿아 있어도 이미 있는 포트는 409다.
            assertEquals(409, post(a, spec("udp", port, "\"device_type\": \"NGFW\"")).status());
            // 값(422)이 중복(409)보다 먼저다.
            Resp unknown = post(a, spec("udp", port, "\"device_type\": \"NO_SUCH_DEVICE\""));
            assertEquals(422, unknown.status(), unknown.raw().body());
            assertEquals("urn:problem:data.ingest.listener-rejected", unknown.type());
            assertEquals(4, listeners(get(a, "/internal/listeners")).size());
        }
    }

    @Test
    void badRequestsAndTooLarge() throws Exception {
        try (TestApp a = TestApp.start(dir, Map.of(), "")) {
            int port = freePort();
            for (String body : List.of(
                    "not json",
                    "[]",
                    "{\"port\": %d, \"device_type\": \"NGFW\"}".formatted(port),                    // protocol 없음
                    "{\"protocol\": \"udp\", \"device_type\": \"NGFW\"}",                            // port 없음
                    "{\"protocol\": \"sctp\", \"port\": %d, \"device_type\": \"NGFW\"}".formatted(port),
                    spec("udp", 0, "\"device_type\": \"NGFW\""),
                    spec("udp", 65536, "\"device_type\": \"NGFW\""),
                    spec("udp", port, "\"device_type\": \"NGFW\", \"port2\": 1"),                    // 모르는 칸
                    spec("udp", port, "\"device_type\": \"NGFW\", \"id\": \"mine\""),                // id는 ingest가 정한다
                    spec("udp", port, "\"device_type\": \"NGFW\", \"process\": \"ingest\""),
                    "{\"protocol\": \"udp\", \"port\": \"%d\", \"device_type\": \"NGFW\"}".formatted(port),
                    "{\"protocol\": \"udp\", \"port\": 5514.5, \"device_type\": \"NGFW\"}",
                    "{\"protocol\": \"udp\", \"port\": 1e999999999, \"device_type\": \"NGFW\"}",
                    spec("udp", port, "\"device_type\": \"NGFW\", \"name\": \"" + "n".repeat(65) + "\""),
                    spec("udp", port, "\"device_type\": \"NGFW\", \"recv_buffer_bytes\": -1"),
                    spec("udp", port, "\"device_type\": \"NGFW\", \"enabled\": \"yes\""),
                    spec("udp", port, "\"device_type\": \"NGFW\", \"enabled\": false"),
                    spec("udp", port, "\"device_type\": null"),                                   // null 아닌 문자열
                    spec("udp", port, "\"device_type\": 7"),
                    spec("udp", port, "\"device_type\": \"NGFW;rm\""),                             // pattern 밖
                    spec("udp", port, "\"device_type\": \"" + "X".repeat(65) + "\""),
                    spec("udp", port, "\"device_type\": \"NGFW\", \"format_version\": \"" + "1".repeat(33) + "\""))) {
                Resp r = post(a, body);
                assertEquals(400, r.status(), body + " → " + r.raw().body());
                assertEquals("urn:problem:common.bad-request", r.type());
            }
            String big = spec("udp", port, "\"device_type\": \"NGFW\", \"name\": \"" + "x".repeat(70 << 10) + "\"");
            Resp tooBig = post(a, big);
            assertEquals(413, tooBig.status());
            assertEquals("urn:problem:common.payload-too-large", tooBig.type());
            assertEquals(3, listeners(get(a, "/internal/listeners")).size());

            assertEquals(405, send(HttpRequest.newBuilder(URI.create(base(a) + "/internal/listeners"))
                    .PUT(HttpRequest.BodyPublishers.ofString("{}"))).status());
            assertEquals(404, get(a, "/internal/listeners/UPPER").status());
            assertEquals(404, get(a, "/internal/listenersX").status());
        }
    }

    @Test
    void concurrentAddsOpenOnce() throws Exception {
        try (TestApp a = TestApp.start(dir, Map.of(), "")) {
            int port = freePort();
            List<Callable<Integer>> calls = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                calls.add(() -> post(a, spec("tcp", port, "\"device_type\": \"DDOS\"")).status());
            }
            ExecutorService ex = Executors.newFixedThreadPool(8);
            try {
                List<Integer> codes = new ArrayList<>();
                for (Future<Integer> f : ex.invokeAll(calls)) {
                    codes.add(f.get());
                }
                assertEquals(1, codes.stream().filter(c -> c == 201).count(), codes.toString());
                assertEquals(7, codes.stream().filter(c -> c == 409).count(), codes.toString());
            } finally {
                ex.shutdown();
            }
        }
    }

    @Test
    void metricsCarryInstance() throws Exception {
        try (TestApp a = TestApp.start(dir, Map.of(), "")) {
            Resp m = get(a, "/internal/metrics");
            assertEquals("ingest", m.obj().get("process"));
            assertEquals("java", m.obj().get("instance"));
        }
    }

    @Test
    void notOpenedOffLoopback() throws Exception {
        // 지표를 모든 인터페이스에 열면 리스너 API는 열지 않는다(인증을 루프백에 맡기므로). 지표는 그대로다.
        try (TestApp a = TestApp.start(dir, Map.of("data.ingest.metrics_addr", "0.0.0.0:0"), "")) {
            assertEquals(404, get(a, "/internal/listeners").status());
            assertEquals(404, post(a, spec("udp", freePort(), "\"device_type\": \"NGFW\"")).status());
            assertEquals(200, get(a, "/internal/metrics").status());
        }
    }
}
