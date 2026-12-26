package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V35 알람 원천(spec/content/README.md §4.35, CC1 — 작업 A27). 실제 콘텐츠(schema/content)가 통과하는지 보고, 알람 위젯을 한 곳씩 고쳐
 * 규칙마다 거절되는지 본다. 알람에는 장비 유형 칸이 없어 유형 탭의 알람 위젯이 룰로 고르지 않으면 모든 유형의 알람이 그 탭에 나온다(T4).
 */
class ContentPackAlertsTest {

    private static Path contentDir() {
        return TestSchema.schemaDir().resolve(ContentPack.DIR);
    }

    private record Pack(JsonNode constants, Map<String, JsonNode> widgets, Map<String, JsonNode> boards,
                        Map<String, List<String>> rules) {
        static Pack read() {
            return new Pack(Content.read(contentDir().resolve("constants.json")), readDir(contentDir().resolve("widgets")),
                    readDir(contentDir().resolve("boards")),
                    ContentPack.alertRuleTypes(readDir(contentDir().resolve(AlertRules.DIR))));
        }

        ObjectNode widget(String id) {
            return (ObjectNode) widgets.get(id + ".json");
        }

        ObjectNode board(String id) {
            return (ObjectNode) boards.get(id + ".json");
        }

        ContentPack build() {
            return ContentPack.build(constants, widgets, boards, rules, TestSchema.registry(),
                    FieldIndex.build(TestSchema.registry()));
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
    }

    /** 자식 객체(없으면 만든다). Jackson {@code with(String)}은 2.14부터 권하지 않는다. */
    private static ObjectNode o(ObjectNode node, String key) {
        return node.get(key) instanceof ObjectNode child ? child : node.putObject(key);
    }

    /** 자식 배열(없으면 만든다). */
    private static ArrayNode a(ObjectNode node, String key) {
        return node.get(key) instanceof ArrayNode child ? child : node.putArray(key);
    }

    private static String rejected(Consumer<Pack> mutate) {
        Pack p = Pack.read();
        mutate.accept(p);
        return assertThrows(IllegalStateException.class, p::build).getMessage();
    }

    @Test
    @DisplayName("실제 콘텐츠의 알람 위젯이 통과한다 — 통합 탭·유형 탭 모두 룰 없이(유형 탭은 화면이 device_type_code로 고른다, FC1)")
    void realPackPasses() {
        Pack p = Pack.read();
        assertDoesNotThrow(p::build);
        assertEquals(List.of("NGFW"), p.rules().get("fw.mass_block_same_src"));
        assertEquals(List.of(ContentPack.APPLIES_TO_ANY), p.rules().get("sys.device_log_gap"));
        assertTrue(p.widget("alerts.open_count").path("source").path("rule_ids").isMissingNode());
        // 유형 탭 위젯이 룰을 고르면 사용자 룰(user.*) 알람이 빠진다(A27 남은 문제 ②) — 실제 콘텐츠는 두지 않는다.
        for (String id : List.of("fw.open_alerts", "ips.open_alerts", "ddos.open_alerts")) {
            assertTrue(p.widget(id).path("source").path("rule_ids").isMissingNode(), id);
        }
    }

    @Test
    @DisplayName("V35 자리: 유형 탭의 알람 위젯은 rule_ids가 선택이고(FC1), 있으면 룰의 applies_to가 탭 유형과 겹친다")
    void typeTabRulesOptionalButMatching() {
        Pack narrowed = Pack.read();
        a(o(narrowed.widget("fw.open_alerts"), "source"), "rule_ids").add("fw.mass_block_same_src");
        assertDoesNotThrow(narrowed::build);
        assertTrue(rejected(p -> a(o(p.widget("fw.open_alerts"), "source"), "rule_ids").add("ips.high_severity_attack"))
                .contains("겹치지 않는다"));
        // "*" 룰(시스템 알람)로 좁히면 늘 빈 결과다 — server가 "*" 룰을 유형에 넣지 않는다.
        assertTrue(rejected(p -> a(o(p.widget("fw.open_alerts"), "source"), "rule_ids").add("sys.device_log_gap"))
                .contains("겹치지 않는다"));
        // 통합 갈래 알람 위젯은 유형 탭에 두지 않는다(V17 — 갈래가 막는다).
        assertTrue(rejected(p -> {
            ObjectNode item = (a(o(p.board("monitor.firewall"), "layout"), "items")).addObject();
            item.put("widget", "alerts.open_list").put("x", 0).put("y", 200).put("w", 12).put("h", 3);
        }).contains("V17"));
    }

    @Test
    @DisplayName("FX12 기간 알람 요약(§4.36): 보안 요약에 네 타일이 있고, 숫자 타일·결과 칸·범위 없음·Alerts로만 열기를 지킨다")
    void alertSummaryWidgetRules() {
        Pack real = Pack.read();
        assertDoesNotThrow(real::build);
        List<String> placed = new java.util.ArrayList<>();
        real.board("report.summary").path("layout").path("items").forEach(item -> placed.add(item.path("widget").asText()));
        assertTrue(placed.containsAll(List.of("report.alerts_raised", "report.alerts_resolved", "report.alerts_open_at_end",
                "report.alerts_mean_resolve")), placed.toString());
        assertTrue(rejected(p -> o(p.widget("report.alerts_raised"), "viz").put("kind", "list")).contains("stat으로만"));
        assertTrue(rejected(p -> o(o(p.widget("report.alerts_raised"), "viz"), "value").put("column", "count"))
                .contains("결과 칸이 아니다"));
        assertTrue(rejected(p -> o(p.widget("report.alerts_raised"), "scope").put("category", "threat"))
                .contains("scope"));
        assertTrue(rejected(p -> o(o(p.widget("report.alerts_raised"), "drilldown"), "target").put("screen", "search"))
                .contains("screen alerts"));
        assertTrue(rejected(p -> o(p.widget("report.alerts_raised"), "viz").putObject("derive")).contains("derive"));
    }

    @Test
    @DisplayName("V35 위젯: 없는 룰, 결과 칸, 그리는 법, row_count, 범위·기능 전제, 드릴다운")
    void widgetRules() {
        assertTrue(rejected(p -> o(p.widget("alerts.open_count"), "source").putArray("rule_ids").add("fw.no_such_rule"))
                .contains("alerts/에 없다"));
        assertTrue(rejected(p -> ((ObjectNode) a(o(p.widget("alerts.open_list"), "viz"), "columns").get(0))
                .put("column", "src_ip")).contains("결과 칸이 아니다"));
        assertTrue(rejected(p -> o(o(p.widget("alerts.open_count"), "viz"), "value").put("column", "count"))
                .contains("row_count"));
        assertTrue(rejected(p -> o(o(p.widget("alerts.open_by_severity"), "viz"), "value").put("column", "count"))
                .contains("row_count"));
        assertTrue(rejected(p -> o(p.widget("alerts.open_by_severity"), "viz").put("kind", "top_table"))
                .contains("list·stat·bar"));
        assertTrue(rejected(p -> o(p.widget("alerts.open_count"), "scope").put("category", "threat"))
                .contains("scope"));
        assertTrue(rejected(p -> p.widget("alerts.open_count").putArray("requires").add("ir.metric.max"))
                .contains("requires"));
        assertTrue(rejected(p -> o(o(p.widget("alerts.open_list"), "drilldown"), "target").put("screen", "search"))
                .contains("screen alerts"));
        assertTrue(rejected(p -> o(p.widget("alerts.open_list"), "drilldown").putArray("pass").addObject()
                .put("column", "rule_id").put("to", "rule")).contains("pass"));
        assertTrue(rejected(p -> (a(o(p.widget("alerts.open_list"), "drilldown"), "actions"))
                .addObject().put("kind", "search")).contains("open만"));
        assertTrue(rejected(p -> o(o(p.widget("alerts.open_list"), "viz"), "row_filter").put("column", "device_id")
                .put("equals", 1)).contains("결과 칸이 아니다"));
    }
}
