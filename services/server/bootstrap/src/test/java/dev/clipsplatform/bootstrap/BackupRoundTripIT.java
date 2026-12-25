package dev.clipsplatform.bootstrap;

// 설정 백업 → 새 장비에 복원 왕복 (작업 OP2 완료 기준, docs/spec/operations.md §2 S3). 공유 PostgreSQL의 clips_op2만 쓴다(AGENTS.md §6).
//
// 장비 A(장비 키 K1)에서 설정을 넣고 HTTP로 백업을 만들어 받는다 → 스키마를 지우고 장비 B(장비 키 K2)로 처음부터 띄운다 → 파일을 올린다 →
// 틀린 암호는 422 → 미리 보기(건수·판) → 실행 → B의 DB에서: 장비·ID·시퀀스·계정이 A와 같고, 채널·전송 비밀 값은 K2로 풀리고 K1로는 안 풀리며,
// 세션은 비었고, 설정 리비전이 올랐고, 감사에 복원이 남았다. 백업 파일·로그에 비밀 값·백업 암호가 없다.
// 인증은 개발 우회로 넘는다 — 백업 경로의 판정(account)은 platform-authz의 계약 대조 테스트가 본다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.alerting.SecretBox;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;

@Tag("postgres")
class BackupRoundTripIT {

    private static final String DATABASE = "clips_op2";
    private static final String PW = "pass" + "word";

    @TempDir
    Path dir;

    private QueryServer server;
    private final HttpClient http = HttpClient.newHttpClient();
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

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.close();
        }
        root.removeHandler(capture);
    }

    @Test
    void backupOnOneApplianceRestoresOnAnotherWithNewDeviceKey() throws Exception {
        root.setLevel(Level.ALL);
        root.addHandler(capture);
        String keyA = randomKey();
        String keyB = randomKey();
        String backupPhrase = randomText(24);
        String smtpSecret = "smtp-" + randomText(16);
        String clientKey = "client-key-" + randomText(16);

        // ---- 장비 A: 설정을 넣고 백업을 만든다.
        resetSchemas();
        server = start(keyA, dir.resolve("a"));
        long deviceId;
        String adminA;
        try (Connection connection = dataSource().getConnection()) {
            deviceId = seed(connection, SecretBox.of(keyA), smtpSecret, clientKey);
            adminA = single(connection, "SELECT user_id FROM platform.user_account WHERE kind = 'superadmin'");
        }
        HttpResponse<String> weak = call("POST", SystemApi.BACKUPS_PATH, object(PW, "short"));
        assertEquals(422, weak.statusCode(), weak.body());
        assertTrue(weak.body().contains("platform.backup.password-policy"));
        HttpResponse<String> created = call("POST", SystemApi.BACKUPS_PATH, object(PW, backupPhrase));
        assertEquals(201, created.statusCode(), created.body());
        JsonObject backup = (JsonObject) Json.parse(created.body());
        String backupId = text(backup, "id");
        assertEquals("created", text(backup, "origin"));
        assertTrue(created.body().contains("\"device.device\""), "범위별 건수: " + created.body());
        assertFalse(created.body().contains(backupPhrase));

        HttpResponse<byte[]> file = http.send(HttpRequest.newBuilder(uri(SystemApi.BACKUPS_PATH + "/" + backupId + "/file"))
                .GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, file.statusCode());
        assertTrue(file.headers().firstValue("Content-Disposition").orElseThrow().contains(backupId + ".cbk"));
        byte[] backupBytes = file.body();
        String raw = new String(backupBytes, StandardCharsets.ISO_8859_1);
        assertTrue(raw.startsWith("CFGBK1"));
        for (String secret : List.of(smtpSecret, clientKey, backupPhrase, "fw-seoul-1")) {
            assertFalse(raw.contains(secret), "백업 파일에 평문이 있다: " + secret.substring(0, 4));
        }
        HttpResponse<String> info = call("GET", SystemApi.INFO_PATH, "");
        assertEquals(200, info.statusCode(), info.body());
        assertTrue(info.body().contains("\"id\":\"Asia/Seoul\"") && info.body().contains("\"utc_offset\":\"+09:00\""),
                info.body());
        assertTrue(info.body().contains(backupId), "최근 백업 시각: " + info.body());
        server.close();
        server = null;

        // ---- 장비 B: 처음부터 설치한 새 장비(다른 장비 키). 파일을 올리고 복원한다.
        resetSchemas();
        server = start(keyB, dir.resolve("b"));
        long revisionBefore;
        try (Connection connection = dataSource().getConnection(); Statement statement = connection.createStatement()) {
            revisionBefore = Long.parseLong(single(connection, "SELECT revision FROM data.config_revision_head"));
            String adminB = single(connection, "SELECT user_id FROM platform.user_account WHERE kind = 'superadmin'");
            // 새 장비에 먼저 있던 저장된 검색은 복원이 통째로 바꾼다(합치기 아님, OP-R15).
            statement.execute("INSERT INTO data.saved_search (id, tenant_id, owner_user_id, owner_display_name, name, visibility,"
                    + " dsl, relative_seconds, created_at, updated_at) VALUES ('6ba7b810-9dad-11d1-80b4-00c04fd430c8', 0, '" + adminB
                    + "', 'b', '새 장비 검색', 'private', '', 3600, now(), now())");
            statement.execute("INSERT INTO platform.session (session_hash, display_id, user_id, created_at, last_seen_at,"
                    + " expires_at) VALUES ('" + "a".repeat(64) + "', 'disp-1', '" + adminB + "', now(), now(),"
                    + " now() + interval '1 hour')");
        }
        HttpResponse<String> uploaded = http.send(HttpRequest.newBuilder(uri(SystemApi.UPLOADS_PATH))
                .header("Content-Type", "application/octet-stream").header("Origin", origin())
                .POST(HttpRequest.BodyPublishers.ofByteArray(backupBytes)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(201, uploaded.statusCode(), uploaded.body());
        String uploadedId = text((JsonObject) Json.parse(uploaded.body()), "id");
        assertTrue(uploaded.body().contains("\"verified\":false"));
        HttpResponse<String> junk = http.send(HttpRequest.newBuilder(uri(SystemApi.UPLOADS_PATH))
                .header("Origin", origin()).POST(HttpRequest.BodyPublishers.ofString("not a backup")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(422, junk.statusCode(), junk.body());

        HttpResponse<String> wrong = call("POST", SystemApi.RESTORE_PATH,
                object("backup_id", uploadedId, PW, randomText(20), "mode", "preview"));
        assertEquals(422, wrong.statusCode(), wrong.body());
        assertTrue(wrong.body().contains("platform.backup.wrong-password-or-corrupt"));

        HttpResponse<String> preview = call("POST", SystemApi.RESTORE_PATH,
                object("backup_id", uploadedId, PW, backupPhrase, "mode", "preview"));
        assertEquals(200, preview.statusCode(), preview.body());
        JsonObject previewBody = (JsonObject) Json.parse(preview.body());
        assertEquals("true", previewBody.find("compatible").orElseThrow().toJson(), preview.body());
        assertTrue(preview.body().contains("\"backup_rows\":1"), preview.body());
        try (Connection connection = dataSource().getConnection()) {
            assertEquals("0", single(connection, "SELECT count(*) FROM device.device WHERE name = 'fw-seoul-1'"),
                    "미리 보기는 아무것도 바꾸지 않는다");
        }

        HttpResponse<String> applied = call("POST", SystemApi.RESTORE_PATH,
                object("backup_id", uploadedId, PW, backupPhrase, "mode", "apply"));
        assertEquals(200, applied.statusCode(), applied.body());
        assertTrue(applied.body().contains("\"applied\":true"), applied.body());
        assertTrue(applied.body().contains("\"secrets_reencrypted\":2"), applied.body());
        assertTrue(applied.headers().firstValue("Set-Cookie").orElseThrow().contains("Max-Age=0"), "쿠키를 지운다");

        try (Connection connection = dataSource().getConnection()) {
            assertEquals(Long.toString(deviceId), single(connection,
                    "SELECT id FROM device.device WHERE name = 'fw-seoul-1'"), "장비 ID가 그대로다");
            assertTrue(Long.parseLong(single(connection, "SELECT last_value FROM device.device_id_seq")) >= deviceId,
                    "장비 ID 시퀀스가 뒤로 가지 않는다");
            assertEquals(adminA, single(connection, "SELECT user_id FROM platform.user_account WHERE kind = 'superadmin'"),
                    "계정은 백업 것으로 통째로 바뀐다");
            assertEquals("1", single(connection, "SELECT count(*) FROM platform.user_account WHERE login_id = 'viewer'"));
            assertEquals("0", single(connection, "SELECT count(*) FROM platform.session"), "모든 세션을 끊는다");
            String sealedSmtp = single(connection, "SELECT secrets FROM data.notification_channel WHERE id = 'ch-op2'");
            assertEquals(Optional.of(smtpSecret), SecretBox.of(keyB).open(sealedSmtp), "새 장비 키로 다시 잠갔다");
            assertEquals(Optional.empty(), SecretBox.of(keyA).open(sealedSmtp), "옛 장비 키로는 열리지 않는다");
            String sealedClient = single(connection, "SELECT client_key FROM data.forward_rule WHERE name = 'fw-op2'");
            assertEquals(Optional.of(clientKey), SecretBox.of(keyB).open(sealedClient));
            assertTrue(Long.parseLong(single(connection, "SELECT revision FROM data.config_revision_head")) > revisionBefore,
                    "ingest가 새 스냅샷을 받게 설정 리비전을 올린다");
            assertEquals("1", single(connection, "SELECT count(*) FROM platform.audit_outbox"
                    + " WHERE action = 'platform:backup:restore'"), "복원을 감사에 남긴다");
            assertEquals("2", single(connection, "SELECT count(*) FROM data.saved_search WHERE owner_user_id = 'u-viewer'"),
                    "저장된 검색(개인·공유)이 백업에서 넘어온다");
            assertEquals("0", single(connection, "SELECT count(*) FROM data.saved_search WHERE name = '새 장비 검색'"),
                    "범위를 통째로 바꾼다");
            assertEquals("203.0.113.45|[\"src_ip\"]|s=v1", single(connection, "SELECT dsl || '|' || columns_json || '|' || view_state"
                    + " FROM data.saved_search WHERE id = '0f8fad5b-d9cb-469f-a165-70867728950e'"), "칸이 그대로다");
            assertEquals(null, single(connection, "SELECT last_run_id FROM visibility.report_schedule WHERE id = 'rs-op2'"),
                    "없는 이력을 가리키지 않는다");
            try (Statement statement = connection.createStatement()) {
                // bigserial(유지보수 창) 시퀀스가 넣은 ID 뒤로 밀렸다 — 새 행이 부딪치지 않는다.
                statement.execute("INSERT INTO data.maintenance_window (tenant_id, starts_at, ends_at, created_at, created_by)"
                        + " VALUES (0, now(), now() + interval '1 hour', now(), 'test')");
            }
        }
        HttpResponse<String> listed = call("GET", SystemApi.BACKUPS_PATH, "");
        assertTrue(listed.body().contains("\"verified\":true"), "열어 본 뒤에는 확인된 백업이다: " + listed.body());

        for (LogRecord record : logs) {
            String message = record.getMessage() + " " + java.util.Arrays.toString(record.getParameters());
            for (String secret : List.of(backupPhrase, smtpSecret, clientKey, keyA, keyB)) {
                assertFalse(message.contains(secret), "로그에 비밀 값이 있다: " + record.getMessage());
            }
        }
    }

    // ------------------------------------------------------------------ 준비

    private QueryServer start(String secretKey, Path home) throws Exception {
        Files.createDirectories(home);
        Map<String, String> values = new HashMap<>();
        values.put(ServerConfig.HTTP_PORT, "0");
        values.put(ServerConfig.HTTP_INTERNAL_PORT, "0");
        values.put(ServerConfig.ENGINES, "memory");
        values.put(ServerConfig.OPS_TARGETS, "");
        values.put(ServerConfig.OPS_LOADGEN_URL, "");
        values.put(ServerConfig.DB_URL, url());
        values.put(ServerConfig.IAM_DEVELOPMENT_NO_AUTH, "true");
        values.put(ServerConfig.IAM_INITIAL_PASSWORD_FILE, home.resolve("initial-admin-password").toString());
        values.put(ServerConfig.BACKUP_DIR, home.resolve("backup").toString());
        values.put(ServerConfig.REPORT_DIR, home.resolve("report").toString());
        values.put(ServerConfig.EXPORT_DIR, home.resolve("export").toString());
        Path properties = home.resolve("server.properties");
        Files.writeString(properties, "platform.http.port=8080\n");
        values.put(ServerConfig.BACKUP_REFERENCE_FILES, properties.toString());
        Map<String, String> environment = new HashMap<>();
        environment.put("DATA_ALERTING_SECRET_KEY", secretKey);
        Optional.ofNullable(System.getenv("POSTGRES_USER")).ifPresent(user -> values.put(ServerConfig.DB_USER, user));
        Optional.ofNullable(System.getenv("POSTGRES_PASSWORD"))
                .ifPresent(secret -> environment.put("PLATFORM_DB_POSTGRESQL_PASSWORD", secret));
        return ServerApplication.serve(ServerConfig.from(values, environment),
                List.of(new InMemoryQueryEngine(List.of())), System.nanoTime());
    }

    /** 장비 A의 설정. 화면 API 대신 표에 바로 넣는다 — 이 시험은 표 복사가 대상이다. @return 장비 ID */
    private static long seed(Connection connection, SecretBox box, String smtpSecret, String clientKey) throws Exception {
        long deviceId;
        try (Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("SELECT nextval('device.device_id_seq')")) {
            rows.next();
            deviceId = rows.getLong(1);
        }
        execute(connection, "INSERT INTO device.device (id, tenant_id, site_id, name, device_type_code, ident_mode, enabled,"
                + " revision, created_at, updated_at) VALUES (?, 0, 0, 'fw-seoul-1', 1, 'ip', true, 5, now(), now())", deviceId);
        execute(connection, "INSERT INTO device.device_match_key (device_id, tenant_id, kind, position, value, match_value)"
                + " VALUES (?, 0, 'ip', 0, '192.0.2.10', '192.0.2.10')", deviceId);
        execute(connection, "INSERT INTO data.notification_channel (id, tenant_id, name, channel_type, config, secrets,"
                + " enabled, created_at, updated_at) VALUES ('ch-op2', 0, 'mail', 'email', '{}', ?, true, now(), now())",
                box.seal(smtpSecret));
        execute(connection, "INSERT INTO data.forward_rule (rule_id, tenant_id, name, enabled, spec, client_key, created_at,"
                + " created_by, updated_at, updated_by) VALUES (nextval('data.forward_rule_id_seq'), 0, 'fw-op2', false, '{}', ?,"
                + " now(), 'test', now(), 'test')", box.seal(clientKey));
        execute(connection, "INSERT INTO data.maintenance_window (tenant_id, starts_at, ends_at, created_at, created_by)"
                + " VALUES (0, now(), now() + interval '1 hour', now(), 'test')");
        execute(connection, "INSERT INTO visibility.report_schedule (id, tenant_id, name, template_id, disabled_items, cadence,"
                + " formats, channel_id, recipients, enabled, owner_id, last_run_id, created_at, updated_at) VALUES ('rs-op2', 0,"
                + " '주간', 'report.summary', '[]', '{}', '[\"pdf\"]', 'ch-op2', '[]', false, 'test', 'run-not-here', now(), now())");
        // 저장된 검색(J42 후속): 개인 1건 + 공유 1건. 주인은 아래 계정(viewer)이다.
        execute(connection, "INSERT INTO data.saved_search (id, tenant_id, owner_user_id, owner_display_name, name, visibility,"
                + " dsl, relative_seconds, columns_json, view_state, created_at, updated_at) VALUES"
                + " ('0f8fad5b-d9cb-469f-a165-70867728950e', 0, 'u-viewer', '보기 전용', '내 검색', 'private', '203.0.113.45',"
                + " 3600, '[\"src_ip\"]', 's=v1', now(), now()),"
                + " ('1b4e28ba-2fa1-11d2-883f-0016d3cca427', 0, 'u-viewer', '보기 전용', '공유 검색', 'shared', 'action = deny',"
                + " 86400, NULL, NULL, now(), now())");
        execute(connection, "INSERT INTO platform.user_account (user_id, tenant_id, login_id, display_name, kind, permissions,"
                + " state, password_hash, password_changed_at, must_change_password, created_at, created_by) VALUES ('u-viewer', 0,"
                + " 'viewer', '보기 전용', 'readonly', '{view}', 'active', 'not-a-real-hash', now(), false, now(), 'test')");
        return deviceId;
    }

    private static void execute(Connection connection, String sql, Object... values) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                statement.setObject(i + 1, values[i]);
            }
            statement.executeUpdate();
        }
    }

    private static String single(Connection connection, String sql) throws Exception {
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(sql)) {
            assertTrue(rows.next(), sql);
            return rows.getString(1);
        }
    }

    private static void resetSchemas() throws Exception {
        try (Connection connection = dataSource().getConnection(); Statement statement = connection.createStatement()) {
            if (!DATABASE.equals(connection.getCatalog())) {
                throw new IllegalStateException("통합 테스트는 " + DATABASE + "에만 붙는다: " + connection.getCatalog());
            }
            for (String schema : List.of("platform", "data", "device", "visibility")) {
                statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
        }
    }

    // ------------------------------------------------------------------ HTTP

    private HttpResponse<String> call(String method, String path, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path)).header("Origin", origin())
                .header("Content-Type", "application/json");
        request.method(method, body.isEmpty() ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create(origin() + path);
    }

    private String origin() {
        return "http://127.0.0.1:" + server.port();
    }

    private static String object(String... pairs) {
        JsonObject.Builder builder = JsonObject.builder();
        for (int i = 0; i < pairs.length; i += 2) {
            builder.put(pairs[i], pairs[i + 1]);
        }
        return builder.build().toJson();
    }

    private static String text(JsonObject object, String name) {
        return ((JsonString) object.find(name).orElseThrow()).value();
    }

    private static String randomKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    private static String randomText(int length) {
        byte[] bytes = new byte[length];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).substring(0, length);
    }

    private static String url() {
        return System.getenv().getOrDefault("POSTGRES_URL_OP2", "jdbc:postgresql://127.0.0.1:15432/" + DATABASE);
    }

    private static PGSimpleDataSource dataSource() {
        PGSimpleDataSource source = new PGSimpleDataSource();
        source.setUrl(url());
        Optional.ofNullable(System.getenv("POSTGRES_USER")).ifPresent(source::setUser);
        Optional.ofNullable(System.getenv("POSTGRES_PASSWORD")).ifPresent(source::setPassword);
        return source;
    }
}
