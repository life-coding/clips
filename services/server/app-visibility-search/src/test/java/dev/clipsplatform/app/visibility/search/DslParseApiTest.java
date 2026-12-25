package dev.clipsplatform.app.visibility.search;

// POST /api/v1/query/parse가 spec/openapi/data-query.yaml(parseQueryDsl, 작업 FC1)대로 동작하는지 본다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.JsonObject;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class DslParseApiTest {

    private static final String PATH = "/api/v1/query/parse";

    private final QueryApi api = ApiFixture.api();
    private final OpenApiSchema spec = new OpenApiSchema();

    @Test
    @DisplayName("DSL을 IR 필터 노드로 바꾼다 — 검색에 그 IR을 보내면 DSL 검색과 같은 행이 나온다")
    void parsesToIrUsableBySearch() {
        JsonObject response = ApiFixture.post(api, PATH, "{\"dsl\":\"action = deny\"}");
        assertEquals("{\"filter\":{\"op\":\"eq\",\"field\":\"action\",\"value\":{\"type\":\"string\",\"value\":\"deny\"}},"
                + "\"bare_values\":[]}",
                response.toJson());
        assertEquals(List.of(), spec.violations("QueryParseResponse", response));

        String ir = "{\"version\":\"v0\",\"time_range\":" + ApiFixture.dayRange() + ",\"filter\":"
                + JsonAt.at(response, "/filter").toJson() + "}";
        JsonObject byIr = ApiFixture.post(api, "/api/v1/logs/search", "{\"ir\":" + ir + "}");
        JsonObject byDsl = ApiFixture.post(api, "/api/v1/logs/search",
                "{\"dsl\":\"action = deny\",\"time_range\":" + ApiFixture.dayRange() + "}");
        assertEquals(JsonAt.fieldValues(byDsl, "action"), JsonAt.fieldValues(byIr, "action"));
    }

    @Test
    @DisplayName("빈 DSL(공백만 포함)은 조건 없음이라 filter: null이다")
    void emptyIsNull() {
        JsonObject response = ApiFixture.post(api, PATH, "{\"dsl\":\"   \"}");
        assertTrue(JsonAt.isNull(response, "/filter"), response.toJson());
        assertEquals(List.of(), spec.violations("QueryParseResponse", response));
    }

    @Test
    @DisplayName("파싱 오류는 검색과 같은 문제 유형이고 열 번호를 담는다")
    void parseErrorCarriesColumn() {
        ApiResponse response = api.handle(ApiRequest.post(PATH, "{\"dsl\":\"action = deny AND\"}"));
        assertEquals(400, response.status());
        JsonObject problem = ApiFixture.parse(response.body());
        assertEquals("urn:problem:data.query.dsl-parse-error", JsonAt.text(problem, "/type"));
        assertTrue(JsonAt.number(problem, "/errors/0/column") > 0, response.body());
    }

    @Test
    @DisplayName("모르는 필드는 unknown-field다 — 검색과 같은 필드 목록을 쓴다")
    void unknownField() {
        ApiResponse response = api.handle(ApiRequest.post(PATH, "{\"dsl\":\"no_such_field = x\"}"));
        assertEquals(400, response.status());
        assertEquals("urn:problem:data.query.unknown-field", JsonAt.text(ApiFixture.parse(response.body()), "/type"));
    }

    @Test
    @DisplayName("dsl이 없거나 다른 칸(time_range 등)이 있으면 bad-request다")
    void shapeRejected() {
        for (String body : List.of("{}", "{\"dsl\":1}", "{\"dsl\":\"\",\"time_range\":" + ApiFixture.dayRange() + "}")) {
            ApiResponse response = api.handle(ApiRequest.post(PATH, body));
            assertEquals(400, response.status(), body);
            assertEquals("urn:problem:common.bad-request", JsonAt.text(ApiFixture.parse(response.body()), "/type"), body);
        }
    }

    @Test
    @DisplayName("GET은 그런 엔드포인트가 없다(404)")
    void getIsNotFound() {
        assertEquals(404, api.handle(ApiRequest.get(PATH, java.util.Map.of())).status());
    }
}
