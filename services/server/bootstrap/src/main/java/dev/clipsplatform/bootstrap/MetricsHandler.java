package dev.clipsplatform.bootstrap;

// GET /internal/metrics — server 프로세스 자신의 지표. 형식: spec/openapi/ops-metrics.yaml ProcessMetrics.
// server가 아는 묶음은 프로세스 정보와 resources(JVM)뿐이다. 모르는 묶음은 생략하고(빈 객체로 두지 않는다),
// 모르는 숫자는 null이다(0이 아니다).

import com.sun.management.OperatingSystemMXBean;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import dev.clipsplatform.data.query.json.JsonWriter;
import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

/**
 * 프로세스 지표를 내준다.
 *
 * <p><b>루프백에서 온 요청만 받는다.</b> {@code /internal/...}은 외부 노출 금지다(ADR-0008, ops-metrics.yaml).
 * v0는 mTLS·Unix socket이 없으므로, 외부 주소로 바인딩했을 때도 지표가 새지 않게 원격 주소를 본다. 그 밖의 요청은
 * {@code fallback}(QueryApi 바인딩)으로 넘겨 다른 모르는 경로와 똑같이 404가 되게 한다 — 엔드포인트가 있다는
 * 사실도 드러내지 않는다.
 *
 * <p>값은 MXBean에서 바로 읽는다. 모두 미리 집계되어 있는 값이라 응답에서 계산하는 비용이 없다(ops-metrics.yaml
 * "비용"). 스레드 안전하다.
 */
final class MetricsHandler implements HttpHandler {

    static final String PATH = "/internal/metrics";

    /** ops-metrics.yaml ProcessName. 배포물 이름이 아니라 역할 이름이다(ADR-0008). */
    static final String PROCESS = "server";

    /**
     * {@code window_seconds}. 이 프로세스는 비율 값(EPS 등)을 내지 않지만 필수 필드다. pull 주기(1초)와 같게 둔다.
     */
    private static final double WINDOW_SECONDS = 1.0;

    private final HttpHandler fallback;
    private final Clock clock;
    private final Instant startedAt;
    private final Duration startup;

    /**
     * @param fallback 루프백이 아니거나 경로가 정확히 맞지 않는 요청을 넘길 곳
     * @param clock 수집 시각
     * @param startup 프로세스 시작부터 요청을 받을 수 있게 될 때까지 걸린 시간({@code last_recovery_ms})
     */
    MetricsHandler(HttpHandler fallback, Clock clock, Duration startup) {
        this.fallback = fallback;
        this.clock = clock;
        this.startedAt = Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime());
        this.startup = startup;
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
        write(sink.start(200, "application/json", Map.of()));
        sink.finish();
    }

    /** 지표 JSON을 쓴다. 테스트가 모양을 명세와 대조한다. */
    void write(Appendable out) {
        JsonWriter json = new JsonWriter(out);
        json.beginObject();
        json.name("process").writeString(PROCESS);
        json.name("collected_at").writeString(clock.instant().toString());
        json.name("started_at").writeString(startedAt.toString());
        json.name("last_recovery_ms").writeNumber(startup.toMillis());
        json.name("window_seconds").writeNumber(WINDOW_SECONDS);
        json.name("resources");
        writeResources(json);
        json.endObject();
    }

    private static void writeResources(JsonWriter json) {
        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        json.beginObject();
        json.name("process").writeString(PROCESS);
        json.name("runtime").writeString("jvm");
        json.name("cpu_percent");
        writeCpuPercent(json);
        // RSS는 JVM이 이식 가능하게 알려주지 않는다. 모르면 null이다(0이 아니다).
        json.name("rss_bytes").writeNull();
        json.name("jvm_heap_used_bytes").writeNumber(heap.getUsed());
        json.name("jvm_heap_max_bytes");
        writeNonNegative(json, heap.getMax());
        json.name("jvm_gc_pause_total_ms");
        writeNonNegative(json, gcPauseTotalMillis());
        // 플랫폼 스레드 수다. 요청을 처리하는 가상 스레드는 세지 않는다(ThreadMXBean의 정의).
        json.name("threads").writeNumber(ManagementFactory.getThreadMXBean().getThreadCount());
        json.endObject();
    }

    private static void writeCpuPercent(JsonWriter json) {
        if (ManagementFactory.getOperatingSystemMXBean() instanceof OperatingSystemMXBean os) {
            double load = os.getProcessCpuLoad();
            if (load >= 0) {
                // getProcessCpuLoad는 시스템 전체 대비 0~1이다. 명세는 "코어 하나를 다 쓰면 100"이다.
                json.writeNumber(load * os.getAvailableProcessors() * 100.0);
                return;
            }
        }
        json.writeNull();
    }

    /** GC 누적 시간. 수집기가 값을 모르면(-1) 전체를 모른다고 본다. */
    private static long gcPauseTotalMillis() {
        long total = 0;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            long time = gc.getCollectionTime();
            if (time < 0) {
                return -1;
            }
            total += time;
        }
        return total;
    }

    private static void writeNonNegative(JsonWriter json, long value) {
        if (value < 0) {
            json.writeNull();
        } else {
            json.writeNumber(value);
        }
    }
}
