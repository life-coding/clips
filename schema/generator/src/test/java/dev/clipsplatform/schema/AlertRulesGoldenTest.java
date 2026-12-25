package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 알람 룰 골든 표본 (작업 A24, spec/content/README.md §5 V33 "골든"): 로그 룰마다 걸리는·안 걸리는 표본 로그.
 *
 * <p>표본은 {@code schema/content/alert-samples/<룰 id>.json}이고, 로그는 모듈 골든({@code schema/golden/<모듈>/expected.json} —
 * {@code log-schema.json}의 {@code example}에서 만든 정규화 레코드)에 가짜 값({@code set})을 덮어 만든다.
 * 여기서 보는 것은 <b>한 건 판정</b>(applies_to + filter, clear_filter)이다. 건수 임계·미끄럼 창·묶기는 realtime 엔진의
 * 몫이고, realtime(Go)도 같은 표본 파일로 자기 평가기를 대조할 수 있다.
 *
 * <p>평가기는 테스트 전용 참조 구현이다 — 표본의 기대값이 "필드 이름·값이 매핑과 맞는가"를 지키는 것이 목적이고,
 * 엔진의 의미(문자열 비교 규칙 등)는 IR README가 원본이다. 그래서 문자열 비교는 field-index의 collation을 따른다.
 */
class AlertRulesGoldenTest {

    private static final Path SAMPLES = TestSchema.schemaDir().resolve("content/alert-samples");

    private final Registry registry = TestSchema.registry();
    private final FieldIndex index = FieldIndex.build(registry);
    private final AlertRules rules = AlertRules.load(TestSchema.schemaDir().resolve(ContentPack.DIR), registry, index);

    @Test
    @DisplayName("로그 룰마다 표본이 있고, 셈·무시(+해소) 표본이 하나 이상씩이다")
    void everyLogRuleHasSamples() {
        for (Map.Entry<String, JsonNode> e : rules.rules().entrySet()) {
            JsonNode rule = e.getValue();
            if ("health".equals(rule.path("kind").asText())) {
                continue;
            }
            Path file = SAMPLES.resolve(e.getKey() + ".json");
            assertTrue(Files.isRegularFile(file), "골든 표본이 없다: " + file);
            JsonNode doc = Content.read(file);
            assertEquals(e.getKey(), doc.path("rule").asText(), file.toString());
            Set<String> kinds = new java.util.HashSet<>();
            doc.path("samples").forEach(s -> kinds.add(s.path("expect").asText()));
            assertTrue(kinds.contains("count") && kinds.contains("ignore"), e.getKey() + ": count·ignore 표본이 다 있어야 한다");
            if (rule.has("clear_filter")) {
                assertTrue(kinds.contains("clear"), e.getKey() + ": clear 표본이 있어야 한다");
            }
        }
    }

    @Test
    @DisplayName("표본마다 기대한 판정이 나온다 (applies_to + filter / clear_filter)")
    void samplesJudgeAsExpected() throws Exception {
        List<String> failures = new ArrayList<>();
        int checked = 0;
        try (var files = Files.list(SAMPLES)) {
            for (Path file : files.sorted().toList()) {
                JsonNode doc = Content.read(file);
                String id = doc.path("rule").asText();
                assertEquals(id + ".json", Content.fileNameOf(file));
                JsonNode rule = rules.rules().get(id);
                assertTrue(rule != null, file + ": 없는 룰 '" + id + "'");
                for (JsonNode sample : doc.path("samples")) {
                    Map<String, JsonNode> record = record(sample);
                    boolean inScope = appliesTo(rule.get("applies_to"), record);
                    boolean counts = inScope && eval(rule.get("filter"), record);
                    boolean clears = inScope && rule.has("clear_filter") && eval(rule.get("clear_filter"), record);
                    String actual = counts ? "count" : clears ? "clear" : "ignore";
                    if (counts && clears) {
                        actual = "count+clear";
                    }
                    String expect = sample.path("expect").asText();
                    if (!expect.equals(actual)) {
                        failures.add(id + " / " + sample.path("name").asText() + ": 기대 " + expect + ", 실제 " + actual);
                    }
                    for (JsonNode g : rule.path("group_by")) {
                        if (counts && !record.containsKey(g.asText())) {
                            failures.add(id + " / " + sample.path("name").asText() + ": 센 로그에 묶음 키 '" + g.asText() + "'이 없다");
                        }
                    }
                    checked++;
                }
            }
        }
        assertTrue(failures.isEmpty(), String.join("\n", failures));
        assertTrue(checked >= 6, "표본이 너무 적다: " + checked);
    }

    /** 모듈 골든의 정규화 필드 + 헤더의 장비 유형 + 표본의 덮어쓰기. */
    private Map<String, JsonNode> record(JsonNode sample) {
        String module = sample.path("from").asText();
        Path expected = TestSchema.schemaDir().resolve("golden").resolve(module).resolve("expected.json");
        assertTrue(Files.isRegularFile(expected), "모듈 골든이 없다: " + expected);
        JsonNode golden = Content.read(expected);
        Map<String, JsonNode> out = new java.util.LinkedHashMap<>();
        for (JsonNode f : golden.path("fields")) {
            out.put(f.path("name").asText(), f.path("value"));
        }
        out.put("device_type", golden.path("journal_header").path("device_type"));
        sample.path("set").properties().forEach(p -> out.put(p.getKey(), p.getValue()));
        return out;
    }

    /** 엔진은 applies_to를 {@code device_type in [코드…]}로만 쓴다(ADR-0009). */
    private boolean appliesTo(JsonNode node, Map<String, JsonNode> record) {
        if (node.isTextual() && "*".equals(node.asText())) {
            return true;
        }
        int code = record.get("device_type").asInt();
        for (JsonNode n : node) {
            if (registry.deviceTypes().byName(n.asText()).orElseThrow().code() == code) {
                return true;
            }
        }
        return false;
    }

    private boolean eval(JsonNode node, Map<String, JsonNode> record) {
        String op = node.path("op").asText();
        switch (op) {
            case "and" -> {
                for (JsonNode c : node.path("nodes")) {
                    if (!eval(c, record)) {
                        return false;
                    }
                }
                return true;
            }
            case "or" -> {
                for (JsonNode c : node.path("nodes")) {
                    if (eval(c, record)) {
                        return true;
                    }
                }
                return false;
            }
            case "not" -> {
                return !eval(node.get("node"), record);
            }
            default -> {
                // 아래에서 필드 비교
            }
        }
        String field = node.path("field").asText();
        JsonNode value = record.get(field);
        if ("exists".equals(op)) {
            return value != null && !value.isNull();
        }
        if (value == null || value.isNull()) {
            return false; // IR: 없는 필드는 비교가 거짓이다
        }
        return switch (op) {
            case "eq" -> compare(field, value, node.get("value")) == 0;
            case "ne" -> compare(field, value, node.get("value")) != 0;
            case "lt" -> compare(field, value, node.get("value")) < 0;
            case "lte" -> compare(field, value, node.get("value")) <= 0;
            case "gt" -> compare(field, value, node.get("value")) > 0;
            case "gte" -> compare(field, value, node.get("value")) >= 0;
            case "in" -> {
                for (JsonNode v : node.path("values")) {
                    if (compare(field, value, v) == 0) {
                        yield true;
                    }
                }
                yield false;
            }
            default -> {
                fail("골든 평가기가 아직 모르는 연산 '" + op + "' — 표본을 쓰기 전에 평가기에 더한다");
                yield false;
            }
        };
    }

    /** 레코드 값과 IR 리터럴 비교. 수는 수로, IP는 주소로, 문자열은 필드의 collation(ci면 대소문자 무시)으로. */
    private int compare(String field, JsonNode actual, JsonNode literal) {
        String type = literal.path("type").asText();
        JsonNode lv = literal.get("value");
        switch (type) {
            case "int64", "double" -> {
                return Double.compare(actual.asDouble(), lv.asDouble());
            }
            case "ip" -> {
                return ip(actual.asText()).compareTo(ip(lv.asText()));
            }
            default -> {
                boolean ci = index.entry(field).map(e -> "ci".equals(e.collation())).orElse(false);
                String a = actual.asText();
                String b = lv.asText();
                return ci ? a.toLowerCase(Locale.ROOT).compareTo(b.toLowerCase(Locale.ROOT)) : a.compareTo(b);
            }
        }
    }

    private static BigInteger ip(String text) {
        try {
            return new BigInteger(1, InetAddress.getByName(text).getAddress());
        } catch (UnknownHostException e) {
            throw new IllegalStateException("IP 리터럴이 아니다: " + text, e);
        }
    }
}
