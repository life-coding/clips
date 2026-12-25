package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;
import dev.clipsplatform.data.schema.suggest.content.SourceSchema;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 검색 프리셋 (작업 A3). {@code schema/presets/search-presets.json}을 검사하고, 범위 키를 코드값으로
 * 바꾼 생성물({@code gen/json/search-presets.json})을 만든다.
 *
 * <p>모양과 고르는 규칙은 spec/openapi/data-query.yaml {@code getSearchPreset}이 정한다. 여기서는
 * 내용만 책임진다: **프리셋의 모든 필드 이름이 그 범위에서 실제로 쓸 수 있는 이름인가.**
 * 화면이 모르는 컬럼을 그리거나, 트래픽 범위에서 위협 필드를 기본 컬럼으로 띄우는 일을 생성 단계에서 막는다.
 *
 * <p>범위별로 쓸 수 있는 이름({@link FieldIndex} 기준):
 * <ul>
 *   <li>common: 공통 필드</li>
 *   <li>카테고리 C: 공통 필드 + C의 카테고리 필드</li>
 *   <li>장비 유형 D: 공통 필드 + D가 내는 모듈에 남은 장비 고유 필드. 한 장비 유형이 여러 카테고리를
 *       내므로 카테고리 필드는 쓰지 않는다</li>
 *   <li>모듈 M: 공통 필드 + M 카테고리의 필드 + M에 남은 장비 고유 필드</li>
 * </ul>
 * 별칭은 어느 범위에서도 쓰지 않는다. 프리셋의 이름은 {@code /api/v1/logs/fields}의 {@code name}이어야 하고,
 * 그 목록에서 별칭은 원 필드의 {@code aliases}로만 나온다.
 */
public final class SearchPresets {

    static final String DEFAULT_COLUMNS = "default_columns";
    static final String POPULAR_FIELDS = "popular_fields";
    static final String HISTOGRAM_SPLIT = "histogram_split";
    private static final List<String> ITEMS = List.of(DEFAULT_COLUMNS, POPULAR_FIELDS, HISTOGRAM_SPLIT);

    /** spec SearchPreset.default_columns·popular_fields의 maxItems. */
    static final int MAX_FIELDS = 64;

    private static final List<String> SCOPE_KEYS = List.of("common", "categories", "device_types", "modules");

    private final ObjectNode generated;

    private SearchPresets(ObjectNode generated) {
        this.generated = generated;
    }

    /**
     * 프리셋 콘텐츠를 검사하고 생성물을 만든다.
     *
     * @param content 프리셋 파일의 JSON 트리. 테스트가 가짜 콘텐츠를 넣을 수 있게 파일이 아니라 트리를 받는다
     * @param where   오류 메시지에 붙일 자리(파일 경로)
     * @throws IllegalStateException 모르는 범위 키, 그 범위에서 쓸 수 없는 필드 이름, 모양 오류
     */
    public static SearchPresets build(JsonNode content, String where, Registry registry, FieldIndex index) {
        if (!content.isObject()) {
            throw new IllegalStateException(where + ": 최상위가 객체가 아니다");
        }
        for (Map.Entry<String, JsonNode> e : content.properties()) {
            String key = e.getKey();
            if (!Content.isComment(key) && !"version".equals(key) && !SCOPE_KEYS.contains(key)) {
                throw new IllegalStateException(where + ": 모르는 최상위 키 '" + key + "' — 쓸 수 있는 키: version, " + SCOPE_KEYS);
            }
        }
        JsonNode version = Content.requireNode(content, "version", where);
        if (!version.canConvertToInt() || version.asInt() < 0) {
            throw new IllegalStateException(where + ": version은 0 이상의 정수다: " + version);
        }
        Scopes scopes = new Scopes(registry, index);

        ObjectNode out = Content.newObject();
        out.put("$comment", "검색 프리셋 (작업 A3). 생성물이다 — 손으로 고치지 않는다. 원천: presets/search-presets.json. "
                + "범위 키를 코드값으로 바꿨다: categories는 카테고리 이름, device_types는 device_type 코드, "
                + "modules는 module_id 코드(모두 문자열 키). 고르는 순서는 modules → categories → device_types → common이고 "
                + "항목마다 따로 고른다. 항목이 없으면 넓은 범위를 따르고, histogram_split이 null이면 분할하지 않는다. "
                + "필드 이름은 생성 시점에 그 범위의 field-index.json 이름인지 검사했다.");
        out.put("version", version.asInt());
        out.put("schema_version", registry.schemaVersion());

        JsonNode common = Content.requireNode(content, "common", where);
        String commonWhere = where + " / common";
        for (String item : ITEMS) {
            if (!common.has(item)) {
                // 공통은 마지막 단계다. 여기서 빠진 항목은 따를 넓은 범위가 없다.
                throw new IllegalStateException(commonWhere + ": 공통 프리셋은 " + ITEMS + "를 모두 적는다. '" + item + "'이 없다");
            }
        }
        out.set("common", preset(common, commonWhere, scopes.common(), index));

        ObjectNode categoriesOut = out.putObject("categories");
        forEachScope(content, "categories", where, (key, node, scopeWhere) -> {
            Set<String> allowed = scopes.category(key, scopeWhere);
            categoriesOut.set(key, preset(node, scopeWhere, allowed, index));
        });

        Map<Integer, ObjectNode> deviceTypes = new TreeMap<>();
        forEachScope(content, "device_types", where, (key, node, scopeWhere) -> {
            DeviceTypes.DeviceType type = registry.deviceTypes().byName(key).orElseThrow(() -> new IllegalStateException(
                    scopeWhere + ": dictionaries/device-type.json에 없는 장비 유형 이름이다"));
            deviceTypes.put(type.code(), preset(node, scopeWhere, scopes.deviceType(type), index));
        });
        ObjectNode deviceTypesOut = out.putObject("device_types");
        deviceTypes.forEach((code, preset) -> deviceTypesOut.set(Integer.toString(code), preset));

        Map<Integer, ObjectNode> modules = new TreeMap<>();
        forEachScope(content, "modules", where, (key, node, scopeWhere) -> {
            Integer code = registry.moduleIds().moduleIds().get(key);
            if (code == null) {
                throw new IllegalStateException(scopeWhere + ": dictionaries/module-id.json에 없는 모듈 키다");
            }
            modules.put(code, preset(node, scopeWhere, scopes.module(key), index));
        });
        ObjectNode modulesOut = out.putObject("modules");
        modules.forEach((code, preset) -> modulesOut.set(Integer.toString(code), preset));

        return new SearchPresets(out);
    }

    /** {@code gen/json/search-presets.json}의 내용. 호출할 때마다 새 사본을 준다. */
    public ObjectNode toJson() {
        return generated.deepCopy();
    }

    private interface ScopeVisitor {
        void visit(String key, JsonNode preset, String where);
    }

    private static void forEachScope(JsonNode content, String axis, String where, ScopeVisitor visitor) {
        JsonNode node = content.get(axis);
        if (node == null || node.isNull()) {
            return;
        }
        if (!node.isObject()) {
            throw new IllegalStateException(where + " / " + axis + ": 객체가 아니다");
        }
        for (Map.Entry<String, JsonNode> e : node.properties()) {
            if (!Content.isComment(e.getKey())) {
                visitor.visit(e.getKey(), e.getValue(), where + " / " + axis + " / '" + e.getKey() + "'");
            }
        }
    }

    /** 프리셋 하나를 검사하고 적힌 항목만 옮긴다. 생략한 항목은 생략한 채로 둔다(넓은 범위를 따른다). */
    private static ObjectNode preset(JsonNode node, String where, Set<String> allowed, FieldIndex index) {
        if (!node.isObject()) {
            throw new IllegalStateException(where + ": 프리셋은 객체다");
        }
        for (Map.Entry<String, JsonNode> e : node.properties()) {
            if (!Content.isComment(e.getKey()) && !ITEMS.contains(e.getKey())) {
                throw new IllegalStateException(where + ": 모르는 항목 '" + e.getKey() + "' — 쓸 수 있는 항목: " + ITEMS);
            }
        }
        ObjectNode out = Content.newObject();
        for (String item : List.of(DEFAULT_COLUMNS, POPULAR_FIELDS)) {
            JsonNode list = node.get(item);
            if (list == null) {
                continue;
            }
            String itemWhere = where + " / " + item;
            if (!list.isArray() || list.isEmpty() || list.size() > MAX_FIELDS) {
                throw new IllegalStateException(itemWhere + ": 필드 이름 1~" + MAX_FIELDS + "개의 배열이다");
            }
            Set<String> seen = new LinkedHashSet<>();
            ArrayNode copy = out.putArray(item);
            for (JsonNode name : list) {
                String field = fieldName(name, itemWhere, allowed, index);
                if (!seen.add(field)) {
                    throw new IllegalStateException(itemWhere + ": '" + field + "'이 두 번 나온다");
                }
                copy.add(field);
            }
        }
        JsonNode split = node.get(HISTOGRAM_SPLIT);
        if (split != null) {
            if (split.isNull()) {
                out.putNull(HISTOGRAM_SPLIT);
            } else {
                out.put(HISTOGRAM_SPLIT, fieldName(split, where + " / " + HISTOGRAM_SPLIT, allowed, index));
            }
        }
        return out;
    }

    private static String fieldName(JsonNode node, String where, Set<String> allowed, FieldIndex index) {
        if (!node.isTextual()) {
            throw new IllegalStateException(where + ": 필드 이름은 문자열이다: " + node);
        }
        String name = node.asText();
        if (!allowed.contains(name)) {
            throw new IllegalStateException(where + ": '" + name + "'은 이 범위에서 쓸 수 있는 이름이 아니다. "
                    + Scopes.explain(name, index));
        }
        return name;
    }

    /** 범위별로 쓸 수 있는 이름 집합을 만든다. */
    private static final class Scopes {
        private final Registry registry;
        private final FieldIndex index;

        Scopes(Registry registry, FieldIndex index) {
            this.registry = registry;
            this.index = index;
        }

        Set<String> common() {
            Set<String> names = new LinkedHashSet<>();
            index.entries().values().stream()
                    .filter(e -> e.kind() == FieldIndex.Kind.COMMON)
                    .forEach(e -> names.add(e.name()));
            return names;
        }

        Set<String> category(String category, String where) {
            boolean known = registry.model().categories().stream().anyMatch(c -> c.name().equals(category));
            if (!known) {
                throw new IllegalStateException(where + ": model/categories.json에 없는 카테고리다");
            }
            Set<String> names = common();
            index.entries().values().stream()
                    .filter(e -> e.kind() == FieldIndex.Kind.CATEGORY && e.categories().contains(category))
                    .forEach(e -> names.add(e.name()));
            return names;
        }

        Set<String> deviceType(DeviceTypes.DeviceType type) {
            Set<String> modules = new LinkedHashSet<>();
            for (SourceSchema.SourceModule module : registry.source().modules().values()) {
                if (registry.deviceTypes().codesForSourceDevice(module.device(), "모듈 '" + module.key() + "'")
                        .contains(type.code())) {
                    modules.add(module.key());
                }
            }
            Set<String> names = common();
            index.entries().values().stream()
                    .filter(e -> e.kind() == FieldIndex.Kind.DEVICE && e.modules().stream().anyMatch(modules::contains))
                    .forEach(e -> names.add(e.name()));
            return names;
        }

        Set<String> module(String moduleKey) {
            Set<String> names = common();
            String category = registry.model().moduleCategories().get(moduleKey);
            index.entries().values().stream()
                    .filter(e -> e.kind() == FieldIndex.Kind.CATEGORY && category != null
                                    && e.categories().contains(category)
                            || e.kind() == FieldIndex.Kind.DEVICE && e.modules().contains(moduleKey))
                    .forEach(e -> names.add(e.name()));
            return names;
        }

        /** 거절한 이름이 무엇인지 알려 준다. 콘텐츠를 고치는 사람이 바로 고칠 수 있게 한다. */
        static String explain(String name, FieldIndex index) {
            return index.entry(name).map(e -> switch (e.kind()) {
                case ALIAS -> "별칭이다 — 원 필드 '" + e.aliasOf() + "'를 쓴다";
                case CATEGORY -> "카테고리 " + e.categories() + "의 필드다";
                case DEVICE -> "장비 고유 필드이고 모듈 " + e.modules() + "에만 있다";
                case COMMON -> "공통 필드다";
            }).orElse("field-index.json에 없는 이름이다");
        }
    }
}
