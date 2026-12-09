package dev.clipsplatform.schema;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 실제 콘텐츠 팩(schema/content)과 묶음 생성물 (작업 A13, spec/content/README.md §7).
 *
 * <p>뜻 검사 규칙 자체는 {@link ContentPackTest}가 예제로 본다. 여기서는 ① 실제 콘텐츠가 통과하고 1차 범위
 * (security-content.md §6.1, SC-D7)를 덮는지 ② {@code pack_version}이 정해진 규칙(RFC 8785 + SHA-256)대로
 * 결정적으로 바뀌는지 본다.
 */
class ContentPackBundleTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static Path contentDir() {
        return TestSchema.schemaDir().resolve(ContentPack.DIR);
    }

    private static ContentPack real() {
        return ContentPack.load(contentDir(), TestSchema.registry(), FieldIndex.build(TestSchema.registry()));
    }

    @Test
    @DisplayName("실제 콘텐츠가 뜻 검사를 통과하고 1차 화면 6개(메뉴 자리 포함)를 갖는다")
    void realPackCoversFirstRound() {
        ContentPack pack = real();
        JsonNode bundle = pack.toJson(TestSchema.registry().schemaVersion());
        Map<String, String> menus = new TreeMap<>();
        bundle.get("boards").properties().forEach(e -> {
            JsonNode menu = e.getValue().get("menu");
            menus.put(e.getKey(), menu == null ? "-" : menu.get("section").asText() + "#" + menu.get("order").asInt());
        });
        // security-content.md §4.7·README §4.6: Monitor 순서 Devices(10) · Firewall · IPS · DDoS · System(90),
        // Analysis는 대상 조사·DDoS 공격 이력 두 개만(SC-D7). 공격 상세(A-DD1, A14)·차단 vs 탐지만(A-IPS1, A15)은
        // 드릴다운 전용이라 메뉴가 없다.
        assertEquals(Map.of(
                "analysis.attack_detail", "-",
                "analysis.ips_block_detect", "-",
                "analysis.ddos_history", "analysis#20",
                "analysis.target", "analysis#10",
                "dashboard.overview", "dashboard#10",
                "monitor.ddos", "monitor#40",
                "monitor.firewall", "monitor#20",
                "monitor.ips", "monitor#30"), menus);
    }

    @Test
    @DisplayName("1차 위젯 번호(§6.1)와 A13b가 더한 M-DD1·M-DD4를 덮는다")
    void realPackCoversFirstRoundWidgets() {
        Set<String> refs = new TreeSet<>();
        real().toJson(0).get("widgets").forEach(w -> refs.add(w.path("spec_ref").asText()));
        for (String ref : List.of("D1", "D2", "D3", "D4", "D5", "D7", "D8", "M-FW1", "M-FW3", "M-FW6",
                "M-IPS1", "M-IPS3", "M-IPS6", "M-DD1", "M-DD2", "M-DD3", "M-DD4", "M-DD5", "M-DD6", "A-T1", "A-DD3")) {
            assertTrue(refs.contains(ref), "위젯이 없다: " + ref + " — 있는 번호: " + refs);
        }
    }

    @Test
    @DisplayName("A14: 진행 중 판정은 공격 행 attack_state, row_filter는 남지 않는다, 공격 위젯은 공격 상세로 간다")
    void attackWidgetsUseAttacksSource() {
        JsonNode widgets = real().toJson(0).get("widgets");
        for (String id : List.of("ddos.attack_timeline", "ddos.attack_table", "ddos.attack_history",
                "dashboard.ddos_open_count", "dashboard.ddos_open_band", "ddos.attack_summary")) {
            assertEquals("attacks", widgets.get(id).path("source").path("from").asText(), id);
        }
        widgets.forEach(w -> assertTrue(w.path("viz").path("row_filter").isMissingNode(),
                w.path("id").asText() + ": row_filter phases = 1은 원천 조건 attack_state = open으로 옮겼다(S8)"));
        assertEquals("attack_state", widgets.get("ddos.attack_timeline").path("viz").path("open_when").path("column").asText());
        for (String id : List.of("ddos.attack_timeline", "ddos.attack_table", "ddos.attack_history", "dashboard.ddos_open_band")) {
            assertEquals("analysis.attack_detail", widgets.get(id).path("drilldown").path("target").path("board").asText(), id);
        }
    }

    @Test
    @DisplayName("A14: M-DD5·DD6은 모듈 하나(bridgePort)의 카운터만 — 두 모듈의 합계 행을 더하지 않는다")
    void counterWidgetsNarrowToOneModule() {
        JsonNode widgets = real().toJson(0).get("widgets");
        for (String id : List.of("ddos.traffic_inout", "ddos.zone_traffic")) {
            assertEquals("bridgePort", widgets.get(id).path("scope").path("module").asText(), id);
        }
    }

    @Test
    @DisplayName("카운터 위젯(M-DD5·DD6)은 저장 전 자리표시라 store.category.metrics를 요구한다")
    void counterWidgetsArePlaceholders() {
        JsonNode widgets = real().toJson(0).get("widgets");
        for (String id : List.of("ddos.traffic_inout", "ddos.zone_traffic")) {
            List<String> requires = new ArrayList<>();
            widgets.get(id).path("requires").forEach(r -> requires.add(r.asText()));
            assertEquals(List.of("store.category.metrics"), requires, id);
        }
    }

    @Test
    @DisplayName("A16: 비율 타일·선은 blocked_action·drop을 분자로 백분율, D10은 장비 유형마다 그 Monitor 화면으로 간다")
    void ratioWidgetsAndDeviceTypeRoutes() {
        JsonNode widgets = real().toJson(0).get("widgets");
        for (String id : List.of("fw.block_ratio", "ips.block_ratio")) {
            JsonNode col = widgets.get(id).path("viz").path("derive").path("columns").get(0);
            assertEquals("blocked_action", col.path("numerator").path("where").path("const_ref").asText(), id);
            assertEquals(100, col.path("scale").asInt(), id);
            assertEquals("percent", widgets.get(id).path("viz").path("value").path("unit").asText(), id);
        }
        JsonNode drop = widgets.get("ddos.drop_ratio").path("viz").path("derive");
        assertEquals("drop", drop.path("columns").get(0).path("numerator").path("where").path("equals").asText());
        // M-DD5·DD7과 같은 합계 행 규칙을 쓴다 — 통과 vs 차단 위젯과 질의가 같다.
        assertEquals(widgets.get("ddos.pass_vs_drop").path("source"), widgets.get("ddos.drop_ratio").path("source"));
        assertEquals("row_count", widgets.get("dashboard.disconnected_count").path("viz").path("value").path("column").asText());
        Map<String, String> routes = new TreeMap<>();
        widgets.get("dashboard.device_type_activity").path("drilldown").path("routes").path("cases")
                .forEach(c -> routes.put(c.path("equals").asText(), c.path("target").path("board").asText()));
        assertEquals(Map.of("NGFW", "monitor.firewall", "IPS", "monitor.ips", "DDOS", "monitor.ddos"), routes);
    }

    @Test
    @DisplayName("pack_version은 키 순서·들여쓰기와 무관하고 내용이 바뀌면 바뀐다")
    void packVersionIsCanonical() {
        Pack a = Pack.read();
        Pack b = Pack.read();
        String version = a.build().packVersion();
        assertTrue(version.matches("sha256:[0-9a-f]{64}"), version);
        assertEquals(version, b.build().packVersion(), "같은 원천은 같은 판");

        // 멤버 순서를 뒤집어도 JCS가 정렬하므로 판이 같다.
        ObjectNode widget = (ObjectNode) b.widgets.get("fw.zone_flows.json");
        ObjectNode reversed = MAPPER.createObjectNode();
        List<String> names = new ArrayList<>();
        widget.fieldNames().forEachRemaining(names::add);
        for (int i = names.size() - 1; i >= 0; i--) {
            reversed.set(names.get(i), widget.get(names.get(i)));
        }
        b.widgets.put("fw.zone_flows.json", reversed);
        assertEquals(version, b.build().packVersion(), "멤버 순서는 판에 영향이 없다");

        reversed.put("title", "존 간 흐름 (고침)");
        assertNotEquals(version, b.build().packVersion(), "내용이 바뀌면 판이 바뀐다");
    }

    @Test
    @DisplayName("JCS: 키 정렬·공백 없음·최소 이스케이프·ECMAScript 수 표기 (RFC 8785 §3.2)")
    void canonicalJson() throws IOException {
        JsonNode node = MAPPER.readTree("{\"b\": [1, 2.50, true, null], \"a\": \"x\\\"\\u0001é\", \"\\u20ac\": 1e21,"
                + " \"10\": 0.000001, \"1\": 1e-7, \"z\": -0.0}");
        assertEquals("{\"1\":1e-7,\"10\":0.000001,\"a\":\"x\\\"\\u0001é\",\"b\":[1,2.5,true,null],\"z\":0,\"€\":1e+21}",
                CanonicalJson.write(node));
        // RFC 8785 부록 B의 수 표기 몇 가지.
        assertEquals("333333333.3333333", CanonicalJson.number(333333333.33333329));
        assertEquals("9007199254740992", CanonicalJson.number(9007199254740992d));
        assertEquals("5e-324", CanonicalJson.number(Double.MIN_VALUE));
        assertEquals("1.7976931348623157e+308", CanonicalJson.number(Double.MAX_VALUE));
        // 빈 문자열의 SHA-256(알려진 값).
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", CanonicalJson.sha256(""));
    }

    /** 실제 콘텐츠의 고칠 수 있는 사본. */
    private record Pack(JsonNode constants, Map<String, JsonNode> widgets, Map<String, JsonNode> boards) {
        static Pack read() {
            return new Pack(Content.read(contentDir().resolve("constants.json")),
                    readDir(contentDir().resolve("widgets")), readDir(contentDir().resolve("boards")));
        }

        ContentPack build() {
            return ContentPack.build(constants, widgets, boards, TestSchema.registry(),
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
}
