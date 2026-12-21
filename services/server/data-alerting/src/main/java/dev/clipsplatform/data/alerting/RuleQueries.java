package dev.clipsplatform.data.alerting;

// 룰 → IR 집계 질의, 집계 표 → "걸린 키" (주기 룰 실행과 7일 미리보기가 함께 쓴다 — 작업 H33).
//
// 규칙은 alerting.yaml info "주기 룰 실행"·"7일 미리보기"(H33 spec PR)다: 건수 임계 룰은 filter + (대상 차원 + group_by)별 건수 ≥ count_gte,
// 집계 룰은 룰의 aggregation 결과 행마다 condition. 질의는 검색과 같은 IR(JSON)로 만들어 IrReader로 읽는다 — API가 받는 것과 같은 검증을
// 지나야 엔진에 간다. 시간 축은 수신 시각(recv_time)이다: 5초 측정의 t0와 저장 지연 보정이 모두 수신 시각 기준이다(alerting.md §4.2.1).

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.ColumnRole;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.ResultColumn;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** 룰 질의 만들기·결과 읽기. 상태가 없다. */
final class RuleQueries {

    /** 한 번에 받는 걸린 키 수 상한. realtime의 룰당 키 상한 기본값과 같다(AL-N8 — RealtimeRuleSnapshots). */
    static final int KEY_LIMIT = RealtimeRuleSnapshots.DEFAULT_KEY_LIMIT;

    /** IR GroupBy·TimeSeries 차원 상한(spec/ir aggregation.schema.json). */
    static final int MAX_DIMENSIONS = 4;

    /** 미리보기 계열 수 상한(IR TimeSeries.limit). 상위 계열만 세므로 결과는 근사다(approximate). 행 상한이 더 줄일 수 있다. */
    static final int PREVIEW_SERIES_LIMIT = 100;

    private RuleQueries() {
    }

    /** 걸린 키 하나: 대상 값 + 묶음 키 값 + 건수(또는 판정한 지표 값) + 버킷 시작(시계열만). */
    record Hit(Optional<String> scopeValue, List<Firing.GroupValue> groupValues, long count, Optional<Instant> bucket) {

        Hit {
            groupValues = List.copyOf(groupValues);
        }

        /** 같은 대상·묶음 키를 가르는 문자열(룰 안에서). */
        String key() {
            return scopeValue.orElse("") + "\u001f" + Firing.groupKey(groupValues);
        }
    }

    /**
     * 룰의 대상 차원(realtime-alerting.md "대상·키": {@code device}면 {@code device_id}, {@code site}면 {@code site_id}가 묶음 키 앞에 붙는다).
     * {@code tenant}면 없다.
     */
    static Optional<String> scopeField(RuleDefinition rule) {
        return TypedConditions.scopeField(rule.scope());
    }

    /** 건수 임계 룰의 차원: 대상 차원 + group_by. */
    static List<String> thresholdDimensions(RuleDefinition rule) {
        List<String> dimensions = new ArrayList<>();
        scopeField(rule).ifPresent(dimensions::add);
        dimensions.addAll(rule.groupBy());
        return dimensions;
    }

    /**
     * 주기 평가 한 번의 질의.
     *
     * @param appliesTo 룰의 장비 유형을 푼 것({@link AppliesTo#resolve}) — 필터에 {@code and}로 더한다(근거 구간과 같은 범위, H35)
     * @param from 구간 시작(포함)
     * @param to 구간 끝(제외) — 호출자가 저장 지연만큼 당긴 값
     * @throws IrException 룰이 IR로 읽히지 않는다(저장 때 검증했으니 판이 바뀐 경우) — 그 룰은 건너뛴다
     */
    static AggregationQuery evaluation(RuleDefinition rule, AppliesTo appliesTo, Instant from, Instant to)
            throws IrException {
        JsonObject aggregation;
        if (rule.aggregation().isPresent()) {
            aggregation = rule.aggregation().get();
        } else {
            RuleDefinition.Threshold threshold = rule.threshold().orElseThrow(
                    () -> new IrException(dev.clipsplatform.data.query.ProblemTypes.BAD_REQUEST, "/threshold",
                            "건수 임계도 집계도 없다"));
            List<String> dimensions = thresholdDimensions(rule);
            if (dimensions.isEmpty()) {
                aggregation = JsonObject.builder().put("kind", "count").build();
            } else {
                aggregation = JsonObject.builder()
                        .put("kind", "group_by")
                        .put("fields", Fields.textArray(dimensions))
                        .put("metrics", JsonArray.of(List.of(JsonObject.builder().put("op", "count").build())))
                        .put("having", JsonArray.of(List.of(JsonObject.builder().put("key", "count").put("op", "gte")
                                .put("value", JsonObject.builder().put("type", "int64")
                                        .put("value", threshold.countGte()).build())
                                .build())))
                        .put("limit", KEY_LIMIT)
                        .build();
            }
        }
        return read(rule, appliesTo, from, to, aggregation);
    }

    /**
     * 미리보기 질의: 룰을 버킷별 시계열로 바꾼다(alerting.yaml "7일 미리보기" — 버킷 = window, 집계 룰은 evaluate_every·최소 1분).
     * 집계 룰은 지표·차원을 그대로 두고 시간 버킷만 더한다 — {@code condition}이 가리키는 결과 칸 이름이 같게.
     *
     * @param appliesTo 룰의 장비 유형을 푼 것 — 주기 평가와 같은 범위로 센다(H35)
     * @throws IrException 시계열로 바꿀 수 없는 집계(지표가 없는 종류 등)
     */
    static AggregationQuery preview(RuleDefinition rule, AppliesTo appliesTo, Instant from, Instant to)
            throws IrException {
        String interval = previewBucket(rule);
        // 질의 행 상한(버킷 수 × 계열 수 ≤ 10만 — QueryValidator)에 맞춰 계열 수를 줄인다. 7일 ÷ 5분 = 2,016버킷이면 계열 49개.
        long buckets = Math.max(1, Duration.between(from, to).toSeconds() / Durations.of(interval).toSeconds());
        int seriesLimit = (int) Math.max(1, Math.min(PREVIEW_SERIES_LIMIT, QueryLimits.DEFAULT_MAX_ROWS / buckets - 1));
        JsonObject.Builder series = JsonObject.builder().put("kind", "time_series").put("interval", interval);
        if (rule.aggregation().isEmpty()) {
            series.put("metrics", JsonArray.of(List.of(JsonObject.builder().put("op", "count").build())));
            dimensions(series, thresholdDimensions(rule), seriesLimit);
        } else {
            JsonObject aggregation = rule.aggregation().get();
            String kind = Fields.text(aggregation, "kind").orElse("");
            List<Json> metrics = new ArrayList<>();
            List<String> dimensions = new ArrayList<>();
            switch (kind) {
                case "count" -> metrics.add(JsonObject.builder().put("op", "count").build());
                case "distinct_count" -> {
                    JsonObject.Builder metric = JsonObject.builder().put("op", "distinct_count")
                            .put("field", Fields.text(aggregation, "field").orElse(""));
                    Fields.member(aggregation, "approximate").ifPresent(value -> metric.put("approximate", value));
                    metrics.add(metric.build());
                }
                case "top_n" -> {
                    metrics.add(Fields.object(aggregation, "metric")
                            .map(Json.class::cast).orElse(JsonObject.builder().put("op", "count").build()));
                    Fields.text(aggregation, "field").ifPresent(dimensions::add);
                }
                case "group_by", "time_series" -> {
                    Fields.array(aggregation, "metrics").ifPresent(array -> metrics.addAll(array.items()));
                    dimensions.addAll(Fields.texts(aggregation, "group_by".equals(kind) ? "fields" : "group_by")
                            .orElse(List.of()));
                }
                default -> throw new IrException(dev.clipsplatform.data.query.ProblemTypes.BAD_REQUEST,
                        "/aggregation/kind", "미리보기가 모르는 집계 종류다");
            }
            series.put("metrics", JsonArray.of(metrics));
            dimensions(series, dimensions, seriesLimit);
        }
        return read(rule, appliesTo, from, to, series.build());
    }

    /** 시계열 차원. 비면 칸을 두지 않는다(IR TimeSeries.group_by minItems 1, limit은 group_by가 있을 때만 뜻이 있다). */
    private static void dimensions(JsonObject.Builder series, List<String> dimensions, int seriesLimit) {
        if (!dimensions.isEmpty()) {
            series.put("group_by", Fields.textArray(dimensions)).put("limit", seriesLimit);
        }
    }

    /**
     * 엔진이 반드시 지원하는 시계열 간격(spec/ir/common.schema.json Interval 설명 — 메모리·ClickHouse 엔진의 Capabilities와 같다), 짧은 순.
     */
    private static final List<String> STANDARD_INTERVALS = List.of("1m", "5m", "10m", "15m", "30m", "1h", "6h", "12h",
            "1d", "7d");

    /**
     * 미리보기 버킷: 건수 임계 룰은 {@code window}, 집계 룰은 {@code evaluate_every}(1분보다 짧으면 1분 — 7일을 10초 칸으로 나누면 6만 칸)를
     * 엔진 표준 간격 중 그 길이 이하의 가장 큰 것으로 내린다(창 20분 → 15분). 버킷이 창보다 짧으면 버킷당 건수가 적게 나와 결과가 실제보다
     * 적을 수 있다 — 결과는 이미 근사(approximate)다.
     */
    static String previewBucket(RuleDefinition rule) {
        Duration length = rule.threshold().map(threshold -> Durations.of(threshold.window()))
                .orElseGet(() -> Durations.of(rule.evaluateEvery().orElse(Durations.DEFAULT_EVALUATE_EVERY)));
        String bucket = STANDARD_INTERVALS.get(0);
        for (String interval : STANDARD_INTERVALS) {
            if (Durations.of(interval).compareTo(length) <= 0) {
                bucket = interval;
            }
        }
        return bucket;
    }

    private static AggregationQuery read(RuleDefinition rule, AppliesTo appliesTo, Instant from, Instant to,
            JsonObject aggregation) throws IrException {
        JsonObject.Builder query = JsonObject.builder()
                .put("version", "v0")
                .put("time_range", JsonObject.builder().put("field", "recv_time").put("from", from.toString())
                        .put("to", to.toString()).build());
        AppliesTo.and(rule.filter(), appliesTo).ifPresent(filter -> query.put("filter", filter));
        query.put("aggregation", aggregation);
        return IrReader.readAggregationQuery(query.build(), "");
    }

    /**
     * 집계 표 → 걸린 키. 건수 임계 룰은 엔진이 having으로 이미 걸렀지만 개수 집계(차원 없음)와 시계열(미리보기)은 여기서 거른다.
     * 집계 룰은 {@code condition.column}의 값으로 판정한다. 그 칸이 없으면 아무것도 걸리지 않는다.
     */
    static List<Hit> hits(RuleDefinition rule, AggregationOutcome outcome) {
        List<ResultColumn> columns = outcome.columns();
        int bucketIndex = -1;
        List<Integer> dimensionIndexes = new ArrayList<>();
        int metricIndex = -1;
        for (int i = 0; i < columns.size(); i++) {
            ResultColumn column = columns.get(i);
            if (column.role() == ColumnRole.BUCKET) {
                bucketIndex = i;
            } else if (column.role() == ColumnRole.DIMENSION) {
                dimensionIndexes.add(i);
            } else if (metricIndex < 0 && rule.condition().isEmpty()) {
                metricIndex = i;
            }
        }
        Optional<Condition> condition = rule.condition().flatMap(Condition::of);
        if (condition.isPresent()) {
            metricIndex = indexOf(columns, condition.get().column());
        }
        if (metricIndex < 0) {
            return List.of();
        }
        Optional<String> scopeField = scopeField(rule);
        List<Hit> hits = new ArrayList<>();
        for (List<Object> row : outcome.rows()) {
            Optional<Double> metric = number(row.get(metricIndex));
            if (metric.isEmpty()) {
                continue;
            }
            boolean hit = condition.isPresent() ? condition.get().test(metric.get())
                    : metric.get() >= rule.threshold().map(RuleDefinition.Threshold::countGte).orElse(1L);
            if (!hit) {
                continue;
            }
            Optional<String> scopeValue = Optional.empty();
            List<Firing.GroupValue> values = new ArrayList<>();
            for (int index : dimensionIndexes) {
                String field = columns.get(index).name();
                String value = truncate(String.valueOf(row.get(index)));
                if (scopeField.filter(field::equals).isPresent() && scopeValue.isEmpty()) {
                    scopeValue = Optional.of(value);
                } else if (values.size() < MAX_DIMENSIONS) {
                    values.add(new Firing.GroupValue(field, value));
                }
            }
            Optional<Instant> bucket = bucketIndex < 0 ? Optional.empty() : instant(row.get(bucketIndex));
            long count = Math.max(0L, Math.round(Math.min(metric.get(), (double) Long.MAX_VALUE)));
            hits.add(new Hit(scopeValue, values, count, bucket));
        }
        return hits;
    }

    private static int indexOf(List<ResultColumn> columns, String name) {
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).name().equals(name)) {
                return i;
            }
        }
        return -1;
    }

    /** 묶음 키 값은 장비 로그에서 왔다 — 256자에서 자른다(Firing.MAX_GROUP_VALUE_CHARS). */
    private static String truncate(String value) {
        return value.length() <= Firing.MAX_GROUP_VALUE_CHARS ? value
                : value.substring(0, Firing.MAX_GROUP_VALUE_CHARS);
    }

    private static Optional<Double> number(Object value) {
        return value instanceof Number number ? Optional.of(number.doubleValue()) : Optional.empty();
    }

    /** 버킷 칸 값: 엔진에 따라 RFC 3339 문자열이거나 시각 값이다. */
    static Optional<Instant> instant(Object value) {
        if (value instanceof Instant instant) {
            return Optional.of(instant);
        }
        if (value instanceof String text) {
            try {
                return Optional.of(OffsetDateTime.parse(text).toInstant());
            } catch (DateTimeParseException e) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    /** 집계 판정(alert-rule.schema.json AggregationCondition). */
    private record Condition(String column, String op, double value) {

        static Optional<Condition> of(JsonObject json) {
            Optional<String> column = Fields.text(json, "column");
            Optional<String> op = Fields.text(json, "op");
            Optional<Double> value = Fields.member(json, "value").filter(JsonNumber.class::isInstance)
                    .map(number -> ((JsonNumber) number).doubleValue());
            if (column.isEmpty() || op.isEmpty() || value.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(new Condition(column.get(), op.get(), value.get()));
        }

        boolean test(double actual) {
            return switch (op) {
                case "gt" -> actual > value;
                case "gte" -> actual >= value;
                case "lt" -> actual < value;
                case "lte" -> actual <= value;
                default -> false;
            };
        }
    }
}
