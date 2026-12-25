package dev.clipsplatform.app.visibility.search;

// 응답의 meta. 출처: spec/openapi/data-query.yaml의 SearchMeta(검색)와 StatsMeta(통계).
//
// 이 값이 PoC의 저장소 비교 근거다. J(콘솔)와 I(bench)가 took_ms·scanned_rows로 두 저장소를 잰다
// (spec/openapi/data-query.yaml "측정값을 응답에 담는다").

import dev.clipsplatform.data.query.AggregationExecution;
import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.SearchExecution;
import dev.clipsplatform.data.query.SearchOutcome;
import dev.clipsplatform.data.query.json.JsonWriter;
import dev.clipsplatform.data.query.ir.TimeRange;
import dev.clipsplatform.data.query.ir.IrWriter;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * 실행 정보.
 *
 * <p>비어 있는 {@code OptionalLong}은 <b>엔진이 그 값을 모른다</b>는 뜻으로 {@code null}로 나가고,
 * 0으로 채우지 않는다 (spec/openapi/common.yaml §6, spec/interfaces/query-engine.md §3.9).
 *
 * @param engine 실제로 실행한 엔진 이름
 * @param engineDefaultUsed 요청에 {@code engine}이 없어 서버가 골랐으면 true
 * @param tookMillis 서버가 측정한 실행 시간(ms)
 * @param scannedRows 엔진이 훑은 행 수. 모르면 비어 있다
 * @param returnedRows 이 응답에 담긴 행 수
 * @param truncated 상한에 걸려 잘렸으면 true
 * @param limitApplied 실제로 적용된 행 수 상한. 집계에는 뜻이 없어 비어 있다
 * @param warnings 거절은 아니지만 알려야 하는 사항
 * @param requestId 응답 헤더 {@code X-Request-Id}와 같은 값
 * @param storeTookMillis 저장소 프로세스 안에서 잰 실행 시간. 원격 엔진만 안다. 모르면 비어 있고 응답에서
 *     생략한다 (spec/openapi/data-query.yaml {@code store_took_ms}: "null이거나 생략")
 * @param covered 실제로 읽은 구간이 요청과 다를 때만(원천 entities의 날 단위 넓힘). 없으면 응답에서 생략한다
 *     (data-query.yaml {@code ExecutionMetaBase.covered})
 */
record ResponseMeta(
        String engine,
        boolean engineDefaultUsed,
        long tookMillis,
        OptionalLong scannedRows,
        long returnedRows,
        boolean truncated,
        OptionalLong limitApplied,
        List<String> warnings,
        String requestId,
        OptionalLong storeTookMillis,
        Optional<TimeRange> covered) {

    ResponseMeta {
        warnings = List.copyOf(warnings);
    }

    /**
     * 검색 실행의 meta.
     *
     * @param returnedRows 응답에 실제로 쓴 행 수. 엔진이 센 값이 아니라 쓴 쪽이 센 값을 믿는다
     */
    static ResponseMeta of(SearchExecution execution, long returnedRows, String requestId) {
        SearchOutcome outcome = execution.outcome();
        return new ResponseMeta(execution.engine(), execution.engineDefaultUsed(), outcome.tookMillis(),
                outcome.scannedRows(), returnedRows, outcome.truncated(),
                OptionalLong.of(execution.limitApplied()), outcome.warnings(), requestId,
                outcome.storeTookMillis(), outcome.covered());
    }

    /** 집계 실행의 meta. 집계는 표 하나를 돌려주므로 행 수 상한이 뜻이 없다. */
    static ResponseMeta of(AggregationExecution execution, String requestId) {
        AggregationOutcome outcome = execution.outcome();
        return new ResponseMeta(execution.engine(), execution.engineDefaultUsed(), outcome.tookMillis(),
                outcome.scannedRows(), outcome.rows().size(), outcome.truncated(), OptionalLong.empty(),
                outcome.warnings(), requestId, outcome.storeTookMillis(), outcome.covered());
    }

    /** {@code SearchMeta}로 쓴다. */
    void writeTo(JsonWriter writer) {
        writer.beginObject();
        writeMembers(writer);
        writer.endObject();
    }

    /**
     * {@code StatsMeta}로 쓴다. {@code SearchMeta}에 롤업 사용 여부를 더한 것이다
     * ({@code allOf}).
     *
     * @param fromRollup 롤업에서 답했는지. 롤업 개념이 없는 엔진은 비어 있고 {@code null}로 나간다
     * @param rollupInterval 쓴 롤업 단위. 안 썼으면 비어 있다
     * @param dataAsOf 자료 기준 시각(응답 시각 − store 소비자 지연, H39). 모르면 비어 있고 응답에서 생략한다 — 0 지연으로 보이지 않게
     */
    void writeStatsTo(JsonWriter writer, Optional<Boolean> fromRollup, Optional<String> rollupInterval,
            Optional<java.time.Instant> dataAsOf) {
        writer.beginObject();
        writeMembers(writer);
        if (fromRollup.isPresent()) {
            writer.name("from_rollup").writeBool(fromRollup.get());
        } else {
            writer.name("from_rollup").writeNull();
        }
        if (rollupInterval.isPresent()) {
            writer.name("rollup_interval").writeString(rollupInterval.get());
        } else {
            writer.name("rollup_interval").writeNull();
        }
        if (dataAsOf.isPresent()) {
            writer.name("data_as_of").writeString(IrWriter.format(dataAsOf.get()));
        }
        writer.endObject();
    }

    private void writeMembers(JsonWriter writer) {
        writer.name("engine").writeString(engine);
        writer.name("engine_default_used").writeBool(engineDefaultUsed);
        writer.name("took_ms").writeNumber(tookMillis);
        // 모르면 생략한다. 프로세스 안 엔진(memory·clickhouse 등)의 응답 모양을 바꾸지 않기 위해서다.
        if (storeTookMillis.isPresent()) {
            writer.name("store_took_ms").writeNumber(storeTookMillis.getAsLong());
        }
        writeOptional(writer, "scanned_rows", scannedRows);
        writer.name("returned_rows").writeNumber(returnedRows);
        writer.name("truncated").writeBool(truncated);
        writeOptional(writer, "limit_applied", limitApplied);
        writer.name("warnings").beginArray();
        for (String warning : warnings) {
            writer.writeString(warning);
        }
        writer.endArray();
        writer.name("request_id").writeString(requestId);
        if (covered.isPresent()) {
            writer.name("covered").beginObject();
            writer.name("from").writeString(IrWriter.format(covered.get().from()));
            writer.name("to").writeString(IrWriter.format(covered.get().to()));
            writer.endObject();
        }
    }

    private static void writeOptional(JsonWriter writer, String name, OptionalLong value) {
        if (value.isPresent()) {
            writer.name(name).writeNumber(value.getAsLong());
        } else {
            writer.name(name).writeNull();
        }
    }
}
