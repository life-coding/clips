package dev.clipsplatform.data.query.ir;

import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * 지표. 집계 결과의 값 칸 하나다.
 *
 * @param op 지표 연산
 * @param field 대상 필드. {@code count}에는 없고 그 밖의 연산에는 있다
 * @param alias 컬럼 이름. 생략하면 기본 이름을 쓴다
 * @param approximate {@code distinct_count}·{@code percentile}에만 쓴다. 생략하면 true(근사 허용)
 * @param percentile {@code percentile}의 {@code p}(1~99). 그 밖의 연산에는 없다 (spec/ir/README.md §3.5)
 */
public record Metric(MetricOp op, Optional<String> field, Optional<String> alias, Optional<Boolean> approximate,
        OptionalInt percentile) {

    /** spec/ir/common.schema.json {@code PercentileMetric.p}의 범위. */
    public static final int PERCENTILE_MIN = 1;
    public static final int PERCENTILE_MAX = 99;

    public Metric {
        Objects.requireNonNull(op, "op");
        Objects.requireNonNull(percentile, "percentile");
        if (op.needsField() == field.isEmpty()) {
            throw new IllegalArgumentException(op.wireName() + "와 field의 조합이 맞지 않는다");
        }
        if (approximate.isPresent() && op != MetricOp.DISTINCT_COUNT && op != MetricOp.PERCENTILE) {
            throw new IllegalArgumentException("approximate는 distinct_count·percentile에만 쓴다");
        }
        if ((op == MetricOp.PERCENTILE) == percentile.isEmpty()) {
            throw new IllegalArgumentException("p는 percentile에만, percentile에는 반드시 있다");
        }
        if (percentile.isPresent() && (percentile.getAsInt() < PERCENTILE_MIN || percentile.getAsInt() > PERCENTILE_MAX)) {
            throw new IllegalArgumentException("p는 1~99다: " + percentile.getAsInt());
        }
    }

    /** 인자 없는 지표(S13 전 모양). */
    public Metric(MetricOp op, Optional<String> field, Optional<String> alias, Optional<Boolean> approximate) {
        this(op, field, alias, approximate, OptionalInt.empty());
    }

    /** 백분위 지표 (spec/ir/README.md §3.5). */
    public static Metric percentile(String field, int p, Optional<String> alias, Optional<Boolean> approximate) {
        return new Metric(MetricOp.PERCENTILE, Optional.of(field), alias, approximate, OptionalInt.of(p));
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
            // §5(S13): p<p>_<field>.
            case PERCENTILE -> "p" + percentile.getAsInt() + "_" + field.orElseThrow();
        };
    }

    /** 근사값을 허용하는가. {@code distinct_count}·{@code percentile}이 아니면 뜻이 없다(false). 생략하면 허용이다. */
    public boolean approximateAllowed() {
        return (op == MetricOp.DISTINCT_COUNT || op == MetricOp.PERCENTILE) && approximate.orElse(Boolean.TRUE);
    }
}
