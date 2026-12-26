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
 * S11 화면 계산 콘텐츠의 뜻 검사 (작업 A17b, spec/content/README.md §4.21~§4.28·§5 V21~V28).
 *
 * <p>spec/content/examples의 S11 예제 8개(기준선·점수·잇기·전중후·겹치기·히트맵·행 추이)를 한 곳씩 고쳐 규칙마다 거절되는지 본다.
 * 모양(JSON Schema)은 spec/verify의 Go 테스트가 본다 — 여기서는 스키마가 못 보는 이름·칸·질의 사이의 관계만 본다.
 */
class ContentPackComputeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private record Pack(ObjectNode constants, Map<String, JsonNode> widgets, Map<String, JsonNode> boards) {
        ObjectNode widget(String id) {
            return (ObjectNode) widgets.get(id + ".json");
        }

        ObjectNode board(String id) {
            return (ObjectNode) boards.get(id + ".json");
        }

        ObjectNode source(String id) {
            return (ObjectNode) widget(id).get("source");
        }

        ObjectNode input(String widgetId, int i) {
            return (ObjectNode) source(widgetId).get("inputs").get(i);
        }

        ObjectNode viz(String id) {
            return (ObjectNode) widget(id).get("viz");
        }

        ContentPack build() {
            return ContentPack.build(constants, widgets, boards, TestSchema.registry(), FieldIndex.build(TestSchema.registry()));
        }
    }

    private static Pack pack() {
        Path examples = TestSchema.specDir().resolve("content/examples");
        return new Pack((ObjectNode) Content.read(examples.resolve("constants.json")),
                readDir(examples.resolve("widgets")), readDir(examples.resolve("boards")));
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

    private static JsonNode json(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (IOException e) {
            throw new UncheckedIOException(text, e);
        }
    }

    /** 고친 예제가 거절되고 메시지에 규칙 번호와 단서가 모두 있다. */
    private static void rejects(String rule, String hint, Consumer<Pack> mutate) {
        Pack p = pack();
        mutate.accept(p);
        String msg = assertThrows(IllegalStateException.class, p::build).getMessage();
        assertTrue(msg.contains(rule) && msg.contains(hint), "기대 " + rule + " '" + hint + "', 받은 메시지: " + msg);
    }

    /** 예제 IP 옆 패널(entity.ip, 인자 ip)에 위젯 하나를 둔다. */
    private static ObjectNode placeInIpDrawer(Pack p, String widget) {
        ArrayNode items = (ArrayNode) p.board("entity.ip").get("layout").get("items");
        return items.addObject().put("widget", widget).put("x", 0).put("y", 3).put("w", 12).put("h", 4);
    }

    @Test
    @DisplayName("S11 예제는 V21~V28을 통과하고, 묶음 생성물에 scores가 나간다")
    void examplesPassAndBundleCarriesScores() {
        ContentPack built = assertDoesNotThrow(() -> pack().build());
        JsonNode bundle = built.toJson(0);
        assertEquals(30, bundle.path("scores").path("source_risk").path("factors").path("high_severity").path("max_points").asInt());
        assertTrue(bundle.path("constants").path("source_risk").isMissingNode(), "점수 모델은 조건 상수가 아니다");
        Pack none = pack();
        none.constants().remove("scores");
        none.widgets().remove("analysis.source_risk.json");
        assertTrue(none.build().toJson(0).path("scores").isEmpty(), "모델이 없으면 빈 객체");
    }

    @Test
    @DisplayName("V21: 보조 질의 ID·참조·순환·깊이, then 칸·필드·타입, 기준 행은 검색, 질의마다 범위 검사")
    void auxiliaryQueries() {
        rejects("V21", "main", p -> p.input("analysis.source_risk", 0).put("id", "main"));
        rejects("V21", "두 번", p -> p.input("analysis.source_risk", 1).put("id", "high"));
        rejects("V21", "없는 질의", p -> ((ObjectNode) p.input("analysis.source_risk", 0).get("then").get(0)).put("input", "nope"));
        rejects("V21", "결과 칸", p -> ((ObjectNode) p.input("analysis.source_risk", 0).get("then").get(0)).put("column", "dst_ip"));
        rejects("V21", "type", p -> ((ObjectNode) p.input("analysis.source_risk", 0).get("then").get(0)).put("type", "string"));
        // 필드는 그 질의(보조 질의 seen = 원천 entities)의 범위로 본다 — 레코드 칸은 거절.
        rejects("V3", "signature", p -> ((ObjectNode) p.input("analysis.source_risk", 1).get("then").get(0))
                .put("field", "signature").put("type", "string"));
        // 순환: high → seen → high.
        rejects("V21", "순환", p -> {
            ((ObjectNode) p.input("analysis.source_risk", 0).get("then").get(0)).put("input", "seen").put("column", "entity_ip");
            ((ObjectNode) p.input("analysis.source_risk", 1).get("then").get(0)).put("input", "high");
        });
        // 깊이 3: z → seen → high → main(보조 질의 셋은 스키마가 막지만 뜻 검사도 깊이를 본다).
        rejects("V21", "깊이", p -> {
            ((ObjectNode) p.input("analysis.source_risk", 1).get("then").get(0)).put("input", "high");
            ((ArrayNode) p.source("analysis.source_risk").get("inputs")).add(json("{\"id\":\"z\",\"kind\":\"stats\","
                    + "\"scope\":{\"category\":\"traffic\"},\"aggregation\":{\"kind\":\"count\"},"
                    + "\"then\":[{\"input\":\"seen\",\"column\":\"entity_ip\",\"field\":\"src_ip\",\"type\":\"ip\"}]}"));
        });
        rejects("V21", "검색 원천", p -> ((ObjectNode) p.source("ddos.attack_phase_compare").get("time").get("anchor"))
                .put("input", "main"));
        rejects("V5", "attack_ended", p -> ((ObjectNode) p.source("ddos.attack_phase_compare").get("time").get("anchor"))
                .put("end", "attack_ended"));
        // 보조 질의도 V3: 공격 행 원천에 category 범위를 줄 수 없다.
        rejects("V3", "category", p -> ((ObjectNode) p.input("ddos.attack_phase_compare", 0).get("scope")).put("category", "ddos"));
        rejects("V3", "dst_zone", p -> ((ObjectNode) p.source("entity.ip_chain").get("bind").get(0)).put("field", "dst_zone"));
    }

    @Test
    @DisplayName("V21 자리: bind 인자가 화면에 있고 타입이 맞으며 ignore_params에 적었다")
    void bindPlacement() {
        rejects("V21", "ignore_params", p -> placeInIpDrawer(p, "entity.ip_chain"));
        rejects("V21", "이 화면에 없다", p -> {
            placeInIpDrawer(p, "entity.ip_chain").set("ignore_params", json("[\"addr\"]"));
            ((ObjectNode) p.board("entity.ip").get("params").get(0)).put("name", "addr");
        });
        Pack ok = pack();
        placeInIpDrawer(ok, "entity.ip_chain").set("ignore_params", json("[\"ip\"]"));
        assertDoesNotThrow(ok::build);
        // 인자 ip(타입 ip)를 정수 필드에 묶는다.
        rejects("V21", "타입", p -> {
            placeInIpDrawer(p, "entity.ip_chain").set("ignore_params", json("[\"ip\"]"));
            ((ObjectNode) p.source("entity.ip_chain").get("bind").get(0)).put("field", "device_id");
        });
    }

    @Test
    @DisplayName("V22: 기준선 자리·원천·값·행 조건, 시계열 타일 reduce, 고유 수, 탭 머리 \"!\", 계열 × 점 상한")
    void baseline() {
        // 시계열 원천의 타일에서 reduce를 빼면 옛 규칙(V10 — 시계열은 시간 축 그림만)이 먼저 잡는다.
        rejects("V10", "stat", p -> p.viz("fw.deny_count_baseline").remove("reduce"));
        rejects("V22", "reduce", p -> p.viz("dashboard.blocked_count").put("reduce", "sum"));
        rejects("V22", "measure", p -> ((ObjectNode) p.viz("ips.detect_trend_baseline").get("baseline")).put("measure", "sum_bytes"));
        rejects("V22", "결과 칸", p -> ((ObjectNode) p.viz("ips.detect_trend_baseline").get("baseline"))
                .set("where", json("[{\"column\":\"severity\",\"equals\":5}]")));
        rejects("V22", "distinct_count", p -> {
            ((ObjectNode) p.source("fw.deny_count_baseline").get("aggregation"))
                    .set("metrics", json("[{\"op\":\"distinct_count\",\"field\":\"src_ip\"}]"));
            ((ObjectNode) p.viz("fw.deny_count_baseline").get("value")).put("column", "distinct_src_ip");
        });
        rejects("V22", "stat·line·mirror_area", p -> p.viz("fw.top_blocked_sources").set("baseline", json("{}")));
        rejects("V22", "baseline이 없다", p -> p.viz("fw.deny_count_baseline").remove("baseline"));
        // 계열 16 × (4주 − 1) × 168 + 24h = 8,448 → 계열 64 × 528 = 33,792 > 20,000.
        rejects("V22", "SC2-N1", p -> {
            ((ObjectNode) p.source("ips.detect_trend_baseline").get("aggregation")).put("limit", 64);
            ArrayNode items = (ArrayNode) p.board("monitor.security").get("views").get(0).get("layout").get("items");
            items.addObject().put("widget", "ips.detect_trend_baseline").put("x", 0).put("y", 40).put("w", 12).put("h", 4);
        });
    }

    @Test
    @DisplayName("V23: 모델·항목, 키·이은 칸이 질의 결과 칸, 이름 겹침, 항목은 이은 칸만, 표에만, 항목 장비 유형")
    void score() {
        rejects("V23", "모델", p -> ((ObjectNode) p.viz("analysis.source_risk").get("score")).put("model", "nope"));
        rejects("V23", "항목", p -> ((ObjectNode) p.viz("analysis.source_risk").get("score").get("factors").get(0))
                .put("factor", "allowed_after"));
        rejects("V5", "dst_ip", p -> ((ObjectNode) p.viz("analysis.source_risk").get("score")).put("key", "dst_ip"));
        rejects("V5", "sum_bytes", p -> ((ObjectNode) p.viz("analysis.source_risk").get("score").get("columns").get(4))
                .put("column", "sum_bytes"));
        rejects("V23", "결과 칸", p -> ((ObjectNode) p.viz("analysis.source_risk").get("score").get("columns").get(5))
                .set("where", json("[{\"column\":\"severity\",\"equals\":5}]")));
        rejects("V23", "겹친다", p -> ((ObjectNode) p.viz("analysis.source_risk").get("score").get("columns").get(0))
                .put("name", "count"));
        rejects("V23", "겹친다", p -> {
            ((ObjectNode) p.viz("analysis.source_risk").get("score")).put("name", "count");
            ((ObjectNode) p.viz("analysis.source_risk").get("columns").get(1)).put("column", "count");
        });
        rejects("V23", "이은 칸", p -> ((ObjectNode) p.viz("analysis.source_risk").get("score").get("factors").get(0))
                .put("column", "count"));
        rejects("V23", "FIREWALL", p -> ((ObjectNode) p.viz("analysis.source_risk").get("score").get("factors").get(5))
                .set("device_types", json("[\"FIREWALL\"]")));
        // S14: 입력의 키 칸(columns[].key)이 그 질의 결과 칸이어야 한다. 빼면 score.key(src_ip)로 찾는데 개체 원천에는 없다.
        rejects("V23", "키 칸", p -> ((ObjectNode) p.viz("analysis.source_risk").get("score").get("columns").get(6))
                .put("key", "entity_value"));
        rejects("V23", "columns[].key", p -> ((ObjectNode) p.viz("analysis.source_risk").get("score").get("columns").get(6))
                .remove("key"));
    }

    @Test
    @DisplayName("V24: 단계 ID 유일, 단계 칸이 그 질의 결과 칸, 키로 나누는 단계에 키 칸, window ≤ 7일")
    void chain() {
        rejects("V24", "두 번", p -> ((ObjectNode) p.viz("entity.ip_chain").get("stages").get(1)).put("id", "recon"));
        rejects("V5", "first_time", p -> ((ObjectNode) p.viz("entity.ip_chain").get("stages").get(1)).put("first", "first_time"));
        rejects("V24", "결과 칸", p -> ((ObjectNode) p.viz("entity.ip_chain").get("stages").get(0))
                .set("where", json("[{\"column\":\"dst_ip\",\"equals\":\"x\"}]")));
        rejects("V24", "per_key", p -> ((ObjectNode) p.viz("entity.ip_chain").get("stages").get(0)).remove("per_key"));
        rejects("V24", "7일", p -> p.viz("entity.ip_chain").put("window", "8d"));
        rejects("V21", "없는 질의", p -> ((ObjectNode) p.viz("entity.ip_chain").get("stages").get(2)).put("input", "nope"));
    }

    @Test
    @DisplayName("V25: 전중후 = 시계열 + anchor span, 줄·비율 칸; 층 = 시계열 질의, 층 그림 칸, 층에 기준선 없음; 음영 = 검색")
    void phaseAndLayers() {
        rejects("V25", "span", p -> ((ObjectNode) p.source("ddos.attack_phase_compare").get("time").get("anchor")).put("part", "pre"));
        rejects("V25", "anchor", p -> p.source("ddos.attack_phase_compare").remove("time"));
        rejects("V5", "sum_pkts", p -> ((ObjectNode) p.viz("ddos.attack_phase_compare").get("rows").get(0)).put("column", "sum_pkts"));
        rejects("V25", "결과 칸", p -> ((ObjectNode) p.viz("ddos.attack_phase_compare").get("rows").get(0))
                .set("where", json("[{\"column\":\"zone\",\"equals\":\"x\"}]")));
        rejects("V5", "sum_pkts", p -> ((ObjectNode) p.viz("ddos.attack_phase_compare").get("ratios").get(0).get("numerator"))
                .put("column", "sum_pkts"));
        rejects("V25", "time_series", p -> ((ObjectNode) p.viz("ddos.health_layers").get("layers").get(1)).put("input", "attacks"));
        // 트래픽 층의 input을 빼면 원천(자원)을 읽는다 — 방향 칸이 없다.
        rejects("V5", "stat_direction", p -> ((ObjectNode) p.viz("ddos.health_layers").get("layers").get(1)).remove("input"));
        rejects("V25", "baseline", p -> ((ObjectNode) p.viz("ddos.health_layers").get("layers").get(0).get("chart"))
                .set("baseline", json("{}")));
        rejects("V14", "measure", p -> ((ObjectNode) p.viz("ddos.health_layers").get("layers").get(0).get("chart")
                .get("ref_lines").get(0)).put("measure", "sessions_x"));
        rejects("V25", "검색 원천", p -> ((ObjectNode) p.viz("ddos.health_layers").get("shade")).put("input", "traffic"));
        rejects("V5", "attack_name", p -> ((ObjectNode) p.viz("ddos.health_layers").get("shade")).put("label", "attack_name"));
    }

    @Test
    @DisplayName("V26: 히트맵 1h 고정, 행 추이 질의 모양·then, 순위 변화 ⇒ 비교")
    void heatmapAndTrend() {
        rejects("V26", "1h", p -> ((ObjectNode) p.source("dashboard.week_heatmap").get("aggregation")).put("interval", "5m"));
        rejects("V26", "auto_interval", p -> p.source("dashboard.week_heatmap").put("auto_interval", true));
        rejects("V26", "group_by", p -> ((ObjectNode) p.input("ips.top_signatures_trend", 0).get("aggregation")).remove("group_by"));
        rejects("V26", "then", p -> p.input("ips.top_signatures_trend", 0).remove("then"));
        rejects("V5", "sum_bytes", p -> ((ObjectNode) p.viz("ips.top_signatures_trend").get("row_trend")).put("column", "sum_bytes"));
        rejects("V26", "compare", p -> p.source("ips.top_signatures_trend").remove("compare"));
    }

    @Test
    @DisplayName("V27·V28: 칩 유형이 사전에 있고 scope 유형과 같다; 질의 ≤ 3, 지난주 × 비교, 기준선 위젯에 보조 질의 없음")
    void chipsAndBudget() {
        rejects("V27", "FIREWALL", p -> p.widget("analysis.source_risk").set("device_types", json("[\"FIREWALL\"]")));
        rejects("V27", "그 하나", p -> p.widget("ddos.health_layers").set("device_types", json("[\"DDOS\",\"IPS\"]")));
        Pack ok = pack();
        ok.widget("ddos.health_layers").set("device_types", json("[\"DDOS\"]"));
        assertDoesNotThrow(ok::build);
        rejects("V28", "previous_period", p -> p.source("fw.deny_count_baseline").put("compare", "previous_period"));
        rejects("V28", "보조 질의", p -> p.source("fw.deny_count_baseline").set("inputs", json(
                "[{\"id\":\"x\",\"kind\":\"stats\",\"aggregation\":{\"kind\":\"count\"}}]")));
        // 원천 + 보조 2 + 비교 = 4.
        rejects("V28", "SC2-N2", p -> ((ArrayNode) p.source("ips.top_signatures_trend").get("inputs")).add(json(
                "{\"id\":\"y\",\"kind\":\"stats\",\"aggregation\":{\"kind\":\"count\"}}")));
        // 지난주를 끄면 원천 + 기준선 + 비교 = 3으로 예산 안이다.
        Pack lastWeekOff = pack();
        ((ObjectNode) lastWeekOff.viz("fw.deny_count_baseline").get("baseline")).put("last_week", false);
        lastWeekOff.source("fw.deny_count_baseline").put("compare", "previous_period");
        assertDoesNotThrow(lastWeekOff::build);
        // R3-21: 질문 줄과 변화 배지의 비교 기준이 같다 — 지난주 배지면 '이전 기간'이라 적지 않고, 이전 기간 비교면 '지난주'라 적지 않는다.
        rejects("V28", "지난주 같은 시각", p -> p.widget("fw.deny_count_baseline").put("question", "차단이 이전 기간보다 늘었나?"));
        rejects("V28", "이전 같은 길이", p -> {
            ((ObjectNode) p.viz("fw.deny_count_baseline").get("baseline")).put("last_week", false);
            p.source("fw.deny_count_baseline").put("compare", "previous_period");
            p.widget("fw.deny_count_baseline").put("question", "차단이 지난주보다 늘었나?");
        });
    }

    @Test
    @DisplayName("V29: lookback은 시계열·비교·기준선과 쓰지 않고 90일까지, within_range 칸은 시각(시각 필드 또는 그 min·max)")
    void lookback() {
        Pack ok = pack();
        assertDoesNotThrow(ok::build);
        rejects("V29", "시계열", p -> p.source("dashboard.week_heatmap").set("time", json("{\"lookback\":\"30d\"}")));
        // 순위 변화(rank_change)가 있는 표라 비교 자체는 되지만 되돌아보기와 함께는 안 된다.
        rejects("V29", "compare", p -> {
            p.source("ips.first_seen_signatures").put("compare", "previous_period");
            p.viz("ips.first_seen_signatures").put("rank_change", true);
        });
        // 건수 타일(시계열 아님)에 기준선 + 되돌아보기.
        rejects("V29", "기준선", p -> {
            p.source("dashboard.blocked_count").remove("compare");
            p.source("dashboard.blocked_count").set("time", json("{\"lookback\":\"30d\"}"));
            p.viz("dashboard.blocked_count").set("baseline", json("{}"));
        });
        rejects("V29", "90일", p -> p.source("ips.first_seen_signatures").set("time", json("{\"lookback\":\"120d\"}")));
        // 보조 질의의 lookback도 본다(시계열 보조 질의).
        rejects("V29", "시계열", p -> p.input("ips.top_signatures_trend", 0).set("time", json("{\"lookback\":\"30d\"}")));
        rejects("V29", "시각이 아니다", p -> ((ObjectNode) p.viz("ips.first_seen_signatures").get("row_filter")).put("column", "count"));
        // 시각 필드의 min이 아니라 수 필드의 max면 거절.
        rejects("V29", "시각이 아니다", p -> {
            ((ObjectNode) p.source("ips.first_seen_signatures").get("aggregation").get("metrics").get(0)).put("field", "severity");
        });
    }

    @Test
    @DisplayName("V30: 원천 entities는 sources.json 이름만, scope는 device_type만, time_series 없음(V3·V10을 원천 목록으로)")
    void entitiesSource() {
        Pack ok = pack();
        ObjectNode src = ok.source("ips.first_seen_signatures");
        src.put("from", "entities");
        ok.widget("ips.first_seen_signatures").remove("scope");
        ((ObjectNode) src.get("aggregation")).set("fields", json("[\"entity_value\"]"));
        ((ObjectNode) src.get("aggregation").get("metrics").get(0)).put("field", "entity_first_seen");
        ((ObjectNode) src.get("aggregation").get("metrics").get(1)).put("field", "entity_last_seen");
        ok.widget("ips.first_seen_signatures").set("drilldown", json("{\"actions\":[{\"kind\":\"search\"}],\"target\":{\"screen\":\"search\"}}"));
        ((ArrayNode) ok.viz("ips.first_seen_signatures").get("columns")).remove(0);
        assertDoesNotThrow(ok::build);
        rejects("V3", "signature", p -> {
            p.source("ips.first_seen_signatures").put("from", "entities");
            p.widget("ips.first_seen_signatures").remove("scope");
        });
        rejects("V3", "category", p -> {
            p.source("ips.first_seen_signatures").put("from", "entities");
            ((ObjectNode) p.source("ips.first_seen_signatures").get("aggregation")).set("fields", json("[\"entity_value\"]"));
        });
        rejects("V10", "time_series", p -> {
            p.source("dashboard.week_heatmap").put("from", "entities");
            p.widget("dashboard.week_heatmap").remove("scope");
        });
    }

    @Test
    @DisplayName("V31: 사건 띠 = 시계열 + group_by에 lane + limit ≤ 8, where 칸, 구간 막대 = 검색 질의와 그 칸")
    void eventStrip() {
        rejects("V31", "limit", p -> ((ObjectNode) p.source("entity.ip_event_strip").get("aggregation")).put("limit", 20));
        rejects("V31", "limit", p -> ((ObjectNode) p.source("entity.ip_event_strip").get("aggregation")).remove("limit"));
        rejects("V31", "group_by", p -> p.viz("entity.ip_event_strip").put("lane", "bucket_start"));
        rejects("V31", "결과 칸", p -> p.viz("entity.ip_event_strip").set("where",
                json("[{\"column\":\"action\",\"equals\":\"deny\"}]")));
        rejects("V21", "없는 질의", p -> p.viz("entity.ip_event_strip").set("spans", json(SPANS)));
        Pack ok = pack();
        addAttackSpans(ok);
        assertDoesNotThrow(ok::build);
        rejects("V31", "검색 원천", p -> {
            addAttackSpans(p);
            ((ObjectNode) p.viz("entity.ip_event_strip").get("spans")).put("input", "main");
        });
        rejects("V5", "attack_name", p -> {
            addAttackSpans(p);
            ((ObjectNode) p.viz("entity.ip_event_strip").get("spans")).put("label", "attack_name");
        });
    }

    private static final String SPANS = "{\"input\":\"attacks\",\"start\":\"attack_started_at\",\"end\":\"attack_last_seen\","
            + "\"open_when\":{\"column\":\"attack_state\",\"equals\":\"open\"},\"label\":\"zone\",\"lane_label\":\"DDoS 공격\"}";

    private static void addAttackSpans(Pack p) {
        p.source("entity.ip_event_strip").set("inputs", json("[{\"id\":\"attacks\",\"kind\":\"search\",\"from\":\"attacks\","
                + "\"scope\":{\"device_type\":\"DDOS\"},\"fields\":[\"attack_id\",\"zone\",\"attack_started_at\","
                + "\"attack_last_seen\",\"attack_state\"],\"limit\":50}]"));
        p.viz("entity.ip_event_strip").set("spans", json(SPANS));
    }

    @Test
    @DisplayName("V32: 꼬리표 이름이 표 칸과 겹치지 않고, when 칸이 꼬리표 전의 표에 있고, 같은 값은 같은 label·tone")
    void tags() {
        rejects("V32", "겹친다", p -> ((ObjectNode) p.viz("fw.scan_sources").get("tags")).put("name", "count"));
        rejects("V32", "결과 칸", p -> ((ObjectNode) p.viz("fw.scan_sources").get("tags").get("rules").get(0).get("when").get(0))
                .put("column", "scan_kind"));
        rejects("V32", "label", p -> ((ObjectNode) p.viz("fw.scan_sources").get("tags").get("rules").get(3))
                .put("label", "넓게"));
        rejects("V32", "label", p -> ((ObjectNode) p.viz("fw.scan_sources").get("tags").get("rules").get(3))
                .put("tone", "warning"));
        // 꼬리표 칸은 필드 칸이 아니다 — 알약이 되지 않는다(V18).
        rejects("V18", "필드 칸", p -> ((ObjectNode) p.widget("fw.scan_sources").get("drilldown").get("actions").get(0))
                .set("columns", json("[\"scan_kind\"]")));
    }
}
