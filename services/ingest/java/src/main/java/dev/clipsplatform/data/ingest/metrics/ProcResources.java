package dev.clipsplatform.data.ingest.metrics;

import com.sun.management.GarbageCollectionNotificationInfo;
import com.sun.management.OperatingSystemMXBean;
import com.sun.management.UnixOperatingSystemMXBean;
import java.io.IOException;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;
import javax.management.NotificationEmitter;
import javax.management.NotificationListener;
import javax.management.openmbean.CompositeData;

/**
 * 프로세스 자원(ops-metrics.yaml ProcessResources, runtime "jvm")과 UDP 커널 drop.
 *
 * <p>GC 멈춤: GC 알림({@code GarbageCollectionNotificationInfo})의 소요 시간을 {@link Histogram}에 쌓아 창 p99와 누적 합을
 * 낸다. <b>멈춤(STW)만 센다</b> — 이름이 "Concurrent"·"Cycles"인 수집기(G1 Concurrent GC, ZGC Cycles)의 시간은 애플리케이션과
 * 함께 도는 시간이라 멈춤이 아니다. ZGC는 "Pauses" 수집기가 멈춤을 따로 알린다. 언어 스파이크 지표다
 * (docs/architecture.md §13.2, E1 산출물).
 *
 * <p>RSS·가상 메모리·CPU 틱은 리눅스 /proc에서 읽고, 다른 OS에서는 null이다(Go 구현과 같다).
 */
final class ProcResources {

    /** /proc/self/statm의 단위. 리눅스 x86·arm의 사용자 공간 페이지 크기. */
    private static final long PAGE_SIZE = 4096;

    final Histogram gcPauses = new Histogram();
    final AtomicLong gcPauseTotalMicros = new AtomicLong();
    private final OperatingSystemMXBean os;
    private long prevCpuNanos = -1;

    ProcResources() {
        os = ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
        NotificationListener listener = (n, handback) -> {
            if (!GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION.equals(n.getType())) {
                return;
            }
            GarbageCollectionNotificationInfo info =
                    GarbageCollectionNotificationInfo.from((CompositeData) n.getUserData());
            String name = info.getGcName();
            if (name.contains("Concurrent") || name.contains("Cycles")) {
                return;
            }
            long ms = info.getGcInfo().getDuration();
            gcPauses.observeMicros(Math.max(1, ms * 1000));
            gcPauseTotalMicros.addAndGet(ms * 1000);
        };
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            if (gc instanceof NotificationEmitter emitter) {
                emitter.addNotificationListener(listener, null, null);
            }
        }
    }

    void render(JsonOut o, double window) {
        o.open().str("process", Registry.PROCESS_NAME).str("runtime", "jvm");
        long cpu = os.getProcessCpuTime();
        double cpuPct = -1;
        if (cpu >= 0 && prevCpuNanos >= 0 && window > 0) {
            cpuPct = (cpu - prevCpuNanos) / 1e9 / window * 100;
        }
        prevCpuNanos = cpu;
        o.num("cpu_percent", cpuPct);
        long[] statm = statm();
        o.count("rss_bytes", statm[1]).count("virtual_bytes", statm[0]);
        long offHeap = ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage().getUsed();
        for (BufferPoolMXBean pool : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)) {
            offHeap += Math.max(0, pool.getMemoryUsed());
        }
        o.count("off_heap_bytes", offHeap);
        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        o.count("jvm_heap_used_bytes", heap.getUsed()).count("jvm_heap_max_bytes", heap.getMax());
        o.num("jvm_gc_pause_p99_ms", gcPauses.windowP99Millis());
        o.num("jvm_gc_pause_total_ms", gcPauseTotalMicros.get() / 1000.0);
        o.nul("go_heap_bytes").nul("go_gc_pause_p99_ms");
        o.count("threads", ManagementFactory.getThreadMXBean().getThreadCount());
        long fds = os instanceof UnixOperatingSystemMXBean u ? u.getOpenFileDescriptorCount() : -1;
        o.count("open_fds", fds);
        o.close();
    }

    /** {가상, RSS} 바이트. 모르면 -1. */
    private static long[] statm() {
        long[] out = {-1, -1};
        try {
            String[] f = Files.readString(Path.of("/proc/self/statm"), StandardCharsets.US_ASCII).trim().split(" ");
            if (f.length >= 2) {
                out[0] = Long.parseLong(f[0]) * PAGE_SIZE;
                out[1] = Long.parseLong(f[1]) * PAGE_SIZE;
            }
        } catch (IOException | RuntimeException e) {
            // 리눅스가 아니다(또는 /proc이 없다). 값은 모름(null)이다.
        }
        return out;
    }
}
