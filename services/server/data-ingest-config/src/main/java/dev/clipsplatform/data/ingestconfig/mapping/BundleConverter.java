package dev.clipsplatform.data.ingestconfig.mapping;

// 매핑 문서(화면 편집 모양) → D3 등록 묶음(엔진 콘텐츠 모양) 변환 (ADR-0011 §9-1, ingest-config.yaml LogTypeBundle).
//
// 묶음의 문서는 schema/의 같은 파일과 같은 JSON 형식이다: 파서 정의(schema/parsers/<id>.json), 원천 칸(log-schema.json),
// 매핑(schema/model/mappings/<모듈>.json, ocsf 블록), 사전(schema/dictionaries/*.json), 번호 대장(field-ids.json·
// module-id.json). 읽는 쪽은 ingest의 mapcompile.CompileBundle이고, 그 규칙(parserdef.go·compile.go·mapping.go)에 맞춘다.
//
// | 매핑 문서 | 묶음 |
// | 로그 유형 하나 | 모듈 하나(키 user_<module_id>), 파서 정의 하나(module_id_source const:<logId>) |
// | (S33) selection.format_of | 파서 format_of = 그 주인. 자기 framing·body·limits·module_id_source를 적지 않는다(두 곳에 적으면 어긋난다, IC-D33) |
// | (S33) selection.kind_value | 모듈 logId = 그 값(콘텐츠와 같은 뜻 — 종류 칸 값). 없으면 지금처럼 로그 유형 ID |
// | (S33) selection.kind_field | 자기 형식일 때 module_id_source = 그 칸(column:<n>·header:·key:). 없으면 const:<logId>(받는 쪽) |
// | (S33) selection.when | 자기 형식일 때만 select.shape.when(group·order 없이 — 순서는 장비 목록이 정한다) |
// | format·format_options | body.kind(delimited·kv·json·cef·leef)와 구분자·따옴표·중복 키·JSON 배열 |
// | envelope | framing(auto → syslog, none, syslog_rfc3164·5424는 required) |
// | fields promote | common(공통 필드) 또는 category_fields(카테고리 필드) 줄. 대상 이름 = 카탈로그 flat_name |
// | fields path_only·unmapped | 원천 칸으로만 둔다 — 엔진은 매핑하지 않은 칸을 장비 고유 필드로 저장한다 |
// | fields drop | 원천 칸에서 뺀다(저장하지 않는다) |
// | dict_values | 묶음 사전 표 하나(target_field = 대상) |
// | event_class | ocsf 블록. activity field 방식은 사전 표(target_field activity_id) |
//
// 엔진 형식으로 옮길 수 없는 것(식별 조건, path_only의 OCSF 경로, event_code_from, unlisted_fields)은 버린다 — 줄마다 고르는
// 키는 selection이고(ingest-config.md §4.12) 식별 조건(identification.conditions)은 엔진에서 쓰이지 않는다(IC-D33).

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** 변환기. 상태가 없고 스레드 안전하다. */
public final class BundleConverter {

    /** D3 UserIDFrom: 사용자 등록 module_id·field_id의 시작(ADR-0011 미결정 7의 결정). */
    public static final long USER_ID_FROM = 1_000_000_000L;

    /** D3 UserFieldBlockSize: 사용자 모듈 하나의 field_id 블록 폭. */
    public static final long FIELD_BLOCK_SIZE = 1_000;

    /** 파서 상한. 사용자 파서는 D3 maxParserFields(4096)·maxParserLineBytes(1 MiB) 안이어야 한다. 콘텐츠 팩 파서와 같은 값. */
    static final int MAX_LINE_BYTES = 65_536;
    static final int MAX_FIELDS = 512;
    static final int MAX_FIELD_BYTES = 8_192;

    private final MappingContent content;

    public BundleConverter(MappingContent content) {
        this.content = content;
    }

    /**
     * 번호 대장의 이 로그 유형 몫.
     *
     * @param moduleId 사용자 범위 module_id
     * @param fieldIds 원천 칸 이름 → (원래 이름 field_id, raw.<칸> field_id). 칸마다 버전 사이에 같은 번호다
     */
    public record Ids(long moduleId, Map<String, long[]> fieldIds) {

        public Ids {
            fieldIds = Map.copyOf(fieldIds);
        }

        /** 모듈 블록 시작: 사용자 범위 안에서 module_id 순번마다 1,000개. */
        public long blockBase() {
            return blockBase(moduleId);
        }

        public static long blockBase(long moduleId) {
            return USER_ID_FROM + (moduleId - USER_ID_FROM) * FIELD_BLOCK_SIZE;
        }
    }

    /** 변환할 수 없다(검사를 건너뛴 문서). 검사 결과에 error가 없으면 생기지 않는다. */
    public static final class ConversionException extends Exception {
        private static final long serialVersionUID = 1L;

        ConversionException(String message) {
            super(message, null, false, false);
        }
    }

    /**
     * 묶음 문서들을 만든다. {@link MappingValidator}가 error를 내지 않은 문서만 넘긴다.
     *
     * @param logTypeId 로그 유형 ID(모듈의 logId가 된다)
     * @param version 매핑 버전(파서 id·포맷 버전에 붙인다)
     * @return {@code parser}·{@code log_schema}·{@code mappings}·{@code dictionaries}·{@code field_ids}·
     *     {@code module_ids}를 가진 객체(data.log_type_version.bundle에 저장하는 모양)
     * @throws ConversionException class·카테고리·번호가 맞지 않는다
     */
    public JsonObject convert(String logTypeId, int version, MappingDocument mapping, Ids ids)
            throws ConversionException {
        MappingContent.OcsfClass eventClass = content.ocsfClass(mapping.classUid())
                .orElseThrow(() -> new ConversionException("지원하지 않는 OCSF class"));
        String moduleKey = "user_" + ids.moduleId();
        // 종류 칸 값(S33): 모듈의 logId = 그 값. 형식 주인의 종류 칸에서 이 값이면 이 유형이다(§4.12 R2·R3).
        String logId = mapping.selection().flatMap(MappingDocument.Selection::kindValue).orElse(logTypeId);
        String parserId = "user-" + ids.moduleId() + "-v" + version;
        List<String> columns = SourceColumns.of(mapping);
        for (String column : columns) {
            if (!ids.fieldIds().containsKey(column)) {
                throw new ConversionException("번호 대장에 칸이 없다");
            }
        }
        List<Json> dictionaries = new ArrayList<>();
        List<Json> common = new ArrayList<>();
        List<Json> categoryFields = new ArrayList<>();
        Set<String> categoriesUsed = new LinkedHashSet<>();
        for (int i = 0; i < mapping.fields().size(); i++) {
            MappingDocument.FieldMapping field = mapping.fields().get(i);
            if (!"promote".equals(field.disposition())) {
                continue;
            }
            MappingContent.Attribute target = eventClass.attribute(field.targetPath().orElse(""), field.flatName())
                    .orElseThrow(() -> new ConversionException("카탈로그에 없는 대상"));
            target.category().ifPresent(categoriesUsed::add);
            JsonObject entry = entry(field, target, moduleKey + "_f" + i, logTypeId, dictionaries);
            (target.category().isPresent() ? categoryFields : common).add(entry);
        }
        String category = MappingValidator.category(eventClass, categoriesUsed)
                .orElseThrow(() -> new ConversionException("카테고리를 하나로 정할 수 없다"));
        JsonObject mappingDoc = JsonObject.builder()
                .put("module", moduleKey)
                .put("parser", parserId)
                .put("category", category)
                .put("ocsf", ocsf(mapping, moduleKey, dictionaries))
                .put("common", new JsonArray(common))
                .put("category_fields", new JsonArray(categoryFields))
                .build();
        return JsonObject.builder()
                .put("parser", parser(parserId, version, logId, mapping))
                .put("log_schema", logSchema(moduleKey, logId, columns, moduleColumn(mapping)))
                .put("mappings", new JsonArray(List.of(mappingDoc)))
                .put("dictionaries", new JsonArray(dictionaries))
                .put("field_ids", fieldIds(moduleKey, ids, columns))
                .put("module_ids", JsonObject.builder().put("modules", new JsonArray(List.of(JsonObject.builder()
                        .put("module_id", ids.moduleId()).put("module", moduleKey).put("source_log_id", logId)
                        .build()))).build())
                .build();
    }

    /** 매핑 한 줄(D3 entryJSON). const·sum은 근거(reason)가 있어야 컴파일된다. */
    private static JsonObject entry(MappingDocument.FieldMapping field, MappingContent.Attribute target,
            String tableName, String logTypeId, List<Json> dictionaries) {
        JsonObject.Builder out = JsonObject.builder().put("target", target.flatName()).put("transform", field.transform());
        List<Json> from = new ArrayList<>();
        field.from().forEach(name -> from.add(Json.of(name)));
        switch (field.transform()) {
            case "const" -> out.put("value", field.constValue().flatMap(MappingDocument::scalar).orElse(""))
                    .put("reason", "관리자가 로그 유형 " + logTypeId + "에 정한 고정값");
            case "sum" -> out.put("from", new JsonArray(from)).put("reason", "관리자가 로그 유형 " + logTypeId + "에서 합쳤다");
            case "time" -> {
                out.put("from", new JsonArray(from)).put("format", field.timeFormat().orElse(""));
                field.timezone().ifPresent(tz -> out.put("timezone", tz));
            }
            case "dict" -> {
                String table = field.dictTable().orElse(tableName);
                if (field.dictTable().isEmpty()) {
                    dictionaries.add(dictionary(target.flatName(), table, field.dictValues().orElse(Map.of())));
                }
                out.put("from", new JsonArray(from)).put("table", table).put("on_unknown", "keep_raw");
            }
            default -> out.put("from", new JsonArray(from));
        }
        return out.build();
    }

    /** ocsf 블록. activity field 방식은 원본 값 → activity_id 사전 표다(D3 readClassSource {from, table}). */
    private static JsonObject ocsf(MappingDocument mapping, String moduleKey, List<Json> dictionaries) {
        JsonObject.Builder out = JsonObject.builder().put("class_uid", mapping.classUid());
        MappingDocument.Activity activity = mapping.activity();
        if ("const".equals(activity.mode())) {
            out.put("activity_id", activity.activityId().orElse(0L));
        } else {
            String table = moduleKey + "_activity";
            Map<String, String> values = new LinkedHashMap<>();
            activity.values().forEach((key, id) -> values.put(key, Long.toString(id)));
            dictionaries.add(dictionary("activity_id", table, values));
            out.put("activity_id", JsonObject.builder().put("from", activity.from().orElse("")).put("table", table)
                    .build());
        }
        return out.build();
    }

    private static Json dictionary(String targetField, String table, Map<String, String> values) {
        JsonObject.Builder entries = JsonObject.builder();
        values.forEach(entries::put);
        JsonObject body = JsonObject.builder()
                .put("source", "사용자 등록 매핑(화면)")
                .put("key_type", "string")
                .put("case_insensitive", false)
                .put("values", entries.build())
                .build();
        return JsonObject.builder().put("target_field", targetField)
                .put("tables", JsonObject.builder().put(table, body).build()).build();
    }

    /** 파서 정의 하나(D3 parserJSON). 장비 유형은 비운다 — 장비가 로그 유형을 직접 고른다(IC-R6). */
    private static JsonObject parser(String parserId, int version, String logId, MappingDocument mapping)
            throws ConversionException {
        Optional<MappingDocument.Selection> selection = mapping.selection();
        Optional<String> formatOf = selection.flatMap(MappingDocument.Selection::formatOf);
        JsonObject.Builder select = JsonObject.builder().put("device_types", new JsonArray(List.of()))
                .put("format_version", "v" + version);
        if (formatOf.isPresent()) {
            // 주인의 형식을 그대로 쓴다 — 형식 칸을 적으면 ingest 컴파일이 거절한다(ingest-config.yaml LogTypeBundle).
            // 종류 칸 값이 없으면 받는 쪽이다: body에 module_id_source const:<logId> 하나만 적는다(D9 parserdef의 같은 규칙).
            JsonObject.Builder out = JsonObject.builder()
                    .put("id", parserId)
                    .put("version", version)
                    .put("select", select.build())
                    .put("format_of", formatOf.get());
            if (selection.flatMap(MappingDocument.Selection::kindValue).isEmpty()) {
                out.put("body", JsonObject.builder().put("module_id_source", "const:" + logId).build());
            }
            return out.put("default_timezone", "UTC").build();
        }
        List<MappingDocument.ShapeCondition> when = selection.map(MappingDocument.Selection::when).orElse(List.of());
        if (!when.isEmpty()) {
            List<Json> checks = new ArrayList<>();
            for (MappingDocument.ShapeCondition condition : when) {
                checks.add(condition.within() == 0
                        ? JsonObject.builder().put("starts_with", condition.bytes()).build()
                        : JsonObject.builder().put("contains", condition.bytes()).put("within", condition.within()).build());
            }
            select.put("shape", JsonObject.builder().put("when", new JsonArray(checks)).build());
        }
        MappingDocument.FormatOptions o = mapping.options();
        JsonObject.Builder body = JsonObject.builder();
        switch (mapping.format()) {
            case "csv" -> body.put("kind", "delimited")
                    .put("delimiter", o.csvDelimiter().orElse(","))
                    .put("quote", "double".equals(o.csvQuote()) ? "\"" : "none")
                    .put("min_fields", 1);
            case "kv" -> body.put("kind", "kv")
                    .put("pair_delimiter", o.kvPairSeparator().orElse(" "))
                    .put("kv_separator", o.kvValueSeparator().orElse("="))
                    .put("quote", o.kvQuote() ? "\"'" : "none")
                    .put("escape", o.kvQuote() ? "backslash" : "none")
                    .put("min_fields", 1);
            case "json" -> body.put("kind", "json")
                    .put("arrays", o.jsonArrays())
                    .put("max_depth", o.jsonMaxDepth())
                    .put("min_fields", 1);
            case "cef" -> body.put("kind", "cef")
                    .put("header_columns", strings(SourceColumns.CEF_HEADER))
                    .put("header_delimiter", "|")
                    .put("min_fields", SourceColumns.CEF_HEADER.size());
            case "leef" -> body.put("kind", "leef")
                    .put("header_columns", strings(SourceColumns.LEEF_HEADER))
                    .put("header_optional_columns", strings(List.of("leef.delimiter")))
                    .put("header_delimiter", "|")
                    .put("pair_delimiter_source", "header:leef.delimiter")
                    .put("pair_delimiter", "\t")
                    .put("kv_separator", "=")
                    .put("min_fields", SourceColumns.LEEF_HEADER.size() - 1);
            default -> throw new ConversionException("본문 형식을 정하지 않았다");
        }
        body.put("duplicate_key", o.duplicateKey()).put("module_id_source",
                selection.flatMap(MappingDocument.Selection::kindField).orElse("const:" + logId));
        String envelope = o.envelope();
        String framing = switch (envelope) {
            case "none" -> "none";
            case "syslog_rfc3164" -> "syslog_rfc3164";
            case "syslog_rfc5424" -> "syslog_rfc5424";
            default -> "syslog";
        };
        return JsonObject.builder()
                .put("id", parserId)
                .put("version", version)
                .put("select", select.build())
                .put("framing", JsonObject.builder().put("kind", framing)
                        .put("required", envelope.startsWith("syslog_")).build())
                .put("body", body.build())
                .put("limits", JsonObject.builder().put("max_line_bytes", MAX_LINE_BYTES)
                        .put("max_fields", MAX_FIELDS).put("max_field_bytes", MAX_FIELD_BYTES).build())
                .put("default_timezone", "UTC")
                .build();
    }

    /**
     * 종류 칸이 칸 번호(column:N)면 그 번호. 형식을 빌리면 기본 제공 주인의 번호, 자기 형식이면 {@code kind_field}. 아니면 -1.
     * 사용자 주인의 번호는 여기서 모른다 — 그 주인의 묶음이 표시를 가진다.
     */
    private static int moduleColumn(MappingDocument mapping) {
        Optional<MappingDocument.Selection> selection = mapping.selection();
        Optional<String> owner = selection.flatMap(MappingDocument.Selection::formatOf);
        if (owner.isPresent()) {
            return dev.clipsplatform.data.schema.Parsers.PARSERS.stream().filter(p -> p.id().equals(owner.get()))
                    .filter(p -> p.moduleSource() == dev.clipsplatform.data.schema.Parsers.ModuleSource.COLUMN)
                    .mapToInt(dev.clipsplatform.data.schema.Parsers.Parser::moduleColumn).findFirst().orElse(-1);
        }
        return selection.flatMap(MappingDocument.Selection::kindField).filter(f -> f.startsWith("column:"))
                .map(f -> Integer.parseInt(f.substring("column:".length()))).orElse(-1);
    }

    /**
     * 원천 칸(log-schema.json 모양). 값 변환은 매핑이 대상 타입으로 하므로 칸은 모두 글자다. 종류 칸 자리에는 원천과 같은 표시
     * {@code searchIndex: module}을 단다 — ingest가 module_id_source column:N 칸이 로그 종류 칸인지 이것으로 본다(D9 mapcompile).
     */
    private static JsonObject logSchema(String moduleKey, String logTypeId, List<String> columns, int moduleColumn) {
        List<Json> fields = new ArrayList<>();
        for (int i = 0; i < columns.size(); i++) {
            JsonObject.Builder field = JsonObject.builder().put("section", "body").put("fieldName", columns.get(i))
                    .put("type", "string");
            if (i == moduleColumn) {
                field.put("searchIndex", "module");
            }
            fields.add(field.build());
        }
        return JsonObject.builder().put(moduleKey, JsonObject.builder().put("logId", logTypeId)
                .put("fields", new JsonArray(fields)).build()).build();
    }

    private static JsonObject fieldIds(String moduleKey, Ids ids, List<String> columns) {
        List<Json> entries = new ArrayList<>();
        String layer = "device:" + moduleKey;
        for (String column : columns) {
            long[] pair = ids.fieldIds().get(column);
            entries.add(JsonObject.builder().put("field_id", pair[0]).put("key", moduleKey + "." + column)
                    .put("layer", layer).put("type", "string").build());
            entries.add(JsonObject.builder().put("field_id", pair[1]).put("key", moduleKey + ".raw." + column)
                    .put("layer", layer).put("type", "string").build());
        }
        return JsonObject.builder()
                .put("module_device_blocks", JsonObject.builder().put(moduleKey, ids.blockBase()).build())
                .put("entries", new JsonArray(entries))
                .build();
    }

    private static JsonArray strings(List<String> values) {
        List<Json> out = new ArrayList<>();
        values.forEach(v -> out.add(Json.of(v)));
        return new JsonArray(out);
    }

    /** 대장이 칸을 아직 모르면 새 번호가 필요한 칸들. */
    public static List<String> missingColumns(MappingDocument mapping, Map<String, long[]> known) {
        List<String> out = new ArrayList<>();
        for (String column : SourceColumns.of(mapping)) {
            if (!known.containsKey(column)) {
                out.add(column);
            }
        }
        return out;
    }
}
