package dev.clipsplatform.data.lucene;

// store-lucene 프로세스의 조립: 색인 + Journal 소비자 런너(저장) + 원격 조회 서버 + 지표.
// main(StoreLuceneMain)과 통합 테스트가 같은 조립을 쓴다.

import dev.clipsplatform.data.journal.JournalNames;
import dev.clipsplatform.data.journal.ReaderConfig;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.store.ConsumerRunner;
import dev.clipsplatform.data.store.ConsumerRunnerConfig;
import dev.clipsplatform.data.store.ConsumerRunnerException;
import dev.clipsplatform.data.store.ConsumerRunnerMetrics;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * 실행 중인 store-lucene 하나. {@link #close()}로 멈춘다: 조회를 막고 → 런너를 멈춰(flush·커밋) → 서버·색인을
 * 닫는다. 스레드 안전하다.
 */
public final class StoreLuceneProcess implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(StoreLuceneProcess.class.getName());

    /** 종료 때 런너가 flush·커밋을 끝내길 기다리는 시간. 런너의 종료 반응은 최대 배치 대기(1초)다. */
    private static final Duration RUNNER_STOP_WAIT = Duration.ofSeconds(30);
    /** JVM 오류로 끝낼 때의 종료 코드(sysexits EX_SOFTWARE). 서비스 관리자(systemd·compose)가 다시 띄운다. */
    static final int EXIT_FATAL = 70;

    private final AtomicBoolean ready = new AtomicBoolean();
    /** 소비자가 멈춘 원인. null이면 돌고 있거나 정상 종료했다. */
    private final AtomicReference<Throwable> consumerFailure = new AtomicReference<>();
    private final LuceneIndex index;
    private final LuceneStoreWriter writer;
    private final ConsumerRunner runner;
    private final Thread runnerThread;
    private final ProcessMetricsReporter reporter;
    private final QueryServer server;
    private final Consumer<VirtualMachineError> fatalHandler;

    private StoreLuceneProcess(StoreLuceneConfig config, ConsumerRunnerConfig runnerConfig,
            Consumer<VirtualMachineError> fatalHandler) throws IOException {
        Instant startedAt = Instant.now();
        FieldCatalog catalog = FieldCatalog.fromSchema();
        this.fatalHandler = fatalHandler;
        index = LuceneIndex.open(config.indexDir(), config.refreshInterval());
        index.onFatal(this::fatal);
        try {
            writer = new LuceneStoreWriter(index, catalog, config.retention());
            ReaderConfig readerConfig = ReaderConfig.of(config.journalPrimary(), config.journalSpill().orElse(null),
                    JournalNames.STREAM_RECEIVED, JournalNames.CONSUMER_STORE);
            runner = new ConsumerRunner(readerConfig, writer, runnerConfig);
            reporter = new ProcessMetricsReporter(runner::metrics, writer, index, startedAt);
            // 준비됐고 검색기가 멈추지 않았을 때만 조회를 받는다 — 멈춘 결과를 조용히 내지 않는다(G23).
            LuceneEngine engine = new LuceneEngine(index, catalog, () -> ready.get() && index.searchable());
            server = new QueryServer(new InetSocketAddress(config.bind(), config.port()), config.queryThreads(),
                    engine, SchemaFieldRegistry.load(), reporter::snapshot);
        } catch (IOException | RuntimeException e) {
            index.close();
            throw e;
        }
        runnerThread = new Thread(this::runConsumer, "store-consumer");
        runnerThread.start();
        ready.set(true);
    }

    /**
     * 시작한다.
     *
     * @throws IOException 색인·Journal을 열 수 없거나 포트에 바인딩할 수 없다
     */
    public static StoreLuceneProcess start(StoreLuceneConfig config) throws IOException {
        return new StoreLuceneProcess(config, ConsumerRunnerConfig.defaults(), StoreLuceneProcess::halt);
    }

    /** 테스트용: 런너 설정(짧은 커밋 주기 등)을 바꿔 시작한다. */
    static StoreLuceneProcess start(StoreLuceneConfig config, ConsumerRunnerConfig runnerConfig) throws IOException {
        return new StoreLuceneProcess(config, runnerConfig, StoreLuceneProcess::halt);
    }

    /** 테스트용: JVM 오류를 받을 곳까지 바꿔 시작한다(기본은 프로세스를 끝낸다). */
    static StoreLuceneProcess start(StoreLuceneConfig config, ConsumerRunnerConfig runnerConfig,
            Consumer<VirtualMachineError> fatalHandler) throws IOException {
        return new StoreLuceneProcess(config, runnerConfig, fatalHandler);
    }

    /**
     * JVM 오류(OOM 등)를 본 뒤. <b>빨리 죽는 쪽을 고른다</b>(G23 결정):
     * <ul>
     *   <li>OOM 뒤의 Lucene {@code IndexWriter}는 "비극적 오류"로 스스로 닫혀 더 쓰지 못한다 — 살아 있어도 색인·새로 고침이 다시
     *       되지 않고, 프로세스는 살아 옛 결과만 낸다(I4에서 35~40분).</li>
     *   <li>다시 띄우면 마지막 커밋부터 Journal을 다시 받아 잃는 것이 없다(store-writer.md §4). I4에서 kill -9 뒤 재시작이 5.7초였다.</li>
     *   <li>힙이 찬 JVM에서 다른 스레드가 어떤 상태인지 믿을 수 없다 — 부분 복구보다 깨끗한 재시작이 확실하다.</li>
     * </ul>
     * 서비스 관리자가 다시 띄운다(README "운영"). 시험은 처리기를 바꿔 끼운다.
     */
    private void fatal(VirtualMachineError error) {
        ready.set(false);
        fatalHandler.accept(error);
    }

    private static void halt(VirtualMachineError error) {
        LOG.log(System.Logger.Level.ERROR, "JVM 오류로 store-lucene을 끝낸다(종료 코드 " + EXIT_FATAL
                + ") — 서비스 관리자가 다시 띄우면 마지막 커밋부터 Journal을 다시 받는다", error);
        // 종료 훅을 돌리지 않는다: 힙이 찬 상태에서 flush·커밋을 시도하면 다시 OOM으로 멈출 수 있다. 커밋하지 않은 것은
        // Journal에서 다시 받는다.
        Runtime.getRuntime().halt(EXIT_FATAL);
    }

    private void runConsumer() {
        try {
            runner.run();
        } catch (ConsumerRunnerException e) {
            // 저장이 멈췄다(재시도 상한, 계약 위반 등). offset은 진행하지 않았다. 조회는 계속 연다 — 이미 색인된 것은
            // 읽을 수 있다. 운영자가 개입한다(store-writer.md §5).
            consumerFailure.set(e);
            LOG.log(System.Logger.Level.ERROR, "store 소비자가 멈췄다: " + e.reason(), e);
        } catch (RuntimeException | Error e) {
            // 예상하지 못한 예외(버그)다. 잡지 않으면 스레드만 조용히 죽고 프로세스는 살아 색인이 멈춘 것이 드러나지
            // 않는다(I1 스모크: 새로 고침 경쟁의 예외로 2만 건이 저장되지 않았다). 같은 등급으로 남긴다.
            consumerFailure.set(e);
            LOG.log(System.Logger.Level.ERROR, "store 소비자가 예기치 않은 예외로 멈췄다 — 저장이 진행되지 않는다", e);
            if (e instanceof VirtualMachineError error) {
                // 커밋 뒤 새로 고침·색인 중의 OOM도 같은 결정이다(fatal).
                fatal(error);
                return;
            }
            if (e instanceof Error error) {
                throw error;
            }
        }
    }

    /** 소비자가 멈춘 원인. 돌고 있거나 정상 종료했으면 null. */
    Throwable consumerFailure() {
        return consumerFailure.get();
    }

    /** 조회 API 포트. */
    public int port() {
        return server.port();
    }

    /** 런너 지표 사본. */
    ConsumerRunnerMetrics runnerMetrics() {
        return runner.metrics();
    }

    LuceneStoreWriter writer() {
        return writer;
    }

    LuceneIndex index() {
        return index;
    }

    /** 조회를 받는 상태인가(엔진의 {@code available}과 같다). */
    boolean available() {
        return ready.get() && index.searchable();
    }

    @Override
    public void close() throws IOException {
        ready.set(false);
        runner.requestStop();
        try {
            runnerThread.join(RUNNER_STOP_WAIT.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        server.close();
        reporter.close();
        index.close();
    }
}
