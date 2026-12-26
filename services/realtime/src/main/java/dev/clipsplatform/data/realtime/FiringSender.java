package dev.clipsplatform.data.realtime;

// 발동 넘김 (realtime-alerting.md §3, alerting.yaml postRealtimeFirings).
// - fire는 모으지 않고 바로 보낸다(5초 예산 5번 단계). 보낼 때 큐에 이미 쌓인 것은 한 묶음(최대 1,000개·1 MiB)으로 함께 간다.
// - 응답을 못 받으면 같은 묶음(같은 firing_id)을 다시 보낸다 — 0.2초에서 두 배씩 30초까지(계약 권고, R이 정한다).
// - 큐 상한 10,000(계약 권고). 넘으면 오래된 update부터 버리고 센다. fire·clear는 버리지 않는다 — 큐가 그것으로 차면 넣는 쪽(소비
//   스레드)을 막아 Journal 읽기가 멈춘다(위치를 확정하지 않는다 — 다시 읽어 다시 판정한다).
// - 위치 확정 판단: completedThrough() = server가 받은(또는 버린) 순번의 끝. 소비 스레드는 그 순번까지 낸 묶음만 커밋한다(§4).

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.platform.internalauth.InternalToken;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/** 발동 큐와 보내는 스레드 하나. 스레드 안전하다. */
final class FiringSender implements RuleEngine.Sink, AutoCloseable {

    /** 큐 상한(계약 권고 10,000). */
    static final int DEFAULT_QUEUE_LIMIT = 10_000;

    /** 묶음 하나의 발동 수·본문 상한(alerting.yaml postRealtimeFirings "1,000개, 1 MiB"). */
    static final int MAX_BATCH = 1_000;
    static final int MAX_BATCH_BYTES = 1 << 20;

    /** 응답 기다림 상한. server는 저장·커밋 뒤 응답한다(§3) — 수십 ms 예상이라 넉넉히. */
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

    static final Duration MIN_BACKOFF = Duration.ofMillis(200);
    static final Duration MAX_BACKOFF = Duration.ofSeconds(30);

    /** 본문 칸 process(ops-metrics.yaml ProcessName). */
    static final String PROCESS = "realtime";

    private static final System.Logger LOG = System.getLogger(FiringSender.class.getName());

    private final HttpClient http;
    private final URI firingsUri;
    private final Optional<String> instance;
    private final Clock clock;
    private final RealtimeMetrics metrics;
    private final int queueLimit;
    private final RevisionSource revision;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition notEmpty = lock.newCondition();
    private final Condition notFull = lock.newCondition();
    /** {@link #lock}으로 지킨다. */
    private final ArrayDeque<Firing> queue = new ArrayDeque<>();
    /** 보내는 중인 묶음의 첫 순번(없으면 -1). {@link #lock}으로 지킨다. */
    private long inFlightFirst = -1;
    /** 큐에 넣은 마지막 순번. {@link #lock}으로 지킨다. */
    private long lastEnqueued;
    private boolean running;
    /** 닫혔다 — 막혀 있던 emit을 풀어 준다. {@link #lock}으로 지킨다. */
    private boolean closed;
    private Thread thread;

    /** 지금 적용한 룰 리비전(본문 rule_revision). */
    @FunctionalInterface
    interface RevisionSource {
        long current();
    }

    /** server 내부 포트에 보낼 공유 토큰(FX10). 401은 설정이 어긋난 것이라 버리지 않고 다시 보낸다(realtime-alerting.md §3). */
    private final InternalToken internalToken;

    FiringSender(HttpClient http, URI serverBase, Optional<String> instance, Clock clock, RealtimeMetrics metrics,
            int queueLimit, RevisionSource revision, InternalToken internalToken) {
        this.internalToken = java.util.Objects.requireNonNull(internalToken);
        this.http = http;
        this.firingsUri = serverBase.resolve("/internal/alerting/firings");
        this.instance = instance;
        this.clock = clock;
        this.metrics = metrics;
        this.queueLimit = queueLimit;
        this.revision = revision;
    }

    void start() {
        lock.lock();
        try {
            if (running) {
                return;
            }
            running = true;
            thread = Thread.ofPlatform().daemon().name("realtime-firing-sender").unstarted(this::loop);
            thread.start();
        } finally {
            lock.unlock();
        }
    }

    /**
     * 큐에 넣는다. 차 있으면 오래된 update를 버리고, 버릴 update가 없으면(fire·clear뿐) 자리가 날 때까지 막는다.
     *
     * @throws InterruptedException 기다리는 동안 멈췄다(종료)
     */
    @Override
    public void emit(Firing firing) throws InterruptedException {
        lock.lock();
        try {
            while (queue.size() >= queueLimit) {
                if (dropOldestUpdate()) {
                    continue;
                }
                if (firing.kind() == Firing.Kind.UPDATE) {
                    metrics.updateDropped();
                    lastEnqueued = firing.sequence();
                    return;
                }
                if (closed) {
                    throw new InterruptedException("발동 전송기가 닫혔다");
                }
                notFull.await();
            }
            queue.addLast(firing);
            lastEnqueued = firing.sequence();
            notEmpty.signalAll();
        } finally {
            lock.unlock();
        }
    }

    private boolean dropOldestUpdate() {
        Iterator<Firing> it = queue.iterator();
        while (it.hasNext()) {
            if (it.next().kind() == Firing.Kind.UPDATE) {
                it.remove();
                metrics.updateDropped();
                return true;
            }
        }
        return false;
    }

    /**
     * server가 받았거나(200) 버린(update 넘침·400) 순번의 끝. 이 순번까지 낸 묶음의 위치는 확정해도 된다.
     * 큐는 순서대로 보내고 버리는 것도 큐에서 빼므로 "보내는 중이거나 남은 것의 첫 순번 − 1"이다.
     */
    long completedThrough() {
        lock.lock();
        try {
            if (inFlightFirst >= 0) {
                return inFlightFirst - 1;
            }
            if (!queue.isEmpty()) {
                return queue.peekFirst().sequence() - 1;
            }
            return lastEnqueued;
        } finally {
            lock.unlock();
        }
    }

    /** 큐 길이(보내는 중 제외). */
    int depth() {
        lock.lock();
        try {
            return queue.size();
        } finally {
            lock.unlock();
        }
    }

    private void loop() {
        Duration backoff = MIN_BACKOFF;
        while (true) {
            List<Firing> batch;
            try {
                batch = takeBatch();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (batch.isEmpty()) {
                return;
            }
            while (true) {
                Outcome outcome = send(batch);
                if (outcome != Outcome.RETRY) {
                    finish(batch, outcome);
                    backoff = MIN_BACKOFF;
                    break;
                }
                metrics.sendFailed();
                if (!sleep(backoff)) {
                    return;
                }
                backoff = backoff.multipliedBy(2).compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : backoff.multipliedBy(2);
            }
        }
    }

    /** 큐 앞에서 한 묶음을 꺼낸다(보내는 중으로 표시). 비어 있으면 기다린다. 멈추면 빈 목록. */
    private List<Firing> takeBatch() throws InterruptedException {
        lock.lock();
        try {
            while (queue.isEmpty() && running) {
                notEmpty.await();
            }
            if (!running) {
                return List.of();
            }
            List<Firing> batch = new ArrayList<>(Math.min(queue.size(), MAX_BATCH));
            // 발동 하나의 본문은 수백 바이트이고 묶음 키 값이 256자 두 개라도 2 KB를 넘지 않는다 — 크기를 대략 세어 1 MiB 안에 둔다.
            int bytes = 0;
            while (!queue.isEmpty() && batch.size() < MAX_BATCH && bytes < MAX_BATCH_BYTES - 4096) {
                Firing next = queue.pollFirst();
                batch.add(next);
                bytes += 512 + next.groupValues().size() * 1100;
            }
            inFlightFirst = batch.get(0).sequence();
            notFull.signalAll();
            return batch;
        } finally {
            lock.unlock();
        }
    }

    private void finish(List<Firing> batch, Outcome outcome) {
        long now = System.nanoTime();
        if (outcome == Outcome.DELIVERED) {
            for (Firing firing : batch) {
                metrics.handedOver(now - firing.detectedNanos());
            }
        } else {
            metrics.batchRejected();
        }
        lock.lock();
        try {
            inFlightFirst = -1;
        } finally {
            lock.unlock();
        }
    }

    private enum Outcome { DELIVERED, REJECTED, RETRY }

    private Outcome send(List<Firing> batch) {
        List<Json> firings = new ArrayList<>(batch.size());
        for (Firing firing : batch) {
            firings.add(firing.toJson());
        }
        JsonObject.Builder body = JsonObject.builder().put("process", PROCESS);
        instance.ifPresent(name -> body.put("instance", name));
        body.put("sent_at", clock.instant().toString())
                .put("rule_revision", Math.max(0, revision.current()))
                .put("firings", JsonArray.of(firings));
        HttpRequest request = HttpRequest.newBuilder(firingsUri).timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json").header(InternalToken.HEADER, internalToken.value())
                .POST(HttpRequest.BodyPublishers.ofString(body.build().toJson(), StandardCharsets.UTF_8)).build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int status = response.statusCode();
            if (status == 200) {
                return Outcome.DELIVERED;
            }
            if (status == 400 || status == 413) {
                // 본문이 계약과 다르다 — 다시 보내도 같다(끝없는 재전송을 막는다). 이 프로세스의 결함이라 크게 남긴다.
                LOG.log(System.Logger.Level.ERROR, "server가 발동 묶음을 거절했다({0}). {1}개를 버린다", status, batch.size());
                return Outcome.REJECTED;
            }
            LOG.log(System.Logger.Level.WARNING, "발동 넘김 실패(상태 {0}). 같은 묶음을 다시 보낸다", status);
            return Outcome.RETRY;
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "발동 넘김 실패({0}). 같은 묶음을 다시 보낸다", e.getClass().getName());
            return Outcome.RETRY;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Outcome.RETRY;
        }
    }

    private boolean sleep(Duration duration) {
        if (Thread.currentThread().isInterrupted()) {
            return false;
        }
        try {
            Thread.sleep(duration);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** 보내는 스레드를 멈춘다. 큐에 남은 발동은 버린다 — 위치를 확정하지 않았으므로 다시 읽어 다시 판정한다(§4). */
    @Override
    public void close() {
        Thread worker;
        lock.lock();
        try {
            running = false;
            closed = true;
            worker = thread;
            thread = null;
            notEmpty.signalAll();
            notFull.signalAll();
        } finally {
            lock.unlock();
        }
        if (worker == null) {
            return;
        }
        worker.interrupt();
        try {
            worker.join(2_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
