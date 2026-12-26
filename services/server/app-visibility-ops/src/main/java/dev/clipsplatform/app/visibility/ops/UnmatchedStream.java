package dev.clipsplatform.app.visibility.ops;

// GET /api/v1/ingest/unmatched/stream (SSE, log-onboarding.yaml streamUnmatched, H13).
//
//   event: unmatched
//   id: <sent_at epoch ms>
//   data: <UnmatchedBatch JSON 한 줄>
//
// 원천: ingest는 처음 보는 로그 종류의 원본을 흘려보내는 경로가 없다. 대신 원본을 격리 보관(7일)한다. 그래서 server가
// 구독자가 있을 때만 1초마다 "최근에 줄이 들어온 후보"의 격리분 최신 줄을 읽어, 연결이 열린 뒤 새로 들어온 줄만 보낸다.
// 후보 표는 5초마다 모으므로 새 후보의 첫 줄은 몇 초 늦게 보일 수 있다. 격리하지 못한 줄(쓰기 밀림·용량 초과)은 보이지 않는다.
//
// 구조는 SnapshotStreams와 같다: 수집 스레드는 최신 묶음을 놓고 깨우기만 하고, 연결마다 요청 스레드가 자기 몫을 걸러 쓴다 —
// 느린 클라이언트가 수집을 붙잡지 않는다. 밀린 묶음은 몰아서 보내지 않는다(spec: 놓친 원본은 다시 오지 않는다).

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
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

/** 실시간 원본 스트림. 스레드 안전하다. */
final class UnmatchedStream implements AutoCloseable {

    static final String PATH = "/api/v1/ingest/unmatched/stream";

    /** spec: 구독 하나에 초당 200건. 넘는 것은 suppressed로 센다. */
    static final int MAX_EVENTS_PER_BATCH = 200;
    /** spec: 데이터가 없어도 15초마다 주석 줄. */
    static final Duration KEEP_ALIVE = Duration.ofSeconds(15);
    /** spec: 1초마다 그 사이에 들어온 원본을 묶는다. */
    static final Duration TICK = Duration.ofSeconds(1);
    /** 이 안에 줄이 들어온 후보만 읽는다(후보 표가 5초마다 모이므로 넉넉히). */
    static final Duration ACTIVE_WITHIN = Duration.ofMinutes(1);
    /** 한 번에 읽는 후보 수 상한. 후보마다 ingest 수만큼 내부 호출이 든다. */
    static final int MAX_POLLED_CANDIDATES = 32;
    /** 동시 연결 상한. 원본 화면은 관리자 몇 명이 본다. */
    static final int MAX_CLIENTS = 8;

    private static final System.Logger LOG = System.getLogger(UnmatchedStream.class.getName());

    private final CandidateEndpoints candidates;
    private final AuditLog audit;
    private final Clock clock;
    private final long writeTimeoutNanos;
    private final Semaphore slots = new Semaphore(MAX_CLIENTS);
    private final Set<Connection> connections = ConcurrentHashMap.newKeySet();
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    /** 수집(내부 호출로 몇 초 막힐 수 있다)과 느린 연결 감시가 서로 막지 않게 스레드 둘. */
    private final ScheduledExecutorService ticker = Executors.newScheduledThreadPool(2,
            Thread.ofPlatform().name("unmatched-stream-", 0).daemon(true).factory());

    /** 후보 → 마지막으로 내보낸 줄의 수신 시각. 구독자가 없으면 비운다(다시 열면 그때부터). 수집 스레드만 쓴다. */
    private final Map<String, Instant> emitted = new HashMap<>();
    private Instant since = Instant.MAX;

    private Tick latest = new Tick(0, Instant.EPOCH, List.of());
    private boolean closed;

    UnmatchedStream(CandidateEndpoints candidates, AuditLog audit, Clock clock, Duration writeTimeout) {
        this.candidates = candidates;
        this.audit = audit;
        this.clock = clock;
        this.writeTimeoutNanos = writeTimeout.toNanos();
    }

    void start() {
        ticker.scheduleWithFixedDelay(this::tickQuietly, TICK.toMillis(), TICK.toMillis(), TimeUnit.MILLISECONDS);
        long period = Math.max(TimeUnit.MILLISECONDS.toNanos(5), writeTimeoutNanos / 4);
        ticker.scheduleAtFixedRate(this::cutStalledWriters, period, period, TimeUnit.NANOSECONDS);
    }

    /**
     * 연결 하나를 연다. 자리가 없거나 닫는 중이면 빈 값(호출자가 503으로 거절한다).
     *
     * @param candidate 이 후보의 원본만(spec candidate_id). 빈 값이면 전부(무시한 후보 제외)
     */
    Optional<Connection> open(Optional<String> candidate, Caller caller) {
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
        // 원본에 개인정보가 있을 수 있다 — 구독을 감사에 남긴다(IC-N13). 원본 내용은 남기지 않는다.
        audit.record("ingest.unmatched.stream", candidate.map(id -> "candidate/" + id).orElse("candidates"),
                caller.actor(), caller.requestId(), Optional.empty(), Optional.empty());
        Connection connection = new Connection(candidate);
        connections.add(connection);
        return Optional.of(connection);
    }

    int openConnections() {
        return connections.size();
    }

    @Override
    public void close() {
        lock.lock();
        try {
            closed = true;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
        ticker.shutdownNow();
    }

    private void tickQuietly() {
        try {
            tick();
        } catch (RuntimeException e) {
            // 주기 실행이 예외로 끝나면 다시 돌지 않는다. 남기고 다음 주기에 다시 한다.
            LOG.log(System.Logger.Level.WARNING, "실시간 원본을 모으지 못했다: {0}", e.getClass().getName());
        }
    }

    /** 1초 한 번: 구독자가 있으면 새 격리 줄을 모아 묶음을 놓는다. */
    void tick() {
        Instant now = clock.instant();
        if (connections.isEmpty()) {
            emitted.clear();
            since = Instant.MAX;
            return;
        }
        if (since.equals(Instant.MAX)) {
            // 첫 구독: 지금부터 들어온 것만 보낸다(이미 격리된 지난 원본은 격리 조회로 본다).
            since = now;
        }
        List<Event> events = new ArrayList<>();
        for (String id : candidates.activeCandidates(now.minus(ACTIVE_WITHIN), MAX_POLLED_CANDIDATES)) {
            Instant after = emitted.getOrDefault(id, since);
            Instant newest = after;
            List<JsonObject> entries = candidates.recentEntries(id, MAX_EVENTS_PER_BATCH, "unmatched-stream");
            // ingest는 최신순으로 준다. 보낼 때는 오래된 것부터.
            for (int i = entries.size() - 1; i >= 0; i--) {
                JsonObject entry = entries.get(i);
                Optional<Instant> at = entry.find("received_at").flatMap(MetricsShape::instant);
                if (at.isEmpty() || !at.get().isAfter(after)) {
                    continue;
                }
                sample(id, entry).ifPresent(sample -> events.add(new Event(id, sample)));
                newest = at.get().isAfter(newest) ? at.get() : newest;
            }
            emitted.put(id, newest);
        }
        publish(new Tick(latest.sequence() + 1, now, List.copyOf(events)));
    }

    /**
     * 격리 줄 → LogSample(log-onboarding.yaml). 리스너를 모르면 LogSample.listener(필수)를 채울 수 없어 뺀다.
     * id는 후보·수신 시각·원본 크기로 만든다 — 같은 원본을 두 번 고르지 않게(spec LogSample.id).
     */
    static Optional<JsonObject> sample(String candidate, JsonObject entry) {
        Optional<Json> listener = entry.find("listener").filter(JsonObject.class::isInstance);
        Optional<Json> receivedAt = entry.find("received_at");
        if (listener.isEmpty() || receivedAt.isEmpty()) {
            return Optional.empty();
        }
        String sender = entry.find("source_ip").filter(JsonString.class::isInstance)
                .map(v -> ((JsonString) v).value()).orElse("");
        Optional<Instant> at = MetricsShape.instant(receivedAt.get());
        if (at.isEmpty()) {
            return Optional.empty();
        }
        // spec LogSample.id: ^[A-Za-z0-9_-]{1,64}$ — 후보 앞 8자, 수신 시각(epoch µs), 원본 크기.
        long micros = Math.addExact(Math.multiplyExact(at.get().getEpochSecond(), 1_000_000L), at.get().getNano() / 1_000);
        String size = entry.find("size_bytes").map(Json::toJson).filter(v -> v.matches("^[0-9]{1,12}$")).orElse("0");
        return Optional.of(JsonObject.builder()
                .put("id", candidate.substring(0, 8) + "-" + micros + "-" + size)
                .put("candidate_id", candidate)
                .put("received_at", receivedAt.get())
                .put("sender_ip", sender)
                .put("listener", listener.get())
                .put("raw", entry.find("raw").orElse(Json.of("")))
                .put("raw_truncated", entry.find("raw_truncated").orElse(Json.of(false)))
                .put("size_bytes", entry.find("size_bytes").orElse(Json.of(0)))
                .build());
    }

    private void publish(Tick tick) {
        lock.lock();
        try {
            latest = tick;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    private Optional<Tick> awaitNewer(long after, long timeoutNanos) throws InterruptedException {
        lock.lock();
        try {
            long remaining = timeoutNanos;
            while (!closed && latest.sequence() <= after) {
                if (remaining <= 0) {
                    return Optional.empty();
                }
                remaining = changed.awaitNanos(remaining);
            }
            return closed ? Optional.empty() : Optional.of(latest);
        } finally {
            lock.unlock();
        }
    }

    private boolean isClosed() {
        lock.lock();
        try {
            return closed;
        } finally {
            lock.unlock();
        }
    }

    private void cutStalledWriters() {
        long now = System.nanoTime();
        for (Connection connection : connections) {
            connection.cutIfStalled(now);
        }
    }

    /** 1초 묶음 하나. */
    private record Tick(long sequence, Instant sentAt, List<Event> events) {
    }

    private record Event(String candidate, JsonObject sample) {
    }

    /** 연결 하나. 요청 스레드 하나가 {@link #run}을 끝까지 돈다. */
    final class Connection {

        private final Optional<String> candidate;
        private volatile long writingSince;
        private volatile Thread writer;
        private volatile boolean cut;

        private Connection(Optional<String> candidate) {
            this.candidate = candidate;
        }

        /**
         * 응답을 시작하고 연결이 끝날 때까지 묶음을 쓴다. 정상 종료면 돌아오고, 클라이언트가 끊었거나 느려서 끊었으면
         * {@link IOException}이다. 어느 쪽이든 연결 자리는 돌려준다.
         */
        void run(StreamSink sink, Map<String, String> headers) throws IOException {
            run(sink, headers, SessionCheck.always());
        }

        /**
         * {@link #run(StreamSink, Map)}과 같고, 쓰기 전에 세션을 다시 본다 — 세션이 끝났으면(로그아웃·만료·비활성화·종류 변경) 원본을
         * 더 보내지 않고 정상 종료한다(AC-R6).
         */
        void run(StreamSink sink, Map<String, String> headers, SessionCheck session) throws IOException {
            writer = Thread.currentThread();
            try {
                Appendable out = sink.start(200, SnapshotStreams.CONTENT_TYPE, headers);
                long last = latest.sequence();
                long suppressed = 0;
                long lastWrite = System.nanoTime();
                while (true) {
                    long wait = KEEP_ALIVE.toNanos() - (System.nanoTime() - lastWrite);
                    Optional<Tick> next;
                    try {
                        next = wait > 0 ? awaitNewer(last, wait) : Optional.empty();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("스트림이 중단되었다", e);
                    }
                    if (isClosed() || !session.stillAllowed()) {
                        return;
                    }
                    List<Json> mine = new ArrayList<>();
                    if (next.isPresent()) {
                        last = next.get().sequence();
                        for (Event event : next.get().events()) {
                            if (candidate.isPresent() ? !candidate.get().equals(event.candidate())
                                    : candidates.isIgnored(event.candidate())) {
                                continue;
                            }
                            if (mine.size() < MAX_EVENTS_PER_BATCH) {
                                mine.add(event.sample());
                            } else {
                                suppressed++;
                            }
                        }
                        if (mine.isEmpty() && suppressed == 0) {
                            continue; // spec: 원본이 없으면 보내지 않는다
                        }
                    }
                    writingSince = System.nanoTime();
                    if (next.isPresent()) {
                        Instant sentAt = next.get().sentAt();
                        String data = JsonObject.builder().put("sent_at", sentAt.toString())
                                .put("events", new JsonArray(mine)).put("suppressed", suppressed).build().toJson();
                        out.append("event: unmatched\nid: ").append(Long.toString(sentAt.toEpochMilli()))
                                .append("\ndata: ").append(data).append("\n\n");
                        suppressed = 0;
                    } else {
                        out.append(": keep-alive\n\n");
                    }
                    sink.flush();
                    lastWrite = System.nanoTime();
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
                Thread.interrupted();
            }
        }

        private void cutIfStalled(long now) {
            long started = writingSince;
            Thread thread = writer;
            if (started != 0 && thread != null && now - started > writeTimeoutNanos && !cut) {
                cut = true;
                LOG.log(System.Logger.Level.WARNING, "원본 스트림 클라이언트가 {0}ms 동안 읽지 않아 연결을 끊는다",
                        TimeUnit.NANOSECONDS.toMillis(now - started));
                thread.interrupt();
            }
        }
    }
}
