package dev.clipsplatform.data.query.ir;

// 모델 → IR(JSON). DSL 파서의 산출물을 spec/ir 형식으로 내보내는 데 쓴다
// (작업 H1 산출물 1: "산출물은 spec/ir의 IR(JSON AST)").

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 모델을 IR JSON으로 쓴다. {@link IrReader}의 반대 방향이다.
 *
 * <p>출력은 <b>정규형</b>이다. 스키마 기본값과 같은 값은 쓰지 않는다({@code include_from: true},
 * {@code include_to: false}, {@code case_sensitive: false}). 그래야 DSL → IR 골든 파일이
 * spec/ir/examples의 예제와 같은 모양이 된다.
 *
 * <p>상태가 없고 스레드 안전하다.
 */
public final class IrWriter {

    private IrWriter() {
    }

    /** 검색 질의를 {@code spec/ir/query.schema.json} 형식으로 쓴다. */
    public static JsonObject write(SearchQuery query) {
        JsonObject.Builder root = JsonObject.builder();
        query.comment().ifPresent(comment -> root.put("$comment", comment));
        root.put("version", IrSchema.VERSION);
        // 기본값(records)은 쓰지 않는다 — 정규형(위 클래스 설명), S8 이전 출력과 같은 모양.
        if (query.source() != Source.DEFAULT) {
            root.put("source", query.source().wireName());
        }
        root.put("time_range", write(query.timeRange()));
        query.filter().ifPresent(filter -> root.put("filter", write(filter)));
        if (!query.sort().isEmpty()) {
            List<Json> keys = new ArrayList<>(query.sort().size());
            for (SortKey key : query.sort()) {
                keys.add(JsonObject.builder()
                        .put("field", key.field())
                        .put("order", key.order().wireName())
                        .build());
            }
            root.put("sort", new JsonArray(keys));
        }
        query.cursor().ifPresent(cursor ->
                root.put("page", JsonObject.builder().put("cursor", cursor).build()));
        query.limit().ifPresent(limit -> root.put("limit", limit.longValue()));
        if (!query.fields().isEmpty()) {
            root.put("fields", stringArray(query.fields()));
        }
        return root.build();
    }

    /** 집계 질의를 {@code spec/ir/aggregation.schema.json} 형식으로 쓴다. */
    public static JsonObject write(AggregationQuery query) {
        JsonObject.Builder root = JsonObject.builder();
        query.comment().ifPresent(comment -> root.put("$comment", comment));
        root.put("version", IrSchema.VERSION);
        // 기본값(records)은 쓰지 않는다 — 정규형(위 클래스 설명), S8 이전 출력과 같은 모양.
        if (query.source() != Source.DEFAULT) {
            root.put("source", query.source().wireName());
        }
        root.put("time_range", write(query.timeRange()));
        query.filter().ifPresent(filter -> root.put("filter", write(filter)));
        root.put("aggregation", write(query.aggregation()));
        return root.build();
    }

    public static JsonObject write(TimeRange timeRange) {
        return JsonObject.builder()
                .put("field", timeRange.field().wireName())
                .put("from", format(timeRange.from()))
                .put("to", format(timeRange.to()))
                .build();
    }

    /** 필터 트리를 쓴다. */
    public static JsonObject write(FilterNode node) {
        JsonObject.Builder out = JsonObject.builder().put("op", node.op());
        switch (node) {
            case FilterNode.And and -> out.put("nodes", writeNodes(and.nodes()));
            case FilterNode.Or or -> out.put("nodes", writeNodes(or.nodes()));
            case FilterNode.Not not -> out.put("node", write(not.node()));
            case FilterNode.Compare compare -> out
                    .put("field", compare.field())
                    .put("value", write(compare.value()));
            case FilterNode.In in -> {
                List<Json> values = new ArrayList<>(in.values().size());
                for (Literal value : in.values()) {
                    values.add(write(value));
                }
                out.put("field", in.field()).put("values", new JsonArray(values));
            }
            case FilterNode.Range range -> {
                out.put("field", range.field());
                range.from().ifPresent(from -> out.put("from", write(from)));
                range.to().ifPresent(to -> out.put("to", write(to)));
                // 기본값(아래 포함, 위 제외)과 같으면 쓰지 않는다. spec/ir/filter.schema.json의 default.
                if (!range.includeFrom()) {
                    out.put("include_from", false);
                }
                if (range.includeTo()) {
                    out.put("include_to", true);
                }
            }
            case FilterNode.Match match -> {
                out.put("field", match.field()).put("value", match.value());
                if (match.caseSensitive()) {
                    out.put("case_sensitive", true);
                }
            }
            case FilterNode.Pattern pattern -> {
                out.put("field", pattern.field()).put("pattern", pattern.pattern());
                if (pattern.caseSensitive()) {
                    out.put("case_sensitive", true);
                }
            }
            case FilterNode.Exists exists -> out.put("field", exists.field());
        }
        return out.build();
    }

    public static JsonObject write(Literal literal) {
        JsonObject.Builder out = JsonObject.builder().put("type", literal.type().wireName());
        switch (literal.type()) {
            case STRING, COUNTRY -> out.put("value", literal.stringValue());
            case INT64 -> out.put("value", literal.longValue());
            case DOUBLE -> out.put("value", Json.of(literal.doubleValue()));
            case BOOL -> out.put("value", literal.boolValue());
            case IP -> out.put("value", literal.ipValue().text());
            case TIMESTAMP -> out.put("value", format(literal.timestampValue()));
            // IrReader가 cidr를 받지 않으므로 여기 올 수 없다.
            case CIDR -> throw new IllegalStateException("cidr 리터럴은 만들어지지 않는다");
        }
        return out.build();
    }

    public static JsonObject write(Aggregation aggregation) {
        JsonObject.Builder out = JsonObject.builder().put("kind", aggregation.kind().wireName());
        switch (aggregation) {
            case Aggregation.Count ignored -> {
                // kind 하나뿐이다.
            }
            case Aggregation.DistinctCount distinctCount -> {
                out.put("field", distinctCount.field());
                distinctCount.approximate().ifPresent(value -> out.put("approximate", value));
            }
            case Aggregation.TopN topN -> {
                out.put("field", topN.field());
                topN.metric().ifPresent(metric -> out.put("metric", write(metric)));
                topN.order().ifPresent(order -> out.put("order", order.wireName()));
                out.put("limit", topN.limit());
            }
            case Aggregation.TimeSeries timeSeries -> {
                out.put("interval", timeSeries.interval().wireName());
                timeSeries.timeZone().ifPresent(zone -> out.put("time_zone", zone.getId()));
                out.put("metrics", writeMetrics(timeSeries.metrics()));
                if (!timeSeries.groupBy().isEmpty()) {
                    out.put("group_by", stringArray(timeSeries.groupBy()));
                }
                timeSeries.limit().ifPresent(limit -> out.put("limit", limit.longValue()));
            }
            case Aggregation.GroupBy groupBy -> {
                out.put("fields", stringArray(groupBy.fields()));
                out.put("metrics", writeMetrics(groupBy.metrics()));
                if (!groupBy.sort().isEmpty()) {
                    List<Json> keys = new ArrayList<>(groupBy.sort().size());
                    for (AggSortKey key : groupBy.sort()) {
                        keys.add(JsonObject.builder()
                                .put("key", key.key())
                                .put("order", key.order().wireName())
                                .build());
                    }
                    out.put("sort", new JsonArray(keys));
                }
                out.put("limit", groupBy.limit());
                if (!groupBy.having().isEmpty()) {
                    List<Json> conditions = new ArrayList<>(groupBy.having().size());
                    for (HavingCondition condition : groupBy.having()) {
                        conditions.add(JsonObject.builder().put("key", condition.key())
                                .put("op", condition.op().wireName()).put("value", write(condition.value())).build());
                    }
                    out.put("having", new JsonArray(conditions));
                }
            }
        }
        return out.build();
    }

    public static JsonObject write(Metric metric) {
        JsonObject.Builder out = JsonObject.builder().put("op", metric.op().wireName());
        metric.field().ifPresent(field -> out.put("field", field));
        metric.percentile().ifPresent(p -> out.put("p", p));
        metric.alias().ifPresent(alias -> out.put("alias", alias));
        metric.approximate().ifPresent(approximate -> out.put("approximate", approximate));
        return out.build();
    }

    /** RFC 3339 UTC 표기 (ADR-0008). */
    public static String format(Instant instant) {
        return instant.toString();
    }

    private static JsonArray writeMetrics(List<Metric> metrics) {
        List<Json> items = new ArrayList<>(metrics.size());
        for (Metric metric : metrics) {
            items.add(write(metric));
        }
        return new JsonArray(items);
    }

    private static JsonArray writeNodes(List<FilterNode> nodes) {
        List<Json> items = new ArrayList<>(nodes.size());
        for (FilterNode node : nodes) {
            items.add(write(node));
        }
        return new JsonArray(items);
    }

    private static JsonArray stringArray(List<String> values) {
        List<Json> items = new ArrayList<>(values.size());
        for (String value : values) {
            items.add(Json.of(value));
        }
        return new JsonArray(items);
    }
}
