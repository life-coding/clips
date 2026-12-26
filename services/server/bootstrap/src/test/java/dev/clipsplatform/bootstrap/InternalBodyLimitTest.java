package dev.clipsplatform.bootstrap;

// 내부 API 본문 상한은 바이트로 잰다: 다바이트 글자가 든 본문이 상한을 넘으면 글자 수가 상한 아래여도 413(잘린 채 400이 되지 않게).

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class InternalBodyLimitTest {

    @Test
    void multibyteBodyOverTheByteLimitIsTooLarge() throws Exception {
        int limit = 1 << 20;
        // 한글 한 글자 = UTF-8 3바이트. 글자 수(약 0.4 Mi)는 상한 아래지만 바이트 수는 상한을 넘는다.
        String body = "가".repeat(limit / 3 + 10);
        assertTrue(body.length() < limit);
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        assertTrue(bytes.length > limit);
        assertEquals(Optional.empty(), InternalServer.readCapped(new ByteArrayInputStream(bytes), limit));
    }

    @Test
    void bodyAtTheLimitIsRead() throws Exception {
        byte[] bytes = "a".repeat(64).getBytes(StandardCharsets.US_ASCII);
        assertEquals(Optional.of("a".repeat(64)), InternalServer.readCapped(new ByteArrayInputStream(bytes), 64));
        assertEquals(Optional.empty(), InternalServer.readCapped(new ByteArrayInputStream(bytes), 63));
    }
}
