package dev.clipsplatform.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 콘솔 정적 파일(작업 OP1 T9): 같은 포트에서 화면 파일과 API를 나누고, 경로 조작을 막는다. */
class StaticFilesTest {

    /** API 쪽으로 넘어갔음을 알리는 상태 코드. 실제 ApiHandler 대신 쓴다. */
    private static final int API_STATUS = 299;

    @TempDir
    Path dir;

    private Path console;
    private HttpServer server;
    private HttpClient client;

    @BeforeEach
    void start() throws IOException {
        console = Files.createDirectories(dir.resolve("console"));
        Files.writeString(console.resolve("index.html"), "<!doctype html><title>console</title>", StandardCharsets.UTF_8);
        Files.createDirectories(console.resolve("assets"));
        Files.writeString(console.resolve("assets/app-1a2b.js"), "console.log(1)", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("secret.txt"), "outside", StandardCharsets.UTF_8);
        Files.writeString(console.resolve(".hidden"), "dot", StandardCharsets.UTF_8);

        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", StaticFiles.open(console, exchange -> {
            exchange.sendResponseHeaders(API_STATUS, -1);
            exchange.close();
        }));
        server.start();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void stop() {
        server.stop(0);
        client.close();
    }

    @Test
    void servesIndexAssetsAndClientRoutes() throws Exception {
        HttpResponse<String> index = get("/");
        assertEquals(200, index.statusCode());
        assertTrue(index.body().contains("console"));
        assertEquals("text/html; charset=utf-8", index.headers().firstValue("Content-Type").orElseThrow());
        assertEquals("no-cache", index.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals("DENY", index.headers().firstValue("X-Frame-Options").orElseThrow());
        assertEquals("nosniff", index.headers().firstValue("X-Content-Type-Options").orElseThrow());

        HttpResponse<String> asset = get("/assets/app-1a2b.js");
        assertEquals(200, asset.statusCode());
        assertEquals("console.log(1)", asset.body());
        assertTrue(asset.headers().firstValue("Cache-Control").orElseThrow().contains("immutable"));

        // 화면 주소(확장자 없음)는 index.html, 없는 파일(확장자 있음)은 404.
        HttpResponse<String> route = get("/monitor/system");
        assertEquals(200, route.statusCode());
        assertTrue(route.body().contains("console"));
        assertEquals(404, get("/assets/missing.js").statusCode());

        HttpResponse<Void> head = client.send(HttpRequest.newBuilder(uri("/assets/app-1a2b.js"))
                .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding());
        assertEquals(200, head.statusCode());
    }

    @Test
    void apiInternalAndWritesGoToApi() throws Exception {
        assertEquals(API_STATUS, get("/api/v1/session").statusCode());
        assertEquals(API_STATUS, get("/api").statusCode());
        assertEquals(API_STATUS, get("/internal/metrics").statusCode());
        HttpResponse<String> post = client.send(HttpRequest.newBuilder(uri("/index.html"))
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(API_STATUS, post.statusCode());
    }

    @Test
    void traversalAndHiddenFilesAreNotServed() throws Exception {
        // HttpClient는 ..를 정리해 보내므로 원시 요청 줄로 보낸다.
        for (String path : new String[] {"/../secret.txt", "/assets/../../secret.txt", "/%2e%2e/secret.txt",
                "/.hidden", "/assets//app-1a2b.js", "/a%5c..%5csecret.txt"}) {
            assertEquals(404, rawStatus(path), path);
        }
    }

    @Test
    void symlinkOutsideRootIsNotServed() throws Exception {
        Path link = console.resolve("leak.txt");
        try {
            Files.createSymbolicLink(link, dir.resolve("secret.txt"));
        } catch (IOException | UnsupportedOperationException e) {
            // Windows는 개발자 모드가 아니면 심볼릭 링크를 만들 수 없다. 리눅스(CI)에서 확인된다.
            org.junit.jupiter.api.Assumptions.abort("심볼릭 링크를 만들 수 없다: " + e.getClass().getSimpleName());
        }
        assertEquals(404, get("/leak.txt").statusCode());
    }

    @Test
    void directoryWithoutIndexIsRejectedAtStartup() throws IOException {
        Path empty = Files.createDirectories(dir.resolve("empty"));
        assertThrows(IOException.class, () -> StaticFiles.open(empty, exchange -> { }));
        assertThrows(IOException.class, () -> StaticFiles.open(dir.resolve("none"), exchange -> { }));
    }

    @Test
    void configKeyIsReadAndSummarized() {
        ServerConfig config = ServerConfig.from(Map.of(ServerConfig.HTTP_STATIC_DIR, "/opt/clips/current/console"),
                Map.of());
        assertEquals(Optional.of(Path.of("/opt/clips/current/console")), config.staticDir());
        assertTrue(config.toString().contains("console="));
        assertEquals(Optional.empty(), ServerConfig.from(Map.of(), Map.of()).staticDir());
    }

    @Test
    void contentTypes() {
        assertEquals("text/css; charset=utf-8", StaticFiles.contentType(Path.of("a.CSS")));
        assertEquals("application/octet-stream", StaticFiles.contentType(Path.of("noext")));
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path);
    }

    private int rawStatus(String path) throws IOException {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.getAddress().getPort())) {
            socket.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            String status = new String(socket.getInputStream().readNBytes(12), StandardCharsets.US_ASCII);
            return Integer.parseInt(status.substring(9, 12));
        }
    }
}
