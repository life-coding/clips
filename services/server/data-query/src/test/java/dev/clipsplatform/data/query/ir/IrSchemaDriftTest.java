package dev.clipsplatform.data.query.ir;

// 구현의 상수·열거가 spec/ir/*.schema.json과 같은지 본다.
// 이 테스트가 "명세 대조"의 IR 쪽 절반이다(나머지 절반은 app-visibility-search의 OpenAPI 대조).

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.clipsplatform.data.query.SpecFiles;
import dev.clipsplatform.data.query.json.JsonObject;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * IR 스키마와 구현이 어긋나지 않는지 검사한다.
 *
 * <p>{@link IrReader}는 JSON Schema 라이브러리 대신 손으로 쓴 파서다. 그 선택의 위험은 <b>스키마가
 * 바뀌어도 코드가 모른다</b>는 것이다. 이 테스트가 그 위험을 막는다.
 */
class IrSchemaDriftTest {

    private static final JsonObject COMMON = SpecFiles.readJson("ir/common.schema.json");
    private static final JsonObject FILTER = SpecFiles.readJson("ir/filter.schema.json");
    private static final JsonObject QUERY = SpecFiles.readJson("ir/query.schema.json");
    private static final JsonObject AGGREGATION = SpecFiles.readJson("ir/aggregation.schema.json");

    @Test
    @DisplayName("필터 op 열거가 스키마와 같다")
    void filterOps() {
        List<String> expected = SpecFiles.enumValues(FILTER, "/$defs/FilterNode/properties/op/enum");
        List<String> actual = Stream.concat(
                        Stream.of("and", "or", "not"),
                        Stream.concat(
                                Stream.concat(
                                        Stream.of(CompareOp.values()).map(CompareOp::wireName),
                                        Stream.of("in", "range")),
                                Stream.concat(
                                        Stream.of(MatchOp.values()).map(MatchOp::wireName),
                                        Stream.concat(
                                                Stream.of(PatternOp.values()).map(PatternOp::wireName),
                                                Stream.of("exists")))))
                .toList();
        assertEquals(expected, actual);
        // 노드 모양별 op도 같다(S15: Match = contains·starts_with·ends_with, Pattern = wildcard·regex).
        assertEquals(SpecFiles.enumValues(FILTER, "/$defs/Match/properties/op/enum"),
                Stream.of(MatchOp.values()).map(MatchOp::wireName).toList());
        assertEquals(SpecFiles.enumValues(FILTER, "/$defs/Pattern/properties/op/enum"),
                Stream.of(PatternOp.values()).map(PatternOp::wireName).toList());
    }

    @Test
    @DisplayName("리터럴 타입 열거가 스키마와 같다")
    void literalTypes() {
        assertEquals(SpecFiles.enumValues(COMMON, "/$defs/LiteralType/enum"),
                Stream.of(LiteralType.values()).map(LiteralType::wireName).toList());
    }

    @Test
    @DisplayName("지표 op와 집계 kind 열거가 스키마와 같다")
    void aggregationEnums() {
        // S13: percentile은 MetricOp(인자 없는 지표) 목록이 아니라 PercentileMetric 모양이다. 구현 열거는 끝에 하나로 더했다.
        assertEquals(SpecFiles.enumValues(COMMON, "/$defs/MetricOp/enum"),
                Stream.of(MetricOp.values()).filter(op -> op != MetricOp.PERCENTILE).map(MetricOp::wireName).toList());
        assertEquals(MetricOp.PERCENTILE.wireName(),
                SpecFiles.text(COMMON, "/$defs/PercentileMetric/properties/op/const"));
        assertEquals(SpecFiles.enumValues(AGGREGATION, "/$defs/Aggregation/properties/kind/enum"),
                Stream.of(AggregationKind.values()).map(AggregationKind::wireName).toList());
    }

    @Test
    @DisplayName("시간 축과 정렬 방향 열거가 스키마와 같다")
    void timeFieldAndSortOrder() {
        assertEquals(SpecFiles.enumValues(COMMON, "/$defs/TimeRange/properties/field/enum"),
                Stream.of(TimeField.values()).map(TimeField::wireName).toList());
        assertEquals(SpecFiles.enumValues(COMMON, "/$defs/SortOrder/enum"),
                Stream.of(SortOrder.values()).map(SortOrder::wireName).toList());
    }

    @Test
    @DisplayName("문자 규칙이 스키마와 같다")
    void patterns() {
        assertEquals(SpecFiles.text(COMMON, "/$defs/FieldName/pattern"), IrSchema.FIELD_NAME_PATTERN);
        assertEquals(SpecFiles.text(COMMON, "/$defs/Interval/pattern"), IrSchema.INTERVAL_PATTERN);
        assertEquals(SpecFiles.text(COMMON, "/$defs/MetricAlias/pattern"), IrSchema.METRIC_ALIAS_PATTERN);
        assertEquals(SpecFiles.number(COMMON, "/$defs/FieldName/maxLength"), IrSchema.FIELD_NAME_MAX_LENGTH);
        assertEquals(SpecFiles.number(COMMON, "/$defs/Cursor/maxLength"), IrSchema.CURSOR_MAX_LENGTH);
    }

    @Test
    @DisplayName("개수·길이 상한이 스키마와 같다")
    void limits() {
        assertEquals(SpecFiles.number(FILTER, "/$defs/NodeList/minItems"), IrSchema.NODE_LIST_MIN_ITEMS);
        assertEquals(SpecFiles.number(FILTER, "/$defs/NodeList/maxItems"), IrSchema.NODE_LIST_MAX_ITEMS);
        assertEquals(SpecFiles.number(FILTER, "/$defs/In/properties/values/maxItems"),
                IrSchema.IN_VALUES_MAX_ITEMS);
        assertEquals(SpecFiles.number(FILTER, "/$defs/Match/properties/value/maxLength"),
                IrSchema.MATCH_VALUE_MAX_LENGTH);
        assertEquals(SpecFiles.number(QUERY, "/properties/sort/maxItems"), IrSchema.SORT_MAX_ITEMS);
        assertEquals(SpecFiles.number(QUERY, "/properties/fields/maxItems"), IrSchema.FIELDS_MAX_ITEMS);
        assertEquals(SpecFiles.number(QUERY, "/properties/limit/default"), IrSchema.DEFAULT_LIMIT);
        assertEquals(SpecFiles.number(COMMON, "/$defs/Limit/minimum"), IrSchema.LIMIT_MIN);
        assertEquals(SpecFiles.number(COMMON, "/$defs/Limit/maximum"), IrSchema.LIMIT_MAX);
        assertEquals(SpecFiles.number(AGGREGATION, "/$defs/TopN/properties/limit/maximum"),
                IrSchema.TOP_N_LIMIT_MAX);
        assertEquals(SpecFiles.number(AGGREGATION, "/$defs/TimeSeries/properties/group_by/maxItems"),
                IrSchema.TIME_SERIES_GROUP_BY_MAX_ITEMS);
        assertEquals(SpecFiles.number(AGGREGATION, "/$defs/TimeSeries/properties/limit/maximum"),
                IrSchema.TIME_SERIES_LIMIT_MAX);
        assertEquals(SpecFiles.number(AGGREGATION, "/$defs/GroupBy/properties/fields/maxItems"),
                IrSchema.GROUP_BY_FIELDS_MAX_ITEMS);
        assertEquals(SpecFiles.number(AGGREGATION, "/$defs/GroupBy/properties/limit/maximum"),
                IrSchema.GROUP_BY_LIMIT_MAX);
        assertEquals(SpecFiles.number(AGGREGATION, "/$defs/MetricList/maxItems"), IrSchema.METRICS_MAX_ITEMS);
        assertEquals(SpecFiles.number(AGGREGATION, "/$defs/GroupBy/properties/sort/maxItems"),
                IrSchema.AGG_SORT_MAX_ITEMS);
        assertEquals(SpecFiles.number(COMMON, "/$defs/Literal/oneOf/0/properties/value/maxLength"),
                IrSchema.STRING_LITERAL_MAX_LENGTH);
    }

    @Test
    @DisplayName("IR 버전 상수가 스키마와 같다")
    void version() {
        assertEquals(SpecFiles.text(COMMON, "/$defs/Version/const"), IrSchema.VERSION);
    }
}
