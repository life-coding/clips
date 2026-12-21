package dev.clipsplatform.data.alerting;

// 사용자 룰의 실시간/주기 자동 결정 (AL-D22, alerting.md §4.1·§4.3.2, alerting.yaml createAlertRule).
// 필터 IR + 건수 임계 + 창 ≤ 15분 + 묶음 키 ≤ 2개 + §4.3.2 IR 범위(정규식 없음, 와일드카드는 앞 고정 + `*` 하나)이면 realtime.
// 아니면 periodic이고, 이유를 kind_reasons에 담아 화면이 한 줄로 보인다.

import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.PatternOp;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** 종류 결정. 상태가 없다. */
final class RuleKindClassifier {

    /** realtime이 셀 수 있는 묶음 키 수(§4.1). */
    static final int REALTIME_MAX_GROUP_KEYS = 2;

    private RuleKindClassifier() {
    }

    /**
     * @param kind 정한 종류
     * @param reasons 주기 룰이 된 이유(alerting.yaml AlertRule.kind_reasons). realtime이면 빈 목록
     */
    record Decision(Wire.RuleKind kind, List<String> reasons) {

        Decision {
            reasons = List.copyOf(reasons);
        }
    }

    /**
     * @param filter 룰 필터
     * @param clearFilter 조건 해소 필터 — realtime이 이벤트마다 평가하므로 같은 범위를 본다
     * @param threshold 건수 임계
     * @param groupKeys 묶음 키 수
     * @param hasAggregation 집계 룰인가
     */
    static Decision classify(FilterNode filter, Optional<FilterNode> clearFilter,
            Optional<RuleDefinition.Threshold> threshold, int groupKeys, boolean hasAggregation) {
        Set<String> reasons = new LinkedHashSet<>();
        if (hasAggregation) {
            reasons.add("aggregation");
        }
        if (threshold.isPresent() && Durations.of(threshold.get().window()).compareTo(Durations.REALTIME_MAX_WINDOW) > 0) {
            reasons.add("window_too_long");
        }
        if (groupKeys > REALTIME_MAX_GROUP_KEYS) {
            reasons.add("too_many_group_keys");
        }
        scan(filter, reasons);
        clearFilter.ifPresent(node -> scan(node, reasons));
        return reasons.isEmpty() ? new Decision(Wire.RuleKind.REALTIME, List.of())
                : new Decision(Wire.RuleKind.PERIODIC, List.copyOf(reasons));
    }

    private static void scan(FilterNode node, Set<String> reasons) {
        switch (node) {
            case FilterNode.And and -> and.nodes().forEach(child -> scan(child, reasons));
            case FilterNode.Or or -> or.nodes().forEach(child -> scan(child, reasons));
            case FilterNode.Not not -> scan(not.node(), reasons);
            case FilterNode.Pattern pattern -> {
                if (pattern.patternOp() == PatternOp.REGEX) {
                    reasons.add("regex");
                } else if (!prefixWildcard(pattern.pattern())) {
                    reasons.add("wildcard_form");
                }
            }
            default -> {
                // 비교·in·range·exists·contains·starts_with·ends_with는 §4.3.2 범위 안이다.
            }
        }
    }

    /**
     * §4.3.2 "앞 고정 + {@code *} 하나": {@code abc*}. 이스케이프·{@code ?}·가운데 {@code *}는 이벤트당 비용이 커서 받지 않는다.
     */
    static boolean prefixWildcard(String pattern) {
        int star = pattern.indexOf('*');
        return star == pattern.length() - 1 && star > 0 && pattern.indexOf('?') < 0 && pattern.indexOf('\\') < 0;
    }
}
