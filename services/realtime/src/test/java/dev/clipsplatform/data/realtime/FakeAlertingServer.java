package dev.clipsplatform.data.realtime;

// 가짜 server 내부 포트(루프백): GET /internal/alerting/rules/snapshot(long-poll), POST /internal/alerting/firings.
// 받은 발동과 받은 시각을 남긴다. 앞의 몇 요청을 503으로 답하게 할 수 있다(재전송 시험).

import com.sun.net.httpserver.HttpExchange;
import dev.clipsplatform.platform.internalauth.InternalToken;
import com.sun.net.httpserver.HttpServer;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

final class FakeAlertingServer implements AutoCloseable {

    /** 받은 발동 하나. */
    record Received(String firingId, String kind, String ruleId, long count, String firstRecvTime, long receivedNanos,
            Instant receivedAt, List<String> groupValues) {
    }

    private final HttpServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final String snapshot;
    private final long revision;
    private final CountDownLatch closing = new CountDownLatch(1);
    final List<Received> firings = new CopyOnWriteArrayList<>();
    final AtomicInteger firingRequests = new AtomicInteger();
    final AtomicInteger snapshotRequests = new AtomicInteger();
    final AtomicInteger failFirst = new AtomicInteger();

    FakeAlertingServer(String snapshot, long revision) throws IOException {
        this.snapshot = snapshot;
        this.revision = revision;
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(executor);
        // 진짜 server 내부 포트처럼 내부 토큰(시험은 개발 기본값)이 없으면 401이다(FX10).
        server.createContext("/internal/alerting/rules/snapshot", exchange -> guarded(exchange, this::snapshot));
        server.createContext("/internal/alerting/firings", exchange -> guarded(exchange, this::firings));
        server.start();
    }

    final AtomicInteger unauthorized = new AtomicInteger();

    private void guarded(HttpExchange exchange, com.sun.net.httpserver.HttpHandler next) throws IOException {
        if (InternalToken.DEVELOPMENT_DEFAULT.equals(exchange.getRequestHeaders().getFirst(InternalToken.HEADER))) {
            next.handle(exchange);
            return;
        }
        try (exchange) {
            unauthorized.incrementAndGet();
            exchange.sendResponseHeaders(401, -1);
        }
    }

    URI base() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    private void snapshot(HttpExchange exchange) throws IOException {
        try (exchange) {
            snapshotRequests.incrementAndGet();
            String query = exchange.getRequestURI().getRawQuery();
            if (query != null && query.contains("since=" + revision)) {
                // long-poll: 바뀐 것이 없다. 닫힐 때까지(최대 wait) 붙잡았다가 304.
                try {
                    closing.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                exchange.sendResponseHeaders(304, -1);
                return;
            }
            send(exchange, 200, snapshot);
        }
    }

    private void firings(HttpExchange exchange) throws IOException {
        try (exchange) {
            long nanos = System.nanoTime();
            Instant at = Instant.now();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            firingRequests.incrementAndGet();
            JsonObject batch;
            try {
                batch = (JsonObject) Json.parse(body);
            } catch (Exception e) {
                send(exchange, 400, "{}");
                return;
            }
            JsonArray items = (JsonArray) batch.find("firings").orElseThrow();
            List<Received> parsed = new ArrayList<>();
            List<Json> results = new ArrayList<>();
            for (Json item : items.items()) {
                JsonObject firing = (JsonObject) item;
                List<String> values = new ArrayList<>();
                for (Json value : ((JsonArray) firing.find("group_values").orElseThrow()).items()) {
                    values.add(text((JsonObject) value, "field") + "=" + text((JsonObject) value, "value"));
                }
                parsed.add(new Received(text(firing, "firing_id"), text(firing, "kind"), text(firing, "rule_id"),
                        ((JsonNumber) firing.find("count").orElseThrow()).longValue(),
                        text(firing, "first_recv_time"), nanos, at, values));
                results.add(JsonObject.builder().put("firing_id", text(firing, "firing_id")).put("outcome", "opened")
                        .put("alert_id", Json.ofNull()).build());
            }
            if (failFirst.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                // 받은 것으로 치지 않는다(저장 실패) — realtime은 같은 묶음을 다시 보내야 한다.
                firings.addAll(parsed.stream().map(r -> new Received(r.firingId(), "rejected:" + r.kind(), r.ruleId(),
                        r.count(), r.firstRecvTime(), r.receivedNanos(), r.receivedAt(), r.groupValues())).toList());
                send(exchange, 503, "{\"type\":\"urn:problem:common.service-unavailable\",\"status\":503}");
                return;
            }
            firings.addAll(parsed);
            send(exchange, 200, JsonObject.builder().put("results", JsonArray.of(results)).build().toJson());
        }
    }

    private static String text(JsonObject object, String name) {
        return ((JsonString) object.find(name).orElseThrow()).value();
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Override
    public void close() {
        closing.countDown();
        server.stop(0);
        executor.shutdownNow();
    }
}
