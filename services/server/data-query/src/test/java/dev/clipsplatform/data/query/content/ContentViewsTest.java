package dev.clipsplatform.data.query.content;

// S11-IA 펼치기(H16): 보기(views·badge·global), 알약 필드(filter_fields), 누르기(interaction), 개체 사전(entities).
// 규칙: spec/content/README.md §4.16~§4.20, 계약: spec/openapi/content.yaml. 새 모양은 spec/content/examples로, 옛 모양
// 하위 호환은 실제 콘텐츠 팩(A13 생성물 — 아직 옛 모양)으로 본다. 장비 유형 코드는 사전에서 찾는다.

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
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import dev.clipsplatform.data.query.source.AttackSource;
import dev.clipsplatform.data.query.source.EntitySource;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ContentViewsTest {

    private static final long TENANT = 0;
    private static final String RANGE = "{\"from\":\"2026-12-08T00:00:00Z\",\"to\":\"2026-12-09T00:00:00Z\"}";
    private static final List<String> KINDS = List.of("filter", "exclude", "peek", "search", "open", "time_zoom",
            "expand");

    private final DisplayDictionaries dictionaries = DisplayDictionaries.load();
    private final FieldRegistry fields = SchemaFieldRegistry.load();
    private final Capabilities capabilities = new InMemoryQueryEngine(List.of()).capabilities();

    private ContentBoards examples(RegisteredDeviceTypes registered) {
        return new ContentBoards(ExampleContentPack.load(), dictionaries, fields, capabilities, Optional.empty(),
                registered);
    }

    // ------------------------------------------------------------------ 보기 (§4.16)

    @Test
    @DisplayName("tabs 화면: 보기 order 순, 화면 layout = 첫 보기(통합) 배치, 보기 새로고침(보기 → 화면), badge 기본값")
    void tabsViews() {
        JsonObject board = examples(RegisteredDeviceTypes.UNKNOWN).board("monitor.security", TENANT).orElseThrow();
        assertEquals("tabs", text(board, "presentation"));
        List<Json> views = items(board, "views");
        assertEquals(List.of("overview", "firewall", "ips"), views.stream().map(v -> text(v, "id")).toList());
        assertEquals(write(at(views.get(0), "layout")), write(board.find("layout").orElseThrow()),
                "보기를 모르는 화면(J14)은 통합 보기를 그린다");
        assertEquals("integrated", text(views.get(0), "group"));
        assertEquals(0, ((JsonArray) at(views.get(0), "device_types")).size());
        assertEquals(List.of(code("IPS"), code("NGFW")), codes(at(views.get(2), "device_types")));
        assertEquals(30, number(views.get(0), "refresh_s"), "보기 값");
        assertEquals(10, number(views.get(1), "refresh_s"), "보기 값이 없으면 화면 값");
        // 자리 새로고침: 자리 → 위젯 → 보기 → 화면(§4.7 + 보기 단계).
        for (Json item : ((JsonArray) at(views.get(0), "layout", "items")).items()) {
            JsonObject original = ExampleContentPack.load().widgets().get(text(item, "widget"));
            long expected = original.has("refresh_s") ? number(original, "refresh_s") : 30;
            assertEquals(expected, number(item, "refresh_s"), text(item, "widget"));
        }
        assertEquals(JsonNull.INSTANCE, at(views.get(0), "badge"));
        JsonObject badge = (JsonObject) at(views.get(2), "badge");
        assertEquals("dashboard.high_severity_count", text(badge, "widget"));
        assertEquals("warning", text(badge, "tone"));
        assertEquals("15m", text(badge, "range"));
        assertEquals(30, number(badge, "refresh_s"), "badge refresh_s 기본 30(SC2-N5)");
        // widgets = 모든 보기의 배치 + badge 위젯, 한 번씩.
        Set<String> placed = new HashSet<>();
        for (Json view : views) {
            for (Json item : ((JsonArray) at(view, "layout", "items")).items()) {
                placed.add(text(item, "widget"));
            }
        }
        assertEquals(placed, ((JsonObject) board.find("widgets").orElseThrow()).members().keySet());
    }

    @Test
    @DisplayName("SC2-D16 숨김: 장비 유형 보기는 유형 목록 중 하나라도 등록 장비가 있으면 보이고, 통합 보기는 화면 enabled를 따른다")
    void viewEnabled() {
        JsonObject onlyNgfw = examples(tenant -> Optional.of(Set.of(code("NGFW")))).board("monitor.security", TENANT)
                .orElseThrow();
        assertEquals(List.of(true, true, true), enabled(onlyNgfw), "IPS 보기 = IPS + NGFW");
        JsonObject onlyIps = examples(tenant -> Optional.of(Set.of(code("IPS")))).board("monitor.security", TENANT)
                .orElseThrow();
        assertEquals(List.of(true, false, true), enabled(onlyIps));
        assertEquals("no_registered_device", text(items(onlyIps, "views").get(1), "disabled_reason"));
        JsonObject none = examples(tenant -> Optional.of(Set.of())).board("monitor.security", TENANT).orElseThrow();
        assertEquals(List.of(false, false, false), enabled(none), "숨은 보기도 준다(＋ 다른 장비 유형)");
        // 화면에 장비 유형이 없는 selector(Dashboard): 통합 보기는 늘 보이고 유형 보기만 숨는다.
        JsonObject dashboard = examples(tenant -> Optional.of(Set.of())).board("dashboard.overview", TENANT)
                .orElseThrow();
        assertEquals(List.of(true, false, false), enabled(dashboard));
    }

    @Test
    @DisplayName("selector 화면: global 자리, 장비 상태 자리의 filter_fields는 빈 배열, 자리 filter_fields ⊆ 화면 filter_fields")
    void selectorGlobalAndFilterFields() {
        ContentBoards boards = examples(RegisteredDeviceTypes.UNKNOWN);
        JsonObject board = boards.board("dashboard.overview", TENANT).orElseThrow();
        assertEquals("selector", text(board, "presentation"));
        Set<String> boardFields = new HashSet<>();
        for (Json field : ((JsonArray) board.find("filter_fields").orElseThrow()).items()) {
            boardFields.add(text(field, "field"));
        }
        int globals = 0;
        for (Json view : items(board, "views")) {
            for (Json item : ((JsonArray) at(view, "layout", "items")).items()) {
                boolean global = ((JsonBool) at(item, "global")).value();
                List<String> applied = names(at(item, "filter_fields"));
                assertTrue(boardFields.containsAll(applied), text(item, "widget"));
                if (text(item, "widget").equals("dashboard.disconnected_devices")) {
                    assertTrue(global, "상태 띠는 global(SC2-D17 c)");
                    assertEquals(List.of(), applied, "장비 상태 원천은 조건을 받지 않는다");
                    globals++;
                } else {
                    assertFalse(global);
                }
            }
        }
        assertEquals(3, globals);
        // traffic 위젯(fw.top_blocked_sources)의 자리에는 src_ip가 붙고, 범위 없는 통합 위젯에는 카테고리 필드가 붙지 않는다.
        JsonObject firewall = (JsonObject) items(board, "views").get(1);
        for (Json item : ((JsonArray) at(firewall, "layout", "items")).items()) {
            if (text(item, "widget").equals("fw.top_blocked_sources")) {
                assertTrue(names(at(item, "filter_fields")).contains("src_ip"));
            }
        }
    }

    @Test
    @DisplayName("화면 filter_fields: 이름 순, 타입은 IR 리터럴 타입, 개체 필드는 개체 종류, peek 개체의 필드도 든다")
    void boardFilterFields() {
        JsonObject board = examples(RegisteredDeviceTypes.UNKNOWN).board("monitor.security", TENANT).orElseThrow();
        Map<String, JsonObject> byName = new LinkedHashMap<>();
        for (Json field : ((JsonArray) board.find("filter_fields").orElseThrow()).items()) {
            byName.put(text(field, "field"), (JsonObject) field);
        }
        List<String> names = new ArrayList<>(byName.keySet());
        assertEquals(names.stream().sorted().toList(), names, "이름 순");
        assertEquals("ip", text(byName.get("src_ip"), "type"));
        assertEquals("ip", text(byName.get("src_ip"), "entity"));
        assertTrue(byName.containsKey("dst_ip"), "peek(ip) 개체의 다른 필드도 알약 후보(§4.19 패널 안 거르기)");
        assertEquals("int64", text(byName.get("severity"), "type"), "타일 conditions의 상수 필드, int32 → int64");
        assertEquals(JsonNull.INSTANCE, byName.get("severity").find("entity").orElseThrow());
        assertEquals("int64", text(byName.get("device_type"), "type"));
    }

    // ------------------------------------------------------------------ 누르기 (§4.18)

    @Test
    @DisplayName("명시 동작: actions 순서 그대로, peek 개체·옆 패널, 타일 conditions(상수 이름 + 풀린 노드), 누르는 곳마다 기본")
    void explicitActions() {
        JsonObject board = examples(RegisteredDeviceTypes.UNKNOWN).board("monitor.security", TENANT).orElseThrow();
        JsonObject sources = interaction(board, "fw.top_blocked_sources");
        assertEquals(List.of("filter", "exclude", "peek", "search", "open"), kinds(sources));
        assertEquals(List.of("src_ip", "src_country"), names(at(action(sources, "filter"), "columns")),
                "columns 없음 = 그린 표의 필드 칸 전부");
        JsonObject peek = action(sources, "peek");
        assertEquals("src_ip", text(peek, "column"));
        assertEquals("ip", text(peek, "entity"));
        assertEquals("entity.ip", text(peek, "drawer"));
        assertEquals(List.of("src_ip", "src_country"), names(at(action(sources, "search"), "columns")),
                "대상이 search가 아니면 누른 행의 필드 칸");
        assertEquals("대상 조사 화면", text(action(sources, "open"), "label"));
        assertEquals(List.of("peek", "peek", "search", "peek"), defaults(sources), "개체 칸 표 기본 = peek(V18, G7)");

        JsonObject tile = interaction(board, "dashboard.high_severity_count");
        assertEquals(List.of("filter", "search"), kinds(tile));
        JsonObject condition = (JsonObject) ((JsonArray) at(action(tile, "filter"), "conditions")).get(0);
        assertEquals("high_severity", text(condition, "const_ref"));
        assertEquals("고위험", text(condition, "title"));
        assertEquals("severity", text(at(condition, "filter"), "field"));
        assertEquals("filter", defaults(tile).get(2), "타일 기본 = conditions 거르기");

        JsonObject feed = interaction(board, "ips.high_severity_feed");
        assertEquals(List.of("expand", "filter", "exclude", "peek", "open"), kinds(feed));
        assertEquals(List.of("peek", "peek", "open", "expand"), defaults(feed), "행 = expand, 값 = peek(V18, G7)");

        JsonObject activity = interaction(board, "dashboard.device_type_activity");
        assertEquals(List.of("filter", "filter", "open", "filter"), defaults(activity));
        // 대상 view(S11-IA)는 드릴다운 routes에 그대로 남는다.
        JsonObject widget = widget(board, "dashboard.device_type_activity");
        assertTrue(write(at(widget, "drilldown", "routes")).contains("\"view\":\"firewall\""));
        assertFalse(((JsonObject) widget.find("drilldown").orElseThrow()).has("actions"),
                "콘텐츠 동작은 interaction으로만 나간다(WidgetDrilldown 모양 그대로)");
    }

    @Test
    @DisplayName("묵시 동작(옛 모양): filter·exclude → peek → time_zoom → expand → search/open, 타일은 옛 drilldown.filter를 conditions로")
    void implicitActions() {
        JsonObject board = examples(RegisteredDeviceTypes.UNKNOWN).board("monitor.security", TENANT).orElseThrow();
        JsonObject trend = interaction(board, "fw.allow_deny_trend");
        assertEquals(List.of("filter", "exclude", "time_zoom", "search"), kinds(trend));
        assertEquals(List.of("action"), names(at(action(trend, "filter"), "columns")));
        assertEquals(List.of(), names(at(action(trend, "search"), "columns")), "대상이 search면 pass·filter로 간다");
        assertEquals(List.of("filter", "time_zoom", "search", "filter"), defaults(trend));

        JsonObject ratio = interaction(board, "fw.block_ratio");
        assertEquals(List.of("filter", "search"), kinds(ratio), "stat 타일: 칸 거르기 없음, 옛 filter(상수) → conditions");
        assertEquals("blocked_action", text(((JsonArray) at(action(ratio, "filter"), "conditions")).get(0),
                "const_ref"));
        assertEquals(List.of("search", "search", "filter", "search"), defaults(ratio));

        JsonObject disconnected = interaction(board, "dashboard.disconnected_count");
        assertEquals(List.of("open"), kinds(disconnected), "장비 상태 원천: 필드 칸 없음, 옛 이동만");

        JsonObject feedLike = interaction(examples(RegisteredDeviceTypes.UNKNOWN).board("dashboard.overview", TENANT)
                .orElseThrow(), "dashboard.top_attacks");
        assertEquals(List.of("filter", "exclude", "search"), kinds(feedLike), "signature는 개체 사전에 없다(예제)");
        assertEquals("any", text(widget(board, "fw.allow_deny_trend"), "group"), "group 없음 + scope.device_type 없음");
        assertEquals("device_type", text(widget(board, "fw.top_blocked_sources"), "group"));
    }

    @Test
    @DisplayName("drawer 화면·개체 사전: entities 응답(order 순, page 없으면 drawer), drawer 화면은 보기 없이 layout 하나")
    void entitiesAndDrawer() {
        ContentBoards boards = examples(RegisteredDeviceTypes.UNKNOWN);
        JsonObject entities = boards.entities();
        assertEquals("sha256:examples", text(entities, "pack_version"));
        JsonObject ip = (JsonObject) ((JsonArray) entities.find("items").orElseThrow()).get(0);
        assertEquals("ip", text(ip, "kind"));
        assertEquals("entity.ip", text(ip, "drawer"));
        assertEquals("analysis.target", text(ip, "page"));
        assertEquals(List.of("src_ip", "dst_ip", "nat_src_ip", "nat_dst_ip"), names(at(ip, "fields")));
        JsonObject drawer = boards.board("entity.ip", TENANT).orElseThrow();
        assertEquals("drawer", text(drawer, "presentation"));
        assertFalse(drawer.has("views"));
        assertEquals(List.of("src_ip", "dst_ip"), names(at(((JsonArray) at(drawer, "layout", "items")).get(0),
                "param_fields", "ip")));
        // 옛 팩(entities 없음)은 빈 사전. A17부터 실제 팩에는 개체 사전이 있어 최소 옛 모양 묶음으로 본다.
        ContentPack legacy = ContentPack.of("{\"pack_version\":\"sha256:legacy\",\"constants\":{},\"widgets\":{},\"boards\":{}}");
        assertEquals(0, ((JsonArray) new ContentBoards(legacy, dictionaries, fields, capabilities,
                Optional.empty(), RegisteredDeviceTypes.UNKNOWN).entities().find("items").orElseThrow()).size());
        assertEquals(5, ((JsonArray) new ContentBoards(ContentPack.load(), dictionaries, fields, capabilities,
                Optional.empty(), RegisteredDeviceTypes.UNKNOWN).entities().find("items").orElseThrow()).size(),
                "실제 팩(A17): ip·zone·signature·attack·device");
    }

    @Test
    @DisplayName("예제 팩: 모든 화면이 펼쳐지고, 펼친 질의 틀에 기간만 더하면 유효한 IR이다(장비 상태 limit 1000 그대로)")
    void examplesExpandToValidIr() throws Exception {
        ContentBoards boards = examples(RegisteredDeviceTypes.UNKNOWN);
        QueryValidator validator = new QueryValidator(fields, QueryLimits.defaults());
        for (String id : ExampleContentPack.load().boards().keySet()) {
            JsonObject board = boards.board(id, TENANT).orElseThrow();
            for (Json json : ((JsonObject) board.find("widgets").orElseThrow()).members().values()) {
                JsonObject source = (JsonObject) at(json, "source");
                assertInteractionConsistent((JsonObject) json);
                if (text(source, "kind").equals("device_status")) {
                    if (text(json, "id").equals("dashboard.disconnected_count")) {
                        assertEquals(1000, number(at(source, "query"), "limit"));
                    }
                    continue;
                }
                JsonObject request = ContentJson.with((JsonObject) at(source, "request"), "time_range",
                        Json.parse(RANGE));
                if (text(source, "kind").equals("stats")) {
                    validator.validate(IrReader.readAggregationQuery(request, "/ir"), capabilities, 100_000);
                } else {
                    validator.validate(IrReader.readSearchQuery(request, "/ir"), capabilities);
                }
            }
        }
    }

    // ------------------------------------------------------------------ 실제 팩 (A17부터 새 모양)

    @Test
    @DisplayName("실제 팩(A17 → J39 — 탭 보드 page, 개체 drawer): 모양이 page·drawer이고 views ⇔ tabs·selector, 자리 filter_fields ⊆ 화면, group·interaction 일관, 탭 보드는 menu.tab·badge를 옮긴다")
    void realPackServes() {
        ContentBoards boards = new ContentBoards(ContentPack.load(), dictionaries, fields, capabilities,
                Optional.empty(), RegisteredDeviceTypes.UNKNOWN);
        int implicitFilters = 0;
        Set<String> presentations = new HashSet<>();
        for (String id : ContentPack.load().boards().keySet()) {
            JsonObject board = boards.board(id, TENANT).orElseThrow();
            String presentation = text(board, "presentation");
            presentations.add(presentation);
            assertEquals(List.of("tabs", "selector").contains(presentation), board.has("views"), id);
            Set<String> boardFields = new HashSet<>();
            for (Json field : ((JsonArray) board.find("filter_fields").orElseThrow()).items()) {
                String name = text(field, "field");
                boardFields.add(name);
                // 원천 칸(공격·개체 — A20부터 개체 사전에 entity_ip)도 알약 필드가 된다.
                assertTrue(fields.find(name).isPresent() || AttackSource.REGISTRY.find(name).isPresent()
                        || EntitySource.REGISTRY.find(name).isPresent(), name);
            }
            List<Json> layouts = new ArrayList<>();
            layouts.add(at(board, "layout"));
            if (board.has("views")) {
                for (Json view : items(board, "views")) {
                    layouts.add(at(view, "layout"));
                }
            }
            for (Json layout : layouts) {
                for (Json item : ((JsonArray) at(layout, "items")).items()) {
                    assertTrue(boardFields.containsAll(names(at(item, "filter_fields"))), id);
                }
            }
            for (Json json : ((JsonObject) board.find("widgets").orElseThrow()).members().values()) {
                JsonObject widget = (JsonObject) json;
                assertTrue(List.of("integrated", "device_type", "any").contains(text(widget, "group")));
                assertInteractionConsistent(widget);
                if ("filter".equals(defaults((JsonObject) at(widget, "interaction")).get(0))) {
                    implicitFilters++;
                }
                // 드릴다운은 그대로(이동 동작의 목적지).
                JsonObject original = ContentPack.load().widgets().get(text(widget, "id"));
                assertEquals(original.has("drilldown"), !(widget.find("drilldown").orElseThrow() instanceof JsonNull));
            }
        }
        // J39(README §4.34): 보기 화면(tabs·selector)은 탭 보드(page + menu.tab)로 나뉘었다.
        assertEquals(Set.of("page", "drawer"), presentations);
        JsonObject firewall = boards.board("monitor.firewall", TENANT).orElseThrow();
        assertEquals("firewall", text(at(firewall, "menu"), "tab"));
        assertEquals("방화벽", text(at(firewall, "menu"), "tab_label"));
        assertEquals("outside_baseline", text(at(firewall, "badge"), "when"));
        JsonObject overview = boards.board("dashboard.overview", TENANT).orElseThrow();
        assertEquals("overview", text(at(overview, "menu"), "tab"));
        assertTrue(at(overview, "menu", "tab_label") instanceof JsonNull, "통합 탭에는 글자가 없다(화면이 \"통합\")");
        assertTrue(at(overview, "badge") instanceof JsonNull);
        // 머리 숫자 위젯은 배치에 없어도 widgets에 펼쳐진다.
        JsonObject ddos = boards.board("dashboard.ddos", TENANT).orElseThrow();
        assertTrue(((JsonObject) at(ddos, "widgets")).has(text(at(ddos, "badge"), "widget")));
        assertTrue(implicitFilters > 0, "누르면 제자리에서 거른다(SC2-R13)");
    }

    // ------------------------------------------------------------------ 기동 실패

    @Test
    @DisplayName("콘텐츠가 어긋나면 기동 때 실패: badge가 stat 아님, 동작에 없는 default, 개체를 정할 수 없는 peek, 없는 drawer 화면, 필드 두 종류")
    void mismatchesFailFast() {
        String base = ExampleContentPack.json();
        assertThrows(IllegalStateException.class, () -> build(base.replace(
                "\"badge\":{\"widget\":\"dashboard.high_severity_count\"",
                "\"badge\":{\"widget\":\"ips.high_severity_feed\"")));
        assertThrows(IllegalStateException.class, () -> build(base.replace(
                "\"default\":\"filter\",\"actions\":[{\"kind\":\"filter\",\"columns\":[\"device_type\"",
                "\"default\":\"peek\",\"actions\":[{\"kind\":\"filter\",\"columns\":[\"device_type\"")));
        assertThrows(IllegalStateException.class, () -> build(base.replace(
                "{\"kind\":\"peek\",\"column\":\"src_ip\",\"entity\":\"ip\"}",
                "{\"kind\":\"peek\",\"column\":\"src_ip\",\"entity\":\"zone\"}")));
        assertThrows(IllegalStateException.class, () -> build(base.replace("\"drawer\":\"entity.ip\"",
                "\"drawer\":\"entity.none\"")));
        assertThrows(IllegalStateException.class, () -> build(base.replace("\"order\":10}}",
                "\"order\":10},\"ip2\":{\"title\":\"x\",\"type\":\"ip\",\"fields\":[\"src_ip\"],"
                        + "\"drawer\":\"entity.ip\",\"order\":20}}")));
    }

    // ------------------------------------------------------------------ 도우미

    /** 기본 동작이 동작 목록 안에 있고, 동작 종류가 겹치지 않는다(content.yaml WidgetInteraction). */
    private static void assertInteractionConsistent(JsonObject widget) {
        JsonObject interaction = (JsonObject) at(widget, "interaction");
        List<String> kinds = kinds(interaction);
        assertEquals(kinds.size(), new HashSet<>(kinds).size(), text(widget, "id") + ": 종류마다 하나");
        assertTrue(KINDS.containsAll(kinds));
        for (String target : defaults(interaction)) {
            assertTrue(target == null || kinds.contains(target), text(widget, "id") + ": 기본 " + target);
        }
        for (Json action : ((JsonArray) interaction.find("actions").orElseThrow()).items()) {
            assertTrue(((JsonArray) at(action, "columns")).size() <= WidgetInteractions.MAX_COLUMNS);
        }
    }

    private ContentBoards build(String json) {
        return new ContentBoards(ContentPack.of(json), dictionaries, fields, capabilities, Optional.empty(),
                RegisteredDeviceTypes.UNKNOWN);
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

    private static List<Long> codes(Json array) {
        List<Long> out = new ArrayList<>();
        for (Json item : ((JsonArray) array).items()) {
            out.add(number(item, "code"));
        }
        return out;
    }

    private static List<Boolean> enabled(JsonObject board) {
        return items(board, "views").stream().map(v -> ((JsonBool) at(v, "enabled")).value()).toList();
    }

    private static JsonObject interaction(JsonObject board, String widgetId) {
        return (JsonObject) at(widget(board, widgetId), "interaction");
    }

    private static List<String> kinds(JsonObject interaction) {
        List<String> out = new ArrayList<>();
        for (Json action : ((JsonArray) interaction.find("actions").orElseThrow()).items()) {
            out.add(text(action, "kind"));
        }
        return out;
    }

    /** value, bucket, tile, row 순. 없음은 null. */
    private static List<String> defaults(JsonObject interaction) {
        List<String> out = new ArrayList<>();
        for (String name : List.of("value", "bucket", "tile", "row")) {
            Json value = at(interaction, "defaults", name);
            out.add(value instanceof JsonString s ? s.value() : null);
        }
        return out;
    }

    private static JsonObject action(JsonObject interaction, String kind) {
        for (Json action : ((JsonArray) interaction.find("actions").orElseThrow()).items()) {
            if (text(action, "kind").equals(kind)) {
                return (JsonObject) action;
            }
        }
        throw new AssertionError(kind);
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
        json.writeTo(new dev.clipsplatform.data.query.json.JsonWriter(out));
        return out.toString();
    }
}
