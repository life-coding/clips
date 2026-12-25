package dev.clipsplatform.app.visibility.search;

// 통계 응답. 출처: spec/openapi/data-query.yaml의 StatsResponse.

import dev.clipsplatform.data.query.AggregationExecution;
import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.json.JsonWriter;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 집계 표를 응답으로 쓴다.
 *
 * <p>집계는 검색과 달리 결과가 상한 안에 들어오므로(차원 × limit, query-engine.md §4.8) 표 하나를
 * 받아 그대로 쓴다. 스트리밍이 필요 없다.
 */
final class StatsResponseWriter {

    private StatsResponseWriter() {
    }

    /**
     * @param out 응답 본문이 쌓이는 곳
     * @param execution 집계 실행 결과
     * @param requestId 응답 헤더 {@code X-Request-Id}와 같은 값
     * @param dataAsOf 자료 기준 시각(data-query.yaml {@code StatsMeta.data_as_of}). 모르면 비어 있다
     */
    static void write(Appendable out, AggregationExecution execution, String requestId,
            Optional<Instant> dataAsOf) {
        AggregationOutcome outcome = execution.outcome();
        JsonWriter writer = new JsonWriter(out);
        writer.beginObject();
        writer.name("meta");
        ResponseMeta.of(execution, requestId)
                .writeStatsTo(writer, outcome.fromRollup(), outcome.rollupInterval(), dataAsOf);
        writer.name("result").beginObject();
        writer.name("columns");
        ResultValues.writeColumns(writer, outcome.columns());
        writer.name("rows").beginArray();
        for (List<Object> row : outcome.rows()) {
            writer.beginArray();
            for (Object value : row) {
                ResultValues.writeScalar(writer, value);
            }
            writer.endArray();
        }
        writer.endArray();
        writer.endObject();
        writer.endObject();
    }
}
