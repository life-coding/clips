package dev.clipsplatform.bootstrap;

// 설정 저장소 조립의 끝에서 끝 확인(공유 PostgreSQL, DB clips_h9): 운영 진입점과 같은 길(설정 → ServerApplication)로 띄우고
// 실제 HTTP로 부른다. 공개 포트의 리스너 등록 → 내부 포트의 long-poll이 깨어남 → 스냅샷 내용, 적용 보고 → 리비전 상태,
// 재기동 뒤 유지, 공개 포트에 /internal/ 경로가 없음.

import static org.junit.jupiter.api.Assertions.assertEquals;
import dev.clipsplatform.platform.internalauth.InternalToken;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("postgres")
class ConfigStoreIT {

    private static final String DATABASE = "clips_h9";

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private static String url() {
        return System.getenv().getOrDefault("POSTGRES_URL", "jdbc:postgresql://127.0.0.1:15432/" + DATABASE);
    }

    private static Map<String, String> secrets() {
        String user = System.getenv("POSTGRES_USER");
        String password = System.getenv("POSTGRES_PASSWORD");
        if (user == null || password == null) {
            throw new IllegalStateException("POSTGRES_USER·POSTGRES_PASSWORD 환경 변수가 없다 (deploy/compose/README.md)");
        }
        return Map.of("PLATFORM_DB_POSTGRESQL_USER", user, "PLATFORM_DB_POSTGRESQL_PASSWORD", password);
    }

    /** clips_h9의 device·data 스키마만 지운다(이 흐름의 DB다). */
    private static void reset() throws Exception {
        Map<String, String> secrets = secrets();
        try (Connection connection = DriverManager.getConnection(url(), secrets.get("PLATFORM_DB_POSTGRESQL_USER"),
                secrets.get("PLATFORM_DB_POSTGRESQL_PASSWORD")); Statement statement = connection.createStatement()) {
            if (!DATABASE.equals(connection.getCatalog())) {
                throw new IllegalStateException("통합 테스트는 " + DATABASE + "에만 붙는다");
            }
            statement.execute("DROP SCHEMA IF EXISTS device CASCADE");
            statement.execute("DROP SCHEMA IF EXISTS data CASCADE");
        }
    }

    private static ServerApplication start() throws Exception {
        Map<String, String> values = new HashMap<>();
        values.put(ServerConfig.HTTP_PORT, "0");
        values.put(ServerConfig.HTTP_INTERNAL_PORT, "0");
        values.put(ServerConfig.ENGINES, "memory");
        values.put(ServerConfig.OPS_TARGETS, "");
        values.put(ServerConfig.OPS_LOADGEN_URL, "");
        values.put(ServerConfig.DB_URL, url());
        // 수신 설정 조립만 본다. 인증은 AccessHttpIT가 본다(작업 P3). 1회용 비밀번호 파일은 작업 디렉터리에 남기지 않는다.
        values.put(ServerConfig.IAM_DEVELOPMENT_NO_AUTH, "true");
        values.put(ServerConfig.IAM_INITIAL_PASSWORD_FILE, java.nio.file.Files.createTempDirectory("iam").resolve("initial")
                .toString());
        return ServerApplication.start(ServerConfig.from(values, secrets()), List.of(), System.nanoTime());
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static URI uri(int port, String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    @Test
    void publicWriteWakesInternalLongPollAndSurvivesRestart() throws Exception {
        reset();
        try (ServerApplication server = start()) {
            int internal = server.internalPort().orElseThrow();
            HttpResponse<String> first = send(HttpRequest.newBuilder(uri(internal,
                    "/internal/config/snapshot?process=ingest&instance=go")).header(InternalToken.HEADER, InternalToken.DEVELOPMENT_DEFAULT).build());
            assertEquals(200, first.statusCode());
            // 시작 리비전은 콘텐츠 schema_version(바닥) 위에서 시작한다(H9 뒤 콘텐츠 팩이 바닥을 올렸다 — 고정값 4는 낡았다, B9).
            String etag = first.headers().firstValue("ETag").orElseThrow();
            int start = Integer.parseInt(etag.substring(1, etag.length() - 1));
            assertTrue(start >= 1, etag);

            CompletableFuture<HttpResponse<String>> waiting = http.sendAsync(HttpRequest.newBuilder(uri(internal,
                    "/internal/config/snapshot?since=" + start + "&wait=20&process=ingest&instance=go")).header(InternalToken.HEADER, InternalToken.DEVELOPMENT_DEFAULT).build(),
                    HttpResponse.BodyHandlers.ofString());
            Thread.sleep(300);
            HttpResponse<String> created = send(HttpRequest.newBuilder(uri(server.port(), "/api/v1/ops/listeners"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"protocol\":\"udp\",\"port\":5514}")).build());
            assertEquals(201, created.statusCode(), created.body());
            HttpResponse<String> woken = waiting.get(5, TimeUnit.SECONDS);
            assertEquals(200, woken.statusCode());
            assertTrue(woken.body().contains("\"revision\":" + (start + 1)), woken.body());
            assertTrue(woken.body().contains("\"id\":\"udp-5514\""), woken.body());

            HttpResponse<String> applied = send(HttpRequest.newBuilder(uri(internal, "/internal/config/applied")).header(InternalToken.HEADER, InternalToken.DEVELOPMENT_DEFAULT)
                    .POST(HttpRequest.BodyPublishers.ofString("{\"process\":\"ingest\",\"instance\":\"go\","
                            + "\"result\":\"applied\",\"attempted_revision\":" + (start + 1) + ",\"applied_revision\":"
                            + (start + 1) + ","
                            + "\"source\":\"server\",\"reported_at\":\"" + Instant.now() + "\"}")).build());
            assertEquals(204, applied.statusCode(), applied.body());
            HttpResponse<String> revision = send(HttpRequest.newBuilder(uri(server.port(),
                    "/api/v1/ingest/config/revision")).build());
            assertTrue(revision.body().contains("\"state\":\"in_sync\""), revision.body());

            assertEquals(404, send(HttpRequest.newBuilder(uri(server.port(), "/internal/config/snapshot")).build())
                    .statusCode(), "공개 포트에는 내부 경로가 없다");
        }
        try (ServerApplication restarted = start()) {
            HttpResponse<String> listeners = send(HttpRequest.newBuilder(uri(restarted.port(),
                    "/api/v1/ops/listeners")).build());
            assertEquals(200, listeners.statusCode());
            assertTrue(listeners.body().contains("\"id\":\"udp-5514\""), "재기동 뒤에도 저장된 리스너가 있다");
        }
    }
}
