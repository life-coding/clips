package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;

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
    @DisplayName("실제 콘텐츠가 뜻 검사를 통과하고 J39 탭 보드(메뉴 × 장비 유형)·개체 옆 패널의 메뉴 자리를 갖는다")
    void realPackCoversFirstRound() {
        ContentPack pack = real();
        JsonNode bundle = pack.toJson(TestSchema.registry().schemaVersion());
        Map<String, String> menus = new TreeMap<>();
        bundle.get("boards").properties().forEach(e -> {
            JsonNode menu = e.getValue().get("menu");
            menus.put(e.getKey(), menu == null ? "-" : menu.get("section").asText() + "#" + menu.get("order").asInt()
                    + "#" + menu.path("tab").asText());
        });
        // type-tabs T3(J39): 네 구역 모두 탭 보드 — 구역#순서#탭. Analysis의 통합 탭은 내장 조사 화면이라 콘텐츠 보드가 없다(T5).
        // 대상 조사(analysis.target)는 개체 ip의 전체 화면, 공격 상세·차단 vs 탐지만은 이동 전용, entity.*는 옆 패널이라 메뉴가 없다(V20).
        assertEquals(new TreeMap<>(Map.ofEntries(
                Map.entry("analysis.attack_detail", "-"),
                Map.entry("analysis.ips_block_detect", "-"),
                Map.entry("analysis.firewall", "analysis#15#firewall"), // A27 트래픽 분석(방화벽 탭 기본 보드)
                Map.entry("analysis.audit", "analysis#20#firewall"), // A23 VPN·관리자 감사
                Map.entry("analysis.ips", "analysis#30#ips"), // A27 빈 탭 채우기
                Map.entry("analysis.ddos_history", "analysis#40#ddos"),
                Map.entry("analysis.malware", "analysis#50#atp"), // A23 PR 2 악성코드 탐지
                Map.entry("analysis.target", "-"),
                Map.entry("dashboard.overview", "dashboard#10#overview"),
                Map.entry("dashboard.firewall", "dashboard#20#firewall"),
                Map.entry("dashboard.ips", "dashboard#30#ips"),
                Map.entry("dashboard.ddos", "dashboard#40#ddos"),
                Map.entry("entity.attack", "-"),
                Map.entry("entity.device", "-"),
                Map.entry("entity.ip", "-"),
                Map.entry("entity.signature", "-"),
                Map.entry("entity.zone", "-"),
                Map.entry("monitor.overview", "monitor#5#overview"),
                Map.entry("monitor.firewall", "monitor#20#firewall"),
                Map.entry("monitor.ips", "monitor#30#ips"),
                Map.entry("monitor.ddos", "monitor#40#ddos"),
                // A25: 보안 요약 하나(일간·주간·월간은 기간 조건으로). J39 T2: DDoS 구역은 DDoS 탭으로.
                Map.entry("report.summary", "report#10#overview"),
                Map.entry("report.firewall", "report#20#firewall"),
                Map.entry("report.ips", "report#30#ips"),
                Map.entry("report.ddos", "report#40#ddos"))), menus);
    }

    @Test
    @DisplayName("A25·H37·J39: 보안 관제·Dashboard 탭 보드 넷, 통합 탭에 유형 전용 위젯 없음(T2), 유형 탭에 다른 유형 위젯 없음, 대시보드·관제 중복 없음, 공통 틀 같은 자리")
    void realPackViews() {
        JsonNode boards = real().toJson(0).get("boards");
        for (String section : List.of("monitor", "dashboard")) {
            for (String tab : List.of("overview", "firewall", "ips", "ddos")) {
                JsonNode board = boards.get(section + "." + tab);
                assertEquals(tab, board.path("menu").path("tab").asText(), section + "." + tab);
                assertEquals("page", ContentPack.presentationOf(board), section + "." + tab);
            }
        }
        // 탭 머리 숫자: IPS 최근 15분 고위험, DDoS 진행 중 공격, 방화벽 기준선 벗어남 "!".
        assertEquals("ips.high_severity_count", boards.get("monitor.ips").path("badge").path("widget").asText());
        assertEquals("15m", boards.get("monitor.ips").path("badge").path("range").asText());
        assertEquals("dashboard.ddos_open_count", boards.get("monitor.ddos").path("badge").path("widget").asText());
        assertEquals("dashboard.ddos_open_count", boards.get("dashboard.ddos").path("badge").path("widget").asText());
        assertEquals("outside_baseline", boards.get("monitor.firewall").path("badge").path("when").asText());
        for (String id : List.of("monitor.overview", "monitor.firewall", "monitor.ips", "monitor.ddos",
                "dashboard.overview", "dashboard.firewall", "dashboard.ips", "dashboard.ddos")) {
            JsonNode board = boards.get(id);
            List<String> widgets = widgetsOf(board);
            // V34: 탭 보드에는 global 자리가 없다(화면 device_types는 정적 조건이라 자리에서 풀 수 없다).
            board.path("layout").path("items").forEach(i -> assertFalse(i.path("global").asBoolean(), id + ": global 자리"));
            // A25(J35): 진행 중 DDoS는 한 탭에 한 번 — 띠·진행 중 타일·진행 중 표 중 하나만(타일 숫자는 badge로).
            assertTrue(Stream.of("dashboard.ddos_open_band", "dashboard.ddos_open_count", "ddos.attack_table")
                    .filter(widgets::contains).count() <= 1, id + ": 진행 중 DDoS 중복");
            List<String> types = Content.textList(board, "device_types");
            if ("overview".equals(board.path("menu").path("tab").asText())) {
                // J39(type-tabs T2): 통합 탭에는 유형 전용 위젯을 두지 않는다 — 진행 중 DDoS는 DDoS 탭에만 있고,
                // 통합에서는 DDoS 탭 머리 숫자(badge)가 "숫자 + 링크" 몫을 한다.
                for (String ddos : List.of("dashboard.ddos_open_band", "dashboard.ddos_open_count", "ddos.attack_table")) {
                    assertFalse(widgets.contains(ddos), id + ": 통합 탭에 " + ddos);
                }
                continue;
            }
            // A25: 장비 유형 탭에는 다른 유형의 위젯(DDoS 띠·공격 수)이 없다.
            if (!types.contains("DDOS")) {
                for (String ddos : List.of("dashboard.ddos_open_band", "dashboard.ddos_open_count", "dashboard.ddos_attack_count")) {
                    assertFalse(widgets.contains(ddos), id + ": " + ddos);
                }
            }
            // H37: Dashboard 유형 탭에는 수신 끊긴 장비가 있다 — 화면이 보드 유형을 device_type_code로 넘겨 그 유형 장비만 보인다.
            if (id.startsWith("dashboard.")) {
                assertTrue(widgets.contains("dashboard.disconnected_devices"), id + ": 끊긴 장비");
            }
        }
        // A25 중복 정리: Dashboard 탭과 보안 관제의 같은 탭이 함께 쓰는 위젯은 하나뿐이다 — 유형 탭은 주 추이,
        // 통합은 고위험 건수(대시보드 24h 요약 · 관제 1h 감시로 묻는 기간이 다르다).
        Map<String, String> sharedOk = Map.of("overview", "dashboard.high_severity_count",
                "firewall", "fw.allow_deny_trend", "ips", "ips.detect_trend_baseline");
        for (String tab : List.of("overview", "firewall", "ips", "ddos")) {
            Set<String> mine = new TreeSet<>(widgetsOf(boards.get("dashboard." + tab)));
            Set<String> shared = new TreeSet<>();
            for (String w : widgetsOf(boards.get("monitor." + tab))) {
                if (mine.contains(w) && !"dashboard.ddos_open_band".equals(w)) {
                    shared.add(w);
                }
            }
            assertEquals(sharedOk.containsKey(tab) ? Set.of(sharedOk.get(tab)) : Set.of(), shared, tab);
        }
        // 공통 틀(출발 국가)은 Dashboard 모든 탭의 같은 자리에 남는다.
        Set<String> slots = new TreeSet<>();
        for (String tab : List.of("overview", "firewall", "ips", "ddos")) {
            boards.get("dashboard." + tab).path("layout").path("items").forEach(i -> {
                if ("dashboard.top_src_countries".equals(i.path("widget").asText())) {
                    slots.add(i.path("x").asInt() + "," + i.path("y").asInt() + "," + i.path("w").asInt());
                }
            });
        }
        assertEquals(Set.of("0,7,4"), slots);
        // H37: Dashboard 모든 탭에 빈칸이 없다 — 카드가 있는 줄은 12칸이 다 찬다(사용자는 빈자리에 민감하다).
        // 숨을 수 있는 띠(hide_when_empty)는 혼자 한 줄이라 숨으면 줄이 접힌다(격자 줄 높이 auto). 끊긴 장비는 타일 줄 오른쪽 끝.
        for (String tab : List.of("overview", "firewall", "ips", "ddos")) {
            String id = "dashboard." + tab;
            Map<Integer, boolean[]> rows = new java.util.TreeMap<>();
            Map<Integer, Set<String>> rowWidgets = new java.util.TreeMap<>();
            boards.get(id).path("layout").path("items").forEach(i -> {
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
        }
    }

    private static List<String> widgetsOf(JsonNode board) {
        List<String> out = new ArrayList<>();
        board.path("layout").path("items").forEach(i -> out.add(i.path("widget").asText()));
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
    @DisplayName("A16: 비율 타일·선은 blocked_action·drop을 분자로 백분율, D10은 장비 유형마다 보안 관제의 그 탭 보드로 간다(A17·J39)")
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
        // J39: 보안 관제의 그 유형 탭 보드로 간다(보기 대신 보드 — README §4.34 드릴다운).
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
            // V35: 알람 위젯의 rule_ids는 실제 기본 알람 룰(alerts/)로 본다(README §4.35).
            return ContentPack.build(constants, widgets, boards,
                    ContentPack.alertRuleTypes(readDir(contentDir().resolve(AlertRules.DIR))), TestSchema.registry(),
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
