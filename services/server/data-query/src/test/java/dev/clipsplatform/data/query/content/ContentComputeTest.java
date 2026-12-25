package dev.clipsplatform.data.query.content;

// S11 펼치기(H17): 보조 질의(WidgetInput)·자리 input_fields·점수 모델 풀기와 숨는 항목·카드 장비 유형 칩·badge when·
// 사용 가능 여부(모든 질의)·질의 예산(기동 실패). 규칙: spec/content/README.md §4.21~§4.28, 계약: spec/openapi/content.yaml.
// 예제 위젯(BL1·BL2·RK1·CO1·DL1·DH1·VA1·VA4)은 예제 화면 어디에도 다 놓여 있지 않아, 테스트 화면 하나(test.s11 — 인자 ip·attack)에
// 모아 놓고 펼친다. 장비 유형 코드는 사전에서 찾는다(테스트에 코드 값을 적지 않는다).

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.Capabilities;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.QueryValidator;
import dev.clipsplatform.data.query.catalog.DisplayDictionaries;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.data.query.json.JsonWriter;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ContentComputeTest {

    private static final long TENANT = 0;
    private static final String BOARD = "test.s11";
    private static final String RANGE = "{\"from\":\"2026-12-08T00:00:00Z\",\"to\":\"2026-12-09T00:00:00Z\"}";

    /** 예제 S11 위젯 8개를 놓은 테스트 화면. CO1·DL1은 bind로 인자를 묶어 ignore_params에 적는다(V21). */
    static final String TEST_BOARD = """
            {"version":"v0","id":"test.s11","title":"S11 예제 위젯","time":{"default_range":"24h","max_range":"30d"},
             "params":[{"name":"ip","type":"ip","fields":["src_ip","dst_ip"]},
                       {"name":"attack","type":"string","fields":["attack_id"]}],
             "layout":{"columns":12,"items":[
               {"widget":"fw.deny_count_baseline","x":0,"y":0,"w":3,"h":2},
               {"widget":"ips.detect_trend_baseline","x":3,"y":0,"w":9,"h":3},
               {"widget":"analysis.source_risk","x":0,"y":3,"w":12,"h":4},
               {"widget":"entity.ip_chain","x":0,"y":7,"w":12,"h":3,"ignore_params":["ip"]},
               {"widget":"ddos.attack_phase_compare","x":0,"y":10,"w":12,"h":3,"ignore_params":["attack"]},
               {"widget":"ddos.health_layers","x":0,"y":13,"w":12,"h":4},
               {"widget":"dashboard.week_heatmap","x":0,"y":17,"w":6,"h":3},
               {"widget":"ips.top_signatures_trend","x":6,"y":17,"w":6,"h":3},
               {"widget":"dashboard.disconnected_count","x":0,"y":20,"w":3,"h":2}
             ]}}
            """;

    private final DisplayDictionaries dictionaries = DisplayDictionaries.load();
    private final FieldRegistry fields = SchemaFieldRegistry.load();
    private final Capabilities capabilities = new InMemoryQueryEngine(List.of()).capabilities();

    // ------------------------------------------------------------------ 보조 질의 (§4.21)

    @Test
    @DisplayName("RK1: 보조 질의를 원천처럼 펼친다 — 범위(없으면 위젯 범위)·상수·조건 합치기, then 그대로, bind [], time null")
    void inputsExpandLikeMainSource() {
        JsonObject widget = widget(board(RegisteredDeviceTypes.UNKNOWN), "analysis.source_risk");
        JsonObject source = (JsonObject) at(widget, "source");
        List<Json> inputs = items(source, "inputs");
        assertEquals(List.of("high", "seen"), inputs.stream().map(i -> text(i, "id")).toList());
        for (Json input : inputs) {
            assertEquals(Set.of("id", "kind", "request", "auto_interval", "then", "bind", "time"),
                    ((JsonObject) input).names(), "content.yaml WidgetInput 필수 칸");
            assertEquals("stats", text(input, "kind"));
            assertEquals(JsonNull.INSTANCE, at(input, "time"));
            assertEquals(0, ((JsonArray) at(input, "bind")).size());
            assertEquals("main", text(((JsonArray) at(input, "then")).get(0), "input"));
        }
        // high: 위젯 범위(threat) + 상수(고위험)를 푼 노드. seen(S14): 원천 entities, 자기 범위 {}(위젯의 threat 범위를 받지 않는다) + 개체 종류 조건.
        String high = write(at(inputs.get(0), "request", "filter"));
        assertTrue(high.contains("\"value\":\"threat\""), high);
        assertTrue(high.contains("\"field\":\"severity\""), high);
        assertFalse(high.contains("const_ref"), high);
        assertEquals("entities", text(at(inputs.get(1), "request"), "source"));
        String seen = write(at(inputs.get(1), "request", "filter"));
        assertTrue(seen.contains("\"field\":\"entity_kind\"") && seen.contains("\"value\":\"src_ip\""), seen);
        // category = threat은 개체 행의 칸 조건으로 적은 것 하나뿐이다(위젯 범위에서 온 조건이 겹치지 않는다).
        assertEquals(1, seen.split("\"field\":\"category\"", -1).length - 1, seen);
        // 원천에 S11 칸이 없으면 응답에도 없다(옛 화면이 보는 모양 그대로).
        assertFalse(source.has("then") || source.has("bind") || source.has("time"));
    }

    @Test
    @DisplayName("DL1·CO1·DH1: 원천의 then·time.anchor·bind를 옮기고, 검색 보조 질의(원천 attacks)는 IR source·limit·fields·bind를 갖는다")
    void chainingAnchorAndBindPassThrough() {
        JsonObject board = board(RegisteredDeviceTypes.UNKNOWN);
        JsonObject dl1 = (JsonObject) at(widget(board, "ddos.attack_phase_compare"), "source");
        assertEquals("attack", text(at(dl1, "time", "anchor"), "input"));
        assertEquals("span", text(at(dl1, "time", "anchor"), "part"));
        assertEquals("stat_zone", text(((JsonArray) at(dl1, "then")).get(0), "field"));
        JsonObject attack = (JsonObject) items(dl1, "inputs").get(0);
        assertEquals("search", text(attack, "kind"));
        assertEquals("attacks", text(at(attack, "request"), "source"));
        assertEquals(1, number(at(attack, "request"), "limit"));
        assertEquals("attack_id", text(((JsonArray) at(attack, "bind")).get(0), "field"));
        assertEquals(JsonBool.of(false), at(attack, "auto_interval"));

        JsonObject co1 = (JsonObject) at(widget(board, "entity.ip_chain"), "source");
        assertEquals("src_ip", text(((JsonArray) at(co1, "bind")).get(0), "field"));
        JsonObject allowedStep = (JsonObject) items(co1, "inputs").get(1);
        assertEquals("attempts", text(((JsonArray) at(allowedStep, "then")).get(0), "input"));

        JsonObject dh1 = (JsonObject) at(widget(board, "ddos.health_layers"), "source");
        JsonObject traffic = (JsonObject) items(dh1, "inputs").get(0);
        assertEquals(JsonBool.of(true), at(traffic, "auto_interval"));
        // 보조 질의 traffic은 범위가 없어 위젯 범위(DDOS·metrics)를 쓴다.
        String filter = write(at(traffic, "request", "filter"));
        assertTrue(filter.contains("\"value\":" + code("DDOS")) && filter.contains("\"value\":\"metrics\""), filter);
    }

    @Test
    @DisplayName("자리 input_fields: 보조 질의마다 알약·인자 필드를 그 질의 범위로, ignore_params는 모든 질의에 같다. 보조 질의 없는 자리는 칸이 없다")
    void inputFieldsPerSlot() {
        JsonObject board = board(RegisteredDeviceTypes.UNKNOWN);
        Map<String, JsonObject> slots = slots(board);
        JsonObject risk = slots.get("analysis.source_risk");
        JsonObject inputFields = (JsonObject) at(risk, "input_fields");
        assertEquals(Set.of("high", "seen"), inputFields.names());
        // seen(S14)은 원천 entities — 레코드 칸 src_ip·dst_ip가 없어 인자 ip·알약 src_ip가 붙지 않는다(행은 then으로 좁혀진다).
        JsonObject seenEntry = (JsonObject) at(inputFields, "seen");
        assertEquals(List.of(), names(at(seenEntry, "param_fields", "ip")));
        assertFalse(names(at(seenEntry, "filter_fields")).contains("src_ip"));
        for (String id : List.of("high")) {
            JsonObject entry = (JsonObject) at(inputFields, id);
            assertEquals(Set.of("filter_fields", "param_fields"), entry.names());
            // 공통 필드 src_ip·dst_ip는 어느 범위에서나 붙는다. attack_id는 레코드 범위에 없다.
            assertEquals(List.of("src_ip", "dst_ip"), names(at(entry, "param_fields", "ip")), id);
            assertEquals(List.of(), names(at(entry, "param_fields", "attack")), id);
            assertTrue(names(board.find("filter_fields").map(ContentComputeTest::fieldNames).orElseThrow())
                    .containsAll(names(at(entry, "filter_fields"))), id + ": 화면 filter_fields의 부분집합");
            assertTrue(names(at(entry, "filter_fields")).contains("src_ip"), id);
        }
        // CO1: 자리가 ip를 ignore_params에 적었다 — 원천·보조 질의 모두 ip를 붙이지 않는다(bind가 맡는다).
        JsonObject chain = slots.get("entity.ip_chain");
        assertEquals(List.of(), names(at(chain, "param_fields", "ip")));
        for (String id : List.of("attempts", "allowed")) {
            assertEquals(List.of(), names(at(chain, "input_fields", id, "param_fields", "ip")), id);
        }
        // DL1: 원천 attacks 검색 보조 질의는 sources.json 이름 공간 — attack_id가 범위에 있지만 ignore_params라 빈 목록.
        JsonObject phase = slots.get("ddos.attack_phase_compare");
        assertEquals(List.of(), names(at(phase, "input_fields", "attack", "param_fields", "attack")));
        for (String plain : List.of("fw.deny_count_baseline", "dashboard.week_heatmap", "dashboard.disconnected_count")) {
            assertFalse(slots.get(plain).has("input_fields"), plain);
        }
    }

    @Test
    @DisplayName("펼친 보조 질의 틀에 기간을 더하면 유효한 IR이다(레지스트리에 필드가 있는 질의)")
    void inputsAreValidIr() throws Exception {
        QueryValidator validator = new QueryValidator(fields, QueryLimits.defaults());
        int validated = 0;
        for (Json json : ((JsonObject) board(RegisteredDeviceTypes.UNKNOWN).find("widgets").orElseThrow()).members()
                .values()) {
            JsonObject source = (JsonObject) at(json, "source");
            if (!source.has("inputs") || text(at(json, "availability"), "state").equals("unavailable")) {
                continue;
            }
            for (Json input : items(source, "inputs")) {
                JsonObject request = ContentJson.with((JsonObject) at(input, "request"), "time_range",
                        json(RANGE));
                if (text(input, "kind").equals("stats")) {
                    validator.validate(IrReader.readAggregationQuery(request, "/ir"), capabilities, 100_000);
                } else {
                    validator.validate(IrReader.readSearchQuery(request, "/ir"), capabilities);
                }
                validated++;
            }
        }
        assertTrue(validated >= 2, "보조 질의가 있는 사용 가능 위젯이 있어야 한다: " + validated);
    }

    // ------------------------------------------------------------------ 사용 가능 여부 (§4.21)

    @Test
    @DisplayName("사용 가능 여부는 모든 질의를 본다: 보조 질의 하나의 필드가 없으면 위젯 전체가 unavailable이고 이유에 질의 ID가 있다")
    void availabilityCoversInputs() {
        ContentBoards boards = build(pack(w -> w.equals("analysis.source_risk"), widget -> {
            JsonObject source = (JsonObject) widget.find("source").orElseThrow();
            List<Json> inputs = new ArrayList<>(((JsonArray) source.find("inputs").orElseThrow()).items());
            JsonObject seen = (JsonObject) inputs.get(1);
            inputs.set(1, ContentJson.with(seen, "filter", json(
                    "[{\"op\":\"eq\",\"field\":\"no_such_field\",\"value\":{\"type\":\"string\",\"value\":\"x\"}}]")));
            return ContentJson.with(widget, "source", ContentJson.with(source, "inputs", JsonArray.of(inputs)));
        }), RegisteredDeviceTypes.UNKNOWN);
        JsonObject availability = (JsonObject) at(widget(boards.board(BOARD, TENANT).orElseThrow(),
                "analysis.source_risk"), "availability");
        assertEquals("unavailable", text(availability, "state"));
        String reasons = write(availability);
        assertTrue(reasons.contains("field_missing") && reasons.contains("보조 질의 seen")
                && reasons.contains("no_such_field"), reasons);
    }

    // ------------------------------------------------------------------ 점수 모델 (§4.23)

    @Test
    @DisplayName("RK1: score.model을 constants scores에서 풀어 max·항목 label·tiers 또는 per·max_points·min(기본 1)을 넣는다")
    void scoreModelResolved() {
        JsonObject score = (JsonObject) at(widget(board(RegisteredDeviceTypes.UNKNOWN), "analysis.source_risk"),
                "viz", "score");
        JsonObject model = ExampleContentPack.load().scores().get(text(score, "model"));
        assertEquals(100, number(score, "max"));
        List<Json> factors = items(score, "factors");
        assertEquals(6, factors.size(), "대장을 모르면 숨기지 않는다");
        for (Json factor : factors) {
            JsonObject rule = (JsonObject) at(model, "factors", text(factor, "factor"));
            assertEquals(text(rule, "label"), text(factor, "label"));
            if (rule.has("tiers")) {
                assertEquals(write(at(rule, "tiers")), write(at(factor, "tiers")));
                assertFalse(((JsonObject) factor).has("per"));
            } else {
                assertEquals(write(at(rule, "per")), write(at(factor, "per")));
                assertEquals(number(rule, "max_points"), number(factor, "max_points"));
                assertEquals(1, number(factor, "min"), "min 기본 1");
            }
        }
        // 값을 읽는 곳(column·max·ratio)은 위젯 것 그대로.
        assertEquals(List.of("high_detect", "high"), names(at(factors.get(1), "ratio")));
    }

    @Test
    @DisplayName("숨는 항목: 항목 device_types의 유형이 테넌트에 없으면 그 항목만 뺀다(DDoS 장비 없음 → DDoS 관여 없음)")
    void scoreFactorsHiddenWithoutDeviceType() {
        long ngfw = code("NGFW");
        long ddos = code("DDOS");
        List<String> withoutDdos = factorNames(board(tenant -> Optional.of(Set.of(ngfw))));
        assertFalse(withoutDdos.contains("ddos_party"));
        assertEquals(5, withoutDdos.size());
        assertTrue(factorNames(board(tenant -> Optional.of(Set.of(ngfw, ddos)))).contains("ddos_party"));
    }

    // ------------------------------------------------------------------ 카드 장비 유형 칩 (§4.27)

    @Test
    @DisplayName("Widget.device_types: declared → query → category → none, 항목마다 registered(대장 모르면 참)")
    void deviceTypeChips() {
        long ngfw = code("NGFW");
        JsonObject board = board(tenant -> Optional.of(Set.of(ngfw)));
        JsonObject risk = (JsonObject) at(widget(board, "analysis.source_risk"), "device_types");
        assertEquals("declared", text(risk, "source"));
        assertEquals(List.of("NGFW", "IPS", "DDOS"), items(risk, "items").stream().map(i -> text(i, "name")).toList());
        assertEquals(List.of(true, false, false),
                items(risk, "items").stream().map(i -> ((JsonBool) at(i, "registered")).value()).toList());

        JsonObject layers = (JsonObject) at(widget(board, "ddos.health_layers"), "device_types");
        assertEquals("query", text(layers, "source"));
        assertEquals(List.of(code("DDOS")), codes(layers));

        JsonObject trend = (JsonObject) at(widget(board, "ips.detect_trend_baseline"), "device_types");
        assertEquals("category", text(trend, "source"));
        assertEquals(categoryCodes("threat"), Set.copyOf(codes(trend)));
        assertFalse(codes(trend).isEmpty(), "레지스트리에 threat 모듈이 있다");

        JsonObject status = (JsonObject) at(widget(board, "dashboard.disconnected_count"), "device_types");
        assertEquals("none", text(status, "source"));
        assertEquals(0, items(status, "items").size());

        JsonObject unknown = (JsonObject) at(widget(board(RegisteredDeviceTypes.UNKNOWN), "analysis.source_risk"),
                "device_types");
        assertTrue(items(unknown, "items").stream().allMatch(i -> ((JsonBool) at(i, "registered")).value()));
    }

    @Test
    @DisplayName("화면 device_types도 펼친 정적 조건이라 query 출처가 된다(§4.2 1번). 예제 monitor.firewall")
    void boardDeviceTypesAreQueryChips() {
        ContentBoards boards = build(pack(w -> false, w -> w), RegisteredDeviceTypes.UNKNOWN);
        JsonObject board = boards.board("monitor.firewall", TENANT).orElseThrow();
        for (Json json : ((JsonObject) board.find("widgets").orElseThrow()).members().values()) {
            JsonObject chips = (JsonObject) at(json, "device_types");
            if (!text(at(json, "source"), "kind").equals("device_status")) {
                assertEquals("query", text(chips, "source"), text(json, "id"));
                assertTrue(codes(chips).contains(code("NGFW")), text(json, "id"));
            }
        }
    }

    // ------------------------------------------------------------------ badge when (§4.22)

    @Test
    @DisplayName("보기 badge.when을 옮긴다: 방화벽 탭 outside_baseline, 없으면 nonzero")
    void badgeWhen() {
        JsonObject board = build(pack(w -> false, w -> w), RegisteredDeviceTypes.UNKNOWN)
                .board("monitor.security", TENANT).orElseThrow();
        Map<String, String> when = new LinkedHashMap<>();
        for (Json view : items(board, "views")) {
            if (at(view, "badge") instanceof JsonObject badge) {
                when.put(text(view, "id"), text(badge, "when"));
            }
        }
        assertEquals(Map.of("firewall", "outside_baseline", "ips", "nonzero"), when);
    }

    // ------------------------------------------------------------------ 하위 호환

    @Test
    @DisplayName("옛 모양(실제 팩에서 보조 질의 위젯·scores를 뺀 것): 모두 펼쳐지고 inputs·input_fields가 없으며 위젯마다 device_types가 있다")
    void legacyPackStillExpands() {
        // A17b부터 실제 팩에 보조 질의 위젯(RK1·CO1·DL1·DH1·VA4)이 있다 — 옛 모양은 그 위젯과 자리, scores를 뺀 팩으로 본다.
        ContentPack legacy = ContentPack.of(legacyPackJson());
        ContentBoards boards = new ContentBoards(legacy, dictionaries, fields, capabilities,
                Optional.empty(), RegisteredDeviceTypes.UNKNOWN);
        assertTrue(legacy.scores().isEmpty());
        for (String id : legacy.boards().keySet()) {
            JsonObject board = boards.board(id, TENANT).orElseThrow();
            String text = write(board);
            assertFalse(text.contains("\"input_fields\"") || text.contains("\"inputs\""), id);
            for (Json widget : ((JsonObject) board.find("widgets").orElseThrow()).members().values()) {
                assertTrue(Set.of("declared", "query", "category", "none")
                        .contains(text(at(widget, "device_types"), "source")), id);
            }
        }
    }

    @Test
    @DisplayName("실제 팩의 S11 위젯(A17b): 보조 질의·기준 행·then이 펼쳐지고, 점수 모델이 풀리며, 방화벽 탭 머리 \"!\"가 나간다")
    void realPackComputeWidgetsExpand() {
        ContentBoards boards = new ContentBoards(ContentPack.load(), dictionaries, fields, capabilities,
                Optional.empty(), RegisteredDeviceTypes.UNKNOWN);
        assertFalse(ContentPack.load().scores().isEmpty(), "실제 팩에 scores가 있다");
        JsonObject ip = boards.board("entity.ip", TENANT).orElseThrow();
        assertEquals(List.of("attempts", "allowed"), items((JsonObject) at(widget(ip, "entity.ip_chain"), "source"), "inputs")
                .stream().map(i -> text(i, "id")).toList());
        JsonObject attack = boards.board("analysis.attack_detail", TENANT).orElseThrow();
        JsonObject dl1 = (JsonObject) at(widget(attack, "ddos.attack_phase_compare"), "source");
        assertEquals("attack", text(at(dl1, "time", "anchor"), "input"));
        assertEquals("device_id", text(((JsonArray) at(dl1, "then")).get(0), "field"));
        // RK1은 Dashboard 전체 보기에 있다 — 점수 모델이 항목마다 풀려 라벨을 갖는다.
        String dashboard = write(boards.board("dashboard.overview", TENANT).orElseThrow());
        assertTrue(dashboard.contains("\"model\":\"source_risk\""), "RK1이 펼쳐진다");
        assertTrue(dashboard.contains("\"label\":\"고위험 탐지\""), "점수 항목 라벨이 풀린다");
        assertTrue(write(boards.board("monitor.firewall", TENANT).orElseThrow()).contains("\"outside_baseline\""),
                "방화벽 탭 머리 \"!\"(J39: 탭 보드 badge)");
    }

    @Test
    @DisplayName("CC1 알람 원천(README §4.35): 룰마다 요청 하나, 생략한 처리 상태는 열린 알람 셋, rule_kind → kind, 화면 조건은 붙지 않는다")
    void realPackAlertsWidgetsExpand() {
        ContentBoards boards = new ContentBoards(ContentPack.load(), dictionaries, fields, capabilities,
                Optional.empty(), RegisteredDeviceTypes.UNKNOWN);
        JsonObject overview = boards.board("monitor.overview", TENANT).orElseThrow();
        JsonObject open = (JsonObject) at(widget(overview, "alerts.open_count"), "source");
        assertEquals("{\"kind\":\"alerts\",\"queries\":[{\"handling_state\":[\"new\",\"acknowledged\",\"assigned\"]}],"
                + "\"sort\":\"severity\",\"range\":\"none\",\"limit\":1000}", write(open));
        assertTrue(widget(overview, "alerts.open_count").find("basis").map(b -> b instanceof JsonNull).orElse(true),
                "알람 원천에는 basis가 없다");
        // 장비 유형 탭: 보드 device_types(§4.2 1번)는 IR이라 닿지 않는다. 유형은 화면이 API device_type_code로 넣는다(FC1) —
        // 펼친 원천에는 룰도 유형 조건도 없다(사용자 룰 알람이 빠지지 않게).
        JsonObject ddos = (JsonObject) at(widget(boards.board("monitor.ddos", TENANT).orElseThrow(), "ddos.open_alerts"),
                "source");
        assertEquals("{\"kind\":\"alerts\",\"queries\":[{\"handling_state\":[\"new\",\"acknowledged\",\"assigned\"]}],"
                + "\"sort\":\"severity\",\"range\":\"none\",\"limit\":20}", write(ddos));
    }

    @Test
    @DisplayName("CC1: 알람 원천은 룰마다 요청 하나 — 룰 4개는 질의 예산(3)을 넘는다")
    void alertsBudgetFailsFast() {
        JsonObject three = (JsonObject) json("{\"source\":{\"kind\":\"alerts\",\"limit\":10,\"rule_ids\":[\"fw.a\",\"fw.b\",\"fw.c\"]}}");
        QueryBudget.check(three, Optional.empty(), "위젯 alerts.three");
        JsonObject four = (JsonObject) json("{\"source\":{\"kind\":\"alerts\",\"limit\":10,\"rule_ids\":[\"fw.a\",\"fw.b\",\"fw.c\",\"fw.d\"]}}");
        assertThrows(IllegalStateException.class, () -> QueryBudget.check(four, Optional.empty(), "위젯 alerts.four"));
    }

    /** 실제 팩에서 보조 질의가 있는 위젯과 그 자리, scores를 뺀 옛 모양 팩. */
    private static String legacyPackJson() {
        ContentPack real = ContentPack.load();
        Set<String> computed = new LinkedHashSet<>();
        JsonObject.Builder widgets = JsonObject.builder();
        real.widgets().forEach((id, w) -> {
            if (((JsonObject) at(w, "source")).has("inputs")) {
                computed.add(id);
            } else {
                widgets.put(id, w);
            }
        });
        JsonObject.Builder boards = JsonObject.builder();
        real.boards().forEach((id, b) -> boards.put(id, withoutItems(b, computed)));
        return write(JsonObject.builder().put("schema_version", 1).put("pack_version", "sha256:legacy")
                .put("constants", map(real.constants())).put("entities", map(real.entities()))
                .put("widgets", widgets.build()).put("boards", boards.build()).build());
    }

    /** 화면(또는 보기)의 배치에서 {@code drop} 위젯의 자리를 뺀다. */
    private static JsonObject withoutItems(JsonObject board, Set<String> drop) {
        JsonObject out = board;
        if (board.has("layout")) {
            JsonObject layout = (JsonObject) at(board, "layout");
            List<Json> kept = items(layout, "items").stream().filter(i -> !drop.contains(text(i, "widget"))).toList();
            out = ContentJson.with(out, "layout", ContentJson.with(layout, "items", JsonArray.of(kept)));
        }
        if (board.has("views")) {
            List<Json> views = items(board, "views").stream().map(v -> (Json) withoutItems((JsonObject) v, drop)).toList();
            out = ContentJson.with(out, "views", JsonArray.of(views));
        }
        return out;
    }

    // ------------------------------------------------------------------ 기동 실패 (§4.21·§4.23·§4.28)

    @Test
    @DisplayName("질의 예산·잇기가 어긋나면 기동 실패: 질의 4개, 지난주 + 비교, 기준선 점 상한, 보조 질의 3개, id main, 없는 질의, 순환")
    void budgetFailsFast() {
        // BL1 = 원천 + 기준선 + 지난주 = 3. 비교를 더하면 4이고 지난주와 비교가 겹친다.
        assertFails("fw.deny_count_baseline", w -> source(w, s -> ContentJson.with(s, "compare",
                Json.of("previous_period"))));
        // BL2: 16계열 × ((8 − 1) × 168 + 720)점 = 30,336 > 20,000.
        assertFails("ips.detect_trend_baseline", w -> viz(w, v -> ContentJson.with(v, "baseline",
                json("{\"weeks\":8}"))));
        // 지난주를 끄면 기준선 + 비교 = 3이라 된다(타일 변화 배지가 지난 기간 대비).
        build(pack("fw.deny_count_baseline"::equals, w -> viz(source(w, s -> ContentJson.with(s, "compare",
                Json.of("previous_period"))), v -> ContentJson.with(v, "baseline",
                        json("{\"last_week\":false}")))), RegisteredDeviceTypes.UNKNOWN);
        // 기준선 위젯에 보조 질의: 지난주를 꺼 질의 수(원천 + 보조 + 기준선 = 3)는 맞아도 거절한다.
        assertFails("ips.detect_trend_baseline", w -> viz(source(w, s -> ContentJson.with(s, "inputs",
                json("[{\"id\":\"more\",\"kind\":\"stats\",\"aggregation\":{\"kind\":\"count\"}}]"))),
                v -> ContentJson.with(v, "baseline", json("{\"last_week\":false}"))));
        String third = "{\"id\":\"third\",\"kind\":\"stats\",\"aggregation\":{\"kind\":\"count\"}}";
        assertFails("analysis.source_risk", w -> inputs(w, list -> append(list, json(third))));
        assertFails("analysis.source_risk", w -> inputs(w, list -> replaceMember(list, 0, "id", Json.of("main"))));
        assertFails("analysis.source_risk", w -> inputs(w, list -> replaceMember(list, 0, "then", json(
                "[{\"input\":\"nowhere\",\"column\":\"src_ip\",\"field\":\"src_ip\",\"type\":\"ip\"}]"))));
        // high ← seen ← high: 순환.
        assertFails("analysis.source_risk", w -> inputs(w, list -> replaceMember(
                replaceMember(list, 0, "then", json(then("seen"))), 1, "then", json(then("high")))));
        // DL1 원천이 자기를 기준 행으로.
        assertFails("ddos.attack_phase_compare", w -> source(w, s -> ContentJson.with(s, "time", json(
                "{\"anchor\":{\"input\":\"main\",\"start\":\"a\",\"end\":\"b\"}}"))));
    }

    @Test
    @DisplayName("점수·badge가 어긋나면 기동 실패: 없는 모델, 모델에 없는 항목, 사전에 없는 항목 유형, 기준선 없는 outside_baseline")
    void scoreAndBadgeFailFast() {
        assertFails("analysis.source_risk", w -> viz(w, v -> ContentJson.with(v, "score",
                ContentJson.with((JsonObject) v.find("score").orElseThrow(), "model", Json.of("no_model")))));
        assertFails("analysis.source_risk", w -> viz(w, v -> {
            JsonObject score = (JsonObject) v.find("score").orElseThrow();
            List<Json> factors = replaceMember(((JsonArray) score.find("factors").orElseThrow()).items(), 0,
                    "factor", Json.of("no_factor"));
            return ContentJson.with(v, "score", ContentJson.with(score, "factors", JsonArray.of(factors)));
        }));
        assertFails("analysis.source_risk", w -> viz(w, v -> {
            JsonObject score = (JsonObject) v.find("score").orElseThrow();
            List<Json> factors = replaceMember(((JsonArray) score.find("factors").orElseThrow()).items(), 5,
                    "device_types", json("[\"NO_SUCH_TYPE\"]"));
            return ContentJson.with(v, "score", ContentJson.with(score, "factors", JsonArray.of(factors)));
        }));
        // 점수 모델이 묶음에 없다(생성기가 scores를 아직 내지 않는 팩 — A17b 전).
        assertThrows(IllegalStateException.class,
                () -> build(packJson(w -> false, w -> w, false), RegisteredDeviceTypes.UNKNOWN));
        // ips 탭 badge(기준선 없는 고위험 타일)를 outside_baseline로.
        String badge = packJson(w -> false, w -> w).replace(
                "\"badge\":{\"widget\":\"dashboard.high_severity_count\",\"tone\":\"warning\",\"range\":\"15m\"}",
                "\"badge\":{\"widget\":\"dashboard.high_severity_count\",\"tone\":\"warning\",\"range\":\"15m\","
                        + "\"when\":\"outside_baseline\"}");
        assertFalse(badge.equals(packJson(w -> false, w -> w)), "치환할 badge가 예제에 있어야 한다");
        assertThrows(IllegalStateException.class, () -> build(badge, RegisteredDeviceTypes.UNKNOWN));
    }

    // ------------------------------------------------------------------ 도우미

    private JsonObject board(RegisteredDeviceTypes registered) {
        return build(pack(w -> false, w -> w), registered).board(BOARD, TENANT).orElseThrow();
    }

    private ContentBoards build(String json, RegisteredDeviceTypes registered) {
        return new ContentBoards(ContentPack.of(json), dictionaries, fields, capabilities, Optional.empty(),
                registered);
    }

    private void assertFails(String widgetId, UnaryOperator<JsonObject> change) {
        String json = pack(widgetId::equals, change);
        assertThrows(IllegalStateException.class, () -> build(json, RegisteredDeviceTypes.UNKNOWN), widgetId);
    }

    /** 예제 팩 + 테스트 화면. {@code which}에 맞는 위젯을 {@code change}로 바꾼다. */
    private static String pack(java.util.function.Predicate<String> which, UnaryOperator<JsonObject> change) {
        return packJson(which, change, true);
    }

    private static String packJson(java.util.function.Predicate<String> which, UnaryOperator<JsonObject> change) {
        return packJson(which, change, true);
    }

    private static String packJson(java.util.function.Predicate<String> which, UnaryOperator<JsonObject> change,
            boolean withScores) {
        ContentPack examples = ExampleContentPack.load();
        JsonObject.Builder widgets = JsonObject.builder();
        examples.widgets().forEach((id, widget) -> widgets.put(id, which.test(id) ? change.apply(widget) : widget));
        JsonObject.Builder boards = JsonObject.builder();
        examples.boards().forEach(boards::put);
        boards.put(BOARD, json(TEST_BOARD));
        JsonObject.Builder root = JsonObject.builder().put("schema_version", 1).put("pack_version", "sha256:examples")
                .put("constants", map(examples.constants())).put("entities", map(examples.entities()));
        if (withScores) {
            root.put("scores", map(examples.scores()));
        }
        return write(root.put("widgets", widgets.build()).put("boards", boards.build()).build());
    }

    private static Json json(String text) {
        try {
            return Json.parse(text);
        } catch (dev.clipsplatform.data.query.json.JsonParseException e) {
            throw new AssertionError(text, e);
        }
    }

    private static String then(String input) {
        return "[{\"input\":\"" + input + "\",\"column\":\"src_ip\",\"field\":\"src_ip\",\"type\":\"ip\"}]";
    }

    private static JsonObject map(Map<String, JsonObject> members) {
        JsonObject.Builder out = JsonObject.builder();
        members.forEach(out::put);
        return out.build();
    }

    private static JsonObject source(JsonObject widget, UnaryOperator<JsonObject> change) {
        return ContentJson.with(widget, "source", change.apply((JsonObject) widget.find("source").orElseThrow()));
    }

    private static JsonObject viz(JsonObject widget, UnaryOperator<JsonObject> change) {
        return ContentJson.with(widget, "viz", change.apply((JsonObject) widget.find("viz").orElseThrow()));
    }

    private static JsonObject inputs(JsonObject widget, UnaryOperator<List<Json>> change) {
        return source(widget, s -> ContentJson.with(s, "inputs",
                JsonArray.of(change.apply(((JsonArray) s.find("inputs").orElseThrow()).items()))));
    }

    private static List<Json> append(List<Json> list, Json item) {
        List<Json> out = new ArrayList<>(list);
        out.add(item);
        return out;
    }

    private static List<Json> replaceMember(List<Json> list, int index, String name, Json value) {
        List<Json> out = new ArrayList<>(list);
        out.set(index, ContentJson.with((JsonObject) out.get(index), name, value));
        return out;
    }

    private List<String> factorNames(JsonObject board) {
        return items((JsonObject) at(widget(board, "analysis.source_risk"), "viz", "score"), "factors").stream()
                .map(f -> text(f, "factor")).toList();
    }

    private long code(String name) {
        for (Json item : dictionaries.find("device_type").orElseThrow().entries().items()) {
            JsonObject entry = (JsonObject) item;
            if (((JsonString) entry.find("label").orElseThrow()).value().equals(name)) {
                return ((JsonNumber) entry.find("code").orElseThrow()).longValue();
            }
        }
        throw new AssertionError(name);
    }

    /** 레지스트리 사전에서 카테고리를 매핑한 모듈들의 장비 유형 코드 중 장비 유형 사전에 있는 것. */
    private Set<Long> categoryCodes(String category) {
        Set<Long> known = new LinkedHashSet<>();
        for (Json item : dictionaries.find("device_type").orElseThrow().entries().items()) {
            known.add(number(item, "code"));
        }
        Set<Long> out = new LinkedHashSet<>();
        for (Json item : dictionaries.find("module_id").orElseThrow().entries().items()) {
            JsonObject entry = (JsonObject) item;
            if (entry.find("category").orElse(null) instanceof JsonString c && c.value().equals(category)) {
                for (Json code : ((JsonArray) entry.find("device_types").orElseThrow()).items()) {
                    long value = ((JsonNumber) code).longValue();
                    if (known.contains(value)) {
                        out.add(value);
                    }
                }
            }
        }
        return out;
    }

    private static List<Long> codes(JsonObject chips) {
        return items(chips, "items").stream().map(i -> number(i, "code")).toList();
    }

    private static Map<String, JsonObject> slots(JsonObject board) {
        Map<String, JsonObject> out = new LinkedHashMap<>();
        for (Json item : items((JsonObject) board.find("layout").orElseThrow(), "items")) {
            out.put(text(item, "widget"), (JsonObject) item);
        }
        return out;
    }

    private static Json fieldNames(Json filterFields) {
        List<Json> out = new ArrayList<>();
        for (Json item : ((JsonArray) filterFields).items()) {
            out.add(at(item, "field"));
        }
        return JsonArray.of(out);
    }

    private static List<Json> items(JsonObject parent, String name) {
        return ((JsonArray) parent.find(name).orElseThrow()).items();
    }

    private static JsonObject widget(JsonObject board, String id) {
        return (JsonObject) ((JsonObject) board.find("widgets").orElseThrow()).find(id).orElseThrow();
    }

    private static List<String> names(Json array) {
        List<String> out = new ArrayList<>();
        for (Json item : ((JsonArray) array).items()) {
            out.add(((JsonString) item).value());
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

    private static String write(Json json) {
        StringBuilder out = new StringBuilder();
        json.writeTo(new JsonWriter(out));
        return out.toString();
    }
}
