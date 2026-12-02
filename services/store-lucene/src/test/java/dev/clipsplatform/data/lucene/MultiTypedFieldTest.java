package dev.clipsplatform.data.lucene;

// 이름 하나가 모듈마다 다른 타입인 경우(schema/README.md §7, field-index.json에 15개). 필터는 기준 구현과 같게
// 답하고, 원격 스트림은 타입을 다시 선언할 수 없으므로(remote-query.yaml v0) 그 값을 빼고 경고한다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.SearchOutcome;
import dev.clipsplatform.data.query.engine.remote.RemoteEngineConfig;
import dev.clipsplatform.data.query.engine.remote.RemoteQueryEngine;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MultiTypedFieldTest {

    private static final String RANGE =
            "\"time_range\":{\"from\":\"2026-11-19T00:00:00Z\",\"to\":\"2026-11-21T00:00:00Z\"}";

    @TempDir
    Path dir;

    @Test
    @DisplayName("필터는 리터럴 타입과 맞는 값만 맞히고(기준 구현과 같다), 원격 스트림은 다른 타입 값을 빼고 경고한다")
    void dualTypedName() throws Exception {
        try (LuceneFixture fixture = new LuceneFixture(dir, Dataset.catalog())) {
            List<TestRecord> records = Dataset.dualTypedRecords(fixture.catalog, 0);
            fixture.write(records);
            fixture.writer.flush();
            InMemoryQueryEngine memory = new InMemoryQueryEngine(Dataset.memory(fixture.catalog, records));
            ExecutionContext ctx = Results.context(Dataset.TENANT);
            for (String filter : List.of(
                    "{\"op\":\"eq\",\"field\":\"dual\",\"value\":{\"type\":\"int64\",\"value\":7}}",
                    "{\"op\":\"contains\",\"field\":\"dual\",\"value\":\"EX\"}",
                    "{\"op\":\"ne\",\"field\":\"dual\",\"value\":{\"type\":\"string\",\"value\":\"text\"}}",
                    "{\"op\":\"gt\",\"field\":\"dual\",\"value\":{\"type\":\"int64\",\"value\":1}}")) {
                SearchQuery query = IrReader.readSearchQuery(
                        Json.parse("{\"version\":\"v0\"," + RANGE + ",\"filter\":" + filter + "}"), "/ir");
                Results.Search expected = Results.search(memory, query, ctx);
                assertEquals(1, expected.rows().size(), filter);
                assertEquals(expected.rows(), Results.search(fixture.engine, query, ctx).rows(), filter);
            }

            // 원격: 스키마 검증기를 거치지 않는 서버를 쓸 수 없으므로 검증을 통과하는 질의(필터 없음)로 본다.
            QueryServer server = new QueryServer(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 1,
                    fixture.engine, SchemaFieldRegistry.load(), () -> "{}");
            try (server; RemoteQueryEngine remote = new RemoteQueryEngine(RemoteEngineConfig.of("lucene",
                    URI.create("http://127.0.0.1:" + server.port())))) {
                SearchQuery all = IrReader.readSearchQuery(Json.parse("{\"version\":\"v0\"," + RANGE
                        + ",\"sort\":[{\"field\":\"event_time\",\"order\":\"asc\"}]}"), "/ir");
                List<String> rows = new ArrayList<>();
                SearchOutcome outcome = remote.search(all, ctx, row -> rows.add(Results.describe(row)));
                assertEquals(2, rows.size());
                assertTrue(rows.get(0).contains("dual=STRING:text"), rows.get(0));
                assertTrue(!rows.get(1).contains("dual="), "타입이 바뀐 값은 싣지 않는다: " + rows.get(1));
                assertTrue(outcome.warnings().stream().anyMatch(w -> w.contains("dual")), outcome.warnings().toString());
            }
        }
    }
}
