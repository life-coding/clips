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
import static org.junit.jupiter.api.Assertions.assertFalse;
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
    @DisplayName("실제 콘텐츠가 뜻 검사를 통과하고 S11-IA 정보 구조(보안 관제 탭·Dashboard 고르개·개체 옆 패널)의 메뉴 자리를 갖는다")
    void realPackCoversFirstRound() {
        ContentPack pack = real();
        JsonNode bundle = pack.toJson(TestSchema.registry().schemaVersion());
        Map<String, String> menus = new TreeMap<>();
        bundle.get("boards").properties().forEach(e -> {
            JsonNode menu = e.getValue().get("menu");
            menus.put(e.getKey(), menu == null ? "-" : menu.get("section").asText() + "#" + menu.get("order").asInt());
        });
        // navigation.md (SC2-D15·D18): Monitor = 보안 관제(5) · Devices(10, 내장) · System(90, 내장). Analysis = 조사(내장) ·
        // DDoS 공격 이력(20) · Statistics(90, 내장) — 대상 조사(analysis.target)는 개체 ip의 전체 화면이라 메뉴가 없다.
        // 공격 상세·차단 vs 탐지만은 이동 전용, entity.*는 옆 패널이라 메뉴가 없다(V20).
        assertEquals(new TreeMap<>(Map.ofEntries(
                Map.entry("analysis.attack_detail", "-"),
                Map.entry("analysis.ips_block_detect", "-"),
                Map.entry("analysis.ddos_history", "analysis#20"),
                Map.entry("analysis.audit", "analysis#30"), // A23 VPN·관리자 감사
                Map.entry("analysis.malware", "analysis#40"), // A23 PR 2 악성코드 탐지
                Map.entry("analysis.target", "-"),
                Map.entry("dashboard.overview", "dashboard#10"),
                Map.entry("entity.attack", "-"),
                Map.entry("entity.device", "-"),
                Map.entry("entity.ip", "-"),
                Map.entry("entity.signature", "-"),
                Map.entry("entity.zone", "-"),
                Map.entry("monitor.security", "monitor#5"),
                // A25: Report = 보안 요약 하나(일간·주간·월간은 기간 조건으로 — 사용자 피드백 2026-12-23).
                Map.entry("report.summary", "report#10"))), menus);
    }

    @Test
    @DisplayName("A17·A25·H37: 보안 관제 탭·Dashboard 보기 넷, 상태 띠는 통합(과 DDoS) 보기에만, 유형 보기에 다른 유형 위젯 없음, 대시보드·관제 중복 없음, 공통 틀 같은 자리")
    void realPackViews() {
        JsonNode boards = real().toJson(0).get("boards");
        JsonNode security = boards.get("monitor.security");
        assertEquals("tabs", security.path("presentation").asText());
        assertEquals(List.of("overview:integrated", "firewall:device_type", "ips:device_type", "ddos:device_type"), views(security));
        assertEquals("selector", boards.get("dashboard.overview").path("presentation").asText());
        assertEquals(List.of("all:integrated", "firewall:device_type", "ips:device_type", "ddos:device_type"),
                views(boards.get("dashboard.overview")));
        // 탭 머리 숫자: IPS 최근 15분 고위험, DDoS 진행 중 공격.
        assertEquals("ips.high_severity_count", security.path("views").get(2).path("badge").path("widget").asText());
        assertEquals("15m", security.path("views").get(2).path("badge").path("range").asText());
        assertEquals("dashboard.ddos_open_count", security.path("views").get(3).path("badge").path("widget").asText());
        for (JsonNode board : List.of(security, boards.get("dashboard.overview"))) {
            for (JsonNode view : board.path("views")) {
                String id = view.path("id").asText();
                List<String> widgets = new ArrayList<>();
                view.path("layout").path("items").forEach(i -> widgets.add(i.path("widget").asText()));
                // A25(J35): 진행 중 DDoS는 한 보기에 한 번 — 띠·진행 중 타일·진행 중 표 중 하나만(타일 숫자는 badge로).
                assertTrue(Stream.of("dashboard.ddos_open_band", "dashboard.ddos_open_count", "ddos.attack_table")
                        .filter(widgets::contains).count() <= 1, id + ": 진행 중 DDoS 중복");
                if ("integrated".equals(view.path("group").asText())) {
                    // J39(type-tabs T2): 통합 보기에는 유형 전용 위젯을 두지 않는다 — 진행 중 DDoS는 DDoS 탭에만 있고,
                    // 통합에서는 DDoS 탭 머리 숫자(badge)가 "숫자 + 그 탭으로 가는 링크" 몫을 한다.
                    for (String ddos : List.of("dashboard.ddos_open_band", "dashboard.ddos_open_count", "ddos.attack_table")) {
                        assertFalse(widgets.contains(ddos), id + ": 통합 보기에 " + ddos);
                    }
                    continue;
                }
                // A25: 장비 유형 보기에는 다른 유형의 위젯(DDoS 띠·공격 수)이 없다.
                List<String> types = new ArrayList<>();
                view.path("device_types").forEach(t -> types.add(t.asText()));
                if (!types.contains("DDOS")) {
                    for (String ddos : List.of("dashboard.ddos_open_band", "dashboard.ddos_open_count", "dashboard.ddos_attack_count")) {
                        assertFalse(widgets.contains(ddos), id + ": " + ddos);
                    }
                }
                // H37: Dashboard 유형 보기에는 수신 끊긴 장비가 global이 아닌 자리에 있다 — 그 보기 유형의 장비만 보인다.
                if (board == boards.get("dashboard.overview")) {
                    view.path("layout").path("items").forEach(i -> {
                        if ("dashboard.disconnected_devices".equals(i.path("widget").asText())) {
                            assertFalse(i.path("global").asBoolean(), id + ": 끊긴 장비는 보기 유형으로 걸린다");
                        }
                    });
                    assertTrue(widgets.contains("dashboard.disconnected_devices"), id + ": 끊긴 장비");
                }
                view.path("layout").path("items").forEach(i -> assertTrue(!i.path("global").asBoolean()
                        || "dashboard.ddos_open_band".equals(i.path("widget").asText()), id + ": global 자리"));
            }
        }
        // A25 중복 정리: Dashboard 보기와 보안 관제의 같은 보기가 함께 쓰는 위젯은 하나뿐이다 — 유형 보기는 주 추이,
        // 통합은 고위험 건수(대시보드 24h 요약 · 관제 1h 감시로 묻는 기간이 다르다).
        Map<String, String> sharedOk = Map.of("all", "dashboard.high_severity_count",
                "firewall", "fw.allow_deny_trend", "ips", "ips.detect_trend_baseline");
        for (JsonNode view : boards.get("dashboard.overview").path("views")) {
            String id = view.path("id").asText();
            JsonNode tab = null;
            for (JsonNode t : security.path("views")) {
                if (t.path("id").asText().equals("all".equals(id) ? "overview" : id)) {
                    tab = t;
                }
            }
            Set<String> mine = new TreeSet<>();
            view.path("layout").path("items").forEach(i -> mine.add(i.path("widget").asText()));
            Set<String> shared = new TreeSet<>();
            tab.path("layout").path("items").forEach(i -> {
                String w = i.path("widget").asText();
                if (mine.contains(w) && !"dashboard.ddos_open_band".equals(w)) {
                    shared.add(w);
                }
            });
            assertEquals(sharedOk.containsKey(id) ? Set.of(sharedOk.get(id)) : Set.of(), shared, id);
        }
        // 공통 틀(출발 국가)은 Dashboard 모든 보기의 같은 자리에 남는다.
        Set<String> slots = new TreeSet<>();
        boards.get("dashboard.overview").path("views").forEach(v -> v.path("layout").path("items").forEach(i -> {
            if ("dashboard.top_src_countries".equals(i.path("widget").asText())) {
                slots.add(i.path("x").asInt() + "," + i.path("y").asInt() + "," + i.path("w").asInt());
            }
        }));
        assertEquals(Set.of("0,7,4"), slots);
        // H37: Dashboard 모든 보기에 빈칸이 없다 — 카드가 있는 줄은 12칸이 다 찬다(사용자는 빈자리에 민감하다).
        // 숨을 수 있는 띠(hide_when_empty)는 혼자 한 줄이라 숨으면 줄이 접힌다(격자 줄 높이 auto). 끊긴 장비는 타일 줄 오른쪽 끝.
        boards.get("dashboard.overview").path("views").forEach(v -> {
            String id = v.path("id").asText();
            Map<Integer, boolean[]> rows = new java.util.TreeMap<>();
            Map<Integer, Set<String>> rowWidgets = new java.util.TreeMap<>();
            v.path("layout").path("items").forEach(i -> {
                for (int y = i.path("y").asInt(); y < i.path("y").asInt() + i.path("h").asInt(); y++) {
                    boolean[] cells = rows.computeIfAbsent(y, k -> new boolean[12]);
                    rowWidgets.computeIfAbsent(y, k -> new TreeSet<>()).add(i.path("widget").asText());
                    for (int x = i.path("x").asInt(); x < i.path("x").asInt() + i.path("w").asInt(); x++) {
                        cells[x] = true;
                    }
                }
                if ("dashboard.disconnected_devices".equals(i.path("widget").asText())) {
                    assertEquals(12, i.path("x").asInt() + i.path("w").asInt(), id + ": 끊긴 장비는 줄 오른쪽 끝");
                }
            });
            rows.forEach((y, cells) -> {
                for (boolean filled : cells) {
                    assertTrue(filled, id + ": " + y + "번 줄에 빈칸");
                }
                if (rowWidgets.get(y).contains("dashboard.ddos_open_band")) {
                    assertEquals(Set.of("dashboard.ddos_open_band"), rowWidgets.get(y), id + ": 숨는 띠는 혼자 한 줄");
                }
            });
        });
    }

    private static List<String> views(JsonNode board) {
        List<String> out = new ArrayList<>();
        board.path("views").forEach(v -> out.add(v.path("id").asText() + ":" + v.path("group").asText()));
        return out;
    }

    @Test
    @DisplayName("A17: 모든 위젯에 갈래(group)와 누르기 동작(actions)이 적혀 있고, 개체 사전 다섯 종류가 묶음 entities로 나간다")
    void realPackTagsAndEntities() {
        JsonNode bundle = real().toJson(0);
        bundle.get("widgets").forEach(w -> {
            String id = w.path("id").asText();
            assertTrue(w.has("group"), id + ": group");
            assertTrue(w.path("drilldown").has("actions"), id + ": drilldown.actions");
        });
        List<String> kinds = new ArrayList<>();
        bundle.get("entities").fieldNames().forEachRemaining(kinds::add);
        assertEquals(List.of("attack", "device", "ip", "signature", "zone"), kinds);
        bundle.get("entities").forEach(e -> assertEquals("drawer",
                bundle.get("boards").get(e.path("drawer").asText()).path("presentation").asText()));
        assertEquals("analysis.target", bundle.path("entities").path("ip").path("page").asText());
        assertEquals("analysis.attack_detail", bundle.path("entities").path("attack").path("page").asText());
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
        // 공격 행 위젯만 본다 — S11부터 다른 표는 row_filter 수 비교(BH1 고유 포트 ≥ 20 등)를 쓴다.
        widgets.forEach(w -> assertTrue(!"attacks".equals(w.path("source").path("from").asText())
                        || w.path("viz").path("row_filter").isMissingNode(),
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
    @DisplayName("A16: 비율 타일·선은 blocked_action·drop을 분자로 백분율, D10은 장비 유형마다 보안 관제의 그 탭으로 간다(A17)")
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
        assertEquals(Map.of("NGFW", "monitor.security", "IPS", "monitor.security", "DDOS", "monitor.security"), routes);
        Map<String, String> views = new TreeMap<>();
        widgets.get("dashboard.device_type_activity").path("drilldown").path("routes").path("cases")
                .forEach(c -> views.put(c.path("equals").asText(), c.path("target").path("view").asText()));
        assertEquals(Map.of("NGFW", "firewall", "IPS", "ips", "DDOS", "ddos"), views);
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
