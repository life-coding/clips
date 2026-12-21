package dev.clipsplatform.data.alerting;

// 시험 Webhook 수신기(루프백). 받은 요청의 헤더·본문을 모으고, 정해 둔 상태 코드로 답한다.

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

final class WebhookReceiver implements AutoCloseable {

    record Received(Map<String, String> headers, String body, long receivedNanos) {
    }

    private final HttpServer server;
    private final BlockingQueue<Received> received = new LinkedBlockingQueue<>();
    private final AtomicInteger status = new AtomicInteger(200);

    WebhookReceiver() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/hook", exchange -> {
            try (exchange; InputStream in = exchange.getRequestBody()) {
                String body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> headers = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                exchange.getRequestHeaders().forEach((name, values) -> headers.put(name, values.get(0)));
                received.add(new Received(headers, body, System.nanoTime()));
                int code = status.get();
                if (code == 302) {
                    exchange.getResponseHeaders().set("Location", "http://169.254.169.254/latest/meta-data");
                }
                exchange.sendResponseHeaders(code, -1);
            }
        });
        server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
    }

    void respondWith(int code) {
        status.set(code);
    }

    Received next(long seconds) throws InterruptedException {
        return received.poll(seconds, TimeUnit.SECONDS);
    }

    int pending() {
        return received.size();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
