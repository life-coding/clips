package dev.clipsplatform.data.query;

import dev.clipsplatform.data.query.ir.TimeRange;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * 집계 실행 결과.
 *
 * <p>표 형태와 컬럼 이름 규칙은 spec/ir/README.md §5가 정한다. 비어 있는 시계열 버킷은 넣지 않는다.
 *
 * @param tookMillis 실행 시간(ms)
 * @param scannedRows 훑은 행 수. 모르면 비어 있다
 * @param columns 컬럼 정의
 * @param rows 행마다 {@code columns}와 같은 길이. 값은 스칼라 또는 null
 * @param fromRollup 롤업에서 답했으면 {@code Optional.of(true)}. 롤업 개념이 없는 엔진은 비어 있다
 * @param rollupInterval 쓴 롤업 단위 ({@code "1m"}, {@code "1h"}, {@code "1d"}). 안 썼으면 비어 있다
 * @param truncated 상한에 걸려 잘렸으면 true
 * @param warnings 알려야 하는 사항
 * @param storeTookMillis 저장소 프로세스 안에서 잰 실행 시간(ms). 네트워크 제외. 모르면 비어 있다
 *     (spec/interfaces/query-engine.md §9.3)
 * @param covered 실제로 읽은 구간이 요청 범위와 다를 때만 있다 — 원천 entities의 날 단위 넓힘(spec/ir/README.md §3.4,
 *     data-query.yaml {@code ExecutionMetaBase.covered}). 요청 범위 그대로 읽었으면 비어 있다
 */
public record AggregationOutcome(
        long tookMillis,
        OptionalLong scannedRows,
        List<ResultColumn> columns,
        List<List<Object>> rows,
        Optional<Boolean> fromRollup,
        Optional<String> rollupInterval,
        boolean truncated,
        List<String> warnings,
        OptionalLong storeTookMillis,
        Optional<TimeRange> covered) {

    public AggregationOutcome {
        columns = List.copyOf(columns);
        rows = Collections.unmodifiableList(rows.stream().map(AggregationOutcome::copyRow).toList());
        warnings = List.copyOf(warnings);
    }

    /** 요청 범위 그대로 읽은 결과(covered 없음). H19 전 생성자를 남긴다. */
    public AggregationOutcome(long tookMillis, OptionalLong scannedRows, List<ResultColumn> columns,
            List<List<Object>> rows, Optional<Boolean> fromRollup, Optional<String> rollupInterval,
            boolean truncated, List<String> warnings, OptionalLong storeTookMillis) {
        this(tookMillis, scannedRows, columns, rows, fromRollup, rollupInterval, truncated, warnings, storeTookMillis,
                Optional.empty());
    }

    /** 같은 결과에 읽은 구간을 붙인다. */
    public AggregationOutcome withCovered(Optional<TimeRange> range) {
        return new AggregationOutcome(tookMillis, scannedRows, columns, rows, fromRollup, rollupInterval, truncated,
                warnings, storeTookMillis, range);
    }

    /** 저장소 안 실행 시간을 모르는 엔진이 쓰는 생성자. §9.3: 기존 생성자를 남긴다. */
    public AggregationOutcome(long tookMillis, OptionalLong scannedRows, List<ResultColumn> columns,
            List<List<Object>> rows, Optional<Boolean> fromRollup, Optional<String> rollupInterval,
            boolean truncated, List<String> warnings) {
        this(tookMillis, scannedRows, columns, rows, fromRollup, rollupInterval, truncated, warnings,
                OptionalLong.empty());
    }

    /** {@code List.copyOf}는 null 요소를 거절한다. 집계 값에는 null이 올 수 있다(빈 칸). */
    private static List<Object> copyRow(List<Object> row) {
        return Collections.unmodifiableList(new ArrayList<>(row));
    }
}
