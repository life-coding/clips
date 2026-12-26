package dev.clipsplatform.bootstrap;

// 감사 본체 끝에서 끝 (작업 P4 할 일 5). 공유 PostgreSQL·ClickHouse의 clips_p4만 쓴다(AGENTS.md §6).
//   설정 변경(계정 추가) → 아웃박스 → 전달 → ClickHouse audit_event_v2 → GET /api/v1/audit-events에 나온다
//   CSV(일반 관리자 이상 — 읽기 관리자 403), 무결성 검사(정상 → 칸 하나 고치기 → broken, 행 지우기 → missing)
//   일반 계정이 지우지 못한다(ALTER DELETE·TRUNCATE·DROP 거부 — 계정 권한, AC-N9), 넓은 권한이면 기동을 멈춘다.
// 비밀번호는 실행 중에 만든다(1회용 파일, 임시 비밀번호 응답, 난수).

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import dev.clipsplatform.platform.audit.AuditDeliverer;
import dev.clipsplatform.platform.audit.AuditEvent;
import dev.clipsplatform.platform.audit.HashChain;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;

@Tag("audit")
class AuditHttpIT {

    /**
     * 이 시험의 DB(PostgreSQL·ClickHouse 같은 이름). 기본은 clips_p4다. 다른 작업이 같은 시각에 clips_p4로 이 시험을 돌리면 서로의
     * 표를 지우므로, 작업마다 {@code AUDIT_IT_DATABASE}로 자기 DB를 줄 수 있다(AGENTS.md §6 "DB 이름은 흐름별로").
     */
    private static final String DATABASE = System.getenv().getOrDefault("AUDIT_IT_DATABASE", "clips_p4");
    /** 감사 전용 계정(추가만). 실행마다 지우고 다시 만든다 — DB마다 다른 이름이라 다른 흐름과 겹치지 않는다. */
    private static final String WRITER = DATABASE.equals("clips_p4") ? "p4_audit_writer" : DATABASE + "_audit_writer";
    private static final String PW = "pass" + "word";
    private static final Duration WAIT = Duration.ofSeconds(30);

    @TempDir
    Path dir;

    private QueryServer server;
    private ClickHouseConnection admin;
    private ClickHouseConnection writer;
    private final HttpClient http = HttpClient.newHttpClient();
    private final Instant from = Instant.now().minusSeconds(3600);

    @BeforeEach
    void setUp() throws Exception {
        try (Connection connection = dataSource().getConnection(); Statement statement = connection.createStatement()) {
            if (!DATABASE.equals(connection.getCatalog())) {
                throw new IllegalStateException("통합 테스트는 " + DATABASE + "에만 붙는다: " + connection.getCatalog());
            }
            for (String schema : List.of("platform", "data", "device", "visibility")) {
                statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
        }
        String chUrl = System.getenv().getOrDefault("CLICKHOUSE_URL", "http://127.0.0.1:18123");
        String chUser = System.getenv().getOrDefault("CLICKHOUSE_USER", "default");
        String chSecret = System.getenv().getOrDefault("CLICKHOUSE_PASSWORD", "");
        admin = new ClickHouseConnection(chUrl, DATABASE, chUser, chSecret, Duration.ofSeconds(5), Duration.ofSeconds(60));
        if (!DATABASE.equals(admin.execute("SELECT currentDatabase()").strip())) {
            throw new IllegalStateException("ClickHouse 통합 테스트는 " + DATABASE + "에만 붙는다");
        }
        admin.execute("DROP TABLE IF EXISTS " + ClickHouseAuditStore.TABLE + " SYNC");
        String writerSecret = fresh();
        admin.execute("DROP USER IF EXISTS " + WRITER);
        admin.execute("CREATE USER " + WRITER + " IDENTIFIED WITH sha256_password BY {secret:String}",
                Map.of("secret", writerSecret), Map.of(), Duration.ofSeconds(10));
        // 추가만 하는 계정: 표의 INSERT·SELECT뿐(schema/ddl/clickhouse/audit/audit_event_v2.sql 머리 주석).
        admin.execute("GRANT INSERT, SELECT ON " + DATABASE + "." + ClickHouseAuditStore.TABLE + " TO " + WRITER);
        writer = new ClickHouseConnection(chUrl, DATABASE, WRITER, writerSecret, Duration.ofSeconds(5),
                Duration.ofSeconds(60));
        // 설치된 장비처럼 표는 server 밖(root)이 만든다 — server에는 관리 계정이 없다(FX5).
        admin.execute(ClickHouseAuditStore.ddl());

        Map<String, String> values = new HashMap<>();
        values.put(ServerConfig.HTTP_PORT, "0");
        values.put(ServerConfig.HTTP_INTERNAL_PORT, "0");
        // 검색 엔진은 메모리 것을 넘기고(로그 표가 필요 없다), 감사 본체만 ClickHouse에 둔다 — 감사 조립은 설정의 ClickHouse 저장소를 본다.
        values.put(ServerConfig.ENGINES, "clickhouse");
        values.put("data.store.clickhouse.url", chUrl);
        values.put("data.store.clickhouse.database", DATABASE);
        values.put("data.store.clickhouse.user", chUser);
        values.put(ServerConfig.AUDIT_CH_USER, WRITER);
        values.put(ServerConfig.OPS_TARGETS, "");
        values.put(ServerConfig.OPS_LOADGEN_URL, "");
        values.put(ServerConfig.DB_URL, url());
        values.put(ServerConfig.EXPORT_DIR, dir.resolve("export").toString());
        values.put(ServerConfig.IAM_INITIAL_PASSWORD_FILE, dir.resolve("initial-admin-password").toString());
        Optional.ofNullable(System.getenv("POSTGRES_USER")).ifPresent(user -> values.put(ServerConfig.DB_USER, user));
        Map<String, String> environment = new HashMap<>();
        Optional.ofNullable(System.getenv("POSTGRES_PASSWORD"))
                .ifPresent(secret -> environment.put("PLATFORM_DB_POSTGRESQL_PASSWORD", secret));
        environment.put("DATA_STORE_CLICKHOUSE_PASSWORD", chSecret);
        environment.put("PLATFORM_AUDIT_CLICKHOUSE_PASSWORD", writerSecret);
        server = ServerApplication.serve(ServerConfig.from(values, environment),
                List.of(new InMemoryQueryEngine(List.of())), System.nanoTime());
    }

    @AfterEach
    void tearDown() throws IOException {
        if (server != null) {
            server.close();
        }
        if (admin != null) {
            admin.execute("DROP USER IF EXISTS " + WRITER);
        }
    }

    @Test
    void settingChangeIsSearchableExportableAndTamperEvident() throws Exception {
        String superadmin = loginFirstTime("admin", Files.readString(dir.resolve("initial-admin-password")).strip());

        // 1) 주요 설정 변경(계정 추가 — platform:user:manage, AC-R15) → 감사 조회에 나온다.
        HttpResponse<String> created = call("POST", "/api/v1/users", superadmin,
                object("login_id", "viewer", "display_name", "보기 전용", "kind", "readonly"));
        assertEquals(201, created.statusCode(), created.body());
        String viewer = loginFirstTime("viewer", text((JsonObject) Json.parse(created.body()), "temporary_" + PW));

        JsonObject event = awaitEvent(superadmin, "actions=platform:user:manage&resource_type=user", "viewer");
        assertEquals("platform:user:manage", text(event, "action"));
        JsonObject target = (JsonObject) event.find("target").orElseThrow();
        assertEquals("viewer", text(target, "name"), "대상 이름을 찍어 둔다");
        assertEquals("success", text(event, "outcome"));
        assertTrue(event.find("seq").orElseThrow() instanceof JsonNumber, "본체 순번이 붙는다");
        JsonObject change = (JsonObject) event.find("change").orElseThrow();
        assertTrue(change.find("after").orElseThrow() instanceof JsonObject, "변경 후는 객체: " + change.toJson());

        // 2) 거르기: 다른 대상 종류·결과는 안 나온다, 쪽 나누기.
        assertEquals(0, events(list(superadmin, "resource_type=device")).size());
        assertEquals(0, events(list(superadmin, "outcome=failure")).size());
        JsonObject firstPage = (JsonObject) Json.parse(list(superadmin, "limit=1").body());
        JsonObject page = (JsonObject) firstPage.find("page").orElseThrow();
        if (page.find("has_more").orElseThrow().toJson().equals("true")) {
            String cursor = text(page, "next_cursor");
            HttpResponse<String> second = list(superadmin, "limit=1&cursor=" + enc(cursor));
            assertEquals(200, second.statusCode(), second.body());
            assertFalse(second.body().equals(firstPage.toJson()), "다음 쪽은 다른 이벤트다");
        }
        assertEquals(400, list(superadmin, "cursor=bad").statusCode(), "남의 커서");
        assertEquals(400, call("GET", "/api/v1/audit-events?from=x&to=y", superadmin, "").statusCode());

        // 3) 권한: 읽기 관리자는 보고 검사할 수 있지만 CSV는 못 받는다(AC-R16·R17).
        assertEquals(200, list(viewer, "").statusCode(), "읽기 관리자도 감사를 본다");
        String range = object("from", from.toString(), "to", Instant.now().plusSeconds(60).toString());
        assertEquals(403, call("POST", AuditApi.EXPORTS_PATH, viewer, range).statusCode(), "읽기 관리자 CSV");

        // 4) CSV(일반 관리자 이상): 작업 → 받기.
        HttpResponse<String> export = call("POST", AuditApi.EXPORTS_PATH, superadmin,
                object("from", from.toString(), "to", Instant.now().plusSeconds(60).toString(), "resource_type", "user"));
        assertEquals(202, export.statusCode(), export.body());
        JsonObject exportJob = awaitJob(superadmin, text((JsonObject) Json.parse(export.body()), "id"));
        assertEquals("succeeded", text(exportJob, "state"), exportJob.toJson());
        HttpResponse<String> csv = call("GET", AuditApi.EXPORTS_PATH + "/" + text(exportJob, "id") + "/download",
                superadmin, "");
        assertEquals(200, csv.statusCode(), csv.body());
        assertTrue(csv.headers().firstValue("Content-Type").orElse("").startsWith("text/csv"));
        assertTrue(csv.body().startsWith(dev.clipsplatform.platform.audit.AuditCsv.HEADER + "\r\n"), csv.body());
        assertTrue(csv.body().contains(",platform:user:manage,success,"), csv.body());
        assertEquals(403, call("GET", AuditApi.EXPORTS_PATH + "/" + text(exportJob, "id") + "/download", viewer, "")
                .statusCode(), "받기도 export 분류라 읽기 관리자는 403");

        // 5) 무결성 검사: 정상.
        JsonObject intact = verify(viewer);
        assertEquals("intact", text(intact, "status"), intact.toJson());
        long checked = ((JsonNumber) intact.find("checked_events").orElseThrow()).longValue();
        assertTrue(checked >= 2, "검사한 기록: " + checked);

        // 6) 일반 계정은 지우지도 고치지도 못한다 — 계정 권한이 막는다(AC-N9).
        String t = ClickHouseAuditStore.TABLE;
        for (String forbidden : List.of("ALTER TABLE " + t + " DELETE WHERE 1", "ALTER TABLE " + t + " UPDATE"
                + " resource_name = 'x' WHERE 1", "TRUNCATE TABLE " + t, "DROP TABLE " + t,
                "ALTER TABLE " + t + " MODIFY TTL toDateTime(occurred_at) + INTERVAL 1 DAY")) {
            IOException denied = assertThrows(IOException.class, () -> writer.execute(forbidden), forbidden);
            assertTrue(String.valueOf(denied.getMessage()).contains("497") || String.valueOf(denied.getMessage())
                    .contains("ACCESS_DENIED") || String.valueOf(denied.getMessage()).contains("privileges"),
                    forbidden + " → " + denied.getMessage());
        }

        // 7) 추가만 하는 계정으로 끝 기록을 고쳐(해시도 다시 계산해) 같은 순번으로 다시 넣고 병합해도, 원래 행이 남아 검사가 짚는다.
        //    앞 판 표(ReplacingMergeTree)는 병합 뒤 원래 행이 사라져 "정상"이 나왔다(FX5).
        long last = Long.parseLong(writer.execute("SELECT max(seq) FROM " + t).strip());
        ClickHouseAuditStore asWriter = new ClickHouseAuditStore(writer, Optional.empty(), Duration.ofSeconds(30));
        AuditDeliverer.Chained original = asWriter.bySeq(last).orElseThrow();
        AuditEvent o = original.event();
        AuditEvent edited = new AuditEvent(o.eventId(), o.occurredAt(), o.actor(), o.action(), o.resourceType(),
                o.resourceId(), Optional.of("바꾼 이름"), o.tenantId(), o.siteId(), o.outcome(), o.reason(), o.change(),
                o.requestId(), o.jobId());
        asWriter.write(List.of(new AuditDeliverer.Chained(last, edited,
                HashChain.next(original.previousHash(), last, edited), original.previousHash())));
        admin.execute("OPTIMIZE TABLE " + t + " FINAL");
        JsonObject forged = verify(viewer);
        assertEquals("broken", text(forged, "status"), forged.toJson());
        assertEquals(last, ((JsonNumber) forged.find("first_mismatch_seq").orElseThrow()).longValue());
        admin.execute("ALTER TABLE " + t + " DELETE WHERE resource_name = '바꾼 이름' SETTINGS mutations_sync = 2");
        assertEquals("intact", text(verify(viewer), "status"), "되돌리면 다시 정상");

        // 8) 변조: DB를 쥔 사람(관리 계정)이 칸 하나를 고치면 검사가 그 순번을 짚는다.
        long target2 = ((JsonNumber) event.find("seq").orElseThrow()).longValue();
        admin.execute("ALTER TABLE " + t + " UPDATE resource_name = 'tampered' WHERE seq = " + target2
                + " SETTINGS mutations_sync = 2");
        JsonObject broken = verify(viewer);
        assertEquals("broken", text(broken, "status"), broken.toJson());
        assertEquals(target2, ((JsonNumber) broken.find("first_mismatch_seq").orElseThrow()).longValue());

        // 9) 행을 지우면 빠짐으로 드러난다(고친 행을 지워 불일치를 없앤 뒤 본다).
        admin.execute("ALTER TABLE " + t + " DELETE WHERE seq = " + target2 + " SETTINGS mutations_sync = 2");
        JsonObject missing = verify(viewer);
        assertEquals("missing", text(missing, "status"), missing.toJson());
        assertTrue(missing.find("missing_seqs").orElseThrow().toJson().contains(String.valueOf(target2)),
                missing.toJson());
    }

    // 수신 설정·장비 변경(작업 P5): 변경과 같은 트랜잭션에 감사가 들어가고, 감사를 못 쓰면 변경도 하지 않는다(AC-N10·AC-D13).
    @Test
    void deviceChangesAreAuditedOrRefused() throws Exception {
        String superadmin = loginFirstTime("admin", Files.readString(dir.resolve("initial-admin-password")).strip());
        HttpResponse<String> created = call("POST", "/api/v1/devices", superadmin,
                "{\"name\":\"감사 FW-1\",\"device_type_code\":1,\"match\":{\"source_ips\":[\"10.77.0.1\"]}}");
        assertEquals(201, created.statusCode(), created.body());
        JsonObject event = awaitEvent(superadmin, "actions=devices:device:write&resource_type=device", "감사 FW-1");
        assertEquals("감사 FW-1", text((JsonObject) event.find("target").orElseThrow(), "name"));
        assertTrue(((JsonObject) event.find("change").orElseThrow()).find("after").orElseThrow() instanceof JsonObject);
        // 주체는 로그인한 계정과 출발지 IP다(고정 문자열 "development"가 아니다, AC-R15 "누가").
        JsonObject actor = (JsonObject) event.find("actor").orElseThrow();
        String superadminId = text((JsonObject) ((JsonObject) Json.parse(call("GET", AccessApi.SESSION_PATH, superadmin,
                "").body())).find("user").orElseThrow(), "id");
        assertEquals(superadminId, text(actor, "id"));
        assertEquals("127.0.0.1", text(actor, "source_ip"));

        // 아웃박스를 못 쓰게 만든다 → 변경이 503으로 거절되고 장비가 생기지 않는다.
        try (Connection connection = dataSource().getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE platform.audit_outbox RENAME TO audit_outbox_away");
        }
        try {
            HttpResponse<String> refused = call("POST", "/api/v1/devices", superadmin,
                    "{\"name\":\"감사 FW-2\",\"device_type_code\":1}");
            assertEquals(503, refused.statusCode(), refused.body());
        } finally {
            try (Connection connection = dataSource().getConnection();
                    Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE platform.audit_outbox_away RENAME TO audit_outbox");
            }
        }
        HttpResponse<String> devices = call("GET", "/api/v1/devices", superadmin, "");
        assertEquals(200, devices.statusCode(), devices.body());
        assertFalse(devices.body().contains("감사 FW-2"), "감사가 없으면 변경도 없다: " + devices.body());
        assertTrue(devices.body().contains("감사 FW-1"));
    }

    // 로그 유형 변경(작업 J44 후속): 만들기·초안 저장이 전후와 함께 같은 트랜잭션의 감사로 남고, 감사를 못 쓰면 변경하지 않는다.
    @Test
    void logTypeChangesAreAuditedOrRefused() throws Exception {
        String superadmin = loginFirstTime("admin", Files.readString(dir.resolve("initial-admin-password")).strip());
        // 매핑 문서는 붙여넣은 샘플의 제안으로 만든다(같은 입구 — 화면이 하는 대로).
        HttpResponse<String> suggestion = call("POST", "/api/v1/ingest/sample-suggestion", superadmin,
                "{\"text\":\"src_ip,dst_ip,dst_port\\n192.0.2.10,198.51.100.20,443\\n192.0.2.11,198.51.100.21,80\","
                        + "\"listener\":{\"protocol\":\"udp\",\"port\":514}}");
        assertEquals(200, suggestion.statusCode(), suggestion.body());
        String mapping = ((JsonObject) ((JsonObject) Json.parse(suggestion.body())).find("suggestion").orElseThrow())
                .find("mapping").orElseThrow().toJson();

        HttpResponse<String> created = call("POST", "/api/v1/ingest/log-types", superadmin,
                "{\"display_name\":\"감사 로그유형-1\",\"mapping\":" + mapping + ",\"samples\":[]}");
        assertEquals(201, created.statusCode(), created.body());
        JsonObject detail = (JsonObject) Json.parse(created.body());
        String id = text((JsonObject) detail.find("log_type").orElseThrow(), "id");
        long revision = ((JsonNumber) ((JsonObject) detail.find("draft").orElseThrow()).find("revision").orElseThrow())
                .longValue();
        String query = "actions=ingest:config:write&resource_type=log_type";
        JsonObject made = awaitEvent(superadmin, query, "감사 로그유형-1");
        assertEquals(id, text((JsonObject) made.find("target").orElseThrow(), "resource_id"));
        JsonObject madeChange = (JsonObject) made.find("change").orElseThrow();
        assertTrue(madeChange.find("after").orElseThrow() instanceof JsonObject, madeChange.toJson());
        assertFalse(madeChange.toJson().contains("192.0.2.10"), "감사에 원본 로그(샘플)를 넣지 않는다");

        // 고치기(초안 저장): 전후가 둘 다 남는다.
        HttpResponse<String> saved = call("PUT", "/api/v1/ingest/log-types/" + id + "/draft", superadmin,
                "{\"base_revision\":" + revision + ",\"mapping\":" + mapping + ",\"samples\":[],\"comment\":\"감사 시험\"}");
        assertEquals(200, saved.statusCode(), saved.body());
        JsonObject edited = awaitEvent(superadmin, query, "감사 로그유형-1", event -> {
            JsonObject change = (JsonObject) event.find("change").orElseThrow();
            return change.find("before").filter(JsonObject.class::isInstance).isPresent();
        });
        assertTrue(((JsonObject) edited.find("change").orElseThrow()).find("after").orElseThrow() instanceof JsonObject);

        // 아웃박스를 못 쓰게 만든다 → 만들기가 503으로 거절되고 로그 유형이 생기지 않는다.
        try (Connection connection = dataSource().getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE platform.audit_outbox RENAME TO audit_outbox_away");
        }
        try {
            HttpResponse<String> refused = call("POST", "/api/v1/ingest/log-types", superadmin,
                    "{\"display_name\":\"감사 로그유형-2\",\"mapping\":" + mapping + ",\"samples\":[]}");
            assertEquals(503, refused.statusCode(), refused.body());
        } finally {
            try (Connection connection = dataSource().getConnection();
                    Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE platform.audit_outbox_away RENAME TO audit_outbox");
            }
        }
        HttpResponse<String> listed = call("GET", "/api/v1/ingest/log-types", superadmin, "");
        assertEquals(200, listed.statusCode(), listed.body());
        assertFalse(listed.body().contains("감사 로그유형-2"), "감사가 없으면 변경도 없다");
        assertTrue(listed.body().contains("감사 로그유형-1"));
    }

    // 전용 계정이 지울 수 있으면 추가만 하는 계정이 아니다 — 그 확인이 실제 ClickHouse 권한에서 맞다.
    @Test
    void wideGrantsAreReported() throws Exception {
        // 떠 있는 server의 정리 주기가 TTL을 보안 정책(365)으로 되돌리지 않게 먼저 닫는다.
        server.close();
        server = null;
        ClickHouseAuditStore narrow = new ClickHouseAuditStore(writer, Optional.of(admin), Duration.ofSeconds(30));
        narrow.ensureTable();
        assertEquals(List.of(), narrow.appendOnlyViolations(), "INSERT·SELECT만 가진 계정");
        // 보관 기간(AC-R20): 기본 1년, 관리 계정이 바꾼다. 일반 계정은 못 바꾼다(위 시험의 MODIFY TTL 거부).
        assertEquals(java.util.OptionalLong.of(365), narrow.retentionDays());
        narrow.applyRetention(200);
        assertEquals(java.util.OptionalLong.of(200), narrow.retentionDays());
        admin.execute("GRANT ALTER DELETE, TRUNCATE ON " + DATABASE + "." + ClickHouseAuditStore.TABLE + " TO " + WRITER);
        List<String> violations = narrow.appendOnlyViolations();
        assertTrue(violations.toString().contains("ALTER DELETE") && violations.toString().contains("TRUNCATE"),
                violations.toString());
        assertFalse(new ClickHouseAuditStore(admin, Optional.of(admin), Duration.ofSeconds(30)).appendOnlyViolations()
                .isEmpty(), "관리 계정은 추가만 하는 계정이 아니다");
    }

    // 작업은 만든 사람에게만 보인다(jobs.yaml "권한") — 남의 작업·시스템 작업은 조회·목록·취소·받기 모두 404다.
    // 작업 감사의 주체는 로그인한 사람의 계정 ID와 출발지 IP다(요청 ID가 아니다).
    @Test
    void jobsBelongToTheirCreatorAndAuditNamesTheUser() throws Exception {
        String superadmin = loginFirstTime("admin", Files.readString(dir.resolve("initial-admin-password")).strip());
        HttpResponse<String> made = call("POST", "/api/v1/users", superadmin,
                object("login_id", "other", "display_name", "다른 관리자", "kind", "admin"));
        assertEquals(201, made.statusCode(), made.body());
        String other = loginFirstTime("other", text((JsonObject) Json.parse(made.body()), "temporary_" + PW));
        HttpResponse<String> viewerMade = call("POST", "/api/v1/users", superadmin,
                object("login_id", "viewer2", "display_name", "보기", "kind", "readonly"));
        String viewer = loginFirstTime("viewer2", text((JsonObject) Json.parse(viewerMade.body()), "temporary_" + PW));
        String superadminId = text((JsonObject) ((JsonObject) Json.parse(call("GET", AccessApi.SESSION_PATH, superadmin,
                "").body())).find("user").orElseThrow(), "id");

        String exportBody = "{\"target\":\"search\",\"format\":\"raw\",\"time_range\":{\"from\":\""
                + from + "\",\"to\":\"" + Instant.now() + "\"}}";
        HttpResponse<String> export = call("POST", "/api/v1/logs/export", superadmin, exportBody);
        assertEquals(202, export.statusCode(), export.body());
        JsonObject job = (JsonObject) Json.parse(export.body());
        String id = text(job, "id");
        assertEquals(superadminId, text(job, "created_by"), "만든 사람은 로그인한 계정이다(요청 ID가 아니다)");
        JsonObject done = awaitJob(superadmin, id);

        // 남의 작업은 없는 것과 같다.
        assertEquals(404, call("GET", "/api/v1/jobs/" + id, other, "").statusCode(), "남의 작업 조회");
        assertEquals(404, call("GET", "/api/v1/logs/export/" + id + "/download", other, "").statusCode(), "남의 파일 받기");
        assertEquals(404, call("DELETE", "/api/v1/jobs/" + id, viewer, "").statusCode(), "남의 작업 취소");
        assertFalse(call("GET", "/api/v1/jobs", other, "").body().contains(id), "남의 작업은 목록에 없다");
        assertTrue(call("GET", "/api/v1/jobs", superadmin, "").body().contains(id), "내 작업은 목록에 있다");
        if ("succeeded".equals(text(done, "state"))) {
            assertEquals(200, call("GET", "/api/v1/logs/export/" + id + "/download", superadmin, "").statusCode());
        }

        // 시스템 작업(주기 룰 등)은 누구도 보거나 취소할 수 없다.
        try (Connection connection = dataSource().getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("INSERT INTO platform.job (id, tenant_id, kind, state, params, created_by,"
                    + " max_attempts, progress_unit) VALUES ('sysjob1', 0, 'test.system', 'pending', '{}'::jsonb,"
                    + " 'system', 3, 'rows')");
        }
        assertEquals(404, call("DELETE", "/api/v1/jobs/sysjob1", superadmin, "").statusCode(), "시스템 작업 취소");
        assertEquals(404, call("GET", "/api/v1/jobs/sysjob1", superadmin, "").statusCode(), "시스템 작업 조회");

        // 목록 질의 값이 틀리면 400이다(500이 아니다).
        assertEquals(400, call("GET", "/api/v1/jobs?limit=abc", superadmin, "").statusCode());
        assertEquals(400, call("GET", "/api/v1/jobs?limit=0", superadmin, "").statusCode());
        assertEquals(400, call("GET", "/api/v1/jobs?state=foo", superadmin, "").statusCode());
        assertEquals(400, call("GET", "/api/v1/jobs?kind=Bad", superadmin, "").statusCode());

        // 내보내기 요청 감사(logs:event:export, AC-D18): 주체는 계정 ID + 출발지 IP, 변경 후 칸에 내보낸 조건.
        JsonObject event = awaitEvent(superadmin, "actions=logs:event:export", "logs.export",
                candidate -> candidate.find("target").map(target -> target.toJson().contains(id)).orElse(false));
        JsonObject actor = (JsonObject) event.find("actor").orElseThrow();
        assertEquals("user", text(actor, "type"));
        assertEquals(superadminId, text(actor, "id"));
        assertEquals("127.0.0.1", text(actor, "source_ip"));
        JsonObject conditions = (JsonObject) ((JsonObject) event.find("change").orElseThrow()).find("after").orElseThrow();
        assertEquals("search", text(conditions, "target"));
        assertEquals("raw", text(conditions, "format"));
        assertEquals("export_job", text((JsonObject) event.find("target").orElseThrow(), "resource_type"));
        // 같은 일이 두 줄이 되지 않는다 — 내보내기 작업의 platform:job:create는 없다.
        assertFalse(list(superadmin, "actions=platform:job:create").body().contains(id));

        // 로그인 감사(platform:session:login, AC-D18): 성공은 그 계정, 실패는 anonymous.
        HttpResponse<String> failed = call("POST", "/api/v1/session", null, object("login_id", "other", PW, fresh()));
        assertEquals(401, failed.statusCode(), failed.body());
        JsonObject loginFailure = awaitEvent(superadmin, "actions=platform:session:login&outcome=failure", "other");
        assertEquals("anonymous", text((JsonObject) loginFailure.find("actor").orElseThrow(), "id"));
        assertEquals("비밀번호 틀림", text(loginFailure, "reason"));
        JsonObject loginSuccess = awaitEvent(superadmin, "actions=platform:session:login&outcome=success", "admin");
        assertEquals(superadminId, text((JsonObject) loginSuccess.find("actor").orElseThrow(), "id"));
    }

    // ------------------------------------------------------------------ 도우미

    private JsonObject verify(String session) throws Exception {
        HttpResponse<String> started = call("POST", AuditApi.VERIFICATIONS_PATH, session,
                object("from", from.toString(), "to", Instant.now().plusSeconds(60).toString()));
        assertEquals(202, started.statusCode(), started.body());
        JsonObject job = awaitJob(session, text((JsonObject) Json.parse(started.body()), "id"));
        assertEquals("succeeded", text(job, "state"), job.toJson());
        return (JsonObject) job.find("result").orElseThrow();
    }

    private JsonObject awaitJob(String session, String id) throws Exception {
        Instant deadline = Instant.now().plus(WAIT);
        while (true) {
            HttpResponse<String> response = call("GET", "/api/v1/jobs/" + id, session, "");
            assertEquals(200, response.statusCode(), response.body());
            JsonObject job = (JsonObject) Json.parse(response.body());
            String state = text(job, "state");
            if (!state.equals("pending") && !state.equals("running")) {
                return job;
            }
            if (Instant.now().isAfter(deadline)) {
                throw new AssertionError("작업이 끝나지 않았다: " + response.body());
            }
            Thread.sleep(200);
        }
    }

    /**
     * 전달기가 1초마다 돈다. 대상 이름이 {@code targetName}인 이벤트가 나올 때까지 기다린다.
     *
     * <p>"하나라도 보이면"으로 기다리면 안 된다 — 같은 거르기에 맞는 다른 이벤트가 먼저 전달될 수 있다. 기동 때 최상위 관리자를
     * 만든 것도 {@code platform:user:manage}(대상 {@code admin})라, 전달기가 그것만 옮긴 순간에 보면 그 이벤트를 집는다
     * (develop CI에서 시점에 따라 갈렸다).
     */
    private JsonObject awaitEvent(String session, String query, String targetName) throws Exception {
        return awaitEvent(session, query, targetName, event -> true);
    }

    /** 대상 이름이 같고 {@code also}에도 맞는 이벤트(같은 대상의 여러 변경 중 하나를 고를 때). */
    private JsonObject awaitEvent(String session, String query, String targetName,
            java.util.function.Predicate<JsonObject> also) throws Exception {
        Instant deadline = Instant.now().plus(WAIT);
        while (true) {
            HttpResponse<String> response = list(session, query);
            assertEquals(200, response.statusCode(), response.body());
            for (Json item : events(response)) {
                JsonObject event = (JsonObject) item;
                if (event.find("target").orElseThrow() instanceof JsonObject target
                        && target.find("name").filter(JsonString.class::isInstance)
                                .map(name -> ((JsonString) name).value()).filter(targetName::equals).isPresent()
                        && also.test(event)) {
                    return event;
                }
            }
            if (Instant.now().isAfter(deadline)) {
                throw new AssertionError("대상 " + targetName + "의 감사 이벤트가 나오지 않았다: " + response.body());
            }
            Thread.sleep(200);
        }
    }

    private static List<Json> events(HttpResponse<String> response) throws Exception {
        return ((JsonArray) ((JsonObject) Json.parse(response.body())).find("events").orElseThrow()).items();
    }

    private HttpResponse<String> list(String session, String query) throws Exception {
        String range = "from=" + enc(from.toString()) + "&to=" + enc(Instant.now().plusSeconds(60).toString());
        return call("GET", AuditApi.EVENTS_PATH + "?" + range + (query.isEmpty() ? "" : "&" + query), session, "");
    }

    /** 1회용·임시 비밀번호로 들어가 새 비밀번호로 바꾼 세션. */
    private String loginFirstTime(String loginId, String oneTime) throws Exception {
        HttpResponse<String> first = call("POST", "/api/v1/session", null, object("login_id", loginId, PW, oneTime));
        HttpResponse<String> changed = call("PUT", AccessApi.MY_PASSWORD_PATH, token(first),
                object("current_" + PW, oneTime, "new_" + PW, fresh()));
        return token(changed);
    }

    private HttpResponse<String> call(String method, String path, String session, String body)
            throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .method(method, body.isEmpty() ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json")
                .header("Origin", "http://127.0.0.1:" + server.port());
        if (session != null) {
            builder.header("Cookie", AccessGate.SESSION_COOKIE + "=" + session);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String token(HttpResponse<String> response) {
        assertEquals(200, response.statusCode(), response.body());
        String cookie = response.headers().firstValue("Set-Cookie").orElseThrow();
        String prefix = AccessGate.SESSION_COOKIE + "=";
        return cookie.substring(prefix.length(), cookie.indexOf(';'));
    }

    private static String text(JsonObject object, String name) {
        return ((JsonString) object.find(name).orElseThrow(() -> new AssertionError(name + " 없음: " + object.toJson())))
                .value();
    }

    private static String object(String... pairs) {
        JsonObject.Builder builder = JsonObject.builder();
        for (int i = 0; i < pairs.length; i += 2) {
            builder.put(pairs[i], pairs[i + 1]);
        }
        return builder.build().toJson();
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String fresh() {
        byte[] bytes = new byte[12];
        new SecureRandom().nextBytes(bytes);
        String candidate = "Q" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) + "7";
        return candidate.matches(".*(.)\\1\\1\\1.*") ? fresh() : candidate;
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
