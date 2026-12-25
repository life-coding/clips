package dev.clipsplatform.app.visibility.search;

// POST /api/v1/logs/suggest — 검색창 값 자동완성 (작업 J42, spec/openapi/data-query.yaml suggestLogValues).
// 세는 일은 data-query ValueSuggestions가 하고, 여기서는 요청 모양 검사와 응답 JSON만 한다.

import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.dsl.DslParser;
import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.IrWriter;
import dev.clipsplatform.data.query.ir.TimeRange;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.suggest.ValueSuggestions;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 값 자동완성 엔드포인트. 불변이고 구성요소가 스레드 안전하므로 스레드 안전하다.
 */
final class SuggestEndpoint {

    static final String PATH = "/api/v1/logs/suggest";

    private static final Set<String> MEMBERS = Set.of("field", "prefix", "dsl", "time_range", "limit", "engine");

    /** data-query.yaml {@code SearchRequestDsl.dsl.maxLength}와 같다. 파서도 보지만 본문 단계에서 먼저 막는다. */
    private static final int MAX_DSL_LENGTH = 8192;

    /** common.yaml {@code FieldName.maxLength}. */
    private static final int MAX_FIELD_LENGTH = 128;

    private final DslParser parser;
    private final ValueSuggestions suggestions;

    SuggestEndpoint(DslParser parser, ValueSuggestions suggestions) {
        this.parser = parser;
        this.suggestions = suggestions;
    }

    /**
     * @return {@code ValueSuggestResponse}. 상한에 닿아도 200이다(계약)
     * @throws QueryException 본문 모양이 틀렸다, 모르는 필드, DSL 오류, 엔진 없음
     */
    ApiResponse handle(ApiRequest request, QueryCaller caller) throws QueryException {
        JsonObject body = JsonRequests.body(request.body());
        JsonRequests.allowOnly(body, "", MEMBERS);
        String field = JsonRequests.string(JsonRequests.require(body, "field", ""), "/field");
        if (field.isEmpty() || field.length() > MAX_FIELD_LENGTH) {
            throw JsonRequests.badRequest("/field", "필드 이름은 1~" + MAX_FIELD_LENGTH + "자다");
        }
        String prefix = JsonRequests.optionalString(body, "prefix", "").orElse("");
        if (prefix.length() > ValueSuggestions.MAX_PREFIX_LENGTH) {
            throw JsonRequests.badRequest("/prefix", "prefix는 " + ValueSuggestions.MAX_PREFIX_LENGTH + "자 이하다");
        }
        String dsl = JsonRequests.optionalString(body, "dsl", "").orElse("");
        if (dsl.length() > MAX_DSL_LENGTH) {
            throw JsonRequests.badRequest("/dsl", "dsl은 " + MAX_DSL_LENGTH + "자 이하다");
        }
        Json timeRangeValue = body.find("time_range").orElseThrow(() -> JsonRequests.at(
                ProblemTypes.TIME_RANGE_REQUIRED, "/time_range", "time_range가 없다"));
        TimeRange timeRange = IrReader.readTimeRange(timeRangeValue, "/time_range");
        int limit = JsonRequests.optionalInt(body, "limit", "", 1, ValueSuggestions.MAX_LIMIT)
                .orElse(ValueSuggestions.DEFAULT_LIMIT);
        Optional<FilterNode> filter = parser.parse(dsl);
        ValueSuggestions.Result result = suggestions.suggest(new ValueSuggestions.Request(field, prefix, filter,
                timeRange, limit, EngineNames.read(body, "")), caller);
        return ApiResponse.json(write(result), caller.requestId());
    }

    private static String write(ValueSuggestions.Result result) {
        List<Json> values = new ArrayList<>(result.values().size());
        for (ValueSuggestions.Suggestion suggestion : result.values()) {
            JsonObject.Builder item = JsonObject.builder()
                    .put("value", value(suggestion.value()))
                    .put("count", suggestion.count());
            suggestion.label().ifPresent(label -> item.put("label", label));
            values.add(item.build());
        }
        return JsonObject.builder()
                .put("field", result.field())
                .put("values", JsonArray.of(values))
                .put("complete", result.complete())
                .put("reason", result.reason().<Json>map(r -> Json.of(r.wire())).orElseGet(Json::ofNull))
                .put("covered", IrWriter.write(result.covered()))
                .put("from_rollup", result.fromRollup())
                .build()
                .toJson();
    }

    /** 엔진 값 → JSON. 수·참거짓은 그대로, 그 밖(IP 등)은 글로 — DSL에 넣을 표기다. */
    private static Json value(Object value) {
        if (value instanceof Long || value instanceof Integer || value instanceof Short) {
            return Json.of(((Number) value).longValue());
        }
        if (value instanceof Double || value instanceof Float) {
            return Json.of(((Number) value).doubleValue());
        }
        if (value instanceof Boolean bool) {
            return Json.of(bool);
        }
        return Json.of(String.valueOf(value));
    }
}
