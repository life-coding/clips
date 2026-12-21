package dev.clipsplatform.data.alerting;

// Webhook 발신(alerting.yaml "Webhook 발신"): 서명 헤더, 2xx만 성공, 리다이렉트를 따라가지 않는다, 루프백 대상 거절.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class WebhookSenderTest {

    // 서명 키는 실행마다 만든다 — 저장소에 키 모양 글자를 남기지 않는다(gitleaks).
    static final String SECRET = AlertingFixture.randomSecret();

    static Channels.Channel channel(String url) {
        return new Channels.Channel("ch-1", 0, "hook", Channels.WEBHOOK, true,
                JsonObject.builder().put("url", url).put("allow_http", true).build(), Optional.empty(),
                Optional.of(SECRET), Map.of("Authorization", "Bearer dev-not-a-real-token"), Optional.empty(),
                Instant.EPOCH, Instant.EPOCH);
    }

    @Test
    void signsAndDelivers() throws Exception {
        try (WebhookReceiver receiver = new WebhookReceiver()) {
            WebhookSender sender = new WebhookSender(address -> true, Clock.systemUTC());
            Delivery result = sender.send(channel(receiver.url()), "{\"schema_version\":1}", "d-1");
            assertTrue(result.delivered());
            assertEquals(200, result.statusCode().getAsInt());
            WebhookReceiver.Received request = receiver.next(5);
            assertNotNull(request);
            assertEquals("d-1", request.headers().get("X-Webhook-Id"));
            assertEquals("Bearer dev-not-a-real-token", request.headers().get("Authorization"));
            String expected = "v1=" + WebhookSender.sign(SECRET, request.headers().get("X-Webhook-Timestamp"),
                    request.body().getBytes(StandardCharsets.UTF_8));
            assertEquals(expected, request.headers().get("X-Webhook-Signature"));
        }
    }

    @Test
    void knownSignatureVector() {
        // HMAC-SHA256(key="key", "1.{}") — 받는 쪽 구현과 맞춰 볼 고정 값(python hmac로 계산).
        assertEquals("1ba6b8171186efc613e8bcc0cbdab2748f24984d7c5a84faa2637afa0e40d224",
                WebhookSender.sign("key", "1", "{}".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void redirectIsFailureNotFollowed() throws Exception {
        try (WebhookReceiver receiver = new WebhookReceiver()) {
            receiver.respondWith(302);
            Delivery result = new WebhookSender(address -> true, Clock.systemUTC())
                    .send(channel(receiver.url()), "{}", "d-2");
            assertFalse(result.delivered());
            assertEquals("http_status", result.category().orElseThrow());
            assertEquals(302, result.statusCode().getAsInt());
            receiver.next(5);
            assertEquals(0, receiver.pending());
        }
    }

    @Test
    void standardPolicyBlocksLoopbackAtSendTime() throws Exception {
        try (WebhookReceiver receiver = new WebhookReceiver()) {
            Delivery result = new WebhookSender(AddressPolicy.standard(), Clock.systemUTC())
                    .send(channel(receiver.url()), "{}", "d-3");
            assertEquals("address_blocked", result.category().orElseThrow());
            assertEquals(null, receiver.next(1));
        }
    }

    @Test
    void standardPolicy() throws Exception {
        AddressPolicy policy = AddressPolicy.standard();
        assertFalse(policy.allowed(java.net.InetAddress.getByName("169.254.169.254")));
        assertFalse(policy.allowed(java.net.InetAddress.getByName("127.0.0.1")));
        assertFalse(policy.allowed(java.net.InetAddress.getByName("0.0.0.0")));
        assertFalse(policy.allowed(java.net.InetAddress.getByName("fe80::1")));
        assertFalse(policy.allowed(java.net.InetAddress.getByName("::1")));
        assertTrue(policy.allowed(java.net.InetAddress.getByName("10.1.2.3")));
        assertTrue(policy.allowed(java.net.InetAddress.getByName("192.168.0.10")));
    }
}
