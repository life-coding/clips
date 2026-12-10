package dev.clipsplatform.data.query.content;

// S12 콘텐츠 펼치기(H18): 원천 entities 위젯(spec/content/README.md §4.30)의 사용 가능·param_fields·알약 필드, 되돌아보기(§4.29)·
// 꼬리표(§4.32)·사건 띠(§4.31) 칸이 그대로 옮겨지는지. 화면이 [to − max(lookback, 화면 기간), to)를 푼다(content.yaml) —
// server는 펼친 위젯에 칸을 그대로 둔다.

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.clipsplatform.data.query.Capabilities;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.QueryValidator;
import dev.clipsplatform.data.query.catalog.DisplayDictionaries;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ContentEntitiesTest {

    private static final long TENANT = 0;
    private static final String RANGE = "{\"from\":\"2026-12-08T00:00:00Z\",\"to\":\"2026-12-09T00:00:00Z\"}";

    private final DisplayDictionaries dictionaries = DisplayDictionaries.load();
    private final FieldRegistry fields = SchemaFieldRegistry.load();
    private final Capabilities capabilities = new InMemoryQueryEngine(List.of()).capabilities();

    @Test
    @DisplayName("§4.30: 원천 entities 위젯 — IR source entities, 기준 구현이면 available, 원천을 모르는 엔진이면 capability_missing")
    void availability() throws Exception {
        JsonObject widget = widget(boards(capabilities).board("ip.detail", TENANT).orElseThrow(), "w.new_sources");
        JsonObject request = (JsonObject) at(widget, "source", "request");
        assertEquals("entities", text(request, "source"));
        assertEquals(List.of(), reasonCodes(widget));
        Map<String, Json> members = new LinkedHashMap<>(request.members());
        members.put("time_range", Json.parse(RANGE));
        new QueryValidator(fields, QueryLimits.defaults()).validate(
                IrReader.readAggregationQuery(new JsonObject(members), "/ir"), capabilities, 100_000);

        Capabilities withoutEntities = new Capabilities(capabilities.filterOps(), capabilities.aggregationKinds(),
                capabilities.metricOps(), capabilities.intervals(), capabilities.maxGroupByFields(),
                capabilities.maxSortKeys(), capabilities.exactDistinctCount(), capabilities.caseSensitiveMatch(),
                capabilities.reportsScannedRows(), capabilities.hasRollups(), capabilities.storesRaw(),
                capabilities.cursorPaging(), Map.of(), Set.of("records", "attacks"));
        assertEquals(List.of("capability_missing"), reasonCodes(widget(
                boards(withoutEntities).board("ip.detail", TENANT).orElseThrow(), "w.new_sources")));
    }

    @Test
    @DisplayName("§4.10·§4.30: 원천 entities 위젯의 param_fields는 sources.json 칸(entity_ip), 레코드 위젯은 레지스트리 필드")
    void paramFields() {
        List<Json> items = ((JsonArray) at(boards(capabilities).board("ip.detail", TENANT).orElseThrow(), "layout",
                "items")).items();
        assertEquals(List.of("entity_ip"), names(at(items.get(0), "param_fields", "ip")));
        assertEquals(List.of("src_ip", "dst_ip"), names(at(items.get(1), "param_fields", "ip")));
    }

    @Test
    @DisplayName("§4.29·§4.31·§4.32: time.lookback(원천·보조 질의)·row_filter within_range·tags·event_strip을 그대로 옮긴다")
    void passThrough() throws Exception {
        JsonObject board = boards(capabilities).board("ip.detail", TENANT).orElseThrow();
        JsonObject firstSeen = widget(board, "w.first_signatures");
        assertEquals(Json.parse("{\"lookback\":\"30d\"}"), at(firstSeen, "source", "time"));
        JsonObject input = (JsonObject) ((JsonArray) at(firstSeen, "source", "inputs")).items().get(0);
        assertEquals(Json.parse("{\"lookback\":\"7d\"}"), at(input, "time"));
        assertEquals(Json.parse("{\"column\":\"first_seen\",\"within_range\":true}"), at(firstSeen, "viz", "row_filter"));
        assertEquals("seen", text(at(firstSeen, "viz", "tags"), "name"));
        // 사건 띠 위젯은 viz 그대로.
        JsonObject strip = widget(board, "w.strip");
        assertEquals("event_strip", text(at(strip, "viz"), "kind"));
        assertEquals("device_type", text(at(strip, "viz"), "lane"));
        // 새로 본 IP의 처음 본 시각 칸도 within_range로 옮긴다.
        assertEquals(Json.parse("{\"column\":\"first_seen\",\"within_range\":true}"),
                at(widget(board, "w.new_sources"), "viz", "row_filter"));
    }

    // ------------------------------------------------------------------ 작은 팩

    private ContentBoards boards(Capabilities engine) {
        return new ContentBoards(ContentPack.of(PACK), dictionaries, fields, engine, Optional.empty(),
                RegisteredDeviceTypes.UNKNOWN);
    }

    private static final String PACK = """
            {
              "schema_version": 3,
              "pack_version": "sha256:test",
              "constants": {},
              "widgets": {
                "w.new_sources": {"version": "v0", "id": "w.new_sources", "title": "N", "question": "Q",
                  "source": {"kind": "stats", "from": "entities",
                    "filter": [{"op": "eq", "field": "entity_kind", "value": {"type": "string", "value": "src_ip"}},
                               {"op": "eq", "field": "category", "value": {"type": "string", "value": "threat"}}],
                    "aggregation": {"kind": "group_by", "fields": ["entity_ip"],
                      "metrics": [{"op": "min", "field": "entity_first_seen", "alias": "first_seen"},
                                  {"op": "sum", "field": "entity_events"}],
                      "sort": [{"key": "first_seen", "order": "desc"}], "limit": 100}},
                  "viz": {"kind": "top_table", "columns": [{"column": "entity_ip"}, {"column": "first_seen"}],
                    "row_filter": {"column": "first_seen", "within_range": true}}},
                "w.first_signatures": {"version": "v0", "id": "w.first_signatures", "title": "S", "question": "Q",
                  "scope": {"category": "threat"},
                  "source": {"kind": "stats", "time": {"lookback": "30d"},
                    "aggregation": {"kind": "group_by", "fields": ["signature"],
                      "metrics": [{"op": "min", "field": "event_time", "alias": "first_seen"}, {"op": "count"}],
                      "sort": [{"key": "first_seen", "order": "desc"}], "limit": 50},
                    "inputs": [{"id": "recent", "kind": "stats", "time": {"lookback": "7d"},
                      "aggregation": {"kind": "count"}}]},
                  "viz": {"kind": "top_table", "columns": [{"column": "signature"}, {"column": "seen"}],
                    "tags": {"name": "seen", "label": "본 때", "rules": [{"value": "new", "label": "새로", "tone": "warn",
                      "when": [{"column": "count", "op": "lte", "value": 1}]}]},
                    "row_filter": {"column": "first_seen", "within_range": true}}},
                "w.strip": {"version": "v0", "id": "w.strip", "title": "E", "question": "Q",
                  "source": {"kind": "stats",
                    "aggregation": {"kind": "time_series", "interval": "1h",
                      "group_by": ["device_type"], "limit": 8, "metrics": [{"op": "count"}]}},
                  "viz": {"kind": "event_strip", "lane": "device_type", "value": {"column": "count"}}}
              },
              "boards": {
                "ip.detail": {"version": "v0", "id": "ip.detail", "title": "IP", "time": {"default_range": "24h"},
                  "params": [{"name": "ip", "type": "ip", "fields": ["src_ip", "dst_ip", "entity_ip"]}],
                  "layout": {"columns": 12, "items": [{"widget": "w.new_sources", "x": 0, "y": 0, "w": 6, "h": 2},
                    {"widget": "w.strip", "x": 6, "y": 0, "w": 6, "h": 2},
                    {"widget": "w.first_signatures", "x": 0, "y": 2, "w": 12, "h": 2}]}}
              }
            }
            """;

    // ------------------------------------------------------------------ 도우미

    private static List<String> names(Json array) {
        List<String> out = new ArrayList<>();
        for (Json item : ((JsonArray) array).items()) {
            out.add(((JsonString) item).value());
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
}
