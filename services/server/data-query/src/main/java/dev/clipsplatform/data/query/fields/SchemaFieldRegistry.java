package dev.clipsplatform.data.query.fields;

// 스키마 레지스트리(A 흐름)의 생성물을 읽는 FieldRegistry (작업 H2).
//
// 이 클래스에는 필드 이름·모듈 키·장비 이름이 하나도 없다. 전부 :schema:model의 생성물에서 온다.
// 그래서 스키마가 바뀌면 이 모듈은 다시 빌드만 하면 따라간다(field-index.json은 클래스패스 리소스다).
//
// 입력:
//   field-index.json  — 질의에 쓸 수 있는 이름 전체. kind(common·category·alias·device), types, categories, modules,
//                       collation·normalize(A5), description·label_dictionary(A3). 공통·카테고리와 겹치던 장비 칸은 A5부터 dev.<원래 이름>(device)이다
//   device-type.json  — 장비 유형 코드 ↔ 이름 (사전)
//   module-id.json    — 모듈 코드 사전 (원천 159개 전체)
//   Modules.MODULES   — 필드 매핑이 있는 모듈(PoC 범위)의 코드·키·카테고리·장비 유형 이름
//   FieldIds.idByName — 공통·카테고리 필드의 field_id

import dev.clipsplatform.data.query.SafeText;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.schema.Modules;
import dev.clipsplatform.data.schema.SchemaResources;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * 스키마 레지스트리 생성물 기반 {@link FieldRegistry}. 만든 뒤에는 불변이므로 스레드 안전하다.
 *
 * <p>이름 해석: 이름은 색인에서 유일하고(생성기가 별칭과 장비 고유 이름의 겹침을 빌드 실패로 막는다),
 * 별칭은 원 필드로 풀린다.
 *
 * <p>생성물이 이 클래스가 아는 모양과 다르면(모르는 {@code kind}·타입, 없는 별칭 대상 등) 만들 때
 * {@link IllegalStateException}을 던진다. 조용히 건너뛰면 필드가 사라진 채로 서버가 뜬다.
 */
public final class SchemaFieldRegistry implements FieldRegistry {

    /**
     * 색인에 있지만 질의·목록에 내놓지 않는 이름.
     *
     * <p>{@code tenant_id}는 실행 계층이 인증 주체에서 주입한다(ADR-0002, spec/ir/README.md §1). 질의가 그 이름을
     * 조건·집계에 쓰면 {@code unknown-field}로 거절한다 — 엔진의 강제 필터에 더한 <b>보조 격리 장치</b>이고
     * H1의 동작이다. 목록에서도 빼서 검증과 목록이 같은 것을 보게 한다. 장비 이름이 아니라 플랫폼 개념이다.
     */
    private static final Set<String> HIDDEN_FIELDS = Set.of("tenant_id");

    /**
     * 카테고리 없는 레코드의 {@code category} 값(lead 결정 2026-12-07, 작업 F10). 파싱하지 않은 원문 — 미등록 장비,
     * 로그 유형 없는 장비, 파싱 실패({@code module_id} 0) — 은 스키마 카테고리가 없지만 저장·검색된다. 저장소는 이 값으로
     * 원문 테이블을 고른다(ClickHouse {@code log_raw}). 이 카테고리의 필드는 공통 필드뿐이다(원문 행은 대개 비어 있다).
     */
    public static final String RAW_CATEGORY = "raw";

    private final Map<String, FieldDefinition> byName;
    private final List<FieldDefinition> ordered;
    private final Optional<Integer> schemaVersion;
    private final Set<String> categories;
    private final Map<Long, String> deviceTypeNames;
    private final Set<Long> moduleCodes;
    private final Map<Long, MappedModule> mappedModules;

    private SchemaFieldRegistry(List<FieldDefinition> fields, Optional<Integer> schemaVersion,
            Map<Long, String> deviceTypeNames, Set<Long> moduleCodes, List<MappedModule> modules) {
        Map<String, FieldDefinition> index = new HashMap<>();
        for (FieldDefinition field : fields) {
            put(index, field.name(), field);
            for (String alias : field.aliases()) {
                put(index, alias, field);
            }
        }
        this.byName = Collections.unmodifiableMap(index);
        List<FieldDefinition> sorted = new ArrayList<>(fields);
        sorted.sort((left, right) -> left.name().compareTo(right.name()));
        this.ordered = List.copyOf(sorted);
        this.schemaVersion = schemaVersion;
        this.deviceTypeNames = Collections.unmodifiableMap(new HashMap<>(deviceTypeNames));
        this.moduleCodes = Collections.unmodifiableSet(new HashSet<>(moduleCodes));

        Set<String> knownCategories = new HashSet<>();
        Map<Long, MappedModule> mapped = new HashMap<>();
        for (MappedModule module : modules) {
            knownCategories.add(module.category());
            for (String deviceType : module.deviceTypes()) {
                if (!deviceTypeNames.containsValue(deviceType)) {
                    throw new IllegalStateException("모듈 " + module.key() + "의 장비 유형이 사전에 없다: " + deviceType);
                }
            }
            if (!moduleCodes.contains(module.id())) {
                throw new IllegalStateException("매핑된 모듈의 코드가 모듈 사전에 없다: " + module.id());
            }
            if (mapped.put(module.id(), module) != null) {
                throw new IllegalStateException("모듈 코드가 겹친다: " + module.id());
            }
        }
        for (FieldDefinition field : fields) {
            knownCategories.addAll(field.categories());
        }
        knownCategories.add(RAW_CATEGORY);
        this.categories = Collections.unmodifiableSet(knownCategories);
        this.mappedModules = Collections.unmodifiableMap(mapped);
    }

    /**
     * {@code :schema:model}의 클래스패스 리소스와 생성 상수로 만든다. 한 번만 읽고 재사용한다.
     *
     * @throws IllegalStateException 생성물이 없거나 모양이 다르다 (빌드 구성 오류)
     */
    public static SchemaFieldRegistry load() {
        return Loaded.INSTANCE;
    }

    /**
     * 주어진 내용으로 만든다. 테스트가 작은 색인으로 규칙을 검증할 때 쓴다.
     *
     * @param fieldIndex field-index.json 내용
     * @param deviceTypeDictionary device-type.json 내용
     * @param moduleIdDictionary module-id.json 내용
     * @param modules 필드 매핑이 있는 모듈
     * @param fieldIds 공통·카테고리 필드 이름 → field_id
     * @throws IllegalStateException 내용의 모양이 다르다
     */
    public static SchemaFieldRegistry of(String fieldIndex, String deviceTypeDictionary, String moduleIdDictionary,
            List<MappedModule> modules, Function<String, Optional<Integer>> fieldIds) {
        JsonObject index = object(parse(fieldIndex, "field-index"), "field-index");
        return new SchemaFieldRegistry(
                readFields(index, fieldIds),
                Optional.of(intValue(index, "schema_version", "field-index")),
                readDeviceTypes(object(parse(deviceTypeDictionary, "device-type"), "device-type")),
                readModuleCodes(object(parse(moduleIdDictionary, "module-id"), "module-id")),
                modules);
    }

    @Override
    public Optional<FieldDefinition> find(String nameOrAlias) {
        return Optional.ofNullable(byName.get(nameOrAlias));
    }

    @Override
    public List<FieldDefinition> all() {
        return ordered;
    }

    @Override
    public Optional<Integer> schemaVersion() {
        return schemaVersion;
    }

    @Override
    public FieldScope scope(Optional<String> category, Optional<Long> deviceType, Optional<Long> moduleId)
            throws FieldScopeException {
        FieldScope scope = FieldScope.everything();
        if (category.isPresent()) {
            if (!categories.contains(category.get())) {
                throw new FieldScopeException("category", FieldScopeException.Reason.UNKNOWN_CODE,
                        "모르는 카테고리다: " + SafeText.safe(category.get()));
            }
            scope = scope.withCategory(category.get());
        }
        if (moduleId.isPresent()) {
            long code = moduleId.get();
            if (!moduleCodes.contains(code)) {
                throw new FieldScopeException("module_id", FieldScopeException.Reason.UNKNOWN_CODE,
                        "모듈 코드 사전에 없는 값이다: " + code);
            }
            MappedModule module = mappedModules.get(code);
            if (module == null) {
                throw new FieldScopeException("module_id", FieldScopeException.Reason.UNMAPPED,
                        "매핑되지 않은 모듈이다: " + code + ". 사전에는 있지만 이 스키마 버전에 필드 매핑이 없다");
            }
            scope = scope.withModules(List.of(module.ref()));
        }
        if (deviceType.isPresent()) {
            long code = deviceType.get();
            String name = deviceTypeNames.get(code);
            if (name == null) {
                throw new FieldScopeException("device_type", FieldScopeException.Reason.UNKNOWN_CODE,
                        "장비 유형 코드 사전에 없는 값이다: " + code);
            }
            List<FieldScope.ModuleRef> refs = new ArrayList<>();
            for (MappedModule module : mappedModules.values()) {
                if (module.deviceTypes().contains(name)) {
                    refs.add(module.ref());
                }
            }
            if (refs.isEmpty()) {
                throw new FieldScopeException("device_type", FieldScopeException.Reason.UNMAPPED,
                        "매핑되지 않은 모듈뿐인 장비 유형이다: " + code
                                + ". 사전에는 있지만 이 유형이 내는 모듈 중 필드 매핑이 있는 것이 없다");
            }
            scope = scope.withModules(refs);
        }
        return scope;
    }

    /**
     * 필드 매핑이 있는 모듈.
     *
     * @param id 모듈 코드(module_id)
     * @param key 원천 모듈 키. field-index.json의 {@code modules} 값과 같은 공간이다
     * @param category 그 모듈의 카테고리
     * @param deviceTypes 그 모듈을 내는 장비 유형 이름(device-type.json의 {@code name})
     */
    public record MappedModule(long id, String key, String category, List<String> deviceTypes) {

        public MappedModule {
            deviceTypes = List.copyOf(deviceTypes);
        }

        FieldScope.ModuleRef ref() {
            return new FieldScope.ModuleRef(key, category);
        }
    }

    // --- 읽기 ---------------------------------------------------------------------

    private static List<FieldDefinition> readFields(JsonObject index,
            Function<String, Optional<Integer>> fieldIds) {
        // 별칭은 원 필드가 모두 모인 뒤에 붙인다. 색인 순서(이름순)에 기대지 않는다.
        Map<String, Builder> builders = new LinkedHashMap<>();
        Map<String, String> aliasTargets = new TreeMap<>();
        for (Json item : array(index, "names", "field-index").items()) {
            JsonObject entry = object(item, "field-index names[]");
            String name = text(entry, "name");
            String kind = text(entry, "kind");
            if (kind.equals("alias")) {
                aliasTargets.put(name, text(entry, "alias_of"));
                continue;
            }
            if (HIDDEN_FIELDS.contains(name)) {
                continue;
            }
            FieldTier tier = tierOf(kind, name);
            List<FieldType> types = new ArrayList<>();
            for (String typeName : texts(entry, "types")) {
                types.add(FieldType.fromWireName(typeName).orElseThrow(() -> new IllegalStateException(
                        "필드 " + name + "의 타입을 모른다: " + typeName)));
            }
            Optional<Integer> fieldId = tier == FieldTier.DEVICE ? Optional.empty() : fieldIds.apply(name);
            List<String> categories = tier == FieldTier.CATEGORY ? texts(entry, "categories") : List.of();
            if (tier == FieldTier.CATEGORY && categories.isEmpty()) {
                throw new IllegalStateException("카테고리 필드에 카테고리가 없다: " + name);
            }
            List<String> modules = texts(entry, "modules");
            if (tier != FieldTier.DEVICE && !modules.isEmpty()) {
                // A5 이전 생성물의 모양이다: 같은 이름의 장비 칸 모듈을 공통·카테고리 항목에 합쳐 두어 범위 필터가
                // 카테고리 필드에 장비 모듈을 섞었다. 받아 주면 그 동작이 조용히 되살아난다.
                throw new IllegalStateException("장비 고유 필드가 아닌 " + name + "에 modules가 있다 (A5 이전 생성물)");
            }
            Collation collation = collationOf(entry, name);
            Optional<Normalization> normalize = normalizeOf(entry, name);
            Optional<String> description = optionalText(entry, "description");
            Optional<String> labelDictionary = optionalText(entry, "label_dictionary");
            if (builders.put(name, new Builder(name, types, tier, categories, fieldId, modules,
                    collation, normalize, description, labelDictionary)) != null) {
                throw new IllegalStateException("필드 이름이 겹친다: " + name);
            }
        }
        for (Map.Entry<String, String> alias : aliasTargets.entrySet()) {
            if (HIDDEN_FIELDS.contains(alias.getValue())) {
                // 숨긴 필드의 별칭도 숨긴다. 별칭으로 우회하지 못하게 한다.
                continue;
            }
            Builder target = builders.get(alias.getValue());
            if (target == null) {
                throw new IllegalStateException("별칭 " + alias.getKey() + "의 대상이 없다: " + alias.getValue());
            }
            target.aliases.add(alias.getKey());
        }
        List<FieldDefinition> fields = new ArrayList<>();
        for (Builder builder : builders.values()) {
            fields.add(builder.build());
        }
        return fields;
    }

    private static FieldTier tierOf(String kind, String name) {
        for (FieldTier tier : FieldTier.values()) {
            if (tier.wireName().equals(kind)) {
                return tier;
            }
        }
        throw new IllegalStateException("필드 " + name + "의 kind를 모른다: " + kind);
    }

    /** 필수다. 없으면 A5 이전 생성물이라 대소문자 규칙을 알 수 없다 — 기본값으로 메우지 않는다. */
    private static Collation collationOf(JsonObject entry, String name) {
        if (!entry.has("collation")) {
            throw new IllegalStateException("필드 " + name + "에 collation이 없다 (A5 이전 생성물)");
        }
        String value = text(entry, "collation");
        return Collation.fromWireName(value).orElseThrow(() -> new IllegalStateException(
                "필드 " + name + "의 collation을 모른다: " + value));
    }

    private static Optional<Normalization> normalizeOf(JsonObject entry, String name) {
        if (!entry.has("normalize")) {
            return Optional.empty();
        }
        String value = text(entry, "normalize");
        return Optional.of(Normalization.fromWireName(value).orElseThrow(() -> new IllegalStateException(
                "필드 " + name + "의 normalize를 모른다: " + value)));
    }

    private static Map<Long, String> readDeviceTypes(JsonObject dictionary) {
        Map<Long, String> names = new HashMap<>();
        for (Json item : array(dictionary, "device_types", "device-type").items()) {
            JsonObject entry = object(item, "device-type device_types[]");
            long code = intValue(entry, "code", "device-type");
            if (names.put(code, text(entry, "name")) != null) {
                throw new IllegalStateException("장비 유형 코드가 겹친다: " + code);
            }
        }
        return names;
    }

    private static Set<Long> readModuleCodes(JsonObject dictionary) {
        Set<Long> codes = new HashSet<>();
        for (Json item : array(dictionary, "modules", "module-id").items()) {
            codes.add((long) intValue(object(item, "module-id modules[]"), "module_id", "module-id"));
        }
        return codes;
    }

    private static Json parse(String text, String what) {
        try {
            return Json.parse(text);
        } catch (JsonParseException e) {
            throw new IllegalStateException(what + "을(를) JSON으로 읽을 수 없다 (" + e.line() + "행 " + e.column() + "열)", e);
        }
    }

    private static JsonObject object(Json value, String what) {
        if (value instanceof JsonObject object) {
            return object;
        }
        throw new IllegalStateException(what + "은(는) 객체여야 한다");
    }

    private static JsonArray array(JsonObject object, String name, String what) {
        if (object.find(name).orElse(null) instanceof JsonArray array) {
            return array;
        }
        throw new IllegalStateException(what + "의 " + name + "은(는) 배열이어야 한다");
    }

    private static String text(JsonObject object, String name) {
        if (object.find(name).orElse(null) instanceof JsonString string) {
            return string.value();
        }
        throw new IllegalStateException(name + "은(는) 문자열이어야 한다");
    }

    /**
     * 없으면 빈 값. 있으면 문자열이어야 한다.
     *
     * <p>생성기는 값이 없을 때 키를 두지 않는다(field-index.json {@code $comment}). {@code null}을 빈 값으로 받아 주지
     * 않는 이유: 생성물 모양이 바뀐 것이므로 조용히 넘기지 않는다.
     */
    private static Optional<String> optionalText(JsonObject object, String name) {
        return object.has(name) ? Optional.of(text(object, name)) : Optional.empty();
    }

    /** 없으면 빈 목록. 있으면 문자열 배열이어야 한다. */
    private static List<String> texts(JsonObject object, String name) {
        if (!object.has(name)) {
            return List.of();
        }
        Set<String> values = new LinkedHashSet<>();
        for (Json item : array(object, name, "field-index").items()) {
            if (!(item instanceof JsonString string)) {
                throw new IllegalStateException(name + "의 원소는 문자열이어야 한다");
            }
            values.add(string.value());
        }
        return List.copyOf(values);
    }

    private static int intValue(JsonObject object, String name, String what) {
        if (object.find(name).orElse(null) instanceof JsonNumber number && number.integral()
                && number.longValue() >= 0 && number.longValue() <= Integer.MAX_VALUE) {
            return (int) number.longValue();
        }
        throw new IllegalStateException(what + "의 " + name + "은(는) 0 이상의 정수여야 한다");
    }

    private static void put(Map<String, FieldDefinition> index, String name, FieldDefinition field) {
        FieldDefinition previous = index.put(name, field);
        if (previous != null) {
            throw new IllegalStateException(
                    "필드 이름·별칭이 겹친다: " + name + " (" + previous.name() + ", " + field.name() + ")");
        }
    }

    private static String readResource(String path) {
        try (InputStream in = SchemaResources.open(path)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("스키마 리소스를 읽을 수 없다: " + path, e);
        }
    }

    /** 색인을 만드는 동안만 쓰는 가변 모음. 밖으로 새지 않는다. */
    private static final class Builder {
        private final String name;
        private final List<FieldType> types;
        private final FieldTier tier;
        private final List<String> categories;
        private final Optional<Integer> fieldId;
        private final List<String> modules;
        private final Collation collation;
        private final Optional<Normalization> normalize;
        private final Optional<String> description;
        private final Optional<String> labelDictionary;
        private final List<String> aliases = new ArrayList<>();

        Builder(String name, List<FieldType> types, FieldTier tier, List<String> categories,
                Optional<Integer> fieldId, List<String> modules, Collation collation,
                Optional<Normalization> normalize, Optional<String> description,
                Optional<String> labelDictionary) {
            this.name = name;
            this.types = types;
            this.tier = tier;
            this.categories = categories;
            this.fieldId = fieldId;
            this.modules = modules;
            this.collation = collation;
            this.normalize = normalize;
            this.description = description;
            this.labelDictionary = labelDictionary;
        }

        FieldDefinition build() {
            // searchable·aggregatable은 생성물에 정보가 없다. 모든 이름이 질의용 색인에 있으므로 true로 둔다.
            // description·label_dictionary는 생성물(A3)의 값 그대로다. 별칭 항목에는 없다 — 원 필드의 것을 쓴다.
            // label_dictionary가 가리키는 사전이 실제로 있는지는 생성기가 본다(schema/README.md §10).
            return new FieldDefinition(name, types, tier, categories, fieldId, aliases, modules,
                    collation, normalize, true, true, description, labelDictionary);
        }
    }

    /** {@link #load()}의 지연 초기화. 클래스 초기화가 한 번만 일어나는 것을 이용한다. */
    private static final class Loaded {
        private static final SchemaFieldRegistry INSTANCE = fromClasspath();

        private Loaded() {
        }

        private static SchemaFieldRegistry fromClasspath() {
            List<MappedModule> modules = new ArrayList<>();
            for (Modules.Module module : Modules.MODULES) {
                modules.add(new MappedModule(module.id(), module.key(), module.category(), module.deviceTypes()));
            }
            SchemaFieldRegistry registry = of(
                    readResource(SchemaResources.FIELD_INDEX),
                    readResource(SchemaResources.DEVICE_TYPE),
                    readResource(SchemaResources.MODULE_ID),
                    modules,
                    FieldIds::idByName);
            if (!registry.schemaVersion().equals(Optional.of(FieldIds.SCHEMA_VERSION))) {
                // 리소스와 생성 상수는 같은 생성기 실행에서 나온다. 어긋나면 클래스패스가 섞인 것이다.
                throw new IllegalStateException("field-index.json의 schema_version이 생성 상수와 다르다: "
                        + registry.schemaVersion() + " != " + FieldIds.SCHEMA_VERSION);
            }
            return registry;
        }
    }
}
