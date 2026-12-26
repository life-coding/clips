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
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 알람 룰 뜻 검사 (작업 A24, spec/content/README.md §5 V33). 실제 콘텐츠·예제가 통과하는지 보고,
 * 실제 룰을 한 곳씩 고쳐 규칙마다 거절되는지 본다. 모양(JSON Schema)은 Go spec/verify가 본다.
 */
class AlertRulesTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static FieldIndex index() {
        return FieldIndex.build(TestSchema.registry());
    }

    private static Path contentDir() {
        return TestSchema.schemaDir().resolve(ContentPack.DIR);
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

    /** 실제 룰 하나를 고친 사본 하나만 검사한다. */
    private static IllegalStateException rejects(String id, Consumer<ObjectNode> edit) {
        String file = id + ".json";
        ObjectNode rule = (ObjectNode) Content.read(contentDir().resolve(AlertRules.DIR).resolve(id + ".json")).deepCopy();
        edit.accept(rule);
        return assertThrows(IllegalStateException.class,
                () -> AlertRules.build(Map.of(file, rule), TestSchema.registry(), index()));
    }

    private static JsonNode json(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    @DisplayName("실제 기본 알람 18개(시스템 6 + 위협 3 + 전송 4 + 보고서 2 + 감사 1 + 롤업 1 + 보관 1)가 통과한다")
    void realContentPasses() {
        AlertRules rules = AlertRules.load(contentDir(), TestSchema.registry(), index());
        assertEquals(18, rules.size());
        // FX11(ST-G3): 보관 기간보다 일찍 지움 — 대상 process(ingest), 지운 날은 되돌릴 수 없어 자동 해결하지 않는다.
        assertEquals("store.retention_early_delete",
                rules.rules().get("sys.retention_early_delete").path("health").path("check").asText());
        assertEquals(false, rules.rules().get("sys.retention_early_delete").path("auto_resolve").asBoolean(true));
        // H39(PA-4): 롤업 오류 — 대상 process(ingest), 지나간 일이라 자동 해결하지 않는다.
        assertEquals("store.rollup_error", rules.rules().get("sys.rollup_error").path("health").path("check").asText());
        assertEquals(false, rules.rules().get("sys.rollup_error").path("auto_resolve").asBoolean(true));
        // A27(H38 후속): 보고서 생성·발송 실패 — 대상 report, 판정 report.failure·report.delivery_failure(README §4.33).
        for (String id : List.of("sys.report_failure", "sys.report_delivery_failure")) {
            assertEquals("report", rules.rules().get(id).path("scope").asText(), id);
            assertEquals(id.replace("sys.", "").replace("report_", "report."),
                    rules.rules().get(id).path("health").path("check").asText(), id);
        }
        long threat = rules.rules().values().stream().filter(r -> !"health".equals(r.path("kind").asText())).count();
        assertEquals(3, threat);
    }

    @Test
    @DisplayName("spec 예제(S24)도 통과한다 — 예제의 위협 룰 필드(추정값)도 장비 유형에 있는 이름이다")
    void specExamplesPass() {
        Map<String, JsonNode> files = readDir(TestSchema.specDir().resolve("content/examples/alerts"));
        assertEquals(9, AlertRules.build(files, TestSchema.registry(), index()).size());
    }

    @Test
    @DisplayName("장비 유형의 필드: 카테고리 필드는 그 유형 모듈의 카테고리에서만 열린다")
    void fieldsForDeviceType() {
        Map<String, java.util.List<String>> ddos = AlertRules.fieldsForDeviceType("DDOS", TestSchema.registry(), index());
        assertTrue(ddos.containsKey("attack_phase"));
        assertTrue(ddos.containsKey("zone"));
        Map<String, java.util.List<String>> ngfw = AlertRules.fieldsForDeviceType("NGFW", TestSchema.registry(), index());
        assertTrue(!ngfw.containsKey("attack_phase"), "NGFW에는 ddos 카테고리 모듈이 없다");
        assertTrue(ngfw.containsKey("src_ip"));
    }

    @Test
    @DisplayName("V33 거절: 파일 이름·사용자 ID 묶음·사전에 없는 장비 유형")
    void rejectsIdsAndTypes() {
        assertTrue(rejects("fw.mass_block_same_src", r -> r.put("id", "fw.other")).getMessage().contains("파일 이름"));
        ObjectNode user = (ObjectNode) Content.read(contentDir().resolve("alerts/fw.mass_block_same_src.json")).deepCopy();
        user.put("id", "user.x");
        assertTrue(assertThrows(IllegalStateException.class,
                () -> AlertRules.build(Map.of("user.x.json", user), TestSchema.registry(), index()))
                .getMessage().contains("사용자 룰"));
        assertTrue(rejects("fw.mass_block_same_src", r -> r.set("applies_to", json("[\"NOPE\"]")))
                .getMessage().contains("NOPE"));
    }

    @Test
    @DisplayName("V33 거절: 장비 유형에 없는 필드·별칭·주입 필드·리터럴 타입")
    void rejectsFields() {
        // DDoS 시작 로그 필드를 방화벽 룰에 걸면 NGFW에서 쓸 수 없다
        assertTrue(rejects("fw.mass_block_same_src", r -> r.set("filter",
                json("{\"op\":\"eq\",\"field\":\"attack_phase\",\"value\":{\"type\":\"string\",\"value\":\"start\"}}")))
                .getMessage().contains("NGFW"));
        assertTrue(rejects("fw.mass_block_same_src", r -> r.set("group_by", json("[\"tenant_id\"]")))
                .getMessage().contains("주입"));
        assertTrue(rejects("ips.high_severity_attack", r -> r.set("filter",
                json("{\"op\":\"eq\",\"field\":\"severity\",\"value\":{\"type\":\"string\",\"value\":\"high\"}}")))
                .getMessage().contains("리터럴"));
        // 여러 유형이면 모든 유형에 있어야 한다 — DDOS에는 signature가 있지만(dpxIps) 없는 유형을 섞으면 거절
        assertTrue(rejects("ddos.attack_start", r -> r.set("applies_to", json("[\"DDOS\",\"NGFW\"]")))
                .getMessage().contains("NGFW"));
        // '*' 로그 룰은 공통 필드만
        assertTrue(rejects("ddos.attack_start", r -> r.put("applies_to", "*")).getMessage().contains("attack_phase"));
    }

    @Test
    @DisplayName("V33 거절: realtime IR 범위(정규식·긴 와일드카드)와 창 15분")
    void rejectsRealtimeScope() {
        assertTrue(rejects("ddos.attack_start", r -> r.set("filter",
                json("{\"op\":\"regex\",\"field\":\"zone\",\"pattern\":\"web.*\"}"))).getMessage().contains("regex"));
        assertTrue(rejects("ddos.attack_start", r -> r.set("clear_filter",
                json("{\"op\":\"wildcard\",\"field\":\"zone\",\"pattern\":\"*web\"}"))).getMessage().contains("와일드카드"));
        assertTrue(rejects("ddos.attack_start", r -> r.set("filter",
                json("{\"op\":\"not\",\"node\":{\"op\":\"wildcard\",\"field\":\"zone\",\"pattern\":\"w?b*\"}}")))
                .getMessage().contains("와일드카드"));
        assertTrue(rejects("fw.mass_block_same_src", r -> r.set("threshold", json("{\"window\":\"16m\",\"count_gte\":1}")))
                .getMessage().contains("15분"));
        assertTrue(rejects("ips.high_severity_attack", r -> r.set("group_by", json("[\"signature\",\"src_ip\",\"dst_ip\"]")))
                .getMessage().contains("2개"));
        // 앞 고정 + 끝 * 하나는 받는다
        ObjectNode ok = (ObjectNode) Content.read(contentDir().resolve("alerts/ddos.attack_start.json")).deepCopy();
        ok.set("filter", json("{\"op\":\"wildcard\",\"field\":\"zone\",\"pattern\":\"web*\"}"));
        assertEquals(1, AlertRules.build(Map.of("ddos.attack_start.json", ok), TestSchema.registry(), index()).size());
    }

    @Test
    @DisplayName("V33 거절: 위협 룰 자동 해결, 종류별 칸 조합")
    void rejectsKindCombos() {
        assertTrue(rejects("fw.mass_block_same_src", r -> r.put("auto_resolve", true)).getMessage().contains("자동 해결"));
        assertTrue(rejects("fw.mass_block_same_src", r -> r.set("health", json("{\"check\":\"disk.usage\"}")))
                .getMessage().contains("health"));
        assertTrue(rejects("sys.disk_low", r -> r.set("group_by", json("[\"src_ip\"]"))).getMessage().contains("group_by"));
    }

    @Test
    @DisplayName("V33 주의 질문(S30): 필드·리터럴·자리표시를 보고, 장애 룰에는 두지 않는다. realtime IR 범위는 걸지 않는다")
    void cautionRules() {
        // 위협 룰 3개 모두 주의 질문을 콘텐츠로 단다(작업 문서 S30 할 일 2)
        for (String id : java.util.List.of("fw.mass_block_same_src", "ips.high_severity_attack", "ddos.attack_start")) {
            JsonNode rule = Content.read(contentDir().resolve(AlertRules.DIR).resolve(id + ".json"));
            assertTrue(rule.path("caution").path("text").asText().contains("{count}"), id);
        }
        assertTrue(rejects("fw.mass_block_same_src", r -> ((ObjectNode) r.get("caution")).set("filter",
                json("{\"op\":\"eq\",\"field\":\"attack_phase\",\"value\":{\"type\":\"string\",\"value\":\"start\"}}")))
                .getMessage().contains("caution / filter"));
        assertTrue(rejects("ips.high_severity_attack", r -> ((ObjectNode) r.get("caution")).set("filter",
                json("{\"op\":\"eq\",\"field\":\"severity\",\"value\":{\"type\":\"string\",\"value\":\"high\"}}")))
                .getMessage().contains("리터럴"));
        assertTrue(rejects("fw.mass_block_same_src", r -> ((ObjectNode) r.get("caution")).put("text", "허용 {total}건"))
                .getMessage().contains("{total}"));
        assertTrue(rejects("fw.mass_block_same_src", r -> ((ObjectNode) r.get("caution")).put("text", "허용이 섞였다"))
                .getMessage().contains("{count}가 없다"));
        assertTrue(rejects("fw.mass_block_same_src", r -> ((ObjectNode) r.get("caution")).put("text", "허용 {count건"))
                .getMessage().contains("짝"));
        assertTrue(rejects("sys.disk_low", r -> r.set("caution",
                json("{\"filter\":{\"op\":\"exists\",\"field\":\"src_ip\"},\"text\":\"{count}\"}")))
                .getMessage().contains("caution"));
        // server(ClickHouse)가 세므로 realtime 룰이라도 주의 질문에는 정규식을 쓸 수 있다
        ObjectNode ok = (ObjectNode) Content.read(contentDir().resolve("alerts/ddos.attack_start.json")).deepCopy();
        ((ObjectNode) ok.get("caution")).set("filter", json("{\"op\":\"regex\",\"field\":\"zone\",\"pattern\":\"web.*\"}"));
        assertEquals(1, AlertRules.build(Map.of("ddos.attack_start.json", ok), TestSchema.registry(), index()).size());
    }

    @Test
    @DisplayName("V33 거절: 모르는 장애 판정·대상·인자·단계")
    void rejectsHealth() {
        assertTrue(rejects("sys.disk_low", r -> ((ObjectNode) r.get("health")).put("check", "disk.usagee"))
                .getMessage().contains("모르는 판정"));
        assertTrue(rejects("sys.disk_low", r -> r.put("scope", "device")).getMessage().contains("대상"));
        assertTrue(rejects("sys.process_down", r -> ((ObjectNode) r.path("health").path("params"))
                .put("consecutive_failure", 2)).getMessage().contains("모르는 인자"));
        assertTrue(rejects("sys.forward_disconnected", r -> ((ObjectNode) r.path("health").path("params"))
                .put("for", "60 s")).getMessage().contains("길이"));
        assertTrue(rejects("sys.process_down", r -> ((ObjectNode) r.get("health"))
                .set("levels", json("[{\"gte\":1,\"severity\":\"high\"}]"))).getMessage().contains("단계"));
        assertTrue(rejects("sys.disk_low", r -> ((ObjectNode) r.get("health"))
                .set("levels", json("[{\"gte\":0.9,\"severity\":\"high\"},{\"gte\":0.8,\"severity\":\"critical\"}]")))
                .getMessage().contains("오름차순"));
    }
}
