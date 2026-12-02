package dev.clipsplatform.data.ingest.app;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.clipsplatform.data.ingest.config.IngestConfig;
import dev.clipsplatform.data.ingest.metrics.JournalStatus;
import dev.clipsplatform.data.ingest.metrics.Registry;
import dev.clipsplatform.data.ingest.parse.Catalog;
import dev.clipsplatform.data.ingest.pipeline.JournalSink;
import dev.clipsplatform.data.ingest.pipeline.Pipeline;
import dev.clipsplatform.data.ingest.recv.Endpoint;
import dev.clipsplatform.data.ingest.recv.HttpReceiver;
import dev.clipsplatform.data.ingest.recv.TcpReceiver;
import dev.clipsplatform.data.ingest.recv.UdpReceiver;
import dev.clipsplatform.data.journal.JournalNames;
import dev.clipsplatform.data.journal.JournalWriter;
import dev.clipsplatform.data.journal.ReaderConfig;
import dev.clipsplatform.data.journal.StreamLayout;
import dev.clipsplatform.data.journal.WriterConfig;
import dev.clipsplatform.data.journal.WriterMetrics;
import dev.clipsplatform.data.store.ConsumerRunner;
import dev.clipsplatform.data.store.ConsumerRunnerMetrics;
import dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreSettings;
import dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreWriter;
import dev.clipsplatform.data.store.clickhouse.writer.StoreMetrics;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.System.Logger.Level;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 돌고 있는 ingest-java 프로세스. 조립과 정상 종료를 맡는다. Go 구현({@code internal/app})과 같은 순서다.
 *
 * <p>기동: 스키마 표 컴파일 → Journal writer 열기(복구 포함) → 파이프라인 → store 소비자(선택) → 리스너 → 지표.
 * <br>종료: 리스너 닫기(새 입력 차단) → 파이프라인 비우기 → Journal close(마지막 commit, 오류 확인) → store 소비자 정리 →
 * 지표 서버 닫기. 순서를 바꾸면 이미 받은 메시지를 잃는다.
 *
 * <p>ClickHouse 저장은 F9의 {@link ClickHouseStoreWriter}와 C3 런너({@link ConsumerRunner})를 그대로 쓴다(두 벌 만들지
 * 않는다). 설정에 {@code data.store.clickhouse.database}가 있을 때만 띄운다. 의존 방향은 data.ingest → data.store(같은 데이터
 * 플랫폼 계층 안, 위에서 아래로)라 ADR-0001에 맞는다.
 *
 * <p>{@link #stop()}은 한 번만 부른다. 그 밖의 메서드는 어느 스레드에서나 불러도 된다.
 */
public final class IngestApp {

    private static final System.Logger LOG = System.getLogger(IngestApp.class.getName());

    /** ingest가 쓰는 Journal 스트림 (spec/journal/streams.md §1). */
    public static final String STREAM = JournalNames.STREAM_RECEIVED;

    /** 지표 스냅샷 주기. server가 1초 주기로 pull한다 (ops-metrics.yaml). */
    static final long METRICS_INTERVAL_MILLIS = 1000;

    private final IngestConfig cfg;
    private final Catalog catalog;
    private final WriterConfig journalConfig;
    private final JournalWriter writer;
    private final Registry registry;
    private Pipeline pipeline;
    private final List<UdpReceiver> udp = new ArrayList<>();
    private final List<TcpReceiver> tcp = new ArrayList<>();
    private final List<HttpReceiver> http = new ArrayList<>();
    private final Map<String, InetSocketAddress> addrs = new HashMap<>();
    private HttpServer metricsServer;
    private final CountDownLatch stopTicker = new CountDownLatch(1);
    private Thread ticker;

    private ConsumerRunner runner;
    private ClickHouseStoreWriter storeWriter;
    private Thread runnerThread;
    private volatile Exception runnerError;

    private IngestApp(IngestConfig cfg, Catalog catalog, WriterConfig jcfg, JournalWriter writer, Registry registry) {
        this.cfg = cfg;
        this.catalog = catalog;
        this.journalConfig = jcfg;
        this.writer = writer;
        this.registry = registry;
    }

    /**
     * 프로세스를 띄운다. 실패하면 연 것을 닫고 예외를 던진다.
     *
     * @throws IOException 소켓·Journal을 열 수 없을 때
     * @throws IllegalArgumentException 설정이 생성물과 맞지 않을 때(모르는 장비 종류 등)
     */
    public static IngestApp start(IngestConfig cfg) throws IOException {
        Catalog catalog = Catalog.build();
        WriterConfig jcfg = WriterConfig.fromSettings(STREAM, cfg.settings());
        long t0 = System.nanoTime();
        JournalWriter w = JournalWriter.open(jcfg);
        double recoveryMs = (System.nanoTime() - t0) / 1e6;

        int[] ids = new int[catalog.modules().size()];
        String[] labels = new String[ids.length];
        for (Catalog.ModuleDef m : catalog.modules()) {
            ids[m.index()] = m.id();
            labels[m.index()] = m.key();
        }
        Registry reg = new Registry(catalog.schemaVersion(), ids, labels, catalog::deviceTypeName,
                METRICS_INTERVAL_MILLIS / 1000.0, Catalog.REJECT_REASONS);
        reg.lastRecoveryMs(recoveryMs);
        IngestApp a = new IngestApp(cfg, catalog, jcfg, w, reg);
        try {
            a.startAll();
        } catch (IOException | RuntimeException e) {
            try {
                a.stop();
            } catch (IOException | RuntimeException stopErr) {
                e.addSuppressed(stopErr);
            }
            throw e;
        }
        return a;
    }

    private void startAll() throws IOException {
        registry.journal(this::journalStatus);
        int workers = cfg.ingest().parseWorkers();
        if (workers == 0) {
            workers = Runtime.getRuntime().availableProcessors();
        }
        pipeline = new Pipeline(catalog, JournalSink.of(writer), registry, workers, cfg.ingest().queueBatches(),
                cfg.ingest().maxRawBytes());
        startStore();
        for (IngestConfig.Listener l : cfg.listeners()) {
            if (l.enabled()) {
                startListener(l);
            }
        }
        startMetrics();
    }

    /** store 소비자(Journal → ClickHouse). C3 런너가 offset 커밋·재시도·배치 규칙을 지킨다. */
    private void startStore() throws IOException {
        if (!cfg.settings().containsKey(ClickHouseStoreSettings.PREFIX + "database")) {
            return;
        }
        Map<String, String> storeProps = new HashMap<>();
        cfg.settings().forEach((k, v) -> {
            if (k.startsWith("data.store.")) {
                storeProps.put(k, v);
            }
        });
        storeWriter = ClickHouseStoreWriter.create(storeProps);
        ReaderConfig rc = ReaderConfig.of(journalConfig.root(), journalConfig.spillRoot(), STREAM,
                JournalNames.CONSUMER_STORE);
        try {
            runner = new ConsumerRunner(rc, storeWriter, ClickHouseStoreSettings.runnerConfig(storeProps));
        } catch (IOException | RuntimeException e) {
            storeWriter.close(); // 런너 생성자가 실패하면 writer는 호출자가 닫는다(C3 계약)
            storeWriter = null;
            throw e;
        }
        registry.store.enabled.set(true);
        runnerThread = Thread.ofPlatform().name("ingest-store").unstarted(() -> {
            try {
                runner.run();
            } catch (Exception e) {
                runnerError = e;
                LOG.log(Level.ERROR, "store 소비자가 멈췄다: " + e.getMessage());
            }
        });
        runnerThread.start();
        LOG.log(Level.INFO, "store 소비자를 띄웠다 (writer %s)".formatted(ClickHouseStoreWriter.NAME));
    }

    private void startListener(IngestConfig.Listener l) throws IOException {
        Endpoint ep = new Endpoint(catalog, l, cfg.ingest(), cfg.devices(), registry, pipeline);
        switch (l.protocol()) {
            case "udp" -> {
                UdpReceiver u = UdpReceiver.open(ep);
                udp.add(u);
                addrs.put(l.id(), u.address());
                u.start();
            }
            case "tcp" -> {
                TcpReceiver t = TcpReceiver.open(ep);
                tcp.add(t);
                addrs.put(l.id(), t.address());
                t.start();
            }
            case "http" -> {
                HttpReceiver h = HttpReceiver.open(ep);
                http.add(h);
                addrs.put(l.id(), h.address());
                h.start();
            }
            default -> throw new IllegalArgumentException("모르는 protocol " + l.protocol());
        }
        registry.addListener(ep.counters());
        LOG.log(Level.INFO, "리스너를 열었다: %s %s %s (장비 종류 %s)".formatted(l.id(), l.protocol(),
                addrs.get(l.id()), l.deviceType()));
    }

    private void startMetrics() throws IOException {
        String addr = cfg.ingest().metricsAddr();
        int colon = addr.lastIndexOf(':');
        if (colon < 0) {
            throw new IllegalArgumentException("data.ingest.metrics_addr는 host:port여야 한다");
        }
        String host = addr.substring(0, colon);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        int port = Integer.parseInt(addr.substring(colon + 1));
        metricsServer = HttpServer.create(new InetSocketAddress(host, port), 64);
        metricsServer.createContext("/internal/metrics", this::serveMetrics);
        metricsServer.start();
        registry.refresh();
        ticker = Thread.ofPlatform().name("ingest-metrics").daemon(true).unstarted(() -> {
            try {
                while (!stopTicker.await(METRICS_INTERVAL_MILLIS, TimeUnit.MILLISECONDS)) {
                    syncStoreMetrics();
                    registry.refresh();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        ticker.start();
    }

    private void serveMetrics(HttpExchange ex) throws IOException {
        try (ex) {
            if (!"/internal/metrics".equals(ex.getRequestURI().getPath())) {
                ex.sendResponseHeaders(404, -1);
                return;
            }
            if (!"GET".equals(ex.getRequestMethod())) {
                ex.getResponseHeaders().set("Allow", "GET");
                ex.sendResponseHeaders(405, -1);
                return;
            }
            Optional<String> snap = registry.snapshot();
            if (snap.isEmpty()) {
                ex.sendResponseHeaders(503, -1);
                return;
            }
            byte[] b = snap.get().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(b);
            }
        }
    }

    /** 런너 지표를 store_insert 단계로 옮긴다. */
    private void syncStoreMetrics() {
        if (runner == null) {
            return;
        }
        ConsumerRunnerMetrics m = runner.metrics();
        var s = registry.store;
        s.events.set(m.recordsWritten());
        s.dropped.set(m.recordsRejected());
        s.errors.set(m.retries());
        s.batches.set(m.batches());
        s.backpressure.set(m.state() == ConsumerRunnerMetrics.RunnerState.RETRYING
                || m.state() == ConsumerRunnerMetrics.RunnerState.STOPPED);
        StoreMetrics.Snapshot w = storeWriter.metrics();
        s.bytes.set(w.bytesSent());
        registry.recvToSearchable(w.recvToSearchableP50Millis(), w.recvToSearchableP95Millis());
    }

    private JournalStatus journalStatus() {
        WriterMetrics wm = writer.metrics();
        long earliest = -1;
        long segments = -1;
        long bytesUsed = -1;
        try {
            List<StreamLayout.SegmentRef> segs =
                    new StreamLayout(journalConfig.root(), journalConfig.spillRoot(), STREAM).listSegments();
            segments = segs.size();
            earliest = segs.isEmpty() ? wm.headNextOffset() : segs.get(0).baseOffset();
            long sum = 0;
            for (StreamLayout.SegmentRef r : segs) {
                sum += Files.size(r.segmentPath());
                if (Files.exists(r.indexPath())) {
                    sum += Files.size(r.indexPath());
                }
            }
            bytesUsed = sum;
        } catch (IOException e) {
            // 보관이 세그먼트를 지우는 중일 수 있다. 이번 스냅샷에서는 모름(null)으로 둔다.
            LOG.log(Level.DEBUG, "Journal 세그먼트 목록을 읽지 못했다: " + e.getMessage());
        }
        JournalStatus.Stream stream = new JournalStatus.Stream(STREAM, wm.headNextOffset(), earliest, segments,
                wm.segmentsDeletedTotal(), wm.segmentsForceDeletedTotal(), bytesUsed);
        List<JournalStatus.Lag> lags = new ArrayList<>();
        if (runner != null) {
            ConsumerRunnerMetrics m = runner.metrics();
            lags.add(new JournalStatus.Lag(STREAM, m.consumer(), journalConfig.requiredConsumers().contains(m.consumer()),
                    m.committedNextOffset(), m.headNextOffset(), m.lagRecords(), m.lagSeconds(), "ok"));
        }
        return new JournalStatus(stream, lags);
    }

    /** 리스너 id의 실제 주소(포트 0으로 열었을 때 테스트가 쓴다). 없으면 빈 값. */
    public Optional<InetSocketAddress> address(String listenerId) {
        return Optional.ofNullable(addrs.get(listenerId));
    }

    /** 지표 서버 주소. */
    public InetSocketAddress metricsAddress() {
        return metricsServer.getAddress();
    }

    /** 지표 카운터(공유한다 — 테스트가 카운터를 본다). */
    @SuppressFBWarnings(value = "EI_EXPOSE_REP", justification = "카운터 묶음을 공유하는 것이 목적이다")
    public Registry registry() {
        return registry;
    }

    /** writer가 쓰는 Journal 설정(테스트가 reader를 열 때 쓴다). */
    @SuppressFBWarnings(value = "EI_EXPOSE_REP", justification = "WriterConfig는 만든 뒤 바뀌지 않는 설정이다")
    public WriterConfig journalConfig() {
        return journalConfig;
    }

    /** store 소비자 지표. 저장을 띄우지 않았으면 빈 값. */
    public Optional<ConsumerRunnerMetrics> storeMetrics() {
        return runner == null ? Optional.empty() : Optional.of(runner.metrics());
    }

    /**
     * 정상 종료한다. 던진 예외에는 Journal close 오류가 들어 있다 — 그것을 버리면 append가 성공했다고 믿은 레코드가
     * 사라졌는지 모른다(JournalWriter close 계약). 나머지 오류는 suppressed로 붙는다.
     *
     * @throws IOException 정리 중 오류가 있었을 때
     */
    public void stop() throws IOException {
        List<Exception> errs = new ArrayList<>();
        // 1. 새 입력을 막는다. TCP·HTTP는 이미 읽은 메시지를 파이프라인에 넘긴 뒤 끝난다.
        int wait = (int) Math.max(1, cfg.ingest().shutdownTimeout().toSeconds());
        for (HttpReceiver h : http) {
            run(errs, () -> h.close(wait));
        }
        for (TcpReceiver t : tcp) {
            run(errs, t::close);
        }
        for (UdpReceiver u : udp) {
            run(errs, u::close);
        }
        // 2. 받은 배치를 끝까지 append한다.
        if (pipeline != null) {
            pipeline.close();
        }
        // 3. 마지막 commit과 close. 오류를 반드시 본다.
        try {
            writer.close();
        } catch (IOException e) {
            errs.add(0, new IOException("journal close: " + e.getMessage(), e));
        }
        // 4. store 소비자를 멈춘다. 런너가 flush → 커밋 → writer close 순서로 정리한다. 아직 넣지 못한 레코드는 Journal에
        // 남아 다음 기동 때 커밋된 offset부터 다시 넣는다(최소 1회).
        if (runner != null) {
            runner.requestStop();
            try {
                runnerThread.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (runnerError != null) {
                errs.add(new IOException("store 소비자: " + runnerError.getMessage(), runnerError));
            }
        }
        stopTicker.countDown();
        if (metricsServer != null) {
            metricsServer.stop(0);
        }
        if (!errs.isEmpty()) {
            Exception first = errs.get(0);
            IOException e = first instanceof IOException io ? io : new IOException(first.getMessage(), first);
            errs.subList(1, errs.size()).forEach(e::addSuppressed);
            throw e;
        }
    }

    private interface Step {
        void run() throws Exception;
    }

    private static void run(List<Exception> errs, Step s) {
        try {
            s.run();
        } catch (Exception e) {
            errs.add(e);
        }
    }
}
