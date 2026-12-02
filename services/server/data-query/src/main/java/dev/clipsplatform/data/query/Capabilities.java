package dev.clipsplatform.data.query;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * 엔진이 할 수 있는 것. spec/interfaces/query-engine.md §5.
 *
 * <p>값 집합은 spec/ir의 열거를 그대로 쓴다. 새 IR 연산이 생기면 엔진은 그것을 집합에 넣지 않는 것으로
 * "못 한다"를 표현한다.
 *
 * <p>필터 트리 깊이·노드 수 상한은 여기 없다. 그 상한은 엔진이 아니라 실행 계층이 정하므로
 * {@link QueryLimits}에 둔다 (spec/ir/README.md 미결정 I6).
 *
 * @param filterOps 지원하는 필터 op 이름
 * @param aggregationKinds 지원하는 집계 kind
 * @param metricOps 지원하는 지표 op
 * @param intervals 지원하는 시계열 간격
 * @param maxGroupByFields 차원 개수 상한 (group_by.fields)
 * @param maxSortKeys 정렬 키 개수 상한
 * @param exactDistinctCount {@code approximate: false}인 distinct_count를 할 수 있는가
 * @param caseSensitiveMatch {@code case_sensitive: true}인 부분 일치를 할 수 있는가
 * @param reportsScannedRows {@code scannedRows}를 실제 값으로 채울 수 있는가
 * @param hasRollups 롤업을 쓰는 엔진인가. false면 {@code fromRollup}은 항상 비어 있다
 * @param storesRaw 원본 바이트({@code raw})를 보관하는가
 * @param cursorPaging 커서 페이징을 할 수 있는가. false면 첫 페이지만 된다
 * @param unsupportedFieldUses 필드별로 못 하는 쓰임 (S3, §5.6~5.9). 키는 IR 필드 이름 그대로(별칭 아님,
 *     {@code dev.<이름>} 포함), 값은 {@link FieldUse#irName()}의 집합. 키가 없는 필드는 필드 단위 제약이 없고,
 *     빈 맵은 "필드별 제약을 알리지 않음"이다 — 다른 항목과 달리 "없으면 못 한다"로 읽지 않는다
 */
public record Capabilities(
        Set<String> filterOps,
        Set<String> aggregationKinds,
        Set<String> metricOps,
        Set<String> intervals,
        int maxGroupByFields,
        int maxSortKeys,
        boolean exactDistinctCount,
        boolean caseSensitiveMatch,
        boolean reportsScannedRows,
        boolean hasRollups,
        boolean storesRaw,
        boolean cursorPaging,
        Map<String, Set<String>> unsupportedFieldUses) {

    public Capabilities {
        filterOps = Set.copyOf(filterOps);
        aggregationKinds = Set.copyOf(aggregationKinds);
        metricOps = Set.copyOf(metricOps);
        intervals = Set.copyOf(intervals);
        Map<String, Set<String>> copy = new HashMap<>();
        for (Map.Entry<String, Set<String>> entry : unsupportedFieldUses.entrySet()) {
            copy.put(entry.getKey(), Set.copyOf(entry.getValue()));
        }
        unsupportedFieldUses = Map.copyOf(copy);
    }

    /**
     * S3 이전의 구성요소만 받는 생성자. {@code unsupportedFieldUses}는 빈 맵이다.
     * 기존 엔진 코드가 바뀌지 않게 남긴다 (query-engine.md §5.9).
     */
    public Capabilities(Set<String> filterOps, Set<String> aggregationKinds, Set<String> metricOps,
            Set<String> intervals, int maxGroupByFields, int maxSortKeys, boolean exactDistinctCount,
            boolean caseSensitiveMatch, boolean reportsScannedRows, boolean hasRollups,
            boolean storesRaw, boolean cursorPaging) {
        this(filterOps, aggregationKinds, metricOps, intervals, maxGroupByFields, maxSortKeys,
                exactDistinctCount, caseSensitiveMatch, reportsScannedRows, hasRollups,
                storesRaw, cursorPaging, Map.of());
    }

    /** 이 필드를 이 쓰임으로 쓸 수 있으면 true. 필드 단위 제약만 본다(다른 항목은 따로 본다). */
    public boolean supportsFieldUse(String field, FieldUse use) {
        Set<String> denied = unsupportedFieldUses.get(field);
        return denied == null || !denied.contains(use.irName());
    }
}
