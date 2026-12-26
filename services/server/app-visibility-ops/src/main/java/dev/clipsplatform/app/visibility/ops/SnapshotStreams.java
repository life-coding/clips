package dev.clipsplatform.app.visibility.ops;

// GET /api/v1/ops/pipeline/stream (SSE). 형식: ops-metrics.yaml streamPipelineSnapshots.
//
//   event: snapshot
//   id: <collected_at epoch ms>
//   data: <PipelineSnapshot JSON 한 줄>
//
// 연결마다 요청 스레드(가상 스레드) 하나가 "새 스냅샷을 기다렸다 쓴다"를 되풀이한다. 수집기는 최신 스냅샷을 놓고
// 깨우기만 한다 — 연결에 직접 쓰지 않으므로 느린 클라이언트가 수집을 붙잡을 수 없다.

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * SSE 연결들.
 *
 * <p>지키는 것:
 * <ul>
 *   <li><b>연결 수 상한.</b> 넘으면 연결을 열지 않는다(호출자가 503으로 거절한다).</li>
 *   <li><b>최신 것만.</b> 밀린 스냅샷을 몰아서 보내지 않는다. 쓰는 사이에 스냅샷이 여러 개 나왔으면 마지막 것만 쓴다.</li>
 *   <li><b>느린 클라이언트.</b> 쓰기 하나가 {@code writeTimeout}보다 오래 막히면 감시 스레드가 그 연결의 스레드를
 *       인터럽트한다. 소켓 채널은 인터럽트를 받으면 닫히므로 막힌 쓰기가 풀리고 연결이 끝난다 — 읽지 않는 클라이언트가
 *       연결 자리와 스레드를 영원히 잡지 않는다.</li>
 *   <li><b>keep-alive.</b> 새 스냅샷 없이 {@code keepAlive}가 지나면 주석 줄({@code : keep-alive})을 보낸다.</li>
 *   <li><b>종료.</b> {@link #close()}는 모든 연결을 정상 종료시킨다(서버 종료가 연결을 기다리며 멈추지 않게).</li>
 * </ul>
 *
 * <p>스레드 안전하다.
 */
final class SnapshotStreams implements AutoCloseable {

    static final String CONTENT_TYPE = "text/event-stream";

    private static final System.Logger LOG = System.getLogger(SnapshotStreams.class.getName());

    private final Semaphore slots;
    private final long keepAliveNanos;
    private final long writeTimeoutNanos;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final Set<Connection> connections = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService watchdog;

    private CollectedSnapshot latest;
    private boolean closed;

    /**
     * @param maxClients 동시 연결 상한
     * @param keepAlive 데이터가 없을 때 주석 줄을 보내는 간격
     * @param writeTimeout 쓰기 하나가 막혀도 되는 시간
     */
    SnapshotStreams(int maxClients, Duration keepAlive, Duration writeTimeout) {
        this.slots = new Semaphore(maxClients);
        this.keepAliveNanos = keepAlive.toNanos();
        this.writeTimeoutNanos = writeTimeout.toNanos();
        this.watchdog = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("ops-stream-watchdog").daemon(true).factory());
        // 상한의 1/4 간격으로 보면 막힌 연결은 상한의 1.25배 안에 끊긴다.
        long period = Math.max(TimeUnit.MILLISECONDS.toNanos(5), writeTimeoutNanos / 4);
        watchdog.scheduleAtFixedRate(this::cutStalledWriters, period, period, TimeUnit.NANOSECONDS);
    }

    /** 새 스냅샷을 알린다. 수집 스레드가 부른다. 연결에 직접 쓰지 않는다. */
    void publish(CollectedSnapshot snapshot) {
        lock.lock();
        try {
            latest = snapshot;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** 지금 열린 연결 수. */
    int openConnections() {
        return connections.size();
    }

    /**
     * 연결 하나를 연다. 자리가 없거나 닫는 중이면 빈 값 — 호출자는 아무것도 쓰지 않고 503으로 거절한다.
     *
     * @return 열린 연결. 호출자는 {@link Connection#run}을 부른다
     */
    Optional<Connection> open() {
        if (!slots.tryAcquire()) {
            return Optional.empty();
        }
        lock.lock();
        try {
            if (closed) {
                slots.release();
                return Optional.empty();
            }
        } finally {
            lock.unlock();
        }
        Connection connection = new Connection();
        connections.add(connection);
        return Optional.of(connection);
    }

    /** 모든 연결을 끝낸다. 각 연결은 지금 쓰던 이벤트를 마치고 정상 종료한다. 여러 번 불러도 된다. */
    @Override
    public void close() {
        lock.lock();
        try {
            closed = true;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
        watchdog.shutdownNow();
    }

    private void cutStalledWriters() {
        long now = System.nanoTime();
        for (Connection connection : connections) {
            connection.cutIfStalled(now);
        }
    }

    /**
     * 새 스냅샷이 {@code after}보다 새로워지거나 {@code timeoutNanos}가 지나거나 닫힐 때까지 기다린다.
     *
     * @return 기다린 결과
     */
    private Wake awaitNewer(long after, long timeoutNanos) throws InterruptedException {
        lock.lock();
        try {
            long remaining = timeoutNanos;
            while (!closed && (latest == null || latest.sequence() <= after)) {
                if (remaining <= 0) {
                    return new Wake(false, Optional.empty());
                }
                remaining = changed.awaitNanos(remaining);
            }
            return closed ? new Wake(true, Optional.empty()) : new Wake(false, Optional.of(latest));
        } finally {
            lock.unlock();
        }
    }

    /**
     * 기다림의 결과.
     *
     * @param closed 닫혔다. 연결을 정상 종료한다
     * @param snapshot 새 스냅샷. 비어 있고 닫히지 않았으면 keep-alive 차례다
     */
    private record Wake(boolean closed, Optional<CollectedSnapshot> snapshot) {
    }

    /** 연결 하나. 요청 스레드 하나가 {@link #run}을 끝까지 돈다. */
    final class Connection {

        /** 지금 쓰는 중이면 쓰기 시작 시각(nanoTime), 아니면 0. 감시 스레드가 읽는다. */
        private volatile long writingSince;
        private volatile Thread writer;
        private volatile boolean cut;

        private Connection() {
        }

        /**
         * 응답(200, {@code text/event-stream})을 시작하고 연결이 끝날 때까지 스냅샷을 쓴다.
         *
         * <p>정상 종료({@link SnapshotStreams#close()})면 그냥 돌아온다. 클라이언트가 끊었거나 느려서 끊었으면
         * {@link IOException}이다 — 호출자는 응답을 정상 종료하지 말고 연결을 버린다. 어느 쪽이든 연결 자리는 돌려준다.
         *
         * @param sink 응답 출력
         * @param headers 응답 헤더({@code X-Request-Id} 등)
         */
        void run(StreamSink sink, Map<String, String> headers) throws IOException {
            run(sink, headers, SessionCheck.always());
        }

        /**
         * {@link #run(StreamSink, Map)}과 같고, 쓰기 전에 세션을 다시 본다 — 세션이 끝났으면 스트림을 정상 종료한다(브라우저가 다시
         * 연결하면 401을 받는다).
         */
        void run(StreamSink sink, Map<String, String> headers, SessionCheck session) throws IOException {
            writer = Thread.currentThread();
            try {
                Appendable out = sink.start(200, CONTENT_TYPE, headers);
                long last = 0;
                while (true) {
                    Wake next;
                    try {
                        next = awaitNewer(last, keepAliveNanos);
                    } catch (InterruptedException e) {
                        // 감시 스레드가 쓰기 직후에 인터럽트한 경우다(느린 연결). 끊는다.
                        Thread.currentThread().interrupt();
                        throw new IOException("스트림이 중단되었다", e);
                    }
                    if (next.closed() || !session.stillAllowed()) {
                        return;
                    }
                    writingSince = System.nanoTime();
                    if (next.snapshot().isPresent()) {
                        CollectedSnapshot snapshot = next.snapshot().get();
                        last = snapshot.sequence();
                        // JSON은 한 줄이다(JsonWriter는 줄바꿈을 넣지 않고, 문자열 안의 줄바꿈은 \n으로 이스케이프한다).
                        out.append("event: snapshot\nid: ").append(Long.toString(snapshot.collectedAt().toEpochMilli()))
                                .append("\ndata: ").append(snapshot.json()).append("\n\n");
                    } else {
                        out.append(": keep-alive\n\n");
                    }
                    sink.flush();
                    writingSince = 0;
                }
            } catch (IOException e) {
                if (cut) {
                    throw new IOException("클라이언트가 읽지 않아 끊었다", e);
                }
                throw e;
            } finally {
                writingSince = 0;
                writer = null;
                connections.remove(this);
                slots.release();
                // 감시 스레드가 끊은 경우 인터럽트 표시를 지운다. 이 스레드는 요청 처리 executor의 것이다.
                Thread.interrupted();
            }
        }

        private void cutIfStalled(long now) {
            long since = writingSince;
            Thread thread = writer;
            if (since != 0 && thread != null && now - since > writeTimeoutNanos && !cut) {
                cut = true;
                LOG.log(System.Logger.Level.WARNING, "SSE 클라이언트가 {0}ms 동안 읽지 않아 연결을 끊는다",
                        TimeUnit.NANOSECONDS.toMillis(now - since));
                thread.interrupt();
            }
        }
    }
}
