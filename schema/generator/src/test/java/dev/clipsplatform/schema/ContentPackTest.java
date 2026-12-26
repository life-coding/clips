package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 콘텐츠 팩 뜻 검사 (작업 S6, spec/content/README.md §5 V1~V15).
 *
 * <p>spec/content/examples가 통과하는지 보고, 예제를 한 곳씩 고쳐 규칙마다 거절되는지 본다.
 * 모양(JSON Schema) 검사는 spec/verify의 Go 테스트가 한다.
 */
class ContentPackTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static Path examples() {
        return TestSchema.specDir().resolve("content/examples");
    }

    private static FieldIndex index() {
        return FieldIndex.build(TestSchema.registry());
    }

    /** 예제 한 벌(고칠 수 있는 사본). */
    private record Pack(ObjectNode constants, Map<String, JsonNode> widgets, Map<String, JsonNode> boards) {
        ObjectNode widget(String id) {
            return (ObjectNode) widgets.get(id + ".json");
        }

        ObjectNode board(String id) {
            return (ObjectNode) boards.get(id + ".json");
        }

        ContentPack build() {
            return ContentPack.build(constants, widgets, boards, TestSchema.registry(), index());
        }
    }

    private static Pack pack() {
        return new Pack((ObjectNode) Content.read(examples().resolve("constants.json")),
                readDir(examples().resolve("widgets")), readDir(examples().resolve("boards")));
    }

    private static Map<String, JsonNode> readDir(Path dir) {
        Map<String, JsonNode> out = new TreeMap<>();
        try (Stream<Path> files = Files.list(dir)) {
            files.forEach(p -> out.put(Content.fileNameOf(p), Content.read(p)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    private static String rejected(Consumer<Pack> mutate) {
        Pack p = pack();
        mutate.accept(p);
        return assertThrows(IllegalStateException.class, p::build).getMessage();
    }

    private static JsonNode json(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (IOException e) {
            throw new UncheckedIOException(text, e);
        }
    }

    @Test
    @DisplayName("spec/content/examples가 뜻 검사를 통과한다")
    void examplesAreValid() {
        ContentPack pack = assertDoesNotThrow(() -> ContentPack.load(examples(), TestSchema.registry(), index()));
        assertEquals(25, pack.widgetCount()); // S11 예제 8개 + S12: 되돌아보기(NW1)·꼬리표(BH1)·사건 띠(EN1)
        assertEquals(6, pack.boardCount()); // S11-IA: monitor.security(tabs)·entity.ip(drawer) 예제
    }

    @Test
    @DisplayName("V1: 파일 이름이 id와 다르면 거절한다")
    void fileNameMustMatchId() {
        String msg = rejected(p -> p.widget("fw.zone_flows").put("id", "fw.zone_flow"));
        assertTrue(msg.contains("V1"), msg);
    }

    @Test
    @DisplayName("V2: 사전에 없는 카테고리·장비 유형·모듈")
    void scopeNamesMustExist() {
        assertTrue(rejected(p -> p.widget("fw.zone_flows").putObject("scope").put("category", "trafic")).contains("V2"));
        assertTrue(rejected(p -> p.widget("fw.zone_flows").putObject("scope").put("device_type", "FIREWALL")).contains("V2"));
        assertTrue(rejected(p -> p.widget("fw.zone_flows").putObject("scope").put("module", "no_such_module")).contains("V2"));
    }

    @Test
    @DisplayName("V3: 범위 밖 필드, 주입 필드, 별칭을 거절한다")
    void fieldsMustBeInScope() {
        String msg = rejected(p -> p.widget("dashboard.top_attacks").remove("scope"));
        assertTrue(msg.contains("signature") && msg.contains("scope.category"), msg);

        msg = rejected(p -> ((ObjectNode) p.widget("fw.zone_flows").get("source")).set("filter",
                json("[{\"op\":\"eq\",\"field\":\"tenant_id\",\"value\":{\"type\":\"int64\",\"value\":0}}]")));
        assertTrue(msg.contains("SC-N6"), msg);

        String alias = index().entries().values().stream()
                .filter(e -> e.kind() == FieldIndex.Kind.ALIAS).findFirst().orElseThrow().name();
        msg = rejected(p -> ((ObjectNode) p.widget("fw.zone_flows").get("source").get("aggregation"))
                .putArray("fields").add(alias));
        assertTrue(msg.contains("별칭"), msg);
    }

    @Test
    @DisplayName("V4·리터럴 타입: 없는 상수, 필드 타입과 맞지 않는 리터럴")
    void constantsAndLiterals() {
        assertTrue(rejected(p -> ((ObjectNode) p.widget("dashboard.blocked_count").get("source"))
                .set("filter", json("[{\"const_ref\":\"no_such\"}]"))).contains("V4"));
        String msg = rejected(p -> ((ObjectNode) p.constants().get("constants").get("high_severity").get("filter"))
                .set("values", json("[{\"type\":\"string\",\"value\":\"high\"}]")));
        assertTrue(msg.contains("severity"), msg);
    }

    @Test
    @DisplayName("V5·V6: 없는 결과 칸, v0 밖 지표에 alias 없음, 칸 이름 겹침")
    void resultColumns() {
        assertTrue(rejected(p -> ((ArrayNode) p.widget("fw.top_blocked_sources").get("viz").get("columns"))
                .addObject().put("column", "src_port")).contains("V5"));
        assertTrue(rejected(p -> ((ObjectNode) p.widget("fw.zone_flows").get("source").get("aggregation"))
                .set("metrics", json("[{\"op\":\"max\",\"field\":\"bytes\"}]"))).contains("V6"));
        assertTrue(rejected(p -> ((ObjectNode) p.widget("fw.zone_flows").get("source").get("aggregation"))
                .set("metrics", json("[{\"op\":\"count\",\"alias\":\"src_zone\"}]"))).contains("V6"));
        // alias를 적으면 v0 밖 지표도 결과 칸이 정해진다(S7 min·max·avg).
        Pack ok = pack();
        ((ObjectNode) ok.widget("fw.zone_flows").get("source").get("aggregation"))
                .set("metrics", json("[{\"op\":\"count\"},{\"op\":\"max\",\"field\":\"bytes\",\"alias\":\"max_bytes\"}]"));
        assertDoesNotThrow(ok::build);
    }

    @Test
    @DisplayName("V7: 드릴다운 대상·인자·조건")
    void drilldown() {
        assertTrue(rejected(p -> ((ObjectNode) p.widget("fw.top_blocked_sources").get("drilldown").get("target"))
                .put("board", "analysis.nowhere")).contains("V7"));
        assertTrue(rejected(p -> ((ObjectNode) p.widget("fw.top_blocked_sources").get("drilldown").get("pass").get(0))
                .put("to", "src_ip")).contains("V7"));
        String msg = rejected(p -> ((ObjectNode) p.widget("fw.top_blocked_sources").get("drilldown")).remove("pass"));
        assertTrue(msg.contains("필수 인자"), msg);
        assertTrue(rejected(p -> ((ObjectNode) p.widget("fw.top_blocked_sources").get("drilldown"))
                .set("filter", json("[{\"const_ref\":\"high_severity\"}]"))).contains("V7"));
        assertTrue(rejected(p -> ((ObjectNode) p.widget("dashboard.top_attacks").get("drilldown"))
                .put("time", "clicked_bucket")).contains("V7"));
        assertTrue(rejected(p -> ((ObjectNode) p.widget("dashboard.top_attacks").get("drilldown"))
                .set("target", json("{\"screen\":\"log_detail\"}"))).contains("V7"));
    }

    @Test
    @DisplayName("V8: 배치 겹침·없는 위젯·장비 고르개·메뉴 자리·장비 유형·인자 타입")
    void boards() {
        assertTrue(rejected(p -> ((ObjectNode) p.board("monitor.firewall").get("layout").get("items").get(1))
                .put("y", 2)).contains("겹친다"));
        assertTrue(rejected(p -> ((ObjectNode) p.board("monitor.firewall").get("layout").get("items").get(1))
                .put("widget", "fw.nothing")).contains("V8"));
        assertTrue(rejected(p -> p.board("monitor.firewall").remove("device_types")).contains("device_selector"));
        assertTrue(rejected(p -> ((ObjectNode) p.board("monitor.ips").get("menu")).put("order", 20)).contains("같은 자리"));
        assertTrue(rejected(p -> p.widget("fw.zone_flows").putObject("scope").put("category", "traffic").put("device_type", "DDOS")).contains("V8"));
        assertTrue(rejected(p -> ((ObjectNode) p.board("analysis.target").get("params").get(0))
                .put("type", "string")).contains("V8"));
    }

    @Test
    @DisplayName("V9: 모르는 기능 이름")
    void requires() {
        assertTrue(rejected(p -> p.widget("fw.zone_flows").putArray("requires").add("ir.metric.median")).contains("V9"));
        assertTrue(rejected(p -> p.widget("fw.zone_flows").putArray("requires").add("store.category.nope")).contains("V9"));
        Pack ok = pack();
        ok.widget("fw.zone_flows").putArray("requires").add("ir.metric.max").add("store.category.traffic");
        assertDoesNotThrow(ok::build);
    }

    @Test
    @DisplayName("V5: row_filter 칸이 원천 결과에 있어야 한다")
    void rowFilterColumn() {
        assertTrue(rejected(p -> ((ObjectNode) p.widget("fw.top_blocked_sources").get("viz"))
                .set("row_filter", json("{\"column\":\"phases\",\"equals\":1}"))).contains("row_filter"));
        Pack ok = pack();
        ((ObjectNode) ok.widget("fw.top_blocked_sources").get("viz"))
                .set("row_filter", json("{\"column\":\"src_country\",\"in\":[\"KR\",\"US\"]}"));
        assertDoesNotThrow(ok::build);
    }

    @Test
    @DisplayName("V10: 그리는 법과 원천이 맞지 않는다")
    void vizMatchesSource() {
        assertTrue(rejected(p -> p.widget("dashboard.top_attacks").set("viz",
                json("{\"kind\":\"line\",\"measures\":[{\"column\":\"count\"}]}"))).contains("V10"));
        assertTrue(rejected(p -> p.widget("fw.allow_deny_trend").set("viz",
                json("{\"kind\":\"top_table\",\"columns\":[{\"column\":\"count\"}]}"))).contains("V10"));
        assertTrue(rejected(p -> ((ObjectNode) p.widget("fw.allow_deny_trend").get("source"))
                .put("compare", "previous_period")).contains("V10"));
        assertTrue(rejected(p -> p.widget("ips.high_severity_feed").set("viz",
                json("{\"kind\":\"stat\",\"value\":{\"column\":\"severity\"}}"))).contains("V10"));
    }

    // ------------------------------------------------------------------ 원천 attacks (S8 → A14)

    /** 위젯을 모든 화면·보기의 배치에서 뺀다. */
    private static void unplace(Pack p, String widgetId) {
        for (JsonNode board : p.boards().values()) {
            java.util.List<JsonNode> layouts = new java.util.ArrayList<>();
            layouts.add(board.path("layout"));
            board.path("views").forEach(v -> layouts.add(v.path("layout")));
            for (JsonNode layout : layouts) {
                java.util.Iterator<JsonNode> it = layout.path("items").iterator();
                while (it.hasNext()) {
                    if (widgetId.equals(it.next().path("widget").asText())) {
                        it.remove();
                    }
                }
            }
        }
    }

    /** 예제 위젯 하나를 공격 행 위젯으로 바꾼다(dashboard.top_attacks 자리). */
    private static void attacksWidget(Pack p, String source) {
        ObjectNode w = p.widget("dashboard.top_attacks");
        w.remove("scope");
        w.set("source", json(source));
        w.set("viz", json("{\"kind\":\"top_table\",\"columns\":[{\"column\":\"zone\"},{\"column\":\"count\"}]}"));
        w.set("drilldown", json("{\"target\":{\"screen\":\"search\"},\"pass\":[{\"column\":\"zone\",\"to\":\"zone\"}]}"));
    }

    private static final String ATTACKS_BY_ZONE = "{\"kind\":\"stats\",\"from\":\"attacks\","
            + "\"filter\":[{\"op\":\"eq\",\"field\":\"attack_state\",\"value\":{\"type\":\"string\",\"value\":\"open\"}}],"
            + "\"aggregation\":{\"kind\":\"group_by\",\"fields\":[\"zone\"],\"metrics\":[{\"op\":\"count\"}],\"limit\":10}}";

    @Test
    @DisplayName("A14 V3: from attacks는 spec/ir/sources.json 필드만 쓰고, scope.category·module을 거절한다")
    void attacksSourceFields() {
        Pack ok = pack();
        attacksWidget(ok, ATTACKS_BY_ZONE);
        assertDoesNotThrow(ok::build);

        // 레코드 필드(event_time·signature)는 공격 행에 없다.
        String msg = rejected(p -> attacksWidget(p, ATTACKS_BY_ZONE.replace("[\"zone\"]", "[\"signature\"]")));
        assertTrue(msg.contains("sources.json") && msg.contains("signature"), msg);
        msg = rejected(p -> {
            attacksWidget(p, ATTACKS_BY_ZONE);
            p.widget("dashboard.top_attacks").putObject("scope").put("category", "ddos");
        });
        assertTrue(msg.contains("§4.11") && msg.contains("category"), msg);
        msg = rejected(p -> {
            attacksWidget(p, ATTACKS_BY_ZONE);
            p.widget("dashboard.top_attacks").putObject("scope").put("module", "bridgePort");
        });
        assertTrue(msg.contains("module"), msg);
        // device_type은 공격 행에 있으므로 된다.
        Pack typed = pack();
        attacksWidget(typed, ATTACKS_BY_ZONE);
        typed.widget("dashboard.top_attacks").putObject("scope").put("device_type", "DDOS");
        typed.widget("dashboard.top_attacks").put("group", "device_type"); // V17
        unplace(typed, "dashboard.top_attacks"); // 통합 보기에 둔 자리(V17)를 뺀다
        assertDoesNotThrow(typed::build);
        // 리터럴 타입은 sources.json의 타입으로 본다(attack_events int64).
        msg = rejected(p -> attacksWidget(p, ATTACKS_BY_ZONE.replace(
                "\"field\":\"attack_state\",\"value\":{\"type\":\"string\"", "\"field\":\"attack_events\",\"value\":{\"type\":\"string\"")));
        assertTrue(msg.contains("attack_events"), msg);
        // 모르는 원천은 조용히 레코드로 읽지 않는다.
        assertTrue(rejected(p -> attacksWidget(p, ATTACKS_BY_ZONE.replace("\"attacks\"", "\"sessions\""))).contains("sessions"));
    }

    @Test
    @DisplayName("V10: 원천의 aggregation_kinds(sources.json)를 따른다 — attacks는 S13부터 time_series를 받고, entities는 받지 않는다")
    void sourceTimeSeriesFollowsSourcesJson() {
        Pack ok = pack();
        ObjectNode w = ok.widget("fw.allow_deny_trend");
        w.remove("scope");
        ((ObjectNode) w.get("source")).put("from", "attacks");
        ((ObjectNode) w.get("source").get("aggregation")).remove("group_by");
        ((ObjectNode) w.get("source").get("aggregation")).remove("limit");
        ((ObjectNode) w.get("viz")).remove("series");
        w.set("drilldown", json("{\"actions\":[{\"kind\":\"time_zoom\"}],\"target\":{\"screen\":\"search\"}}"));
        assertDoesNotThrow(ok::build);
        String msg = rejected(p -> {
            ObjectNode e = p.widget("fw.allow_deny_trend");
            e.remove("scope");
            ((ObjectNode) e.get("source")).put("from", "entities");
            ((ObjectNode) e.get("source").get("aggregation")).remove("group_by");
        });
        assertTrue(msg.contains("time_series") && msg.contains("V10"), msg);
    }

    @Test
    @DisplayName("A14 V7: 공격 행 위젯의 검색 드릴다운은 레코드 이름으로, log_detail은 안 된다")
    void attacksSourceDrilldown() {
        assertTrue(rejected(p -> {
            attacksWidget(p, ATTACKS_BY_ZONE);
            ((ObjectNode) p.widget("dashboard.top_attacks").get("drilldown").get("pass").get(0)).put("to", "attack_state");
        }).contains("attack_state"));
        assertTrue(rejected(p -> {
            attacksWidget(p, "{\"kind\":\"search\",\"from\":\"attacks\",\"limit\":5,\"fields\":[\"zone\",\"attack_id\"]}");
            ObjectNode w = p.widget("dashboard.top_attacks");
            w.set("viz", json("{\"kind\":\"list\",\"columns\":[{\"column\":\"zone\"}]}"));
            w.set("drilldown", json("{\"target\":{\"screen\":\"log_detail\"}}"));
        }).contains("log_detail"));
    }

    // ------------------------------------------------------------------ 화면 인자 범위 (S8 §4.10 → A14)

    /** analysis.target 인자 ip의 필드를 바꾼다. */
    private static void ipFields(Pack p, String... fields) {
        ArrayNode list = ((ObjectNode) p.board("analysis.target").get("params").get(0)).putArray("fields");
        for (String f : fields) {
            list.add(f);
        }
    }

    @Test
    @DisplayName("A14 V8 ①②: 인자 필드는 어떤 위젯 하나 이상이 쓸 수 있고 타입이 맞아야 한다")
    void paramFieldsMustBeUsable() {
        String msg = rejected(p -> ipFields(p, "src_ip", "no_such_ip"));
        assertTrue(msg.contains("no_such_ip") && msg.contains("§4.10 ②"), msg);
        msg = rejected(p -> ipFields(p, "src_ip", "tenant_id"));
        assertTrue(msg.contains("SC-N6"), msg);
    }

    @Test
    @DisplayName("A14 V8 ③④: 적용 필드가 비는 자리는 ignore_params에 적어야 하고, 그 이름은 화면 인자다")
    void paramScopeAndIgnoreParams() {
        // 공격 행 위젯을 대상 조사 화면에 두면 인자 ip(src_ip·dst_ip)를 쓸 수 없다.
        Consumer<Pack> place = p -> {
            attacksWidget(p, ATTACKS_BY_ZONE);
            ((ArrayNode) p.board("analysis.target").get("layout").get("items"))
                    .add(json("{\"widget\":\"dashboard.top_attacks\",\"x\":0,\"y\":40,\"w\":12,\"h\":2}"));
        };
        String msg = rejected(place);
        assertTrue(msg.contains("ignore_params") && msg.contains("§4.10 ③"), msg);

        Pack ok = pack();
        place.accept(ok);
        ArrayNode items = (ArrayNode) ok.board("analysis.target").get("layout").get("items");
        ((ObjectNode) items.get(items.size() - 1)).putArray("ignore_params").add("ip");
        assertDoesNotThrow(ok::build);

        msg = rejected(p -> {
            place.accept(p);
            ArrayNode it = (ArrayNode) p.board("analysis.target").get("layout").get("items");
            ((ObjectNode) it.get(it.size() - 1)).putArray("ignore_params").add("addr");
        });
        assertTrue(msg.contains("§4.10 ④"), msg);
    }

    @Test
    @DisplayName("A14 V3: 화면 filter는 배치된 모든 위젯이 쓸 수 있는 이름만")
    void boardFilterMustSuitEveryWidget() {
        Consumer<Pack> place = p -> {
            attacksWidget(p, ATTACKS_BY_ZONE);
            ArrayNode items = (ArrayNode) p.board("analysis.target").get("layout").get("items");
            items.add(json("{\"widget\":\"dashboard.top_attacks\",\"x\":0,\"y\":40,\"w\":12,\"h\":2,\"ignore_params\":[\"ip\"]}"));
        };
        // action은 공통 필드지만 공격 행에는 없다.
        String msg = rejected(p -> {
            place.accept(p);
            p.board("analysis.target").set("filter",
                    json("[{\"op\":\"eq\",\"field\":\"action\",\"value\":{\"type\":\"string\",\"value\":\"deny\"}}]"));
        });
        assertTrue(msg.contains("action"), msg);
        // device_id는 양쪽에 있다.
        Pack ok = pack();
        place.accept(ok);
        ok.board("analysis.target").set("filter",
                json("[{\"op\":\"eq\",\"field\":\"device_id\",\"value\":{\"type\":\"int64\",\"value\":7}}]"));
        assertDoesNotThrow(ok::build);
    }

    // ------------------------------------------------------------------ 계산한 칸·장비 상태 타일 (S10)

    private static ObjectNode ratioTerm(Pack p, String widget, String term) {
        return (ObjectNode) p.widget(widget).get("viz").get("derive").get("columns").get(0).get(term);
    }

    @Test
    @DisplayName("S10 V13: derive가 가리키는 칸·상수, 계산한 칸 이름, per, rate")
    void derive() {
        // 그리는 법은 계산한 표(per + 계산한 칸)를 본다 — 원천 칸 action은 stat에서 보이지 않는다.
        assertTrue(rejected(p -> ((ObjectNode) p.widget("fw.block_ratio").get("viz").get("value"))
                .put("column", "action")).contains("V5"));
        assertTrue(rejected(p -> ratioTerm(p, "fw.block_ratio", "numerator").put("column", "sum_bytes")).contains("V5"));
        assertTrue(rejected(p -> ratioTerm(p, "fw.block_ratio", "numerator")
                .set("where", json("{\"column\":\"severity\",\"equals\":4}"))).contains("V5"));
        assertTrue(rejected(p -> ratioTerm(p, "fw.block_ratio", "numerator")
                .set("where", json("{\"const_ref\":\"no_such\"}"))).contains("V4"));
        // 상수의 필드가 결과 칸이 아니다(high_severity = severity).
        assertTrue(rejected(p -> ratioTerm(p, "fw.block_ratio", "numerator")
                .set("where", json("{\"const_ref\":\"high_severity\"}"))).contains("severity"));
        // 계산한 칸 이름이 원천 칸과 겹친다.
        assertTrue(rejected(p -> ((ObjectNode) p.widget("fw.block_ratio").get("viz").get("derive").get("columns").get(0))
                .put("name", "count")).contains("V13"));
        // 시계열인데 per에 bucket_start가 없다.
        assertTrue(rejected(p -> ((ObjectNode) p.widget("fw.block_ratio_trend").get("viz").get("derive"))
                .putArray("per").add("action")).contains("bucket_start"));
        // 조건 칸을 per에 두면 비율이 늘 0 또는 1이다.
        assertTrue(rejected(p -> ((ObjectNode) p.widget("fw.block_ratio_trend").get("viz").get("derive"))
                .putArray("per").add("bucket_start").add("action")).contains("V13"));
        // 비율에 rate를 쓰지 않는다.
        assertTrue(rejected(p -> ((ObjectNode) p.widget("fw.block_ratio_trend").get("viz").get("measures").get(0))
                .putObject("rate").put("multiplier", 1)).contains("rate"));
        // top_n은 분모가 틀린다.
        assertTrue(rejected(p -> ((ObjectNode) p.widget("fw.block_ratio").get("source")).set("aggregation",
                json("{\"kind\":\"top_n\",\"field\":\"action\",\"limit\":10}"))).contains("top_n"));
        // 조건 없는 칸 비율, 행 조건, 계열을 per에 둔 선은 된다.
        Pack ok = pack();
        ratioTerm(ok, "fw.block_ratio", "numerator").set("where", json("{\"column\":\"action\",\"in\":[\"deny\"]}"));
        ObjectNode trend = (ObjectNode) ok.widget("fw.block_ratio_trend").get("viz");
        ((ObjectNode) trend.get("derive")).set("per", json("[\"bucket_start\"]"));
        assertDoesNotThrow(ok::build);
    }

    @Test
    @DisplayName("S10 V10: 장비 상태 원천의 숫자 타일은 row_count, stat의 row_filter는 장비 상태 원천에만")
    void deviceStatusTile() {
        assertTrue(rejected(p -> ((ObjectNode) p.widget("dashboard.disconnected_count").get("viz").get("value"))
                .put("column", "eps")).contains("row_count"));
        assertTrue(rejected(p -> p.widget("dashboard.blocked_count").set("viz",
                json("{\"kind\":\"stat\",\"value\":{\"column\":\"count\"},\"row_filter\":{\"column\":\"count\",\"equals\":1}}")))
                .contains("V10"));
        Pack ok = pack();
        ((ObjectNode) ok.widget("dashboard.disconnected_count").get("viz"))
                .set("row_filter", json("{\"column\":\"state\",\"in\":[\"stale\",\"never\"]}"));
        assertDoesNotThrow(ok::build);
        assertTrue(rejected(p -> ((ObjectNode) p.widget("dashboard.disconnected_count").get("viz"))
                .set("row_filter", json("{\"column\":\"zone\",\"equals\":\"a\"}"))).contains("V5"));
    }

    // ------------------------------------------------------------------ 기준선·값별 드릴다운 (A16)

    private static ObjectNode refLine(Pack p) {
        return (ObjectNode) p.widget("fw.block_ratio_trend").get("viz").get("ref_lines").get(0);
    }

    @Test
    @DisplayName("A16 V14: 기준선 칸은 원천 결과 칸, measure는 그리는 값, side는 mirror_area에만")
    void refLines() {
        String msg = rejected(p -> {
            refLine(p).remove("value");
            refLine(p).put("column", "threshold");
        });
        assertTrue(msg.contains("V14"), msg);
        // 계산한 칸은 질의 결과가 아니다 — 기준선은 장비가 보낸 값을 그대로 그린다.
        msg = rejected(p -> {
            refLine(p).remove("value");
            refLine(p).put("column", "block_ratio");
        });
        assertTrue(msg.contains("V14"), msg);
        msg = rejected(p -> refLine(p).put("measure", "count"));
        assertTrue(msg.contains("V14") && msg.contains("measure"), msg);
        msg = rejected(p -> refLine(p).put("side", "up"));
        assertTrue(msg.contains("V14") && msg.contains("mirror_area"), msg);
        Pack ok = pack();
        refLine(ok).remove("value");
        refLine(ok).put("column", "count").put("measure", "block_ratio");
        assertDoesNotThrow(ok::build);
    }

    private static ObjectNode routes(Pack p) {
        return (ObjectNode) p.widget("dashboard.device_type_activity").get("drilldown").get("routes");
    }

    private static ObjectNode routeCase(Pack p, int i) {
        return (ObjectNode) routes(p).get("cases").get(i);
    }

    @Test
    @DisplayName("A16 V15: routes 칸·값 겹침·경우마다 V7·장비 유형 이름·대상 화면 device_types")
    void drilldownRoutes() {
        String msg = rejected(p -> routes(p).put("column", "zone"));
        assertTrue(msg.contains("V5"), msg);
        msg = rejected(p -> routeCase(p, 1).put("equals", "NGFW"));
        assertTrue(msg.contains("V15") && msg.contains("겹친다"), msg);
        msg = rejected(p -> {
            routeCase(p, 1).remove("equals");
            routeCase(p, 1).set("in", json("[\"IPS\", \"NGFW\"]"));
        });
        assertTrue(msg.contains("V15") && msg.contains("겹친다"), msg);
        msg = rejected(p -> routeCase(p, 0).put("equals", "XTG"));
        assertTrue(msg.contains("V15") && msg.contains("XTG"), msg);
        msg = rejected(p -> routeCase(p, 0).put("equals", 1));
        assertTrue(msg.contains("V15"), msg);
        // IPS는 monitor.firewall(device_types [NGFW])에서 늘 빈 화면이다.
        msg = rejected(p -> routeCase(p, 1).set("target", json("{\"board\":\"monitor.firewall\"}")));
        assertTrue(msg.contains("V15") && msg.contains("device_types"), msg);
        // 경우마다 V7: 없는 화면, 화면에 없는 인자, 검색이 아닌데 filter, 필수 인자 빠짐.
        assertTrue(rejected(p -> routeCase(p, 0).set("target", json("{\"board\":\"analysis.nowhere\"}"))).contains("V7"));
        assertTrue(rejected(p -> routeCase(p, 0).set("pass", json("[{\"column\":\"action\",\"to\":\"action\"}]")))
                .contains("V7"));
        assertTrue(rejected(p -> routeCase(p, 0).set("filter", json("[{\"const_ref\":\"blocked_action\"}]")))
                .contains("V7"));
        msg = rejected(p -> routeCase(p, 0).set("target", json("{\"board\":\"analysis.target\"}")));
        assertTrue(msg.contains("필수 인자"), msg);
        // 경우의 pass 칸도 그린 표에 있어야 한다.
        assertTrue(rejected(p -> {
            routeCase(p, 0).set("target", json("{\"screen\":\"search\"}"));
            routeCase(p, 0).set("pass", json("[{\"column\":\"zone\",\"to\":\"zone\"}]"));
        }).contains("V5"));
        // 장비 유형이 아닌 칸이면 사전 검사를 하지 않는다. 검색 대상의 경우는 자기 pass·filter를 쓴다.
        Pack ok = pack();
        routes(ok).put("column", "action");
        routeCase(ok, 0).put("equals", "deny").set("target", json("{\"screen\":\"search\"}"));
        routeCase(ok, 0).set("filter", json("[{\"const_ref\":\"blocked_action\"}]"));
        routeCase(ok, 1).remove("equals");
        routeCase(ok, 1).set("in", json("[\"allow\", \"drop\"]"));
        routeCase(ok, 1).set("target", json("{\"screen\":\"monitor.devices\"}"));
        assertDoesNotThrow(ok::build);
    }

    // ------------------------------------------------------------------ S11-IA (A17): V16~V20

    private static ObjectNode view(Pack p, String board, int i) {
        return (ObjectNode) p.board(board).get("views").get(i);
    }

    private static ObjectNode viewItem(Pack p, String board, int view, int item) {
        return (ObjectNode) view(p, board, view).get("layout").get("items").get(item);
    }

    private static ObjectNode drill(Pack p, String widget) {
        return (ObjectNode) p.widget(widget).get("drilldown");
    }

    private static ObjectNode entity(Pack p, String kind) {
        return (ObjectNode) p.constants().get("entities").get(kind);
    }

    /** 예제의 monitor 구역을 탭 보드로 바꾼다(J39): 보안 관제(tabs)는 메뉴에서 빼고, 방화벽·IPS 화면을 장비 유형 탭으로. */
    private static void tabSection(Pack p) {
        p.board("monitor.security").remove("menu");
        ((ObjectNode) p.board("monitor.firewall").get("menu")).put("tab", "firewall").put("tab_label", "방화벽");
        ((ObjectNode) p.board("monitor.ips").get("menu")).put("tab", "ips").put("tab_label", "IPS");
    }

    @Test
    @DisplayName("V34: 탭 보드 — 구역에 섞지 않음, 같은 탭의 글자·유형 일치, 탭에 badge 하나·stat, global 없음, 유형 탭은 글자·유형 필수")
    void tabBoards() {
        Pack ok = pack();
        tabSection(ok);
        ok.board("monitor.ips").putObject("badge").put("widget", "fw.block_ratio").put("tone", "warning");
        assertDoesNotThrow(ok::build);

        String msg = rejected(p -> ((ObjectNode) p.board("monitor.firewall").get("menu")).put("tab", "firewall").put("tab_label", "방화벽"));
        assertTrue(msg.contains("V34") && msg.contains("섞였다"), msg);
        msg = rejected(p -> {
            tabSection(p);
            ((ObjectNode) p.board("monitor.ips").get("menu")).put("tab", "firewall");
        });
        assertTrue(msg.contains("V34") && msg.contains("같은 탭"), msg);
        msg = rejected(p -> {
            tabSection(p);
            p.board("monitor.firewall").putObject("badge").put("widget", "fw.allow_deny_trend").put("tone", "info");
        });
        assertTrue(msg.contains("V34") && msg.contains("stat"), msg);
        msg = rejected(p -> {
            tabSection(p);
            ((ObjectNode) p.board("monitor.firewall").get("layout").get("items").get(0)).put("global", true);
        });
        assertTrue(msg.contains("global"), msg);
        msg = rejected(p -> {
            tabSection(p);
            ((ObjectNode) p.board("monitor.firewall").get("menu")).remove("tab_label");
        });
        assertTrue(msg.contains("V34") && msg.contains("tab_label"), msg);
        msg = rejected(p -> {
            tabSection(p);
            p.board("monitor.ips").remove("device_types");
            p.board("monitor.ips").remove("device_selector");
        });
        assertTrue(msg.contains("V34") && msg.contains("device_types"), msg);
    }

    @Test
    @DisplayName("V34(T4): 같은 구역의 통합 탭과 장비 유형 탭에 같은 위젯을 두지 않는다")
    void tabOverlap() {
        Pack ok = pack();
        tabSection(ok);
        ObjectNode ipsMenu = (ObjectNode) ok.board("monitor.ips").get("menu");
        ipsMenu.put("tab", "overview").remove("tab_label");
        ((ObjectNode) ok.board("monitor.ips").get("layout").get("items").get(0)).put("widget", "dashboard.week_heatmap");
        assertDoesNotThrow(ok::build);

        String msg = rejected(p -> {
            tabSection(p);
            ((ObjectNode) p.board("monitor.ips").get("menu")).put("tab", "overview").remove("tab_label");
            ((ObjectNode) p.board("monitor.ips").get("layout").get("items").get(0)).put("widget", "dashboard.week_heatmap");
            ObjectNode copy = ((ObjectNode) p.board("monitor.ips").get("layout").get("items").get(0)).deepCopy();
            copy.put("y", 100);
            ((com.fasterxml.jackson.databind.node.ArrayNode) p.board("monitor.firewall").get("layout").get("items")).add(copy);
        });
        assertTrue(msg.contains("V34") && msg.contains("통합 탭") && msg.contains("dashboard.week_heatmap"), msg);
    }

    @Test
    @DisplayName("V16: 통합 보기 하나·가장 작은 order, 보기 ID·order 유일, 보기 유형 ⊆ 화면 유형, badge = stat, 대상 보기가 있다, 모양과 배치")
    void views() {
        String msg = rejected(p -> view(p, "monitor.security", 1).put("group", "integrated").remove("device_types"));
        assertTrue(msg.contains("V16") && msg.contains("통합 보기가 둘"), msg);
        msg = rejected(p -> view(p, "monitor.security", 0).put("order", 50));
        assertTrue(msg.contains("V16") && msg.contains("가장 작아야"), msg);
        msg = rejected(p -> view(p, "dashboard.overview", 2).put("id", "firewall"));
        assertTrue(msg.contains("V16") && msg.contains("두 번"), msg);
        msg = rejected(p -> view(p, "monitor.security", 2).put("order", 20));
        assertTrue(msg.contains("V16") && msg.contains("order"), msg);
        msg = rejected(p -> {
            p.board("dashboard.overview").putArray("device_types").add("NGFW").add("IPS");
            view(p, "dashboard.overview", 1).putArray("device_types").add("DDOS");
        });
        assertTrue(msg.contains("V16") && msg.contains("화면의 device_types"), msg);
        msg = rejected(p -> view(p, "dashboard.overview", 1).putArray("device_types").add("FIREWALL"));
        assertTrue(msg.contains("V16") && msg.contains("FIREWALL"), msg);
        msg = rejected(p -> ((ObjectNode) view(p, "monitor.security", 2).get("badge")).put("widget", "ips.high_severity_feed"));
        assertTrue(msg.contains("V16") && msg.contains("stat"), msg);
        msg = rejected(p -> ((ObjectNode) drill(p, "dashboard.device_type_activity").get("routes").get("cases").get(0)
                .get("target")).put("view", "nope"));
        assertTrue(msg.contains("V16") && msg.contains("nope"), msg);
        msg = rejected(p -> ((ObjectNode) drill(p, "dashboard.device_type_activity").get("routes").get("cases").get(0)
                .get("target")).put("board", "analysis.target").put("view", "firewall"));
        assertTrue(msg.contains("tabs·selector"), msg);
        // 보기마다 V8(격자·겹침·위젯).
        msg = rejected(p -> viewItem(p, "monitor.security", 1, 1).put("y", 0));
        assertTrue(msg.contains("겹친다") && msg.contains("views.firewall"), msg);
        msg = rejected(p -> viewItem(p, "monitor.security", 1, 1).put("widget", "fw.nope"));
        assertTrue(msg.contains("없는 위젯"), msg);
        // 모양: tabs·selector는 views만, page·drawer는 layout만. global은 보기의 자리에만.
        msg = rejected(p -> p.board("monitor.security").set("layout", view(p, "monitor.security", 0).get("layout")));
        assertTrue(msg.contains("V16"), msg);
        msg = rejected(p -> p.board("analysis.target").put("presentation", "tabs"));
        assertTrue(msg.contains("V16"), msg);
        msg = rejected(p -> ((ObjectNode) p.board("analysis.target").get("layout").get("items").get(0)).put("global", true));
        assertTrue(msg.contains("V16") && msg.contains("global"), msg);
        // IPS 보기의 유형으로 보면 DDOS는 늘 빈 화면이다(V15를 보기 단위로).
        msg = rejected(p -> ((ObjectNode) drill(p, "dashboard.device_type_activity").get("routes").get("cases").get(1))
                .put("equals", "NGFW").set("target", json("{\"board\":\"monitor.security\",\"view\":\"firewall\"}")));
        assertTrue(msg.contains("V15"), msg); // 값이 겹친다
        Pack ok = pack();
        ((ObjectNode) drill(ok, "dashboard.device_type_activity").get("routes").get("cases").get(1))
                .set("target", json("{\"board\":\"monitor.security\",\"view\":\"overview\"}"));
        assertDoesNotThrow(ok::build, "통합 보기는 유형으로 거르지 않으므로 어느 유형이든 된다");
    }

    @Test
    @DisplayName("V17: scope.device_type ⇒ group device_type, 통합 위젯은 유형 보기에 global로만, 유형별 위젯은 통합 보기에 두지 않는다")
    void groups() {
        String msg = rejected(p -> p.widget("fw.top_blocked_sources").put("group", "any")
                .putObject("scope").put("category", "traffic").put("device_type", "NGFW"));
        assertTrue(msg.contains("V17"), msg);
        msg = rejected(p -> viewItem(p, "dashboard.overview", 1, 0).remove("global"));
        assertTrue(msg.contains("V17") && msg.contains("global"), msg);
        msg = rejected(p -> ((com.fasterxml.jackson.databind.node.ArrayNode) view(p, "monitor.security", 0)
                .get("layout").get("items")).add(json("{\"widget\":\"fw.top_blocked_sources\",\"x\":0,\"y\":6,\"w\":6,\"h\":4}")));
        assertTrue(msg.contains("V17") && msg.contains("통합 보기"), msg);
        // 갈래가 없으면 scope로 읽는다(옛 위젯): 범위 없는 위젯은 any라 어디든 된다.
        Pack ok = pack();
        ok.widget("dashboard.top_attacks").remove("group");
        assertDoesNotThrow(ok::build);
    }

    @Test
    @DisplayName("V18: 종류마다 하나, default ∈ 동작(묵시 포함), 칸은 필드 칸, conditions는 stat에만, peek 개체, open·time_zoom·expand 자리")
    void actions() {
        String msg = rejected(p -> ((com.fasterxml.jackson.databind.node.ArrayNode) drill(p, "fw.top_blocked_sources")
                .get("actions")).add(json("{\"kind\":\"filter\"}")));
        assertTrue(msg.contains("V18") && msg.contains("두 번"), msg);
        msg = rejected(p -> drill(p, "fw.top_blocked_sources").put("default", "time_zoom"));
        assertTrue(msg.contains("V18") && msg.contains("default"), msg);
        msg = rejected(p -> ((ObjectNode) drill(p, "ips.high_severity_feed").get("actions").get(1))
                .set("columns", json("[\"event_time\"]")));
        assertTrue(msg.contains("V18") && msg.contains("필드 칸"), msg);
        msg = rejected(p -> ((ObjectNode) drill(p, "fw.top_blocked_sources").get("actions").get(0))
                .set("columns", json("[\"count\"]")));
        assertTrue(msg.contains("V18") && msg.contains("필드 칸"), msg);
        msg = rejected(p -> ((ObjectNode) drill(p, "fw.top_blocked_sources").get("actions").get(0))
                .set("conditions", json("[{\"const_ref\":\"blocked_action\"}]")));
        assertTrue(msg.contains("V18") && msg.contains("stat"), msg);
        msg = rejected(p -> ((ObjectNode) drill(p, "dashboard.high_severity_count").get("actions").get(0))
                .set("conditions", json("[{\"op\":\"exists\",\"field\":\"severity\"}]")));
        assertTrue(msg.contains("V18") && msg.contains("eq·in"), msg);
        msg = rejected(p -> ((ObjectNode) drill(p, "dashboard.high_severity_count").get("actions").get(0)).remove("conditions"));
        assertTrue(msg.contains("V18") && msg.contains("conditions"), msg);
        msg = rejected(p -> ((ObjectNode) drill(p, "fw.top_blocked_sources").get("actions").get(2)).put("column", "src_country"));
        assertTrue(msg.contains("V18") && msg.contains("개체 사전"), msg);
        msg = rejected(p -> ((ObjectNode) drill(p, "ips.high_severity_feed").get("actions").get(3)).put("entity", "zone"));
        assertTrue(msg.contains("V18") && msg.contains("zone"), msg);
        msg = rejected(p -> drill(p, "dashboard.top_attacks").set("actions", json("[{\"kind\":\"open\"}]")));
        assertTrue(msg.contains("V18") && msg.contains("open"), msg);
        msg = rejected(p -> ((com.fasterxml.jackson.databind.node.ArrayNode) drill(p, "fw.top_blocked_sources")
                .get("actions")).add(json("{\"kind\":\"time_zoom\"}")));
        assertTrue(msg.contains("V18") && msg.contains("time_zoom"), msg);
        msg = rejected(p -> ((com.fasterxml.jackson.databind.node.ArrayNode) drill(p, "fw.top_blocked_sources")
                .get("actions")).add(json("{\"kind\":\"expand\"}")));
        assertTrue(msg.contains("V18") && msg.contains("expand"), msg);
        // 묵시 동작: 조치(action) 칸은 개체가 아니라 peek이 없다. 시계열이라 time_zoom은 있다.
        msg = rejected(p -> drill(p, "fw.allow_deny_trend").put("default", "peek"));
        assertTrue(msg.contains("V18") && msg.contains("묵시"), msg);
        Pack ok = pack();
        drill(ok, "fw.allow_deny_trend").put("default", "time_zoom");
        assertDoesNotThrow(ok::build);
    }

    @Test
    @DisplayName("V18 개체 칸(G7·SS-D22, J46): 개체 칸이 있으면 peek이 있고 기본이 거르기가 아니다 — 새 위젯이 어기면 실패")
    void entityColumnsDefaultToPeek() {
        // 개체 칸(src_ip)이 있는 표의 기본을 거르기로 두면 실패.
        String msg = rejected(p -> drill(p, "fw.top_blocked_sources").put("default", "filter"));
        assertTrue(msg.contains("V18") && msg.contains("G7") && msg.contains("src_ip"), msg);
        msg = rejected(p -> drill(p, "fw.top_blocked_sources").put("default", "exclude"));
        assertTrue(msg.contains("G7") && msg.contains("exclude"), msg);
        // default를 빼면 §4.18 표로 filter가 되므로 실패.
        msg = rejected(p -> drill(p, "fw.top_blocked_sources").remove("default"));
        assertTrue(msg.contains("G7") && msg.contains("filter"), msg);
        // 개체 칸이 있는데 peek 동작이 없으면 실패.
        msg = rejected(p -> {
            drill(p, "fw.top_blocked_sources").put("default", "open");
            ((com.fasterxml.jackson.databind.node.ArrayNode) drill(p, "fw.top_blocked_sources").get("actions")).remove(2);
        });
        assertTrue(msg.contains("G7") && msg.contains("peek 동작이 없다"), msg);
        // 행 기본(expand)·이동(open)은 된다 — 거르기만 막는다.
        Pack ok = pack();
        drill(ok, "ips.high_severity_feed").put("default", "expand");
        drill(ok, "fw.top_blocked_sources").put("default", "open");
        assertDoesNotThrow(ok::build);
        // 개체 칸이 없는 위젯(범주 칸만)은 거르기가 기본이어도 된다.
        Pack category = pack();
        drill(category, "fw.allow_deny_trend").put("default", "filter");
        assertDoesNotThrow(category::build);
    }

    @Test
    @DisplayName("V19: 필드는 종류 하나에, 색인·원천 칸에 있고 타입이 맞는다, drawer·page 화면의 모양과 인자")
    void entities() {
        String msg = rejected(p -> ((ObjectNode) p.constants().get("entities")).set("ip2",
                json("{\"title\":\"x\",\"type\":\"ip\",\"fields\":[\"src_ip\"],\"drawer\":\"entity.ip\",\"order\":20}")));
        assertTrue(msg.contains("V19") && msg.contains("src_ip"), msg);
        msg = rejected(p -> ((com.fasterxml.jackson.databind.node.ArrayNode) entity(p, "ip").get("fields")).add("no_such_field"));
        assertTrue(msg.contains("V19") && msg.contains("no_such_field"), msg);
        msg = rejected(p -> ((com.fasterxml.jackson.databind.node.ArrayNode) entity(p, "ip").get("fields")).add("dst_port"));
        assertTrue(msg.contains("V19") && msg.contains("dst_port"), msg);
        msg = rejected(p -> entity(p, "ip").put("drawer", "analysis.target"));
        assertTrue(msg.contains("V19") && msg.contains("presentation"), msg);
        msg = rejected(p -> entity(p, "ip").put("page", "entity.ip"));
        assertTrue(msg.contains("V19") && msg.contains("presentation"), msg);
        msg = rejected(p -> entity(p, "ip").put("drawer", "entity.nowhere"));
        assertTrue(msg.contains("V19") && msg.contains("없는 화면"), msg);
        msg = rejected(p -> entity(p, "ip").put("type", "string"));
        assertTrue(msg.contains("V19"), msg);
        // 원천 attacks의 칸도 개체 필드가 될 수 있다(attack_state는 레코드 필드가 아니다).
        Pack ok = pack();
        ((ObjectNode) ok.constants().get("entities")).set("attack_state",
                json("{\"title\":\"공격 상태\",\"type\":\"string\",\"fields\":[\"attack_state\"],\"drawer\":\"entity.state\",\"order\":20}"));
        ObjectNode drawer = ok.board("entity.ip").deepCopy();
        drawer.put("id", "entity.state");
        drawer.set("params", json("[{\"name\":\"s\",\"type\":\"string\",\"fields\":[\"attack_state\"],\"required\":true}]"));
        ((ObjectNode) drawer.get("layout").get("items").get(0)).put("widget", "dashboard.top_attacks")
                .set("ignore_params", json("[\"s\"]"));
        ok.boards().put("entity.state.json", drawer);
        String okMsg = assertThrows(IllegalStateException.class, ok::build).getMessage();
        assertTrue(okMsg.contains("쓸 수 있는 위젯이 이 화면에 없다"), "개체 검사는 통과하고 화면 인자 검사(V8)에서 멈춘다: " + okMsg);
    }

    @Test
    @DisplayName("V20: drawer 화면에는 메뉴·장비 고르개가 없고, 이동(open) 대상이 되지 않는다")
    void drawers() {
        String msg = rejected(p -> p.board("entity.ip").putObject("menu").put("section", "analysis").put("order", 50));
        assertTrue(msg.contains("V20"), msg);
        msg = rejected(p -> ((ObjectNode) p.board("entity.ip").get("params").get(0)).put("required", false));
        assertTrue(msg.contains("V20") || msg.contains("V19"), msg);
        msg = rejected(p -> {
            ObjectNode d = drill(p, "fw.top_blocked_sources");
            d.set("target", json("{\"board\":\"entity.ip\"}"));
        });
        assertTrue(msg.contains("V20"), msg);
    }

    @Test
    @DisplayName("묶음 생성물: 최상위 entities = 상수 파일의 개체 사전(H16 server가 읽는 자리, README §7)")
    void bundleCarriesEntities() {
        JsonNode bundle = pack().build().toJson(0);
        assertEquals("entity.ip", bundle.path("entities").path("ip").path("drawer").asText());
        assertTrue(bundle.path("constants").path("ip").isMissingNode(), "개체 사전은 상수가 아니다");
        Pack none = pack();
        none.constants().remove("entities");
        assertThrows(IllegalStateException.class, none::build, "peek 동작이 개체를 정할 수 없다");
    }
}
