package dev.clipsplatform.data.alerting;

// Webhook 발신(alerting.yaml "Webhook 발신"): 서명 헤더, 2xx만 성공, 리다이렉트를 따라가지 않는다, 루프백 대상 거절.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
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
    void endlessBodyDoesNotHoldTheSender() throws Exception {
        // 200 머리를 보낸 뒤 본문을 끝없이 조금씩 흘리는 상대: 머리만 보고 닫아야 한다(본문 끝까지 읽으면 영영 돌아오지 않는다).
        try (java.net.ServerSocket server = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            Thread peer = Thread.ofVirtual().start(() -> trickle(server));
            long started = System.nanoTime();
            Delivery result = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> new WebhookSender(address -> true,
                    Clock.systemUTC(), Duration.ofSeconds(1)).send(channel("http://127.0.0.1:" + server.getLocalPort() + "/h"),
                            "{}", "d-4"));
            assertTrue(result.delivered(), result.toString());
            assertTrue(Duration.ofNanos(System.nanoTime() - started).toSeconds() < 5);
            peer.interrupt();
        }
    }

    @Test
    void silentPeerTimesOutWithinTheWholeLimit() throws Exception {
        // 연결은 받고 아무 답도 하지 않는 상대: 시도 전체 상한(여기서는 1초) 안에 timeout으로 끝난다.
        try (java.net.ServerSocket server = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            Thread peer = Thread.ofVirtual().start(() -> {
                try (java.net.Socket socket = server.accept()) {
                    // 연결을 쥔 채 아무것도 쓰지 않는다.
                    socket.setKeepAlive(true);
                    Thread.sleep(Duration.ofSeconds(30));
                } catch (Exception e) {
                    return;
                }
            });
            Delivery result = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> new WebhookSender(address -> true,
                    Clock.systemUTC(), Duration.ofSeconds(1)).send(channel("http://127.0.0.1:" + server.getLocalPort() + "/h"),
                            "{}", "d-5"));
            assertEquals("timeout", result.category().orElseThrow());
            peer.interrupt();
        }
    }

    private static void trickle(java.net.ServerSocket server) {
        try (java.net.Socket socket = server.accept()) {
            java.io.InputStream in = socket.getInputStream();
            // 요청 머리 끝(빈 줄)까지 읽고 본문은 버린다 — 머리를 보내기 전에 요청을 다 받아 둔다.
            int matched = 0;
            byte[] end = {'\r', '\n', '\r', '\n'};
            while (matched < 4) {
                int b = in.read();
                if (b < 0) {
                    return;
                }
                matched = b == end[matched] ? matched + 1 : (b == '\r' ? 1 : 0);
            }
            java.io.OutputStream out = socket.getOutputStream();
            out.write("HTTP/1.1 200 OK\r\nContent-Length: 100000000\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            for (int i = 0; i < 600; i++) {
                out.write('x');
                out.flush();
                Thread.sleep(50);
            }
        } catch (Exception e) {
            // 보내는 쪽이 닫으면 쓰기가 실패한다 — 그것이 기대한 끝이다.
            return;
        }
    }

    @Test
    void relayPolicyAllowsLoopbackOnly() throws Exception {
        AddressPolicy policy = AddressPolicy.relay();
        assertFalse(policy.allowed(java.net.InetAddress.getByName("169.254.169.254")));
        assertFalse(policy.allowed(java.net.InetAddress.getByName("0.0.0.0")));
        assertFalse(policy.allowed(java.net.InetAddress.getByName("fe80::1")));
        assertFalse(policy.allowed(java.net.InetAddress.getByName("::")));
        assertTrue(policy.allowed(java.net.InetAddress.getByName("127.0.0.1")));
        assertTrue(policy.allowed(java.net.InetAddress.getByName("10.1.2.3")));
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
