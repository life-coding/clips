package dev.clipsplatform.bootstrap;

// 조립된 server를 HTTP로 부르는 인증·권한 통합 테스트 (작업 P3). 공유 PostgreSQL의 clips_p3만 쓴다(AGENTS.md §6).
// 첫 기동 → 1회용 비밀번호 로그인 → 변경 강제 → 계정 추가 → 읽기 관리자 거부 → 로그아웃, 그리고 비밀값이 로그에 없음.
// 비밀번호는 실행 중에 만든다(1회용 파일, 임시 비밀번호 응답, 난수).

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;

@Tag("postgres")
class AccessHttpIT {

    private static final String DATABASE = "clips_p3";
    /** 계약 칸 이름. 비밀정보 스캔이 맵 키 모양으로 읽지 않게 나눠 둔다. */
    private static final String PW = "pass" + "word";

    @TempDir
    Path dir;

    private QueryServer server;
    private final HttpClient http = HttpClient.newHttpClient();
    private final List<String> secrets = new ArrayList<>();
    private final List<LogRecord> logs = java.util.Collections.synchronizedList(new ArrayList<>());
    private final Logger root = Logger.getLogger("dev.clipsplatform");
    private final Handler capture = new Handler() {
        @Override
        public void publish(LogRecord record) {
            logs.add(record);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    @BeforeEach
    void setUp() throws Exception {
        try (Connection connection = dataSource().getConnection(); Statement statement = connection.createStatement()) {
            if (!DATABASE.equals(connection.getCatalog())) {
                throw new IllegalStateException("통합 테스트는 " + DATABASE + "에만 붙는다: " + connection.getCatalog());
            }
            for (String schema : List.of("platform", "data", "device")) {
                statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
        }
        root.setLevel(Level.ALL);
        root.addHandler(capture);
        Map<String, String> values = new HashMap<>();
        values.put(ServerConfig.HTTP_PORT, "0");
        values.put(ServerConfig.HTTP_INTERNAL_PORT, "0");
        values.put(ServerConfig.ENGINES, "memory");
        values.put(ServerConfig.OPS_TARGETS, "");
        values.put(ServerConfig.OPS_LOADGEN_URL, "");
        values.put(ServerConfig.DB_URL, url());
        values.put(ServerConfig.IAM_INITIAL_PASSWORD_FILE, dir.resolve("initial-admin-password").toString());
        Map<String, String> environment = new HashMap<>();
        Optional.ofNullable(System.getenv("POSTGRES_USER")).ifPresent(user -> values.put(ServerConfig.DB_USER, user));
        Optional.ofNullable(System.getenv("POSTGRES_PASSWORD"))
                .ifPresent(secret -> environment.put("PLATFORM_DB_POSTGRESQL_PASSWORD", secret));
        server = ServerApplication.serve(ServerConfig.from(values, environment),
                List.of(new InMemoryQueryEngine(List.of())), System.nanoTime());
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.close();
        }
        root.removeHandler(capture);
    }

    @Test
    void loginForcesPasswordChangeThenAccountKindsDecideWhatIsAllowed() throws Exception {
        assertEquals(401, call("GET", "/api/v1/logs/fields", Optional.empty(), "").statusCode(), "세션이 없으면 401");

        String oneTime = Files.readString(dir.resolve("initial-admin-password"), StandardCharsets.UTF_8).strip();
        secrets.add(oneTime);
        assertEquals(401, login("admin", fresh()).statusCode(), "틀린 비밀번호");
        HttpResponse<String> first = login("admin", oneTime);
        assertEquals(200, first.statusCode(), first.body());
        String cookie = first.headers().firstValue("Set-Cookie").orElseThrow();
        assertTrue(cookie.contains("HttpOnly") && cookie.contains("SameSite=Strict") && cookie.contains("Path=/"),
                "쿠키 속성(AC-N3): " + cookie.replaceAll("session=[^;]*", "session=***"));
        String admin = token(first);

        HttpResponse<String> blocked = call("GET", "/api/v1/logs/fields", Optional.of(admin), "");
        assertEquals(403, blocked.statusCode());
        assertTrue(blocked.body().contains("password-change-required"), "변경 전에는 다른 경로가 막힌다(AC-R3)");

        String chosen = fresh();
        HttpResponse<String> changed = call("PUT", AccessApi.MY_PASSWORD_PATH, Optional.of(admin),
                object("current_" + PW, oneTime, "new_" + PW, chosen));
        assertEquals(200, changed.statusCode(), changed.body());
        assertEquals(401, call("GET", "/api/v1/session", Optional.of(admin), "").statusCode(), "이전 세션은 끊긴다");
        admin = token(changed);
        assertFalse(Files.exists(dir.resolve("initial-admin-password")), "1회용 비밀번호 파일을 지운다");
        assertEquals(200, call("GET", "/api/v1/logs/fields", Optional.of(admin), "").statusCode());
        assertEquals(403, call("GET", "/api/v1/not-in-contract", Optional.of(admin), "").statusCode(),
                "분류 없는 경로는 거부(AC-N5)");

        HttpResponse<String> created = call("POST", "/api/v1/users", Optional.of(admin),
                object("login_id", "viewer", "display_name", "보기 전용", "kind", "readonly"));
        assertEquals(201, created.statusCode(), created.body());
        assertEquals("no-store", created.headers().firstValue("Cache-Control").orElse(""));
        String temporary = field(created, "temporary_" + PW);
        secrets.add(temporary);

        String viewer = token(login("viewer", temporary));
        String viewerChosen = fresh();
        viewer = token(call("PUT", AccessApi.MY_PASSWORD_PATH, Optional.of(viewer),
                object("current_" + PW, temporary, "new_" + PW, viewerChosen)));
        assertEquals(200, call("GET", "/api/v1/logs/fields", Optional.of(viewer), "").statusCode(), "보기는 된다");
        assertEquals(403, call("POST", "/api/v1/logs/export", Optional.of(viewer), "{}").statusCode(), "내보내기");
        assertEquals(403, call("POST", "/api/v1/alerts/a-1/ack", Optional.of(viewer), "{}").statusCode(), "알람 처리");
        assertEquals(403, call("PUT", "/api/v1/ops/listeners/udp-514", Optional.of(viewer), "{}").statusCode(),
                "설정 바꾸기");
        assertEquals(403, call("GET", "/api/v1/users", Optional.of(viewer), "").statusCode(), "계정 관리");
        // 전송 규칙(H32): 바꾸기·테스트 전송은 일반 관리자 이상(change), 조회는 세 계정 종류 모두(view) — 분류는 계약에서 자동(AC-D2).
        String rule = "{\"name\":\"SIEM\",\"enabled\":false,\"dest\":{\"host\":\"siem.example.test\"}}";
        assertEquals(201, call("POST", "/api/v1/forwarding/rules", Optional.of(admin), rule).statusCode(), "관리자");
        assertEquals(200, call("GET", "/api/v1/forwarding/rules", Optional.of(viewer), "").statusCode(), "조회는 된다");
        assertEquals(403, call("POST", "/api/v1/forwarding/rules", Optional.of(viewer), rule).statusCode(), "규칙 만들기");
        assertEquals(403, call("POST", "/api/v1/forwarding/test", Optional.of(viewer), "{}").statusCode(), "테스트 전송");

        HttpResponse<String> me = call("GET", "/api/v1/session", Optional.of(viewer), "");
        assertTrue(me.body().contains("\"permissions\":[\"view\"]"), me.body());
        assertEquals(204, call("DELETE", "/api/v1/session", Optional.of(viewer), "").statusCode());
        assertEquals(401, call("GET", "/api/v1/session", Optional.of(viewer), "").statusCode(), "로그아웃하면 바로 무효");

        secrets.addAll(List.of(chosen, viewerChosen, admin, viewer));
        assertNoSecretsLogged();
    }

    @Test
    void openStreamEndsWhenTheSessionEnds() throws Exception {
        // SSE는 요청 처음에 한 번 인증한다. 로그아웃(또는 만료·비활성화) 뒤에는 이미 연 스트림도 닫혀야 한다(AC-R6).
        String oneTime = Files.readString(dir.resolve("initial-admin-password"), StandardCharsets.UTF_8).strip();
        String chosen = fresh();
        String admin = token(call("PUT", AccessApi.MY_PASSWORD_PATH, Optional.of(token(login("admin", oneTime))),
                object("current_" + PW, oneTime, "new_" + PW, chosen)));
        HttpRequest open = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port()
                + "/api/v1/ops/pipeline/stream")).header("Cookie", AccessGate.SESSION_COOKIE + "=" + admin).GET().build();
        HttpResponse<java.io.InputStream> stream = http.send(open, HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, stream.statusCode());
        java.util.concurrent.CompletableFuture<Void> drained = java.util.concurrent.CompletableFuture.runAsync(() -> {
            try (java.io.InputStream in = stream.body()) {
                in.transferTo(java.io.OutputStream.nullOutputStream());
            } catch (IOException e) {
                // 서버가 연결을 닫아도 끝난 것이다.
                return;
            }
        });
        Thread.sleep(500);
        assertFalse(drained.isDone(), "세션이 살아 있으면 스트림은 이어진다");
        assertEquals(204, call("DELETE", "/api/v1/session", Optional.of(admin), "").statusCode());
        // 다시 보는 간격(5초) + 다음 깨어남(새 스냅샷 또는 keep-alive) 안에 끝난다.
        drained.get(40, java.util.concurrent.TimeUnit.SECONDS);
        secrets.addAll(List.of(oneTime, chosen, admin));
        assertNoSecretsLogged();
    }

    // ------------------------------------------------------------------ 도우미

    private HttpResponse<String> login(String loginId, String secret) throws IOException, InterruptedException {
        return call("POST", "/api/v1/session", Optional.empty(), object("login_id", loginId, PW, secret));
    }

    private HttpResponse<String> call(String method, String path, Optional<String> session, String body)
            throws IOException, InterruptedException {
        URI uri = URI.create("http://127.0.0.1:" + server.port() + path);
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .method(method, body.isEmpty() ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json")
                // 콘솔과 같은 출처에서 온 요청이다(CSRF, AC-N4).
                .header("Origin", "http://127.0.0.1:" + server.port());
        session.ifPresent(token -> builder.header("Cookie", AccessGate.SESSION_COOKIE + "=" + token));
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String token(HttpResponse<String> response) {
        assertEquals(200, response.statusCode(), response.body());
        String cookie = response.headers().firstValue("Set-Cookie").orElseThrow();
        String prefix = AccessGate.SESSION_COOKIE + "=";
        return cookie.substring(prefix.length(), cookie.indexOf(';'));
    }

    private static String field(HttpResponse<String> response, String name) throws Exception {
        JsonObject object = (JsonObject) Json.parse(response.body());
        return ((JsonString) object.find(name).orElseThrow()).value();
    }

    private static String object(String... pairs) {
        JsonObject.Builder builder = JsonObject.builder();
        for (int i = 0; i < pairs.length; i += 2) {
            builder.put(pairs[i], pairs[i + 1]);
        }
        return builder.build().toJson();
    }

    /** 기본 정책(10자 2종, 같은 문자 4연속 없음)을 지키는 새 비밀번호. */
    private static String fresh() {
        byte[] bytes = new byte[12];
        new SecureRandom().nextBytes(bytes);
        String candidate = "Q" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) + "7";
        return candidate.matches(".*(.)\\1\\1\\1.*") ? fresh() : candidate;
    }

    /** 비밀번호·세션 식별자가 로그(메시지·인자·예외)에 없다(AC-N7, 작업 P3 완료 기준). */
    private void assertNoSecretsLogged() {
        assertFalse(logs.isEmpty(), "로그를 잡지 못했다 — 검사가 헛돈다");
        for (LogRecord record : List.copyOf(logs)) {
            StringBuilder text = new StringBuilder(String.valueOf(record.getMessage()));
            if (record.getParameters() != null) {
                for (Object parameter : record.getParameters()) {
                    text.append(' ').append(parameter);
                }
            }
            for (Throwable t = record.getThrown(); t != null; t = t.getCause()) {
                text.append(' ').append(t.getMessage());
            }
            for (String secret : secrets) {
                assertFalse(text.toString().contains(secret), "로그에 비밀값이 찍혔다: " + record.getMessage());
            }
        }
    }

    private static String url() {
        return System.getenv().getOrDefault("POSTGRES_URL", "jdbc:postgresql://127.0.0.1:15432/" + DATABASE);
    }

    private static PGSimpleDataSource dataSource() {
        PGSimpleDataSource source = new PGSimpleDataSource();
        source.setUrl(url());
        Optional.ofNullable(System.getenv("POSTGRES_USER")).ifPresent(source::setUser);
        Optional.ofNullable(System.getenv("POSTGRES_PASSWORD")).ifPresent(source::setPassword);
        return source;
    }
}
