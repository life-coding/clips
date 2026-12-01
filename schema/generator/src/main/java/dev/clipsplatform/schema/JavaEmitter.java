package dev.clipsplatform.schema;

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
                    "범위별 검색 프리셋. 범위 키는 코드값"));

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
                    .append(i == values.length - 1 ? ";" : ",")
                    .append(" // ").append(values[i].wireName()).append(" → Field.").append(values[i].journalOneof())
                    .append("\n");
        }
        out.append("    }\n");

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
                     */
                    public record FieldMeta(
                            int id,
                            String name,
                            FieldType type,
                            String collation,
                            String layer,
                            String category,
                            String ocsfPath,
                            boolean inHeader) {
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
                + ", " + !field.storedAsField() + ")";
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
                import java.util.Optional;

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

        out.append("""

                    /**
                     * 로그 종류 하나의 뜻.
                     *
                     * @param key         원천 moduleId (예: traffic_allow)
                     * @param columnCount 원천이 선언한 칸 수
                     */
                    public record Module(
                            int id,
                            String key,
                            String category,
                            String parserId,
                            List<String> deviceTypes,
                            int columnCount) {

                        // 표는 생성 시점에 정해지고 바뀌지 않는다. 방어적 복사로 불변을
                        // 구조로 보장한다 (docs/coding-rules.md §4 Java).
                        public Module {
                            deviceTypes = List.copyOf(deviceTypes);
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
            out.append("), ").append(module.columns().size()).append(")")
                    .append(i == modules.size() - 1 ? ");\n" : ",\n");
        }

        out.append("""

                    private Modules() {
                    }

                    /** @return 빈 값이면 PoC 범위 밖의 로그 종류다. */
                    public static Optional<Module> byId(int moduleId) {
                        return MODULES.stream().filter(m -> m.id() == moduleId).findFirst();
                    }
                }
                """);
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

                    public enum BodyKind {
                        /** 구분자 1바이트로 가른 칸 목록. */
                        DELIMITED,
                        /** LEEF 2.0 헤더 + key=value. */
                        LEEF2
                    }

                    public enum Framing {
                        /** 줄 전체가 본문이다. */
                        NONE,
                        /** RFC 5424 헤더를 벗긴 MSG가 본문이다. */
                        SYSLOG_RFC5424
                    }

                    /** 한 건을 거절한 이유. 이유별로 세어 운영에서 본다. */
                    public enum RejectReason {
                """);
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
                     * 파서 정의 하나.
                     *
                     * @param delimiter      {@link BodyKind#DELIMITED}의 칸 구분자(1바이트)
                     * @param moduleIdColumn {@link BodyKind#DELIMITED}에서 로그 종류 칸 번호
                     * @param minFields      이 수보다 칸이 적으면 거절한다
                     * @param leefHeader     {@link BodyKind#LEEF2}의 헤더 칸 이름
                     */
                    public record Parser(
                            String id,
                            List<String> deviceTypes,
                            String formatVersion,
                            Framing framing,
                            boolean framingRequired,
                            BodyKind body,
                            byte delimiter,
                            int moduleIdColumn,
                            int minFields,
                            Limits limits,
                            String defaultTimezone,
                            List<String> leefHeader,
                            byte leefHeaderSeparator,
                            byte leefPairSeparator,
                            byte leefKeyValueSeparator) {

                        // 표는 생성 시점에 정해지고 바뀌지 않는다. 방어적 복사로 불변을
                        // 구조로 보장한다 (docs/coding-rules.md §4 Java).
                        public Parser {
                            deviceTypes = List.copyOf(deviceTypes);
                            leefHeader = List.copyOf(leefHeader);
                        }
                    }

                    public static final List<Parser> PARSERS = List.of(
                """);
        List<ParserDef> parserDefs = List.copyOf(registry.parsers().values());
        for (int i = 0; i < parserDefs.size(); i++) {
            ParserDef parser = parserDefs.get(i);
            out.append("            new Parser(").append(Names.quote(parser.id())).append(", List.of(");
            for (int j = 0; j < parser.deviceTypes().size(); j++) {
                out.append(j == 0 ? "" : ", ").append(Names.quote(parser.deviceTypes().get(j)));
            }
            out.append("), ").append(Names.quote(parser.formatVersion()))
                    .append(", Framing.").append(parser.framing().name())
                    .append(", ").append(parser.framingRequired())
                    .append(", BodyKind.").append(parser.bodyKind().name())
                    .append(", (byte) ").append(Names.byteLiteral(parser.delimiter()))
                    .append(", ").append(parser.moduleIdColumn())
                    .append(", ").append(parser.minFields())
                    .append(", new Limits(").append(parser.limits().maxLineBytes()).append(", ")
                    .append(parser.limits().maxFields()).append(", ")
                    .append(parser.limits().maxFieldBytes()).append(")")
                    .append(", ").append(Names.quote(parser.defaultTimezone()))
                    .append(", List.of(");
            if (parser.leef() != null) {
                for (int j = 0; j < parser.leef().headerColumns().size(); j++) {
                    out.append(j == 0 ? "" : ", ").append(Names.quote(parser.leef().headerColumns().get(j)));
                }
            }
            out.append("), (byte) ").append(parser.leef() == null ? "0x00" : Names.byteLiteral(parser.leef().headerDelimiter()))
                    .append(", (byte) ").append(parser.leef() == null ? "0x00" : Names.byteLiteral(parser.leef().pairDelimiter()))
                    .append(", (byte) ").append(parser.leef() == null ? "0x00" : Names.byteLiteral(parser.leef().kvSeparator()))
                    .append(")").append(i == parserDefs.size() - 1 ? ");\n" : ",\n");
        }

        out.append("""

                    /**
                     * 원천이 선언한 칸 하나.
                     *
                     * @param mapped     true면 정규화 매핑이 공통·카테고리 필드로 옮기므로 장비 고유 필드로 중복 저장하지 않는다
                     * @param rawFieldId 변환에 실패했을 때 원래 문자열을 담을 필드. FLAG_PARSE_PARTIAL과 함께 쓴다
                     * @param timeFormat type이 TIMESTAMP일 때 읽을 형식. 아니면 빈 문자열
                     */
                    public record Column(
                            String name,
                            int fieldId,
                            int rawFieldId,
                            FieldIds.FieldType type,
                            boolean mapped,
                            String timeFormat) {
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
                        .append(", ").append(Names.quote(column.timeFormat())).append(")")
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
