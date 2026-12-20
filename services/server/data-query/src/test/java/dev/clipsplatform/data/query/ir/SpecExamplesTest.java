package dev.clipsplatform.data.query.ir;

// 완료 기준: spec/ir/examples/의 모든 예제가 읽히고, 검증을 통과하고, InMemoryQueryEngine에서 실행된다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.AggregationExecution;
import dev.clipsplatform.data.query.ExecutionOptions;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryEngineRegistry;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.SampleRecords;
import dev.clipsplatform.data.query.SearchExecution;
import dev.clipsplatform.data.query.SpecFiles;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class SpecExamplesTest {

    private static final QueryCaller CALLER =
            new QueryCaller(SampleRecords.TENANT, Set.of(), "test-request-id");

    private final QueryExecutor executor = new QueryExecutor(
            new QueryEngineRegistry(List.of(new InMemoryQueryEngine(SampleRecords.all()))),
            SchemaFieldRegistry.load(),
            QueryLimits.defaults());

    static Stream<Path> searchExamples() {
        return SpecFiles.examples("search");
    }

    static Stream<Path> statsExamples() {
        return SpecFiles.examples("stats");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("searchExamples")
    @DisplayName("검색 예제가 읽히고 실행된다")
    void searchExampleRuns(Path path) throws JsonParseException, QueryException {
        SearchQuery example = IrReader.readSearchQuery(parse(path), "/ir");
        // 커서는 엔진이 만든 불투명 문자열이다. 예제에 적힌 자리표시 커서는 이 엔진의 것이 아니므로
        // 거절되어야 하고(§3.10, §4.7), 이어 읽기는 1페이지에서 받은 커서로 해야 한다.
        SearchQuery query = example;
        if (example.cursor().isPresent()) {
            QueryException rejected = assertThrows(QueryException.class,
                    () -> executor.search(example, CALLER, ExecutionOptions.defaults(), row -> true));
            assertEquals(ProblemTypes.INVALID_CURSOR, rejected.problemType());
            query = withCursor(example, firstPageCursor(example));
        }
        List<String> rows = new ArrayList<>();
        SearchExecution execution = executor.search(query, CALLER, ExecutionOptions.defaults(),
                row -> rows.add(Long.toString(row.timeMicros())));
        assertEquals("memory", execution.engine());
        assertEquals(rows.size(), execution.outcome().returnedRows());
        assertTrue(execution.outcome().scannedRows().isPresent(), "기준 구현은 스캔 행 수를 안다");
    }

    /** 같은 질의의 1페이지를 아주 작은 상한으로 돌려 실제 커서를 받는다. */
    private String firstPageCursor(SearchQuery example) throws QueryException {
        SearchQuery firstPage = new SearchQuery(example.comment(), example.timeRange(), example.filter(),
                example.sort(), java.util.Optional.empty(), java.util.Optional.of(1), example.fields(), example.source());
        QueryExecutor narrow = new QueryExecutor(
                new QueryEngineRegistry(List.of(new InMemoryQueryEngine(SampleRecords.all()))),
                SchemaFieldRegistry.load(),
                QueryLimits.defaults().withMaxRows(1));
        SearchExecution execution =
                narrow.search(firstPage, CALLER, ExecutionOptions.defaults(), row -> true);
        return execution.outcome().nextCursor().orElseThrow(
                () -> new IllegalStateException("1페이지에서 커서를 받지 못했다"));
    }

    private static SearchQuery withCursor(SearchQuery query, String cursor) {
        return new SearchQuery(query.comment(), query.timeRange(), query.filter(), query.sort(),
                java.util.Optional.of(cursor), query.limit(), query.fields(), query.source());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("statsExamples")
    @DisplayName("통계 예제가 읽히고 실행된다")
    void statsExampleRuns(Path path) throws JsonParseException, QueryException {
        AggregationQuery query = IrReader.readAggregationQuery(parse(path), "/ir");
        AggregationExecution execution = executor.aggregate(query, CALLER, ExecutionOptions.defaults());
        assertFalse(execution.outcome().columns().isEmpty(), "집계는 컬럼이 있어야 한다");
        for (List<Object> row : execution.outcome().rows()) {
            assertEquals(execution.outcome().columns().size(), row.size(),
                    "행은 컬럼과 같은 길이다 (spec/openapi/data-query.yaml StatsResult)");
        }
        assertTrue(execution.outcome().fromRollup().isEmpty(),
                "롤업 개념이 없는 엔진은 from_rollup을 비워 둔다 (§3.9)");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("searchExamples")
    @DisplayName("검색 예제는 읽고 다시 써도 같은 모델이 된다")
    void searchExampleRoundTrips(Path path) throws JsonParseException, IrException {
        SearchQuery query = IrReader.readSearchQuery(parse(path), "/ir");
        SearchQuery again = IrReader.readSearchQuery(Json.parse(IrWriter.write(query).toJson()), "/ir");
        assertEquals(query, again);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("statsExamples")
    @DisplayName("통계 예제는 읽고 다시 써도 같은 모델이 된다")
    void statsExampleRoundTrips(Path path) throws JsonParseException, IrException {
        AggregationQuery query = IrReader.readAggregationQuery(parse(path), "/ir");
        AggregationQuery again =
                IrReader.readAggregationQuery(Json.parse(IrWriter.write(query).toJson()), "/ir");
        assertEquals(query, again);
    }

    private static Json parse(Path path) throws JsonParseException {
        try {
            String text = Files.readString(path, StandardCharsets.UTF_8);
            Json value = Json.parse(text);
            assertNotNull(value);
            return value;
        } catch (IOException e) {
            throw new UncheckedIOException("예제를 읽을 수 없다: " + path, e);
        }
    }
}
