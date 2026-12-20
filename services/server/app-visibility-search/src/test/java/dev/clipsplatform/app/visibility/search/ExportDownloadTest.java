package dev.clipsplatform.app.visibility.search;

// /download의 응답 조립 (H28): 파일을 문자열로 읽지 않고 경로·길이만 담아, 출력의 sendFile로 넘기는지 본다.
// 바이트가 실제로 그대로 나가는지는 bootstrap의 ExchangeSinkFileTest가 루프백 HTTP로 본다.

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExportDownloadTest {

    /** UTF-8로 풀 수 없는 바이트. 고치기 전 Files.readString은 여기서 MalformedInputException을 던졌다. */
    private static final byte[] NOT_UTF8 = {(byte) 0xFF, (byte) 0xFE, 'r', 'a', 'w', (byte) 0x80, '\n'};

    @Test
    @DisplayName("UTF-8이 아닌 원본도 응답이 된다 — 본문은 파일 경로·길이이고 문자열 본문은 비어 있다")
    void fileResponseCarriesThePathNotTheContent(@TempDir Path dir) throws IOException {
        Path file = Files.write(dir.resolve("x.log"), NOT_UTF8);

        ApiResponse response = ExportEndpoints.fileResponse(file, "clips-export-x.log", "rid-1");

        assertEquals(200, response.status());
        assertEquals("application/octet-stream", response.contentType());
        assertEquals("", response.body());
        assertEquals(new ApiResponse.FileBody(file, NOT_UTF8.length), response.file().orElseThrow());
        assertEquals("attachment; filename=\"clips-export-x.log\"", response.headers().get("Content-Disposition"));
        assertEquals("rid-1", response.headers().get("X-Request-Id"));
        assertArrayEquals(NOT_UTF8, Files.readAllBytes(response.file().orElseThrow().path()));
    }

    @Test
    @DisplayName("파일 응답은 출력의 sendFile로 간다 — 문자 출력(start)을 열지 않는다")
    void streamingResponseHandsTheFileToTheSink(@TempDir Path dir) throws IOException {
        Path file = Files.write(dir.resolve("x.log"), NOT_UTF8);
        RecordingSink sink = new RecordingSink();

        new StreamingResponse(sink, "rid-2").complete(ExportEndpoints.fileResponse(file, "x.log", "rid-2"));

        assertEquals(file, sink.file);
        assertEquals(NOT_UTF8.length, sink.length);
        assertEquals(200, sink.status);
        assertTrue(sink.headers.containsKey("Content-Disposition"));
    }

    @Test
    @DisplayName("파일 본문과 문자열 본문을 함께 둘 수 없다")
    void fileAndTextBodyAreExclusive(@TempDir Path dir) {
        ApiResponse.FileBody body = new ApiResponse.FileBody(dir.resolve("x.log"), 1);
        assertThrows(IllegalArgumentException.class,
                () -> new ApiResponse(200, "text/plain", Map.of(), "text", Optional.of(body)));
    }

    private static final class RecordingSink implements ResponseSink {

        int status;
        Map<String, String> headers = Map.of();
        Path file;
        long length = -1;

        @Override
        public Appendable start(int status, String contentType, Map<String, String> headers) {
            throw new AssertionError("파일 응답이 문자 출력을 열었다");
        }

        @Override
        public void sendFile(int status, String contentType, Map<String, String> headers, Path file, long length) {
            this.status = status;
            this.headers = headers;
            this.file = file;
            this.length = length;
        }
    }
}
