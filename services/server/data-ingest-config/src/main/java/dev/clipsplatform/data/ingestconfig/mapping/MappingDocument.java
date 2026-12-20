package dev.clipsplatform.data.ingestconfig.mapping;

// 로그 유형 하나의 매핑 문서 (spec/openapi/log-onboarding.yaml MappingDocument). 화면이 편집하는 전송 모양이다.
// 엔진 형식(schema/ 파서 정의 + 매핑)으로는 BundleConverter가 바꾼다(ADR-0011 §9-1).
//
// 읽기(read)는 JSON 모양만 본다 — 400의 근거다. 뜻(카탈로그·변환 규칙)은 MappingValidator가 issues로 낸다: 초안은
// 오류가 있어도 저장한다(spec saveDraft).

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 매핑 문서. 불변이다. {@link #json()}은 읽은 문서를 명세의 칸만 남겨 다시 쓴 것이다(저장·응답에 쓴다).
 *
 * @param json 정리한 문서
 * @param format 본문 형식({@code csv}·{@code kv}·{@code json}·{@code cef}·{@code leef}·{@code unknown})
 * @param options 형식 선택 사항
 * @param conditions 식별 조건
 * @param source 출처
 * @param classUid OCSF class
 * @param activity activity 정하는 법
 * @param fields 필드 매핑(문서 순서)
 * @param unlistedFields {@code unmapped}·{@code drop}
 */
public record MappingDocument(JsonObject json, String ocsfVersion, String format, FormatOptions options,
        List<Condition> conditions, int priority, Source source, long classUid, Activity activity,
        List<FieldMapping> fields, String unlistedFields) {

    /** spec MappingDocument.fields.maxItems. */
    public static final int MAX_FIELDS = 512;
    /** spec IdentificationRule.conditions. */
    public static final int MAX_CONDITIONS = 16;

    static final Set<String> FORMATS = Set.of("cef", "leef", "json", "csv", "kv", "unknown");
    static final Set<String> ENVELOPES = Set.of("auto", "none", "syslog_rfc3164", "syslog_rfc5424");
    static final Set<String> CONDITION_KINDS = Set.of("listener", "sender_cidr", "header_equals", "field_equals",
            "field_exists", "raw_prefix");
    static final Set<String> DISPOSITIONS = Set.of("promote", "path_only", "unmapped", "drop");
    static final Set<String> TRANSFORMS = Set.of("copy", "const", "dict", "time", "sum");
    private static final Pattern FLAT_NAME = Pattern.compile("^[a-z][a-z0-9_.]{0,127}$");
    private static final Pattern DICT_TABLE = Pattern.compile("^[a-z][a-z0-9_]*$");

    public MappingDocument {
        conditions = List.copyOf(conditions);
        fields = List.copyOf(fields);
    }

    /** spec FormatOptions. 빈 값은 기본값을 쓴다. */
    public record FormatOptions(String envelope, Optional<String> csvDelimiter, boolean csvHasHeader,
            String csvQuote, Optional<String> kvPairSeparator, Optional<String> kvValueSeparator, boolean kvQuote,
            String duplicateKey, String jsonArrays, int jsonMaxDepth) {
    }

    /** spec IdentifyCondition. */
    public record Condition(String kind, Optional<String> field, Optional<String> value) {
    }

    /** spec SourceIdentity. */
    public record Source(String vendorName, String productName, Optional<String> logName,
            Optional<String> eventCodeFrom) {
    }

    /** spec ActivitySpec. {@code values}는 원본 값 → activity_id. */
    public record Activity(String mode, Optional<Long> activityId, Optional<String> from, Map<String, Long> values) {

        public Activity {
            values = Map.copyOf(values);
        }
    }

    /**
     * spec FieldMapping.
     *
     * @param dictValues 원본 값 → 결과 값(글자로 바꿔 둔다. 엔진 사전 값은 글자다)
     */
    public record FieldMapping(List<String> from, String disposition, Optional<String> targetPath,
            Optional<String> flatName, String transform, Optional<String> timeFormat, Optional<String> timezone,
            Optional<Map<String, String>> dictValues, Optional<String> dictTable, Optional<Json> constValue,
            String onUnknown) {

        public FieldMapping {
            from = List.copyOf(from);
            dictValues = dictValues.map(Map::copyOf);
        }

        /** 저장 이름이 생기는 처리(promote·path_only)인가. */
        public boolean storesUnderTarget() {
            return "promote".equals(disposition) || "path_only".equals(disposition);
        }
    }

    /** 모양이 명세와 다르다. 위치(JSON Pointer)와 이유를 담는다. */
    public static final class ShapeException extends Exception {
        private static final long serialVersionUID = 1L;
        private final transient List<Problem> problems;

        ShapeException(List<Problem> problems) {
            super("매핑 문서 모양이 명세와 다르다", null, false, false);
            this.problems = List.copyOf(problems);
        }

        public List<Problem> problems() {
            return problems;
        }
    }

    /** 위치 있는 이유. */
    public record Problem(String pointer, String reason) {
    }

    /**
     * 모양을 검사하며 읽는다.
     *
     * @param value 요청의 {@code mapping}
     * @param base 요청 본문 안의 위치(예 {@code /mapping})
     * @throws ShapeException 모양이 다르다(400)
     */
    public static MappingDocument read(Json value, String base) throws ShapeException {
        Reader r = new Reader(base);
        JsonObject doc = r.object(value, "");
        if (doc == null) {
            throw new ShapeException(r.problems);
        }
        r.closed(doc, "", Set.of("ocsf_version", "format", "format_options", "identification", "source",
                "event_class", "fields", "unlisted_fields"));
        String ocsfVersion = r.text(doc, "", "ocsf_version", 1, 32, true).orElse("");
        String format = r.oneOf(doc, "", "format", FORMATS, true).orElse("unknown");
        FormatOptions options = options(r, doc.find("format_options"));
        JsonObject identification = r.object(doc.find("identification").orElse(null), "/identification");
        List<Condition> conditions = new ArrayList<>();
        int priority = 0;
        if (identification != null) {
            r.closed(identification, "/identification", Set.of("conditions", "priority"));
            JsonArray list = r.array(identification.find("conditions").orElse(null), "/identification/conditions",
                    1, MAX_CONDITIONS);
            if (list != null) {
                for (int i = 0; i < list.size(); i++) {
                    String at = "/identification/conditions/" + i;
                    JsonObject c = r.object(list.get(i), at);
                    if (c == null) {
                        continue;
                    }
                    r.closed(c, at, Set.of("kind", "field", "value"));
                    conditions.add(new Condition(r.oneOf(c, at, "kind", CONDITION_KINDS, true).orElse("raw_prefix"),
                            r.text(c, at, "field", 0, 256, false), r.text(c, at, "value", 0, 256, false)));
                }
            }
            priority = (int) r.integer(identification, "/identification", "priority", 0, 1000, true).orElse(0L)
                    .longValue();
        }
        JsonObject sourceDoc = r.object(doc.find("source").orElse(null), "/source");
        Source source = new Source("", "", Optional.empty(), Optional.empty());
        if (sourceDoc != null) {
            r.closed(sourceDoc, "/source", Set.of("vendor_name", "product_name", "log_name", "event_code_from"));
            source = new Source(r.text(sourceDoc, "/source", "vendor_name", 1, 128, true).orElse(""),
                    r.text(sourceDoc, "/source", "product_name", 1, 128, true).orElse(""),
                    r.text(sourceDoc, "/source", "log_name", 0, 128, false),
                    r.text(sourceDoc, "/source", "event_code_from", 0, 256, false));
        }
        long classUid = 0;
        Activity activity = new Activity("const", Optional.of(0L), Optional.empty(), Map.of());
        JsonObject eventClass = r.object(doc.find("event_class").orElse(null), "/event_class");
        if (eventClass != null) {
            r.closed(eventClass, "/event_class", Set.of("class_uid", "activity"));
            classUid = r.integer(eventClass, "/event_class", "class_uid", 0, Integer.MAX_VALUE, true).orElse(0L);
            activity = activity(r, eventClass.find("activity").orElse(null));
        }
        List<FieldMapping> fields = new ArrayList<>();
        JsonArray fieldList = r.array(doc.find("fields").orElse(null), "/fields", 0, MAX_FIELDS);
        if (fieldList != null) {
            for (int i = 0; i < fieldList.size(); i++) {
                fieldMapping(r, fieldList.get(i), "/fields/" + i).ifPresent(fields::add);
            }
        }
        String unlisted = r.oneOf(doc, "", "unlisted_fields", Set.of("unmapped", "drop"), true).orElse("unmapped");
        if (!r.problems.isEmpty()) {
            throw new ShapeException(r.problems);
        }
        return new MappingDocument(doc, ocsfVersion, format, options, conditions, priority, source, classUid,
                activity, fields, unlisted);
    }

    private static FormatOptions options(Reader r, Optional<Json> value) {
        JsonObject o = value.filter(v -> !(v instanceof JsonNull)).map(v -> r.object(v, "/format_options"))
                .orElse(new JsonObject(Map.of()));
        if (o == null) {
            o = new JsonObject(Map.of());
        }
        String at = "/format_options";
        r.closed(o, at, Set.of("envelope", "csv_delimiter", "csv_has_header", "csv_quote", "kv_pair_separator",
                "kv_value_separator", "kv_quote", "duplicate_key", "json_arrays", "json_max_depth"));
        return new FormatOptions(r.oneOf(o, at, "envelope", ENVELOPES, false).orElse("auto"),
                r.text(o, at, "csv_delimiter", 1, 1, false), r.bool(o, at, "csv_has_header").orElse(false),
                r.oneOf(o, at, "csv_quote", Set.of("none", "double"), false).orElse("none"),
                r.text(o, at, "kv_pair_separator", 1, 1, false), r.text(o, at, "kv_value_separator", 1, 1, false),
                r.bool(o, at, "kv_quote").orElse(true),
                r.oneOf(o, at, "duplicate_key", Set.of("last", "first", "reject"), false).orElse("last"),
                r.oneOf(o, at, "json_arrays", Set.of("index", "skip"), false).orElse("index"),
                (int) r.integer(o, at, "json_max_depth", 1, 32, false).orElse(8L).longValue());
    }

    private static Activity activity(Reader r, Json value) {
        String at = "/event_class/activity";
        JsonObject a = r.object(value, at);
        if (a == null) {
            return new Activity("const", Optional.of(0L), Optional.empty(), Map.of());
        }
        r.closed(a, at, Set.of("mode", "activity_id", "from", "values"));
        String mode = r.oneOf(a, at, "mode", Set.of("const", "field"), true).orElse("const");
        Map<String, Long> values = new LinkedHashMap<>();
        a.find("values").filter(v -> !(v instanceof JsonNull)).ifPresent(v -> {
            if (!(v instanceof JsonObject map) || map.names().size() > 64) {
                r.problem(at + "/values", "64개 이하의 객체(원본 값 → 정수)여야 한다");
                return;
            }
            map.members().forEach((key, n) -> {
                if (n instanceof JsonNumber number && number.integral()) {
                    values.put(key, number.longValue());
                } else {
                    r.problem(at + "/values/" + escape(key), "정수여야 한다");
                }
            });
        });
        return new Activity(mode, r.integer(a, at, "activity_id", Integer.MIN_VALUE, Integer.MAX_VALUE, false),
                r.text(a, at, "from", 0, 256, false), values);
    }

    private static Optional<FieldMapping> fieldMapping(Reader r, Json value, String at) {
        JsonObject f = r.object(value, at);
        if (f == null) {
            return Optional.empty();
        }
        r.closed(f, at, Set.of("from", "disposition", "target_path", "flat_name", "transform", "time_format",
                "timezone", "dict_values", "dict_table", "const_value", "on_unknown"));
        List<String> from = new ArrayList<>();
        JsonArray list = r.array(f.find("from").orElse(null), at + "/from", 0, 8);
        if (list != null) {
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i) instanceof JsonString s && s.value().length() <= 256) {
                    from.add(s.value());
                } else {
                    r.problem(at + "/from/" + i, "256자 이하 문자열이어야 한다");
                }
            }
        }
        Optional<String> flat = r.text(f, at, "flat_name", 1, 128, false);
        flat.filter(name -> !FLAT_NAME.matcher(name).matches())
                .ifPresent(name -> r.problem(at + "/flat_name", "^[a-z][a-z0-9_.]{0,127}$ 꼴이어야 한다"));
        Optional<String> table = r.text(f, at, "dict_table", 1, 64, false);
        table.filter(name -> !DICT_TABLE.matcher(name).matches())
                .ifPresent(name -> r.problem(at + "/dict_table", "^[a-z][a-z0-9_]*$ 꼴이어야 한다"));
        Optional<Map<String, String>> dict = Optional.empty();
        Optional<Json> dictValue = f.find("dict_values").filter(v -> !(v instanceof JsonNull));
        if (dictValue.isPresent()) {
            if (!(dictValue.get() instanceof JsonObject map) || map.names().size() > 256) {
                r.problem(at + "/dict_values", "256개 이하의 객체여야 한다");
            } else {
                Map<String, String> out = new LinkedHashMap<>();
                map.members().forEach((key, v) -> scalar(v).ifPresentOrElse(text -> out.put(key, text),
                        () -> r.problem(at + "/dict_values/" + escape(key), "문자열·수·참거짓이어야 한다")));
                dict = Optional.of(out);
            }
        }
        Optional<Json> constant = f.find("const_value").filter(v -> !(v instanceof JsonNull));
        constant.filter(v -> scalar(v).isEmpty()).ifPresent(v -> r.problem(at + "/const_value", "스칼라여야 한다"));
        return Optional.of(new FieldMapping(from, r.oneOf(f, at, "disposition", DISPOSITIONS, true).orElse("unmapped"),
                r.text(f, at, "target_path", 1, 256, false), flat,
                r.oneOf(f, at, "transform", TRANSFORMS, true).orElse("copy"), r.text(f, at, "time_format", 1, 64, false),
                r.text(f, at, "timezone", 1, 64, false), dict, table, constant,
                r.oneOf(f, at, "on_unknown", Set.of("keep_raw", "empty"), false).orElse("keep_raw")));
    }

    /** 스칼라 값의 글자(엔진 사전·const 값은 글자다). */
    static Optional<String> scalar(Json value) {
        return switch (value) {
            case JsonString s -> Optional.of(s.value());
            case JsonNumber n -> Optional.of(n.integral() ? Long.toString(n.longValue()) : Double.toString(n.doubleValue()));
            case JsonBool b -> Optional.of(b.toJson());
            default -> Optional.empty();
        };
    }

    /** JSON Pointer 조각(RFC 6901: ~ → ~0, / → ~1). */
    static String escape(String key) {
        return key.replace("~", "~0").replace("/", "~1");
    }

    /** 모양 읽개. 어긋남을 모은다(요청 하나 안에서만 쓴다). */
    private static final class Reader {
        private final String base;
        private final List<Problem> problems = new ArrayList<>();

        Reader(String base) {
            this.base = base;
        }

        void problem(String at, String reason) {
            if (problems.size() < 100) {
                problems.add(new Problem(base + at, reason));
            }
        }

        JsonObject object(Json value, String at) {
            if (value instanceof JsonObject object) {
                return object;
            }
            problem(at, "객체여야 한다");
            return null;
        }

        JsonArray array(Json value, String at, int min, int max) {
            if (value instanceof JsonArray array && array.size() >= min && array.size() <= max) {
                return array;
            }
            problem(at, min + "~" + max + "개의 배열이어야 한다");
            return null;
        }

        void closed(JsonObject object, String at, Set<String> known) {
            for (String name : object.names()) {
                if (!known.contains(name)) {
                    problem(at + "/" + escape(name), "명세에 없는 칸이다");
                }
            }
        }

        Optional<String> text(JsonObject o, String at, String name, int min, int max, boolean required) {
            Optional<Json> v = o.find(name).filter(x -> !(x instanceof JsonNull));
            if (v.isEmpty()) {
                if (required) {
                    problem(at + "/" + name, "필수 칸이다");
                }
                return Optional.empty();
            }
            if (!(v.get() instanceof JsonString s) || s.value().length() < min || s.value().length() > max) {
                problem(at + "/" + name, min + "~" + max + "자 문자열이어야 한다");
                return Optional.empty();
            }
            return Optional.of(s.value());
        }

        Optional<String> oneOf(JsonObject o, String at, String name, Set<String> allowed, boolean required) {
            Optional<String> v = text(o, at, name, 1, 64, required);
            if (v.isPresent() && !allowed.contains(v.get())) {
                problem(at + "/" + name, "허용된 값이 아니다");
                return Optional.empty();
            }
            return v;
        }

        Optional<Long> integer(JsonObject o, String at, String name, long min, long max, boolean required) {
            Optional<Json> v = o.find(name).filter(x -> !(x instanceof JsonNull));
            if (v.isEmpty()) {
                if (required) {
                    problem(at + "/" + name, "필수 칸이다");
                }
                return Optional.empty();
            }
            if (!(v.get() instanceof JsonNumber n) || !n.integral() || n.longValue() < min || n.longValue() > max) {
                problem(at + "/" + name, min + "~" + max + "의 정수여야 한다");
                return Optional.empty();
            }
            return Optional.of(n.longValue());
        }

        Optional<Boolean> bool(JsonObject o, String at, String name) {
            Optional<Json> v = o.find(name).filter(x -> !(x instanceof JsonNull));
            if (v.isPresent() && !(v.get() instanceof JsonBool)) {
                problem(at + "/" + name, "true 또는 false여야 한다");
                return Optional.empty();
            }
            return v.map(x -> "true".equals(x.toJson()));
        }
    }

    /** 활성 activity 값(const면 그 값). 없으면 빈 값. */
    public OptionalInt constActivity() {
        return "const".equals(activity.mode()) && activity.activityId().isPresent()
                ? OptionalInt.of(activity.activityId().get().intValue()) : OptionalInt.empty();
    }
}
