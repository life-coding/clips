package dev.clipsplatform.data.query;

import java.util.OptionalLong;

/**
 * 건수 실행 결과.
 *
 * @param tookMillis 실행 시간(ms)
 * @param scannedRows 훑은 행 수. 모르면 비어 있다
 * @param count 건수
 * @param approximate 근사값이면 true
 */
public record CountOutcome(
        long tookMillis,
        OptionalLong scannedRows,
        long count,
        boolean approximate) {
}
