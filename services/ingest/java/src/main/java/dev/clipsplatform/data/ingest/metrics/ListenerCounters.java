package dev.clipsplatform.data.ingest.metrics;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;

/**
 * 리스너 하나의 카운터. 여러 스레드(연결마다 하나)가 함께 올린다. 메시지마다 오르는 칸은 {@link LongAdder}로 둔다 —
 * 같은 캐시 줄을 여러 연결 스레드가 다투지 않게 한다.
 */
public final class ListenerCounters {

    final String id;
    final String protocol;
    volatile int port;

    public final LongAdder events = new LongAdder();
    public final LongAdder bytes = new LongAdder();
    public final AtomicLong connections = new AtomicLong();
    /** 상한을 넘어 버린 메시지(UDP 데이터그램, TCP 프레임·줄, HTTP 줄). */
    public final LongAdder oversize = new LongAdder();
    /** 연결이 끊겨 잘린 TCP 프레임. */
    public final LongAdder truncated = new LongAdder();
    /** 연결 수 상한으로 받자마자 닫은 연결. */
    public final LongAdder connRejected = new LongAdder();
    /** 커널 소켓 버퍼에서 버려진 UDP 패킷 수. 모르면 -1을 돌려준다. null이면 모른다. */
    volatile LongSupplier kernelDrops;
    /** connections 칸을 내보낼 수 있는가. HTTP는 JDK 서버가 연결을 알려 주지 않아 false다. */
    volatile boolean connectionsKnown;

    // 스냅샷 스레드만 쓴다.
    long prevEvents;
    long prevBytes;
    /** 마지막 스냅샷 창의 비율. 스냅샷 스레드가 쓰고 운영 API가 읽는다. 아직 없으면 -1(null). */
    volatile double lastEps = -1;
    volatile double lastBytesPerSec = -1;

    public ListenerCounters(String id, String protocol, int port) {
        this.id = id;
        this.protocol = protocol;
        this.port = port;
    }

    public String id() {
        return id;
    }

    public String protocol() {
        return protocol;
    }

    /** 실제로 묶인 포트를 알린다(0으로 열었을 때). */
    public void port(int port) {
        this.port = port;
    }

    public void kernelDrops(LongSupplier supplier) {
        this.kernelDrops = supplier;
    }

    /** 커널 UDP drop 누적. 모르면 -1. */
    public long kernelDropsNow() {
        LongSupplier s = kernelDrops;
        return s == null ? -1 : s.getAsLong();
    }

    public void connectionsKnown(boolean known) {
        this.connectionsKnown = known;
    }

    /** 실제로 묶인 포트. */
    public int port() {
        return port;
    }

    /**
     * ops-metrics.yaml ListenerCounters 객체 하나를 쓴다. 누적 값은 지금 값, 비율은 마지막 스냅샷 창의 값이다 —
     * {@code /internal/metrics}와 {@code /internal/listeners}가 같은 모양을 내게 한 곳에 둔다.
     */
    public void render(JsonOut o) {
        o.open().str("id", id).str("protocol", protocol).count("port", port)
                .count("received_events_total", events.sum()).count("received_bytes_total", bytes.sum())
                .num("eps", lastEps).num("bytes_per_sec", lastBytesPerSec)
                .count("udp_dropped_total", "udp".equals(protocol) ? kernelDropsNow() : -1)
                .count("connections", connectionsKnown ? Math.max(0, connections.get()) : -1)
                .close();
    }
}
