package dev.clipsplatform.data.schema.suggest.content;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.Collections;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 공통 모델 정의: 공통 필드, 카테고리와 카테고리 필드, 별칭, 모듈 → 카테고리.
 * 입력은 {@code schema/model/common-fields.json}, {@code categories.json}, {@code aliases.json}이다.
 *
 * <p>선언 순서가 field_id 할당 순서라서 목록의 순서를 보존한다 (A1 산출물 §2: 한 번 부여한
 * field_id는 재사용·변경하지 않는다).
 */
public final class Model {

    private final List<ModelField> commonFields;
    private final List<CategoryDef> categories;
    private final Map<String, String> moduleCategories;
    private final Map<String, String> aliases;

    private Model(List<ModelField> commonFields,
                  List<CategoryDef> categories,
                  Map<String, String> moduleCategories,
                  Map<String, String> aliases) {
        this.commonFields = List.copyOf(commonFields);
        this.categories = List.copyOf(categories);
        // 순서를 지키는 불변 Map이다. Map.copyOf는 반복 순서를 보장하지 않고
        // JVM 실행마다 섞어서 생성물 순서가 흔들린다(결정성이 깨진다).
        this.moduleCategories = Collections.unmodifiableMap(new LinkedHashMap<>(moduleCategories));
        // 순서를 지키는 불변 Map이다. Map.copyOf는 반복 순서를 보장하지 않고
        // JVM 실행마다 섞어서 생성물 순서가 흔들린다(결정성이 깨진다).
        this.aliases = Collections.unmodifiableMap(new LinkedHashMap<>(aliases));
    }

    public static Model load(Path modelDir, TypeTable typeTable) {
        Path commonFile = modelDir.resolve("common-fields.json");
        List<ModelField> common = new ArrayList<>();
        for (JsonNode node : Content.requireNode(Content.read(commonFile), "fields", commonFile.toString())) {
            common.add(readField(node, ModelField.Layer.COMMON, "", "", typeTable, commonFile));
        }

        Path categoriesFile = modelDir.resolve("categories.json");
        JsonNode categoriesRoot = Content.read(categoriesFile);
        List<CategoryDef> categoryDefs = new ArrayList<>();
        for (JsonNode categoryNode : Content.requireNode(categoriesRoot, "categories", categoriesFile.toString())) {
            String name = Content.requireText(categoryNode, "name", categoriesFile.toString());
            JsonNode block = Content.requireNode(categoryNode, "field_id_block", categoriesFile + " / " + name);
            List<ModelField> fields = new ArrayList<>();
            for (JsonNode fieldNode : categoryNode.path("fields")) {
                fields.add(readField(fieldNode, ModelField.Layer.CATEGORY, name, "", typeTable, categoriesFile));
            }
            List<Integer> ocsfClasses = new ArrayList<>();
            for (JsonNode uid : Content.requireNode(categoryNode, "ocsf_classes", categoriesFile + " / " + name)) {
                ocsfClasses.add(uid.asInt());
            }
            categoryDefs.add(new CategoryDef(name, block.get(0).asInt(), block.get(1).asInt(), List.copyOf(fields),
                    List.copyOf(ocsfClasses)));
        }

        Map<String, String> moduleCategories = new LinkedHashMap<>();
        JsonNode moduleCategoryNode = Content.requireNode(categoriesRoot, "module_categories", categoriesFile.toString());
        moduleCategoryNode.fieldNames().forEachRemaining(moduleKey -> {
            if (!Content.isComment(moduleKey)) {
                moduleCategories.put(moduleKey, moduleCategoryNode.get(moduleKey).asText());
            }
        });

        Path aliasFile = modelDir.resolve("aliases.json");
        Map<String, String> aliases = new LinkedHashMap<>();
        JsonNode aliasNode = Content.requireNode(Content.read(aliasFile), "aliases", aliasFile.toString());
        aliasNode.fieldNames().forEachRemaining(alias -> {
            if (!Content.isComment(alias)) {
                aliases.put(alias, aliasNode.get(alias).asText());
            }
        });

        return new Model(List.copyOf(common), List.copyOf(categoryDefs),
                Content.ordered(moduleCategories), Content.ordered(aliases));
    }

    private static ModelField readField(JsonNode node,
                                        ModelField.Layer layer,
                                        String category,
                                        String module,
                                        TypeTable typeTable,
                                        Path file) {
        String name = Content.requireText(node, "name", file.toString());
        StandardType type = StandardType.ofWireName(Content.requireText(node, "type", file + " / " + name));
        String collation = node.path("collation").asText(typeTable.defaultCollation(type));
        List<String> enumValues = Content.textList(node, "enum");
        return new ModelField(
                name,
                type,
                collation,
                layer,
                category,
                module,
                node.path("journal").asText("field"),
                node.path("ocsf_path").asText(""),
                node.path("required").asBoolean(false),
                enumValues,
                // severity는 사전을 scale로 가리킨다(눈금이라서). 둘 다 표시용 사전 이름이다 (작업 A3).
                node.path("dictionary").asText(node.path("scale").asText("")),
                node.path("description").asText(""));
    }

    /**
     * 손으로 쓴 별칭 뒤에 자동 별칭(OCSF 경로 → 필드, 작업 A6)을 붙인 사본. 순서는 손으로 쓴 것 먼저다.
     *
     * @throws IllegalStateException 같은 별칭이 양쪽에 있을 때
     */
    public Model withAutoAliases(Map<String, String> autoAliases) {
        Map<String, String> merged = new LinkedHashMap<>(aliases);
        autoAliases.forEach((alias, target) -> {
            if (merged.putIfAbsent(alias, target) != null) {
                throw new IllegalStateException("자동 별칭 '" + alias + "'이 손으로 쓴 별칭과 겹친다");
            }
        });
        return new Model(commonFields, categories, moduleCategories, merged);
    }

    public List<ModelField> commonFields() {
        return commonFields;
    }

    public List<CategoryDef> categories() {
        return categories;
    }

    /** 모듈 키 → 카테고리 이름. v0 범위(PoC 10개 모듈)만 들어 있다. */
    public Map<String, String> moduleCategories() {
        return moduleCategories;
    }

    /** 별칭 → 공통·카테고리 필드 이름. */
    public Map<String, String> aliases() {
        return aliases;
    }

    public CategoryDef category(String name) {
        return categories.stream()
                .filter(c -> c.name().equals(name))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "categories.json에 카테고리 '" + name + "'가 없다"));
    }

    /**
     * 카테고리 하나.
     *
     * @param fieldIdFrom field_id 블록의 시작. 카테고리별로 블록을 나눠 두면 뒤에 필드를 추가해도
     *                    다른 카테고리의 번호를 건드리지 않는다
     * @param ocsfClasses 이 카테고리의 모듈이 쓸 수 있는 OCSF class_uid (작업 A6). 모듈 매핑의 ocsf.class_uid가 이 안에 있어야 한다
     */
    public record CategoryDef(String name, int fieldIdFrom, int fieldIdTo, List<ModelField> fields,
                              List<Integer> ocsfClasses) {

    public CategoryDef {
        // 콘텐츠는 읽은 뒤 바뀌지 않는다. 방어적 복사를 생성자에 두어 불변을
        // 구조로 보장한다 (docs/coding-rules.md §4 Java: 불변을 기본으로 한다).
        fields = List.copyOf(fields);
        ocsfClasses = List.copyOf(ocsfClasses);
    }
    }
}
