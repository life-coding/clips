package dev.clipsplatform.data.query.content;

// 콘텐츠 화면 펼치기(H14). 규칙: spec/content/README.md §4.1·§4.2·§4.5·§4.7, 계약: spec/openapi/content.yaml.
// 실제 콘텐츠 팩(A13 생성물)으로 "펼친 질의가 모두 유효한 IR이다"를 보고, 경우별 규칙은 작은 팩으로 본다.
// 장비 유형 이름·코드를 테스트에 적지 않고 사전에서 찾는다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.Capabilities;
import dev.clipsplatform.data.query.source.AttackSource;
import dev.clipsplatform.data.query.source.EntitySource;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.QueryValidator;
import dev.clipsplatform.data.query.catalog.DisplayDictionaries;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.data.query.json.JsonWriter;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ContentBoardsTest {

    private static final long TENANT = 0;
    private static final String RANGE = "{\"from\":\"2026-12-08T00:00:00Z\",\"to\":\"2026-12-09T00:00:00Z\"}";

    private final DisplayDictionaries dictionaries = DisplayDictionaries.load();
    private final FieldRegistry fields = SchemaFieldRegistry.load();
    private final Capabilities capabilities = new InMemoryQueryEngine(List.of()).capabilities();

    private ContentBoards real(Optional<Set<String>> stored, RegisteredDeviceTypes registered) {
        return new ContentBoards(ContentPack.load(), dictionaries, fields, capabilities, stored, registered);
    }

    @Test
    @DisplayName("FX12: 기간 알람 요약 원천은 kind·query·compare로 펼친다(content.yaml AlertSummaryWidgetSource) — 기간·유형은 화면이 더한다")
    void alertSummaryExpands() {
        JsonObject board = real(Optional.empty(), RegisteredDeviceTypes.UNKNOWN).board("report.summary", TENANT).orElseThrow();
        JsonObject widgets = (JsonObject) board.find("widgets").orElseThrow();
        JsonObject source = (JsonObject) ((JsonObject) widgets.find("report.alerts_raised").orElseThrow()).find("source")
                .orElseThrow();
        assertEquals("{\"kind\":\"alert_summary\",\"query\":{},\"compare\":\"previous_period\"}", write(source));
    }

    @Test
    @DisplayName("실제 콘텐츠 팩: 모든 화면이 펼쳐지고, 펼친 질의 틀에 기간만 더하면 유효한 IR이다")
    void realPackExpandsToValidIr() throws Exception {
        ContentBoards boards = real(Optional.empty(), RegisteredDeviceTypes.UNKNOWN);
        QueryValidator validator = new QueryValidator(fields, QueryLimits.defaults());
        JsonObject list = boards.list(Optional.empty(), TENANT);
        List<Json> items = ((JsonArray) list.find("items").orElseThrow()).items();
        assertEquals(ContentPack.load().boards().size(), items.size());
        int widgets = 0;
        int attackWidgets = 0;
        for (Json item : items) {
            String id = text(item, "id");
            JsonObject board = boards.board(id, TENANT).orElseThrow();
            // 상수는 질의·그리는 법·드릴다운에서 모두 풀린다. interaction의 타일 conditions만 const_ref를 이름으로 남긴다(content.yaml —
            // 주소 f=@<상수>의 이름). 그 conditions도 풀린 filter를 함께 든다.
            assertFalse(write(withoutInteractions(board)).contains("const_ref"), id + ": 상수가 남았다");
            for (Json widgetJson : ((JsonObject) board.find("widgets").orElseThrow()).members().values()) {
                JsonObject source = (JsonObject) ((JsonObject) widgetJson).find("source").orElseThrow();
                String kind = text(source, "kind");
                if (kind.equals("device_status") || kind.equals("alerts") || kind.equals("device_outages")
                        || kind.equals("alert_summary")) {
                    // IR이 아닌 원천(§4.13 장비 상태, §4.35 알람 목록, H39 장비 끊긴 시간, §4.36 기간 알람 요약)은 IR로 검증하지 않는다.
                    continue;
                }
                JsonObject request = (JsonObject) source.find("request").orElseThrow();
                assertFalse(request.has("time_range"), "기간은 화면이 더한다");
                if (request.has("source")) {
                    // S8·S12 원천(attacks·entities): 기준 구현은 원천을 한다(H15·H18) — 그 원천의 이름 공간으로 검증된다.
                    attackWidgets++;
                }
                JsonObject withRange = with(request, "time_range", Json.parse(RANGE));
                if (kind.equals("stats")) {
                    AggregationQuery query = IrReader.readAggregationQuery(withRange, "/ir");
                    validator.validate(query, capabilities, 100_000);
                } else {
                    SearchQuery query = IrReader.readSearchQuery(withRange, "/ir");
                    validator.validate(query, capabilities);
                }
                widgets++;
            }
        }
        assertTrue(widgets >= 20, "위젯이 대부분 펼쳐져야 한다: " + widgets);
        assertTrue(attackWidgets >= 1, "실제 팩에 원천 attacks 위젯이 있다(A16)");
    }

    @Test
    @DisplayName("목록 정렬: 구역(dashboard → monitor → analysis → report) → order → id, 메뉴 없는 화면은 맨 뒤")
    void listOrderAndMenuFilter() {
        ContentBoards boards = new ContentBoards(ContentPack.of(smallPack()), dictionaries, fields, capabilities,
                Optional.empty(), RegisteredDeviceTypes.UNKNOWN);
        List<String> ids = ids(boards.list(Optional.empty(), TENANT));
        assertEquals(List.of("dash.main", "mon.a", "mon.b", "attack.detail", "only.drill"), ids);
        assertEquals(List.of("mon.a", "mon.b"), ids(boards.list(Optional.of("monitor"), TENANT)));
        assertEquals(List.of(), ids(boards.list(Optional.of("report"), TENANT)));
        // 메뉴 label이 없으면 title.
        JsonObject first = (JsonObject) ((JsonArray) boards.list(Optional.of("monitor"), TENANT).find("items")
                .orElseThrow()).get(0);
        assertEquals("A", text(first.find("menu").orElseThrow(), "label"));
    }

    @Test
    @DisplayName("§4.2 조립 순서: 화면 장비 유형(in int64) → 화면 조건 → 위젯 scope → 위젯 조건, 상수는 IR 노드로")
    void assemblyOrder() {
        ContentBoards boards = new ContentBoards(ContentPack.of(smallPack()), dictionaries, fields, capabilities,
                Optional.empty(), RegisteredDeviceTypes.UNKNOWN);
        JsonObject widget = widget(boards.board("mon.a", TENANT).orElseThrow(), "w.trend");
        JsonObject filter = (JsonObject) at(widget, "source", "request", "filter");
        assertEquals("and", text(filter, "op"));
        List<Json> nodes = ((JsonArray) filter.find("nodes").orElseThrow()).items();
        assertEquals(4, nodes.size());
        assertEquals("in", text(nodes.get(0), "op"));
        assertEquals("device_type", text(nodes.get(0), "field"));
        Json firstValue = ((JsonArray) ((JsonObject) nodes.get(0)).find("values").orElseThrow()).get(0);
        assertEquals("int64", text(firstValue, "type"));
        assertEquals(deviceTypeCode(firstTypeName()), ((JsonNumber) ((JsonObject) firstValue).find("value")
                .orElseThrow()).longValue());
        assertEquals("exists", text(nodes.get(1), "op"), "화면 조건");
        assertEquals("category", text(nodes.get(2), "field"), "위젯 scope");
        assertEquals("severity", text(nodes.get(3), "field"), "위젯 조건의 상수가 풀렸다");
        // 조건 하나면 and 없이 그 노드, 없으면 filter가 없다.
        JsonObject onlyScope = widget(boards.board("dash.main", TENANT).orElseThrow(), "w.count");
        assertEquals("eq", text(at(onlyScope, "source", "request", "filter"), "op"));
        JsonObject noFilter = widget(boards.board("only.drill", TENANT).orElseThrow(), "w.feed");
        assertFalse(((JsonObject) at(noFilter, "source", "request")).has("filter"));
        // 드릴다운 조건도 상수를 푼다. 기본값을 채운다.
        JsonObject drilldown = (JsonObject) widget.find("drilldown").orElseThrow();
        assertEquals("severity", text(drilldown.find("filter").orElseThrow(), "field"));
        assertEquals("board", text(drilldown, "time"));
        assertEquals(0, ((JsonArray) drilldown.find("pass").orElseThrow()).size());
    }

    @Test
    @DisplayName("새로고침: 자리 값 → 위젯 값 → 화면 값 (§4.7), 같은 위젯 두 자리여도 widgets에는 한 번")
    void refreshAndDedup() {
        ContentBoards boards = new ContentBoards(ContentPack.of(smallPack()), dictionaries, fields, capabilities,
                Optional.empty(), RegisteredDeviceTypes.UNKNOWN);
        JsonObject board = boards.board("mon.a", TENANT).orElseThrow();
        List<Json> items = ((JsonArray) at(board, "layout", "items")).items();
        assertEquals(List.of(5L, 30L, 60L), List.of(number(items.get(0), "refresh_s"), number(items.get(1), "refresh_s"),
                number(items.get(2), "refresh_s")));
        assertEquals(2, ((JsonObject) board.find("widgets").orElseThrow()).members().size());
    }

    @Test
    @DisplayName("SC-D4: 그 유형의 등록 장비가 없으면 enabled false, 대장을 모르면 늘 enabled")
    void enabledFollowsRegistry() {
        long code = deviceTypeCode(firstTypeName());
        ContentPack pack = ContentPack.of(smallPack());
        ContentBoards none = new ContentBoards(pack, dictionaries, fields, capabilities, Optional.empty(),
                tenant -> Optional.of(Set.of()));
        JsonObject disabled = none.board("mon.a", TENANT).orElseThrow();
        assertFalse(((JsonBool) disabled.find("enabled").orElseThrow()).value());
        assertEquals("no_registered_device", text(disabled, "disabled_reason"));
        assertTrue(((JsonBool) none.board("dash.main", TENANT).orElseThrow().find("enabled").orElseThrow()).value(),
                "장비 유형이 없는 화면은 늘 enabled");
        ContentBoards some = new ContentBoards(pack, dictionaries, fields, capabilities, Optional.empty(),
                tenant -> Optional.of(Set.of(code)));
        assertTrue(((JsonBool) some.board("mon.a", TENANT).orElseThrow().find("enabled").orElseThrow()).value());
        ContentBoards unknown = new ContentBoards(pack, dictionaries, fields, capabilities, Optional.empty(),
                RegisteredDeviceTypes.UNKNOWN);
        assertTrue(((JsonBool) unknown.board("mon.a", TENANT).orElseThrow().find("enabled").orElseThrow()).value());
    }

    @Test
    @DisplayName("§4.5 사용 가능 여부: 엔진이 못 하는 IR 지표·저장하지 않는 카테고리 = capability_missing, 없는 필드 = field_missing")
    void availability() {
        ContentPack pack = ContentPack.of(smallPack());
        Capabilities withoutS7 = new Capabilities(capabilities.filterOps(), capabilities.aggregationKinds(),
                Set.of("count", "distinct_count", "sum"), capabilities.intervals(), capabilities.maxGroupByFields(),
                capabilities.maxSortKeys(), true, true, true, false, true, true);
        ContentBoards boards = new ContentBoards(pack, dictionaries, fields, withoutS7, Optional.of(Set.of("traffic")),
                RegisteredDeviceTypes.UNKNOWN);
        JsonObject board = boards.board("only.drill", TENANT).orElseThrow();
        JsonObject timeline = widget(board, "w.timeline");
        assertEquals("unavailable", text(timeline.find("availability").orElseThrow(), "state"));
        List<String> codes = reasonCodes(timeline);
        assertEquals(List.of("capability_missing", "capability_missing", "field_missing"), codes,
                "max 지표, store.category.metrics, 없는 필드");
        assertEquals("available", text(widget(board, "w.feed").find("availability").orElseThrow(), "state"));

        // 엔진이 지표를 하고 저장 카테고리를 모르면 필드만 남는다.
        ContentBoards full = new ContentBoards(pack, dictionaries, fields, capabilities, Optional.empty(),
                RegisteredDeviceTypes.UNKNOWN);
        assertEquals(List.of("field_missing"), reasonCodes(widget(full.board("only.drill", TENANT).orElseThrow(),
                "w.timeline")));
    }

    @Test
    @DisplayName("실제 팩: store.category.<c>를 요구하는 위젯은 그 카테고리를 저장하지 않는 엔진에서 '데이터 없음'이다")
    void realPackStoreRequirements() {
        Set<String> stored = Set.of("traffic", "threat", "ddos");
        ContentBoards boards = real(Optional.of(stored), RegisteredDeviceTypes.UNKNOWN);
        int checked = 0;
        for (String boardId : ContentPack.load().boards().keySet()) {
            for (Json json : ((JsonObject) boards.board(boardId, TENANT).orElseThrow().find("widgets").orElseThrow())
                    .members().values()) {
                JsonObject widget = (JsonObject) json;
                JsonObject original = ContentPack.load().widgets().get(text(widget, "id"));
                boolean needsMissing = original.find("requires").map(r -> ((JsonArray) r).items().stream()
                        .map(v -> ((JsonString) v).value())
                        .anyMatch(v -> v.startsWith("store.category.")
                                && !stored.contains(v.substring("store.category.".length())))).orElse(false);
                if (needsMissing) {
                    checked++;
                    assertEquals("unavailable", text(widget.find("availability").orElseThrow(), "state"));
                    assertTrue(reasonCodes(widget).contains("capability_missing"));
                }
            }
        }
        assertTrue(checked > 0, "카운터 위젯(store.category.metrics)이 콘텐츠에 있어야 한다");
        // 저장 카테고리를 모르면 막지 않는다.
        ContentBoards unknown = real(Optional.empty(), RegisteredDeviceTypes.UNKNOWN);
        for (Json json : ((JsonObject) unknown.board("monitor.overview", TENANT).orElseThrow().find("widgets")
                .orElseThrow()).members().values()) {
            assertFalse(reasonCodes((JsonObject) json).contains("field_missing"), text(json, "id"));
        }
    }

    @Test
    @DisplayName("S8 §4.10: 자리마다 param_fields = 인자 fields 중 위젯 범위에서 쓸 수 있는 것, ignore_params면 빈 목록")
    void paramFields() {
        ContentBoards boards = new ContentBoards(ContentPack.of(smallPack()), dictionaries, fields, capabilities,
                Optional.empty(), RegisteredDeviceTypes.UNKNOWN);
        List<Json> items = ((JsonArray) at(boards.board("only.drill", TENANT).orElseThrow(), "layout", "items")).items();
        // w.feed(범위 없음): src_ip·dst_ip는 공통 필드라 둘 다. w.timeline: ignore_params라 빈 목록.
        assertEquals(List.of("src_ip", "dst_ip"), names(at(items.get(0), "param_fields", "ip")));
        assertEquals(List.of(), names(at(items.get(1), "param_fields", "ip")));
        // 인자가 없는 화면에는 param_fields가 없다.
        List<Json> noParams = ((JsonArray) at(boards.board("mon.a", TENANT).orElseThrow(), "layout", "items")).items();
        assertFalse(((JsonObject) noParams.get(0)).has("param_fields"));
        // 실제 팩: 카테고리 필드는 그 카테고리 위젯에만 적용된다.
        ContentBoards real = real(Optional.empty(), RegisteredDeviceTypes.UNKNOWN);
        for (String boardId : ContentPack.load().boards().keySet()) {
            JsonObject board = real.board(boardId, TENANT).orElseThrow();
            for (Json item : ((JsonArray) at(board, "layout", "items")).items()) {
                ((JsonObject) item).find("param_fields").ifPresent(map -> {
                    for (Json applied : ((JsonObject) map).members().values()) {
                        for (Json field : ((JsonArray) applied).items()) {
                            String name = ((JsonString) field).value();
                            assertTrue(fields.find(name).isPresent() || AttackSource.REGISTRY.find(name).isPresent()
                                    || EntitySource.REGISTRY.find(name).isPresent(), boardId);
                        }
                    }
                });
            }
        }
    }

    @Test
    @DisplayName("S8 §4.11: source.from → IR source, 엔진이 원천을 못 하면(Capabilities.sources) capability_missing")
    void sourceFrom() {
        ContentBoards boards = new ContentBoards(ContentPack.of(smallPack()), dictionaries, fields, capabilities,
                Optional.empty(), RegisteredDeviceTypes.UNKNOWN);
        JsonObject widget = widget(boards.board("dash.main", TENANT).orElseThrow(), "w.attacks");
        JsonObject request = (JsonObject) at(widget, "source", "request");
        assertEquals(List.of("version", "source", "aggregation"), List.copyOf(request.names()));
        assertEquals("attacks", text(request, "source"));
        assertEquals(List.of(), reasonCodes(widget), "기준 구현은 attacks를 한다. 원천 칸은 레지스트리로 보지 않는다");
        Capabilities recordsOnly = new Capabilities(capabilities.filterOps(), capabilities.aggregationKinds(),
                capabilities.metricOps(), capabilities.intervals(), capabilities.maxGroupByFields(),
                capabilities.maxSortKeys(), capabilities.exactDistinctCount(), capabilities.caseSensitiveMatch(),
                capabilities.reportsScannedRows(), capabilities.hasRollups(), capabilities.storesRaw(),
                capabilities.cursorPaging(), Map.of());
        ContentBoards older = new ContentBoards(ContentPack.of(smallPack()), dictionaries, fields, recordsOnly,
                Optional.empty(), RegisteredDeviceTypes.UNKNOWN);
        assertEquals(List.of("capability_missing"),
                reasonCodes(widget(older.board("dash.main", TENANT).orElseThrow(), "w.attacks")));
        // 다른 위젯은 원천과 무관하다.
        assertEquals(List.of(), reasonCodes(widget(older.board("dash.main", TENANT).orElseThrow(), "w.count")));
    }

    @Test
    @DisplayName("S8 §4.10: 원천 attacks 위젯의 param_fields는 sources.json 칸, 레코드 위젯은 범위의 레지스트리 필드")
    void attackParamFields() {
        ContentBoards boards = new ContentBoards(ContentPack.of(smallPack()), dictionaries, fields, capabilities,
                Optional.empty(), RegisteredDeviceTypes.UNKNOWN);
        List<Json> items = ((JsonArray) at(boards.board("attack.detail", TENANT).orElseThrow(), "layout", "items"))
                .items();
        // w.attacks(원천 attacks): attack_id만 — threat_attack_id는 공격 행의 칸이 아니다.
        assertEquals(List.of("attack_id"), names(at(items.get(0), "param_fields", "attack")));
        // w.count(scope threat): threat_attack_id만 — attack_id는 ddos 카테고리 필드다.
        assertEquals(List.of("threat_attack_id"), names(at(items.get(1), "param_fields", "attack")));
    }

    @Test
    @DisplayName("S10 §4.12·§4.14: derive where 상수 → {column, in}, routes equals → in, device_type 이름 → 코드")
    void deriveAndRoutes() {
        ContentBoards boards = new ContentBoards(ContentPack.of(smallPack()), dictionaries, fields, capabilities,
                Optional.empty(), RegisteredDeviceTypes.UNKNOWN);
        JsonObject widget = widget(boards.board("dash.main", TENANT).orElseThrow(), "w.ratio");
        JsonObject column = (JsonObject) ((JsonArray) at(widget, "viz", "derive", "columns")).get(0);
        JsonObject where = (JsonObject) at(column, "numerator", "where");
        assertEquals("severity", text(where, "column"));
        assertEquals("[5,6]", write(where.find("in").orElseThrow()));
        assertFalse(((JsonObject) column.find("denominator").orElseThrow()).has("where"));
        JsonObject routes = (JsonObject) at(widget, "drilldown", "routes");
        assertEquals("device_type", text(routes, "column"));
        List<Json> cases = ((JsonArray) routes.find("cases").orElseThrow()).items();
        assertEquals(1, cases.size(), "사전에 없는 이름만 있는 경우는 빠진다");
        assertEquals("[" + deviceTypeCode(firstTypeName()) + "]", write(((JsonObject) cases.get(0)).find("in").orElseThrow()));
        assertEquals("[]", write(((JsonObject) cases.get(0)).find("pass").orElseThrow()));
        assertEquals("severity", text(((JsonObject) cases.get(0)).find("filter").orElseThrow(), "field"));
        assertFalse(write(widget).contains("const_ref"));
    }

    @Test
    @DisplayName("콘텐츠가 사전·상수와 어긋나면 기동 때 실패한다")
    void mismatchFailsFast() {
        String unknownType = smallPack().replace("\"device_types\": [\"" + firstTypeName() + "\"]",
                "\"device_types\": [\"NO_SUCH_TYPE\"]");
        assertThrows(IllegalStateException.class, () -> new ContentBoards(ContentPack.of(unknownType), dictionaries,
                fields, capabilities, Optional.empty(), RegisteredDeviceTypes.UNKNOWN));
        String unknownConst = smallPack().replace("{\"const_ref\": \"hot\"}", "{\"const_ref\": \"cold\"}");
        assertThrows(IllegalStateException.class, () -> new ContentBoards(ContentPack.of(unknownConst), dictionaries,
                fields, capabilities, Optional.empty(), RegisteredDeviceTypes.UNKNOWN));
        assertThrows(IllegalStateException.class, () -> ContentPack.of("{\"pack_version\":\"x\"}"));
        assertEquals(Optional.empty(), new ContentBoards(ContentPack.of(smallPack()), dictionaries, fields,
                capabilities, Optional.empty(), RegisteredDeviceTypes.UNKNOWN).board("no.such", TENANT));
    }

    // ------------------------------------------------------------------ 작은 팩

    /** 사전의 첫 장비 유형 이름. 장비 이름을 테스트에 적지 않는다. */
    private String firstTypeName() {
        JsonObject entry = (JsonObject) dictionaries.find("device_type").orElseThrow().entries().get(0);
        return ((JsonString) entry.find("label").orElseThrow()).value();
    }

    private long deviceTypeCode(String name) {
        for (Json item : dictionaries.find("device_type").orElseThrow().entries().items()) {
            JsonObject entry = (JsonObject) item;
            if (((JsonString) entry.find("label").orElseThrow()).value().equals(name)) {
                return ((JsonNumber) entry.find("code").orElseThrow()).longValue();
            }
        }
        throw new AssertionError(name);
    }

    private String smallPack() {
        String time = "\"time\": {\"default_range\": \"1h\"}";
        return """
                {
                  "schema_version": 3,
                  "pack_version": "sha256:test",
                  "constants": {"hot": {"title": "hot", "filter": {"op": "in", "field": "severity",
                     "values": [{"type": "int64", "value": 5}, {"type": "int64", "value": 6}]}}},
                  "widgets": {
                    "w.trend": {"version": "v0", "id": "w.trend", "title": "T", "question": "Q",
                      "scope": {"category": "traffic"}, "refresh_s": 30,
                      "source": {"kind": "stats", "filter": [{"const_ref": "hot"}],
                        "aggregation": {"kind": "time_series", "interval": "1m", "metrics": [{"op": "count"}]}},
                      "viz": {"kind": "line", "measures": [{"column": "count"}]},
                      "drilldown": {"target": {"screen": "search"}, "filter": [{"const_ref": "hot"}]}},
                    "w.count": {"version": "v0", "id": "w.count", "title": "C", "question": "Q",
                      "scope": {"category": "threat"},
                      "source": {"kind": "stats", "aggregation": {"kind": "count"}},
                      "viz": {"kind": "stat", "value": {"column": "count"}}},
                    "w.feed": {"version": "v0", "id": "w.feed", "title": "F", "question": "Q",
                      "source": {"kind": "search", "limit": 10, "fields": ["event_time", "action"]},
                      "viz": {"kind": "list", "columns": [{"column": "action"}]}},
                    "w.attacks": {"version": "v0", "id": "w.attacks", "title": "N", "question": "Q",
                      "source": {"kind": "stats", "from": "attacks", "aggregation": {"kind": "count"}},
                      "viz": {"kind": "stat", "value": {"column": "count"}}},
                    "w.ratio": {"version": "v0", "id": "w.ratio", "title": "R", "question": "Q",
                      "source": {"kind": "stats", "aggregation": {"kind": "group_by", "fields": ["severity", "device_type"],
                        "metrics": [{"op": "count"}], "limit": 64}},
                      "viz": {"kind": "stat", "derive": {"columns": [{"name": "r", "op": "ratio",
                        "numerator": {"column": "count", "where": {"const_ref": "hot"}}, "denominator": {"column": "count"},
                        "scale": 100}]}, "value": {"column": "r", "unit": "percent"}},
                      "drilldown": {"target": {"screen": "search"}, "routes": {"column": "device_type", "cases": [
                        {"equals": "%TYPE%", "target": {"screen": "search"}, "filter": [{"const_ref": "hot"}]},
                        {"in": ["NO_SUCH_TYPE"], "target": {"screen": "search"}}]}}},
                    "w.timeline": {"version": "v0", "id": "w.timeline", "title": "G", "question": "Q",
                      "requires": ["store.category.metrics"],
                      "source": {"kind": "stats", "aggregation": {"kind": "group_by", "fields": ["no_such_field"],
                        "metrics": [{"op": "max", "field": "event_time", "alias": "last"}], "limit": 10}},
                      "viz": {"kind": "top_table", "columns": [{"column": "last"}]}}
                  },
                  "boards": {
                    "mon.b": {"version": "v0", "id": "mon.b", "title": "B", "menu": {"section": "monitor", "order": 30},
                      %TIME%, "layout": {"columns": 12, "items": [{"widget": "w.count", "x": 0, "y": 0, "w": 6, "h": 2}]}},
                    "mon.a": {"version": "v0", "id": "mon.a", "title": "A", "menu": {"section": "monitor", "order": 20},
                      "device_types": ["%TYPE%"], "device_selector": true, "refresh_s": 60,
                      "filter": [{"op": "exists", "field": "src_ip"}], %TIME%,
                      "layout": {"columns": 12, "items": [
                        {"widget": "w.trend", "x": 0, "y": 0, "w": 6, "h": 2, "refresh_s": 5},
                        {"widget": "w.trend", "x": 6, "y": 0, "w": 6, "h": 2},
                        {"widget": "w.count", "x": 0, "y": 2, "w": 6, "h": 2}]}},
                    "dash.main": {"version": "v0", "id": "dash.main", "title": "D",
                      "menu": {"section": "dashboard", "order": 10, "label": "Overview"}, %TIME%,
                      "layout": {"columns": 12, "items": [{"widget": "w.count", "x": 0, "y": 0, "w": 6, "h": 2},
                        {"widget": "w.attacks", "x": 6, "y": 0, "w": 3, "h": 2},
                        {"widget": "w.ratio", "x": 9, "y": 0, "w": 3, "h": 2}]}},
                    "attack.detail": {"version": "v0", "id": "attack.detail", "title": "AD", %TIME%,
                      "params": [{"name": "attack", "type": "string", "fields": ["attack_id", "threat_attack_id"]}],
                      "layout": {"columns": 12, "items": [{"widget": "w.attacks", "x": 0, "y": 0, "w": 6, "h": 2},
                        {"widget": "w.count", "x": 6, "y": 0, "w": 6, "h": 2}]}},
                    "only.drill": {"version": "v0", "id": "only.drill", "title": "X", %TIME%,
                      "params": [{"name": "ip", "type": "ip", "fields": ["src_ip", "dst_ip"], "required": true}],
                      "layout": {"columns": 12, "items": [{"widget": "w.feed", "x": 0, "y": 0, "w": 6, "h": 2},
                        {"widget": "w.timeline", "x": 6, "y": 0, "w": 6, "h": 2, "ignore_params": ["ip"]}]}}
                  }
                }
                """.replace("%TIME%", time).replace("%TYPE%", firstTypeName());
    }

    // ------------------------------------------------------------------ 도우미

    private static List<String> names(Json array) {
        List<String> out = new ArrayList<>();
        for (Json item : ((JsonArray) array).items()) {
            out.add(((JsonString) item).value());
        }
        return out;
    }

    private static List<String> ids(JsonObject list) {
        List<String> out = new ArrayList<>();
        for (Json item : ((JsonArray) list.find("items").orElseThrow()).items()) {
            out.add(text(item, "id"));
        }
        return out;
    }

    private static JsonObject widget(JsonObject board, String id) {
        return (JsonObject) ((JsonObject) board.find("widgets").orElseThrow()).find(id).orElseThrow();
    }

    private static List<String> reasonCodes(JsonObject widget) {
        List<String> out = new ArrayList<>();
        JsonObject availability = (JsonObject) widget.find("availability").orElseThrow();
        for (Json reason : ((JsonArray) availability.find("reasons").orElseThrow()).items()) {
            out.add(text(reason, "code"));
        }
        return out;
    }

    private static Json at(Json root, String... path) {
        Json current = root;
        for (String name : path) {
            current = ((JsonObject) current).find(name).orElseThrow(() -> new AssertionError("없다: " + name));
        }
        return current;
    }

    private static String text(Json object, String name) {
        return ((JsonString) ((JsonObject) object).find(name).orElseThrow()).value();
    }

    private static long number(Json object, String name) {
        return ((JsonNumber) ((JsonObject) object).find(name).orElseThrow()).longValue();
    }

    private static JsonObject with(JsonObject object, String name, Json value) {
        Map<String, Json> members = new LinkedHashMap<>(object.members());
        members.put(name, value);
        return new JsonObject(members);
    }

    /** 위젯의 {@code interaction}을 뺀 화면(상수 풀림 검사용). */
    static JsonObject withoutInteractions(JsonObject board) {
        JsonObject.Builder widgets = JsonObject.builder();
        for (Map.Entry<String, Json> entry : ((JsonObject) board.find("widgets").orElseThrow()).members().entrySet()) {
            Map<String, Json> members = new LinkedHashMap<>(((JsonObject) entry.getValue()).members());
            members.remove("interaction");
            widgets.put(entry.getKey(), new JsonObject(members));
        }
        return with(board, "widgets", widgets.build());
    }

    private static String write(Json json) {
        StringBuilder out = new StringBuilder();
        json.writeTo(new JsonWriter(out));
        return out.toString();
    }
}
