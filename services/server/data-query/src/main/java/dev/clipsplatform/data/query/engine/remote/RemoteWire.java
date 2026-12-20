package dev.clipsplatform.data.query.engine.remote;

// 원격 QueryEngine 프로토콜(spec/openapi/remote-query.yaml)의 값 표기를 한 곳에 둔다.
// 어댑터(이 패키지의 RemoteQueryEngine)와 저장소 프로세스(services/store-lucene)가 **같은 코드**로
// 쓰고 읽게 해서 두 끝의 표기가 갈라지지 않게 한다. 저장소 이름(lucene)은 여기 없다(ADR-0009).

import dev.clipsplatform.data.query.Capabilities;
import dev.clipsplatform.data.query.ColumnRole;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.FieldUse;
import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.ir.IpAddress;
import dev.clipsplatform.data.query.ir.Source;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.data.query.json.JsonWriter;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * 원격 QueryEngine 프로토콜 v0의 상수와 값 변환. 상태가 없고 스레드 안전하다.
 *
 * <p>값 인코딩은 remote-query.yaml info.description "값의 인코딩"을 따른다: timestamp는 epoch 마이크로초
 * 정수, ip는 텍스트, double의 NaN·무한대는 문자열, raw는 base64.
 */
public final class RemoteWire {

    /**
     * 이 구현이 말하는 프로토콜 버전. 메이저가 다르면 어댑터는 그 저장소를 쓰지 않는다. 0.1 = S3 추가(타입 재선언,
     * {@code unsupported_field_uses}). 마이너는 정보용이다(remote-query.yaml "타입 재선언").
     */
    public static final String PROTOCOL_VERSION = "0.1";

    public static final String PATH_SEARCH = "/internal/query/search";
    public static final String PATH_AGGREGATE = "/internal/query/aggregate";
    public static final String PATH_COUNT = "/internal/query/count";
    public static final String PATH_ENGINE = "/internal/query/engine";

    public static final String HEADER_REQUEST_ID = "X-Request-Id";

    /** 어댑터가 이해하는 검색 스트림 확장 (remote-query.yaml {@code QueryStreamFeatures}, S3). */
    public static final String HEADER_STREAM_FEATURES = "X-Query-Stream-Features";

    /** {@code types} 줄로 같은 필드를 다른 타입으로 다시 선언해도 된다(R.1~R.7). */
    public static final String FEATURE_RETYPE = "retype";

    /** {@code QueryStreamFeatures.maxLength}. 넘으면 헤더가 없는 것으로 본다. */
    public static final int STREAM_FEATURES_MAX_LENGTH = 256;

    /** {@code unsupported_field_uses.maxProperties}. */
    public static final int MAX_FIELD_USE_ENTRIES = 4096;

    /** remote-query.yaml {@code RequestIdRequired.maxLength}. */
    public static final int REQUEST_ID_MAX_LENGTH = 128;

    /** S.7: 스트림 줄 하나의 상한(UTF-8, 줄바꿈 제외). */
    public static final int MAX_LINE_BYTES = 1 << 20;

    /** {@code RemoteSearchRequest}: 요청 본문 상한. */
    public static final int MAX_REQUEST_BYTES = 1 << 20;

    /** remote-query.yaml {@code ExecutionContext.timeout_ms.maximum}. */
    public static final long MAX_TIMEOUT_MS = 3_600_000L;

    /** {@code ExecutionContext.site_ids.maxItems}. */
    public static final int MAX_SITE_IDS = 10_000;

    /** {@code SearchEnd.warnings.maxItems}·{@code items.maxLength}. */
    public static final int MAX_WARNINGS = 100;
    public static final int MAX_WARNING_LENGTH = 1024;

    /** {@code LimitKind}. {@code limit-exceeded}에 반드시 붙이는 확장 멤버 값. */
    public static final String LIMIT_TIMEOUT = "timeout";
    public static final String LIMIT_MAX_SCANNED_ROWS = "max_scanned_rows";
    public static final String LIMIT_MAX_BYTES = "max_bytes";
    public static final String LIMIT_MAX_ROWS = "max_rows";

    private static final String NAN = "NaN";
    private static final String POSITIVE_INFINITY = "Infinity";
    private static final String NEGATIVE_INFINITY = "-Infinity";

    private static final long MICROS_PER_SECOND = 1_000_000L;
    private static final long NANOS_PER_MICRO = 1_000L;

    private RemoteWire() {
    }

    // --- 타입 이름 (common.yaml FieldType) ---------------------------------

    /** {@code FieldValueType} → 프로토콜의 타입 이름. */
    public static String typeName(FieldValueType type) {
        return switch (type) {
            case STRING -> "string";
            case INT32 -> "int32";
            case INT64 -> "int64";
            case DOUBLE -> "double";
            case BOOL -> "bool";
            case IP -> "ip";
            case COUNTRY -> "country";
            case TIMESTAMP -> "timestamp";
            case STRING_LIST -> "string[]";
            case INT64_LIST -> "int64[]";
        };
    }

    /** 프로토콜의 타입 이름 → {@code FieldValueType}. 모르는 이름이면 빈 값. */
    public static Optional<FieldValueType> parseType(String name) {
        for (FieldValueType type : FieldValueType.values()) {
            if (typeName(type).equals(name)) {
                return Optional.of(type);
            }
        }
        return Optional.empty();
    }

    // --- 시각 ---------------------------------------------------------------

    /** epoch 마이크로초 → RFC 3339 UTC. 프로세스 안 엔진이 집계 표에 담는 표기와 같다(InMemoryQueryEngine). */
    public static String timestampText(long micros) {
        return Instant.ofEpochSecond(Math.floorDiv(micros, MICROS_PER_SECOND),
                Math.floorMod(micros, MICROS_PER_SECOND) * NANOS_PER_MICRO).toString();
    }

    /** {@link Instant} → epoch 마이크로초. 데이터 경로 내부 규약(common.yaml §3). */
    public static long toMicros(Instant instant) {
        return instant.getEpochSecond() * MICROS_PER_SECOND + instant.getNano() / NANOS_PER_MICRO;
    }

    // --- double --------------------------------------------------------------

    /** double 하나를 쓴다. NaN·무한대는 JSON 수로 쓸 수 없어 문자열로 쓴다. */
    public static void writeDouble(JsonWriter writer, double value) {
        if (Double.isNaN(value)) {
            writer.writeString(NAN);
        } else if (value == Double.POSITIVE_INFINITY) {
            writer.writeString(POSITIVE_INFINITY);
        } else if (value == Double.NEGATIVE_INFINITY) {
            writer.writeString(NEGATIVE_INFINITY);
        } else {
            writer.writeNumber(value);
        }
    }

    /**
     * double 하나를 읽는다.
     *
     * @throws IllegalArgumentException 수도 아니고 정해진 문자열도 아니다
     */
    public static double readDouble(Json value) {
        if (value instanceof JsonNumber number) {
            return number.integral() ? (double) number.longValue() : number.doubleValue();
        }
        if (value instanceof JsonString text) {
            return switch (text.value()) {
                case NAN -> Double.NaN;
                case POSITIVE_INFINITY -> Double.POSITIVE_INFINITY;
                case NEGATIVE_INFINITY -> Double.NEGATIVE_INFINITY;
                default -> throw new IllegalArgumentException("double 값이 아니다");
            };
        }
        throw new IllegalArgumentException("double 값이 아니다: " + value.typeName());
    }

    /**
     * 정수 하나를 읽는다. double로 읽지 않는다(2^53 넘는 값이 손실되므로).
     *
     * @throws IllegalArgumentException 정수가 아니다
     */
    public static long readLong(Json value) {
        if (value instanceof JsonNumber number && number.integral()) {
            return number.longValue();
        }
        throw new IllegalArgumentException("정수가 아니다: " + value.typeName());
    }

    // --- 스트림 확장 협상 -------------------------------------------------------

    /**
     * 헤더 값에 그 토큰이 있는가. 쉼표 구분, 토큰 앞뒤 공백 허용, 대소문자 구분. 값이 없거나 상한을 넘으면 없는 것으로
     * 본다(remote-query.yaml {@code QueryStreamFeatures}: 잘못된 값은 헤더가 없는 것과 같다).
     */
    public static boolean hasStreamFeature(String headerValue, String token) {
        if (headerValue == null || headerValue.length() > STREAM_FEATURES_MAX_LENGTH) {
            return false;
        }
        for (String part : headerValue.split(",", -1)) {
            if (part.strip().equals(token)) {
                return true;
            }
        }
        return false;
    }

    // --- 실행 컨텍스트 ------------------------------------------------------

    /** {@code ExecutionContext} → 요청 본문의 {@code context}. {@code requestId}는 헤더로 간다. */
    public static JsonObject writeContext(ExecutionContext ctx) {
        List<Json> sites = new ArrayList<>(ctx.siteIds().size());
        for (int site : ctx.siteIds().stream().sorted().toList()) {
            sites.add(Json.of(site));
        }
        return JsonObject.builder()
                .put("tenant_id", ctx.tenantId())
                .put("site_ids", new JsonArray(sites))
                .put("max_rows", ctx.maxRows())
                .put("max_scanned_rows", ctx.maxScannedRows())
                .put("max_bytes", ctx.maxBytes())
                .put("timeout_ms", timeoutMillis(ctx.timeout()))
                .build();
    }

    /**
     * 요청 본문의 {@code context}를 읽는다. <b>모든 항목이 필수다.</b> 빠진 항목을 기본값으로 채우지 않는다
     * (remote-query.yaml "보안": 빠진 {@code tenant_id}를 0으로 채우면 테넌트 격리가 조용히 깨진다).
     *
     * @param requestId 헤더 {@code X-Request-Id}의 값
     * @throws QueryException {@code common.bad-request}: 빠졌거나 범위를 벗어났거나 모르는 항목이 있다
     */
    public static ExecutionContext readContext(Json json, String requestId) throws QueryException {
        if (!(json instanceof JsonObject context)) {
            throw badRequest("context가 객체가 아니다");
        }
        Set<String> known = Set.of("tenant_id", "site_ids", "max_rows", "max_scanned_rows", "max_bytes",
                "timeout_ms");
        for (String name : context.names()) {
            if (!known.contains(name)) {
                throw badRequest("context에 모르는 항목이 있다");
            }
        }
        long tenant = requiredLong(context, "tenant_id", 0, Integer.MAX_VALUE);
        Json sitesJson = context.find("site_ids").orElseThrow(() -> badRequest("context.site_ids가 없다"));
        if (!(sitesJson instanceof JsonArray sites) || sites.size() > MAX_SITE_IDS) {
            throw badRequest("context.site_ids는 " + MAX_SITE_IDS + "개 이하의 배열이다");
        }
        Set<Integer> siteIds = new HashSet<>();
        for (Json site : sites.items()) {
            long value = boundedLong(site, "site_ids", 0, Integer.MAX_VALUE);
            if (!siteIds.add((int) value)) {
                throw badRequest("context.site_ids에 같은 값이 두 번 있다");
            }
        }
        long maxRows = requiredLong(context, "max_rows", 1, Long.MAX_VALUE);
        long maxScanned = requiredLong(context, "max_scanned_rows", 0, Long.MAX_VALUE);
        long maxBytes = requiredLong(context, "max_bytes", 0, Long.MAX_VALUE);
        long timeoutMs = requiredLong(context, "timeout_ms", 1, MAX_TIMEOUT_MS);
        return new ExecutionContext((int) tenant, siteIds, maxRows, maxScanned, maxBytes,
                Duration.ofMillis(timeoutMs), requestId);
    }

    /** 프로토콜의 {@code timeout_ms} 범위(1 ~ 1시간)로 맞춘다. 0ms 상한은 보낼 수 없으므로 1ms로 올린다. */
    static long timeoutMillis(Duration timeout) {
        long millis = Math.max(1L, timeout.toMillis());
        return Math.min(MAX_TIMEOUT_MS, millis);
    }

    // --- capability ----------------------------------------------------------

    /** {@code Capabilities} → {@code RemoteCapabilities}. 집합은 정렬해 써서 응답이 안정되게 한다. */
    public static JsonObject writeCapabilities(Capabilities capabilities) {
        return JsonObject.builder()
                .put("filter_ops", stringArray(capabilities.filterOps()))
                .put("aggregation_kinds", stringArray(capabilities.aggregationKinds()))
                .put("metric_ops", stringArray(capabilities.metricOps()))
                .put("intervals", stringArray(capabilities.intervals()))
                .put("max_group_by_fields", capabilities.maxGroupByFields())
                .put("max_sort_keys", capabilities.maxSortKeys())
                .put("exact_distinct_count", capabilities.exactDistinctCount())
                .put("case_sensitive_match", capabilities.caseSensitiveMatch())
                .put("reports_scanned_rows", capabilities.reportsScannedRows())
                .put("has_rollups", capabilities.hasRollups())
                .put("stores_raw", capabilities.storesRaw())
                .put("cursor_paging", capabilities.cursorPaging())
                .put("unsupported_field_uses", fieldUses(capabilities.unsupportedFieldUses()))
                .put("sources", stringArray(capabilities.sources()))
                .build();
    }

    /** 필드 이름·쓰임을 정렬해 써서 응답이 안정되게 한다. */
    private static JsonObject fieldUses(java.util.Map<String, Set<String>> uses) {
        JsonObject.Builder out = JsonObject.builder();
        for (String field : uses.keySet().stream().sorted().toList()) {
            out.put(field, stringArray(uses.get(field)));
        }
        return out.build();
    }

    /**
     * {@code RemoteCapabilities}를 읽는다. <b>없거나 모양이 다른 항목은 "못 한다"(빈 집합·false·0)로 읽는다</b> —
     * 옛 저장소가 새 기능을 한다고 오인하지 않게 한다(remote-query.yaml {@code RemoteCapabilities}).
     */
    public static Capabilities readCapabilities(Json json) {
        JsonObject object = json instanceof JsonObject value ? value : JsonObject.builder().build();
        return new Capabilities(
                stringSet(object, "filter_ops"),
                stringSet(object, "aggregation_kinds"),
                stringSet(object, "metric_ops"),
                stringSet(object, "intervals"),
                (int) nonNegativeInt(object, "max_group_by_fields"),
                (int) nonNegativeInt(object, "max_sort_keys"),
                flag(object, "exact_distinct_count"),
                flag(object, "case_sensitive_match"),
                flag(object, "reports_scanned_rows"),
                flag(object, "has_rollups"),
                flag(object, "stores_raw"),
                flag(object, "cursor_paging"),
                readFieldUses(object),
                readSources(object));
    }

    /**
     * {@code sources}를 읽는다(S8, remote-query.yaml {@code RemoteCapabilities.sources}). <b>없으면 레코드만</b>이다 —
     * 레코드는 모든 저장소가 읽어 왔으므로 "아무것도 못 한다"로 읽으면 옛 저장소의 모든 질의가 막힌다. 반대로
     * {@code attacks}는 적혀 있을 때만 한다고 본다. 모르는 원천 값은 버리고, {@code records}는 늘 넣는다.
     */
    private static Set<String> readSources(JsonObject object) {
        Set<String> out = new LinkedHashSet<>(Capabilities.RECORDS_ONLY);
        if (object.find("sources").orElse(null) instanceof JsonArray array) {
            for (Json item : array.items()) {
                if (item instanceof JsonString text) {
                    Source.fromWireName(text.value()).ifPresent(source -> out.add(source.wireName()));
                }
            }
        }
        return out;
    }

    /**
     * {@code unsupported_field_uses}를 읽는다. <b>제약 목록이라 없으면 빈 맵</b>이다(= 필드별 제약을 알리지 않음,
     * query-engine.md §5.9) — 다른 항목과 달리 "없으면 못 한다"로 읽지 않는다. 모르는 쓰임 값은 버리고, 모양이 다른
     * 항목과 상한(4096 필드)을 넘는 부분은 무시한다. 무시해도 실행 시점 거절(§5.7)이 남으므로 더 나빠지지 않는다.
     */
    private static java.util.Map<String, Set<String>> readFieldUses(JsonObject object) {
        Optional<Json> value = object.find("unsupported_field_uses");
        if (value.isEmpty() || !(value.get() instanceof JsonObject uses)) {
            return java.util.Map.of();
        }
        Set<String> known = new HashSet<>();
        for (FieldUse use : FieldUse.values()) {
            known.add(use.irName());
        }
        java.util.Map<String, Set<String>> out = new java.util.HashMap<>();
        for (java.util.Map.Entry<String, Json> entry : uses.members().entrySet()) {
            if (out.size() >= MAX_FIELD_USE_ENTRIES) {
                break;
            }
            if (!(entry.getValue() instanceof JsonArray array)) {
                continue;
            }
            Set<String> denied = new LinkedHashSet<>();
            for (Json item : array.items()) {
                if (item instanceof JsonString text && known.contains(text.value())) {
                    denied.add(text.value());
                }
            }
            if (!denied.isEmpty()) {
                out.put(entry.getKey(), denied);
            }
        }
        return out;
    }

    /** 아무것도 못 하는 capability. 한 번도 응답을 받지 못한 어댑터가 쓴다(추측해서 채우지 않는다). */
    public static Capabilities noCapabilities() {
        return new Capabilities(Set.of(), Set.of(), Set.of(), Set.of(), 0, 0,
                false, false, false, false, false, false);
    }

    // --- 집계 표 ------------------------------------------------------------

    /** {@code ColumnRole} → 프로토콜의 {@code role}. */
    public static String roleName(ColumnRole role) {
        return switch (role) {
            case BUCKET -> "bucket";
            case DIMENSION -> "dimension";
            case METRIC -> "metric";
        };
    }

    /** 프로토콜의 {@code role} → {@code ColumnRole}. */
    public static Optional<ColumnRole> parseRole(String name) {
        for (ColumnRole role : ColumnRole.values()) {
            if (roleName(role).equals(name)) {
                return Optional.of(role);
            }
        }
        return Optional.empty();
    }

    /**
     * 집계 표의 칸 하나를 쓴다. 프로세스 안 엔진의 표기(timestamp는 RFC 3339 문자열, ip는 텍스트)를
     * 프로토콜 표기(timestamp는 epoch 마이크로초 정수)로 바꾼다.
     *
     * @param value 엔진이 담은 스칼라 또는 null
     * @throws IllegalArgumentException 타입과 값이 맞지 않는다
     */
    public static void writeCell(JsonWriter writer, FieldValueType type, Object value) {
        if (value == null) {
            writer.writeNull();
            return;
        }
        switch (type) {
            case TIMESTAMP -> writer.writeNumber(value instanceof Number number
                    ? number.longValue() : toMicros(Instant.parse(value.toString())));
            case DOUBLE -> writeDouble(writer, ((Number) value).doubleValue());
            case INT32, INT64 -> writer.writeNumber(((Number) value).longValue());
            case BOOL -> writer.writeBool((Boolean) value);
            case STRING, COUNTRY, IP -> writer.writeString(value.toString());
            case STRING_LIST, INT64_LIST -> throw new IllegalArgumentException("집계 표에 목록 값은 담지 않는다");
        }
    }

    /**
     * 집계 표의 칸 하나를 읽어 프로세스 안 엔진과 같은 표기로 돌린다(timestamp → RFC 3339 문자열,
     * 정수 → {@link Long}, double → {@link Double}). 위 계층(app-visibility-search)이 엔진을 가리지 않고
     * 같은 코드로 응답을 쓰게 하기 위해서다.
     *
     * @throws IllegalArgumentException 타입과 값이 맞지 않는다
     */
    public static Object readCell(FieldValueType type, Json value) {
        if (value instanceof JsonNull) {
            return null;
        }
        return switch (type) {
            case TIMESTAMP -> timestampText(readLong(value));
            case INT32, INT64 -> readLong(value);
            case DOUBLE -> readDouble(value);
            case BOOL -> {
                if (value instanceof JsonBool flag) {
                    yield flag.value();
                }
                throw new IllegalArgumentException("bool 값이 아니다");
            }
            case STRING, COUNTRY -> stringValue(value);
            case IP -> IpAddress.parse(stringValue(value)).text();
            case STRING_LIST, INT64_LIST -> throw new IllegalArgumentException("집계 표에 목록 값은 오지 않는다");
        };
    }

    // --- 오류 ---------------------------------------------------------------

    /** 문제 유형 → HTTP 상태 (common.yaml §1 등록부). 모르는 유형은 500. */
    public static int status(String problemType) {
        return switch (problemType) {
            case ProblemTypes.BAD_REQUEST, ProblemTypes.DSL_PARSE_ERROR, ProblemTypes.TIME_RANGE_REQUIRED,
                    ProblemTypes.INVALID_TIME_RANGE, ProblemTypes.UNKNOWN_FIELD,
                    ProblemTypes.FIELD_TYPE_MISMATCH, ProblemTypes.LITERAL_TYPE_MISMATCH,
                    ProblemTypes.UNKNOWN_SORT_KEY, ProblemTypes.QUERY_TOO_COMPLEX,
                    ProblemTypes.INVALID_CURSOR, ProblemTypes.INVALID_PATTERN -> 400;
            case ProblemTypes.NOT_FOUND -> 404;
            case ProblemTypes.LIMIT_EXCEEDED, ProblemTypes.UNSUPPORTED_CAPABILITY -> 422;
            case ProblemTypes.ENGINE_UNAVAILABLE -> 503;
            default -> 500;
        };
    }

    /** 문제 유형의 짧은 제목. 같은 유형이면 같은 문장이다(common.yaml {@code Problem.title}). */
    public static String title(String problemType) {
        return switch (problemType) {
            case ProblemTypes.BAD_REQUEST -> "요청이 명세와 다르다";
            case ProblemTypes.LIMIT_EXCEEDED -> "실행 상한을 넘었다";
            case ProblemTypes.UNSUPPORTED_CAPABILITY -> "엔진이 지원하지 않는 기능이다";
            case ProblemTypes.ENGINE_UNAVAILABLE -> "엔진을 쓸 수 없다";
            case ProblemTypes.INVALID_CURSOR -> "커서를 쓸 수 없다";
            case ProblemTypes.NOT_FOUND -> "리소스가 없다";
            case ProblemTypes.INTERNAL_ERROR -> "서버 오류";
            default -> "질의를 실행할 수 없다";
        };
    }

    /**
     * {@code RemoteProblem}을 만든다.
     *
     * @param requestId 요청의 {@code X-Request-Id}. 요청에 없었으면 빈 문자열이고 그때는 넣지 않는다 — ID를 지어내지
     *     않는다(remote-query.yaml {@code RequestIdRequired})
     * @param limit {@code limit-exceeded}일 때의 {@code LimitKind}. 다른 유형이면 빈 값이어야 한다
     */
    public static JsonObject problem(String problemType, String detail, String requestId, Optional<String> limit) {
        JsonObject.Builder builder = JsonObject.builder()
                .put("type", problemType)
                .put("title", title(problemType))
                .put("status", status(problemType))
                .put("detail", detail);
        if (!requestId.isEmpty()) {
            builder.put("request_id", requestId);
        }
        limit.ifPresent(kind -> builder.put("limit", kind));
        return builder.build();
    }

    // --- 내부 도우미 ---------------------------------------------------------

    private static JsonArray stringArray(Set<String> values) {
        List<Json> items = new ArrayList<>(values.size());
        for (String value : values.stream().sorted().toList()) {
            items.add(Json.of(value));
        }
        return new JsonArray(items);
    }

    private static Set<String> stringSet(JsonObject object, String name) {
        Optional<Json> value = object.find(name);
        if (value.isEmpty() || !(value.get() instanceof JsonArray array)) {
            return Set.of();
        }
        Set<String> out = new LinkedHashSet<>();
        for (Json item : array.items()) {
            if (item instanceof JsonString text) {
                out.add(text.value());
            }
        }
        return out;
    }

    private static long nonNegativeInt(JsonObject object, String name) {
        Optional<Json> value = object.find(name);
        if (value.isPresent() && value.get() instanceof JsonNumber number && number.integral()
                && number.longValue() >= 0 && number.longValue() <= Integer.MAX_VALUE) {
            return number.longValue();
        }
        return 0;
    }

    private static boolean flag(JsonObject object, String name) {
        Optional<Json> value = object.find(name);
        return value.isPresent() && value.get() instanceof JsonBool bool && bool.value();
    }

    private static String stringValue(Json value) {
        if (value instanceof JsonString text) {
            return text.value();
        }
        throw new IllegalArgumentException("문자열이 아니다: " + value.typeName());
    }

    private static long requiredLong(JsonObject object, String name, long min, long max) throws QueryException {
        Json value = object.find(name).orElseThrow(() -> badRequest("context." + name + "가 없다"));
        return boundedLong(value, name, min, max);
    }

    private static long boundedLong(Json value, String name, long min, long max) throws QueryException {
        if (!(value instanceof JsonNumber number) || !number.integral()
                || number.longValue() < min || number.longValue() > max) {
            throw badRequest("context." + name + "는 " + min + " 이상 " + max + " 이하의 정수다");
        }
        return number.longValue();
    }

    private static QueryException badRequest(String message) {
        return new QueryException(ProblemTypes.BAD_REQUEST, message);
    }

    /** {@code storeTookMillis} 표기: 모르는 값은 비어 있다. */
    static OptionalLong optionalLong(Optional<Json> value) {
        if (value.isEmpty() || value.get() instanceof JsonNull) {
            return OptionalLong.empty();
        }
        return OptionalLong.of(readLong(value.get()));
    }
}
