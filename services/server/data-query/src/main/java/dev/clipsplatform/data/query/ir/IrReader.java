package dev.clipsplatform.data.query.ir;

// IR(JSON) → 모델. spec/ir/*.schema.json의 모양 규칙을 코드로 옮긴 것이다.
// 뜻에 관한 규칙(필드 존재, 타입 호환, 상한)은 QueryValidator가 본다. 여기는 모양만 본다.

import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.SafeText;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * IR JSON을 읽어 모델로 만든다. <b>읽히면 그 IR은 스키마를 통과한 것이다.</b>
 *
 * <p>스키마를 따로 해석하는 대신 이 파서가 스키마와 같은 제약을 건다. 이유: (1) 외부 JSON Schema
 * 라이브러리를 들이지 않는다, (2) 오류에 RFC 6901 JSON Pointer를 붙여야 한다
 * (spec/openapi/common.yaml {@code ProblemItem.pointer}), (3) 모르는 속성을 거절해야 한다
 * (루트 스키마가 {@code additionalProperties: false}이고, 이것이 질의에 {@code tenant_id}를 넣는 것을
 * 막는 장치다 — ADR-0002, spec/ir/README.md §1).
 *
 * <p>스키마와 이 파서가 어긋나면 {@code IrSchemaDriftTest}가 실패한다.
 *
 * <p>상태가 없고 스레드 안전하다.
 */
public final class IrReader {

    /** 오류 메시지에 담는 입력 발췌의 길이. spec/openapi/common.yaml {@code ProblemItem.snippet}의 상한. */

    private static final Pattern FIELD_NAME = Pattern.compile(IrSchema.FIELD_NAME_PATTERN);
    private static final Pattern METRIC_ALIAS = Pattern.compile(IrSchema.METRIC_ALIAS_PATTERN);
    private static final Pattern COUNTRY = Pattern.compile(IrSchema.COUNTRY_PATTERN);
    private static final Pattern INTERVAL = Pattern.compile(IrSchema.INTERVAL_PATTERN);

    private static final Set<String> QUERY_MEMBERS =
            Set.of("$comment", "version", "source", "time_range", "filter", "sort", "page", "limit", "fields");
    private static final Set<String> AGGREGATION_QUERY_MEMBERS =
            Set.of("$comment", "version", "source", "time_range", "filter", "aggregation");

    private IrReader() {
    }

    /**
     * 검색 질의 IR을 읽는다 (spec/ir/query.schema.json).
     *
     * @param json 요청 본문의 {@code ir} 값
     * @param pointer 이 값의 JSON Pointer. 오류 위치의 앞부분이 된다 (예: {@code "/ir"})
     * @return 검증을 통과한 질의
     * @throws IrException 모양이 스키마와 다르다. {@code problemType}은 보통
     *     {@code common.bad-request}, 시간 범위가 없으면 {@code data.query.time-range-required}
     */
    public static SearchQuery readSearchQuery(Json json, String pointer) throws IrException {
        JsonObject root = object(json, pointer);
        allowOnly(root, pointer, QUERY_MEMBERS);
        readVersion(root, pointer);
        TimeRange timeRange = readRequiredTimeRange(root, pointer);
        Optional<FilterNode> filter = root.find("filter").isPresent()
                ? Optional.of(readFilter(root.members().get("filter"), pointer + "/filter"))
                : Optional.empty();
        List<SortKey> sort = readSort(root, pointer);
        Optional<String> cursor = readPage(root, pointer);
        Optional<Integer> limit = root.find("limit").isPresent()
                ? Optional.of(integer(root.members().get("limit"), pointer + "/limit",
                        IrSchema.LIMIT_MIN, IrSchema.LIMIT_MAX))
                : Optional.empty();
        List<String> fields = readFieldList(root, pointer);
        return new SearchQuery(readComment(root, pointer), timeRange, filter, sort, cursor, limit, fields,
                readSource(root, pointer));
    }

    /**
     * 집계 질의 IR을 읽는다 (spec/ir/aggregation.schema.json).
     *
     * @param json 요청 본문의 {@code ir} 값
     * @param pointer 이 값의 JSON Pointer
     * @return 검증을 통과한 질의
     * @throws IrException 모양이 스키마와 다르다
     */
    public static AggregationQuery readAggregationQuery(Json json, String pointer) throws IrException {
        JsonObject root = object(json, pointer);
        allowOnly(root, pointer, AGGREGATION_QUERY_MEMBERS);
        readVersion(root, pointer);
        TimeRange timeRange = readRequiredTimeRange(root, pointer);
        Optional<FilterNode> filter = root.find("filter").isPresent()
                ? Optional.of(readFilter(root.members().get("filter"), pointer + "/filter"))
                : Optional.empty();
        Json aggregation = root.find("aggregation")
                .orElseThrow(() -> new IrException(ProblemTypes.BAD_REQUEST, pointer, "aggregation이 없다"));
        return new AggregationQuery(readComment(root, pointer), timeRange, filter,
                readAggregation(aggregation, pointer + "/aggregation"), readSource(root, pointer));
    }

    /**
     * 집계 정의 하나만 읽는다 (spec/ir/aggregation.schema.json {@code #/$defs/Aggregation}).
     *
     * <p>DSL 형식 통계 요청이 집계만 따로 보낼 때 쓴다 (spec/openapi/data-query.yaml
     * {@code AggregationSpec}).
     *
     * @param json 집계 노드
     * @param pointer 이 값의 JSON Pointer
     * @return 집계
     * @throws IrException 모양이 스키마와 다르다
     */
    public static Aggregation readAggregation(Json json, String pointer) throws IrException {
        JsonObject node = object(json, pointer);
        String kind = requiredString(node, "kind", pointer);
        return switch (kind) {
            case "count" -> {
                allowOnly(node, pointer, Set.of("kind"));
                yield new Aggregation.Count();
            }
            case "distinct_count" -> {
                allowOnly(node, pointer, Set.of("kind", "field", "approximate"));
                yield new Aggregation.DistinctCount(
                        requiredFieldName(node, "field", pointer),
                        optionalBool(node, "approximate", pointer));
            }
            case "top_n" -> readTopN(node, pointer);
            case "time_series" -> readTimeSeries(node, pointer);
            case "group_by" -> readGroupBy(node, pointer);
            default -> throw new IrException(ProblemTypes.BAD_REQUEST, pointer + "/kind",
                    "모르는 집계 kind: " + SafeText.safe(kind));
        };
    }

    /**
     * 필터 트리를 읽는다 (spec/ir/filter.schema.json).
     *
     * <p>깊이 상한은 여기서 보지 않는다. 트리 크기 상한은 실행 계층의 설정이므로
     * {@code QueryValidator}가 본다 (미결정 I6). 다만 입력 JSON의 중첩 깊이는 JSON 파서가 이미 막는다.
     *
     * @param json 필터 노드
     * @param pointer 이 값의 JSON Pointer
     * @return 필터 노드
     * @throws IrException 모양이 스키마와 다르다
     */
    public static FilterNode readFilter(Json json, String pointer) throws IrException {
        JsonObject node = object(json, pointer);
        String op = requiredString(node, "op", pointer);
        return switch (op) {
            case "and" -> new FilterNode.And(readNodeList(node, pointer));
            case "or" -> new FilterNode.Or(readNodeList(node, pointer));
            case "not" -> {
                allowOnly(node, pointer, Set.of("op", "node"));
                Json child = node.find("node")
                        .orElseThrow(() -> new IrException(ProblemTypes.BAD_REQUEST, pointer, "node가 없다"));
                yield new FilterNode.Not(readFilter(child, pointer + "/node"));
            }
            case "eq", "ne", "lt", "lte", "gt", "gte" -> {
                allowOnly(node, pointer, Set.of("op", "field", "value"));
                Json value = node.find("value")
                        .orElseThrow(() -> new IrException(ProblemTypes.BAD_REQUEST, pointer, "value가 없다"));
                yield new FilterNode.Compare(compareOp(op), requiredFieldName(node, "field", pointer),
                        readLiteral(value, pointer + "/value"));
            }
            case "in" -> readIn(node, pointer);
            case "range" -> readRange(node, pointer);
            case "contains", "starts_with", "ends_with" -> {
                allowOnly(node, pointer, Set.of("op", "field", "value", "case_sensitive"));
                String value = requiredString(node, "value", pointer);
                if (value.isEmpty() || value.length() > IrSchema.MATCH_VALUE_MAX_LENGTH) {
                    throw new IrException(ProblemTypes.BAD_REQUEST, pointer + "/value",
                            "부분 일치 값의 길이는 1~" + IrSchema.MATCH_VALUE_MAX_LENGTH + "자다");
                }
                yield new FilterNode.Match(
                        switch (op) {
                            case "contains" -> MatchOp.CONTAINS;
                            case "starts_with" -> MatchOp.STARTS_WITH;
                            default -> MatchOp.ENDS_WITH;
                        },
                        requiredFieldName(node, "field", pointer),
                        value,
                        optionalBool(node, "case_sensitive", pointer).orElse(Boolean.FALSE));
            }
            case "wildcard", "regex" -> {
                // S15 무늬(§3.7). 모양만 본다 — 문법·상한(4.18·4.19)은 검증기가 TextPattern으로 본다.
                allowOnly(node, pointer, Set.of("op", "field", "pattern", "case_sensitive"));
                String pattern = requiredString(node, "pattern", pointer);
                int length = pattern.codePointCount(0, pattern.length());
                if (length == 0 || length > TextPattern.MAX_LENGTH) {
                    throw new IrException(ProblemTypes.BAD_REQUEST, pointer + "/pattern",
                            "무늬의 길이는 1~" + TextPattern.MAX_LENGTH + " 코드 포인트다");
                }
                yield new FilterNode.Pattern(
                        op.equals("wildcard") ? PatternOp.WILDCARD : PatternOp.REGEX,
                        requiredFieldName(node, "field", pointer),
                        pattern,
                        optionalBool(node, "case_sensitive", pointer).orElse(Boolean.FALSE));
            }
            case "exists" -> {
                allowOnly(node, pointer, Set.of("op", "field"));
                yield new FilterNode.Exists(requiredFieldName(node, "field", pointer));
            }
            default -> throw new IrException(ProblemTypes.BAD_REQUEST, pointer + "/op",
                    "모르는 필터 op: " + SafeText.safe(op));
        };
    }

    /**
     * 리터럴을 읽는다 (spec/ir/common.schema.json {@code #/$defs/Literal}).
     *
     * @param json 리터럴 객체
     * @param pointer 이 값의 JSON Pointer
     * @return 리터럴
     * @throws IrException 타입과 값이 맞지 않는다
     */
    public static Literal readLiteral(Json json, String pointer) throws IrException {
        JsonObject node = object(json, pointer);
        allowOnly(node, pointer, Set.of("type", "value"));
        String type = requiredString(node, "type", pointer);
        Json value = node.find("value")
                .orElseThrow(() -> new IrException(ProblemTypes.BAD_REQUEST, pointer, "value가 없다"));
        String valuePointer = pointer + "/value";
        return switch (type) {
            case "string" -> {
                String text = string(value, valuePointer);
                if (text.length() > IrSchema.STRING_LITERAL_MAX_LENGTH) {
                    throw new IrException(ProblemTypes.BAD_REQUEST, valuePointer,
                            "문자열 리터럴은 " + IrSchema.STRING_LITERAL_MAX_LENGTH + "자 이하다");
                }
                yield Literal.ofString(text);
            }
            case "int64" -> {
                if (!(value instanceof JsonNumber number) || !number.integral()) {
                    throw new IrException(ProblemTypes.BAD_REQUEST, valuePointer,
                            "int64 리터럴의 값은 정수여야 한다");
                }
                yield Literal.ofInt64(number.longValue());
            }
            case "double" -> {
                if (!(value instanceof JsonNumber number)) {
                    throw new IrException(ProblemTypes.BAD_REQUEST, valuePointer, "double 리터럴의 값은 수여야 한다");
                }
                yield Literal.ofDouble(number.integral() ? number.longValue() : number.doubleValue());
            }
            case "bool" -> {
                if (!(value instanceof JsonBool flag)) {
                    throw new IrException(ProblemTypes.BAD_REQUEST, valuePointer,
                            "bool 리터럴의 값은 true 또는 false여야 한다");
                }
                yield Literal.ofBool(flag.value());
            }
            case "ip" -> {
                String text = string(value, valuePointer);
                try {
                    yield Literal.ofIp(IpAddress.parse(text));
                } catch (IllegalArgumentException e) {
                    // 입력 그대로를 되돌려주되 길이를 자른다. 내부 정보는 담지 않는다.
                    throw new IrException(ProblemTypes.BAD_REQUEST, valuePointer,
                            "IP 주소 표기가 아니다: " + SafeText.safe(text));
                }
            }
            case "country" -> {
                String text = string(value, valuePointer);
                if (!COUNTRY.matcher(text).matches()) {
                    throw new IrException(ProblemTypes.BAD_REQUEST, valuePointer,
                            "국가 코드는 ISO 3166-1 alpha-2 대문자 2자다: " + SafeText.safe(text));
                }
                yield Literal.ofCountry(text);
            }
            case "timestamp" -> Literal.ofTimestamp(instant(value, valuePointer));
            // S28이 계약에 넣은 IP 대역. 검색 엔진은 아직 평가하지 않으므로 받지 않는다고 분명히 알린다
            // (모르는 타입과 구분해야 사용자가 "오타"가 아니라 "미지원"임을 안다).
            case "cidr" -> throw new IrException(ProblemTypes.BAD_REQUEST, pointer + "/type",
                    "cidr 리터럴은 아직 검색에서 지원하지 않는다 — IP 범위(range)로 표현한다");
            default -> throw new IrException(ProblemTypes.BAD_REQUEST, pointer + "/type",
                    "모르는 리터럴 타입: " + SafeText.safe(type));
        };
    }

    /**
     * 시간 범위를 읽는다 (spec/ir/common.schema.json {@code #/$defs/TimeRange}).
     *
     * <p>{@code from < to}인지는 보지 않는다. 그 규칙은 {@code QueryValidator}가 보고
     * {@code data.query.invalid-time-range}로 거절한다 (spec/ir/README.md §4.7).
     *
     * @param json 시간 범위 객체
     * @param pointer 이 값의 JSON Pointer
     * @return 시간 범위
     * @throws IrException 모양이 스키마와 다르다
     */
    public static TimeRange readTimeRange(Json json, String pointer) throws IrException {
        JsonObject node = object(json, pointer);
        allowOnly(node, pointer, Set.of("field", "from", "to"));
        TimeField field = TimeField.DEFAULT;
        if (node.has("field")) {
            String name = requiredString(node, "field", pointer);
            field = switch (name) {
                case "event_time" -> TimeField.EVENT_TIME;
                case "recv_time" -> TimeField.RECV_TIME;
                default -> throw new IrException(ProblemTypes.BAD_REQUEST, pointer + "/field",
                        "시간 축은 event_time 또는 recv_time이다: " + SafeText.safe(name));
            };
        }
        Json from = node.find("from")
                .orElseThrow(() -> new IrException(ProblemTypes.TIME_RANGE_REQUIRED, pointer, "from이 없다"));
        Json to = node.find("to")
                .orElseThrow(() -> new IrException(ProblemTypes.TIME_RANGE_REQUIRED, pointer, "to가 없다"));
        return new TimeRange(field, instant(from, pointer + "/from"), instant(to, pointer + "/to"));
    }

    private static Aggregation readTopN(JsonObject node, String pointer) throws IrException {
        allowOnly(node, pointer, Set.of("kind", "field", "metric", "order", "limit"));
        Optional<Metric> metric = node.find("metric").isPresent()
                ? Optional.of(readMetric(node.members().get("metric"), pointer + "/metric"))
                : Optional.empty();
        Optional<SortOrder> order = node.has("order")
                ? Optional.of(sortOrder(requiredString(node, "order", pointer), pointer + "/order"))
                : Optional.empty();
        Json limit = node.find("limit")
                .orElseThrow(() -> new IrException(ProblemTypes.BAD_REQUEST, pointer, "limit이 없다"));
        return new Aggregation.TopN(
                requiredFieldName(node, "field", pointer), metric, order,
                integer(limit, pointer + "/limit", 1, IrSchema.TOP_N_LIMIT_MAX));
    }

    private static Aggregation readTimeSeries(JsonObject node, String pointer) throws IrException {
        allowOnly(node, pointer, Set.of("kind", "interval", "time_zone", "metrics", "group_by", "limit"));
        String interval = requiredString(node, "interval", pointer);
        if (!INTERVAL.matcher(interval).matches()) {
            throw new IrException(ProblemTypes.BAD_REQUEST, pointer + "/interval",
                    "간격 표기가 아니다(<양수><s|m|h|d>): " + SafeText.safe(interval));
        }
        Optional<java.time.ZoneId> timeZone = Optional.empty();
        if (node.has("time_zone")) {
            String name = requiredString(node, "time_zone", pointer);
            timeZone = TimeBuckets.parseZone(name);
            if (timeZone.isEmpty()) {
                throw new IrException(ProblemTypes.BAD_REQUEST, pointer + "/time_zone",
                        "모르는 시간대다(IANA 이름, 4.21): " + SafeText.safe(name));
            }
            if (!TimeBuckets.dividesDay(Interval.parse(interval))) {
                throw new IrException(ProblemTypes.BAD_REQUEST, pointer + "/interval",
                        "시간대가 있으면 간격이 하루를 나눠떨어뜨려야 한다(4.21): " + interval);
            }
        }
        List<Metric> metrics = readMetrics(node, pointer);
        List<String> groupBy = new ArrayList<>();
        if (node.has("group_by")) {
            JsonArray array = array(node.members().get("group_by"), pointer + "/group_by",
                    1, IrSchema.TIME_SERIES_GROUP_BY_MAX_ITEMS);
            for (int i = 0; i < array.size(); i++) {
                groupBy.add(fieldName(array.get(i), pointer + "/group_by/" + i));
            }
        }
        Optional<Integer> limit = node.find("limit").isPresent()
                ? Optional.of(integer(node.members().get("limit"), pointer + "/limit",
                        1, IrSchema.TIME_SERIES_LIMIT_MAX))
                : Optional.empty();
        return new Aggregation.TimeSeries(Interval.parse(interval), metrics, groupBy, limit, timeZone);
    }

    private static Aggregation readGroupBy(JsonObject node, String pointer) throws IrException {
        allowOnly(node, pointer, Set.of("kind", "fields", "metrics", "sort", "limit", "having"));
        Json fieldsValue = node.find("fields")
                .orElseThrow(() -> new IrException(ProblemTypes.BAD_REQUEST, pointer, "fields가 없다"));
        JsonArray fieldsArray = array(fieldsValue, pointer + "/fields", 1, IrSchema.GROUP_BY_FIELDS_MAX_ITEMS);
        List<String> fields = new ArrayList<>(fieldsArray.size());
        for (int i = 0; i < fieldsArray.size(); i++) {
            fields.add(fieldName(fieldsArray.get(i), pointer + "/fields/" + i));
        }
        List<Metric> metrics = readMetrics(node, pointer);
        List<AggSortKey> sort = new ArrayList<>();
        if (node.has("sort")) {
            JsonArray array = array(node.members().get("sort"), pointer + "/sort", 1, IrSchema.AGG_SORT_MAX_ITEMS);
            for (int i = 0; i < array.size(); i++) {
                sort.add(readAggSortKey(array.get(i), pointer + "/sort/" + i));
            }
        }
        List<HavingCondition> having = new ArrayList<>();
        if (node.has("having")) {
            JsonArray array = array(node.members().get("having"), pointer + "/having", 1, IrSchema.HAVING_MAX_ITEMS);
            for (int i = 0; i < array.size(); i++) {
                having.add(readHaving(array.get(i), pointer + "/having/" + i));
            }
        }
        Json limit = node.find("limit")
                .orElseThrow(() -> new IrException(ProblemTypes.BAD_REQUEST, pointer, "limit이 없다"));
        return new Aggregation.GroupBy(fields, metrics, sort,
                integer(limit, pointer + "/limit", 1, IrSchema.GROUP_BY_LIMIT_MAX), having);
    }

    /** aggregation.schema.json {@code HavingCondition}: key·op(비교 여섯)·타입 있는 리터럴 (S13, §3.6). */
    private static HavingCondition readHaving(Json json, String pointer) throws IrException {
        JsonObject node = object(json, pointer);
        allowOnly(node, pointer, Set.of("key", "op", "value"));
        String key = requiredString(node, "key", pointer);
        if (key.isEmpty() || key.length() > IrSchema.FIELD_NAME_MAX_LENGTH) {
            throw new IrException(ProblemTypes.BAD_REQUEST, pointer + "/key",
                    "having 키의 길이는 1~" + IrSchema.FIELD_NAME_MAX_LENGTH + "자다");
        }
        String op = requiredString(node, "op", pointer);
        if (!Set.of("eq", "ne", "gt", "gte", "lt", "lte").contains(op)) {
            throw new IrException(ProblemTypes.BAD_REQUEST, pointer + "/op", "모르는 having op: " + SafeText.safe(op));
        }
        Json value = node.find("value")
                .orElseThrow(() -> new IrException(ProblemTypes.BAD_REQUEST, pointer, "value가 없다"));
        return new HavingCondition(key, compareOp(op), readLiteral(value, pointer + "/value"));
    }

    private static List<Metric> readMetrics(JsonObject node, String pointer) throws IrException {
        Json value = node.find("metrics")
                .orElseThrow(() -> new IrException(ProblemTypes.BAD_REQUEST, pointer, "metrics가 없다"));
        JsonArray array = array(value, pointer + "/metrics", 1, IrSchema.METRICS_MAX_ITEMS);
        List<Metric> metrics = new ArrayList<>(array.size());
        for (int i = 0; i < array.size(); i++) {
            metrics.add(readMetric(array.get(i), pointer + "/metrics/" + i));
        }
        return metrics;
    }

    private static Metric readMetric(Json json, String pointer) throws IrException {
        JsonObject node = object(json, pointer);
        String op = requiredString(node, "op", pointer);
        // S13: percentile은 인자 p가 있는 따로 된 모양(common.schema.json PercentileMetric)이다.
        allowOnly(node, pointer, op.equals(MetricOp.PERCENTILE.wireName())
                ? Set.of("op", "field", "alias", "approximate", "p")
                : Set.of("op", "field", "alias", "approximate"));
        MetricOp metricOp = MetricOp.fromWireName(op).orElseThrow(() -> new IrException(ProblemTypes.BAD_REQUEST,
                pointer + "/op", "모르는 지표 op: " + SafeText.safe(op)));
        Optional<String> field = node.has("field")
                ? Optional.of(requiredFieldName(node, "field", pointer))
                : Optional.empty();
        if (metricOp.needsField() && field.isEmpty()) {
            throw new IrException(ProblemTypes.BAD_REQUEST, pointer, op + "에는 field가 필요하다");
        }
        if (!metricOp.needsField() && field.isPresent()) {
            throw new IrException(ProblemTypes.BAD_REQUEST, pointer + "/field", op + "에는 field를 쓰지 않는다");
        }
        Optional<String> alias = Optional.empty();
        if (node.has("alias")) {
            String text = requiredString(node, "alias", pointer);
            if (!METRIC_ALIAS.matcher(text).matches()) {
                throw new IrException(ProblemTypes.BAD_REQUEST, pointer + "/alias",
                        "별칭은 소문자·숫자·밑줄 64자 이내다: " + SafeText.safe(text));
            }
            alias = Optional.of(text);
        }
        Optional<Boolean> approximate = optionalBool(node, "approximate", pointer);
        if (approximate.isPresent() && metricOp != MetricOp.DISTINCT_COUNT && metricOp != MetricOp.PERCENTILE) {
            throw new IrException(ProblemTypes.BAD_REQUEST, pointer + "/approximate",
                    "approximate는 distinct_count·percentile에만 쓴다");
        }
        if (metricOp == MetricOp.PERCENTILE) {
            Json p = node.find("p").orElseThrow(() -> new IrException(ProblemTypes.BAD_REQUEST, pointer,
                    "percentile에는 p가 필요하다"));
            return Metric.percentile(field.orElseThrow(), integer(p, pointer + "/p", Metric.PERCENTILE_MIN,
                    Metric.PERCENTILE_MAX), alias, approximate);
        }
        return new Metric(metricOp, field, alias, approximate);
    }

    private static AggSortKey readAggSortKey(Json json, String pointer) throws IrException {
        JsonObject node = object(json, pointer);
        allowOnly(node, pointer, Set.of("key", "order"));
        String key = requiredString(node, "key", pointer);
        if (key.isEmpty() || key.length() > IrSchema.FIELD_NAME_MAX_LENGTH) {
            throw new IrException(ProblemTypes.BAD_REQUEST, pointer + "/key",
                    "정렬 키의 길이는 1~" + IrSchema.FIELD_NAME_MAX_LENGTH + "자다");
        }
        SortOrder order = node.has("order")
                ? sortOrder(requiredString(node, "order", pointer), pointer + "/order")
                : SortOrder.DEFAULT;
        return new AggSortKey(key, order);
    }

    private static List<FilterNode> readNodeList(JsonObject node, String pointer) throws IrException {
        allowOnly(node, pointer, Set.of("op", "nodes"));
        Json value = node.find("nodes")
                .orElseThrow(() -> new IrException(ProblemTypes.BAD_REQUEST, pointer, "nodes가 없다"));
        JsonArray array = array(value, pointer + "/nodes",
                IrSchema.NODE_LIST_MIN_ITEMS, IrSchema.NODE_LIST_MAX_ITEMS);
        List<FilterNode> nodes = new ArrayList<>(array.size());
        for (int i = 0; i < array.size(); i++) {
            nodes.add(readFilter(array.get(i), pointer + "/nodes/" + i));
        }
        return nodes;
    }

    private static FilterNode readIn(JsonObject node, String pointer) throws IrException {
        allowOnly(node, pointer, Set.of("op", "field", "values"));
        Json value = node.find("values")
                .orElseThrow(() -> new IrException(ProblemTypes.BAD_REQUEST, pointer, "values가 없다"));
        JsonArray array = array(value, pointer + "/values", 1, IrSchema.IN_VALUES_MAX_ITEMS);
        List<Literal> values = new ArrayList<>(array.size());
        for (int i = 0; i < array.size(); i++) {
            values.add(readLiteral(array.get(i), pointer + "/values/" + i));
        }
        return new FilterNode.In(requiredFieldName(node, "field", pointer), values);
    }

    private static FilterNode readRange(JsonObject node, String pointer) throws IrException {
        allowOnly(node, pointer, Set.of("op", "field", "from", "to", "include_from", "include_to"));
        Optional<Literal> from = node.find("from").isPresent()
                ? Optional.of(readLiteral(node.members().get("from"), pointer + "/from"))
                : Optional.empty();
        Optional<Literal> to = node.find("to").isPresent()
                ? Optional.of(readLiteral(node.members().get("to"), pointer + "/to"))
                : Optional.empty();
        if (from.isEmpty() && to.isEmpty()) {
            throw new IrException(ProblemTypes.BAD_REQUEST, pointer, "range는 from과 to 중 하나는 있어야 한다");
        }
        return new FilterNode.Range(
                requiredFieldName(node, "field", pointer), from, to,
                optionalBool(node, "include_from", pointer).orElse(Boolean.TRUE),
                optionalBool(node, "include_to", pointer).orElse(Boolean.FALSE));
    }

    private static List<SortKey> readSort(JsonObject root, String pointer) throws IrException {
        if (!root.has("sort")) {
            return List.of();
        }
        JsonArray array = array(root.members().get("sort"), pointer + "/sort", 1, IrSchema.SORT_MAX_ITEMS);
        List<SortKey> sort = new ArrayList<>(array.size());
        for (int i = 0; i < array.size(); i++) {
            String itemPointer = pointer + "/sort/" + i;
            JsonObject item = object(array.get(i), itemPointer);
            allowOnly(item, itemPointer, Set.of("field", "order"));
            SortOrder order = item.has("order")
                    ? sortOrder(requiredString(item, "order", itemPointer), itemPointer + "/order")
                    : SortOrder.DEFAULT;
            sort.add(new SortKey(requiredFieldName(item, "field", itemPointer), order));
        }
        return sort;
    }

    private static Optional<String> readPage(JsonObject root, String pointer) throws IrException {
        if (!root.has("page")) {
            return Optional.empty();
        }
        String pagePointer = pointer + "/page";
        JsonObject page = object(root.members().get("page"), pagePointer);
        allowOnly(page, pagePointer, Set.of("cursor"));
        String cursor = requiredString(page, "cursor", pagePointer);
        if (cursor.isEmpty() || cursor.length() > IrSchema.CURSOR_MAX_LENGTH) {
            throw new IrException(ProblemTypes.INVALID_CURSOR, pagePointer + "/cursor",
                    "커서의 길이는 1~" + IrSchema.CURSOR_MAX_LENGTH + "자다");
        }
        return Optional.of(cursor);
    }

    private static List<String> readFieldList(JsonObject root, String pointer) throws IrException {
        if (!root.has("fields")) {
            return List.of();
        }
        JsonArray array = array(root.members().get("fields"), pointer + "/fields", 1, IrSchema.FIELDS_MAX_ITEMS);
        List<String> fields = new ArrayList<>(array.size());
        for (int i = 0; i < array.size(); i++) {
            fields.add(fieldName(array.get(i), pointer + "/fields/" + i));
        }
        return fields;
    }

    private static TimeRange readRequiredTimeRange(JsonObject root, String pointer) throws IrException {
        Json value = root.find("time_range").orElseThrow(() -> new IrException(
                ProblemTypes.TIME_RANGE_REQUIRED, pointer + "/time_range",
                "시간 범위는 생략할 수 없다 (spec/ir/query.schema.json의 required)"));
        return readTimeRange(value, pointer + "/time_range");
    }

    private static void readVersion(JsonObject root, String pointer) throws IrException {
        String version = requiredString(root, "version", pointer);
        if (!IrSchema.VERSION.equals(version)) {
            throw new IrException(ProblemTypes.BAD_REQUEST, pointer + "/version",
                    "IR 버전은 " + IrSchema.VERSION + "이다: " + SafeText.safe(version));
        }
    }

    /** 루트 {@code source}(S8). 생략하면 {@link Source#DEFAULT}. 모르는 값은 스키마 enum 위반이다. */
    private static Source readSource(JsonObject root, String pointer) throws IrException {
        if (!root.has("source")) {
            return Source.DEFAULT;
        }
        String value = requiredString(root, "source", pointer);
        return Source.fromWireName(value).orElseThrow(() -> new IrException(ProblemTypes.BAD_REQUEST,
                pointer + "/source", "모르는 원천: " + SafeText.safe(value)));
    }

    private static Optional<String> readComment(JsonObject root, String pointer) throws IrException {
        if (!root.has("$comment")) {
            return Optional.empty();
        }
        String comment = requiredString(root, "$comment", pointer);
        if (comment.length() > IrSchema.COMMENT_MAX_LENGTH) {
            throw new IrException(ProblemTypes.BAD_REQUEST, pointer + "/$comment",
                    "$comment는 " + IrSchema.COMMENT_MAX_LENGTH + "자 이하다");
        }
        return Optional.of(comment);
    }

    private static CompareOp compareOp(String op) {
        return switch (op) {
            case "eq" -> CompareOp.EQ;
            case "ne" -> CompareOp.NE;
            case "lt" -> CompareOp.LT;
            case "lte" -> CompareOp.LTE;
            case "gt" -> CompareOp.GT;
            default -> CompareOp.GTE;
        };
    }

    private static SortOrder sortOrder(String value, String pointer) throws IrException {
        return switch (value) {
            case "asc" -> SortOrder.ASC;
            case "desc" -> SortOrder.DESC;
            default -> throw new IrException(ProblemTypes.BAD_REQUEST, pointer,
                    "정렬 방향은 asc 또는 desc다: " + SafeText.safe(value));
        };
    }

    /**
     * 스키마에 없는 속성이 있으면 거절한다.
     *
     * <p>루트 스키마의 {@code additionalProperties: false}를 구현하는 자리다. 이것이 질의에
     * {@code tenant_id}를 끼워 넣는 것을 막는 장치다 (ADR-0002, spec/ir/README.md §1).
     */
    private static void allowOnly(JsonObject node, String pointer, Set<String> allowed) throws IrException {
        for (String name : node.names()) {
            if (!allowed.contains(name)) {
                throw new IrException(ProblemTypes.BAD_REQUEST, pointer + "/" + name,
                        "스키마에 없는 속성이다: " + SafeText.safe(name));
            }
        }
    }

    private static JsonObject object(Json json, String pointer) throws IrException {
        if (json instanceof JsonObject node) {
            return node;
        }
        throw new IrException(ProblemTypes.BAD_REQUEST, pointer, "객체가 와야 한다");
    }

    private static JsonArray array(Json json, String pointer, int minItems, int maxItems) throws IrException {
        if (!(json instanceof JsonArray array)) {
            throw new IrException(ProblemTypes.BAD_REQUEST, pointer, "배열이 와야 한다");
        }
        if (array.size() < minItems || array.size() > maxItems) {
            throw new IrException(ProblemTypes.BAD_REQUEST, pointer,
                    "요소 수는 " + minItems + "~" + maxItems + "개다");
        }
        return array;
    }

    private static String string(Json json, String pointer) throws IrException {
        if (json instanceof JsonString text) {
            return text.value();
        }
        throw new IrException(ProblemTypes.BAD_REQUEST, pointer, "문자열이 와야 한다");
    }

    private static int integer(Json json, String pointer, int min, int max) throws IrException {
        if (!(json instanceof JsonNumber number) || !number.integral()) {
            throw new IrException(ProblemTypes.BAD_REQUEST, pointer, "정수가 와야 한다");
        }
        long value = number.longValue();
        if (value < min || value > max) {
            throw new IrException(ProblemTypes.BAD_REQUEST, pointer, "값의 범위는 " + min + "~" + max + "다");
        }
        return (int) value;
    }

    private static Optional<Boolean> optionalBool(JsonObject node, String name, String pointer)
            throws IrException {
        if (!node.has(name)) {
            return Optional.empty();
        }
        if (node.members().get(name) instanceof JsonBool flag) {
            return Optional.of(flag.value());
        }
        throw new IrException(ProblemTypes.BAD_REQUEST, pointer + "/" + name,
                "true 또는 false가 와야 한다");
    }

    private static String requiredString(JsonObject node, String name, String pointer) throws IrException {
        Json value = node.find(name)
                .orElseThrow(() -> new IrException(ProblemTypes.BAD_REQUEST, pointer, name + "이(가) 없다"));
        return string(value, pointer + "/" + name);
    }

    private static String requiredFieldName(JsonObject node, String name, String pointer) throws IrException {
        Json value = node.find(name)
                .orElseThrow(() -> new IrException(ProblemTypes.BAD_REQUEST, pointer, name + "이(가) 없다"));
        return fieldName(value, pointer + "/" + name);
    }

    private static String fieldName(Json json, String pointer) throws IrException {
        String name = string(json, pointer);
        if (name.isEmpty() || name.length() > IrSchema.FIELD_NAME_MAX_LENGTH
                || !FIELD_NAME.matcher(name).matches()) {
            throw new IrException(ProblemTypes.BAD_REQUEST, pointer,
                    "필드 이름 문자 규칙에 맞지 않는다: " + SafeText.safe(name));
        }
        return name;
    }

    private static Instant instant(Json json, String pointer) throws IrException {
        String text = string(json, pointer);
        try {
            // 오프셋이 없는 표기는 거절한다. RFC 3339는 오프셋을 요구하고, 규약은 UTC(Z)다 (ADR-0008).
            return OffsetDateTime.parse(text, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant();
        } catch (DateTimeParseException e) {
            throw new IrException(ProblemTypes.BAD_REQUEST, pointer,
                    "RFC 3339 시각이 아니다(예: 2026-12-01T00:00:00Z): " + SafeText.safe(text));
        }
    }

}
