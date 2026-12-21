package dev.clipsplatform.data.forwarding;

// 이름 표가 바뀌면 전송 리비전을 올린다 (forwarding.yaml info "전송 리비전": 규칙·이름 표가 바뀌는 트랜잭션 하나가 1 올린다).
//
// 이름 표의 원천(장비·장비 유형)은 수신 설정 모듈이 쓴다 — 그 쓰기에 이 모듈이 끼어들지 않는다(모듈끼리 쓰기 경로를 섞지 않게).
// 대신 수신 설정 리비전이 바뀔 때마다(같은 프로세스 신호 + LISTEN) 이름 표 digest를 다시 계산해, 마지막으로 반영한 값과 다르면
// 전송 리비전을 1 올린다. 장비 이름만 바꿔도 forwarder가 몇 초 안에 새 HOSTNAME을 쓴다.

import dev.clipsplatform.data.ingestconfig.IngestConfig;
import dev.clipsplatform.data.ingestconfig.RevisionSignal;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;

/** 이름 표 반영 스레드 하나. {@link #start()}로 시작하고 {@link #close()}로 멈춘다. */
final class NamesSync implements AutoCloseable {

    /** 수신 리비전 알림을 놓쳐도 이 간격마다 다시 본다(RevisionWatcher의 직접 읽기와 같은 이유). */
    static final Duration RECHECK = Duration.ofSeconds(30);

    private static final Duration MIN_BACKOFF = Duration.ofSeconds(1);
    private static final Duration MAX_BACKOFF = Duration.ofSeconds(30);

    private static final System.Logger LOG = System.getLogger(NamesSync.class.getName());

    private final DataSource dataSource;
    private final IngestConfig ingest;
    private final ForwardRevisions revisions;
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicReference<Thread> thread = new AtomicReference<>();

    NamesSync(DataSource dataSource, IngestConfig ingest, ForwardRevisions revisions) {
        this.dataSource = dataSource;
        this.ingest = ingest;
        this.revisions = revisions;
    }

    /**
     * 한 번 맞춘다: 지금 이름 표 digest가 마지막으로 반영한 값과 다르면 리비전을 올린다.
     *
     * @return 올렸으면 새 리비전
     * @throws ForwardingStorageException DB 실패
     */
    Optional<Long> syncOnce() {
        Optional<Long> bumped = Store.write(dataSource, "전송 이름 표 반영", tx -> {
            revisions.lock(tx);
            String digest = NameTables.read(tx, ingest).digest();
            if (revisions.namesDigest(tx).filter(digest::equals).isPresent()) {
                return Optional.<Long>empty();
            }
            return Optional.of(revisions.bump(tx, Optional.of(digest)));
        });
        bumped.ifPresent(revisions::committed);
        return bumped;
    }

    /** 스레드를 띄운다. 두 번 부르면 두 번째는 아무것도 하지 않는다. */
    void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        Thread worker = Thread.ofPlatform().daemon().name("forwarding-names-sync").unstarted(this::loop);
        thread.set(worker);
        worker.start();
    }

    private void loop() {
        RevisionSignal signal = ingest.signal();
        Duration backoff = MIN_BACKOFF;
        while (running.get()) {
            long seen = signal.current();
            try {
                syncOnce();
                backoff = MIN_BACKOFF;
                signal.awaitChange(seen, RECHECK);
            } catch (ForwardingStorageException e) {
                LOG.log(System.Logger.Level.WARNING, "전송 이름 표를 반영하지 못했다. {0}초 뒤 다시 한다: {1}",
                        backoff.toSeconds(), e.getCause() == null ? "-" : e.getCause().getClass().getName());
                if (!sleep(backoff)) {
                    return;
                }
                backoff = backoff.multipliedBy(2).compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : backoff.multipliedBy(2);
            } catch (InterruptedException e) {
                // close()가 깨웠다.
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static boolean sleep(Duration duration) {
        try {
            Thread.sleep(duration);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Override
    public void close() {
        running.set(false);
        Thread worker = thread.getAndSet(null);
        if (worker == null) {
            return;
        }
        worker.interrupt();
        try {
            worker.join(Duration.ofSeconds(2).toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
