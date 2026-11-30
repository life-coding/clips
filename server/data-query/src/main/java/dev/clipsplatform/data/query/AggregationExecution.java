package dev.clipsplatform.data.query;

/**
 * 집계 한 번의 실행 정보.
 *
 * @param engine 실제로 실행한 엔진 이름
 * @param engineDefaultUsed 요청에 엔진이 없어서 서버가 골랐으면 true
 * @param outcome 엔진이 돌려준 집계 표와 실행 정보
 */
public record AggregationExecution(String engine, boolean engineDefaultUsed, AggregationOutcome outcome) {
}
