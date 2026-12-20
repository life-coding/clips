package dev.clipsplatform.data.query;

import java.util.OptionalLong;

/**
 * 건수 실행 결과.
 *
 * @param tookMillis 실행 시간(ms)
 * @param scannedRows 훑은 행 수. 모르면 비어 있다
 * @param count 건수
 * @param approximate 근사값이면 true
 * @param storeTookMillis 저장소 프로세스 안에서 잰 실행 시간(ms). 네트워크 제외. 모르면 비어 있다
 *     (spec/interfaces/query-engine.md §9.3)
 */
public record CountOutcome(
        long tookMillis,
        OptionalLong scannedRows,
        long count,
        boolean approximate,
        OptionalLong storeTookMillis) {

    /** 저장소 안 실행 시간을 모르는 엔진이 쓰는 생성자. §9.3: 기존 생성자를 남긴다. */
    public CountOutcome(long tookMillis, OptionalLong scannedRows, long count, boolean approximate) {
        this(tookMillis, scannedRows, count, approximate, OptionalLong.empty());
    }
}
