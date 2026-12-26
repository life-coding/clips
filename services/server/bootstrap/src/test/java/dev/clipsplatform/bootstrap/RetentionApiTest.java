package dev.clipsplatform.bootstrap;

// 원본 보관 기간 API (FX11, system.yaml §7): 응답 모양, 줄이기 확인(409), 범위·모르는 묶음(422), 감사를 먼저 쓰고 적용,
// 감사를 못 쓰면 아무것도 바꾸지 않음(503), 감사 저장소가 없으면 바꾸기를 받지 않음.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.retention.LogRetention;
import dev.clipsplatform.platform.audit.AuditEvent;
import dev.clipsplatform.platform.audit.AuditOutcome;
import dev.clipsplatform.platform.audit.AuditStorageException;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RetentionApiTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 26);
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-26T09:00:00Z"), ZoneOffset.UTC);

    private final Map<String, Integer> ttl = new TreeMap<>();
    private final Map<String, Integer> altered = new LinkedHashMap<>();
    private final List<AuditEvent> audited = new ArrayList<>();
    private boolean auditDown;
    private RetentionApi api;

    @BeforeEach
    void setUp() {
        StorageLayout layout = StorageLayout.load();
        layout.tables().forEach(table -> ttl.put(table.name(), table.retentionDays()));
        LogRetention.Store store = new LogRetention.Store() {
            @Override
            public Map<String, String> definitions(Collection<String> tables) {
                Map<String, String> out = new TreeMap<>();
                tables.forEach(t -> out.put(t, "MergeTree TTL toDateTime(event_time) + toIntervalDay(" + ttl.get(t) + ")"));
                return out;
            }

            @Override
            public List<LogRetention.Partition> partitions(Collection<String> tables) {
                return List.of(new LogRetention.Partition("log_traffic", TODAY.minusDays(80), 4000, 40),
                        new LogRetention.Partition("log_traffic", TODAY, 100, 1));
            }

            @Override
            public void modifyTtl(String table, int days) throws IOException {
                // 감사보다 먼저 적용하면 안 된다.
                assertTrue(!audited.isEmpty(), "감사를 쓰기 전에 적용했다");
                altered.put(table, days);
                ttl.put(table, days);
            }
        };
        RetentionApi.AuditSink sink = new RetentionApi.AuditSink() {
            @Override
            public String newEventId() {
                return "ev-" + audited.size();
            }

            @Override
            public void record(AuditEvent event) {
                if (auditDown) {
                    throw new AuditStorageException("아웃박스에 쓰지 못했다", new java.sql.SQLException("down"));
                }
                audited.add(event);
            }
        };
        api = new RetentionApi(Optional.of(new LogRetention(layout, store, CLOCK)), Optional.of(sink), CLOCK);
    }

    @Test
    void getShowsConfiguredAndActualDays() {
        ApiResponse response = call("GET", RetentionApi.PATH, "");
        assertEquals(200, response.status());
        JsonObject body = object(response);
        assertEquals("2026-12-26", string(body, "today"));
        JsonObject traffic = group(body, "traffic");
        assertEquals("log_traffic", string(traffic, "table"));
        assertEquals("90", traffic.find("retention_days").orElseThrow().toJson());
        assertEquals("2026-10-07", string(traffic, "oldest_day"));
        assertEquals("80", traffic.find("retained_days").orElseThrow().toJson());
        assertEquals("null", group(body, "raw").find("oldest_day").orElseThrow().toJson());
        assertTrue(body.find("rollups").orElseThrow() instanceof JsonArray rollups && !rollups.items().isEmpty());
    }

    @Test
    void shrinkWithoutConfirmIsRefusedAndChangesNothing() {
        ApiResponse response = call("PUT", RetentionApi.PATH, "{\"logs\":{\"traffic\":30}}");
        assertEquals(409, response.status());
        assertEquals("urn:problem:data.retention.confirm-required", string(object(response), "type"));
        assertTrue(altered.isEmpty());
        assertTrue(audited.isEmpty());

        ApiResponse preview = call("POST", RetentionApi.PREVIEW_PATH, "{\"logs\":{\"traffic\":30}}");
        assertEquals(200, preview.status());
        assertEquals("4000", object(preview).find("delete_bytes").orElseThrow().toJson());
        assertTrue(altered.isEmpty(), "미리 보기는 바꾸지 않는다");
    }

    @Test
    void confirmedShrinkIsAuditedThenApplied() {
        ApiResponse response = call("PUT", RetentionApi.PATH, "{\"logs\":{\"traffic\":30},\"confirm_delete\":true}");
        assertEquals(200, response.status());
        assertEquals(Map.of("log_traffic", 30), altered);
        assertEquals("30", group(object(response), "traffic").find("retention_days").orElseThrow().toJson());
        AuditEvent event = audited.get(0);
        assertEquals(RetentionApi.ACTION, event.action());
        assertEquals(AuditOutcome.SUCCESS, event.outcome());
        String after = event.change().orElseThrow().afterJson().orElseThrow();
        assertTrue(after.contains("\"traffic\":30") && after.contains("\"delete_bytes\":4000"), after);
        assertTrue(event.change().orElseThrow().beforeJson().orElseThrow().contains("\"traffic\":90"));
    }

    @Test
    void auditFailureChangesNothing() {
        auditDown = true;
        ApiResponse response = call("PUT", RetentionApi.PATH, "{\"logs\":{\"traffic\":365}}");
        assertEquals(503, response.status());
        assertTrue(altered.isEmpty(), "감사를 못 쓰면 바꾸지 않는다");
    }

    @Test
    void rejectsUnknownGroupOutOfRangeAndBadShape() {
        ApiResponse response = call("PUT", RetentionApi.PATH, "{\"logs\":{\"nope\":30,\"traffic\":4000}}");
        assertEquals(422, response.status());
        JsonObject body = object(response);
        assertEquals("urn:problem:data.retention.rejected", string(body, "type"));
        assertTrue(body.find("errors").orElseThrow().toJson().contains("\"field\":\"logs.nope\""));
        assertEquals(400, call("PUT", RetentionApi.PATH, "{\"logs\":{\"traffic\":\"30\"}}").status());
        assertEquals(400, call("PUT", RetentionApi.PATH, "{\"logs\":{\"traffic\":30},\"x\":1}").status());
        assertEquals(400, call("PUT", RetentionApi.PATH, "{\"logs\":{\"traffic\":30.5}}").status());
        assertEquals(400, call("PUT", RetentionApi.PATH, "{\"logs\":{\"traffic\":30},\"confirm_delete\":\"yes\"}").status());
        assertEquals(404, call("DELETE", RetentionApi.PATH, "").status());
        assertTrue(altered.isEmpty());
    }

    @Test
    void withoutAuditOutboxOnlyReads() {
        RetentionApi readOnly = new RetentionApi(Optional.of(new LogRetention(StorageLayout.load(),
                new LogRetention.Store() {
                    @Override
                    public Map<String, String> definitions(Collection<String> tables) {
                        return Map.of();
                    }

                    @Override
                    public List<LogRetention.Partition> partitions(Collection<String> tables) {
                        return List.of();
                    }

                    @Override
                    public void modifyTtl(String table, int days) {
                        throw new AssertionError("감사 없이 바꿨다");
                    }
                }, CLOCK)), Optional.empty(), CLOCK);
        assertEquals(200, readOnly.handle(request("GET", RetentionApi.PATH, ""), Optional.empty(), Optional.empty())
                .status());
        assertEquals(503, readOnly.handle(request("PUT", RetentionApi.PATH, "{\"logs\":{\"traffic\":365}}"),
                Optional.empty(), Optional.empty()).status());
    }

    @Test
    void withoutClickHouseIsUnavailable() {
        RetentionApi none = new RetentionApi(Optional.empty(), Optional.empty(), CLOCK);
        assertEquals(503, none.handle(request("GET", RetentionApi.PATH, ""), Optional.empty(), Optional.empty()).status());
    }

    private ApiResponse call(String method, String path, String body) {
        return api.handle(request(method, path, body), Optional.empty(), Optional.of("192.0.2.1"));
    }

    private static ApiRequest request(String method, String path, String body) {
        return new ApiRequest(method, path, Map.of(), Map.of(), body);
    }

    private static JsonObject object(ApiResponse response) {
        try {
            return (JsonObject) Json.parse(response.body());
        } catch (dev.clipsplatform.data.query.json.JsonParseException e) {
            throw new AssertionError("응답이 JSON이 아니다: " + response.body(), e);
        }
    }

    private static String string(JsonObject body, String name) {
        return ((dev.clipsplatform.data.query.json.JsonString) body.find(name).orElseThrow()).value();
    }

    private static JsonObject group(JsonObject body, String name) {
        for (Json item : ((JsonArray) body.find("logs").orElseThrow()).items()) {
            if (item instanceof JsonObject group && string(group, "group").equals(name)) {
                return group;
            }
        }
        throw new AssertionError("묶음 " + name + "이 없다");
    }
}
