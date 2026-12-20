package dev.clipsplatform.bootstrap;

// server 프로세스 자신의 지표 JSON. 형식: spec/openapi/ops-metrics.yaml ProcessMetrics.
// server가 아는 묶음은 프로세스 정보, resources(JVM), query(끊긴 스트림 수, S4)다. 모르는 묶음은 생략하고(빈 객체로 두지 않는다),
// 모르는 숫자는 null이다(0이 아니다).
//
// GET /internal/metrics(MetricsHandler)와 운영 API의 수집기(같은 프로세스라 HTTP를 거치지 않는다)가 함께 쓴다.

import com.sun.management.OperatingSystemMXBean;
import dev.clipsplatform.app.visibility.search.StreamAbortCounter;
import dev.clipsplatform.data.query.json.JsonWriter;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * 프로세스 지표 쓰기.
 *
 * <p>값은 MXBean에서 바로 읽는다. 모두 미리 집계되어 있는 값이라 응답에서 계산하는 비용이 없다(ops-metrics.yaml
 * "비용"). 스레드 안전하다.
 */
final class ServerMetrics {

    /** ops-metrics.yaml ProcessName. 배포물 이름이 아니라 역할 이름이다(ADR-0008). */
    static final String PROCESS = "server";

    /**
     * {@code window_seconds}. 이 프로세스는 비율 값(EPS 등)을 내지 않지만 필수 필드다. pull 주기(1초)와 같게 둔다.
     */
    private static final double WINDOW_SECONDS = 1.0;

    private final Clock clock;
    private final Instant startedAt;
    private final Duration startup;
    private final StreamAbortCounter aborts;

    /**
     * @param clock 수집 시각
     * @param startup 프로세스 시작부터 요청을 받을 수 있게 될 때까지 걸린 시간({@code last_recovery_ms})
     * @param aborts 첫 바이트 뒤에 끊은 응답 수({@code query} 묶음)
     */
    ServerMetrics(Clock clock, Duration startup, StreamAbortCounter aborts) {
        this.clock = clock;
        this.startedAt = Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime());
        this.startup = startup;
        this.aborts = aborts;
    }

    /** 지표 JSON 문자열. */
    String json() {
        StringBuilder out = new StringBuilder(512);
        write(out);
        return out.toString();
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
        json.name("query");
        writeQuery(json);
        json.endObject();
    }

    /**
     * {@code QueryMetrics}(S4). 지금 재는 값은 끊긴 스트림 수뿐이다. 나머지({@code in_flight}·{@code qps}·분위수·
     * {@code rejected_total})는 재는 곳이 없어 <b>생략</b>한다 — 0으로 쓰면 "질의가 없다"로 읽힌다.
     */
    private void writeQuery(JsonWriter json) {
        json.beginObject();
        json.name("stream_aborted_total").writeNumber(aborts.total());
        json.name("by_engine").beginArray();
        aborts.byEngine().forEach((engine, count) -> {
            json.beginObject();
            json.name("engine").writeString(engine);
            json.name("stream_aborted_total").writeNumber(count);
            json.endObject();
        });
        json.endArray();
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
