package dev.clipsplatform.bootstrap;

// GET /internal/metrics — server 프로세스 자신의 지표. 내용은 ServerMetrics가 쓴다.

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import java.io.IOException;
import java.util.Map;

/**
 * 프로세스 지표를 내준다.
 *
 * <p><b>루프백에서 온 요청만 받는다.</b> {@code /internal/...}은 외부 노출 금지다(ADR-0008, ops-metrics.yaml).
 * v0는 mTLS·Unix socket이 없으므로, 외부 주소로 바인딩했을 때도 지표가 새지 않게 원격 주소를 본다. 그 밖의 요청은
 * {@code fallback}(QueryApi 바인딩)으로 넘겨 다른 모르는 경로와 똑같이 404가 되게 한다 — 엔드포인트가 있다는
 * 사실도 드러내지 않는다.
 *
 * <p>스레드 안전하다.
 */
final class MetricsHandler implements HttpHandler {

    static final String PATH = "/internal/metrics";

    private final HttpHandler fallback;
    private final ServerMetrics metrics;

    /**
     * @param fallback 루프백이 아니거나 경로가 정확히 맞지 않는 요청을 넘길 곳
     * @param metrics 지표 JSON을 쓰는 쪽. 운영 API의 수집기도 같은 것을 쓴다
     */
    MetricsHandler(HttpHandler fallback, ServerMetrics metrics) {
        this.fallback = fallback;
        this.metrics = metrics;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        boolean exact = PATH.equals(exchange.getRequestURI().getPath());
        boolean loopback = exchange.getRemoteAddress().getAddress().isLoopbackAddress();
        if (!exact || !loopback || !"GET".equals(exchange.getRequestMethod())) {
            fallback.handle(exchange);
            return;
        }
        ExchangeSink sink = new ExchangeSink(exchange);
        metrics.write(sink.start(200, "application/json", Map.of()));
        sink.finish();
    }
}
