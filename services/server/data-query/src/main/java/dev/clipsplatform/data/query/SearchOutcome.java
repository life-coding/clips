package dev.clipsplatform.data.query;

import dev.clipsplatform.data.query.ir.TimeRange;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * 검색 실행 결과. 행은 sink로 이미 넘어갔다.
 *
 * @param tookMillis 엔진이 측정한 실행 시간(ms)
 * @param scannedRows 훑은 행 수. 엔진이 알 수 없으면 비어 있다. 0과 다르다
 * @param returnedRows sink에 넘긴 행 수
 * @param truncated 상한에 걸려 잘렸으면 true
 * @param nextCursor 다음 페이지 커서. 더 없으면 비어 있다
 * @param warnings 거절은 아니지만 알려야 하는 사항 (예: 전체 스캔으로 풀었다)
 * @param storeTookMillis 저장소 프로세스 안에서 잰 실행 시간(ms). 네트워크 제외. 모르면 비어 있다. 0과 다르다
 *     (spec/interfaces/query-engine.md §9.3)
 * @param covered 실제로 읽은 구간이 요청 범위와 다를 때만 있다(원천 entities의 날 단위 넓힘, {@link AggregationOutcome}과 같다)
 */
public record SearchOutcome(
        long tookMillis,
        OptionalLong scannedRows,
        long returnedRows,
        boolean truncated,
        Optional<String> nextCursor,
        List<String> warnings,
        OptionalLong storeTookMillis,
        Optional<TimeRange> covered) {

    public SearchOutcome {
        warnings = List.copyOf(warnings);
    }

    /** 요청 범위 그대로 읽은 결과(covered 없음). H19 전 생성자를 남긴다. */
    public SearchOutcome(long tookMillis, OptionalLong scannedRows, long returnedRows, boolean truncated,
            Optional<String> nextCursor, List<String> warnings, OptionalLong storeTookMillis) {
        this(tookMillis, scannedRows, returnedRows, truncated, nextCursor, warnings, storeTookMillis, Optional.empty());
    }

    /** 같은 결과에 읽은 구간을 붙인다. */
    public SearchOutcome withCovered(Optional<TimeRange> range) {
        return new SearchOutcome(tookMillis, scannedRows, returnedRows, truncated, nextCursor, warnings,
                storeTookMillis, range);
    }

    /** 저장소 안 실행 시간을 모르는 엔진(프로세스 안 엔진)이 쓰는 생성자. §9.3: 기존 생성자를 남긴다. */
    public SearchOutcome(long tookMillis, OptionalLong scannedRows, long returnedRows, boolean truncated,
            Optional<String> nextCursor, List<String> warnings) {
        this(tookMillis, scannedRows, returnedRows, truncated, nextCursor, warnings, OptionalLong.empty());
    }
}
