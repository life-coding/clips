package dev.clipsplatform.app.visibility.search;

// meta.store_took_ms (spec/openapi/data-query.yaml, query-engine.md §9.3): 원격 엔진이 저장소 안 실행 시간을
// 알려 주면 응답에 담고, 모르는 엔진(프로세스 안 엔진)이면 생략한다. 0으로 채우지 않는다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.Capabilities;
import dev.clipsplatform.data.query.CountOutcome;
import dev.clipsplatform.data.query.ExecutionContext;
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
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class StoreTookMetaTest {

    private static final long STORE_TOOK = 7;

    @Test
    @DisplayName("원격 엔진의 저장소 안 시간이 검색·통계 meta.store_took_ms로 나가고, 모르는 엔진이면 생략한다")
    void storeTookMillis() {
        QueryEngine memory = new InMemoryQueryEngine("memory", ApiFixture.records());
        FieldRegistry fields = SchemaFieldRegistry.load();
        QueryApi api = new QueryApi(new QueryExecutor(
                new QueryEngineRegistry(List.of(new StoreTimed(memory))), fields, QueryLimits.defaults()),
                fields, RequestIdentity.development());

        JsonObject search = ApiFixture.post(api, "/api/v1/logs/search",
                "{\"dsl\":\"action = deny\",\"time_range\":" + ApiFixture.dayRange() + "}");
        assertEquals(STORE_TOOK, JsonAt.number(search, "/meta/store_took_ms"));
        JsonObject stats = ApiFixture.post(api, "/api/v1/stats/query", "{\"ir\":{\"version\":\"v0\","
                + "\"time_range\":" + ApiFixture.dayRange() + ",\"aggregation\":{\"kind\":\"count\"}}}");
        assertEquals(STORE_TOOK, JsonAt.number(stats, "/meta/store_took_ms"));

        JsonObject plain = ApiFixture.post(ApiFixture.api(), "/api/v1/logs/search",
                "{\"dsl\":\"action = deny\",\"time_range\":" + ApiFixture.dayRange() + "}");
        assertFalse(((JsonObject) JsonAt.at(plain, "/meta")).has("store_took_ms"));
    }

    /** 결과에 저장소 안 시간을 붙이는 엔진. 이름은 기본 엔진과 같게 둔다. */
    private record StoreTimed(QueryEngine delegate) implements QueryEngine {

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
            SearchOutcome o = delegate.search(query, ctx, sink);
            return new SearchOutcome(o.tookMillis(), o.scannedRows(), o.returnedRows(), o.truncated(),
                    o.nextCursor(), o.warnings(), OptionalLong.of(STORE_TOOK));
        }

        @Override
        public AggregationOutcome aggregate(AggregationQuery query, ExecutionContext ctx) throws QueryException {
            AggregationOutcome o = delegate.aggregate(query, ctx);
            return new AggregationOutcome(o.tookMillis(), o.scannedRows(), o.columns(), o.rows(), o.fromRollup(),
                    o.rollupInterval(), o.truncated(), o.warnings(), OptionalLong.of(STORE_TOOK));
        }

        @Override
        public CountOutcome count(CountQuery query, ExecutionContext ctx) throws QueryException {
            return delegate.count(query, ctx);
        }
    }
}
