package dev.clipsplatform.bootstrap;

// GET /internal/metrics의 모양을 spec/openapi/ops-metrics.yaml의 ProcessMetrics·ProcessResources 원본과 대조한다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import java.io.IOException;
import java.io.Reader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

class MetricsTest {

    @Test
    @DisplayName("루프백에서 GET /internal/metrics가 명세의 ProcessMetrics 모양으로 온다")
    void processMetricsMatchSpec() throws Exception {
        try (QueryServer server = ServerApplication.serve(Fixture.config(Map.of()),
                List.of(new InMemoryQueryEngine(List.of())), System.nanoTime())) {
            HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + server.port() + MetricsHandler.PATH)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            JsonObject body = Fixture.parse(response.body());

            Map<String, Object> schemas = schemas();
            assertShape(body, schema(schemas, "ProcessMetrics"));
            assertShape((JsonObject) Fixture.at(body, "/resources"), schema(schemas, "ProcessResources"));
            assertEquals("server", Fixture.text(body, "/process"));
            assertEquals("jvm", Fixture.text(body, "/resources/runtime"));
            // 모르는 값은 0이 아니라 null이다.
            assertEquals("null", Fixture.at(body, "/resources/rss_bytes").toJson());
            // query(S4): 끊긴 스트림 수는 아는 값이므로 0이고, 등록된 엔진마다 몫이 있다. 재지 않는 값은 생략한다.
            JsonObject query = (JsonObject) Fixture.at(body, "/query");
            assertShape(query, schema(schemas, "QueryMetrics"));
            assertShape((JsonObject) Fixture.at(body, "/query/by_engine/0"), schema(schemas, "QueryEngineMetrics"));
            assertEquals(0L, Fixture.number(body, "/query/stream_aborted_total"));
            assertEquals("memory", Fixture.text(body, "/query/by_engine/0/engine"));
            assertEquals(0L, Fixture.number(body, "/query/by_engine/0/stream_aborted_total"));
            assertEquals(false, query.has("qps"));
        }
    }

    @Test
    @DisplayName("/internal/metrics 밑의 다른 경로와 POST는 지표가 아니라 404다")
    void onlyExactGet() throws Exception {
        try (QueryServer server = ServerApplication.serve(Fixture.config(Map.of()),
                List.of(new InMemoryQueryEngine(List.of())), System.nanoTime())) {
            HttpClient client = HttpClient.newHttpClient();
            URI other = URI.create("http://127.0.0.1:" + server.port() + MetricsHandler.PATH + "/x");
            URI exact = URI.create("http://127.0.0.1:" + server.port() + MetricsHandler.PATH);
            assertEquals(404, client.send(HttpRequest.newBuilder(other).GET().build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(404, client.send(HttpRequest.newBuilder(exact)
                    .POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode());
        }
    }

    private static void assertShape(JsonObject object, Map<String, Object> schema) {
        @SuppressWarnings("unchecked")
        Set<String> allowed = ((Map<String, Object>) schema.get("properties")).keySet();
        @SuppressWarnings("unchecked")
        List<String> required = (List<String>) schema.getOrDefault("required", List.of());
        for (String name : object.names()) {
            assertTrue(allowed.contains(name), "명세에 없는 필드: " + name);
        }
        for (String name : required) {
            assertTrue(object.has(name), "필수 필드가 없다: " + name);
            Json value = object.find(name).orElseThrow();
            assertTrue(!"null".equals(value.toJson()), "필수 필드가 null이다: " + name);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> schema(Map<String, Object> schemas, String name) {
        return (Map<String, Object>) schemas.get(name);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> schemas() throws IOException {
        Path spec = Path.of(System.getProperty("spec.dir"), "openapi", "ops-metrics.yaml");
        try (Reader reader = Files.newBufferedReader(spec, StandardCharsets.UTF_8)) {
            Map<String, Object> root = new Yaml().load(reader);
            return (Map<String, Object>) ((Map<String, Object>) root.get("components")).get("schemas");
        }
    }
}
