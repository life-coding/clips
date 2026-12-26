package dev.clipsplatform.app.visibility.search;

// 내보내기 요청 검사(data-query.yaml LogExportRequest·"대상"·"요청 검사", FX4): 실행하지 않는 대상은 422, ir·모르는 멤버·틀린 DSL은 400,
// include_meta_header를 따른다. 거절은 작업을 만들기 전이다 — 가짜 DB가 실패하므로 거절이 아니면 예외가 난다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.dsl.DslParser;
import dev.clipsplatform.data.query.export.ExportLimits;
import dev.clipsplatform.data.query.export.ExportRequest;
import dev.clipsplatform.data.query.export.ExportStore;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.platform.job.JobActor;
import dev.clipsplatform.platform.job.JobAuditSink;
import dev.clipsplatform.platform.job.JobService;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExportRequestCheckTest {

    private static final QueryCaller CALLER = new QueryCaller(0, Set.of(), "req-fx4");
    private static final JobActor REQUESTER = JobActor.user("u-test", Optional.empty());
    private static final String RANGE = "\"time_range\":{\"from\":\"2026-12-01T00:00:00Z\",\"to\":\"2026-12-02T00:00:00Z\"}";

    @TempDir
    Path dir;

    private final AtomicReference<ExportRequest> estimated = new AtomicReference<>();

    @Test
    @DisplayName("격리분·log_raw·모르는 대상은 422 unsupported-target — 만들기와 어림 모두")
    void unsupportedTargetsAre422() {
        for (String target : new String[] {"quarantine", "log_raw", "zzz"}) {
            String body = "{\"target\":\"" + target + "\"," + RANGE + "}";
            ApiResponse created = endpoints().create(post(body), CALLER, REQUESTER);
            assertEquals(422, created.status(), target + ": " + created.body());
            assertEquals("urn:problem:logs.export.unsupported-target", type(created));
            ApiResponse estimate = endpoints().estimate(post(body), CALLER);
            assertEquals(422, estimate.status(), target);
        }
    }

    @Test
    @DisplayName("ir은 400 — 무시하고 조건 없이 전부를 내보내지 않는다")
    void irIsRejected() {
        ApiResponse response = endpoints().create(post("{\"ir\":{\"op\":\"and\"}," + RANGE + "}"), CALLER, REQUESTER);
        assertEquals(400, response.status());
        assertTrue(response.body().contains("ir"), response.body());
    }

    @Test
    @DisplayName("모르는 멤버·문자열이 아닌 dsl·너무 긴 dsl·불리언이 아닌 include_meta_header는 400")
    void malformedMembersAre400() {
        assertEquals(400, endpoints().create(post("{\"filter\":\"x\"," + RANGE + "}"), CALLER, REQUESTER).status());
        assertEquals(400, endpoints().create(post("{\"dsl\":3," + RANGE + "}"), CALLER, REQUESTER).status());
        String longDsl = "a".repeat(ExportEndpoints.MAX_DSL_CHARS + 1);
        assertEquals(400, endpoints().create(post("{\"dsl\":\"" + longDsl + "\"," + RANGE + "}"), CALLER, REQUESTER)
                .status());
        assertEquals(400, endpoints().create(post("{\"include_meta_header\":\"no\"," + RANGE + "}"), CALLER,
                REQUESTER).status());
    }

    @Test
    @DisplayName("틀린 DSL은 만들 때 400 dsl-parse-error(검색과 같은 본문)")
    void badDslIs400() {
        ApiResponse response = endpoints().create(post("{\"dsl\":\"action ==\"," + RANGE + "}"), CALLER, REQUESTER);
        assertEquals(400, response.status(), response.body());
        assertEquals("urn:problem:data.query.dsl-parse-error", type(response));
    }

    @Test
    @DisplayName("include_meta_header를 따른다(기본 true)")
    void metaHeaderIsHonoured() {
        endpoints().estimate(post("{\"include_meta_header\":false," + RANGE + "}"), CALLER);
        assertFalse(estimated.get().includeMetaHeader());
        endpoints().estimate(post("{" + RANGE + "}"), CALLER);
        assertTrue(estimated.get().includeMetaHeader());
    }

    private ExportEndpoints endpoints() {
        DslParser parser = new DslParser(SchemaFieldRegistry.load(), QueryLimits.defaults());
        return new ExportEndpoints(new JobService(failingDataSource(), JobAuditSink.none()), new ExportStore(dir),
                ExportLimits.defaults(), (request, caller) -> {
                    estimated.set(request);
                    return 0L;
                }, tenant -> Long.MIN_VALUE, dsl -> parser.parse(dsl));
    }

    private static ApiRequest post(String body) {
        return ApiRequest.post(ExportEndpoints.EXPORT_PATH, body);
    }

    private static String type(ApiResponse response) {
        try {
            return ((JsonString) ((JsonObject) Json.parse(response.body())).find("type").orElseThrow()).value();
        } catch (dev.clipsplatform.data.query.json.JsonParseException e) {
            throw new AssertionError(response.body(), e);
        }
    }

    /** 연결을 달라면 실패하는 DB. 거절 경로는 DB를 건드리지 않는다. */
    private static DataSource failingDataSource() {
        return (DataSource) Proxy.newProxyInstance(ExportRequestCheckTest.class.getClassLoader(),
                new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getConnection")) {
                        throw new SQLException("테스트: DB 없음");
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }
}
