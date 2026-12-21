package dev.clipsplatform.data.alerting;

// PostgreSQL LISTEN으로 알람 룰 리비전 변경을 듣는다(alerting.md §4.9 #5, realtime-alerting.md §2 "server 안에서 LISTEN/NOTIFY").
// Rules.bumpRevision이 커밋과 함께 NOTIFY를 보낸다. 알림은 연결이 끊기면 잃으므로 다시 붙을 때와 주기마다 머리 행을 직접 읽어
// 메운다(수신 설정 RevisionWatcher와 같은 방법).

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;

/** LISTEN 스레드 하나. 연결 하나를 계속 쥔다. {@link #close()}로 멈춘다. */
final class RuleRevisionWatcher implements AutoCloseable {

    /** 알림을 기다리는 한 번의 길이. 멈춤 요청을 이 간격 안에 알아챈다. */
    static final Duration RECEIVE_TIMEOUT = Duration.ofMillis(500);

    /** 알림을 놓쳤을 때를 메우는 직접 읽기 간격. 룰 반영은 5초 예산 밖이지만 수신 설정(IC-N8 5초)과 같은 감각으로 둔다. */
    static final Duration POLL_INTERVAL = Duration.ofSeconds(3);

    /** 다시 붙기 대기(1초에서 두 배씩, 30초까지). 수신 설정 RevisionWatcher와 같다. */
    private static final Duration MIN_BACKOFF = Duration.ofSeconds(1);
    private static final Duration MAX_BACKOFF = Duration.ofSeconds(30);

    private static final System.Logger LOG = System.getLogger(RuleRevisionWatcher.class.getName());

    private final DataSource dataSource;
    private final RuleRevisionSignal signal;
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicReference<Thread> thread = new AtomicReference<>();

    RuleRevisionWatcher(DataSource dataSource, RuleRevisionSignal signal) {
        this.dataSource = dataSource;
        this.signal = signal;
    }

    /** 듣기 스레드를 띄운다. 두 번째 호출은 아무것도 하지 않는다. */
    void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        Thread worker = Thread.ofPlatform().daemon().name("alert-rule-revision-listen").unstarted(this::loop);
        thread.set(worker);
        worker.start();
    }

    private void loop() {
        Duration backoff = MIN_BACKOFF;
        while (running.get()) {
            try (Connection connection = dataSource.getConnection()) {
                connection.setAutoCommit(true);
                try (Statement statement = connection.createStatement()) {
                    // 채널 이름은 상수다(외부 입력이 아니다). LISTEN은 식별자라 바인딩할 수 없다.
                    statement.execute("LISTEN " + Rules.REVISION_CHANNEL);
                }
                signal.observe(readHead(connection));
                backoff = MIN_BACKOFF;
                listen(connection);
            } catch (SQLException | RuntimeException e) {
                if (!running.get()) {
                    return;
                }
                // 원인 메시지에 접속 문자열이 섞일 수 있어 종류만 남긴다(docs/coding-rules.md §3.4).
                LOG.log(System.Logger.Level.WARNING, "알람 룰 변경 알림(LISTEN) 연결이 끊겼다. {0}초 뒤 다시 붙는다: {1}",
                        backoff.toSeconds(), e.getClass().getName());
                if (!sleep(backoff)) {
                    return;
                }
                backoff = backoff.multipliedBy(2).compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : backoff.multipliedBy(2);
            }
        }
    }

    private void listen(Connection connection) throws SQLException {
        PGConnection postgres = connection.unwrap(PGConnection.class);
        long nextPoll = System.nanoTime() + POLL_INTERVAL.toNanos();
        while (running.get()) {
            PGNotification[] notifications = postgres.getNotifications((int) RECEIVE_TIMEOUT.toMillis());
            if (notifications != null) {
                for (PGNotification notification : notifications) {
                    raise(notification.getParameter());
                }
            }
            if (System.nanoTime() - nextPoll >= 0) {
                signal.observe(readHead(connection));
                nextPoll = System.nanoTime() + POLL_INTERVAL.toNanos();
            }
        }
    }

    /** 알림 본문은 리비전 숫자다. 숫자가 아니면(다른 프로그램이 같은 채널에 보냈다) 무시하고 다음 직접 읽기에 맡긴다. */
    private void raise(String payload) {
        try {
            signal.raise(Long.parseLong(payload));
        } catch (NumberFormatException e) {
            LOG.log(System.Logger.Level.DEBUG, "숫자가 아닌 알람 룰 변경 알림을 무시한다");
        }
    }

    static long readHead(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT revision FROM data.alert_rule_revision_head WHERE singleton");
                ResultSet rows = statement.executeQuery()) {
            return rows.next() ? rows.getLong(1) : 0;
        }
    }

    private boolean sleep(Duration duration) {
        try {
            Thread.sleep(duration);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** 멈추고 스레드가 끝나기를 기다린다. 여러 번 불러도 된다. */
    @Override
    public void close() {
        running.set(false);
        Thread worker = thread.getAndSet(null);
        if (worker == null) {
            return;
        }
        worker.interrupt();
        try {
            worker.join(RECEIVE_TIMEOUT.multipliedBy(4).toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
