package dev.clipsplatform.app.visibility.search;

// 스트리밍 입구 handle(ApiRequest, ResponseSink)의 확정 시점과 실패 처리 (H4 결정 1·2).

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.Capabilities;
import dev.clipsplatform.data.query.CountOutcome;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryEngine;
import dev.clipsplatform.data.query.QueryEngineRegistry;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.RowSink;
import dev.clipsplatform.data.query.SearchOutcome;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.CountQuery;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class StreamingApiTest {

    private static final String PATH = "/api/v1/logs/search";
    private static final String DENY = "{\"dsl\":\"action = deny\",\"time_range\":" + ApiFixture.dayRange() + "}";

    @Test
    @DisplayName("스트리밍 응답은 버퍼 응답과 같은 상태·헤더·본문이다")
    void streamingMatchesBuffered() throws ResponseAbortedException {
        QueryApi api = ApiFixture.api();
        ApiRequest request = ApiRequest.post(PATH, DENY).withHeader("X-Request-Id", "same-id");
        RecordingSink sink = new RecordingSink();
        api.handle(request, sink);
        ApiResponse buffered = api.handle(request);

        assertEquals(1, sink.starts);
        assertEquals(200, sink.status);
        assertEquals(buffered.contentType(), sink.contentType);
        assertEquals(buffered.headers(), sink.headers);
        // took_ms·store_took_ms는 실행마다 재는 시간이라 두 번 실행하면 다를 수 있다(CI에서 가끔 1ms 차이로 실패했다).
        // 그 두 칸만 비교에서 빼고 나머지 본문은 통째로 같아야 한다. 측정값 칸이 있는지는 따로 확인한다.
        JsonObject bufferedBody = ApiFixture.parse(buffered.body());
        JsonObject streamedBody = ApiFixture.parse(sink.body.toString());
        assertTrue(meta(bufferedBody).has("took_ms"));
        assertTrue(meta(streamedBody).has("took_ms"));
        assertEquals(meta(bufferedBody).has("store_took_ms"), meta(streamedBody).has("store_took_ms"));
        assertEquals(withoutMeasuredTimes(bufferedBody).toJson(), withoutMeasuredTimes(streamedBody).toJson());
    }

    /** 실행마다 달라지는 측정값 칸(data-query.yaml SearchMeta). */
    private static final List<String> MEASURED_TIMES = List.of("took_ms", "store_took_ms");

    private static JsonObject meta(JsonObject body) {
        return (JsonObject) body.find("meta").orElseThrow();
    }

    private static JsonObject withoutMeasuredTimes(JsonObject body) {
        Map<String, Json> meta = new LinkedHashMap<>(meta(body).members());
        MEASURED_TIMES.forEach(meta::remove);
        Map<String, Json> members = new LinkedHashMap<>(body.members());
        members.put("meta", new JsonObject(meta));
        return new JsonObject(members);
    }

    @Test
    @DisplayName("첫 행이 엔진을 떠나는 순간 응답이 이미 확정되어 출력에 있다 (행을 모으지 않는다)")
    void rowsLeaveBeforeEngineFinishes() throws ResponseAbortedException {
        RecordingSink sink = new RecordingSink();
        List<String> seenWhileRunning = new ArrayList<>();
        QueryEngine engine = new WrappedEngine("memory", Integer.MAX_VALUE, null) {
            @Override
            void afterRow() {
                // 엔진이 아직 실행 중이다. 이 시점에 출력에 행이 이미 있어야 한다.
                seenWhileRunning.add(sink.starts + ":" + sink.body.toString().contains("\"fields\""));
            }
        };
        apiWith(engine).handle(ApiRequest.post(PATH, DENY), sink);

        assertEquals(List.of("1:true", "1:true"), seenWhileRunning);
    }

    @Test
    @DisplayName("첫 행 전에 엔진이 실패하면 오류 본문(problem)이 나간다")
    void failureBeforeFirstRowIsProblem() throws ResponseAbortedException {
        RecordingSink sink = new RecordingSink();
        apiWith(new WrappedEngine("memory", 0, ProblemTypes.LIMIT_EXCEEDED)).handle(ApiRequest.post(PATH, DENY), sink);

        assertEquals(1, sink.starts);
        assertEquals(422, sink.status);
        assertEquals(ApiResponse.PROBLEM_JSON, sink.contentType);
        assertEquals(ProblemTypes.LIMIT_EXCEEDED, JsonAt.text(ApiFixture.parse(sink.body.toString()), "/type"));
    }

    @Test
    @DisplayName("첫 행 뒤에 엔진이 실패하면 응답을 끝맺지 않고 ResponseAbortedException을 던진다")
    void failureAfterFirstRowAborts() {
        RecordingSink sink = new RecordingSink();
        QueryApi api = apiWith(new WrappedEngine("memory", 1, ProblemTypes.LIMIT_EXCEEDED));
        ApiRequest request = ApiRequest.post(PATH, DENY).withHeader("X-Request-Id", "abort-1");

        ResponseAbortedException aborted =
                assertThrows(ResponseAbortedException.class, () -> api.handle(request, sink));

        assertEquals(200, sink.status);
        assertEquals("abort-1", aborted.requestId());
        assertEquals(ProblemTypes.LIMIT_EXCEEDED, aborted.problemType());
        // 잘린 본문이다. 닫는 괄호와 meta가 없다.
        assertFalse(sink.body.toString().contains("\"meta\""));
    }

    @Test
    @DisplayName("버퍼 입구는 같은 실패를 원래의 오류 본문으로 돌려준다")
    void bufferedKeepsProblem() {
        QueryApi api = apiWith(new WrappedEngine("memory", 1, ProblemTypes.LIMIT_EXCEEDED));
        ApiResponse response = api.handle(ApiRequest.post(PATH, DENY));

        assertEquals(422, response.status());
        assertEquals(ProblemTypes.LIMIT_EXCEEDED, JsonAt.text(ApiFixture.parse(response.body()), "/type"));
    }

    @Test
    @DisplayName("출력을 열 수 없으면 ResponseAbortedException이다")
    void outputFailureAborts() {
        ResponseSink broken = (status, contentType, headers) -> {
            throw new IOException("클라이언트가 끊었다");
        };
        ResponseAbortedException aborted = assertThrows(ResponseAbortedException.class,
                () -> ApiFixture.api().handle(ApiRequest.post(PATH, DENY), broken));
        assertEquals(ProblemTypes.INTERNAL_ERROR, aborted.problemType());
    }

    @Test
    @DisplayName("본문 거절용 오류 응답은 등록부의 bad-request다")
    void badRequestResponse() {
        ApiResponse response = ApiFixture.api().badRequest(
                ApiRequest.post(PATH, "").withHeader("X-Request-Id", "big-1"), "요청 본문이 상한을 넘었다");
        assertEquals(400, response.status());
        assertEquals("big-1", response.headers().get("X-Request-Id"));
        assertTrue(response.body().contains(ProblemTypes.BAD_REQUEST));
    }

    private static QueryApi apiWith(QueryEngine engine) {
        FieldRegistry fields = SchemaFieldRegistry.load();
        return new QueryApi(new QueryExecutor(new QueryEngineRegistry(List.of(engine)), fields,
                QueryLimits.defaults()), fields, RequestIdentity.development());
    }

    /** 받은 상태·헤더·본문을 기록한다. */
    private static final class RecordingSink implements ResponseSink {
        private final StringBuilder body = new StringBuilder();
        private int starts;
        private int status;
        private String contentType;
        private Map<String, String> headers;

        @Override
        public Appendable start(int status, String contentType, Map<String, String> headers) {
            starts++;
            this.status = status;
            this.contentType = contentType;
            this.headers = Map.copyOf(headers);
            return body;
        }
    }

    /**
     * 표본 데이터의 기준 구현을 감싸, 행을 {@code rowsBeforeFailure}개 넘긴 뒤 실패하게 한다.
     * {@code failureType}이 null이면 실패하지 않는다.
     */
    private static class WrappedEngine implements QueryEngine {
        private final InMemoryQueryEngine delegate;
        private final int rowsBeforeFailure;
        private final String failureType;

        WrappedEngine(String name, int rowsBeforeFailure, String failureType) {
            this.delegate = new InMemoryQueryEngine(name, ApiFixture.records());
            this.rowsBeforeFailure = rowsBeforeFailure;
            this.failureType = failureType;
        }

        void afterRow() {
        }

        @Override
        public String name() {
            return delegate.name();
        }

        @Override
        public Capabilities capabilities() {
            return delegate.capabilities();
        }

        @Override
        public boolean available() {
            return true;
        }

        @Override
        public SearchOutcome search(SearchQuery query, ExecutionContext ctx, RowSink sink) throws QueryException {
            int[] passed = new int[1];
            SearchOutcome outcome = rowsBeforeFailure == 0 ? null : delegate.search(query, ctx, row -> {
                boolean more = sink.accept(row);
                passed[0]++;
                afterRow();
                return more && passed[0] < rowsBeforeFailure;
            });
            if (failureType != null) {
                throw new QueryException(failureType, "시험용 실패");
            }
            return outcome;
        }

        @Override
        public AggregationOutcome aggregate(AggregationQuery query, ExecutionContext ctx) throws QueryException {
            return delegate.aggregate(query, ctx);
        }

        @Override
        public CountOutcome count(CountQuery query, ExecutionContext ctx) throws QueryException {
            return delegate.count(query, ctx);
        }
    }
}
