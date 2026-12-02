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

/**
 * 실행 중인 store-lucene 하나. {@link #close()}로 멈춘다: 조회를 막고 → 런너를 멈춰(flush·커밋) → 서버·색인을
 * 닫는다. 스레드 안전하다.
 */
public final class StoreLuceneProcess implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(StoreLuceneProcess.class.getName());

    /** 종료 때 런너가 flush·커밋을 끝내길 기다리는 시간. 런너의 종료 반응은 최대 배치 대기(1초)다. */
    private static final Duration RUNNER_STOP_WAIT = Duration.ofSeconds(30);

    private final AtomicBoolean ready = new AtomicBoolean();
    /** 소비자가 멈춘 원인. null이면 돌고 있거나 정상 종료했다. */
    private final AtomicReference<Throwable> consumerFailure = new AtomicReference<>();
    private final LuceneIndex index;
    private final LuceneStoreWriter writer;
    private final ConsumerRunner runner;
    private final Thread runnerThread;
    private final ProcessMetricsReporter reporter;
    private final QueryServer server;

    private StoreLuceneProcess(StoreLuceneConfig config, ConsumerRunnerConfig runnerConfig) throws IOException {
        Instant startedAt = Instant.now();
        FieldCatalog catalog = FieldCatalog.fromSchema();
        index = LuceneIndex.open(config.indexDir(), config.refreshInterval());
        try {
            writer = new LuceneStoreWriter(index, catalog, config.retention());
            ReaderConfig readerConfig = ReaderConfig.of(config.journalPrimary(), config.journalSpill().orElse(null),
                    JournalNames.STREAM_RECEIVED, JournalNames.CONSUMER_STORE);
            runner = new ConsumerRunner(readerConfig, writer, runnerConfig);
            reporter = new ProcessMetricsReporter(runner::metrics, writer, index, startedAt);
            LuceneEngine engine = new LuceneEngine(index, catalog, ready::get);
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
        return new StoreLuceneProcess(config, ConsumerRunnerConfig.defaults());
    }

    /** 테스트용: 런너 설정(짧은 커밋 주기 등)을 바꿔 시작한다. */
    static StoreLuceneProcess start(StoreLuceneConfig config, ConsumerRunnerConfig runnerConfig) throws IOException {
        return new StoreLuceneProcess(config, runnerConfig);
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
