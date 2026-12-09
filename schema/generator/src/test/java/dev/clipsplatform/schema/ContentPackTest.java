package dev.clipsplatform.schema;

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
 * 콘텐츠 팩 뜻 검사 (작업 S6, spec/content/README.md §5 V1~V12).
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
        assertEquals(10, pack.widgetCount());
        assertEquals(4, pack.boardCount());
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
}
