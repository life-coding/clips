package dev.clipsplatform.app.visibility.search;

// 검색 요청 본문 → 검색 IR. 출처: spec/openapi/data-query.yaml의 SearchRequest
// (SearchRequestIr | SearchRequestDsl).

import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.dsl.DslParser;
import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.IrSchema;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.ir.SortKey;
import dev.clipsplatform.data.query.ir.SortOrder;
import dev.clipsplatform.data.query.ir.TimeRange;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 검색 요청을 읽는다.
 *
 * <p>요청은 <b>두 형식 중 하나</b>다: IR을 그대로 보내거나(콘솔의 예제 질의, bench), 검색창에 입력한
 * DSL을 보내거나. 섞어 보내면 거절한다(spec/openapi/data-query.yaml {@code SearchRequest}).
 *
 * <p>불변이고 {@link DslParser}가 스레드 안전하므로 이 클래스도 스레드 안전하다.
 */
final class SearchRequests {

    private static final Set<String> IR_MEMBERS = Set.of("ir", "engine");
    private static final Set<String> DSL_MEMBERS =
            Set.of("dsl", "time_range", "sort", "limit", "cursor", "fields", "engine");

    private final DslParser dslParser;

    SearchRequests(DslParser dslParser) {
        this.dslParser = dslParser;
    }

    /**
     * 본문을 검색 질의로 바꾼다.
     *
     * @param body 요청 본문
     * @return 질의와 요청된 엔진 이름
     * @throws QueryException 모양이 명세와 다르거나 DSL을 해석할 수 없다
     */
    ParsedSearch read(JsonObject body) throws QueryException {
        boolean hasIr = body.has("ir");
        boolean hasDsl = body.has("dsl");
        if (hasIr && hasDsl) {
            throw JsonRequests.badRequest("", "ir과 dsl 중 하나만 보낸다");
        }
        if (hasIr) {
            JsonRequests.allowOnly(body, "", IR_MEMBERS);
            return new ParsedSearch(IrReader.readSearchQuery(body.members().get("ir"), "/ir"),
                    EngineNames.read(body, ""));
        }
        if (hasDsl) {
            return readDsl(body);
        }
        throw JsonRequests.badRequest("", "ir 또는 dsl이 있어야 한다");
    }

    /**
     * DSL 형식. {@code dsl}은 필터 조건만 담고, 시간 범위·정렬·페이징·투영은 바깥 필드로 온다
     * (spec/openapi/data-query.yaml {@code SearchRequestDsl}).
     */
    private ParsedSearch readDsl(JsonObject body) throws QueryException {
        JsonRequests.allowOnly(body, "", DSL_MEMBERS);
        String dsl = JsonRequests.string(body.members().get("dsl"), "/dsl");
        // 시간 범위는 생략할 수 없다 (docs/architecture.md §5.2). 없음과 모양이 틀림을 구분해 알린다.
        Json timeRangeValue = body.find("time_range").orElseThrow(() -> JsonRequests.at(
                ProblemTypes.TIME_RANGE_REQUIRED, "/time_range", "time_range가 없다"));
        TimeRange timeRange = IrReader.readTimeRange(timeRangeValue, "/time_range");
        Optional<FilterNode> filter = dslParser.parse(dsl);
        List<SortKey> sort = readSort(body);
        Optional<Integer> limit = JsonRequests.optionalInt(body, "limit", "", IrSchema.LIMIT_MIN,
                IrSchema.LIMIT_MAX);
        Optional<String> cursor = readCursor(body);
        List<String> fields = body.has("fields")
                ? JsonRequests.strings(body.members().get("fields"), "/fields", 1, IrSchema.FIELDS_MAX_ITEMS)
                : List.of();
        SearchQuery query = new SearchQuery(Optional.empty(), timeRange, filter, sort, cursor, limit, fields);
        return new ParsedSearch(query, EngineNames.read(body, ""));
    }

    private static Optional<String> readCursor(JsonObject body) throws QueryException {
        Optional<String> cursor = JsonRequests.optionalString(body, "cursor", "");
        if (cursor.isPresent() && cursor.get().length() > IrSchema.CURSOR_MAX_LENGTH) {
            // 커서는 엔진이 만든 불투명 문자열이다. 상한을 넘은 것은 우리가 만든 값이 아니다.
            throw JsonRequests.at(ProblemTypes.INVALID_CURSOR, "/cursor",
                    "커서가 너무 길다. 상한은 " + IrSchema.CURSOR_MAX_LENGTH + "자다");
        }
        return cursor;
    }

    /** 생략하면 빈 목록이고, 그때는 IR의 기본값({@code event_time} 내림차순)이 쓰인다. */
    private static List<SortKey> readSort(JsonObject body) throws QueryException {
        if (!body.has("sort")) {
            return List.of();
        }
        JsonArray array = JsonRequests.array(body.members().get("sort"), "/sort", 1,
                IrSchema.SORT_MAX_ITEMS);
        List<SortKey> keys = new ArrayList<>(array.size());
        for (int i = 0; i < array.size(); i++) {
            keys.add(readSortKey(array.get(i), "/sort/" + i));
        }
        return keys;
    }

    private static SortKey readSortKey(Json value, String pointer) throws QueryException {
        if (!(value instanceof JsonObject node)) {
            throw JsonRequests.badRequest(pointer, "객체가 와야 한다");
        }
        JsonRequests.allowOnly(node, pointer, Set.of("field", "order"));
        String field = JsonRequests.string(JsonRequests.require(node, "field", pointer),
                pointer + "/field");
        Optional<String> order = JsonRequests.optionalString(node, "order", pointer);
        if (order.isEmpty()) {
            return new SortKey(field, SortOrder.DEFAULT);
        }
        return new SortKey(field, switch (order.get()) {
            case "asc" -> SortOrder.ASC;
            case "desc" -> SortOrder.DESC;
            default -> throw JsonRequests.badRequest(pointer + "/order", "정렬 순서는 asc 또는 desc다");
        });
    }

    /**
     * 읽어낸 검색 질의.
     *
     * @param query 검증을 통과한 검색 IR
     * @param engine 요청이 고른 엔진. 비어 있으면 서버가 기본 엔진을 쓴다
     */
    record ParsedSearch(SearchQuery query, Optional<String> engine) {
    }
}
