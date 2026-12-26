package dev.clipsplatform.data.realtime;

// realtime 프로세스 조립 (작업 R1): 룰 적재(long-poll) → 소비 루프(Journal received, 소비자 realtime) → 룰 평가 → 발동 전송,
// 그리고 내부 HTTP(상태·지표). 단일 프로세스다(architecture.md §4.5).

import dev.clipsplatform.data.journal.JournalNames;
import dev.clipsplatform.data.journal.ReaderConfig;
import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/** 띄운 realtime. {@link #close()}로 멈춘다(소비 → 전송 → 적재 → HTTP 순). */
final class RealtimeService implements AutoCloseable {

    /** 연결 대기 상한. server가 같은 호스트라 짧게 둔다. */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);

    private final RealtimeConsumer consumer;
    private final Thread consumerThread;
    private final FiringSender sender;
    private final RuleLoader rules;
    private final InternalServer internal;
    private final RuleEngine engine;
    private final RealtimeMetrics metrics;

    private RealtimeService(RealtimeConsumer consumer, Thread consumerThread, FiringSender sender, RuleLoader rules,
            InternalServer internal, RuleEngine engine, RealtimeMetrics metrics) {
        this.consumer = consumer;
        this.consumerThread = consumerThread;
        this.sender = sender;
        this.rules = rules;
        this.internal = internal;
        this.engine = engine;
        this.metrics = metrics;
    }

    /**
     * 띄운다.
     *
     * @param readerConfig 읽기 설정(테스트가 폴링 간격 등을 바꾼다). 소비자는 {@code realtime}이어야 한다
     * @throws IOException 내부 포트를 묶을 수 없다
     */
    static RealtimeService start(RealtimeSettings settings, ReaderConfig readerConfig, Clock clock) throws IOException {
        if (!JournalNames.CONSUMER_REALTIME.equals(readerConfig.consumer())) {
            throw new IllegalArgumentException("realtime의 소비자 이름은 " + JournalNames.CONSUMER_REALTIME + "다");
        }
        Instant startedAt = clock.instant();
        HttpClient http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER).build();
        RealtimeMetrics metrics = new RealtimeMetrics();
        GapLog gaps = new GapLog();
        FiringIds ids = new FiringIds(startedAt.toEpochMilli());
        RuleLoader rules = new RuleLoader(http, settings.serverBase(), settings.instance(), settings.stateDir(),
                settings.internalToken());
        RuleEngine[] engineRef = new RuleEngine[1];
        FiringSender sender = new FiringSender(http, settings.serverBase(), settings.instance(), clock, metrics,
                settings.queueLimit(), () -> engineRef[0].appliedRevision().orElse(0), settings.internalToken());
        RuleEngine engine = new RuleEngine(sender, clock, new MemoryBudget(settings.stateMemoryBytes()), ids, metrics);
        engineRef[0] = engine;
        InternalServer internal = InternalServer.start(settings.internalPort(),
                new InternalServer.Sources(engine, rules, gaps, metrics, settings.instance(), startedAt, clock),
                settings.internalToken());
        rules.loadLocal();
        rules.start();
        sender.start();
        RealtimeConsumer consumer = new RealtimeConsumer(readerConfig, engine, rules, sender, ids, gaps, metrics, clock);
        Thread thread = Thread.ofPlatform().name("realtime-consumer").start(consumer);
        return new RealtimeService(consumer, thread, sender, rules, internal, engine, metrics);
    }

    /** 기본 읽기 설정: received, 소비자 realtime(시작 latest — streams.md §2). */
    static ReaderConfig readerConfig(RealtimeSettings settings) {
        return ReaderConfig.of(settings.journalRoot(), settings.journalSpillRoot().orElse(null),
                JournalNames.STREAM_RECEIVED, JournalNames.CONSUMER_REALTIME);
    }

    int internalPort() {
        return internal.port();
    }

    RuleEngine engine() {
        return engine;
    }

    RealtimeMetrics metrics() {
        return metrics;
    }

    @Override
    public void close() {
        consumer.stop();
        try {
            consumerThread.join(5_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (consumerThread.isAlive()) {
            // 발동 큐가 차서 emit에서 기다리는 중이다 — 전송기를 닫으면 풀린다.
            sender.close();
            consumerThread.interrupt();
        }
        sender.close();
        rules.close();
        internal.close();
    }
}
