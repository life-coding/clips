package dev.clipsplatform.data.query.engine;

import dev.clipsplatform.data.query.ir.CompareOp;
import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.Literal;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 카테고리를 고르지 않은 질의의 기본 범위 (작업 A11, lead 결정 2026-12-09).
 *
 * <p>카운터·상태 로그(카테고리 {@code metrics})는 줄 하나가 레코드 수십 개로 펼쳐진 통계다(spec/journal/expand.md).
 * 이벤트가 아니므로 카테고리 조건 없는 검색·건수·통계에 섞이면 이벤트 건수가 부풀고, ClickHouse는 이벤트 롤업
 * (stats·device_types — 원천에 metrics가 없다)을 고르지 못한다(expand.md §6, F11 ④). 그래서 최상위 AND에
 * {@code category eq/in} 조건이 없으면 {@link #EXCLUDED}를 뺀다. {@code category eq "metrics"}처럼 명시하면 그대로 읽는다.
 *
 * <p>세 엔진(기준 구현·ClickHouse·Lucene)이 같은 규칙을 쓴다 — 엔진 비교 결과가 갈리지 않게 한다.
 */
public final class DefaultScope {

    /** 카테고리 필드 이름(공통 필드). */
    public static final String CATEGORY = "category";

    /** 카테고리를 명시하지 않으면 보지 않는 카테고리. */
    public static final Set<String> EXCLUDED = Set.of("metrics");

    private DefaultScope() {
    }

    /**
     * 최상위 AND(또는 단독 노드)에 {@code category}의 {@code eq}·{@code in} 조건이 있는가.
     * OR·NOT 안의 조건은 범위를 정하지 않는다고 본다 — 범위를 좁히는지 기계적으로 알 수 없어서다.
     */
    public static boolean constrainsCategory(Optional<FilterNode> filter) {
        if (filter.isEmpty()) {
            return false;
        }
        List<FilterNode> conjuncts = filter.get() instanceof FilterNode.And and ? and.nodes() : List.of(filter.get());
        for (FilterNode node : conjuncts) {
            if (node instanceof FilterNode.Compare c && c.compareOp() == CompareOp.EQ && CATEGORY.equals(c.field())) {
                return true;
            }
            if (node instanceof FilterNode.In in && CATEGORY.equals(in.field())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 기본 범위를 건 필터. 카테고리 조건이 있으면 그대로, 없으면 {@code AND(filter, NOT(category eq 제외))}.
     * {@code not eq}는 category가 없는 레코드(원문 레코드)도 통과시킨다(spec/ir/README.md §3.2).
     */
    public static Optional<FilterNode> apply(Optional<FilterNode> filter) {
        if (constrainsCategory(filter)) {
            return filter;
        }
        List<FilterNode> nodes = new ArrayList<>();
        filter.ifPresent(nodes::add);
        for (String category : EXCLUDED.stream().sorted().toList()) {
            nodes.add(new FilterNode.Not(new FilterNode.Compare(CompareOp.EQ, CATEGORY, Literal.ofString(category))));
        }
        return Optional.of(nodes.size() == 1 ? nodes.get(0) : new FilterNode.And(nodes));
    }
}
