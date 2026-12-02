package dev.clipsplatform.data.ingest.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import dev.clipsplatform.data.ingest.config.Json;
import dev.clipsplatform.data.ingest.metrics.ListenerCounters;
import dev.clipsplatform.data.ingest.parse.ParseTestSupport;
import dev.clipsplatform.data.ingest.parse.RecordFlags;
import dev.clipsplatform.data.store.ConsumerRunnerMetrics;
import dev.clipsplatform.data.store.clickhouse.ddl.ClickHouseDdl;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * loggen → ingest-java(UDP·TCP·HTTP) → Journal → store 소비자(F9 StoreWriter) → ClickHouse(clips_e) 왕복 통합 테스트.
 * <b>장비 종류·전송 방식·건수는 Go 구현의 TestLoggenRoundTrip과 같다</b>(D1·E1 비교 조건).
 *
 * <pre>./gradlew :services:ingest:java:integrationTest</pre>
 *
 * <p>loggen(tools/loggen, B 흐름)을 Go로 빌드해서 실제 장비 포맷 그대로 보내고, Journal 레코드 수와 ClickHouse 행 수가
 * loggen이 보냈다고 보고한 수와 같은지(유실·중복 0) 본다. ClickHouse는 deploy/compose의 공유 인스턴스, DB는 E 흐름의
 * clips_e만 쓴다(AGENTS.md §6). 접속은 CLICKHOUSE_URL·CLICKHOUSE_USER·CLICKHOUSE_PASSWORD(기본은 compose의 개발용 가짜
 * 값), Go 실행 파일은 GO(기본 PATH의 go).
 */
@Tag("integration")
class LoggenRoundTripTest {

    static final String DATABASE = "clips_e";
    static final int PER_RUN = 2000;

    private record Family(String deviceType, String modules, Set<Integer> moduleIds) {
    }

    private record Transport(String name, String listenerProto, List<String> args) {
    }

    private static final List<Family> FAMILIES = List.of(
            new Family("XTG", "traffic_allow,traffic_deny,security_ips", Set.of(2101, 2102, 2201)),
            new Family("DPX", "dpxIps,Attack_Start,Attack_End", Set.of(3020, 3170, 3171)),
            new Family("TG", "tgFirewallAllow,tgFirewallBlock,tgIps", Set.of(1020, 1021, 1100)),
            new Family("AIPS", "Aips_Event", Set.of(1000004)));

    private static final List<Transport> TRANSPORTS = List.of(
            new Transport("udp", "udp", List.of("--proto", "udp")),
            new Transport("tcp-octet", "tcp", List.of("--proto", "tcp", "--tcp-framing", "octet-counting")),
            new Transport("tcp-newline", "tcp", List.of("--proto", "tcp", "--tcp-framing", "newline")),
            new Transport("http", "http", List.of("--proto", "http", "--http-gzip")));

    @TempDir
    Path dir;

    private static String env(String k, String def) {
        String v = System.getenv(k);
        return v == null || v.isEmpty() ? def : v;
    }

    private static String listenerId(String deviceType, String transport) {
        return deviceType.toLowerCase(Locale.ROOT) + "-" + transport;
    }

    private Path buildLoggen() throws IOException, InterruptedException {
        boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
        Path bin = dir.resolve(windows ? "loggen.exe" : "loggen");
        Process p = new ProcessBuilder(env("GO", "go"), "build", "-o", bin.toString(), "./tools/loggen")
                .directory(ParseTestSupport.repoRoot().toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (p.waitFor() != 0) {
            fail("loggen 빌드 실패:\n" + out);
        }
        return bin;
    }

    @Test
    @SuppressWarnings("unchecked")
    void loggenRoundTrip() throws Exception {
        Path loggen = buildLoggen();
        String url = env("CLICKHOUSE_URL", "http://127.0.0.1:18123");
        String user = env("CLICKHOUSE_USER", "clips_dev");
        String password = env("CLICKHOUSE_PASSWORD", "dev-not-a-real-password");
        ClickHouseConnection ch = new ClickHouseConnection(url, DATABASE, user, password, Duration.ofSeconds(5),
                Duration.ofSeconds(120));
        // 테이블을 지우고 새로 만든다(clips_e 안에서만). 배포에서는 시작 스크립트가 create.sql을 적용한다(F9 README §1).
        ClickHouseDdl ddl = new ClickHouseDdl(StorageLayout.load());
        for (String s : ddl.dropStatements()) {
            ch.execute(s);
        }
        for (String s : ddl.createStatements()) {
            ch.execute(s);
        }

        List<String> listeners = new ArrayList<>();
        for (Family f : FAMILIES) {
            for (Transport t : TRANSPORTS) {
                listeners.add("{\"id\": \"%s\", \"protocol\": \"%s\", \"bind\": \"127.0.0.1\", \"port\": 0, \"device_type\": \"%s\"}"
                        .formatted(listenerId(f.deviceType, t.name), t.listenerProto, f.deviceType));
            }
        }
        Map<String, String> extra = new HashMap<>();
        extra.put("data.journal.segment_bytes", "64MiB");
        extra.put("data.ingest.udp.recv_buffer_bytes", "16MiB");
        extra.put("data.store.clickhouse.url", url);
        extra.put("data.store.clickhouse.database", DATABASE);
        extra.put("data.store.clickhouse.user", user);
        extra.put("data.store.clickhouse.password", password);

        try (TestApp a = TestApp.start(dir.resolve("journal"), String.join(",", listeners), extra, "")) {
            Set<Integer> want = new java.util.HashSet<>();
            long sent = 0;
            for (Family f : FAMILIES) {
                want.addAll(f.moduleIds);
                for (Transport t : TRANSPORTS) {
                    List<String> cmd = new ArrayList<>(List.of(loggen.toString(), "--addr",
                            a.addr(listenerId(f.deviceType, t.name)), "--module", f.modules, "--count",
                            String.valueOf(PER_RUN), "--eps", "20000", "--json", "--seed", "7"));
                    cmd.addAll(t.args);
                    Process p = new ProcessBuilder(cmd).directory(ParseTestSupport.repoRoot().toFile())
                            .redirectError(ProcessBuilder.Redirect.DISCARD).start();
                    String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                    assertEquals(0, p.waitFor(), "loggen %s %s: %s".formatted(f.deviceType, t.name, out));
                    Map<String, Object> sum = (Map<String, Object>) Json.parse(out.strip());
                    long gen = ((BigDecimal) sum.get("generated_events_total")).longValue();
                    long errs = ((BigDecimal) sum.get("send_errors_total")).longValue();
                    assertEquals(PER_RUN, gen, "loggen 생성 " + f.deviceType + " " + t.name);
                    assertEquals(0, errs, "loggen 전송 오류 " + f.deviceType + " " + t.name);
                    sent += gen;
                }
            }
            final long total = sent;
            TestApp.waitFor("append", () -> a.app.registry().append.events.get() >= total);
            long deadline = System.nanoTime() + Duration.ofSeconds(180).toNanos();
            while (true) {
                ConsumerRunnerMetrics m = a.app.storeMetrics().orElseThrow();
                if (m.recordsWritten() + m.recordsRejected() >= total) {
                    break;
                }
                if (System.nanoTime() > deadline) {
                    fail("ClickHouse 저장: 시간 초과 " + m);
                }
                Thread.sleep(50);
            }
            ConsumerRunnerMetrics sm = a.app.storeMetrics().orElseThrow();
            var gc = a.app.registry().gcPauses();
            System.out.printf("GC 멈춤(STW) %d회, p99 %.3f ms(칸 상한), 누적 %.1f ms, 힙 사용 %d MiB%n", gc.totalCount(),
                    gc.totalP99Millis(), a.app.registry().gcPauseTotalMillis(),
                    (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) >> 20);
            List<ListenerCounters> counters = a.app.registry().listeners();
            List<TestApp.Rec> recs = a.stopAndRead();

            Map<Integer, Integer> byModule = new TreeMap<>();
            int failed = 0;
            int partial = 0;
            for (TestApp.Rec r : recs) {
                byModule.merge(r.moduleId(), 1, Integer::sum);
                failed += r.hasFlag(RecordFlags.PARSE_FAILED) ? 1 : 0;
                partial += r.hasFlag(RecordFlags.PARSE_PARTIAL) ? 1 : 0;
            }
            for (ListenerCounters l : counters) {
                assertEquals(0, l.oversize.sum() + l.truncated.sum(), l.id() + ": 상한 초과·잘림");
                if (l.protocol().equals("udp")) {
                    long d = l.kernelDropsNow();
                    assertTrue(d <= 0, l.id() + ": 커널 UDP drop " + d);
                }
            }
            System.out.printf("보냄 %d, Journal %d, 모듈별 %s, 파싱 실패 %d, 부분 %d%n", total, recs.size(), byModule,
                    failed, partial);
            assertEquals(total, recs.size(), "Journal 레코드 수 = loggen이 보낸 수 (유실·중복 0)");
            assertTrue(want.containsAll(byModule.keySet()), "기대하지 않은 module_id: " + byModule.keySet());
            assertEquals(0, failed, "파싱 실패 — loggen은 스키마 포맷 그대로 만든다");

            // ClickHouse: 테이블별 행 수와 고유 offset 수가 같고(중복 0), 합이 보낸 수와 같다(유실 0).
            long rows = 0;
            long distinct = 0;
            Map<Integer, Integer> chByModule = new TreeMap<>();
            for (String tb : List.of("log_traffic", "log_threat", "log_ddos")) {
                String[] nd = ch.execute("SELECT count(), uniqExact(journal_offset) FROM " + tb + " FORMAT TSV")
                        .strip().split("\t");
                rows += Long.parseLong(nd[0]);
                distinct += Long.parseLong(nd[1]);
                for (String line : ch.execute("SELECT module_id, count() FROM " + tb + " GROUP BY module_id FORMAT TSV")
                        .strip().split("\n")) {
                    if (!line.isBlank()) {
                        String[] f = line.split("\t");
                        chByModule.put(Integer.parseInt(f[0]), Integer.parseInt(f[1]));
                    }
                }
            }
            System.out.printf("ClickHouse 행 %d, 고유 offset %d, 런너 written %d rejected %d retries %d%n", rows,
                    distinct, sm.recordsWritten(), sm.recordsRejected(), sm.retries());
            assertEquals(total, rows, "ClickHouse 행 수 = 보낸 수");
            assertEquals(rows, distinct, "ClickHouse 중복 0");
            assertEquals(byModule, chByModule, "모듈별 Journal 건수 = ClickHouse 행 수");
            assertEquals(String.valueOf(total), ch.execute("SELECT sum(event_count) FROM rollup_stats_1m").strip(),
                    "롤업 event_count");
        }
    }
}
