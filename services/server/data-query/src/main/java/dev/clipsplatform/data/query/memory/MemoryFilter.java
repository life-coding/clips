package dev.clipsplatform.data.query.memory;

// 필터 IR을 레코드 하나에 적용한다. 이 파일이 spec/ir/README.md §3(의미 규칙)의 기준 구현이다.
// ClickHouse·Lucene 구현이 여기와 다른 결과를 내면 그 구현이 틀린 것이다 (§6.1).

import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.Literal;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalInt;

/** 필터 평가. 상태가 없고 스레드 안전하다. */
final class MemoryFilter {

    private MemoryFilter() {
    }

    /**
     * 레코드가 조건에 맞는가.
     *
     * <p>핵심 규칙: <b>값이 없는 필드에 대한 모든 비교는 거짓이다</b> (§3.1). 3값 논리를 쓰지 않으므로
     * {@code ne}와 {@code not}+{@code eq}가 다르다 (§3.2).
     */
    static boolean matches(FilterNode node, MemoryRecord record) {
        return switch (node) {
            case FilterNode.And and -> allMatch(and.nodes(), record);
            case FilterNode.Or or -> anyMatch(or.nodes(), record);
            case FilterNode.Not not -> !matches(not.node(), record);
            case FilterNode.Exists exists -> record.value(exists.field()).isPresent();
            case FilterNode.Compare compare -> record.value(compare.field())
                    .map(value -> compare(compare, value))
                    .orElse(Boolean.FALSE);
            case FilterNode.In in -> record.value(in.field())
                    .map(value -> matchesAny(in.values(), value))
                    .orElse(Boolean.FALSE);
            case FilterNode.Range range -> record.value(range.field())
                    .map(value -> inRange(range, value))
                    .orElse(Boolean.FALSE);
            case FilterNode.Match match -> record.value(match.field())
                    .map(value -> matchesText(match, value))
                    .orElse(Boolean.FALSE);
        };
    }

    private static boolean allMatch(List<FilterNode> nodes, MemoryRecord record) {
        for (FilterNode node : nodes) {
            if (!matches(node, record)) {
                return false;
            }
        }
        return true;
    }

    private static boolean anyMatch(List<FilterNode> nodes, MemoryRecord record) {
        for (FilterNode node : nodes) {
            if (matches(node, record)) {
                return true;
            }
        }
        return false;
    }

    private static boolean compare(FilterNode.Compare compare, MemoryValue value) {
        return switch (compare.compareOp()) {
            case EQ -> value.equalsLiteral(compare.value());
            case NE -> !value.equalsLiteral(compare.value());
            case LT -> ordered(value, compare.value(), result -> result < 0);
            case LTE -> ordered(value, compare.value(), result -> result <= 0);
            case GT -> ordered(value, compare.value(), result -> result > 0);
            case GTE -> ordered(value, compare.value(), result -> result >= 0);
        };
    }

    private static boolean matchesAny(List<Literal> values, MemoryValue value) {
        for (Literal literal : values) {
            if (value.equalsLiteral(literal)) {
                return true;
            }
        }
        return false;
    }

    /** 기본 경계는 아래 포함, 위 제외다 (§3.4). */
    private static boolean inRange(FilterNode.Range range, MemoryValue value) {
        Optional<Literal> from = range.from();
        if (from.isPresent() && !ordered(value, from.get(),
                result -> range.includeFrom() ? result >= 0 : result > 0)) {
            return false;
        }
        Optional<Literal> to = range.to();
        return to.isEmpty() || ordered(value, to.get(),
                result -> range.includeTo() ? result <= 0 : result < 0);
    }

    /**
     * 부분 일치. 와일드카드를 해석하지 않고 값을 그대로 찾는다 (§3.5).
     *
     * <p>기본은 대소문자 구분 없음이다 (§3.6). 배열 필드는 원소 중 하나라도 맞으면 참이다.
     */
    private static boolean matchesText(FilterNode.Match match, MemoryValue value) {
        String needle = match.caseSensitive() ? match.value() : lower(match.value());
        for (String candidate : value.textValues()) {
            String haystack = match.caseSensitive() ? candidate : lower(candidate);
            boolean hit = switch (match.matchOp()) {
                case CONTAINS -> haystack.contains(needle);
                case STARTS_WITH -> haystack.startsWith(needle);
            };
            if (hit) {
                return true;
            }
        }
        return false;
    }

    /** 비교할 수 없는 타입 조합이면 거짓이다. 예외를 던지지 않는다(한 레코드가 조건에 안 맞는 것이다). */
    private static boolean ordered(MemoryValue value, Literal literal, ComparisonTest test) {
        OptionalInt result = value.compareToLiteral(literal);
        return result.isPresent() && test.accepts(result.getAsInt());
    }

    /** 로케일에 따라 결과가 달라지지 않게 고정한다. 터키어 i 문제를 피한다. */
    private static String lower(String value) {
        return value.toLowerCase(Locale.ROOT);
    }

    @FunctionalInterface
    private interface ComparisonTest {
        boolean accepts(int comparison);
    }
}
