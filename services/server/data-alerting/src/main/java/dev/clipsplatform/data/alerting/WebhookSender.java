package dev.clipsplatform.data.alerting;

// Webhook 발송 (alerting.yaml "Webhook 발신", webhooks.alertNotification, alerting.md §4.6).
//
// - 서명: X-Webhook-Signature = "v1=" + hex(HMAC-SHA256(채널 서명 키, X-Webhook-Timestamp + "." + 본문 바이트)).
// - 안전: 보낼 때마다 이름을 풀어 링크 로컬·루프백·미지정이면 보내지 않는다(address_blocked). 리다이렉트를 따라가지 않는다
//   (3xx = 실패). 시간 상한 3초. 응답 본문은 읽지 않고 버린다(상태 코드·시간만).
// - 이름 풀이와 실제 연결 사이에 DNS가 바뀌는 경우(DNS rebinding)는 JDK HttpClient가 연결 주소를 고정하게 해 주지 않아 막지
//   못한다. 대상 등록이 관리자 권한(감사)이라 이 위험을 받아들인다 — TODO(H30-후속): 소켓 계층에서 연결 주소를 검사한다.

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.OptionalInt;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLException;

/** Webhook 발송기. 스레드 안전하다(HttpClient는 스레드 안전하다). */
final class WebhookSender {

    /** 시간 상한(§4.6 "시간 상한 3초"). */
    static final Duration TIMEOUT = Duration.ofSeconds(3);

    /** 본문 상한 16 KiB(alerting.yaml AlertNotification). */
    static final int MAX_BODY_BYTES = 16 * 1024;

    static final String HEADER_ID = "X-Webhook-Id";
    static final String HEADER_TIMESTAMP = "X-Webhook-Timestamp";
    static final String HEADER_SIGNATURE = "X-Webhook-Signature";

    private final HttpClient client;
    private final AddressPolicy addresses;
    private final Clock clock;

    WebhookSender(AddressPolicy addresses, Clock clock) {
        this.addresses = addresses;
        this.clock = clock;
        this.client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(TIMEOUT)
                .build();
    }

    /**
     * 한 번 보낸다(재시도는 호출자가 한다).
     *
     * @param channel Webhook 채널(서명 키를 푼 것)
     * @param body AlertNotification JSON
     * @param deliveryId 발송 ID(재시도해도 같다)
     */
    Delivery send(Channels.Channel channel, String body, String deliveryId) {
        long started = System.nanoTime();
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BODY_BYTES) {
            // 본문은 이 모듈이 만들고 묶음 키 값을 256자로 자르므로 여기 오면 프로그래머 실수다. 보내지 않고 실패로 남긴다.
            return Delivery.failed("body_too_large", OptionalInt.empty(), elapsed(started), "본문이 16 KiB를 넘는다");
        }
        if (channel.signingSecret().isEmpty()) {
            return Delivery.failed("auth_failed", OptionalInt.empty(), elapsed(started),
                    "서명 키를 읽을 수 없다(암호화 키가 바뀌었으면 서명 키를 다시 넣는다)");
        }
        URI uri = URI.create(Fields.text(channel.config(), "url").orElseThrow());
        try {
            for (InetAddress address : InetAddress.getAllByName(uri.getHost())) {
                if (!addresses.allowed(address)) {
                    return Delivery.failed("address_blocked", OptionalInt.empty(), elapsed(started),
                            "링크 로컬·루프백·미지정 주소로는 보내지 않는다");
                }
            }
        } catch (UnknownHostException e) {
            return Delivery.failed("dns", OptionalInt.empty(), elapsed(started), "이름을 풀 수 없다");
        }
        String timestamp = Long.toString(clock.instant().getEpochSecond());
        HttpRequest.Builder request = HttpRequest.newBuilder(uri)
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json")
                .header(HEADER_ID, deliveryId)
                .header(HEADER_TIMESTAMP, timestamp)
                .header(HEADER_SIGNATURE, "v1=" + sign(channel.signingSecret().get(), timestamp, bytes))
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes));
        for (Map.Entry<String, String> header : channel.headers().entrySet()) {
            request.header(header.getKey(), header.getValue());
        }
        try {
            HttpResponse<Void> response = client.send(request.build(), HttpResponse.BodyHandlers.discarding());
            int status = response.statusCode();
            return status >= 200 && status < 300 ? Delivery.ok(OptionalInt.of(status), elapsed(started))
                    : Delivery.failed("http_status", OptionalInt.of(status), elapsed(started),
                            "2xx가 아닌 응답이다(3xx는 따라가지 않는다)");
        } catch (HttpTimeoutException e) {
            // 연결 시간 초과(HttpConnectTimeoutException)도 여기 온다 — 그 하위 클래스다.
            return Delivery.failed("timeout", OptionalInt.empty(), elapsed(started), "3초 안에 답이 없다");
        } catch (ConnectException e) {
            return Delivery.failed("connect_refused", OptionalInt.empty(), elapsed(started), "연결할 수 없다");
        } catch (SSLException e) {
            return Delivery.failed("tls", OptionalInt.empty(), elapsed(started), "TLS 인증서를 확인할 수 없다");
        } catch (IOException e) {
            return Delivery.failed("network", OptionalInt.empty(), elapsed(started), "전송 중 연결이 끊겼다");
        } catch (InterruptedException e) {
            // server가 닫히는 중이다. 끊김 표시를 되살리고 실패로 남긴다.
            Thread.currentThread().interrupt();
            return Delivery.failed("network", OptionalInt.empty(), elapsed(started), "server가 닫히는 중이다");
        }
    }

    /** {@code HMAC-SHA256(key, timestamp + "." + body)}, 16진수 소문자. */
    static String sign(String secret, String timestamp, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update(timestamp.getBytes(StandardCharsets.US_ASCII));
            mac.update((byte) '.');
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            // 모든 JDK가 HmacSHA256을 갖고, 키는 비어 있지 않다(32자 이상). 여기 오면 실행 환경이 깨진 것이다.
            throw new IllegalStateException("HMAC-SHA256 서명 실패", e);
        }
    }

    private static long elapsed(long started) {
        return Duration.ofNanos(System.nanoTime() - started).toMillis();
    }
}
