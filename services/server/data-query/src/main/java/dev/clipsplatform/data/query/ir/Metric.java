package dev.clipsplatform.data.query.ir;

import java.util.Objects;
import java.util.Optional;

/**
 * 지표. 집계 결과의 값 칸 하나다.
 *
 * @param op 지표 연산
 * @param field 대상 필드. {@code count}에는 없고 그 밖의 연산에는 있다
 * @param alias 컬럼 이름. 생략하면 기본 이름을 쓴다
 * @param approximate {@code distinct_count}에만 쓴다. 생략하면 true(근사 허용)
 */
public record Metric(MetricOp op, Optional<String> field, Optional<String> alias, Optional<Boolean> approximate) {

    public Metric {
        Objects.requireNonNull(op, "op");
        if (op.needsField() == field.isEmpty()) {
            throw new IllegalArgumentException(op.wireName() + "와 field의 조합이 맞지 않는다");
        }
        if (approximate.isPresent() && op != MetricOp.DISTINCT_COUNT) {
            throw new IllegalArgumentException("approximate는 distinct_count에만 쓴다");
        }
    }

    /** 전체 건수 지표. {@code top_n.metric}을 생략했을 때의 기본값이다. */
    public static Metric count() {
        return new Metric(MetricOp.COUNT, Optional.empty(), Optional.empty(), Optional.empty());
    }

    /** 집계 결과의 컬럼 이름 (spec/ir/README.md §5). */
    public String columnName() {
        return alias.orElseGet(this::defaultName);
    }

    /** alias를 생략했을 때의 이름. */
    public String defaultName() {
        return switch (op) {
            case COUNT -> "count";
            case DISTINCT_COUNT -> "distinct_" + field.orElseThrow();
            // spec/ir/README.md §5: sum·min·max·avg는 <op>_<field>.
            case SUM, MIN, MAX, AVG -> op.wireName() + "_" + field.orElseThrow();
        };
    }

    /** 근사값을 허용하는가. {@code distinct_count}가 아니면 뜻이 없다(false). */
    public boolean approximateAllowed() {
        return op == MetricOp.DISTINCT_COUNT && approximate.orElse(Boolean.TRUE);
    }
}
