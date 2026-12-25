package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;
import dev.clipsplatform.data.schema.suggest.content.Model;
import dev.clipsplatform.data.schema.suggest.content.ModelField;
import dev.clipsplatform.data.schema.suggest.content.StandardType;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Java 생성 코드를 만든다. 출력 위치는 {@code schema/gen/java/src/main/java}(Gradle 모듈
 * {@code :schema:model})이고 커밋한다.
 *
 * <p>Go 쪽과 **같은 내용**을 담는다. 두 언어 중 하나만 고치는 일을 막기 위해 같은 레지스트리에서
 * 같은 순서로 뽑는다. 쓰는 쪽은 {@code services/ingest/java}(흐름 E)와 {@code services/server/data-*}(흐름 F·H)다.
 */
final class JavaEmitter {

    /**
     * 생성 코드의 패키지. ADR-0008의 <회사>.<계층>.<도메인> 꼴을 따른다 — 스키마 콘텐츠는 데이터 플랫폼
     * 계층(data)의 것이고, server(data-*)가 이 모듈에 의존하므로 아키텍처 테스트(PackageNamingTest)의
     * 규칙을 함께 받는다. 생성기 자신의 패키지(dev.clipsplatform.schema)는 server 클래스패스에 오르지
     * 않아서 그대로 둔다.
     */
    private static final String PACKAGE = "dev.clipsplatform.data.schema";
    private static final String DIR = "dev/clipsplatform/data/schema";

    private static final String HEADER = """
            // 이 파일은 생성물이다. 손으로 고치지 않는다.
            // 생성: ./gradlew :schema:generator:generate  (입력: schema/의 선언형 콘텐츠)
            // 관련 문서: schema/README.md, ADR-0009(장비 중립성), spec/journal/record.proto
            package %s;
            """.formatted(PACKAGE);

    /**
     * :schema:model jar에 클래스패스 리소스로 넣는 콘텐츠 (작업 A2). 경로는 schema/ 기준이고,
     * 클래스패스에서는 앞에 {@link #RESOURCE_ROOT}가 붙는다. 이 목록이 리소스 경로의 **단일 출처**다 —
     * 생성되는 {@code SchemaResources}의 상수가 여기서 나온다.
     *
     * <p>파일을 jar에 넣는 일은 schema/gen/java/build.gradle.kts의 processResources가 원본 경로에서
     * 한다(복사본을 두지 않는다). 두 목록이 어긋나면 :schema:model의 SchemaResourcesTest가 실패한다.
     */
    static final List<Resource> CLASSPATH_RESOURCES = List.of(
            new Resource("FIELD_INDEX", Generator.FIELD_INDEX,
                    "질의에서 쓸 수 있는 이름 색인. kind: common | category | alias | device"),
            new Resource("MODULE_ID", "dictionaries/module-id.json",
                    "module_id 코드값 사전 (원천 159개 모듈 전체)"),
            new Resource("DEVICE_TYPE", "dictionaries/device-type.json",
                    "device_type 코드값 사전"),
            // 작업 A3: H3가 그대로 내보내는 생성물. 위 둘(module-id·device-type)은 원천 모양이고,
            // 화면용 API 모양(spec Dictionary)은 DISPLAY_DICTIONARIES다.
            new Resource("DISPLAY_DICTIONARIES", Generator.DISPLAY_DICTIONARIES,
                    "표시용 코드값 사전. dictionaries[]의 항목 하나가 spec Dictionary 하나"),
            new Resource("SEARCH_PRESETS", Generator.SEARCH_PRESETS,
                    "범위별 검색 프리셋. 범위 키는 코드값"),
            // 작업 A13: 콘텐츠 API(H14)가 읽는 위젯·화면·상수 묶음(spec/content/README.md §7).
            new Resource("CONTENT_PACK", Generator.CONTENT_PACK,
                    "콘텐츠 팩 묶음(위젯·화면·상수). 키는 id, 이름 → 코드 풀이는 쓰는 쪽 몫"),
            // 작업 A24: server(H30 BuiltinRules)가 싣는 기본 알람 룰(spec/content/README.md §4.33).
            new Resource("ALERT_RULES", Generator.ALERT_RULES,
                    "기본 알람 룰 묶음. rules의 키는 룰 id, 값은 alert-rule.schema.json 모양 그대로"));

    /** 클래스패스 리소스의 최상위 디렉터리. 저장소의 schema/ 아래 상대 경로를 그대로 둔다. */
    static final String RESOURCE_ROOT = "schema/";

    record Resource(String constant, String schemaRelativePath, String description) {
    }

    private final Registry registry;

    JavaEmitter(Registry registry) {
        this.registry = registry;
    }

    Map<String, String> emit() {
        Map<String, String> files = new LinkedHashMap<>();
        files.put(DIR + "/FieldIds.java", fieldIds());
        files.put(DIR + "/Modules.java", modules());
        files.put(DIR + "/Parsers.java", parsers());
        files.put(DIR + "/Dicts.java", dicts());
        files.put(DIR + "/CommonModel.java", commonModel());
        files.put(DIR + "/SchemaResources.java", schemaResources());
        files.put(DIR + "/Mappings.java", mappings());
        files.put(DIR + "/Expands.java", expands());
        return files;
    }

    private String fieldIds() {
        StringBuilder out = new StringBuilder(HEADER);
        out.append("""

                import java.util.List;
                import java.util.Map;
                import java.util.Optional;

                /**
                 * 공통·카테고리 필드의 field_id와 뜻. 장비 고유 필드는 {@link Parsers}의 칸 표에 있다.
                 *
                 * <p>스레드 안전: 전부 불변이다.
                 */
                public final class FieldIds {

                    /** 이 표를 만든 콘텐츠 버전. JournalRecord.schema_version에 담는다 (ADR-0009 §4). */
                    public static final int SCHEMA_VERSION = %d;

                    /** 표준 타입. Journal Field의 oneof 칸과 1:1로 대응한다 (spec/journal/README.md §2). */
                    public enum FieldType {
                """.formatted(registry.schemaVersion()));
        StandardType[] values = StandardType.values();
        for (int i = 0; i < values.length; i++) {
            out.append("        ").append(values[i].constantName())
                    .append("(").append(Names.quote(registry.types().defaultCollation(values[i])))
                    .append(", ").append(Names.quote(registry.types().normalize(values[i]))).append(")")
                    .append(i == values.length - 1 ? ";" : ",")
                    .append(" // ").append(values[i].wireName()).append(" → Field.").append(values[i].journalOneof())
                    .append("\n");
        }
        out.append("""

                        private final String defaultCollation;
                        private final String normalize;

                        FieldType(String defaultCollation, String normalize) {
                            this.defaultCollation = defaultCollation;
                            this.normalize = normalize;
                        }

                        /** 이 타입의 기본 비교 규칙. "ci" | "cs" | "n/a" (types.json의 default_collation). */
                        public String defaultCollation() {
                            return defaultCollation;
                        }

                        /** 이 타입의 저장 전 정규화 이름. 없으면 빈 문자열 (types.json의 normalize). */
                        public String normalize() {
                            return normalize;
                        }
                    }
                """);

        out.append("\n    // 공통 필드 (1계층)\n");
        for (ModelField field : registry.model().commonFields()) {
            out.append("    public static final int ").append(constant(field.name())).append(" = ")
                    .append(registry.commonFieldId(field.name())).append("; // ")
                    .append(field.type().wireName())
                    .append(field.storedAsField() ? "" : ", " + field.journal()).append("\n");
        }
        for (Model.CategoryDef category : registry.model().categories()) {
            if (category.fields().isEmpty()) {
                continue;
            }
            out.append("\n    // 카테고리 필드 (2계층): ").append(category.name()).append("\n");
            for (ModelField field : category.fields()) {
                out.append("    public static final int ")
                        .append(constant(category.name() + "_" + field.name())).append(" = ")
                        .append(registry.categoryFieldId(category.name(), field.name())).append("; // ")
                        .append(field.type().wireName()).append("\n");
            }
        }

        out.append("""

                    /**
                     * 필드 하나의 뜻.
                     *
                     * @param collation "ci" | "cs" | "n/a" (미결정 I3의 결정)
                     * @param inHeader  true면 값이 JournalRecord 헤더에 있고 Field로 담지 않는다
                     * @param normalize 저장 전 정규화 이름(예: "upper_ascii"). 없으면 빈 문자열. eq·in은 collation과
                     *                  함께 이 규칙을 따른다(spec/ir §3.6)
                     */
                    public record FieldMeta(
                            int id,
                            String name,
                            FieldType type,
                            String collation,
                            String layer,
                            String category,
                            String ocsfPath,
                            boolean inHeader,
                            String normalize) {

                        /** A5 이전 모양. 정규화가 없는 것으로 둔다 — 기존 호출을 깨지 않으려고 남긴다. */
                        public FieldMeta(int id, String name, FieldType type, String collation, String layer,
                                         String category, String ocsfPath, boolean inHeader) {
                            this(id, name, type, collation, layer, category, ocsfPath, inHeader, "");
                        }
                    }

                    /** 공통·카테고리 필드 전체. field_id 오름차순이다. */
                    public static final List<FieldMeta> MODEL_FIELDS = List.of(
                """);
        Map<Integer, String> rows = new java.util.TreeMap<>();
        for (ModelField field : registry.model().commonFields()) {
            int id = registry.commonFieldId(field.name());
            rows.put(id, metaRow(id, field));
        }
        for (Model.CategoryDef category : registry.model().categories()) {
            for (ModelField field : category.fields()) {
                int id = registry.categoryFieldId(category.name(), field.name());
                rows.put(id, metaRow(id, field));
            }
        }
        List<String> rowList = List.copyOf(rows.values());
        for (int i = 0; i < rowList.size(); i++) {
            out.append("            ").append(rowList.get(i)).append(i == rowList.size() - 1 ? ");\n" : ",\n");
        }

        out.append("""

                    /** 이름·별칭 → field_id. */
                    private static final Map<String, Integer> BY_NAME = Map.ofEntries(
                """);
        Map<String, Integer> index = nameIndex();
        List<Map.Entry<String, Integer>> entries = List.copyOf(index.entrySet());
        for (int i = 0; i < entries.size(); i++) {
            out.append("            Map.entry(").append(Names.quote(entries.get(i).getKey())).append(", ")
                    .append(entries.get(i).getValue()).append(")")
                    .append(i == entries.size() - 1 ? ");\n" : ",\n");
        }

        out.append("""

                    private FieldIds() {
                    }

                    /**
                     * 공통·카테고리 필드 이름 또는 별칭으로 field_id를 찾는다.
                     *
                     * @return 빈 값이면 공통 모델에 없는 이름이다. 장비 고유 필드일 수 있으므로
                     *         호출자는 {@link Parsers#columnsOf(int)}도 봐야 한다
                     */
                    public static Optional<Integer> idByName(String name) {
                        return Optional.ofNullable(BY_NAME.get(name));
                    }

                    /** @return 빈 값이면 공통 모델 필드가 아니다(장비 고유 필드). */
                    public static Optional<FieldMeta> metaById(int fieldId) {
                        return MODEL_FIELDS.stream().filter(f -> f.id() == fieldId).findFirst();
                    }
                }
                """);
        return out.toString();
    }

    private String metaRow(int id, ModelField field) {
        return "new FieldMeta(" + id + ", " + Names.quote(field.name())
                + ", FieldType." + field.type().constantName()
                + ", " + Names.quote(field.collation())
                + ", " + Names.quote(field.layer().name().toLowerCase(Locale.ROOT))
                + ", " + Names.quote(field.category())
                + ", " + Names.quote(field.ocsfPath())
                + ", " + !field.storedAsField()
                + ", " + Names.quote(registry.types().normalize(field.type())) + ")";
    }

    private Map<String, Integer> nameIndex() {
        Map<String, Integer> index = new LinkedHashMap<>();
        for (ModelField field : registry.model().commonFields()) {
            index.put(field.name(), registry.commonFieldId(field.name()));
        }
        for (Model.CategoryDef category : registry.model().categories()) {
            for (ModelField field : category.fields()) {
                index.put(field.name(), registry.categoryFieldId(category.name(), field.name()));
            }
        }
        registry.model().aliases().forEach((alias, target) -> index.put(alias, index.get(target)));
        return index;
    }

    private String modules() {
        StringBuilder out = new StringBuilder(HEADER);
        out.append("""

                import java.util.List;
                import java.util.Map;
                import java.util.Optional;
                import java.util.OptionalInt;

                /**
                 * 로그 종류(module_id)와 장비 종류(device_type) 코드 (미결정 J4).
                 * 전체 사전은 schema/dictionaries/module-id.json에 있고 여기에는 PoC 범위만 담는다.
                 *
                 * <p>스레드 안전: 전부 불변이다.
                 */
                public final class Modules {

                """);
        for (Registry.ResolvedModule module : registry.resolvedModules()) {
            out.append("    public static final int MODULE_").append(constant(module.moduleKey())).append(" = ")
                    .append(module.moduleId()).append("; // ").append(module.sourceModule().logName()).append("\n");
        }
        out.append("\n    // 장비 종류 코드\n");
        for (DeviceTypes.DeviceType deviceType : registry.deviceTypes().all()) {
            out.append("    public static final int DEVICE_TYPE_").append(constant(deviceType.name())).append(" = ")
                    .append(deviceType.code()).append("; // ").append(deviceType.displayName()).append("\n");
        }
        // 폐기한 코드(A8). 지난 레코드에 남아 있을 수 있어, 사전에 없는 코드를 다루는 쪽이
        // '모르는 코드'와 '폐기 코드'를 가를 수 있게 내보낸다. Go의 RetiredDeviceTypeCodes와 같다.
        out.append("\n    /** 폐기한 장비 종류 코드(dictionaries/device-type.json retired_codes). 다시 쓰지 않는다. */\n")
                .append("    public static final List<Integer> RETIRED_DEVICE_TYPE_CODES = List.of(");
        List<DeviceTypes.RetiredCode> retiredCodes = registry.deviceTypes().retired();
        for (int i = 0; i < retiredCodes.size(); i++) {
            out.append(i == 0 ? "" : ", ").append(retiredCodes.get(i).code());
        }
        out.append(");\n");

        out.append("""

                    /**
                     * 로그 종류 하나의 뜻.
                     *
                     * @param key         원천 moduleId (예: traffic_allow)
                     * @param columnCount 원천이 선언한 칸 수
                     * @param sourceLogId 원천 logId (예: "2101", "event"). LEEF 헤더 eventid 토막과 같다 (작업 A4)
                     */
                    public record Module(
                            int id,
                            String key,
                            String category,
                            String parserId,
                            List<String> deviceTypes,
                            int columnCount,
                            String sourceLogId) {

                        // 표는 생성 시점에 정해지고 바뀌지 않는다. 방어적 복사로 불변을
                        // 구조로 보장한다 (docs/coding-rules.md §4 Java).
                        public Module {
                            deviceTypes = List.copyOf(deviceTypes);
                        }

                        /** sourceLogId가 생기기 전(A4 이전)의 모양. 기존 호출자를 깨지 않으려고 둔다. */
                        public Module(int id, String key, String category, String parserId,
                                      List<String> deviceTypes, int columnCount) {
                            this(id, key, category, parserId, deviceTypes, columnCount, "");
                        }
                    }

                    /** PoC 범위 모듈 전체. registry.json의 poc_modules 순서다. */
                    public static final List<Module> MODULES = List.of(
                """);
        List<Registry.ResolvedModule> modules = registry.resolvedModules();
        for (int i = 0; i < modules.size(); i++) {
            Registry.ResolvedModule module = modules.get(i);
            out.append("            new Module(").append(module.moduleId()).append(", ")
                    .append(Names.quote(module.moduleKey())).append(", ")
                    .append(Names.quote(module.category())).append(", ")
                    .append(Names.quote(module.parser().id())).append(", List.of(");
            List<String> deviceTypes = module.parser().deviceTypes();
            for (int j = 0; j < deviceTypes.size(); j++) {
                out.append(j == 0 ? "" : ", ").append(Names.quote(deviceTypes.get(j)));
            }
            out.append("), ").append(module.columns().size())
                    .append(", ").append(Names.quote(module.sourceModule().logId())).append(")")
                    .append(i == modules.size() - 1 ? ");\n" : ",\n");
        }

        out.append("\n    /** 장비 종류 이름(Module·Parser의 deviceTypes 값) → 코드 (schema/dictionaries/device-type.json). */\n")
                .append("    private static final Map<String, Integer> DEVICE_TYPE_BY_NAME = Map.ofEntries(\n");
        List<DeviceTypes.DeviceType> deviceTypeList = registry.deviceTypes().all();
        for (int i = 0; i < deviceTypeList.size(); i++) {
            out.append("            Map.entry(").append(Names.quote(deviceTypeList.get(i).name())).append(", ")
                    .append(deviceTypeList.get(i).code()).append(")")
                    .append(i == deviceTypeList.size() - 1 ? ");\n" : ",\n");
        }

        out.append("\n    /** 원천 logId → module_id. LEEF는 헤더 eventid 토막으로 모듈을 고른다. */\n")
                .append("    private static final Map<String, Integer> MODULE_ID_BY_SOURCE_LOG_ID = Map.ofEntries(\n");
        List<Map.Entry<String, Integer>> logIds = List.copyOf(MappingTable.moduleIdBySourceLogId(registry).entrySet());
        for (int i = 0; i < logIds.size(); i++) {
            out.append("            Map.entry(").append(Names.quote(logIds.get(i).getKey())).append(", ")
                    .append(logIds.get(i).getValue()).append(")")
                    .append(i == logIds.size() - 1 ? ");\n" : ",\n");
        }

        out.append("""

                    private Modules() {
                    }

                    /** @return 빈 값이면 PoC 범위 밖의 로그 종류다. */
                    public static Optional<Module> byId(int moduleId) {
                        return MODULES.stream().filter(m -> m.id() == moduleId).findFirst();
                    }

                    /**
                     * 원천 logId 문자열(LEEF 헤더 eventid 토막 등)로 로그 종류를 찾는다.
                     *
                     * @return 빈 값이면 PoC 범위 밖이다. 호출자는 unknown_module로 거절한다
                     */
                    public static OptionalInt moduleIdBySourceLogId(String sourceLogId) {
                        Integer id = MODULE_ID_BY_SOURCE_LOG_ID.get(sourceLogId);
                        return id == null ? OptionalInt.empty() : OptionalInt.of(id);
                    }

                    /**
                     * 장비 종류 이름(예: "XTG")의 코드. JournalRecord.device_type에 들어간다.
                     *
                     * @return 빈 값이면 사전에 없는 이름이다
                     */
                    public static OptionalInt deviceTypeCode(String name) {
                        Integer code = DEVICE_TYPE_BY_NAME.get(name);
                        return code == null ? OptionalInt.empty() : OptionalInt.of(code);
                    }
                }
                """);
        return out.toString();
    }

    /** {@code "a", "b"} — Java 리터럴 목록 안쪽. */
    private static String quotedList(List<String> values) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < values.size(); i++) {
            out.append(i == 0 ? "" : ", ").append(Names.quote(values.get(i)));
        }
        return out.toString();
    }

    private String parsers() {
        StringBuilder out = new StringBuilder(HEADER);
        out.append("""

                import java.util.List;
                import java.util.Map;

                /**
                 * 파서 정의와 모듈별 칸 표. 정의의 원천은 schema/parsers/*.json이다.
                 *
                 * <p>구현은 **적대적 입력**을 가정한다: 한 건이 깨져도 그 건만 거절하고 센다.
                 * 거절 이유와 상한의 뜻은 schema/parsers/parse-rules.json에 있다
                 * (docs/coding-rules.md §3.1).
                 *
                 * <p>스레드 안전: 전부 불변이다.
                 */
                public final class Parsers {

                    /** 본문을 가르는 방법(작업 A10). */
                    public enum BodyKind {
                        /** 구분자 1바이트로 가른 칸 목록. 선택으로 RFC 4180 따옴표. */
                        DELIMITED,
                        /** LEEF 1.0·2.0 헤더 + key=value. */
                        LEEF,
                        /** CEF 헤더 7칸 + 확장 key=value. */
                        CEF,
                        /** key=value 나열. */
                        KV,
                        /** 한 줄에 JSON 객체 하나. */
                        JSON
                    }

                    /** 줄에서 본문을 꺼내는 방법(봉투). */
                    public enum Framing {
                        /** 줄 전체가 본문이다. */
                        NONE,
                        /** RFC 5424 헤더를 벗긴 MSG가 본문이다. */
                        SYSLOG_RFC5424,
                        /** RFC 3164(BSD) 헤더를 벗긴 MSG가 본문이다. */
                        SYSLOG_RFC3164,
                        /** 자동: {@code <PRI>} 뒤가 '숫자 SP'면 5424, 아니면 3164. */
                        SYSLOG
                    }

                    /** 로그 종류를 고르는 값의 자리. */
                    public enum ModuleSource {
                        /** delimited 칸 번호({@link Parser#moduleColumn()}). */
                        COLUMN,
                        /** 정적 이름 칸: 봉투({@link #ENVELOPE_FIELDS}) 또는 헤더({@link Parser#header()}). */
                        HEADER,
                        /** 본문 키(kv 키, CEF 확장 키, LEEF 속성, JSON 경로). */
                        KEY,
                        /** 로그 종류가 하나뿐이다. {@link Parser#moduleName()}이 원천 logId. */
                        CONST
                    }

                    /** 이름 있는 칸에 같은 이름이 둘 이상일 때. */
                    public enum DuplicateKey {
                        /** 뒤의 값. */
                        LAST,
                        /** 앞의 값. */
                        FIRST,
                        /** duplicate_key로 거절. */
                        REJECT
                    }

                    /** JSON 배열을 펴는 방법. */
                    public enum ArrayMode {
                        /** 원소를 번호 경로(a.0.b)로. */
                        INDEX,
                        /** 건너뛴다(문법은 검사한다). */
                        SKIP
                    }

                    /**
                     * 봉투가 내놓는 이름 있는 칸. 인덱스가 정적 번호이고 헤더 칸({@link Parser#header()})의 정적 번호는 그 뒤에
                     * 이어진다. RFC 5424 구조화 데이터는 줄마다 이름이 달라 여기 없다({@code syslog.sd.<SD-ID>.<PARAM>}).
                     */
                    public static final List<String> ENVELOPE_FIELDS = List.of(%ENVELOPE%);

                    /** 한 건을 거절한 이유. 이유별로 세어 운영에서 본다. */
                    public enum RejectReason {
                """.replace("%ENVELOPE%", quotedList(ParserDef.ENVELOPE_FIELDS)));
        List<String> reasons = rejectReasons();
        for (int i = 0; i < reasons.size(); i++) {
            out.append("        ").append(reasons.get(i).toUpperCase(Locale.ROOT))
                    .append(i == reasons.size() - 1 ? ";" : ",").append("\n");
        }
        out.append("    }\n");

        out.append("""

                    /** 줄·칸 상한. 넘으면 거절한다(자원 고갈 방지). */
                    public record Limits(int maxLineBytes, int maxFields, int maxFieldBytes) {
                    }

                    /**
                     * 파서 정의 하나. 본문 종류에 해당하지 않는 칸은 0값(번호는 -1)이다.
                     *
                     * @param framingRequired false면 봉투가 없거나 깨진 줄도 줄 전체를 본문으로 받는다
                     * @param moduleColumn    {@link ModuleSource#COLUMN}의 칸 번호. 아니면 -1
                     * @param moduleName      header·key의 칸 이름, const의 원천 logId
                     * @param minFields       이 수보다 적으면 거절한다(delimited 칸, leef·cef 헤더 칸, kv·json 쌍)
                     * @param delimiter       delimited: 칸 구분자
                     * @param quote           delimited: RFC 4180 따옴표. 0이면 해석하지 않는다
                     * @param header          leef·cef: 헤더 칸 이름
                     * @param pairSepHeader   leef 2.0: 속성 구분자를 지정하는 헤더 칸 번호(마지막 칸). 없으면 -1
                     * @param pairSep         leef·kv: 쌍 구분자(leef 2.0은 헤더가 정하면 그 값이 이긴다)
                     * @param kvSep           leef·kv: 키·값 구분자
                     * @param quoteChars      kv: 값을 감쌀 수 있는 따옴표(0~2바이트)
                     * @param backslashEscape kv: 따옴표 값 안의 백슬래시 이스케이프를 푼다
                     * @param maxDepth        json: 중첩 상한
                     */
                    public record Parser(
                            String id,
                            List<String> deviceTypes,
                            String formatVersion,
                            Framing framing,
                            boolean framingRequired,
                            BodyKind body,
                            ModuleSource moduleSource,
                            int moduleColumn,
                            String moduleName,
                            int minFields,
                            Limits limits,
                            String defaultTimezone,
                            DuplicateKey duplicateKey,
                            byte delimiter,
                            byte quote,
                            List<String> header,
                            byte headerSep,
                            int pairSepHeader,
                            byte pairSep,
                            byte kvSep,
                            String quoteChars,
                            boolean backslashEscape,
                            ArrayMode arrays,
                            int maxDepth) {

                        // 표는 생성 시점에 정해지고 바뀌지 않는다. 방어적 복사로 불변을
                        // 구조로 보장한다 (docs/coding-rules.md §4 Java).
                        public Parser {
                            deviceTypes = List.copyOf(deviceTypes);
                            header = List.copyOf(header);
                        }
                    }

                    public static final List<Parser> PARSERS = List.of(
                """);
        List<ParserDef> parserDefs = List.copyOf(registry.parsers().values());
        for (int i = 0; i < parserDefs.size(); i++) {
            ParserDef parser = parserDefs.get(i);
            ParserDef.Header header = parser.header();
            out.append("            new Parser(").append(Names.quote(parser.id()))
                    .append(", List.of(").append(quotedList(parser.deviceTypes())).append(")")
                    .append(", ").append(Names.quote(parser.formatVersion()))
                    .append(", Framing.").append(parser.framing().name())
                    .append(", ").append(parser.framingRequired())
                    .append(", BodyKind.").append(parser.bodyKind().name())
                    .append(", ModuleSource.").append(parser.moduleSource().kind().name())
                    .append(", ").append(parser.moduleIdColumn())
                    .append(", ").append(Names.quote(parser.moduleSource().name()))
                    .append(", ").append(parser.minFields())
                    .append(", new Limits(").append(parser.limits().maxLineBytes()).append(", ")
                    .append(parser.limits().maxFields()).append(", ")
                    .append(parser.limits().maxFieldBytes()).append(")")
                    .append(", ").append(Names.quote(parser.defaultTimezone()))
                    .append(", DuplicateKey.").append(parser.duplicateKey().name())
                    .append(", (byte) ").append(Names.byteLiteral(parser.delimiter()))
                    .append(", (byte) ").append(Names.byteLiteral(parser.quote()))
                    .append(", List.of(").append(header == null ? "" : quotedList(header.columns())).append(")")
                    .append(", (byte) ").append(header == null ? "0x00" : Names.byteLiteral(header.delimiter()))
                    .append(", ").append(header == null ? -1 : header.pairDelimiterIndex())
                    .append(", (byte) ").append(Names.byteLiteral(parser.pairDelimiter()))
                    .append(", (byte) ").append(Names.byteLiteral(parser.kvSeparator()))
                    .append(", ").append(Names.quote(parser.quoteChars()))
                    .append(", ").append(parser.backslashEscape())
                    .append(", ArrayMode.").append(parser.arrays().name())
                    .append(", ").append(parser.maxDepth())
                    .append(")").append(i == parserDefs.size() - 1 ? ");\n" : ",\n");
        }

        // S16 형식 묶음: Parser 레코드는 그대로 두고(직접 만드는 코드가 있다) 파서 id → 묶음 정보 표를 따로 낸다.
        out.append("""

                    /**
                     * 줄 머리 비교 하나(S16, docs/spec/ingest-config.md §4.3.1). within이 0이면 starts_with, 양수면 contains(앞 within 바이트 안).
                     */
                    public record ShapeCheck(String bytes, int within) {
                    }

                    /**
                     * 형식 묶음의 멤버 정보(S16). 같은 group의 정의들 가운데 order 순으로 when이 모두 맞는 첫 정의를 고르고, when이 빈 정의가 기본이다.
                     */
                    public record Shape(String group, int order, List<ShapeCheck> when) {
                        public Shape {
                            when = List.copyOf(when);
                        }
                    }

                    /** 파서 id → 형식 묶음 정보. 묶음에 들지 않는 정의는 없다. */
                    public static final Map<String, Shape> SHAPES = Map.ofEntries(
                """);
        List<ParserDef> shaped = parserDefs.stream().filter(d -> d.shape() != null).toList();
        for (int i = 0; i < shaped.size(); i++) {
            ParserDef d = shaped.get(i);
            out.append("            Map.entry(").append(Names.quote(d.id())).append(", new Shape(")
                    .append(Names.quote(d.shape().group())).append(", ").append(d.shape().order()).append(", List.of(");
            for (int j = 0; j < d.shape().when().size(); j++) {
                ParserDef.Check c = d.shape().when().get(j);
                out.append(j == 0 ? "" : ", ").append("new ShapeCheck(").append(Names.quote(c.bytes())).append(", ")
                        .append(c.within()).append(")");
            }
            out.append(")))").append(i == shaped.size() - 1 ? "" : ",").append("\n");
        }
        out.append("            );\n");

        out.append("""

                    /**
                     * 원천이 선언한 칸 하나.
                     *
                     * @param mapped     true면 정규화 매핑이 공통·카테고리 필드로 옮기므로 장비 고유 필드로 중복 저장하지 않는다
                     * @param rawFieldId 변환에 실패했을 때 원래 문자열을 담을 필드. FLAG_PARSE_PARTIAL과 함께 쓴다
                     * @param timeFormat type이 TIMESTAMP일 때 읽을 형식. 아니면 빈 문자열
                     * @param queryName  장비 고유 필드로 저장·질의할 때의 이름. name이 공통·카테고리 필드나 Journal
                     *                   헤더 이름과 겹치면 {@code dev.<name>}, 아니면 name과 같다. name은 파싱 키(LEEF)라서
                     *                   바꾸지 않는다
                     * @param collation  eq·in의 문자열 비교 규칙. "ci" | "cs" | "n/a". 타입의 기본값이다 (README §8 I3)
                     * @param normalize  저장 전 정규화 이름(예: "upper_ascii"). 없으면 빈 문자열
                     */
                    public record Column(
                            String name,
                            int fieldId,
                            int rawFieldId,
                            FieldIds.FieldType type,
                            boolean mapped,
                            String timeFormat,
                            String queryName,
                            String collation,
                            String normalize) {

                        /**
                         * A5 이전 모양. 질의 이름을 원래 이름과 같게, 비교 규칙은 타입의 기본값으로 둔다 —
                         * 기존 호출을 깨지 않으려고 남긴다.
                         */
                        public Column(String name, int fieldId, int rawFieldId, FieldIds.FieldType type,
                                      boolean mapped, String timeFormat) {
                            this(name, fieldId, rawFieldId, type, mapped, timeFormat, name,
                                    type.defaultCollation(), type.normalize());
                        }
                    }

                    private static final Map<Integer, List<Column>> COLUMNS_BY_MODULE = Map.ofEntries(
                """);
        List<Registry.ResolvedModule> modules = registry.resolvedModules();
        for (int i = 0; i < modules.size(); i++) {
            Registry.ResolvedModule module = modules.get(i);
            out.append("            Map.entry(Modules.MODULE_").append(constant(module.moduleKey())).append(", List.of(\n");
            List<Registry.ResolvedColumn> columns = module.columns();
            for (int j = 0; j < columns.size(); j++) {
                Registry.ResolvedColumn column = columns.get(j);
                out.append("                    new Column(").append(Names.quote(column.source().uniqueName()))
                        .append(", ").append(column.fieldId())
                        .append(", ").append(registry.deviceRawFieldId(module.moduleKey(), column.source().uniqueName()))
                        .append(", FieldIds.FieldType.").append(column.type().constantName())
                        .append(", ").append(column.mapped())
                        .append(", ").append(Names.quote(column.timeFormat()))
                        .append(", ").append(Names.quote(column.queryName()))
                        .append(", ").append(Names.quote(registry.types().defaultCollation(column.type())))
                        .append(", ").append(Names.quote(registry.types().normalize(column.type()))).append(")")
                        .append(j == columns.size() - 1 ? "\n" : ",\n");
            }
            out.append("            ))").append(i == modules.size() - 1 ? "\n    );\n" : ",\n");
        }

        out.append("""

                    private Parsers() {
                    }

                    /**
                     * 모듈의 칸 표. 칸 번호(CSV 자리)가 리스트 인덱스다.
                     *
                     * @return PoC 범위 밖의 module_id면 빈 목록
                     */
                    public static List<Column> columnsOf(int moduleId) {
                        return COLUMNS_BY_MODULE.getOrDefault(moduleId, List.of());
                    }
                }
                """);
        return out.toString();
    }

    private List<String> rejectReasons() {
        com.fasterxml.jackson.databind.JsonNode rules =
                Content.read(registry.schemaDir().resolve("parsers/parse-rules.json"));
        List<String> reasons = new java.util.ArrayList<>();
        for (com.fasterxml.jackson.databind.JsonNode reason : rules.path("reject_reasons")) {
            reasons.add(reason.path("name").asText());
        }
        return List.copyOf(reasons);
    }

    private String dicts() {
        StringBuilder out = new StringBuilder(HEADER);
        out.append("""

                import java.util.Locale;
                import java.util.Map;
                import java.util.Optional;

                /**
                 * 코드값 사전 (ADR-0009 콘텐츠 표). 장비 코드 → 공통 모델 값.
                 *
                 * <p>사전에 없는 코드는 대상 필드를 비우고 원래 값을 raw.&lt;칸&gt;으로 보존하며
                 * FLAG_PARSE_PARTIAL을 세운다 — 조용히 버리지 않는다.
                 *
                 * <p>스레드 안전: 전부 불변이다.
                 */
                public final class Dicts {

                    /**
                     * 사전 하나.
                     *
                     * @param caseInsensitive true면 키를 대문자로 올려 찾는다
                     * @param values          키 → 값. 값이 정수인 사전은 문자열로 담고 호출자가 바꾼다
                     */
                    public record Dict(
                            String name,
                            String targetField,
                            boolean caseInsensitive,
                            Map<String, String> values) {

                        // 표는 생성 시점에 정해지고 바뀌지 않는다. 방어적 복사로 불변을
                        // 구조로 보장한다 (docs/coding-rules.md §4 Java).
                        public Dict {
                            values = Map.copyOf(values);
                        }

                        /** @return 빈 값이면 사전에 없는 코드다. 호출자는 원래 값을 보존해야 한다 */
                        public Optional<String> lookup(String rawKey) {
                            return Optional.ofNullable(values.get(caseInsensitive ? rawKey.toUpperCase(Locale.ROOT) : rawKey));
                        }
                    }

                    private static final Map<String, Dict> DICTS = Map.ofEntries(
                """);
        List<Map.Entry<String, Dictionaries.Table>> tables = List.copyOf(registry.dictionaries().tables().entrySet());
        for (int i = 0; i < tables.size(); i++) {
            Dictionaries.Table table = tables.get(i).getValue();
            out.append("            Map.entry(").append(Names.quote(table.name())).append(", new Dict(")
                    .append(Names.quote(table.name())).append(", ").append(Names.quote(table.targetField()))
                    .append(", ").append(table.caseInsensitive()).append(", Map.ofEntries(\n");
            List<Map.Entry<String, String>> values = List.copyOf(table.values().entrySet());
            for (int j = 0; j < values.size(); j++) {
                out.append("                    Map.entry(").append(Names.quote(values.get(j).getKey()))
                        .append(", ").append(Names.quote(values.get(j).getValue())).append(")")
                        .append(j == values.size() - 1 ? "\n" : ",\n");
            }
            out.append("            )))").append(i == tables.size() - 1 ? "\n    );\n" : ",\n");
        }

        out.append("""

                    private Dicts() {
                    }

                    /** @return 빈 값이면 그런 이름의 사전이 없다 */
                    public static Optional<Dict> byName(String name) {
                        return Optional.ofNullable(DICTS.get(name));
                    }
                }
                """);
        return out.toString();
    }

    /** 펼치기 표 (작업 A11). Go 생성물(schemagen.ModuleExpands)과 같은 내용이다. */
    private String expands() {
        ExpandRules.Limits limits = registry.expandLimits();
        StringBuilder out = new StringBuilder(HEADER);
        out.append("""

                import java.util.List;
                import java.util.Map;
                import java.util.Optional;

                /**
                 * 펼치기 표 (작업 A11). 원천은 schema/model/mappings/&lt;모듈&gt;.json의 expand 블록이고, 실행 규칙(바탕 필드,
                 * 낼 줄 고르기, 부분 실패, expand_index·expand_count, 원문은 머리 레코드만)은 spec/journal/expand.md가
                 * 규범이다. 요약은 schema/README.md §14.
                 *
                 * <p>{@link Row#from()}의 칸은 {@link Parsers.Column#mapped()}가 true다 — 그 값은 펼친 레코드에 있으므로
                 * 장비 고유 필드로 다시 담지 않는다(expand.md §2.3). 펼치기를 모르는 엔진은 그 칸의 값을 잃으므로, 펼치기
                 * 모듈을 받는 엔진은 이 표를 구현해야 한다(Go ingest D5).
                 *
                 * <p>Go 생성물(schemagen.ModuleExpands)과 같은 내용이다.
                 *
                 * <p>스레드 안전: 전부 불변이다.
                 */
                public final class Expands {

                    /** 줄 하나에서 나오는 레코드 수 상한 = rows 수 상한 (transforms.json expand.limits). */
                    public static final int MAX_ROWS = %d;
                    /** 차원 수 상한. */
                    public static final int MAX_DIMENSIONS = %d;
                    /** 값 수 상한. */
                    public static final int MAX_VALUES = %d;

                    /**
                     * 차원·값 필드 하나.
                     *
                     * @param fieldId 대상 공통·카테고리 필드의 field_id
                     * @param name    진단용 이름
                     * @param type    대상의 표준 타입. 차원은 STRING·INT32·INT64·BOOL, 값은 INT64·DOUBLE
                     */
                    public record Field(int fieldId, String name, FieldIds.FieldType type) {
                    }

                    /**
                     * 펼칠 줄 하나. setInt·setString은 {@link Expand#dimensions()}와, from·rawFieldIds는
                     * {@link Expand#values()}와 같은 자리다.
                     *
                     * @param setInt      차원 대상이 INT32·INT64면 그 값, BOOL이면 1(true)·0(false). 문자열 차원은 0
                     * @param setString   차원 대상이 STRING이면 그 값. 아니면 빈 문자열
                     * @param from        값 칸 번호. {@link Parsers#columnsOf(int)}의 인덱스다
                     * @param rawFieldIds from과 같은 자리. 값이 수가 아니거나 음수·NaN·무한대면 원문을 이 raw.&lt;칸&gt;에 담는다
                     */
                    public record Row(List<Long> setInt, List<String> setString, List<Integer> from, List<Integer> rawFieldIds) {

                        // 표는 생성 시점에 정해지고 바뀌지 않는다. 방어적 복사로 불변을 구조로 보장한다 (docs/coding-rules.md §4 Java).
                        public Row {
                            setInt = List.copyOf(setInt);
                            setString = List.copyOf(setString);
                            from = List.copyOf(from);
                            rawFieldIds = List.copyOf(rawFieldIds);
                        }
                    }

                    /**
                     * 모듈 하나의 펼치기 표.
                     *
                     * @param rows 콘텐츠의 rows 순서. 낸 줄에 이 순서대로 0부터 expand_index를 붙인다(expand.md §3.2)
                     */
                    public record Expand(List<Field> dimensions, List<Field> values, List<Row> rows) {

                        public Expand {
                            dimensions = List.copyOf(dimensions);
                            values = List.copyOf(values);
                            rows = List.copyOf(rows);
                        }
                    }

                    private static final Map<Integer, Expand> EXPANDS_BY_MODULE = Map.ofEntries(
                """.formatted(limits.rows(), limits.dimensions(), limits.values()));
        List<Map.Entry<String, MappingTable.ExpandTable>> modules =
                List.copyOf(MappingTable.buildExpands(registry).entrySet());
        for (int i = 0; i < modules.size(); i++) {
            MappingTable.ExpandTable table = modules.get(i).getValue();
            out.append("            Map.entry(Modules.MODULE_").append(constant(modules.get(i).getKey()))
                    .append(", new Expand(\n");
            out.append("                    List.of(").append(javaExpandFields(table.dimensions())).append("),\n");
            out.append("                    List.of(").append(javaExpandFields(table.values())).append("),\n");
            out.append("                    List.of(\n");
            for (int j = 0; j < table.rows().size(); j++) {
                MappingTable.ExpandRow row = table.rows().get(j);
                StringBuilder ints = new StringBuilder();
                for (int k = 0; k < row.setInt().size(); k++) {
                    ints.append(k == 0 ? "" : ", ").append(row.setInt().get(k)).append("L");
                }
                StringBuilder strings = new StringBuilder();
                for (int k = 0; k < row.setString().size(); k++) {
                    strings.append(k == 0 ? "" : ", ").append(Names.quote(row.setString().get(k)));
                }
                out.append("                            new Row(List.of(").append(ints)
                        .append("), List.of(").append(strings)
                        .append("), List.of(").append(joined(row.from()))
                        .append("), List.of(").append(joined(row.rawFieldIds())).append("))")
                        .append(j == table.rows().size() - 1 ? "\n" : ",\n");
            }
            out.append("                    )))").append(i == modules.size() - 1 ? "\n    );\n" : ",\n");
        }
        out.append("""

                    private Expands() {
                    }

                    /**
                     * 모듈의 펼치기 표.
                     *
                     * @return 펼치기가 없는 모듈이면 빈 값 — 줄 하나가 레코드 하나다
                     */
                    public static Optional<Expand> of(int moduleId) {
                        return Optional.ofNullable(EXPANDS_BY_MODULE.get(moduleId));
                    }
                }
                """);
        return out.toString();
    }

    private static String javaExpandFields(List<MappingTable.ExpandField> fields) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < fields.size(); i++) {
            MappingTable.ExpandField field = fields.get(i);
            out.append(i == 0 ? "" : ", ").append("new Field(").append(field.fieldId())
                    .append(", ").append(Names.quote(field.name()))
                    .append(", FieldIds.FieldType.").append(field.type().constantName()).append(")");
        }
        return out.toString();
    }

    private String mappings() {
        StringBuilder out = new StringBuilder(HEADER);
        out.append("""

                import java.util.List;
                import java.util.Map;

                /**
                 * 정규화 매핑 표 (작업 A4). 원천은 schema/model/mappings/&lt;모듈&gt;.json이고, 변환 종류와 실패 규칙은
                 * schema/model/transforms.json이 소유한다. 엔진은 이 표만 보고 공통·카테고리 필드를 채운다 — 칸은 이름이
                 * 아니라 칸 번호({@link Parsers#columnsOf(int)}의 인덱스)로, 대상은 field_id로 미리 풀어 두었다.
                 *
                 * <p>실패 규칙(on_invalid·on_unknown = keep_raw): 변환이 안 되거나 사전에 없는 코드면 대상 필드를 비우고,
                 * 실패한 칸의 원래 문자열을 같은 자리의 {@link Mapping#rawFieldIds()}로 담고 FLAG_PARSE_PARTIAL을 세운다.
                 * 칸이 비어 있으면 실패가 아니라 대상을 비울 뿐이다. 자세한 실행 규칙은 schema/README.md §11.
                 *
                 * <p>Go 생성물(schemagen.ModuleMappings)과 같은 내용이다.
                 *
                 * <p>스레드 안전: 전부 불변이다.
                 */
                public final class Mappings {

                    /** 변환 종류. 닫힌 목록이다 — 장비가 늘어도 늘지 않는다 (ADR-0009 §1). */
                    public enum Transform {
                        /** from[0]을 대상 타입으로 바꿔 담는다. */
                        COPY,
                        /** constInt 또는 constString을 담는다. */
                        CONST,
                        /** from[0]을 사전 dict로 바꿔 담는다({@link Dicts#byName(String)}). */
                        DICT,
                        /** from을 timeFormat으로 읽어 epoch 마이크로초(UTC)로 담는다. */
                        TIME,
                        /** from의 정수 칸을 더한다. 빈 칸은 건너뛴다. */
                        SUM
                    }

                    /** time 변환의 입력 형식. */
                    public enum TimeFormat {
                        /** time 변환이 아니다. */
                        NONE,
                        /** 10자리 epoch 초. */
                        EPOCH_S,
                        /** 13자리 epoch 밀리초. */
                        EPOCH_MS,
                        /** from[0] 'YYYYMMDD' + from[1] 'HH:MM:SS' (+ from[2] 밀리초). */
                        YYYYMMDD_HHMMSS,
                        /** 'YYYYMMDDThhmmss.SSS'. */
                        BASIC_ISO_MS
                    }

                    /**
                     * 매핑 한 줄.
                     *
                     * @param target      대상 공통·카테고리 필드의 field_id
                     * @param targetName  진단용. 데이터 경로에서 쓰지 않는다
                     * @param targetType  대상의 표준 타입. copy·dict 결과를 이 타입으로 바꾼다
                     * @param inHeader    true면 JournalRecord 헤더 칸이다(event_time → event_time_us). Field로 담지 않는다
                     * @param from        원천 칸 번호. {@link Parsers#columnsOf(int)}의 인덱스다
                     * @param rawFieldIds from과 같은 자리. 그 칸에서 변환이 실패하면 원래 값을 담을 raw.&lt;칸&gt; field_id
                     * @param constInt    CONST이고 대상이 정수·시각일 때의 값. bool이면 1(true)·0(false)
                     * @param constString CONST이고 대상이 문자열일 때의 값
                     * @param dict        DICT의 사전 이름
                     * @param timezone    TIME의 타임존. 비어 있지 않다(파서 기본값으로 채웠다)
                     */
                    public record Mapping(
                            int target,
                            String targetName,
                            FieldIds.FieldType targetType,
                            boolean inHeader,
                            Transform transform,
                            List<Integer> from,
                            List<Integer> rawFieldIds,
                            long constInt,
                            String constString,
                            String dict,
                            TimeFormat timeFormat,
                            String timezone) {

                        // 표는 생성 시점에 정해지고 바뀌지 않는다. 방어적 복사로 불변을
                        // 구조로 보장한다 (docs/coding-rules.md §4 Java).
                        public Mapping {
                            from = List.copyOf(from);
                            rawFieldIds = List.copyOf(rawFieldIds);
                        }
                    }

                    private static final Map<Integer, List<Mapping>> MAPPINGS_BY_MODULE = Map.ofEntries(
                """);
        List<Map.Entry<String, List<MappingTable.Row>>> modules = List.copyOf(MappingTable.build(registry).entrySet());
        for (int i = 0; i < modules.size(); i++) {
            out.append("            Map.entry(Modules.MODULE_").append(constant(modules.get(i).getKey()))
                    .append(", List.of(\n");
            List<MappingTable.Row> rows = modules.get(i).getValue();
            for (int j = 0; j < rows.size(); j++) {
                MappingTable.Row row = rows.get(j);
                out.append("                    new Mapping(").append(row.targetFieldId())
                        .append(", ").append(Names.quote(row.targetName()))
                        .append(", FieldIds.FieldType.").append(row.targetType().constantName())
                        .append(", ").append(row.inHeader())
                        .append(", Transform.").append(row.transform().name())
                        .append(", List.of(").append(joined(row.from()))
                        .append("), List.of(").append(joined(row.rawFieldIds()))
                        .append("), ").append(row.constInt()).append("L")
                        .append(", ").append(Names.quote(row.constString()))
                        .append(", ").append(Names.quote(row.dict()))
                        .append(", TimeFormat.").append(row.timeFormat().name())
                        .append(", ").append(Names.quote(row.timezone())).append(")")
                        .append(j == rows.size() - 1 ? "\n" : ",\n");
            }
            out.append("            ))").append(i == modules.size() - 1 ? "\n    );\n" : ",\n");
        }
        out.append("""

                    private Mappings() {
                    }

                    /**
                     * 모듈의 매핑 표. 순서는 매핑 파일의 common → category_fields 순서다.
                     * 표에 없는 칸({@link Parsers.Column#mapped()}이 false)은 장비 고유 필드가 된다.
                     *
                     * @return PoC 범위 밖의 module_id면 빈 목록
                     */
                    public static List<Mapping> of(int moduleId) {
                        return MAPPINGS_BY_MODULE.getOrDefault(moduleId, List.of());
                    }
                }
                """);
        return out.toString();
    }

    private static String joined(List<Integer> values) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < values.size(); i++) {
            out.append(i == 0 ? "" : ", ").append(values.get(i));
        }
        return out.toString();
    }

    private String schemaResources() {
        StringBuilder out = new StringBuilder(HEADER);
        out.append("""

                import java.io.InputStream;
                import java.util.List;

                /**
                 * :schema:model jar에 클래스패스 리소스로 들어 있는 schema/ 콘텐츠의 경로.
                 *
                 * <p>경로는 클래스패스 루트 기준이고 앞에 '/'가 없다. 원본은 저장소의 같은 상대 경로
                 * (앞의 "schema/"를 뗀 schema/ 아래)이고, 빌드가 원본에서 가져와 넣는다.
                 * JSON 파싱은 쓰는 쪽 몫이다 — 이 모듈은 외부 의존성이 0이다.
                 *
                 * <p>스레드 안전: 상수뿐이고 {@link #open(String)}은 상태가 없다.
                 */
                public final class SchemaResources {

                """);
        StringBuilder all = new StringBuilder();
        for (Resource resource : CLASSPATH_RESOURCES) {
            out.append("    /** ").append(resource.description()).append(" (schema/")
                    .append(resource.schemaRelativePath()).append("). */\n");
            out.append("    public static final String ").append(resource.constant()).append(" = \"")
                    .append(RESOURCE_ROOT).append(resource.schemaRelativePath()).append("\";\n\n");
            all.append(all.isEmpty() ? "" : ", ").append(resource.constant());
        }
        out.append("    /** 위 경로 전체. 선언 순서다. */\n");
        out.append("    public static final List<String> ALL = List.of(").append(all).append(");\n");
        out.append("""

                    private SchemaResources() {
                    }

                    /**
                     * 리소스를 연다. 호출자가 닫는다.
                     *
                     * @param path 이 클래스의 상수 중 하나
                     * @throws IllegalArgumentException path가 이 클래스의 상수가 아닐 때. 임의 경로를
                     *         클래스패스에서 읽는 통로가 되지 않게 막는다
                     * @throws IllegalStateException 리소스가 클래스패스에 없을 때 (빌드 구성 오류)
                     */
                    public static InputStream open(String path) {
                        if (!ALL.contains(path)) {
                            throw new IllegalArgumentException("SchemaResources의 경로가 아니다: " + path);
                        }
                        InputStream in = SchemaResources.class.getResourceAsStream("/" + path);
                        if (in == null) {
                            throw new IllegalStateException("클래스패스 리소스가 없다: " + path
                                    + " — :schema:model에 의존하는지 본다");
                        }
                        return in;
                    }
                }
                """);
        return out.toString();
    }

    private String commonModel() {
        StringBuilder out = new StringBuilder(HEADER);
        out.append("""

                /**
                 * 공통 필드(1계층)를 담는 자리.
                 *
                 * <p>**의도적으로 가변이다.** 데이터 경로에서 이벤트마다 객체를 만들지 않으려고
                 * 레코드마다 {@link #reset()}을 부르고 같은 객체를 재사용한다 (AGENTS.md §5.6).
                 * 그래서 이 객체는 **스레드 안전하지 않다** — 파싱 스레드마다 하나씩 둔다.
                 *
                 * <p>값이 담겼는지는 {@code present} 비트마스크로 본다. 시각은 epoch 마이크로초(UTC)다
                 * (spec/journal/README.md §2.1).
                 */
                public final class CommonModel {

                """);
        int bit = 0;
        for (ModelField field : registry.model().commonFields()) {
            out.append("    public static final long BIT_").append(constant(field.name()))
                    .append(" = 1L << ").append(bit++).append(";\n");
        }
        out.append("\n");
        for (ModelField field : registry.model().commonFields()) {
            out.append("    /** ").append(field.description()).append(" */\n");
            out.append("    public ").append(field.type().javaType()).append(" ")
                    .append(lowerCamel(field.name())).append(";\n");
        }
        out.append("""

                    /** 값이 담긴 필드의 비트마스크. 비트 자리는 위의 BIT_* 상수다. */
                    public long present;

                    /** 객체를 재사용할 수 있게 비운다. */
                    public void reset() {
                        present = 0L;
                """);
        for (ModelField field : registry.model().commonFields()) {
            out.append("        ").append(lowerCamel(field.name())).append(" = ")
                    .append(zeroValue(field.type())).append(";\n");
        }
        out.append("""
                    }

                    /** 그 필드에 값이 담겼는가. */
                    public boolean has(long bit) {
                        return (present & bit) != 0L;
                    }
                }
                """);
        return out.toString();
    }

    private static String zeroValue(StandardType type) {
        return switch (type) {
            case STRING, COUNTRY -> "null";
            case IP, STRING_LIST, INT64_LIST -> "null";
            case BOOL -> "false";
            case DOUBLE -> "0.0d";
            case INT32 -> "0";
            case INT64, TIMESTAMP -> "0L";
        };
    }

    private static String constant(String name) {
        return name.replace('.', '_').replace('-', '_').toUpperCase(Locale.ROOT);
    }

    private static String lowerCamel(String snake) {
        String camel = Names.camel(snake);
        return Character.toLowerCase(camel.charAt(0)) + camel.substring(1);
    }
}
