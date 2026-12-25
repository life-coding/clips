package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;
import dev.clipsplatform.data.schema.suggest.content.ModelField;
import dev.clipsplatform.data.schema.suggest.content.StandardType;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * F4가 남긴 숙제: {@code spec/ir/examples/}의 필드 이름이 A1이 확정한 공통 모델에 실제로 있는지
 * 검사한다 (A1 산출물 §6).
 *
 * <p>{@code spec/verify}는 JSON Schema 통과만 본다. 이름이 존재하는지는 스키마 레지스트리만 알 수
 * 있어서(spec/ir/README.md §6: 필드 이름은 A 흐름이 소유한다) 이 검사를 schema/ 안에 둔다.
 * {@code spec/}은 F4 담당이라 고치지 않는다 — 이 테스트가 깨지면 멈추고 보고한다.
 */
class IrExampleFieldNamesTest {

    @Test
    @DisplayName("IR 예제 16개가 쓰는 모든 필드 이름이 공통 모델 또는 별칭에 있다")
    void everyExampleFieldNameExists() {
        Set<String> known = knownNames();
        Map<String, List<String>> unknownByFile = new LinkedHashMap<>();

        List<Path> examples = exampleFiles();
        assertTrue(examples.size() >= 16, "IR 예제가 16개보다 적다: " + examples.size());

        for (Path example : examples) {
            JsonNode root = Content.read(example);
            Set<String> localNames = aggregationResultNames(root);
            List<String> unknown = new ArrayList<>();
            collectFieldNames(root, localNames, name -> {
                if (!known.contains(name)) {
                    unknown.add(name);
                }
            });
            if (!unknown.isEmpty()) {
                unknownByFile.put(example.getFileName().toString(), unknown);
            }
        }

        assertTrue(unknownByFile.isEmpty(),
                "IR 예제가 공통 모델에 없는 필드 이름을 쓴다: " + unknownByFile
                        + " — spec/은 F4 담당이라 여기서 고치지 않는다. 멈추고 보고한다");
    }

    @Test
    @DisplayName("미결정 I4의 결정대로 url과 session_id가 모델에 있다")
    void promotedFieldsExist() {
        Set<String> known = knownNames();
        assertTrue(known.contains("url"), "url을 threat 카테고리 필드로 올리기로 했다 (미결정 I4)");
        assertTrue(known.contains("session_id"), "session_id를 공통 필드로 올리기로 했다 (미결정 I4)");
    }

    @Test
    @DisplayName("예제가 쓰는 리터럴 타입이 미결정 I5의 결정과 맞는다")
    void literalTypesMatchDecisions() {
        Registry registry = TestSchema.registry();
        // action·category는 라벨(string), severity·proto는 코드값(정수)으로 정했다.
        assertTrue(registry.commonField("action").orElseThrow().type() == StandardType.STRING);
        assertTrue(registry.commonField("category").orElseThrow().type() == StandardType.STRING);
        assertTrue(registry.commonField("severity").orElseThrow().type() == StandardType.INT32);
        assertTrue(registry.commonField("proto").orElseThrow().type() == StandardType.INT32);

        // 예제의 리터럴 타입이 이 결정과 어긋나면 spec/ 변경이 필요하다. 어긋나는지 본다.
        List<String> mismatches = new ArrayList<>();
        for (Path example : exampleFiles()) {
            checkLiteralTypes(Content.read(example), example.getFileName().toString(), mismatches);
        }
        assertTrue(mismatches.isEmpty(), "예제 리터럴 타입이 필드 타입과 맞지 않는다: " + mismatches);
    }

    @Test
    @DisplayName("예제가 쓰는 이름 중 장비 고유 필드로만 존재하는 것은 없다")
    void noExampleUsesDeviceOnlyName() {
        // 장비 고유 필드 이름도 질의에 쓸 수 있지만(spec/ir/README.md §6), IR 예제는
        // 공통 모델 이름만 쓰기로 했다. 그래야 예제가 장비와 무관하게 유지된다.
        Set<String> modelNames = knownNames();
        Set<String> deviceOnly = new LinkedHashSet<>();
        for (Registry.ResolvedModule module : TestSchema.registry().resolvedModules()) {
            for (Registry.ResolvedColumn column : module.columns()) {
                if (!column.mapped() && !modelNames.contains(column.source().uniqueName())) {
                    deviceOnly.add(column.source().uniqueName());
                }
            }
        }
        List<String> used = new ArrayList<>();
        for (Path example : exampleFiles()) {
            JsonNode root = Content.read(example);
            collectFieldNames(root, aggregationResultNames(root), name -> {
                if (deviceOnly.contains(name)) {
                    used.add(example.getFileName() + ": " + name);
                }
            });
        }
        assertFalse(used.size() > 0, "IR 예제가 장비 고유 필드 이름을 쓴다: " + used);
    }

    /** 공통 필드 + 카테고리 필드 + 별칭. A1.md §6이 말하는 '공통 모델 또는 별칭'이다. */
    private static Set<String> knownNames() {
        Registry registry = TestSchema.registry();
        Set<String> names = new LinkedHashSet<>();
        registry.model().commonFields().forEach(field -> names.add(field.name()));
        registry.model().categories().forEach(category ->
                category.fields().forEach(field -> names.add(field.name())));
        names.addAll(registry.model().aliases().keySet());
        return names;
    }

    /**
     * 레코드 원천 예제. 원천 {@code attacks}(spec/ir/README.md §3.3, S8)·{@code entities}(§3.4, S12)의 예제는 레지스트리가 아니라
     * spec/ir/sources.json의 닫힌 필드 목록을 쓰므로 여기서 빼고 spec/verify(S8)가 그 목록으로 검사한다.
     */
    private static List<Path> exampleFiles() {
        Path examplesDir = TestSchema.specDir().resolve("ir/examples");
        try (Stream<Path> files = Files.walk(examplesDir)) {
            return files.filter(path -> path.getFileName().toString().endsWith(".json"))
                    .filter(path -> "records".equals(Content.read(path).path("source").asText("records")))
                    .sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException("IR 예제 디렉터리 읽기 실패: " + examplesDir, e);
        }
    }

    /**
     * 집계 결과 표의 컬럼 이름. {@code sort[].key}는 필드 이름이거나 지표 이름이라서
     * 지표 이름을 미리 모아 둔다 (spec/ir/README.md §5).
     */
    private static Set<String> aggregationResultNames(JsonNode root) {
        Set<String> names = new LinkedHashSet<>();
        JsonNode aggregation = root.path("aggregation");
        for (JsonNode metric : aggregation.path("metrics")) {
            names.add(metricColumnName(metric));
        }
        if (aggregation.has("metric")) {
            names.add(metricColumnName(aggregation.get("metric")));
        }
        names.add("bucket_start");
        return names;
    }

    private static String metricColumnName(JsonNode metric) {
        if (metric.hasNonNull("alias")) {
            return metric.get("alias").asText();
        }
        String op = metric.path("op").asText();
        String field = metric.path("field").asText("");
        return switch (op) {
            case "count" -> "count";
            case "sum" -> "sum_" + field;
            case "distinct_count" -> "distinct_" + field;
            case "percentile" -> "p" + metric.path("p").asInt() + "_" + field;
            default -> op + "_" + field;
        };
    }

    /** {@code field}, {@code fields}, 집계 {@code sort[].key}에 적힌 이름을 모은다. */
    private static void collectFieldNames(JsonNode node, Set<String> resultNames, java.util.function.Consumer<String> sink) {
        if (node.isObject()) {
            node.fields().forEachRemaining(entry -> {
                String key = entry.getKey();
                JsonNode value = entry.getValue();
                if ("field".equals(key) && value.isTextual()) {
                    sink.accept(value.asText());
                } else if ("fields".equals(key) && value.isArray()) {
                    value.forEach(item -> sink.accept(item.asText()));
                } else if ("key".equals(key) && value.isTextual()) {
                    // 지표 이름이면 필드가 아니다.
                    if (!resultNames.contains(value.asText())) {
                        sink.accept(value.asText());
                    }
                } else {
                    collectFieldNames(value, resultNames, sink);
                }
            });
            return;
        }
        if (node.isArray()) {
            node.forEach(item -> collectFieldNames(item, resultNames, sink));
        }
    }

    /** 비교 노드의 리터럴 타입이 필드의 선언 타입과 호환되는지 본다(spec/ir/README.md §4.3). */
    private static void checkLiteralTypes(JsonNode node, String file, List<String> mismatches) {
        if (node.isObject()) {
            JsonNode field = node.get("field");
            JsonNode value = node.get("value");
            if (field != null && field.isTextual() && value != null && value.isObject()
                    && value.hasNonNull("type")) {
                compare(file, field.asText(), value.get("type").asText(), mismatches);
            }
            JsonNode from = node.get("from");
            if (field != null && field.isTextual() && from != null && from.isObject() && from.hasNonNull("type")) {
                compare(file, field.asText(), from.get("type").asText(), mismatches);
            }
            node.fields().forEachRemaining(entry -> checkLiteralTypes(entry.getValue(), file, mismatches));
            return;
        }
        if (node.isArray()) {
            node.forEach(item -> checkLiteralTypes(item, file, mismatches));
        }
    }

    private static void compare(String file, String fieldName, String literalType, List<String> mismatches) {
        Registry registry = TestSchema.registry();
        String resolvedName = registry.model().aliases().getOrDefault(fieldName, fieldName);
        StandardType declared = registry.model().commonFields().stream()
                .filter(f -> f.name().equals(resolvedName))
                .map(ModelField::type)
                .findFirst()
                .orElseGet(() -> registry.model().categories().stream()
                        .flatMap(category -> category.fields().stream())
                        .filter(f -> f.name().equals(resolvedName))
                        .map(ModelField::type)
                        .findFirst()
                        .orElse(null));
        if (declared == null) {
            return; // 이름 존재 검사는 다른 테스트가 한다.
        }
        // int32는 IR에서 int64로 표현한다 (spec/ir/common.schema.json의 LiteralType 설명).
        String expected = switch (declared) {
            case INT32, INT64, TIMESTAMP -> declared == StandardType.TIMESTAMP ? "timestamp" : "int64";
            case STRING -> "string";
            case DOUBLE -> "double";
            case BOOL -> "bool";
            case IP -> "ip";
            case COUNTRY -> "country";
            case STRING_LIST -> "string";
            case INT64_LIST -> "int64";
        };
        // cidr는 ip 필드의 우변 전용 리터럴이다 (spec/ir/README.md §3.8, S28).
        boolean cidrOnIp = declared == StandardType.IP && "cidr".equals(literalType);
        if (!expected.equals(literalType) && !cidrOnIp) {
            mismatches.add(file + ": " + fieldName + " 선언=" + declared.wireName() + ", 리터럴=" + literalType);
        }
    }
}
