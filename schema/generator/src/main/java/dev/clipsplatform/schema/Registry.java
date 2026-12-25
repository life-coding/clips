package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;
import dev.clipsplatform.data.schema.suggest.content.Model;
import dev.clipsplatform.data.schema.suggest.content.ModelField;
import dev.clipsplatform.data.schema.suggest.content.OcsfSchema;
import dev.clipsplatform.data.schema.suggest.content.SourceSchema;
import dev.clipsplatform.data.schema.suggest.content.StandardType;
import dev.clipsplatform.data.schema.suggest.content.TypeTable;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.Collections;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 스키마 레지스트리. {@code schema/}의 선언형 콘텐츠와 원천 log-schema.json을 모두 읽어
 * 서로 어긋나지 않는지 검사하고, 생성기와 테스트가 쓸 모양으로 만들어 준다.
 *
 * <p>여기서 던지는 예외가 곧 '빌드 실패'다. 조용히 넘기는 자리를 두지 않는다
 * (A1 산출물 §1: 매핑할 수 없는 표기는 빌드를 실패시킨다).
 *
 * <p>스레드 안전: 생성 뒤에는 모든 상태가 불변이라 여러 스레드가 함께 읽어도 된다.
 */
public final class Registry {

    private final Path schemaDir;
    private final int schemaVersion;
    private final OcsfSchema ocsf;
    private final List<String> pocModules;
    private final SourceSchema source;
    private final TypeTable types;
    private final Model model;
    private final Dictionaries dictionaries;
    private final DeviceTypes deviceTypes;
    private final Map<String, ParserDef> parsers;
    private final Map<String, ModuleMapping> mappings;
    private final ModuleIdLedger moduleIds;
    private final FieldIdLedger fieldIds;
    private final Set<String> timeFormats;
    private final ExpandRules.Limits expandLimits;
    private final List<ResolvedModule> resolvedModules;

    private Registry(Path schemaDir,
                     int schemaVersion,
                     OcsfSchema ocsf,
                     List<String> pocModules,
                     SourceSchema source,
                     TypeTable types,
                     Model model,
                     Dictionaries dictionaries,
                     DeviceTypes deviceTypes,
                     Map<String, ParserDef> parsers,
                     Map<String, ModuleMapping> mappings,
                     ModuleIdLedger moduleIds,
                     FieldIdLedger fieldIds,
                     Set<String> timeFormats,
                     ExpandRules.Limits expandLimits) {
        this.schemaDir = schemaDir;
        this.schemaVersion = schemaVersion;
        this.ocsf = ocsf;
        this.pocModules = List.copyOf(pocModules);
        this.source = source;
        this.types = types;
        this.model = model;
        this.dictionaries = dictionaries;
        this.deviceTypes = deviceTypes;
        // 순서를 지키는 불변 Map이다. Map.copyOf는 반복 순서를 보장하지 않고
        // JVM 실행마다 섞어서 생성물 순서가 흔들린다(결정성이 깨진다).
        this.parsers = Collections.unmodifiableMap(new LinkedHashMap<>(parsers));
        // 순서를 지키는 불변 Map이다. Map.copyOf는 반복 순서를 보장하지 않고
        // JVM 실행마다 섞어서 생성물 순서가 흔들린다(결정성이 깨진다).
        this.mappings = Collections.unmodifiableMap(new LinkedHashMap<>(mappings));
        this.moduleIds = moduleIds;
        this.fieldIds = fieldIds;
        this.timeFormats = timeFormats;
        this.expandLimits = expandLimits;
        this.resolvedModules = resolve();
    }

    /** 콘텐츠 전체를 읽어 검사까지 마친 레지스트리를 만든다. */
    public static Registry load(Path schemaDir) {
        JsonNode registryJson = Content.read(schemaDir.resolve("registry.json"));
        List<String> pocModules = Content.textList(registryJson, "poc_modules");
        if (pocModules.isEmpty()) {
            throw new IllegalStateException("registry.json의 poc_modules가 비어 있다");
        }

        SourceSchema source = SourceSchema.load(schemaDir.resolve("log-schema.json"));
        TypeTable types = TypeTable.load(schemaDir.resolve("types.json"), schemaDir.resolve("type-overrides.json"));
        Model contentModel = Model.load(schemaDir.resolve("model"), types);
        Dictionaries contentDictionaries = Dictionaries.load(schemaDir.resolve("dictionaries"));

        // OCSF 고정 버전 스냅샷 + 자체 확장 (작업 A6, ADR-0011 §2). 경로·이름 규칙을 검사하고 자동 별칭을 만든다.
        OcsfSchema ocsf = OcsfSchema.load(schemaDir.resolve("ocsf"),
                Content.requireText(registryJson, "ocsf_version", "registry.json"));
        Map<String, String> autoAliases = OcsfNames.load(schemaDir.resolve("model/ocsf-names.json"))
                .checkAndBuildAliases(contentModel, ocsf, HEADER_ONLY_NAMES, contentModel.aliases());
        Model model = contentModel.withAutoAliases(autoAliases);
        DeviceTypes deviceTypes = DeviceTypes.load(schemaDir.resolve("dictionaries/device-type.json"));
        Map<String, ParserDef> parsers = ParserDef.loadAll(schemaDir.resolve("parsers"));
        // 매핑의 ocsf 블록을 분류 필드 매핑 줄(const·dict)로 푼다. 이후 단계는 사람이 쓴 줄과 똑같이 다룬다.
        List<String> actionLabels = contentModel.commonFields().stream()
                .filter(f -> f.name().equals("action")).findFirst().orElseThrow().enumValues();
        OcsfClassification.Result classified = OcsfClassification.expand(
                ModuleMapping.loadAll(schemaDir.resolve("model/mappings")), model, contentDictionaries, ocsf,
                OcsfClassification.loadActionTable(schemaDir.resolve("dictionaries/action-ocsf.json"), actionLabels, ocsf));
        Map<String, ModuleMapping> mappings = classified.mappings();
        Dictionaries dictionaries = contentDictionaries.withDerived(classified.derivedTables());
        ModuleIdLedger moduleIds = ModuleIdLedger.loadAndFill(
                schemaDir.resolve("dictionaries/module-id.json"), source);
        FieldIdLedger fieldIds = FieldIdLedger.load(schemaDir.resolve("model/field-ids.json"));

        Set<String> timeFormats = new LinkedHashSet<>();
        JsonNode transforms = Content.read(schemaDir.resolve("model/transforms.json"));
        transforms.path("transforms").path("time").path("formats").fieldNames()
                .forEachRemaining(format -> {
                    if (!Content.isComment(format)) {
                        timeFormats.add(format);
                    }
                });

        return new Registry(schemaDir, registryJson.path("schema_version").asInt(), ocsf, pocModules, source, types,
                model, dictionaries, deviceTypes, parsers, mappings, moduleIds, fieldIds, Set.copyOf(timeFormats),
                ExpandRules.Limits.load(schemaDir.resolve("model/transforms.json")));
    }

    /**
     * 모든 콘텐츠를 맞춰 보고 field_id를 할당한다.
     *
     * <p>타입 표준화는 PoC 모듈만이 아니라 **원천 159개 모듈 전부**에 대해 돌린다.
     * 그래야 매핑되지 않는 타입 표기를 빌드가 바로 잡아낸다 (A1 완료 기준).
     */
    private List<ResolvedModule> resolve() {
        // 1) 타입 표준화: 원천 전체. 표기를 매핑할 수 없으면 여기서 실패한다.
        for (Map.Entry<String, SourceSchema.SourceModule> entry : source.modules().entrySet()) {
            for (SourceSchema.SourceField field : entry.getValue().fields()) {
                types.resolve(entry.getKey(), field);
            }
        }

        // 2) 공통·카테고리 필드에 field_id를 붙인다. 선언 순서가 할당 순서다.
        for (ModelField field : model.commonFields()) {
            fieldIds.allocate(field.name(), "common", field.type(), 1, 999);
        }
        for (Model.CategoryDef category : model.categories()) {
            for (ModelField field : category.fields()) {
                fieldIds.allocate(category.name() + "." + field.name(), "category:" + category.name(),
                        field.type(), category.fieldIdFrom(), category.fieldIdTo());
            }
        }

        // 3) 모듈별로 파서·매핑·칸을 맞춰 본다.
        List<ResolvedModule> resolved = new ArrayList<>();
        for (String moduleKey : pocModules) {
            resolved.add(resolveModule(moduleKey));
        }

        // 4) 별칭이 성립하는지 본다. 남아 있는 장비 고유 필드 이름과 겹치면 사용자가 엉뚱한 결과를 받는다.
        checkAliases(resolved);
        return List.copyOf(resolved);
    }

    private ResolvedModule resolveModule(String moduleKey) {
        SourceSchema.SourceModule sourceModule = source.module(moduleKey);
        ModuleMapping mapping = mappings.get(moduleKey);
        if (mapping == null) {
            throw new IllegalStateException("PoC 모듈 '" + moduleKey + "'의 매핑 파일이 없다: model/mappings/" + moduleKey + ".json");
        }
        String declaredCategory = model.moduleCategories().get(moduleKey);
        if (declaredCategory == null) {
            throw new IllegalStateException("categories.json의 module_categories에 모듈 '" + moduleKey + "'가 없다");
        }
        if (!declaredCategory.equals(mapping.category())) {
            throw new IllegalStateException("모듈 '" + moduleKey + "'의 카테고리가 어긋난다: categories.json은 '"
                    + declaredCategory + "', 매핑 파일은 '" + mapping.category() + "'");
        }
        Model.CategoryDef category = model.category(declaredCategory);

        ParserDef parser = parsers.get(mapping.parserId());
        if (parser == null) {
            throw new IllegalStateException("모듈 '" + moduleKey + "'가 가리키는 파서 정의가 없다: '" + mapping.parserId() + "'");
        }
        for (String deviceType : parser.deviceTypes()) {
            if (!deviceTypes.hasName(deviceType)) {
                throw new IllegalStateException("파서 '" + parser.id() + "'의 device_types에 사전에 없는 이름이 있다: '"
                        + deviceType + "' (dictionaries/device-type.json)");
            }
        }
        checkParserFitsModule(parser, sourceModule);

        // 칸마다 field_id 둘을 붙인다: 원래 이름과, 변환 실패 시 원값을 보존할 raw.<이름>.
        // 매핑 여부와 무관하게 붙인다 — 뒤에 매핑이 바뀌어도 번호가 밀리지 않게 하려고 그렇게 한다.
        int deviceBlockFrom = fieldIds.deviceBlockFor(moduleKey);
        int deviceBlockTo = deviceBlockFrom + FieldIdLedger.DEVICE_BLOCK_SIZE - 1;
        Set<String> consumed = new LinkedHashSet<>(mapping.consumedColumns());
        moduleIdColumnName(parser, sourceModule).ifPresent(consumed::add);

        Set<String> reserved = reservedNames();
        List<ResolvedColumn> columns = new ArrayList<>();
        Set<String> queryNames = new LinkedHashSet<>();
        for (SourceSchema.SourceField field : sourceModule.fields()) {
            StandardType type = types.resolve(moduleKey, field);
            String key = moduleKey + "." + field.uniqueName();
            // 대장 키는 원래 이름(uniqueName) 그대로다. 질의 이름이 바뀌어도 field_id는 바뀌지 않는다.
            int fieldId = fieldIds.allocate(key, "device:" + moduleKey, type, deviceBlockFrom, deviceBlockTo);
            String queryName = deviceQueryName(field.uniqueName(), reserved);
            if (!queryNames.add(queryName)) {
                // dev.<이름>이 같은 모듈의 다른 칸 이름과 같으면 두 칸이 한 이름을 쓴다. 조용히 넘기지 않는다.
                throw new IllegalStateException("모듈 '" + moduleKey + "'에서 질의 이름 '" + queryName + "'이 겹친다");
            }
            columns.add(new ResolvedColumn(field, type, fieldId, consumed.contains(field.uniqueName()),
                    types.timeFormat(field.notation()), queryName));
        }
        for (SourceSchema.SourceField field : sourceModule.fields()) {
            // 보존 이름은 늘 문자열이다. 변환에 실패한 원값을 그대로 담기 때문이다.
            fieldIds.allocate(moduleKey + ".raw." + field.uniqueName(), "device_raw:" + moduleKey,
                    StandardType.STRING, deviceBlockFrom, deviceBlockTo);
        }

        checkMappingEntries(moduleKey, sourceModule, mapping, category);
        // 펼치기 E1~E8 (spec/journal/expand.md §2.3). E8(metrics의 summary)은 펼치기가 없어도 본다.
        ExpandRules.check(moduleKey, mapping, model, category, sourceModule, expandLimits);

        return new ResolvedModule(
                moduleKey,
                moduleIds.moduleId(moduleKey),
                declaredCategory,
                parser,
                mapping,
                sourceModule,
                List.copyOf(columns));
    }

    /** 파서 정의가 이 모듈의 칸 구성과 맞는지 본다. 어긋나면 파싱이 조용히 밀려서 더 나쁘다. */
    private void checkParserFitsModule(ParserDef parser, SourceSchema.SourceModule sourceModule) {
        int columnCount = sourceModule.fields().size();
        if (parser.minFields() > columnCount) {
            throw new IllegalStateException("파서 '" + parser.id() + "'의 min_fields(" + parser.minFields()
                    + ")가 모듈 '" + sourceModule.key() + "'의 칸 수(" + columnCount + ")보다 많다");
        }
        if (columnCount > parser.limits().maxFields()) {
            throw new IllegalStateException("모듈 '" + sourceModule.key() + "'의 칸 수(" + columnCount
                    + ")가 파서 '" + parser.id() + "'의 max_fields(" + parser.limits().maxFields() + ")를 넘는다");
        }
        switch (parser.moduleSource().kind()) {
            case COLUMN -> checkModuleColumn(parser, sourceModule, columnCount);
            case HEADER, KEY -> {
                // 봉투 칸(syslog.*)으로 고르면 모듈에 그 칸이 없어도 된다 — 봉투 값은 칸 표와 무관하게 읽힌다.
                String name = parser.moduleSource().name();
                if (!ParserDef.ENVELOPE_FIELDS.contains(name) && sourceModule.field(name).isEmpty()) {
                    throw new IllegalStateException("모듈 '" + sourceModule.key() + "'에 module_id_source 칸 '"
                            + name + "'이 없다 (파서 '" + parser.id() + "')");
                }
            }
            case CONST -> {
                // 로그 종류가 하나뿐인 정의다. 다른 모듈이 같은 정의를 가리키면 줄에서 고를 방법이 없다.
                if (!parser.moduleSource().name().equals(sourceModule.logId())) {
                    throw new IllegalStateException("파서 '" + parser.id() + "'는 const:" + parser.moduleSource().name()
                            + " 하나만 다루는데 모듈 '" + sourceModule.key() + "'(logId " + sourceModule.logId() + ")가 가리킨다");
                }
            }
            default -> throw new IllegalStateException("모르는 module_id_source 종류 " + parser.moduleSource().kind());
        }
    }

    private static void checkModuleColumn(ParserDef parser, SourceSchema.SourceModule sourceModule, int columnCount) {
        int index = parser.moduleIdColumn();
        if (index < 0 || index >= columnCount) {
            throw new IllegalStateException("파서 '" + parser.id() + "'의 module_id_source 칸(" + index
                    + ")이 모듈 '" + sourceModule.key() + "'의 칸 범위를 벗어난다");
        }
        SourceSchema.SourceField moduleColumn = sourceModule.fields().get(index);
        // 원천은 이 칸의 searchIndex를 'module'로 쓴다(XTG module_flag, DPX·TG module_id).
        if (!"module".equalsIgnoreCase(moduleColumn.searchIndex())) {
            throw new IllegalStateException("파서 '" + parser.id() + "'의 module_id_source 칸(" + index
                    + ")이 모듈 '" + sourceModule.key() + "'에서는 '" + moduleColumn.fieldName()
                    + "'(searchIndex='" + moduleColumn.searchIndex() + "')이다. 로그 종류 칸이 아니다");
        }
    }

    /** 로그 종류를 고르는 데 쓴 칸 이름. 매핑이 쓰지 않아도 "소비된 칸"이다. const면 없다. */
    private static Optional<String> moduleIdColumnName(ParserDef parser, SourceSchema.SourceModule sourceModule) {
        return switch (parser.moduleSource().kind()) {
            case COLUMN -> Optional.of(sourceModule.fields().get(parser.moduleIdColumn()).uniqueName());
            case HEADER, KEY -> Optional.of(parser.moduleSource().name());
            case CONST -> Optional.empty();
        };
    }

    private void checkMappingEntries(String moduleKey,
                                     SourceSchema.SourceModule sourceModule,
                                     ModuleMapping mapping,
                                     Model.CategoryDef category) {
        checkEntries(moduleKey, sourceModule, mapping.common(), model.commonFields(), "공통");
        checkEntries(moduleKey, sourceModule, mapping.categoryFields(), category.fields(),
                "카테고리 '" + category.name() + "'");
    }

    private void checkEntries(String moduleKey,
                              SourceSchema.SourceModule sourceModule,
                              List<ModuleMapping.Entry> entries,
                              List<ModelField> targets,
                              String layerLabel) {
        Set<String> seenTargets = new LinkedHashSet<>();
        for (ModuleMapping.Entry entry : entries) {
            String where = "모듈 '" + moduleKey + "' 매핑 / " + entry.target();
            ModelField target = targets.stream()
                    .filter(f -> f.name().equals(entry.target()))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException(
                            where + ": " + layerLabel + " 필드에 '" + entry.target() + "'이 없다"));
            if (!seenTargets.add(entry.target())) {
                throw new IllegalStateException(where + ": 같은 대상 필드를 두 번 매핑했다");
            }
            for (String column : entry.from()) {
                if (sourceModule.field(column).isEmpty()) {
                    throw new IllegalStateException(where + ": 원천에 칸 '" + column + "'이 없다");
                }
            }
            switch (entry.transform()) {
                case DICT -> checkDictEntry(where, entry, target);
                case TIME -> {
                    if (!timeFormats.contains(entry.format())) {
                        throw new IllegalStateException(where + ": time 형식 '" + entry.format()
                                + "'은 transforms.json에 없다. 쓸 수 있는 형식: " + timeFormats);
                    }
                    if (target.type() != StandardType.TIMESTAMP) {
                        throw new IllegalStateException(where + ": time 변환의 대상은 timestamp여야 한다");
                    }
                }
                case SUM -> {
                    if (target.type() != StandardType.INT64 && target.type() != StandardType.INT32) {
                        throw new IllegalStateException(where + ": sum 변환의 대상은 정수여야 한다");
                    }
                    if (entry.from().size() < 2) {
                        throw new IllegalStateException(where + ": sum 변환은 칸이 둘 이상이어야 한다");
                    }
                }
                case CONST -> checkEnumValue(where, target, entry.constValue());
                case COPY -> {
                    // copy는 타입 변환만 한다. 변환 실패는 실행 시점에 raw.<칸>으로 보존한다.
                }
            }
        }
    }

    private void checkDictEntry(String where, ModuleMapping.Entry entry, ModelField target) {
        Dictionaries.Table table = dictionaries.table(entry.table())
                .orElseThrow(() -> new IllegalStateException(
                        where + ": 사전 표 '" + entry.table() + "'이 없다 (schema/dictionaries/)"));
        if (!table.targetField().equals(target.name())) {
            throw new IllegalStateException(where + ": 사전 표 '" + table.name() + "'의 target_field는 '"
                    + table.targetField() + "'인데 대상 필드는 '" + target.name() + "'이다");
        }
        if (!"keep_raw".equals(entry.onUnknown())) {
            throw new IllegalStateException(where + ": on_unknown은 'keep_raw'만 쓴다. 모르는 코드를 버리지 않는다");
        }
        for (Map.Entry<String, String> value : table.values().entrySet()) {
            checkEnumValue(where + " / 사전 '" + table.name() + "' 키 " + value.getKey(), target, value.getValue());
        }
    }

    /** 사전·const가 담으려는 값이 대상 필드의 타입과 닫힌 목록에 맞는지 본다. */
    private void checkEnumValue(String where, ModelField target, String value) {
        if (target.type() == StandardType.BOOL) {
            // bool 값 사전(A11 summary_flag)은 JSON true/false로 적는다. "yes" 같은 값은 ingest가 bool로 못 바꿔
            // 모든 줄이 raw.<칸>으로 떨어진다 — 생성 시점에 막는다.
            if (!"true".equals(value) && !"false".equals(value)) {
                throw new IllegalStateException(where + ": bool 필드에 true/false가 아닌 값 '" + value + "'을 담으려 한다");
            }
            return;
        }
        if (target.type() == StandardType.INT32 || target.type() == StandardType.INT64) {
            try {
                Long.parseLong(value);
            } catch (NumberFormatException e) {
                throw new IllegalStateException(where + ": 정수 필드에 숫자가 아닌 값 '" + value + "'을 담으려 한다", e);
            }
            return;
        }
        if (!target.enumValues().isEmpty() && !target.enumValues().contains(value)) {
            throw new IllegalStateException(where + ": 값 '" + value + "'이 필드 '" + target.name()
                    + "'의 닫힌 목록에 없다. 쓸 수 있는 값: " + target.enumValues());
        }
    }

    /** 겹치는 장비 칸의 질의 이름에 붙이는 접두어. 규칙은 {@link #deviceQueryName}. */
    public static final String DEVICE_QUERY_PREFIX = "dev.";

    /**
     * JournalRecord 최상위 필드 이름 중 공통 필드 이름과 다른 것(spec/journal/record.proto).
     * 나머지 헤더(tenant_id, device_id …)는 공통 필드 이름과 같아서 따로 적지 않는다.
     */
    static final List<String> HEADER_ONLY_NAMES = List.of(
            "event_time_us", "recv_time_us", "schema_version", "flags", "raw", "fields",
            // S7 펼치기 묶음 필드(spec/journal/expand.md). 같은 이름의 장비 칸·모델 필드가 생기면 레코드에서 겹친다.
            "expand_index", "expand_count");

    /**
     * 장비 고유 칸이 질의 이름으로 그대로 쓰면 안 되는 이름: 공통 필드, 모든 카테고리 필드, Journal 헤더 필드.
     * 별칭은 넣지 않는다 — 별칭과 겹치는 장비 칸은 {@link #checkAliases}가 빌드를 실패시킨다(별칭 쪽을 고친다).
     *
     * <p>카테고리를 가리지 않고 모두 넣는다. field-index는 이름 공간이 하나라 다른 카테고리의 필드와
     * 겹쳐도 한 항목으로 섞이기 때문이다.
     */
    public Set<String> reservedNames() {
        Set<String> reserved = new LinkedHashSet<>();
        model.commonFields().forEach(f -> reserved.add(f.name()));
        model.categories().forEach(c -> c.fields().forEach(f -> reserved.add(f.name())));
        reserved.addAll(HEADER_ONLY_NAMES);
        return Collections.unmodifiableSet(reserved);
    }

    /**
     * 장비 고유 칸의 질의 이름. 원래 이름이 {@code reserved}에 있으면 {@code dev.<원래 이름>}, 아니면 원래 이름.
     *
     * <p>겹칠 때만 바꾼다 — 이미 쓰이는 200여 개 이름을 흔들지 않으려고 그렇게 한다.
     * 원래 이름은 파싱 키(LEEF)·표시에 쓰이므로 {@link ResolvedColumn#source()}에 그대로 남는다.
     */
    static String deviceQueryName(String uniqueName, Set<String> reserved) {
        return reserved.contains(uniqueName) ? DEVICE_QUERY_PREFIX + uniqueName : uniqueName;
    }

    private void checkAliases(List<ResolvedModule> resolved) {
        Set<String> modelNames = new LinkedHashSet<>();
        model.commonFields().forEach(f -> modelNames.add(f.name()));
        model.categories().forEach(c -> c.fields().forEach(f -> modelNames.add(f.name())));

        Map<String, String> remainingDeviceNames = new LinkedHashMap<>();
        for (ResolvedModule module : resolved) {
            for (ResolvedColumn column : module.columns()) {
                if (!column.mapped()) {
                    remainingDeviceNames.put(column.queryName(), module.moduleKey());
                }
            }
        }

        model.aliases().forEach((alias, target) -> {
            if (!modelNames.contains(target)) {
                throw new IllegalStateException("별칭 '" + alias + "'의 대상 '" + target
                        + "'이 공통·카테고리 필드에 없다");
            }
            if (modelNames.contains(alias)) {
                throw new IllegalStateException("별칭 '" + alias + "'이 공통·카테고리 필드 이름과 겹친다. "
                        + "필드 이름이 별칭보다 앞서므로 이 별칭은 쓰이지 않는다");
            }
            String owner = remainingDeviceNames.get(alias);
            if (owner != null) {
                throw new IllegalStateException("별칭 '" + alias + "'이 모듈 '" + owner
                        + "'에 남아 있는 장비 고유 필드 이름과 겹친다. 그 이름으로 검색하면 엉뚱한 결과가 나온다. "
                        + "별칭을 빼거나(aliases.json의 rejected_aliases) 그 칸을 매핑한다");
            }
        });
    }

    public Path schemaDir() {
        return schemaDir;
    }

    public int schemaVersion() {
        return schemaVersion;
    }

    /** 고정한 OCSF 버전의 스냅샷과 자체 확장 (작업 A6). */
    public OcsfSchema ocsf() {
        return ocsf;
    }

    public List<String> pocModules() {
        return pocModules;
    }

    public SourceSchema source() {
        return source;
    }

    public TypeTable types() {
        return types;
    }

    public Model model() {
        return model;
    }

    public Dictionaries dictionaries() {
        return dictionaries;
    }

    public DeviceTypes deviceTypes() {
        return deviceTypes;
    }

    public Map<String, ParserDef> parsers() {
        return parsers;
    }

    public ModuleIdLedger moduleIds() {
        return moduleIds;
    }

    public FieldIdLedger fieldIds() {
        return fieldIds;
    }

    /** 펼치기 상한 (transforms.json expand.limits, spec/journal/expand.md §5). */
    ExpandRules.Limits expandLimits() {
        return expandLimits;
    }

    /** PoC 모듈을 registry.json 순서로. */
    public List<ResolvedModule> resolvedModules() {
        return resolvedModules;
    }

    public ResolvedModule resolvedModule(String moduleKey) {
        return resolvedModules.stream()
                .filter(m -> m.moduleKey().equals(moduleKey))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("PoC 모듈이 아니다: '" + moduleKey + "'"));
    }

    /** 공통 필드의 field_id. */
    public int commonFieldId(String name) {
        Integer id = fieldIds.assignedIds().get(name);
        if (id == null) {
            throw new IllegalStateException("공통 필드 '" + name + "'에 field_id가 없다");
        }
        return id;
    }

    public int categoryFieldId(String category, String name) {
        Integer id = fieldIds.assignedIds().get(category + "." + name);
        if (id == null) {
            throw new IllegalStateException("카테고리 필드 '" + category + "." + name + "'에 field_id가 없다");
        }
        return id;
    }

    public int deviceRawFieldId(String moduleKey, String uniqueName) {
        Integer id = fieldIds.assignedIds().get(moduleKey + ".raw." + uniqueName);
        if (id == null) {
            throw new IllegalStateException("보존 필드 '" + moduleKey + ".raw." + uniqueName + "'에 field_id가 없다");
        }
        return id;
    }

    public Optional<ModelField> commonField(String name) {
        return model.commonFields().stream().filter(f -> f.name().equals(name)).findFirst();
    }

    /**
     * 해석을 마친 모듈 하나.
     *
     * @param moduleId JournalRecord.module_id에 들어가는 코드
     * @param columns  원천 칸 순서 그대로. CSV 칸 번호와 같다
     */
    public record ResolvedModule(
            String moduleKey,
            int moduleId,
            String category,
            ParserDef parser,
            ModuleMapping mapping,
            SourceSchema.SourceModule sourceModule,
            List<ResolvedColumn> columns) {

    public ResolvedModule {
        // 콘텐츠는 읽은 뒤 바뀌지 않는다. 방어적 복사를 생성자에 두어 불변을
        // 구조로 보장한다 (docs/coding-rules.md §4 Java: 불변을 기본으로 한다).
        columns = List.copyOf(columns);
    }

        public Optional<ResolvedColumn> column(String uniqueName) {
            return columns.stream().filter(c -> c.source().uniqueName().equals(uniqueName)).findFirst();
        }
    }

    /**
     * 칸 하나의 해석 결과.
     *
     * @param fieldId 장비 고유 필드로 담을 때 쓰는 번호
     * @param mapped     매핑이 이 칸을 소비했는가. 소비한 칸은 장비 고유 필드로 중복 저장하지 않는다
     * @param timeFormat 타입이 timestamp인 칸을 읽을 형식(types.json의 notation_formats). 없으면 빈 문자열
     * @param queryName  장비 고유 필드로 저장·질의할 때의 이름. 원래 이름이 공통·카테고리 필드·헤더와
     *                   겹치면 {@code dev.<원래 이름>}, 아니면 원래 이름({@link Registry#deviceQueryName})
     */
    public record ResolvedColumn(
            SourceSchema.SourceField source,
            StandardType type,
            int fieldId,
            boolean mapped,
            String timeFormat,
            String queryName) {
    }
}
