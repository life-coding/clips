package dev.clipsplatform.data.lucene;

// 이름 하나가 모듈마다 다른 타입인 경우(schema field-index의 다중 타입 칸). 필터는 기준 구현과 같게 답하고,
// 원격 스트림은 retype을 협상한 어댑터에게는 재선언으로, 옛 어댑터에게는 값을 빼고 경고로 보낸다(S3, R.1~R.5).

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.SearchOutcome;
import dev.clipsplatform.data.query.engine.remote.RemoteEngineConfig;
import dev.clipsplatform.data.query.engine.remote.RemoteQueryEngine;
import dev.clipsplatform.data.query.engine.remote.RemoteWire;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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
    @DisplayName("필터는 기준 구현과 같고, 원격 스트림은 새 어댑터에 재선언·옛 어댑터에 값 빼기+경고")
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

            // 원격(S3): 새 어댑터는 retype을 협상해 두 행 모두 제 타입으로 받는다(R.3·R.4).
            QueryServer server = new QueryServer(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 1,
                    fixture.engine, SchemaFieldRegistry.load(), () -> "{}");
            URI base = URI.create("http://127.0.0.1:" + server.port());
            try (server; RemoteQueryEngine remote = new RemoteQueryEngine(RemoteEngineConfig.of("lucene", base))) {
                List<String> rows = new ArrayList<>();
                SearchOutcome outcome = remote.search(ALL_ASC, ctx, row -> rows.add(Results.describe(row)));
                assertEquals(2, rows.size());
                assertTrue(rows.get(0).contains("dual=STRING:text"), rows.get(0));
                assertTrue(rows.get(1).contains("dual=INT64:7"), "재선언 뒤의 행은 새 타입으로 읽는다: " + rows.get(1));
                assertTrue(outcome.warnings().isEmpty(), outcome.warnings().toString());
                assertEquals(Results.search(fixture.engine, ALL_ASC, ctx).rows(), rows, "직접 호출과 같다");

                // 줄 모양: 협상하면 바뀐 필드만 다시 선언한다(R.2).
                List<String> negotiated = rawStream(base, RemoteWire.FEATURE_RETYPE);
                assertEquals("{\"types\":{\"dual\":\"int64\"}}", negotiated.get(2), negotiated.toString());

                // 옛 어댑터(헤더 없음, 모르는 토큰만, 상한 초과 값): 재선언 없이 값을 빼고 필드·행 수를 경고한다(R.5).
                for (String header : java.util.Arrays.asList(null, "future-feature", "retype".repeat(50))) {
                    List<String> lines = rawStream(base, header);
                    assertEquals(1, lines.stream().filter(l -> l.startsWith("{\"types\"")).count(), lines.toString());
                    assertTrue(!lines.get(2).contains("dual"), "타입이 바뀐 값은 싣지 않는다: " + lines.get(2));
                    String end = lines.get(lines.size() - 1);
                    assertTrue(end.contains("dual") && end.contains("1개 행"), end);
                }
            }
        }
    }

    private static final SearchQuery ALL_ASC = parse("{\"version\":\"v0\"," + RANGE
            + ",\"sort\":[{\"field\":\"event_time\",\"order\":\"asc\"}]}");

    private static SearchQuery parse(String ir) {
        try {
            return IrReader.readSearchQuery(Json.parse(ir), "/ir");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 어댑터를 거치지 않고 검색 스트림의 줄을 그대로 받는다. 옛 어댑터(헤더 없음)를 흉내 낼 수 있다. */
    private static List<String> rawStream(URI base, String features) throws Exception {
        String body = "{\"ir\":" + dev.clipsplatform.data.query.ir.IrWriter.write(ALL_ASC).toJson()
                + ",\"context\":" + RemoteWire.writeContext(Results.context(Dataset.TENANT)).toJson() + "}";
        HttpRequest.Builder request = HttpRequest.newBuilder(base.resolve(RemoteWire.PATH_SEARCH))
                .header(RemoteWire.HEADER_REQUEST_ID, "raw")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (features != null) {
            request.header(RemoteWire.HEADER_STREAM_FEATURES, features);
        }
        try (HttpClient http = HttpClient.newHttpClient()) {
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), response.body());
            return List.of(response.body().split("\n"));
        }
    }
}
