package dev.clipsplatform.bootstrap;

// 파일 본문(내보내기 /download)이 루프백 HTTP로 바이트 그대로, Content-Length와 함께 나가는지 본다 (H28).
// 고치기 전에는 파일을 Files.readString으로 읽어 UTF-8이 아닌 바이트에서 실패했고 1 GiB를 힙에 올렸다.

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExchangeSinkFileTest {

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("UTF-8이 아닌 바이트(0xFF 0xFE 등)가 그대로, Content-Length와 함께 나간다")
    void nonUtf8BytesGoOutUnchanged(@TempDir Path dir) throws Exception {
        // 앞에 깨진 UTF-8, 가운데 복사 버퍼보다 큰 무작위 바이트(버퍼 경계를 여러 번 넘는다), 끝에 개행.
        byte[] random = new byte[ExchangeSink.FILE_COPY_BUFFER_BYTES * 3 + 17];
        new Random(28).nextBytes(random);
        byte[] content = concat(new byte[] {(byte) 0xFF, (byte) 0xFE, 'a', (byte) 0xC3, '\n'}, random,
                new byte[] {'\n'});
        Path file = Files.write(dir.resolve("export.log"), content);
        serve(file, content.length);

        HttpResponse<byte[]> response = get();

        assertEquals(200, response.statusCode());
        assertArrayEquals(content, response.body(), "바이트가 바뀌었다");
        assertEquals(String.valueOf(content.length),
                response.headers().firstValue("content-length").orElseThrow());
        assertEquals("application/octet-stream", response.headers().firstValue("content-type").orElseThrow());
        assertEquals("nosniff", response.headers().firstValue("x-content-type-options").orElseThrow());
        assertEquals("attachment; filename=\"x.log\"",
                response.headers().firstValue("content-disposition").orElseThrow());
    }

    @Test
    @DisplayName("빈 파일은 본문 없이 Content-Length 0으로 끝난다")
    void emptyFile(@TempDir Path dir) throws Exception {
        Path file = Files.write(dir.resolve("empty.log"), new byte[0]);
        serve(file, 0);

        HttpResponse<byte[]> response = get();

        assertEquals(200, response.statusCode());
        assertEquals(0, response.body().length);
        assertEquals("0", response.headers().firstValue("content-length").orElseThrow());
    }

    @Test
    @DisplayName("파일이 알린 길이보다 짧으면 정상 종료하지 않는다 — 잘린 파일을 완결된 것으로 받지 않게")
    void shorterFileIsNotACompleteResponse(@TempDir Path dir) throws Exception {
        Path file = Files.write(dir.resolve("short.log"), new byte[] {1, 2, 3});
        serve(file, 10);

        assertThrows(IOException.class, this::get);
    }

    private void serve(Path file, long length) throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/download", exchange -> {
            ExchangeSink sink = new ExchangeSink(exchange);
            // ApiHandler와 같은 순서다: 본문을 보낸 뒤 finish. 실패하면 finish 없이 예외로 연결을 끊는다.
            sink.sendFile(200, "application/octet-stream",
                    Map.of("Content-Disposition", "attachment; filename=\"x.log\""), file, length);
            sink.finish();
        });
        server.start();
    }

    private HttpResponse<byte[]> get() throws IOException, InterruptedException {
        URI uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/download");
        return client.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(20)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    private static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] part : parts) {
            total += part.length;
        }
        byte[] out = new byte[total];
        int at = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, out, at, part.length);
            at += part.length;
        }
        return out;
    }
}
