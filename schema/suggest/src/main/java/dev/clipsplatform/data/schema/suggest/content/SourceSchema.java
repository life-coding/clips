package dev.clipsplatform.data.schema.suggest.content;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.Collections;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 원천 {@code schema/log-schema.json}을 읽어 모듈·칸 목록으로 만든다.
 *
 * <p>원천은 고치지 않는다. 타입 표준화와 이름 중복 해소는 모두 여기서 읽은 뒤에 한다
 * (A1 산출물 §1: 원천 수정 대신 정규화 단계를 거친다).
 */
public final class SourceSchema {

    private final Map<String, SourceModule> modules;

    private SourceSchema(Map<String, SourceModule> modules) {
        // 순서를 지키는 불변 Map이다. Map.copyOf는 반복 순서를 보장하지 않고
        // JVM 실행마다 섞어서 생성물 순서가 흔들린다(결정성이 깨진다).
        this.modules = Collections.unmodifiableMap(new LinkedHashMap<>(modules));
    }

    public static SourceSchema load(Path logSchemaJson) {
        JsonNode root = Content.read(logSchemaJson);
        Map<String, SourceModule> loaded = new LinkedHashMap<>();
        root.fieldNames().forEachRemaining(moduleKey -> {
            JsonNode moduleNode = root.get(moduleKey);
            loaded.put(moduleKey, readModule(moduleKey, moduleNode, logSchemaJson));
        });
        return new SourceSchema(Content.ordered(loaded));
    }

    private static SourceModule readModule(String moduleKey, JsonNode moduleNode, Path file) {
        String where = Content.fileNameOf(file) + " / 모듈 '" + moduleKey + "'";
        List<SourceField> fields = new ArrayList<>();

        // 한 모듈 안에서 fieldName이 겹치는 일이 있다(예: 공통 헤더의 type과 데이터 칸의 type).
        // 겹치는 이름은 '<section>.<fieldName>'으로 바꿔 칸을 가리킬 수 있게 한다.
        Map<String, Integer> nameCounts = new HashMap<>();
        for (JsonNode fieldNode : moduleNode.path("fields")) {
            String name = Content.requireText(fieldNode, "fieldName", where);
            nameCounts.merge(name, 1, Integer::sum);
        }

        int columnIndex = 0;
        for (JsonNode fieldNode : moduleNode.path("fields")) {
            String fieldName = Content.requireText(fieldNode, "fieldName", where);
            String section = Content.textOrEmpty(fieldNode, "section");
            boolean duplicated = nameCounts.getOrDefault(fieldName, 0) > 1;
            String uniqueName = duplicated ? section + "." + fieldName : fieldName;
            fields.add(new SourceField(
                    columnIndex,
                    section,
                    fieldName,
                    uniqueName,
                    Content.textOrEmpty(fieldNode, "displayName"),
                    Content.textOrEmpty(fieldNode, "searchIndex"),
                    Content.requireText(fieldNode, "type", where + " / 칸 '" + fieldName + "'"),
                    Content.textOrEmpty(fieldNode, "mapper"),
                    fieldNode.hasNonNull("example") ? Optional.of(fieldNode.get("example").asText()) : Optional.empty(),
                    Content.textOrEmpty(fieldNode, "description")));
            columnIndex++;
        }

        return new SourceModule(
                moduleKey,
                Content.textOrEmpty(moduleNode, "logId"),
                Content.textOrEmpty(moduleNode, "logName"),
                Content.textOrEmpty(moduleNode, "device"),
                moduleNode.path("logFormat").path("sourceText").asText(""),
                List.copyOf(fields));
    }

    /** 모듈 키(원천의 moduleId) → 모듈. 순서는 원천 파일 순서다. */
    public Map<String, SourceModule> modules() {
        return modules;
    }

    public SourceModule module(String moduleKey) {
        SourceModule module = modules.get(moduleKey);
        if (module == null) {
            throw new IllegalStateException("원천 log-schema.json에 모듈 '" + moduleKey + "'가 없다");
        }
        return module;
    }

    /**
     * 원천 모듈 하나.
     *
     * @param key        원천의 moduleId (예: {@code traffic_allow})
     * @param logId      원천의 logId. 숫자가 아닌 모듈도 있다(예: {@code event})
     * @param device     원천의 device 표기. 한 칸에 제품 둘이 적혀 있을 수 있다
     * @param logFormatText 원천의 logFormat.sourceText (포맷·구분자를 사람 말로 적은 칸)
     * @param fields     칸 목록. 순서가 CSV 칸 순서다
     */
    public record SourceModule(
            String key,
            String logId,
            String logName,
            String device,
            String logFormatText,
            List<SourceField> fields) {

    public SourceModule {
        // 콘텐츠는 읽은 뒤 바뀌지 않는다. 방어적 복사를 생성자에 두어 불변을
        // 구조로 보장한다 (docs/coding-rules.md §4 Java: 불변을 기본으로 한다).
        fields = List.copyOf(fields);
    }

        /** 칸 이름(중복 해소된 이름)으로 칸을 찾는다. */
        public Optional<SourceField> field(String uniqueName) {
            return fields.stream().filter(f -> f.uniqueName().equals(uniqueName)).findFirst();
        }
    }

    /**
     * 원천 칸 하나.
     *
     * @param columnIndex 원천 fields 배열의 자리. CSV 칸 번호와 같다
     * @param uniqueName  모듈 안에서 겹치지 않는 이름. 겹칠 때만 {@code section.fieldName} 꼴이다
     * @param notation    원천의 타입 표기 그대로(예: {@code 숫자}). 표준 타입은 {@link TypeTable}이 정한다
     * @param example     원천의 example 값. 골든 테스트 샘플을 여기서만 만든다 (AGENTS.md §6)
     */
    public record SourceField(
            int columnIndex,
            String section,
            String fieldName,
            String uniqueName,
            String displayName,
            String searchIndex,
            String notation,
            String mapper,
            Optional<String> example,
            String description) {
    }
}
