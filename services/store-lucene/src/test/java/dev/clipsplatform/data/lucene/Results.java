package dev.clipsplatform.data.lucene;

// 엔진 결과를 비교할 수 있는 값으로 옮긴다. 행은 호출 중에만 유효하므로(§4.3) sink 안에서 바로 문자열로 만든다.

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.QueryEngine;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.ResultFieldCursor;
import dev.clipsplatform.data.query.ResultRow;
import dev.clipsplatform.data.query.SearchOutcome;
import dev.clipsplatform.data.query.ir.SearchQuery;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** 비교용 결과. */
final class Results {

    private Results() {
    }

    /** 검색 한 번의 행과 결과. */
    record Search(List<String> rows, SearchOutcome outcome) {
    }

    /** 집계 표(컬럼·행). 측정값은 엔진마다 다르므로 넣지 않는다. */
    record Table(List<?> columns, List<List<Object>> rows) {

        static Table of(AggregationOutcome outcome) {
            return new Table(outcome.columns(), outcome.rows());
        }
    }

    static ExecutionContext context(int tenant) {
        return context(tenant, Set.of(), 100_000, 0);
    }

    static ExecutionContext context(int tenant, Set<Integer> sites, long maxRows, long maxScanned) {
        return new ExecutionContext(tenant, sites, maxRows, maxScanned, 0, Duration.ofSeconds(30), "test-request");
    }

    static Search search(QueryEngine engine, SearchQuery query, ExecutionContext ctx) throws QueryException {
        List<String> rows = new ArrayList<>();
        SearchOutcome outcome = engine.search(query, ctx, row -> {
            rows.add(describe(row));
            return true;
        });
        return new Search(rows, outcome);
    }

    /** 행 하나를 순서에 기대지 않는 문자열로. 필드는 이름순, ip는 바이트, 원본은 base64. */
    static String describe(ResultRow row) {
        Map<String, String> fields = new TreeMap<>();
        ResultFieldCursor cursor = row.fields();
        while (cursor.next()) {
            fields.put(cursor.name(), cursor.type() + ":" + switch (cursor.type()) {
                case STRING, COUNTRY -> cursor.stringValue().toString();
                case INT32, INT64 -> Long.toString(cursor.longValue());
                case TIMESTAMP -> Long.toString(cursor.timestampMicrosValue());
                case DOUBLE -> Double.toString(cursor.doubleValue());
                case BOOL -> Boolean.toString(cursor.boolValue());
                case IP -> Arrays.toString(cursor.ipValue());
                case STRING_LIST -> cursor.stringListValue().toString();
                case INT64_LIST -> Arrays.toString(cursor.longListValue());
            });
        }
        return row.timeMicros() + " " + fields + " raw=" + row.raw().map(b -> Base64.getEncoder().encodeToString(b))
                .orElse("-");
    }
}
