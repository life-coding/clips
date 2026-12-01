package dev.clipsplatform.data.query;

/**
 * 검색 한 번의 실행 정보. 행은 {@link RowSink}로 이미 넘어갔다.
 *
 * <p>응답 {@code meta}(spec/openapi/data-query.yaml {@code SearchMeta})를 만드는 재료다.
 *
 * @param engine 실제로 실행한 엔진 이름
 * @param engineDefaultUsed 요청에 엔진이 없어서 서버가 골랐으면 true
 * @param limitApplied 실제로 적용한 행 수 상한. 질의가 요청한 값보다 작을 수 있다
 * @param outcome 엔진이 돌려준 실행 결과
 */
public record SearchExecution(String engine, boolean engineDefaultUsed, long limitApplied,
        SearchOutcome outcome) {
}
