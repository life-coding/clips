package dev.clipsplatform.app.visibility.search;

// H29: POST /api/v1/logs/export의 사전 검사 — 크기(SS-D16)와 보관 기간(SS-D15). 계약은 data-query.yaml 422.
// 거절 경로는 작업을 만들기 전에 끝나므로 DB가 필요 없다. 통과 경로는 "작업을 만들러 갔다"까지만 본다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.export.ExportJobHandler;
import dev.clipsplatform.data.query.export.ExportLimits;
import dev.clipsplatform.data.query.export.ExportStore;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.platform.job.JobActor;
import dev.clipsplatform.platform.job.JobAuditSink;
import dev.clipsplatform.platform.job.JobService;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Set;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExportPrecheckApiTest {

    private static final QueryCaller CALLER = new QueryCaller(0, Set.of(), "req-h29");
    private static final JobActor REQUESTER = JobActor.user("u-test", java.util.Optional.empty());
    private static final String BODY = "{\"time_range\":{\"from\":\"2026-12-01T00:00:00Z\",\"to\":\"2026-12-02T00:00:00Z\"}}";
    private static final long GIB = ExportLimits.DEFAULT_MAX_BYTES;

    @TempDir
    Path dir;

    @Test
    @DisplayName("어림이 1 GiB를 넘으면 422 logs.export.too-large + estimated_bytes·limit_bytes")
    void tooLarge() {
        ApiResponse response = endpoints((request, caller) -> 3 * GIB, unknownRetention()).create(post(), CALLER, REQUESTER);
        assertEquals(422, response.status());
        JsonObject body = json(response);
        assertEquals("urn:problem:logs.export.too-large", text(body, "type"));
        assertEquals(3 * GIB, number(body, "estimated_bytes"));
        assertEquals(GIB, number(body, "limit_bytes"));
        assertTrue(text(body, "detail").contains("좁히"), "기간·조건을 좁히라는 안내가 있다: " + text(body, "detail"));
        assertEquals("req-h29", text(body, "request_id"));
    }

    @Test
    @DisplayName("상한과 같으면 통과한다(넘을 때만 거절)")
    void atLimitPasses() {
        ExportEndpoints endpoints = endpoints((request, caller) -> GIB, unknownRetention());
        assertThrows(RuntimeException.class, () -> endpoints.create(post(), CALLER, REQUESTER),
                "거절하지 않고 작업을 만들러 갔다(가짜 DB가 실패한다)");
    }

    @Test
    @DisplayName("어림을 모르면(-1) 통과한다")
    void unknownEstimatePasses() {
        ExportEndpoints endpoints = endpoints((request, caller) -> -1L, unknownRetention());
        assertThrows(RuntimeException.class, () -> endpoints.create(post(), CALLER, REQUESTER));
    }

    @Test
    @DisplayName("요청 기간 전체가 보관 기간 밖이면 422 logs.export.out-of-retention — 내보낼 수 있는 시작을 알려 준다")
    void wholyOutOfRetention() {
        long oldest = micros(Instant.parse("2026-12-05T00:00:00Z"));
        ApiResponse response = endpoints((request, caller) -> 0L, tenant -> oldest).create(post(), CALLER, REQUESTER);
        assertEquals(422, response.status());
        JsonObject body = json(response);
        assertEquals("urn:problem:logs.export.out-of-retention", text(body, "type"));
        assertTrue(text(body, "detail").contains("2026-12-05T00:00:00Z"), text(body, "detail"));
    }

    @Test
    @DisplayName("끝이 보관 시작과 같아도 전체가 밖이다 — 끝은 제외(반열린 구간)")
    void endEqualsOldestIsOutside() {
        long oldest = micros(Instant.parse("2026-12-02T00:00:00Z"));
        assertEquals(422, endpoints((request, caller) -> 0L, tenant -> oldest).create(post(), CALLER, REQUESTER).status());
    }

    @Test
    @DisplayName("일부만 밖이면 사전에 거절하지 않는다 — 핸들러가 잘라 내보낸다")
    void partlyOutsidePasses() {
        long oldest = micros(Instant.parse("2026-12-01T12:00:00Z"));
        ExportEndpoints endpoints = endpoints((request, caller) -> 0L, tenant -> oldest);
        assertThrows(RuntimeException.class, () -> endpoints.create(post(), CALLER, REQUESTER));
    }

    @Test
    @DisplayName("보관 기간을 모르면(Long.MIN_VALUE) 거절하지 않는다")
    void unknownRetentionPasses() {
        ExportEndpoints endpoints = endpoints((request, caller) -> 0L, unknownRetention());
        assertThrows(RuntimeException.class, () -> endpoints.create(post(), CALLER, REQUESTER));
    }

    @Test
    @DisplayName("확장 멤버는 고정 이름을 덮어쓸 수 없다")
    void extensionsCannotShadowFixedMembers() {
        Problem problem = Problems.of("urn:problem:logs.export.too-large", "d", "r");
        assertThrows(IllegalArgumentException.class,
                () -> problem.withExtensions(java.util.Map.of("status", Json.of(200L))));
    }

    private ExportEndpoints endpoints(ExportEndpoints.EstimateBytes estimate, ExportJobHandler.RetentionWindow retention) {
        return new ExportEndpoints(new JobService(failingDataSource(), JobAuditSink.none()), new ExportStore(dir),
                ExportLimits.defaults(), estimate, retention);
    }

    private static ExportJobHandler.RetentionWindow unknownRetention() {
        return tenant -> Long.MIN_VALUE;
    }

    private static ApiRequest post() {
        return ApiRequest.post(ExportEndpoints.EXPORT_PATH, BODY);
    }

    /** 연결을 달라면 실패하는 DB. 거절 경로는 DB를 건드리지 않아야 하고, 통과 경로는 여기서 멈춘다. */
    private static DataSource failingDataSource() {
        return (DataSource) Proxy.newProxyInstance(ExportPrecheckApiTest.class.getClassLoader(),
                new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getConnection")) {
                        throw new SQLException("테스트: DB 없음");
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private static JsonObject json(ApiResponse response) {
        try {
            return (JsonObject) Json.parse(response.body());
        } catch (dev.clipsplatform.data.query.json.JsonParseException e) {
            throw new AssertionError("본문이 JSON이 아니다: " + response.body(), e);
        }
    }

    private static String text(JsonObject body, String name) {
        return ((JsonString) body.find(name).orElseThrow()).value();
    }

    private static long number(JsonObject body, String name) {
        return ((JsonNumber) body.find(name).orElseThrow()).longValue();
    }

    private static long micros(Instant value) {
        return value.getEpochSecond() * 1_000_000L + value.getNano() / 1000;
    }
}
