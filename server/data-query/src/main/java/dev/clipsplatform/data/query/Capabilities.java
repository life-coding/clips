package dev.clipsplatform.data.query;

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
        boolean cursorPaging) {

    public Capabilities {
        filterOps = Set.copyOf(filterOps);
        aggregationKinds = Set.copyOf(aggregationKinds);
        metricOps = Set.copyOf(metricOps);
        intervals = Set.copyOf(intervals);
    }
}
