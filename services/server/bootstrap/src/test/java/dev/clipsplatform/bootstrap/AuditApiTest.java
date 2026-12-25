package dev.clipsplatform.bootstrap;

// 감사 API의 요청 해석과 본체 행 왕복(작업 P4). 저장소 없이 돈다 — 실제 ClickHouse는 AuditHttpIT.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.platform.audit.AuditActor;
import dev.clipsplatform.platform.audit.AuditDeliverer;
import dev.clipsplatform.platform.audit.AuditEvent;
import dev.clipsplatform.platform.audit.AuditOutcome;
import dev.clipsplatform.platform.audit.AuditQuery;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

class AuditApiTest {

    private static final Instant AT = Instant.parse("2026-12-01T09:30:00.123Z");

    private static AuditDeliverer.Chained row() {
        AuditEvent event = new AuditEvent("e-1", AT,
                new AuditActor(AuditActor.Type.USER, "u-1", Optional.empty(), Optional.of("10.0.0.5"),
                        Optional.of("session")),
                "devices:device:write", Optional.of("device"), Optional.of("7"), Optional.of("hq \"fw\"\n01"), 0L,
                OptionalLong.of(3), AuditOutcome.FAILURE, Optional.of("이유"),
                Optional.of(new AuditEvent.AuditChange(Optional.of("{\"a\":1}"), Optional.empty(),
                        List.of("device_token"))), Optional.of("req-1"), Optional.empty());
        return new AuditDeliverer.Chained(42, event, "h42", "h41");
    }

    // 본체에 넣는 글자와 읽어 온 글자가 같아야 해시가 맞는다.
    @Test
    void rowRoundTripsThroughJsonEachRow() {
        AuditDeliverer.Chained original = row();
        // 본체는 시각을 밀리초 정수(occurred_ms)로 돌려준다 — 넣을 때의 ISO 글자를 그 꼴로 바꿔 읽기를 흉내 낸다.
        JsonObject written = (JsonObject) parse(ClickHouseAuditStore.rowJson(original));
        JsonObject.Builder read = JsonObject.builder();
        for (String name : written.names()) {
            if (!name.equals("occurred_at")) {
                read.put(name, written.find(name).orElseThrow());
            }
        }
        read.put("occurred_ms", AT.toEpochMilli());
        AuditDeliverer.Chained back = ClickHouseAuditStore.parseRow(read.build().toJson());
        assertEquals(original, back);
    }

    @Test
    void eventJsonFollowsTheContract() {
        JsonObject json = AuditApi.eventJson(row());
        assertEquals("2026-12-01T09:30:00.123Z", ((dev.clipsplatform.data.query.json.JsonString) json.find("occurred_at")
                .orElseThrow()).value());
        JsonObject change = (JsonObject) json.find("change").orElseThrow();
        assertEquals("{\"a\":1}", change.find("before").orElseThrow().toJson(), "변경 전은 객체로 싣는다");
        assertEquals("null", change.find("after").orElseThrow().toJson());
        assertTrue(json.toJson().contains("\"masked_fields\":[\"device_token\"]"));
        assertTrue(json.toJson().contains("\"scope\":{\"tenant_id\":0,\"site_id\":3,\"org_path\":null}"));
    }

    @Test
    void cursorRoundTripsAndRejectsForeignValues() {
        AuditQuery.Position position = new AuditQuery.Position(AT, 42);
        assertEquals(new AuditQuery.Position(Instant.ofEpochMilli(AT.toEpochMilli()), 42),
                AuditApi.decodeCursor(AuditApi.encodeCursor(position)));
        assertThrows(AuditApi.BadRequest.class, () -> AuditApi.decodeCursor("bad"));
        assertThrows(AuditApi.BadRequest.class, () -> AuditApi.decodeCursor("YTE6eDox"), "숫자가 아니다");
        assertThrows(AuditApi.BadRequest.class, () -> AuditApi.decodeCursor("x".repeat(200)));
    }

    @Test
    void exportBodyIsCheckedBeforeTheJobIsCreated() {
        JsonObject good = (JsonObject) parse("{\"from\":\"2026-12-01T00:00:00Z\",\"to\":\"2026-12-02T00:00:00+09:00\","
                + "\"resource_type\":\"device\",\"actions\":[\"devices:*\"],\"outcome\":\"success\"}");
        AuditQuery query = AuditApi.filterOf(good, 0, 10);
        assertEquals(Optional.of("device"), query.resourceType());
        assertEquals(List.of("devices:*"), query.actions());
        for (String bad : List.of("{\"from\":\"2026-12-01T00:00:00Z\"}", "{\"from\":\"x\",\"to\":\"y\"}",
                "{\"from\":\"2026-12-01T00:00:00Z\",\"to\":\"2026-12-02T00:00:00Z\",\"tenant_id\":5}",
                "{\"from\":\"2026-12-01T00:00:00Z\",\"to\":\"2026-12-02T00:00:00Z\",\"actions\":[]}",
                "{\"from\":\"2026-12-01T00:00:00Z\",\"to\":\"2026-12-02T00:00:00Z\",\"outcome\":\"maybe\"}")) {
            assertThrows(AuditApi.BadRequest.class, () -> AuditApi.filterOf((JsonObject) parse(bad), 0, 10), bad);
        }
    }

    // 본체가 없으면(ClickHouse 미구성) 감사 경로는 503이다 — 조용히 빈 목록을 주지 않는다.
    @Test
    void withoutAStoreEverythingIs503() {
        AuditApi api = new AuditApi(Optional.empty(), Optional.empty(), Path.of("unused"));
        ApiResponse response = api.handle(new ApiRequest("GET", AuditApi.EVENTS_PATH, Map.of(), Map.of(), ""),
                Optional.empty());
        assertEquals(503, response.status());
    }

    private static Json parse(String text) {
        try {
            return Json.parse(text);
        } catch (dev.clipsplatform.data.query.json.JsonParseException e) {
            throw new AssertionError(e);
        }
    }
}
