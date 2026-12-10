package dev.clipsplatform.data.lucene;

// 집계 뒤 조건(spec/ir/README.md §3.6, S13). 기준 구현(InMemoryQueryEngine.havingMatches)과 같은 규칙이다.

import dev.clipsplatform.data.query.ir.Aggregation;
import dev.clipsplatform.data.query.ir.HavingCondition;
import dev.clipsplatform.data.query.ir.Literal;
import dev.clipsplatform.data.query.ir.Metric;
import java.time.Instant;
import java.util.List;

/** 상태가 없다. 스레드 안전하다. */
final class Having {

    private Having() {
    }

    /**
     * 그룹 행이 모든 조건(and)을 만족하는가. 칸 값이 null이면 모든 op이 거짓이다(3.38 — {@code ne}도). 수 지표는 수로, 시각 지표(행 값은
     * RFC 3339 글자)는 시각으로 비교한다. 키·리터럴 타입은 위 계층 검사기가 4.16으로 이미 맞췄다.
     *
     * @param row 차원 칸 다음에 지표 칸(지표 순서)
     */
    static boolean matches(List<Object> row, Aggregation.GroupBy groupBy) {
        for (HavingCondition condition : groupBy.having()) {
            int index = groupBy.fields().size();
            for (Metric metric : groupBy.metrics()) {
                if (metric.columnName().equals(condition.key())) {
                    break;
                }
                index++;
            }
            if (index >= row.size()) {
                // 검증을 건너뛴 호출 — 지표 칸이 아닌 키. 틀린 표를 내지 않는다.
                throw new IllegalStateException("having 키가 지표 칸이 아니다(검사를 거치지 않았다): " + condition.key());
            }
            Object value = row.get(index);
            if (value == null) {
                return false;
            }
            Literal literal = condition.value();
            int compared = switch (literal.type()) {
                case TIMESTAMP -> Instant.parse(value.toString()).compareTo(literal.timestampValue());
                case INT64 -> value instanceof Long whole ? Long.compare(whole, literal.longValue())
                        : Double.compare(((Number) value).doubleValue(), literal.longValue());
                case DOUBLE -> Double.compare(((Number) value).doubleValue(), literal.doubleValue());
                default -> throw new IllegalStateException("having 리터럴 타입은 검사기가 거절했다: " + literal.type());
            };
            boolean holds = switch (condition.op()) {
                case EQ -> compared == 0;
                case NE -> compared != 0;
                case LT -> compared < 0;
                case LTE -> compared <= 0;
                case GT -> compared > 0;
                case GTE -> compared >= 0;
            };
            if (!holds) {
                return false;
            }
        }
        return true;
    }
}
