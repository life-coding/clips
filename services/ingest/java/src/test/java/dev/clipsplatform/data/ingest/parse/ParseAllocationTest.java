package dev.clipsplatform.data.ingest.parse;

import static dev.clipsplatform.data.ingest.parse.ParseTestSupport.CATALOG;
import static dev.clipsplatform.data.ingest.parse.ParseTestSupport.goldenLine;
import static dev.clipsplatform.data.ingest.parse.ParseTestSupport.sourceFor;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 할당 검사(E1 완료 기준): 파싱 핫패스(프레이밍 → 칸 분할 → 정규화 → protobuf 인코딩)의 이벤트당 할당이 0이다
 * (AGENTS.md §5.6). Go 구현의 TestParseDoesNotAllocate·BenchmarkParse(-benchmem)에 해당한다.
 *
 * <p>측정: {@code com.sun.management.ThreadMXBean.getThreadAllocatedBytes}로 이 스레드가 할당한 바이트를 잰다. 예열(작업
 * 버퍼가 자라는 첫 호출, JIT 컴파일) 뒤 N번 돌려 나눈다. 측정 자체(MXBean 호출)가 조금 할당하므로 측정 한 번에 드는
 * 바이트를 빼고 본다 — 이벤트당 할당이 있으면 N에 비례해 커져서 빼도 남는다.
 *
 * <p>기능 확인용 수치(ns/이벤트)도 결과에 찍는다. 성능 판정은 I1이 정해진 환경에서 한다.
 */
class ParseAllocationTest {

    private static final int WARMUP = 20_000;
    private static final int RUNS = 20_000;

    @Test
    void parseDoesNotAllocatePerEvent() {
        ThreadMXBean mx = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        long tid = Thread.currentThread().threadId();
        long probe = probeCost(mx, tid);
        List<String> report = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        for (Catalog.ModuleDef mod : CATALOG.modules()) {
            byte[] line = goldenLine(mod.key());
            Source src = sourceFor(mod);
            LineParser p = new LineParser(CATALOG, 1 << 20);
            ByteSink dst = new ByteSink(64 << 10);
            Outcome out = new Outcome();
            for (int i = 0; i < WARMUP; i++) {
                dst.reset();
                p.appendRecord(dst, line, 0, line.length, src, 1, out);
            }
            long before = mx.getThreadAllocatedBytes(tid);
            long t0 = System.nanoTime();
            for (int i = 0; i < RUNS; i++) {
                dst.reset();
                p.appendRecord(dst, line, 0, line.length, src, 1, out);
            }
            long nanos = System.nanoTime() - t0;
            long allocated = mx.getThreadAllocatedBytes(tid) - before - probe;
            double perEvent = Math.max(0, allocated) / (double) RUNS;
            report.add("%-16s %7.0f ns/op %8.2f MB/s %6.2f B/op".formatted(mod.key(), nanos / (double) RUNS,
                    line.length * (double) RUNS / nanos * 1e3, perEvent));
            if (perEvent >= 1.0) {
                failures.add(mod.key() + " " + perEvent + " B/op");
            }
        }
        report.forEach(System.out::println);
        assertEquals(List.of(), failures, "이벤트당 할당이 0이어야 한다");
    }

    /** 측정 호출 한 쌍이 할당하는 바이트. */
    private static long probeCost(ThreadMXBean mx, long tid) {
        long min = Long.MAX_VALUE;
        for (int i = 0; i < 10; i++) {
            long a = mx.getThreadAllocatedBytes(tid);
            long b = mx.getThreadAllocatedBytes(tid);
            min = Math.min(min, b - a);
        }
        return min;
    }
}
