package dev.clipsplatform.app.visibility.search;

// J42 검색 편의 API: 맨 값 검색 결과(IP·대역·도메인·사용자), /query/parse의 bare_values, 값 자동완성의 상한, 내보내기 크기 어림.
// 계약: spec/dsl/README.md §11, spec/openapi/data-query.yaml(suggestLogValues·estimateLogExport·QueryParseResponse.bare_values).

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryEngineRegistry;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.catalog.DisplayDictionaries;
import dev.clipsplatform.data.query.export.ExportJobHandler;
import dev.clipsplatform.data.query.export.ExportLimits;
import dev.clipsplatform.data.query.export.ExportStore;
import dev.clipsplatform.data.query.fields.FieldDefinition;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.ir.TimeRange;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import dev.clipsplatform.data.query.suggest.ValueSuggestions;
import dev.clipsplatform.platform.job.JobAuditSink;
import dev.clipsplatform.platform.job.JobService;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SearchConvenienceApiTest {

    private static final String SEARCH = "/api/v1/logs/search";
    private static final String PARSE = "/api/v1/query/parse";
    private static final String SUGGEST = "/api/v1/logs/suggest";

    private final QueryApi api = ApiFixture.api();
    private final OpenApiSchema spec = new OpenApiSchema();

    @TempDir
    Path dir;

    private static String search(String dsl) {
        return "{\"dsl\":" + Json.of(dsl).toJson()
                + ",\"time_range\":" + ApiFixture.dayRange() + "}";
    }

    @Test
    @DisplayName("맨 IP는 출발지·목적지 등에서 찾는다 — 필드를 적은 검색과 같은 행")
    void bareIpFindsSameRowsAsFielded() {
        JsonObject bare = ApiFixture.post(api, SEARCH, search("203.0.113.45"));
        JsonObject fielded = ApiFixture.post(api, SEARCH, search("src_ip = 203.0.113.45 OR dst_ip = 203.0.113.45"));
        assertEquals(2, JsonAt.size(bare, "/rows"), bare.toJson());
        assertEquals(JsonAt.fieldValues(fielded, "dst_port"), JsonAt.fieldValues(bare, "dst_port"));
        assertEquals(List.of(), spec.violations("SearchResponse", bare));
    }

    @Test
    @DisplayName("맨 대역은 그 대역 안의 IP를 찾는다(양끝 포함)")
    void bareCidr() {
        assertEquals(1, JsonAt.size(ApiFixture.post(api, SEARCH, search("198.51.100.0/24")), "/rows"));
        assertEquals(2, JsonAt.size(ApiFixture.post(api, SEARCH, search("203.0.113.45/32")), "/rows"));
        assertEquals(3, JsonAt.size(ApiFixture.post(api, SEARCH, search("0.0.0.0/0")), "/rows"),
                "다른 테넌트의 행은 나오지 않는다(ADR-0002)");
    }

    @Test
    @DisplayName("맨 낱말은 사용자 칸에서 찾고, 다른 조건과 AND로 묶인다")
    void bareWordIsUser() {
        assertEquals(2, JsonAt.size(ApiFixture.post(api, SEARCH, search("alice")), "/rows"));
        assertEquals(1, JsonAt.size(ApiFixture.post(api, SEARCH, search("alice AND action = deny")), "/rows"));
        assertEquals(0, JsonAt.size(ApiFixture.post(api, SEARCH, search(ApiFixture.INTRUDER)), "/rows"),
                "다른 테넌트의 사용자는 나오지 않는다");
    }

    @Test
    @DisplayName("맨 도메인은 호스트 이름(같음)과 URL(포함)에서 찾는다")
    void bareDomain() {
        QueryApi withHosts = apiWith(List.of(
                record("2026-11-30T10:00:00Z").string("category", "traffic").string("dst_hostname", "example.com").build(),
                record("2026-11-30T10:01:00Z").string("category", "threat").string("url", "http://example.com/login").build(),
                record("2026-11-30T10:02:00Z").string("category", "threat").string("url", "http://other.test/").build()));
        assertEquals(2, JsonAt.size(ApiFixture.post(withHosts, SEARCH, search("example.com")), "/rows"));
    }

    @Test
    @DisplayName("숫자만 넣으면 필드를 적으라고 거절한다(열 = 그 값)")
    void bareNumberRejected() {
        ApiResponse response = api.handle(ApiRequest.post(SEARCH, search("action = deny AND 445")));
        assertEquals(400, response.status());
        JsonObject problem = ApiFixture.parse(response.body());
        assertEquals("urn:problem:data.query.dsl-parse-error", JsonAt.text(problem, "/type"));
        assertEquals(19, JsonAt.number(problem, "/errors/0/column"));
        assertTrue(JsonAt.text(problem, "/errors/0/reason").contains("dst_port = 445"), response.body());
    }

    @Test
    @DisplayName("/query/parse가 맨 값마다 모양·자리·찾은 필드를 돌려준다(계약 모양)")
    void parseReturnsBareValues() {
        JsonObject response = ApiFixture.post(api, PARSE, "{\"dsl\":\"action = deny AND \\\"2001:db8::1\\\"\"}");
        assertEquals(List.of(), spec.violations("QueryParseResponse", response));
        assertEquals(1, JsonAt.size(response, "/bare_values"));
        assertEquals("ipv6", JsonAt.text(response, "/bare_values/0/shape"));
        assertEquals(19, JsonAt.number(response, "/bare_values/0/column"));
        assertEquals(13, JsonAt.number(response, "/bare_values/0/length"));
        assertEquals("src_ip", JsonAt.text(response, "/bare_values/0/fields/0"));
    }

    // --- 값 자동완성 --------------------------------------------------------------------------------------------

    private static String suggest(String field, String prefix, String extra) {
        return "{\"field\":\"" + field + "\",\"prefix\":\"" + prefix + "\",\"time_range\":" + ApiFixture.dayRange()
                + extra + "}";
    }

    @Test
    @DisplayName("값 후보는 건수 상위순이고 계약 모양이다")
    void suggestsTopValues() {
        JsonObject response = ApiFixture.post(api, SUGGEST, suggest("src_ip", "", ""));
        assertEquals(List.of(), spec.violations("ValueSuggestResponse", response));
        assertEquals("203.0.113.45", JsonAt.text(response, "/values/0/value"));
        assertEquals(2, JsonAt.number(response, "/values/0/count"));
        assertEquals("198.51.100.77", JsonAt.text(response, "/values/1/value"));
        assertTrue(JsonAt.bool(response, "/complete"));
        assertTrue(JsonAt.isNull(response, "/reason"));
    }

    @Test
    @DisplayName("문자열 필드는 prefix로 서버에서 거른다(대소문자 무시)")
    void suggestsByPrefix() {
        JsonObject response = ApiFixture.post(api, SUGGEST, suggest("action", "DE", ""));
        assertEquals(1, JsonAt.size(response, "/values"));
        assertEquals("deny", JsonAt.text(response, "/values/0/value"));
    }

    @Test
    @DisplayName("문자열이 아닌 필드는 상위 값을 센 뒤 글자로 거른다")
    void suggestsNonStringByText() {
        JsonObject response = ApiFixture.post(api, SUGGEST, suggest("dst_port", "44", ""));
        List<String> values = new ArrayList<>();
        for (int i = 0; i < JsonAt.size(response, "/values"); i++) {
            values.add(String.valueOf(JsonAt.number(response, "/values/" + i + "/value")));
        }
        assertEquals(List.of("443", "445"), values.stream().sorted().toList());
    }

    @Test
    @DisplayName("상한: limit은 20까지, 기간은 끝에서 24시간까지만 센다")
    void suggestCaps() {
        ApiResponse tooMany = api.handle(ApiRequest.post(SUGGEST, suggest("src_ip", "", ",\"limit\":21")));
        assertEquals(400, tooMany.status());

        String week = "{\"field\":\"src_ip\",\"time_range\":{\"from\":\"2026-11-24T00:00:00Z\",\"to\":\"2026-12-01T00:00:00Z\"}}";
        JsonObject response = ApiFixture.post(api, SUGGEST, week);
        assertEquals("2026-11-30T00:00:00Z", JsonAt.text(response, "/covered/from"));
        assertEquals("2026-12-01T00:00:00Z", JsonAt.text(response, "/covered/to"));
    }

    @Test
    @DisplayName("스캔 상한에 닿으면 오류가 아니라 complete: false, reason: scan_limit")
    void suggestScanLimitIsNotAnError() {
        QueryApi tight = ApiFixture.api(QueryLimits.defaults().withMaxScannedRows(1));
        ApiResponse response = tight.handle(ApiRequest.post(SUGGEST, suggest("src_ip", "", "")));
        assertEquals(200, response.status(), response.body());
        JsonObject body = ApiFixture.parse(response.body());
        assertFalse(JsonAt.bool(body, "/complete"));
        assertEquals("scan_limit", JsonAt.text(body, "/reason"));
        assertEquals(0, JsonAt.size(body, "/values"));
    }

    @Test
    @DisplayName("시간 상한에 닿으면 reason: timeout (2초보다 길게는 줄 수 없다)")
    void suggestTimeout() throws Exception {
        FieldRegistry fields = SchemaFieldRegistry.load();
        QueryEngineRegistry registry = new QueryEngineRegistry(List.of(
                new InMemoryQueryEngine(ApiFixture.PRIMARY_ENGINE, ApiFixture.records())));
        ValueSuggestions instant = new ValueSuggestions(registry, fields, QueryLimits.defaults(),
                DisplayDictionaries.load(), Duration.ofNanos(1));
        TimeRange day = TimeRange.of(Instant.parse(ApiFixture.DAY_FROM), Instant.parse(ApiFixture.DAY_TO));
        ValueSuggestions.Result result = instant.suggest(new ValueSuggestions.Request("src_ip", "", Optional.empty(),
                day, 10, Optional.empty()), new QueryCaller(0, Set.of(), "req-j42"));
        assertEquals(Optional.of(ValueSuggestions.Reason.TIMEOUT), result.reason());
    }

    @Test
    @DisplayName("집계할 수 없는 필드는 세지 않고 not_aggregatable")
    void suggestNotAggregatable() {
        Optional<FieldDefinition> field = SchemaFieldRegistry.load().all().stream()
                .filter(f -> !f.aggregatable() && f.name().matches("[a-z_]+")).findFirst();
        if (field.isEmpty()) {
            return; // 스키마에 그런 필드가 없으면 검사할 것이 없다(콘텐츠가 정한다).
        }
        JsonObject response = ApiFixture.post(api, SUGGEST, suggest(field.get().name(), "", ""));
        assertEquals("not_aggregatable", JsonAt.text(response, "/reason"), response.toJson());
    }

    // --- 내보내기 크기 어림 ------------------------------------------------------------------------------------

    @Test
    @DisplayName("크기 어림은 사전 검사와 같은 값 — 넘으면 exceeds_limit, 모르면 null")
    void exportEstimate() {
        String body = "{\"time_range\":{\"from\":\"2026-12-01T00:00:00Z\",\"to\":\"2026-12-02T00:00:00Z\"}}";
        ApiRequest request = ApiRequest.post(ExportEndpoints.ESTIMATE_PATH, body);
        QueryCaller caller = new QueryCaller(0, Set.of(), "req-j42");
        JsonObject big = ApiFixture.parse(endpoints(3 * ExportLimits.DEFAULT_MAX_BYTES).estimate(request, caller).body());
        assertEquals(List.of(), spec.violations("LogExportEstimate", big));
        assertTrue(JsonAt.bool(big, "/exceeds_limit"));
        assertEquals(3 * ExportLimits.DEFAULT_MAX_BYTES, JsonAt.number(big, "/estimated_bytes"));
        JsonObject unknown = ApiFixture.parse(endpoints(-1).estimate(request, caller).body());
        assertTrue(JsonAt.isNull(unknown, "/estimated_bytes"));
        assertFalse(JsonAt.bool(unknown, "/exceeds_limit"));
        assertEquals(List.of(), spec.violations("LogExportEstimate", unknown));
    }

    private ExportEndpoints endpoints(long estimate) {
        ExportJobHandler.RetentionWindow unknown = tenant -> Long.MIN_VALUE;
        return new ExportEndpoints(new JobService(failingDataSource(), JobAuditSink.none()), new ExportStore(dir),
                ExportLimits.defaults(), (request, caller) -> estimate, unknown);
    }

    /** 어림은 작업을 만들지 않는다 — DB를 건드리면 실패한다. */
    private static DataSource failingDataSource() {
        return (DataSource) Proxy.newProxyInstance(SearchConvenienceApiTest.class.getClassLoader(),
                new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                    throw new SQLException("테스트: 어림은 DB를 쓰지 않는다");
                });
    }

    private static MemoryRecord.Builder record(String at) {
        return MemoryRecord.builder(ApiFixture.TENANT, 1, Instant.parse(at));
    }

    private static QueryApi apiWith(List<MemoryRecord> records) {
        QueryEngineRegistry registry = new QueryEngineRegistry(List.of(
                new InMemoryQueryEngine(ApiFixture.PRIMARY_ENGINE, records)));
        FieldRegistry fields = SchemaFieldRegistry.load();
        return new QueryApi(new QueryExecutor(registry, fields, QueryLimits.defaults()), fields,
                RequestIdentity.development());
    }
}
