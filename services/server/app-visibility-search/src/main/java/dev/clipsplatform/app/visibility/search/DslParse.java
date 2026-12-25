package dev.clipsplatform.app.visibility.search;

// POST /api/v1/query/parse — 필터 DSL → IR 필터 노드 (작업 FC1, spec/openapi/data-query.yaml parseQueryDsl).
// 알람 룰 화면처럼 IR을 저장하는 화면이 같은 문법을 따로 읽지 않게 server의 파서를 그대로 내준다.

import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.dsl.DslParser;
import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.IrWriter;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * DSL 해석 엔드포인트.
 *
 * <p>검색({@link SearchRequests})과 <b>같은 {@link DslParser} 인스턴스</b>를 쓴다 — 같은 필드 목록·같은 상한이라
 * 여기서 통과한 DSL은 검색에서도 통과하고 같은 IR이 된다(계약 "규칙" 1). 로그를 읽지 않으므로 실행 계층(테넌트 주입)을
 * 지나지 않는다. IR에는 테넌트가 없다(ADR-0002).
 *
 * <p>불변이고 {@link DslParser}가 스레드 안전하므로 이 클래스도 스레드 안전하다.
 */
final class DslParse {

    private static final Set<String> MEMBERS = Set.of("dsl");

    private final DslParser parser;

    DslParse(DslParser parser) {
        this.parser = parser;
    }

    /**
     * 본문 {@code {"dsl": "..."}}을 해석해 {@code {"filter": <IR 노드> | null, "bare_values": [...]}} 본문을 만든다.
     *
     * @param body 요청 본문
     * @return QueryParseResponse JSON 글
     * @throws QueryException 모양이 틀렸거나({@code common.bad-request}) DSL을 해석할 수 없다
     *     ({@code data.query.dsl-parse-error} 등 — 위치는 {@code errors[]})
     */
    String write(JsonObject body) throws QueryException {
        JsonRequests.allowOnly(body, "", MEMBERS);
        Json dsl = body.find("dsl").orElseThrow(() -> JsonRequests.badRequest("/dsl", "dsl이 없다"));
        DslParser.Parsed parsed = parser.parseDetailed(JsonRequests.string(dsl, "/dsl"));
        Optional<FilterNode> filter = parsed.filter();
        return JsonObject.builder()
                .put("filter", filter.<Json>map(IrWriter::write).orElseGet(Json::ofNull))
                .put("bare_values", bareValues(parsed.bareValues()))
                .build()
                .toJson();
    }

    /** 맨 값마다 어느 필드에서 찾았는지(data-query.yaml {@code BareValue}, spec/dsl/README.md §11.5). */
    private static JsonArray bareValues(List<DslParser.BareValue> values) {
        List<Json> items = new ArrayList<>(values.size());
        for (DslParser.BareValue value : values) {
            items.add(JsonObject.builder()
                    .put("value", value.value())
                    .put("shape", value.shape().wire())
                    .put("line", value.line())
                    .put("column", value.column())
                    .put("length", value.length())
                    .put("fields", JsonArray.of(value.fields().stream().map(Json::of).toList()))
                    .build());
        }
        return JsonArray.of(items);
    }
}
