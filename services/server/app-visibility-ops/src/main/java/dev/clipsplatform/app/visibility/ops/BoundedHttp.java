package dev.clipsplatform.app.visibility.ops;

// 다른 프로세스(ingest, store-lucene, loggen)를 부르는 HTTP. 응답 크기와 시간에 상한을 둔다.
//
// 왜 상한이 필요한가: 대상이 응답을 끝없이 흘리거나 멈추면 server의 수집 루프와 힙이 그 대상에 묶인다
// (docs/coding-rules.md §3.1 자원 고갈). 본문은 상한 + 1바이트에서 구독을 끊고, 시간은 요청 timeout과 호출자의
// 기다림 상한 두 겹으로 막는다.

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/** 크기·시간 상한이 있는 HTTP 호출. 스레드 안전하다(HttpClient가 스레드 안전하다). */
final class BoundedHttp implements AutoCloseable {

    /** 응답 본문 상한. 지표 JSON은 수 KB~수십 KB다. 상위 N 분포가 다 차도 이 안이다. */
    static final int MAX_RESPONSE_BYTES = 1 << 20;

    private final HttpClient client;

    BoundedHttp(Duration connectTimeout) {
        this.client = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                // 내부 지표·제어 요청을 프록시로 내보내지 않는다(시스템 프록시 설정이 있어도).
                .proxy(HttpClient.Builder.NO_PROXY)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /**
     * 요청을 보낸다. 완료는 비동기다.
     *
     * <p>돌려받은 future를 {@code cancel}하면 진행 중인 교환을 멈춘다(JDK 16+ HttpClient).
     *
     * @return 상태코드와 본문. 본문이 상한을 넘으면 {@link IOException}으로 끝난다
     */
    CompletableFuture<HttpResponse<byte[]>> send(HttpRequest request) {
        return client.sendAsync(request, info -> new LimitedSubscriber(MAX_RESPONSE_BYTES));
    }

    /** GET 요청을 만든다. */
    static HttpRequest get(URI uri, Duration timeout, String requestId) {
        return HttpRequest.newBuilder(uri).timeout(timeout).header("X-Request-Id", requestId).GET().build();
    }

    @Override
    public void close() {
        client.close();
    }

    /** 응답 본문이 상한을 넘었다. 연결 실패와 구분해 수집 상태를 {@code error}로 둔다. */
    static final class TooLargeException extends IOException {
        private static final long serialVersionUID = 1L;

        TooLargeException(int limit) {
            super("응답 본문이 상한(" + limit + "바이트)을 넘었다");
        }
    }

    /** 본문을 모으되 상한을 넘으면 구독을 끊고 실패로 끝낸다. */
    private static final class LimitedSubscriber implements HttpResponse.BodySubscriber<byte[]> {

        private final int limit;
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private Flow.Subscription subscription;

        LimitedSubscriber(int limit) {
            this.limit = limit;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            // 바깥이 완료시키지 못하는 읽기 전용 단계를 준다. 완료는 이 구독자만 한다.
            return result.minimalCompletionStage();
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            if (result.isDone()) {
                return;
            }
            for (ByteBuffer buffer : buffers) {
                if (body.size() + buffer.remaining() > limit) {
                    subscription.cancel();
                    result.completeExceptionally(new TooLargeException(limit));
                    return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                body.write(chunk, 0, chunk.length);
            }
            subscription.request(1);
        }

        @Override
        public void onError(Throwable error) {
            result.completeExceptionally(error);
        }

        @Override
        public void onComplete() {
            result.complete(body.toByteArray());
        }
    }
}
