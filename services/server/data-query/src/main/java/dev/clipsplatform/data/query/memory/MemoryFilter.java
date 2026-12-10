package dev.clipsplatform.data.query.memory;

// 필터 IR을 레코드 하나에 적용한다. 이 파일이 spec/ir/README.md §3(의미 규칙)의 기준 구현이다.
// ClickHouse·Lucene 구현이 여기와 다른 결과를 내면 그 구현이 틀린 것이다 (§6.1).

import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.StringEquality;
import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.ir.Literal;
import dev.clipsplatform.data.query.ir.TextPattern;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * 필터 평가. 필드 레지스트리(불변, 스레드 안전)만 들고 있으므로 스레드 안전하다.
 *
 * <p>레지스트리는 문자열 비교({@code eq}·{@code ne}·{@code in}, 순서 비교, {@code range})의 collation을 찾는 데만 쓴다
 * ({@link StringEquality}).
 * 이름이 레지스트리에 있는지는 질의 검증이 이미 확인했다.
 */
final class MemoryFilter {

    /** 무늬 컴파일 기억(무늬 원문 → 자동자). 레코드마다 다시 만들지 않게. 크기 상한을 넘으면 비운다. */
    private static final int PATTERN_CACHE_MAX = 256;

    private final FieldRegistry fields;
    private final Map<String, TextPattern> patterns = new ConcurrentHashMap<>();

    MemoryFilter(FieldRegistry fields) {
        this.fields = fields;
    }

    /**
     * 레코드가 조건에 맞는가.
     *
     * <p>핵심 규칙: <b>값이 없는 필드에 대한 모든 비교는 거짓이다</b> (§3.1). 3값 논리를 쓰지 않으므로
     * {@code ne}와 {@code not}+{@code eq}가 다르다 (§3.2).
     */
    boolean matches(FilterNode node, MemoryRecord record) {
        return switch (node) {
            case FilterNode.And and -> allMatch(and.nodes(), record);
            case FilterNode.Or or -> anyMatch(or.nodes(), record);
            case FilterNode.Not not -> !matches(not.node(), record);
            case FilterNode.Exists exists -> record.value(exists.field()).isPresent();
            case FilterNode.Compare compare -> record.value(compare.field())
                    .map(value -> compare(compare, value, text(compare.field())))
                    .orElse(Boolean.FALSE);
            case FilterNode.In in -> record.value(in.field())
                    .map(value -> matchesAny(in.values(), value, text(in.field())))
                    .orElse(Boolean.FALSE);
            case FilterNode.Range range -> record.value(range.field())
                    .map(value -> inRange(range, value, text(range.field())))
                    .orElse(Boolean.FALSE);
            case FilterNode.Match match -> record.value(match.field())
                    .map(value -> matchesText(match, value))
                    .orElse(Boolean.FALSE);
            case FilterNode.Pattern pattern -> record.value(pattern.field())
                    .map(value -> matchesPattern(pattern, value))
                    .orElse(Boolean.FALSE);
        };
    }

    private boolean allMatch(List<FilterNode> nodes, MemoryRecord record) {
        for (FilterNode node : nodes) {
            if (!matches(node, record)) {
                return false;
            }
        }
        return true;
    }

    private boolean anyMatch(List<FilterNode> nodes, MemoryRecord record) {
        for (FilterNode node : nodes) {
            if (matches(node, record)) {
                return true;
            }
        }
        return false;
    }

    /** 별칭도 레지스트리가 원 필드로 풀어 주므로 같은 규칙이 나온다. */
    private StringEquality text(String field) {
        return StringEquality.of(fields, field);
    }

    /**
     * {@code ne}는 "값이 있고 {@code eq}가 아니다"이므로 같은 collation을 쓴다 (§3.2). 순서 비교({@code lt}~{@code gte},
     * {@code range})도 같은 비교 키를 코드 포인트 순서로 비교한다 (§3.15) — 같은 필드에서 {@code eq}와 범위가 다른
     * 규칙을 쓰면 {@code v >= x AND v <= x}가 {@code v eq x}와 달라진다.
     */
    private static boolean compare(FilterNode.Compare compare, MemoryValue value, StringEquality text) {
        return switch (compare.compareOp()) {
            case EQ -> value.equalsLiteral(compare.value(), text);
            case NE -> !value.equalsLiteral(compare.value(), text);
            case LT -> ordered(value, compare.value(), text, result -> result < 0);
            case LTE -> ordered(value, compare.value(), text, result -> result <= 0);
            case GT -> ordered(value, compare.value(), text, result -> result > 0);
            case GTE -> ordered(value, compare.value(), text, result -> result >= 0);
        };
    }

    private static boolean matchesAny(List<Literal> values, MemoryValue value, StringEquality text) {
        for (Literal literal : values) {
            if (value.equalsLiteral(literal, text)) {
                return true;
            }
        }
        return false;
    }

    /** 기본 경계는 아래 포함, 위 제외다 (§3.4). */
    private static boolean inRange(FilterNode.Range range, MemoryValue value, StringEquality text) {
        Optional<Literal> from = range.from();
        if (from.isPresent() && !ordered(value, from.get(), text,
                result -> range.includeFrom() ? result >= 0 : result > 0)) {
            return false;
        }
        Optional<Literal> to = range.to();
        return to.isEmpty() || ordered(value, to.get(), text,
                result -> range.includeTo() ? result <= 0 : result < 0);
    }

    /**
     * 부분 일치. 와일드카드를 해석하지 않고 값을 그대로 찾는다 (§3.5).
     *
     * <p>기본은 대소문자 구분 없음이다 (§3.6). 필드 collation이 아니라 노드의 {@code case_sensitive}를 따른다.
     * 배열 필드는 원소 중 하나라도 맞으면 참이다.
     */
    private static boolean matchesText(FilterNode.Match match, MemoryValue value) {
        String needle = match.caseSensitive() ? match.value() : lower(match.value());
        for (String candidate : value.textValues()) {
            String haystack = match.caseSensitive() ? candidate : lower(candidate);
            boolean hit = switch (match.matchOp()) {
                case CONTAINS -> haystack.contains(needle);
                case STARTS_WITH -> haystack.startsWith(needle);
                // UTF-16 끝 비교는 코드 포인트 끝 비교와 같다(대리 쌍이 쪼개지지 않는다).
                case ENDS_WITH -> haystack.endsWith(needle);
            };
            if (hit) {
                return true;
            }
        }
        return false;
    }

    /**
     * 무늬 일치(S15, §3.7): 값 전체가 무늬에 맞는가. 목록 필드는 원소 하나라도 맞으면 참. 선형 시간 자동자({@link TextPattern}) —
     * {@code java.util.regex}를 쓰지 않는다.
     */
    private boolean matchesPattern(FilterNode.Pattern node, MemoryValue value) {
        TextPattern pattern = compiled(node);
        for (String candidate : value.textValues()) {
            if (pattern.matches(candidate, node.caseSensitive())) {
                return true;
            }
        }
        return false;
    }

    private TextPattern compiled(FilterNode.Pattern node) {
        String key = node.patternOp().wireName() + '\u0000' + node.pattern();
        TextPattern cached = patterns.get(key);
        if (cached != null) {
            return cached;
        }
        try {
            TextPattern built = TextPattern.compile(node.patternOp(), node.pattern(), "/filter");
            if (patterns.size() >= PATTERN_CACHE_MAX) {
                patterns.clear();
            }
            patterns.put(key, built);
            return built;
        } catch (IrException e) {
            // 검증기(4.18·4.19)를 거친 무늬만 온다 — 여기 오면 검증을 건너뛴 호출이다.
            throw new IllegalArgumentException("검증하지 않은 무늬: " + e.getMessage(), e);
        }
    }

    /** 비교할 수 없는 타입 조합이면 거짓이다. 예외를 던지지 않는다(한 레코드가 조건에 안 맞는 것이다). */
    private static boolean ordered(MemoryValue value, Literal literal, StringEquality text, ComparisonTest test) {
        OptionalInt result = value.compareToLiteral(literal, text);
        return result.isPresent() && test.accepts(result.getAsInt());
    }

    private static String lower(String value) {
        return StringEquality.lower(value);
    }

    @FunctionalInterface
    private interface ComparisonTest {
        boolean accepts(int comparison);
    }
}
