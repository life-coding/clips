package dev.clipsplatform.data.query.catalog;

// 범위별 검색 프리셋 (작업 H3). 원천: :schema:model의 schema/gen/json/search-presets.json (A3 생성물).
// 고르는 규칙: spec/openapi/data-query.yaml GET /api/v1/logs/presets.
//
// 이 클래스에는 카테고리·장비·모듈 이름이 하나도 없다. 범위별 차이는 전부 콘텐츠가 표현한다 (ADR-0009).
// 기동 때 한 번 읽어 불변으로 들고 있고, 요청마다 JSON을 파싱하지 않는다.

import dev.clipsplatform.data.query.SafeText;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.FieldScopeException;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.data.schema.SchemaResources;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 검색 프리셋 모음과 고르는 규칙. 만든 뒤에는 불변이므로 스레드 안전하다.
 *
 * <p><b>고르는 규칙.</b> 후보를 {@code module_id} → {@code category} → {@code device_type} → 공통 순으로 세우고,
 * <b>항목마다</b> 처음으로 값을 정의한 후보를 쓴다. 항목을 생략한 프리셋은 넓은 범위를 따르고,
 * {@code histogram_split}을 {@code null}로 적은 프리셋은 "분할하지 않는다"를 정의한 것이다.
 * {@code module_id}만 주고 {@code category}를 생략하면 모듈의 카테고리({@code module_id} 사전의 {@code category})로 채운다.
 *
 * <p><b>레지스트리에 없는 필드.</b> 프리셋이 가리키는 필드가 필드 레지스트리에 없으면(콘텐츠 불일치) 그 필드를 뺀다.
 * {@code histogram_split}이 그런 필드면 빈 값(분할하지 않음)이 된다 — 출처 단계는 그대로다. 만들 때 한 번 거른다.
 */
public final class SearchPresets {

    private static final System.Logger LOG = System.getLogger(SearchPresets.class.getName());

    /** 범위 축의 이름. spec의 쿼리 파라미터 이름이고, 사전 이름이기도 하다(spec {@code DictionaryName} 설명). */
    public static final String CATEGORY = "category";

    /** 장비 유형 축과 그 사전의 이름. */
    public static final String DEVICE_TYPE = "device_type";

    /** 모듈 축과 그 사전의 이름. */
    public static final String MODULE_ID = "module_id";

    /** spec {@code SearchPreset.default_columns.maxItems}·{@code popular_fields.maxItems}. */
    private static final int MAX_LIST_ITEMS = 64;

    private static final String DEFAULT_COLUMNS = "default_columns";
    private static final String POPULAR_FIELDS = "popular_fields";
    private static final String HISTOGRAM_SPLIT = "histogram_split";

    private static final Set<String> MEMBERS =
            Set.of("$comment", "version", "schema_version", "common", "categories", "device_types", "modules");
    private static final Set<String> PRESET_MEMBERS = Set.of(DEFAULT_COLUMNS, POPULAR_FIELDS, HISTOGRAM_SPLIT);

    private final long version;
    private final long schemaVersion;
    private final Preset common;
    private final Map<String, Preset> byCategory;
    private final Map<Long, Preset> byDeviceType;
    private final Map<Long, Preset> byModule;
    private final DisplayDictionary deviceTypes;
    private final DisplayDictionary modules;
    private final Set<String> categories;

    private SearchPresets(long version, long schemaVersion, Preset common, Map<String, Preset> byCategory,
            Map<Long, Preset> byDeviceType, Map<Long, Preset> byModule, DisplayDictionary deviceTypes,
            DisplayDictionary modules) {
        this.version = version;
        this.schemaVersion = schemaVersion;
        this.common = common;
        this.byCategory = Collections.unmodifiableMap(byCategory);
        this.byDeviceType = Collections.unmodifiableMap(byDeviceType);
        this.byModule = Collections.unmodifiableMap(byModule);
        this.deviceTypes = deviceTypes;
        this.modules = modules;
        // 카테고리에는 표시용 사전이 따로 없다. "사전에 있는 카테고리"는 module_id 사전 항목의 category 값이다.
        // 프리셋의 카테고리 키도 더한다 — 생성기가 model/categories.json으로 검사한 이름이라 받아 줄 값이다.
        Set<String> known = new HashSet<>(byCategory.keySet());
        for (Json item : modules.entries().items()) {
            moduleCategory((JsonObject) item).ifPresent(known::add);
        }
        this.categories = Collections.unmodifiableSet(known);
    }

    /**
     * {@code :schema:model}의 클래스패스 리소스로 만든다. 한 번만 읽고 재사용한다.
     *
     * @throws IllegalStateException 생성물이 없거나 모양이 다르거나, 사전·필드 레지스트리와 스키마 버전이 다르다
     */
    public static SearchPresets load(DisplayDictionaries dictionaries, FieldRegistry fields) {
        SearchPresets presets = of(ContentReader.resource(SchemaResources.SEARCH_PRESETS), dictionaries, fields);
        // 세 생성물은 같은 생성기 실행에서 나온다. 버전이 어긋나면 클래스패스가 섞인 것이다.
        if (presets.schemaVersion != dictionaries.schemaVersion()
                || !fields.schemaVersion().equals(Optional.of((int) presets.schemaVersion))) {
            throw new IllegalStateException("search-presets.json의 schema_version(" + presets.schemaVersion
                    + ")이 사전(" + dictionaries.schemaVersion() + ")·필드 레지스트리(" + fields.schemaVersion()
                    + ")와 다르다");
        }
        return presets;
    }

    /**
     * 주어진 내용으로 만든다.
     *
     * @param generated gen/json/search-presets.json 모양의 내용
     * @param dictionaries 범위 값({@code device_type}·{@code module_id})을 검증할 사전. 두 사전이 있어야 한다
     * @param fields 프리셋 필드를 거를 레지스트리
     * @throws IllegalStateException 모양이 다르거나, 공통 프리셋이 세 항목을 다 정의하지 않았거나,
     *         범위 키가 사전에 없다
     */
    public static SearchPresets of(String generated, DisplayDictionaries dictionaries, FieldRegistry fields) {
        JsonObject root = ContentReader.document(generated, "search-presets.json");
        ContentReader.allowOnly(root, MEMBERS, "search-presets.json");
        DisplayDictionary deviceTypes = intDictionary(dictionaries, DEVICE_TYPE);
        DisplayDictionary modules = intDictionary(dictionaries, MODULE_ID);
        Dropped dropped = new Dropped();

        Preset common = Preset.read(ContentReader.object(root, "common", "search-presets.json"), "common",
                fields, dropped);
        if (common.defaultColumns.isEmpty() || common.popularFields.isEmpty() || !common.histogramDefined) {
            // 공통은 마지막 단계라 따를 넓은 범위가 없다 (schema/README.md §10).
            throw new IllegalStateException("공통 프리셋은 세 항목을 모두 정의해야 한다");
        }
        Map<String, Preset> byCategory = new HashMap<>();
        JsonObject categoryNode = ContentReader.object(root, "categories", "search-presets.json");
        for (String key : categoryNode.names()) {
            byCategory.put(key, Preset.read(ContentReader.object(categoryNode, key, "categories"),
                    "categories." + key, fields, dropped));
        }
        Map<Long, Preset> byDeviceType = readCoded(root, "device_types", deviceTypes, fields, dropped);
        Map<Long, Preset> byModule = readCoded(root, "modules", modules, fields, dropped);
        if (!dropped.names.isEmpty()) {
            // 콘텐츠 불일치다. 기동은 막지 않는다(spec: 빼고 돌려준다). 이름은 콘텐츠에서 온 것이라 로그에 써도 된다.
            LOG.log(System.Logger.Level.WARNING, "프리셋이 가리키는 필드가 레지스트리에 없어 뺐다: {0}", dropped.names);
        }
        return new SearchPresets(
                ContentReader.count(root, "version", "search-presets.json"),
                ContentReader.count(root, "schema_version", "search-presets.json"),
                common, byCategory, byDeviceType, byModule, deviceTypes, modules);
    }

    /**
     * 범위에 맞는 프리셋을 고른다.
     *
     * @param category 카테고리 이름. 형식 검증(패턴·길이)은 호출자가 한다
     * @param deviceType 장비 유형 코드
     * @param moduleId 모듈 코드
     * @return 고른 프리셋. 사전에 있지만 프리셋이 없는 값은 다음 단계로 넘어갈 뿐 오류가 아니다
     * @throws FieldScopeException 값이 사전에 없다({@link FieldScopeException.Reason#UNKNOWN_CODE}).
     *         오타가 조용히 공통 프리셋으로 바뀌지 않게 한다
     */
    public SelectedPreset select(Optional<String> category, Optional<Long> deviceType, Optional<Long> moduleId)
            throws FieldScopeException {
        if (category.isPresent() && !categories.contains(category.get())) {
            throw new FieldScopeException(CATEGORY, FieldScopeException.Reason.UNKNOWN_CODE,
                    "모르는 카테고리다: " + SafeText.safe(category.get()));
        }
        if (deviceType.isPresent() && deviceTypes.entry(deviceType.get()).isEmpty()) {
            throw new FieldScopeException(DEVICE_TYPE, FieldScopeException.Reason.UNKNOWN_CODE,
                    "장비 유형 코드 사전에 없는 값이다: " + deviceType.get());
        }
        Optional<String> resolvedCategory = category;
        if (moduleId.isPresent()) {
            JsonObject module = modules.entry(moduleId.get()).orElseThrow(() -> new FieldScopeException(MODULE_ID,
                    FieldScopeException.Reason.UNKNOWN_CODE, "모듈 코드 사전에 없는 값이다: " + moduleId.get()));
            if (resolvedCategory.isEmpty()) {
                resolvedCategory = moduleCategory(module);
            }
        }

        List<Candidate> candidates = new ArrayList<>(4);
        moduleId.map(byModule::get).ifPresent(preset -> candidates.add(new Candidate(PresetLevel.MODULE_ID, preset)));
        resolvedCategory.map(byCategory::get)
                .ifPresent(preset -> candidates.add(new Candidate(PresetLevel.CATEGORY, preset)));
        deviceType.map(byDeviceType::get)
                .ifPresent(preset -> candidates.add(new Candidate(PresetLevel.DEVICE_TYPE, preset)));
        candidates.add(new Candidate(PresetLevel.COMMON, common));

        Candidate columns = first(candidates, preset -> preset.defaultColumns.isPresent());
        Candidate popular = first(candidates, preset -> preset.popularFields.isPresent());
        Candidate histogram = first(candidates, preset -> preset.histogramDefined);
        return new SelectedPreset(schemaVersion, resolvedCategory, deviceType, moduleId,
                columns.preset.defaultColumns.orElseThrow(),
                popular.preset.popularFields.orElseThrow(),
                histogram.preset.histogramSplit,
                new SelectedPreset.Sources(columns.level, popular.level, histogram.level),
                tag(resolvedCategory, deviceType, moduleId));
    }

    /** 범위가 같으면 같은 태그다. 콘텐츠 버전과 스키마 버전이 바뀌면 달라진다. */
    private String tag(Optional<String> category, Optional<Long> deviceType, Optional<Long> moduleId) {
        // 카테고리는 사전(=콘텐츠)에 있는 값만 여기 닿는다. 이름 규칙이 [a-z0-9_]라 ETag에 그대로 넣어도 된다.
        return "p;v=" + version + ";s=" + schemaVersion
                + ";c=" + category.orElse("")
                + ";d=" + deviceType.map(String::valueOf).orElse("")
                + ";m=" + moduleId.map(String::valueOf).orElse("");
    }

    private static Candidate first(List<Candidate> candidates, java.util.function.Predicate<Preset> defines) {
        for (Candidate candidate : candidates) {
            if (defines.test(candidate.preset)) {
                return candidate;
            }
        }
        // 공통 프리셋이 세 항목을 모두 정의한다는 것을 만들 때 확인했다. 여기 닿으면 불변식이 깨진 것이다.
        throw new IllegalStateException("공통 프리셋이 항목을 정의하지 않았다");
    }

    private static Optional<String> moduleCategory(JsonObject module) {
        return ContentReader.nullableText(module, CATEGORY, "module_id 사전 항목");
    }

    private static DisplayDictionary intDictionary(DisplayDictionaries dictionaries, String name) {
        DisplayDictionary dictionary = dictionaries.find(name).orElseThrow(() -> new IllegalStateException(
                "프리셋 범위를 검증할 " + name + " 사전이 없다"));
        if (!dictionary.keyType().equals(DisplayDictionary.KEY_INT64)) {
            throw new IllegalStateException(name + " 사전의 key_type이 int64가 아니다");
        }
        return dictionary;
    }

    /** 범위 키가 코드값(문자열로 쓴 정수)인 축을 읽는다. 키가 사전에 없으면 그 프리셋은 고를 수 없으므로 실패한다. */
    private static Map<Long, Preset> readCoded(JsonObject root, String axis, DisplayDictionary dictionary,
            FieldRegistry fields, Dropped dropped) {
        JsonObject node = ContentReader.object(root, axis, "search-presets.json");
        Map<Long, Preset> presets = new HashMap<>();
        for (String key : node.names()) {
            long code;
            try {
                code = Long.parseLong(key);
            } catch (NumberFormatException e) {
                throw new IllegalStateException(axis + "의 키가 코드값이 아니다: " + key, e);
            }
            if (dictionary.entry(code).isEmpty()) {
                throw new IllegalStateException(axis + "의 키가 " + dictionary.name() + " 사전에 없다: " + key);
            }
            presets.put(code, Preset.read(ContentReader.object(node, key, axis), axis + "." + key, fields, dropped));
        }
        return presets;
    }

    private record Candidate(PresetLevel level, Preset preset) {
    }

    /** 레지스트리에 없어 뺀 이름. 만드는 동안만 쓰는 가변 모음이다. */
    private static final class Dropped {
        private final Set<String> names = new LinkedHashSet<>();
    }

    /**
     * 프리셋 하나. 항목이 없으면(빈 Optional) 넓은 범위를 따른다.
     * {@code histogram_split}은 "생략"과 "null"을 갈라야 해서 정의 여부를 따로 든다.
     */
    private static final class Preset {
        private final Optional<List<String>> defaultColumns;
        private final Optional<List<String>> popularFields;
        private final boolean histogramDefined;
        private final Optional<String> histogramSplit;

        private Preset(Optional<List<String>> defaultColumns, Optional<List<String>> popularFields,
                boolean histogramDefined, Optional<String> histogramSplit) {
            this.defaultColumns = defaultColumns;
            this.popularFields = popularFields;
            this.histogramDefined = histogramDefined;
            this.histogramSplit = histogramSplit;
        }

        static Preset read(JsonObject node, String what, FieldRegistry fields, Dropped dropped) {
            ContentReader.allowOnly(node, PRESET_MEMBERS, what);
            Optional<List<String>> columns = node.has(DEFAULT_COLUMNS)
                    ? Optional.of(names(ContentReader.array(node, DEFAULT_COLUMNS, what), what, fields, dropped))
                    : Optional.empty();
            Optional<List<String>> popular = node.has(POPULAR_FIELDS)
                    ? Optional.of(names(ContentReader.array(node, POPULAR_FIELDS, what), what, fields, dropped))
                    : Optional.empty();
            boolean histogramDefined = node.has(HISTOGRAM_SPLIT);
            Optional<String> histogram = Optional.empty();
            if (histogramDefined) {
                Json value = node.find(HISTOGRAM_SPLIT).orElseThrow();
                if (value instanceof JsonString name) {
                    histogram = known(name.value(), fields, dropped);
                } else if (!(value instanceof JsonNull)) {
                    throw new IllegalStateException(what + "." + HISTOGRAM_SPLIT + "은(는) 문자열이나 null이어야 한다");
                }
            }
            return new Preset(columns, popular, histogramDefined, histogram);
        }

        private static List<String> names(JsonArray array, String what, FieldRegistry fields, Dropped dropped) {
            if (array.size() > MAX_LIST_ITEMS) {
                throw new IllegalStateException(what + ": 목록이 상한(" + MAX_LIST_ITEMS + ")을 넘는다");
            }
            List<String> names = new ArrayList<>();
            for (Json item : array.items()) {
                if (!(item instanceof JsonString name)) {
                    throw new IllegalStateException(what + ": 필드 이름은 문자열이어야 한다");
                }
                known(name.value(), fields, dropped).ifPresent(names::add);
            }
            return List.copyOf(names);
        }

        /** 레지스트리의 원 필드 이름이면 그대로, 아니면(없거나 별칭) 빼고 기록한다. 화면은 원 이름만 안다. */
        private static Optional<String> known(String name, FieldRegistry fields, Dropped dropped) {
            boolean canonical = fields.find(name).map(field -> field.name().equals(name)).orElse(false);
            if (!canonical) {
                dropped.names.add(name);
                return Optional.empty();
            }
            return Optional.of(name);
        }
    }
}
