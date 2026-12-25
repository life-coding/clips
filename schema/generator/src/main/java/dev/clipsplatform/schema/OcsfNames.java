package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;
import dev.clipsplatform.data.schema.suggest.content.Model;
import dev.clipsplatform.data.schema.suggest.content.ModelField;
import dev.clipsplatform.data.schema.suggest.content.OcsfSchema;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 평탄화 이름 규칙과 자동 별칭 (작업 A6, ADR-0011 §4). 입력은 {@code schema/model/ocsf-names.json}.
 *
 * <p>하는 일: (1) 모든 공통·카테고리 필드의 {@code ocsf_path}를 OCSF 스냅샷으로 검사한다, (2) 이름이 규칙
 * ({@code 객체 약어 + _ + 잎})과 다르면 예외 목록에 있어야 한다, (3) 필드 이름끼리·Journal 헤더 이름과
 * 겹치면 실패한다, (4) 1:1 대응인 경로를 자동 별칭으로 만든다. 모두 빌드 실패로 알린다 — 자동으로 접미어를
 * 붙이거나 조용히 건너뛰지 않는다.
 */
final class OcsfNames {

    private final Map<String, String> abbreviations;
    private final Map<String, String> exceptions;
    private final Map<String, String> autoAliasExclusions;

    private OcsfNames(Map<String, String> abbreviations,
                      Map<String, String> exceptions,
                      Map<String, String> autoAliasExclusions) {
        this.abbreviations = Content.ordered(abbreviations);
        this.exceptions = Content.ordered(exceptions);
        this.autoAliasExclusions = Content.ordered(autoAliasExclusions);
    }

    static OcsfNames load(Path file) {
        JsonNode root = Content.read(file);
        String where = file.toString();
        return new OcsfNames(
                textMap(Content.requireNode(root, "object_abbreviations", where)),
                textMap(Content.requireNode(root, "name_exceptions", where)),
                textMap(Content.requireNode(root, "auto_alias_exclusions", where)));
    }

    /** 테스트가 규칙만 따로 시험할 때 쓴다. */
    static OcsfNames of(Map<String, String> abbreviations,
                        Map<String, String> exceptions,
                        Map<String, String> autoAliasExclusions) {
        return new OcsfNames(abbreviations, exceptions, autoAliasExclusions);
    }

    private static Map<String, String> textMap(JsonNode node) {
        Map<String, String> out = new LinkedHashMap<>();
        node.properties().forEach(e -> {
            if (!Content.isComment(e.getKey())) {
                out.put(e.getKey(), e.getValue().asText());
            }
        });
        return out;
    }

    /**
     * 규칙으로 만든 이름. 한 조각이면 그대로, 아니면 잎 앞의 객체 조각들을 약어로 바꿔 {@code _}로 잇는다.
     *
     * @throws IllegalStateException 약어 표에 없는 객체를 지날 때
     */
    String ruleName(String path, String where) {
        String[] parts = path.split("\\.", -1);
        if (parts.length == 1) {
            return path;
        }
        List<String> pieces = new ArrayList<>();
        for (int i = 0; i < parts.length - 1; i++) {
            String abbreviation = abbreviations.get(parts[i]);
            if (abbreviation == null) {
                throw new IllegalStateException(where + ": ocsf_path '" + path + "'의 객체 '" + parts[i]
                        + "'에 약어가 없다. model/ocsf-names.json의 object_abbreviations에 먼저 정한다");
            }
            if (!abbreviation.isEmpty()) {
                pieces.add(abbreviation);
            }
        }
        pieces.add(parts[parts.length - 1]);
        return String.join("_", pieces);
    }

    /**
     * 모델 전체를 검사하고 자동 별칭(경로 → 필드 이름)을 돌려준다.
     *
     * @param headerOnlyNames 공통 필드와 이름이 다른 Journal 최상위 필드(event_time_us …)
     * @param handAliases     {@code aliases.json}의 손으로 쓴 별칭
     */
    Map<String, String> checkAndBuildAliases(Model model,
                                             OcsfSchema ocsf,
                                             Collection<String> headerOnlyNames,
                                             Map<String, String> handAliases) {
        List<ModelField> fields = new ArrayList<>(model.commonFields());
        Map<ModelField, List<OcsfSchema.OcsfClass>> scopes = new LinkedHashMap<>();
        List<OcsfSchema.OcsfClass> all = ocsf.allUsableClasses();
        model.commonFields().forEach(f -> scopes.put(f, all));
        for (Model.CategoryDef category : model.categories()) {
            List<OcsfSchema.OcsfClass> classes = new ArrayList<>();
            for (int uid : category.ocsfClasses()) {
                classes.add(ocsf.requireUsableClass(uid, "categories.json / " + category.name() + " / ocsf_classes"));
            }
            if (classes.isEmpty() && !category.fields().isEmpty()) {
                throw new IllegalStateException("categories.json / " + category.name()
                        + ": 필드가 있는 카테고리는 ocsf_classes가 비면 안 된다");
            }
            for (ModelField field : category.fields()) {
                fields.add(field);
                scopes.put(field, classes);
            }
        }

        Set<String> names = new LinkedHashSet<>();
        Map<String, List<String>> fieldsByPath = new LinkedHashMap<>();
        Set<String> arrayPaths = new LinkedHashSet<>();
        Set<String> usedExceptions = new LinkedHashSet<>();
        for (ModelField field : fields) {
            String where = where(field);
            if (!names.add(field.name())) {
                throw new IllegalStateException(where + ": 필드 이름 '" + field.name()
                        + "'이 다른 공통·카테고리 필드와 겹친다. 이름 공간은 하나다(field-index)");
            }
            if (headerOnlyNames.contains(field.name())) {
                throw new IllegalStateException(where + ": 필드 이름 '" + field.name() + "'이 Journal 헤더 이름과 겹친다");
            }
            String path = field.ocsfPath();
            if (path.isEmpty()) {
                continue;
            }
            if (ocsf.checkPath(path, scopes.get(field), where)) {
                arrayPaths.add(path);
            }
            fieldsByPath.computeIfAbsent(path, p -> new ArrayList<>()).add(field.name());
            if (path.startsWith(OcsfSchema.UNMAPPED_PREFIX)) {
                continue;
            }
            String rule = ruleName(path, where);
            if (!rule.equals(field.name())) {
                if (!exceptions.containsKey(field.name())) {
                    throw new IllegalStateException(where + ": 이름 '" + field.name() + "'이 규칙 이름 '" + rule
                            + "'과 다르다. 규칙 이름을 쓰거나, 겹침 등 이유가 있으면 model/ocsf-names.json의 name_exceptions에 적는다");
                }
                usedExceptions.add(field.name());
            }
        }
        for (String name : exceptions.keySet()) {
            if (!usedExceptions.contains(name)) {
                throw new IllegalStateException("model/ocsf-names.json: name_exceptions의 '" + name
                        + "'은 필요 없다(그런 필드가 없거나 이름이 규칙과 같다). 목록에서 뺀다");
            }
        }

        Map<String, String> auto = new LinkedHashMap<>();
        Set<String> usedExclusions = new LinkedHashSet<>();
        fieldsByPath.forEach((path, owners) -> {
            if (owners.size() != 1 || path.startsWith(OcsfSchema.UNMAPPED_PREFIX)
                    || arrayPaths.contains(path) || path.equals(owners.get(0))) {
                return;
            }
            if (autoAliasExclusions.containsKey(path)) {
                usedExclusions.add(path);
                return;
            }
            if (handAliases.containsKey(path)) {
                throw new IllegalStateException("자동 별칭 '" + path + "' → '" + owners.get(0)
                        + "'이 aliases.json의 손으로 쓴 별칭과 겹친다. 손으로 쓴 쪽을 뺀다");
            }
            if (names.contains(path)) {
                throw new IllegalStateException("자동 별칭 '" + path + "'이 필드 이름과 겹친다");
            }
            auto.put(path, owners.get(0));
        });
        for (String path : autoAliasExclusions.keySet()) {
            if (!usedExclusions.contains(path)) {
                throw new IllegalStateException("model/ocsf-names.json: auto_alias_exclusions의 '" + path
                        + "'은 자동 별칭 후보가 아니다. 목록에서 뺀다");
            }
        }
        return Content.ordered(auto);
    }

    private static String where(ModelField field) {
        return field.layer() == ModelField.Layer.COMMON
                ? "common-fields.json / " + field.name()
                : "categories.json / " + field.category() + "." + field.name();
    }
}
