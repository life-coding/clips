package dev.clipsplatform.app.visibility.search;

// 통계 요청 본문 → 집계 IR. 출처: spec/openapi/data-query.yaml의 StatsRequest
// (StatsRequestIr | StatsRequestDsl).

import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.dsl.DslParser;
import dev.clipsplatform.data.query.ir.Aggregation;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.TimeRange;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import java.util.Optional;
import java.util.Set;

/**
 * 통계 요청을 읽는다.
 *
 * <p>검색과 같은 두 형식 규칙이지만 <b>가르는 기준이 다르다.</b> DSL 형식에서 {@code dsl}이
 * 선택이므로(조건 없는 통계가 흔하다) {@code ir}과 {@code aggregation} 중 어느 것이 왔는지로 가린다
 * (spec/openapi/data-query.yaml {@code StatsRequestDsl}).
 *
 * <p>불변이고 {@link DslParser}가 스레드 안전하므로 이 클래스도 스레드 안전하다.
 */
final class StatsRequests {

    private static final Set<String> IR_MEMBERS = Set.of("ir", "engine");
    private static final Set<String> DSL_MEMBERS = Set.of("dsl", "time_range", "aggregation", "engine");

    private final DslParser dslParser;

    StatsRequests(DslParser dslParser) {
        this.dslParser = dslParser;
    }

    /**
     * 본문을 집계 질의로 바꾼다.
     *
     * @param body 요청 본문
     * @return 질의와 요청된 엔진 이름
     * @throws QueryException 모양이 명세와 다르거나 DSL을 해석할 수 없다
     */
    ParsedStats read(JsonObject body) throws QueryException {
        boolean hasIr = body.has("ir");
        boolean hasAggregation = body.has("aggregation");
        if (hasIr && hasAggregation) {
            throw JsonRequests.badRequest("", "ir과 aggregation 중 하나만 보낸다");
        }
        if (hasIr) {
            JsonRequests.allowOnly(body, "", IR_MEMBERS);
            return new ParsedStats(IrReader.readAggregationQuery(body.members().get("ir"), "/ir"),
                    EngineNames.read(body, ""));
        }
        if (hasAggregation) {
            return readDsl(body);
        }
        throw JsonRequests.badRequest("", "ir 또는 aggregation이 있어야 한다");
    }

    /** 조건은 검색과 같은 DSL이고, 집계는 화면의 선택 위젯이므로 IR 노드로 온다. */
    private ParsedStats readDsl(JsonObject body) throws QueryException {
        JsonRequests.allowOnly(body, "", DSL_MEMBERS);
        Json timeRangeValue = body.find("time_range").orElseThrow(() -> JsonRequests.at(
                ProblemTypes.TIME_RANGE_REQUIRED, "/time_range", "time_range가 없다"));
        TimeRange timeRange = IrReader.readTimeRange(timeRangeValue, "/time_range");
        Aggregation aggregation = IrReader.readAggregation(body.members().get("aggregation"),
                "/aggregation");
        // dsl은 선택이다. 없으면 조건 없음이고, 시간 범위만으로 집계한다.
        Optional<FilterNode> filter = body.has("dsl")
                ? dslParser.parse(JsonRequests.string(body.members().get("dsl"), "/dsl"))
                : Optional.empty();
        AggregationQuery query = new AggregationQuery(Optional.empty(), timeRange, filter, aggregation);
        return new ParsedStats(query, EngineNames.read(body, ""));
    }

    /**
     * 읽어낸 집계 질의.
     *
     * @param query 검증을 통과한 집계 IR
     * @param engine 요청이 고른 엔진. 비어 있으면 서버가 기본 엔진을 쓴다
     */
    record ParsedStats(AggregationQuery query, Optional<String> engine) {
    }
}
